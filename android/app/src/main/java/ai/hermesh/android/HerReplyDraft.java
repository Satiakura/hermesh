package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.text.InputFilter;
import android.view.ActionMode;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static ai.hermesh.android.HermeshUi.*;

/** The exact quotes or marks the owner has chosen for the next Her message. */
final class HerReplyDraft {
    private static final Pattern REF = Pattern.compile("[A-Za-z0-9_:.\\-]{1,128}");
    static final int MAX_QUOTES = 20;
    private static final int MAX_WORDS = 2000;
    static final int REPLY = 0x7f04f151, MARK = 0x7f04f152, WHOLE = 0x7f04f153;

    record Target(String owner, String device, String machine, String task, String bot,
                  String conversation, String session) {
        boolean valid() {
            return !owner.isEmpty() && !device.isEmpty() && !machine.isEmpty() && !bot.isEmpty() && !session.isEmpty()
                    && (task.isEmpty() ? conversation.isEmpty() : conversation.equals(session));
        }
    }

    record Message(String ref, String words, boolean own) {}

    record Quote(String ref, String text, boolean own, boolean partial, boolean mark, String note) {
        JSONObject json() {
            return HerService.fields("ref", ref, "text", text, "own", own, "partial", partial, "mark", mark, "note", note);
        }
    }

    /** An empty excerpt means quote the source in full; the display clipping stays local. */
    record Selection(Target target, Quote quote, String excerpt) {
        Selection withNote(String note) {
            return new Selection(target, new Quote(quote.ref, quote.text, quote.own, quote.partial, true, note), excerpt);
        }
    }

    record Attempt(List<Selection> quotes, String written, String id) {
        Target target() { return quotes.get(0).target; }
        String text() { return clean(written); }

        static Attempt forSend(Attempt previous, List<Selection> quotes, String written) {
            String id = previous != null && previous.quotes.equals(quotes) && previous.text().equals(clean(written))
                    ? previous.id : "hw_" + UUID.randomUUID();
            return new Attempt(List.copyOf(quotes), written, id);
        }

        boolean validFor(Target target) {
            return !quotes.isEmpty() && quotes.size() <= MAX_QUOTES && canSend(written, quotes)
                    && quotes.stream().allMatch(pick -> target.equals(pick.target) && validRef(pick.quote.ref));
        }
    }

    static boolean canSend(String written, List<Selection> current) {
        return !clean(written).isEmpty() || current.stream().anyMatch(pick -> pick.quote.mark);
    }

    static boolean validRef(String ref) { return ref != null && REF.matcher(ref).matches(); }

    static String clean(String text) {
        return trim(text.replace("\r\n", "\n"));
    }

    private static String trim(String text) {
        int start = 0, end = text.length();
        while (start < end && space(text.charAt(start))) start++;
        while (end > start && space(text.charAt(end - 1))) end--;
        return text.substring(start, end);
    }

    private static boolean space(char c) { return c == 0x85 || c >= '\t' && c <= '\r' || Character.isSpaceChar(c); }

    private static int scalarCount(String text) { return text.codePointCount(0, text.length()); }

    private static boolean safeWords(String text) {
        return text.codePoints().noneMatch(c -> c >= 0xd800 && c <= 0xdfff || Character.isISOControl(c) && c != '\n' && c != '\t');
    }

    static Message own(String id, String text) { return source(id, text, true); }

    private static Message source(String ref, String text, boolean own) {
        String words = clean(text);
        return validRef(ref) && !words.isEmpty() && safeWords(words) ? new Message(ref, words, own) : null;
    }

    static Message delivered(String ref, JSONObject arguments, JSONObject result, JSONObject call) {
        if (result == null || !Boolean.FALSE.equals(result.opt("is_error"))
                || !ref.equals(result.opt("call_id")) || !"send_to_user".equals(result.opt("tool_name"))
                || !(arguments.opt("text") instanceof String text)
                || hasValue(call.opt("arguments_error")) || hasCollection(arguments.opt("files"))
                || hasCollection(arguments.opt("options")) || hasValue(arguments.opt("card"))) return null;
        Object kind = arguments.opt("type");
        if (kind != null && kind != JSONObject.NULL && !"".equals(kind) && !"text".equals(kind)) return null;
        return source(ref, text, false);
    }

    static Selection selection(Target target, Message message, String excerpt) {
        String picked = clean(excerpt);
        if (!picked.isEmpty() && (!message.words.contains(picked) || scalarCount(picked) > MAX_WORDS)) return null;
        if (picked.equals(message.words)) picked = "";
        String text = picked.isEmpty() ? message.words : picked;
        boolean clipped = scalarCount(text) > MAX_WORDS;
        if (clipped) text = clean(text.substring(0, text.offsetByCodePoints(0, MAX_WORDS))) + "…";
        return new Selection(target, new Quote(message.ref, text, message.own, clipped || !picked.isEmpty(), false, ""), picked);
    }

    static List<Selection> adding(List<Selection> previous, Selection pick) {
        // Never carry marks from an old main conversation into the current one.
        if (!previous.isEmpty() && !previous.get(0).target.equals(pick.target)) return null;
        List<Selection> next = new ArrayList<>(previous);
        for (int i = 0; i < next.size(); i++) {
            Selection current = next.get(i);
            if (current.quote.ref.equals(pick.quote.ref) && current.excerpt.equals(pick.excerpt)) {
                if (pick.quote.mark) next.set(i, pick);
                return List.copyOf(next);
            }
        }
        if (next.size() == MAX_QUOTES) return null;
        next.add(pick);
        return List.copyOf(next);
    }

    static boolean hasQuotePayload(JSONObject row) { return !waitingQuotes(row).isEmpty(); }

    static List<Quote> waitingQuotes(JSONObject row) {
        JSONArray quotes = row.optJSONArray("quotes");
        if (quotes == null || quotes.length() > MAX_QUOTES) return List.of();
        List<Quote> result = new ArrayList<>();
        for (int i = 0; i < quotes.length(); i++) {
            JSONObject q = quotes.optJSONObject(i);
            Quote quote = q == null ? null : projection(q.optString("ref"), q.optString("text"), q.optBoolean("own"),
                    q.optBoolean("partial"), q.optBoolean("mark"), q.optString("note"));
            if (quote == null) return List.of();
            result.add(quote);
        }
        return List.copyOf(result);
    }

    static List<Quote> sentQuotes(JSONObject message) {
        List<Quote> result = new ArrayList<>();
        JSONArray blocks = message.optJSONArray("content");
        for (int i = 0; blocks != null && i < blocks.length() && result.size() < MAX_QUOTES; i++) {
            JSONObject block = blocks.optJSONObject(i);
            if (block == null || !"text".equals(block.opt("type"))) continue;
            Quote quote = resource(block.optString("text"));
            if (quote != null) result.add(quote);
        }
        return List.copyOf(result);
    }

    private static Quote resource(String raw) {
        String prefix = "<resource uri=\"her-reply:";
        if (raw.length() > 16_000 || !raw.startsWith(prefix) || !raw.endsWith("\n</resource>")) return null;
        int refEnd = raw.indexOf("\">\n", prefix.length());
        if (refEnd < 0) return null;
        String ref = raw.substring(prefix.length(), refEnd);
        String[] lines = raw.substring(refEnd + 3).split("\n");
        if (lines.length < 3) return null;
        String title = lines[0];
        boolean mark = title.startsWith("A note on"), own = title.contains("message of mine,"), partial = title.endsWith("in part:");
        if (!title.equals((mark ? "A note on" : "Replying to") + " this earlier message of "
                + (own ? "mine" : "yours") + ", quoted in " + (partial ? "part" : "full") + ":")) return null;
        StringBuilder words = new StringBuilder();
        int i = 1;
        while (i < lines.length - 1 && (lines[i].equals(">") || lines[i].startsWith("> "))) {
            if (lines[i].startsWith("> ")) words.append(lines[i].substring(2));
            words.append('\n');
            i++;
        }
        StringBuilder note = new StringBuilder();
        if (i < lines.length - 1) {
            if (!mark || !lines[i].startsWith("My note: ")) return null;
            note.append(lines[i].substring("My note: ".length()));
            for (i++; i < lines.length - 1; i++) note.append('\n').append(lines[i]);
        }
        return projection(ref, words.toString(), own, partial, mark, note.toString());
    }

    private static Quote projection(String ref, String text, boolean own, boolean partial, boolean mark, String note) {
        String words = clean(text), comment = note == null ? "" : clean(note);
        return validRef(ref) && !words.isEmpty() && words.length() <= 4002 && comment.length() <= 4002
                ? new Quote(ref, words, own, partial, mark, comment) : null;
    }

    private static boolean hasValue(Object value) {
        return value != null && value != JSONObject.NULL && (!(value instanceof String text) || !text.isBlank());
    }

    private static boolean hasCollection(Object value) {
        return value != null && value != JSONObject.NULL && (!(value instanceof JSONArray array) || array.length() != 0);
    }

    static void installSelection(TextView words, HermeshUi ui, Message message, Supplier<?> scope,
                                 Consumer<String> reply, Consumer<String> mark) {
        words.setCustomSelectionActionModeCallback(new ActionMode.Callback() {
            private Object started;

            @Override public boolean onCreateActionMode(ActionMode mode, Menu menu) {
                started = scope.get();
                return true;
            }

            private boolean current() { return started != null && started.equals(scope.get()); }

            @Override public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
                boolean show = current();
                if (show == (menu.findItem(REPLY) != null)) return false;
                if (show) {
                    menu.add(Menu.NONE, REPLY, 0, ui.t("Reply", "回复")).setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM);
                    menu.add(Menu.NONE, MARK, 1, ui.t("Mark", "标记")).setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM);
                    menu.add(Menu.NONE, WHOLE, 2, ui.t("Reply to whole message", "回复整条消息"));
                } else {
                    menu.removeItem(REPLY);
                    menu.removeItem(MARK);
                    menu.removeItem(WHOLE);
                }
                return true;
            }

            @Override public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
                int action = item.getItemId();
                if (action != REPLY && action != MARK && action != WHOLE) return false;
                if (!current()) { mode.finish(); return true; }
                String picked = "";
                if (action != WHOLE) {
                    int start = Math.min(words.getSelectionStart(), words.getSelectionEnd());
                    int end = Math.max(words.getSelectionStart(), words.getSelectionEnd());
                    if (start < 0 || end <= start || end > words.length()) return true;
                    picked = clean(words.getText().subSequence(start, end).toString());
                    if (picked.isEmpty() || !message.words.contains(picked)) return true;
                    if (scalarCount(picked) > MAX_WORDS && !picked.equals(message.words)) {
                        Toast.makeText(words.getContext(), ui.t("Select up to 2,000 characters.", "请选择不超过 2,000 个字符。"), Toast.LENGTH_SHORT).show();
                        return true;
                    }
                }
                mode.finish();
                (action == MARK ? mark : reply).accept(picked.equals(message.words) ? "" : picked);
                return true;
            }

            @Override public void onDestroyActionMode(ActionMode mode) { started = null; }
        });
    }

    static AlertDialog markDialog(Activity activity, HermeshUi ui, Selection selected, BooleanSupplier current,
                                  Consumer<Selection> keep) {
        if (!current.getAsBoolean()) return null;
        LinearLayout content = ui.column();
        ui.pad(content, 22, 8, 22, 8);
        ui.add(content, panel(ui, selected.quote), MATCH, WRAP);
        EditText note = ui.input(ui.t("Ask a question or add a note (optional)", "问一句，或说点什么（可不写）"), true);
        note.setFilters(new InputFilter[]{new InputFilter.LengthFilter(MAX_WORDS * 2)});
        note.setText(selected.quote.note);
        note.setMaxLines(5);
        ui.add(content, note, MATCH, WRAP);
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(ui.t("Mark", "标记")).setView(content)
                .setNegativeButton(android.R.string.cancel, null).setPositiveButton(ui.t("Done", "完成"), null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            if (!current.getAsBoolean()) { dialog.dismiss(); return; }
            String written = clean(note.getText().toString());
            if (scalarCount(written) > MAX_WORDS || !safeWords(written)
                    || written.contains("<resource") || written.contains("</resource")) {
                note.setError(ui.t("Use plain text, up to 2,000 characters.", "请输入最多 2,000 个字符的纯文本。"));
                return;
            }
            dialog.dismiss();
            keep.accept(selected.withNote(written));
        });
        return dialog;
    }

    static View chip(HermeshUi ui, Quote quote, boolean removable, Runnable edit, Runnable remove) {
        LinearLayout row = ui.row();
        LinearLayout words = panel(ui, quote);
        if (edit != null) words.setOnClickListener(ignored -> edit.run());
        ui.flex(row, words);
        TextView button = ui.action(ui.t("Remove quote", "移除引用"), false, remove);
        button.setEnabled(removable);
        ui.space(row, 6);
        ui.add(row, button, WRAP, WRAP);
        return row;
    }

    static LinearLayout panel(HermeshUi ui, Quote quote) {
        LinearLayout words = ui.card(quote.mark ? AMBER_LIGHT : BLUE_LIGHT, FAINT, 12);
        String title = quote.mark ? (quote.own ? ui.t("Marked: Your words", "已标记：你的话") : ui.t("Marked: Her’s words", "已标记：Her 的话"))
                : (quote.own ? ui.t("Reply to your message", "回复你的消息") : ui.t("Reply to Her", "回复 Her"));
        ui.add(words, ui.text(title, 13, MUTED, true), MATCH, WRAP);
        TextView preview = ui.text(quote.text, 14, INK, false);
        ui.limit(preview, 2);
        ui.add(words, preview, MATCH, WRAP);
        if (!quote.note.isEmpty()) {
            TextView note = ui.text(quote.note, 13, INK, true);
            ui.limit(note, 2);
            ui.add(words, note, MATCH, WRAP);
        }
        return words;
    }

    static JSONObject request(Attempt sent, String connection, String locale) {
        Target target = sent.target();
        JSONArray quotes = new JSONArray();
        for (Selection pick : sent.quotes) {
            quotes.put(HerService.fields("ref", pick.quote.ref,
                    "selection", pick.excerpt.isEmpty() ? null : pick.excerpt,
                    "mark", pick.quote.mark ? true : null,
                    "note", pick.quote.note.isEmpty() ? null : pick.quote.note));
        }
        return HerService.fields("owner", target.owner, "device", target.device, "machine", target.machine,
                "bot", target.bot, "conversation", target.conversation, "connection", connection,
                "session", target.session, "id", sent.id, "text", sent.text(), "locale", locale, "quotes", quotes);
    }
}
