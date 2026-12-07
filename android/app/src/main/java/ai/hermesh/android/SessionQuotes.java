package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.text.Spannable;
import android.text.TextPaint;
import android.text.style.CharacterStyle;
import android.text.style.UpdateAppearance;
import android.view.ActionMode;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Native text selection and the structured quotes attached to the next session message. */
final class SessionQuotes {
    private static final int REPLY = 0x7f04f101, MARK = 0x7f04f102;
    private static final int MAX_QUOTES = 20, MAX_WORDS = 2000;

    record Quote(String itemId, boolean own, String text, boolean partial, String note, boolean mark) {}
    record Draft(Quote quote, String who, int block, int start, int end) {}
    private record Source(View root, List<TextView> blocks) {}

    private final Activity activity;
    private final HermeshUi ui;
    private final SharedPreferences preferences;
    private final List<Draft> drafts = new ArrayList<>();
    private final Map<String, WeakReference<Source>> sources = new HashMap<>();
    private String key = "";
    private boolean enabled, editable, expanded;
    private LinearLayout bar;
    private EditText composer;
    private Runnable changed;
    private Consumer<String> missingSource;
    private Quote pendingReveal;
    private AlertDialog noteDialog;

    SessionQuotes(Activity activity, HermeshUi ui) {
        this.activity = activity;
        this.ui = ui;
        preferences = activity.getSharedPreferences("session_quotes", Activity.MODE_PRIVATE);
    }

    void bind(String owner, String session, boolean supported, boolean writable, LinearLayout bar, EditText composer,
              Runnable changed) {
        String next = draftKey(owner, session);
        boolean canEdit = supported && writable && !next.isEmpty();
        boolean rerender = this.bar != bar || enabled != supported || editable != canEdit || !key.equals(next);
        if (!key.equals(next)) {
            if (!key.isEmpty()) detach();
            key = next;
            if (!key.isEmpty()) readDraft();
            redrawMarks();
        }
        enabled = supported;
        editable = canEdit;
        this.bar = bar;
        this.composer = composer;
        this.changed = changed;
        if (rerender) renderDraft();
    }

    void detach() {
        if (noteDialog != null) noteDialog.dismiss();
        sources.clear();
        drafts.clear();
        pendingReveal = null;
        key = "";
        enabled = editable = expanded = false;
        bar = null;
        composer = null;
        changed = null;
    }

    void clear(String owner, String session) {
        String target = draftKey(owner, session);
        if (target.isEmpty()) return;
        preferences.edit().remove(target).apply();
        if (!target.equals(key)) return;
        drafts.clear();
        expanded = false;
        refresh();
    }

    static boolean supported(JSONArray machines, String machineId) {
        for (int i = 0; machines != null && i < machines.length(); i++) {
            JSONObject machine = machines.optJSONObject(i);
            if (machine == null || !machineId.equals(machine.optString("machineId"))) continue;
            JSONObject status = machine.optJSONObject("status");
            JSONArray abilities = status == null ? null : status.optJSONArray("abilities");
            for (int j = 0; abilities != null && j < abilities.length(); j++) {
                if ("session_quotes".equals(abilities.optString(j))) return true;
            }
        }
        return false;
    }

    void install(ViewGroup content, JSONObject item, String who) {
        String id = item.optString("itemId");
        String kind = item.optString("kind");
        boolean own = "TURN_ITEM_KIND_USER_MESSAGE".equals(kind) || "USER_MESSAGE".equals(kind);
        boolean assistant = "TURN_ITEM_KIND_ASSISTANT_MESSAGE".equals(kind) || "ASSISTANT_MESSAGE".equals(kind);
        if (id.isEmpty() || item.optBoolean("streaming") || (!own && !assistant)) return;
        List<TextView> blocks = new ArrayList<>();
        selectable(content, blocks);
        Source source = new Source(content, blocks);
        content.setTag(source);
        sources.put(id, new WeakReference<>(source));
        for (int i = 0; i < blocks.size(); i++) {
            int block = i;
            TextView text = blocks.get(i);
            text.setCustomSelectionActionModeCallback(new ActionMode.Callback() {
                @Override public boolean onCreateActionMode(ActionMode mode, Menu menu) { return true; }
                @Override public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
                    boolean show = editable && text.hasSelection();
                    boolean present = menu.findItem(REPLY) != null;
                    if (show == present) return false;
                    if (show) {
                        menu.add(Menu.NONE, REPLY, 0, t("Reply", "回复")).setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM);
                        menu.add(Menu.NONE, MARK, 1, t("Mark", "标记")).setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM);
                    } else {
                        menu.removeItem(REPLY);
                        menu.removeItem(MARK);
                    }
                    return true;
                }
                @Override public boolean onActionItemClicked(ActionMode mode, MenuItem action) {
                    int selected = action.getItemId();
                    if (selected != REPLY && selected != MARK) return false;
                    if (!editable) return true;
                    int start = Math.min(text.getSelectionStart(), text.getSelectionEnd());
                    int end = Math.max(text.getSelectionStart(), text.getSelectionEnd());
                    Quote quote = selection(id, own, text.getText(), start, end, source.blocks().size() != 1);
                    if (quote == null) return true;
                    Draft draft = new Draft(quote, who, block, start, end);
                    mode.finish();
                    if (selected == MARK) editMark(draft);
                    else if (keep(draft) && composer != null) {
                        EditText field = composer;
                        field.requestFocus();
                        field.post(() -> {
                            InputMethodManager keyboard = field.getContext().getSystemService(InputMethodManager.class);
                            if (keyboard != null && field.hasFocus()) keyboard.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT);
                        });
                    }
                    return true;
                }
                @Override public void onDestroyActionMode(ActionMode mode) {}
            });
        }
        redrawSource(id, source);
        if (pendingReveal != null && pendingReveal.itemId().equals(id)) content.post(() -> reveal(id));
    }

    void sentPanels(LinearLayout bubble, JSONObject item) {
        JSONArray quotes = item.optJSONArray("quotes");
        if (quotes == null) return;
        for (int i = 0; i < Math.min(quotes.length(), 2); i++) addSentPanel(bubble, decode(quotes.optJSONObject(i)));
        if (quotes.length() <= 2) return;
        TextView more = ui.action(t("More marks: ", "更多标记：") + (quotes.length() - 2), false, null);
        LinearLayout rest = ui.column();
        rest.setVisibility(View.GONE);
        for (int i = 2; i < quotes.length(); i++) addSentPanel(rest, decode(quotes.optJSONObject(i)));
        more.setOnClickListener(v -> {
            boolean show = rest.getVisibility() != View.VISIBLE;
            rest.setVisibility(show ? View.VISIBLE : View.GONE);
            more.setText(show ? t("Show fewer marks", "收起标记") : t("More marks: ", "更多标记：") + (quotes.length() - 2));
        });
        ui.add(bubble, more, MATCH, WRAP);
        ui.add(bubble, rest, MATCH, WRAP);
    }

    private void addSentPanel(LinearLayout bubble, Quote quote) {
        if (quote == null) return;
        ui.space(bubble, 7);
        LinearLayout card = preview(quote, quote.own() ? t("Your words", "你的一段") : t("Assistant’s words", "助手的一段"), 3);
        card.setOnClickListener(v -> {
            pendingReveal = quote;
            if (reveal(quote.itemId())) return;
            if (missingSource != null) missingSource.accept(quote.itemId());
            else {
                pendingReveal = null;
                toast(t("The quoted message isn’t loaded here.", "此处尚未加载被引用的消息。"));
            }
        });
        ui.add(bubble, card, MATCH, WRAP);
    }

    void setMissingSource(Consumer<String> handler) { missingSource = handler; }

    boolean reveal(String itemId) {
        WeakReference<Source> reference = sources.get(itemId);
        Source source = reference == null ? null : reference.get();
        if (source == null || !source.root().isAttachedToWindow()) return false;
        Quote quote = pendingReveal;
        pendingReveal = null;
        if (quote != null && quote.itemId().equals(itemId)) for (TextView text : source.blocks()) {
            if (!(text.getText() instanceof Spannable words)) continue;
            String excerpt = quote.text();
            int start = words.toString().indexOf(excerpt);
            if (start < 0 && excerpt.endsWith("…")) {
                excerpt = excerpt.substring(0, excerpt.length() - 1);
                if (!excerpt.isEmpty()) start = words.toString().indexOf(excerpt);
            }
            if (start < 0) continue;
            Flash flash = new Flash();
            words.setSpan(flash, start, start + excerpt.length(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            TextView target = text;
            int line = target.getLayout() == null ? 0 : target.getLayout().getLineForOffset(start);
            int y = target.getLayout() == null ? 0 : target.getLayout().getLineTop(line);
            target.requestRectangleOnScreen(new Rect(0, y, target.getWidth(), y + target.getLineHeight()), false);
            target.postDelayed(() -> words.removeSpan(flash), 1600);
            return true;
        }
        View root = source.root();
        root.requestRectangleOnScreen(new Rect(0, 0, root.getWidth(), Math.min(root.getHeight(), ui.dp(80))), false);
        return true;
    }

    JSONArray payload() {
        JSONArray result = new JSONArray();
        if (enabled) for (Draft draft : drafts) result.put(encode(draft.quote()));
        return result;
    }

    static boolean canSend(String text, JSONArray quotes) {
        if (!clean(text).isEmpty()) return true;
        for (int i = 0; quotes != null && i < quotes.length(); i++) {
            JSONObject quote = quotes.optJSONObject(i);
            if (quote != null && quote.optBoolean("mark")) return true;
        }
        return false;
    }

    static Quote selection(String id, boolean own, CharSequence block, int start, int end, boolean multipleBlocks) {
        if (id.isEmpty() || start < 0 || end <= start || end > block.length()) return null;
        String words = clean(block.subSequence(start, end).toString());
        if (words.isEmpty()) return null;
        String capped = clip(words);
        return new Quote(id, own, capped, multipleBlocks || !words.equals(clean(block.toString())) || !words.equals(capped), "", false);
    }

    private void editMark(Draft draft) {
        if (!editable || noteDialog != null || activity.isFinishing()) return;
        LinearLayout content = ui.column();
        ui.pad(content, 22, 8, 22, 8);
        ui.add(content, preview(draft.quote(), draft.who(), 4), MATCH, WRAP);
        ui.space(content, 9);
        EditText note = ui.input(t("Ask a question or add a note (optional)", "问一句，或说点什么（可不写）"), true);
        note.setText(draft.quote().note());
        note.setSelection(note.length());
        ui.add(content, note, MATCH, WRAP);
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(t("Mark", "标记")).setView(content)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Done", "完成"), (d, button) -> {
                    if (!editable) return;
                    Quote original = draft.quote();
                    Quote mark = new Quote(original.itemId(), original.own(), original.text(), original.partial(),
                            clip(clean(note.getText().toString())), true);
                    keep(new Draft(mark, draft.who(), draft.block(), draft.start(), draft.end()));
                }).create();
        noteDialog = dialog;
        dialog.setOnDismissListener(d -> { if (noteDialog == dialog) noteDialog = null; });
        note.requestFocus();
        if (dialog.getWindow() != null) dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        dialog.show();
    }

    private boolean keep(Draft draft) {
        if (!merge(drafts, draft)) {
            toast(t("A message can contain up to 20 marks.", "一条消息最多可包含 20 处标记。"));
            return false;
        }
        save();
        refresh();
        return true;
    }

    static boolean merge(List<Draft> drafts, Draft added) {
        Quote quote = added.quote();
        for (int i = 0; i < drafts.size(); i++) {
            Quote existing = drafts.get(i).quote();
            if (!existing.itemId().equals(quote.itemId()) || !wordsKey(existing.text()).equals(wordsKey(quote.text()))) continue;
            if (quote.mark()) drafts.set(i, added);
            return true;
        }
        if (drafts.size() >= MAX_QUOTES) return false;
        drafts.add(added);
        return true;
    }

    private void refresh() {
        renderDraft();
        redrawMarks();
        if (changed != null) changed.run();
    }

    private void renderDraft() {
        if (bar == null) return;
        bar.removeAllViews();
        bar.setVisibility(enabled && !drafts.isEmpty() ? View.VISIBLE : View.GONE);
        if (bar.getVisibility() == View.GONE) return;
        ui.pad(bar, 14, 5, 14, 1);
        if (drafts.size() > 1 || drafts.get(0).quote().mark()) {
            Draft latest = drafts.get(drafts.size() - 1);
            String excerpt = latest.quote().note().isEmpty() ? latest.quote().text() : latest.quote().note();
            TextView toggle = ui.action((expanded ? "▾ " : "▸ ") + t("Marks: ", "标记：") + drafts.size() + " · " + excerpt,
                    false, () -> { expanded = !expanded; renderDraft(); });
            ui.limit(toggle, 1);
            toggle.setContentDescription(t("Marks: ", "标记：") + drafts.size());
            toggle.setStateDescription(expanded ? t("Expanded", "已展开") : t("Collapsed", "已折叠"));
            ui.add(bar, toggle, MATCH, WRAP);
            if (!expanded) return;
        }
        LinearLayout entries = ui.column();
        for (Draft draft : drafts) {
            LinearLayout row = ui.row();
            Quote quote = draft.quote();
            String title = quote.mark() ? draft.who() : t("Quoting ", "引用：") + draft.who();
            LinearLayout panel = preview(quote, title, 2);
            if (editable) panel.setOnClickListener(v -> editMark(draft));
            ui.flex(row, panel);
            TextView delete = ui.action("×", false, () -> {
                if (!editable) return;
                drafts.remove(draft);
                save();
                refresh();
            });
            delete.setContentDescription(t("Remove quote", "移除引用"));
            delete.setEnabled(editable);
            ui.space(row, 5);
            ui.add(row, delete, 48, 48);
            ui.add(entries, row, MATCH, WRAP);
            ui.space(entries, 4);
        }
        if (drafts.size() > 1) ui.add(bar, ui.scroll(entries), MATCH, 158);
        else ui.add(bar, entries, MATCH, WRAP);
    }

    private LinearLayout preview(Quote quote, String title, int lines) {
        LinearLayout card = ui.card(quote.mark() ? AMBER_LIGHT : BLUE_LIGHT, 0, 10);
        ui.pad(card, 10, 6, 10, 6);
        ui.add(card, ui.eyebrow(title, quote.mark() ? AMBER : BLUE_INK), MATCH, WRAP);
        TextView words = ui.text("“" + quote.text() + "”", 13, INK, false);
        ui.limit(words, lines);
        ui.add(card, words, MATCH, WRAP);
        if (!quote.note().isEmpty()) {
            TextView note = ui.text(quote.note(), 13, INK, true);
            ui.limit(note, lines);
            ui.add(card, note, MATCH, WRAP);
        }
        return card;
    }

    private void redrawMarks() {
        sources.entrySet().removeIf(entry -> entry.getValue().get() == null);
        for (var entry : sources.entrySet()) {
            Source source = entry.getValue().get();
            if (source != null) redrawSource(entry.getKey(), source);
        }
    }

    private void redrawSource(String itemId, Source source) {
        for (TextView view : source.blocks()) if (view.getText() instanceof Spannable words) {
            for (DraftMark old : words.getSpans(0, words.length(), DraftMark.class)) words.removeSpan(old);
        }
        for (Draft draft : drafts) {
            if (!draft.quote().itemId().equals(itemId) || !draft.quote().mark() || draft.block() < 0
                    || draft.block() >= source.blocks().size()) continue;
            if (!(source.blocks().get(draft.block()).getText() instanceof Spannable words)) continue;
            Quote selected = selection(itemId, draft.quote().own(), words, draft.start(), draft.end(), source.blocks().size() != 1);
            if (selected != null && selected.text().equals(draft.quote().text()))
                words.setSpan(new DraftMark(), draft.start(), draft.end(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
    }

    private static void selectable(View view, List<TextView> blocks) {
        if (view instanceof TextView text && text.isTextSelectable() && text.length() != 0) blocks.add(text);
        else if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) selectable(group.getChildAt(i), blocks);
    }

    private class Flash extends CharacterStyle implements UpdateAppearance {
        @Override public void updateDrawState(TextPaint paint) {
            paint.bgColor = ui.fill(AMBER_LIGHT);
            paint.setColor(ui.color(INK));
        }
    }
    private final class DraftMark extends Flash {
        @Override public void updateDrawState(TextPaint paint) { super.updateDrawState(paint); paint.setUnderlineText(true); }
    }

    private void save() {
        if (key.isEmpty()) return;
        JSONArray rows = new JSONArray();
        for (Draft draft : drafts) {
            JSONObject row = encode(draft.quote());
            put(row, "who", draft.who()); put(row, "block", draft.block());
            put(row, "start", draft.start()); put(row, "end", draft.end());
            rows.put(row);
        }
        preferences.edit().putString(key, rows.toString()).apply();
    }

    private void readDraft() {
        try {
            JSONArray stored = new JSONArray(preferences.getString(key, "[]"));
            for (int i = 0; i < Math.min(stored.length(), MAX_QUOTES); i++) {
                JSONObject row = stored.optJSONObject(i);
                Quote quote = decode(row);
                if (quote != null) drafts.add(new Draft(quote, row.optString("who"), row.optInt("block", -1),
                        row.optInt("start", -1), row.optInt("end", -1)));
            }
        } catch (JSONException ignored) {
            preferences.edit().remove(key).apply();
        }
    }

    static JSONObject encode(Quote quote) {
        JSONObject result = new JSONObject();
        put(result, "itemId", quote.itemId()); put(result, "own", quote.own());
        put(result, "text", quote.text()); put(result, "partial", quote.partial());
        put(result, "note", quote.note()); put(result, "mark", quote.mark());
        return result;
    }

    static Quote decode(JSONObject row) {
        if (row == null || row.optString("itemId").isEmpty() || clean(row.optString("text")).isEmpty()) return null;
        return new Quote(row.optString("itemId"), row.optBoolean("own"), row.optString("text"), row.optBoolean("partial"),
                row.optString("note"), row.optBoolean("mark"));
    }

    private static void put(JSONObject object, String field, Object value) {
        try { object.put(field, value); }
        catch (JSONException e) { throw new IllegalArgumentException(e); }
    }

    private static String wordsKey(String text) {
        StringBuilder key = new StringBuilder();
        boolean gap = false;
        for (int i = 0; i < text.length();) {
            int cp = text.codePointAt(i);
            if (space(cp)) gap = key.length() > 0;
            else {
                if (gap) key.append(' ');
                key.appendCodePoint(cp);
                gap = false;
            }
            i += Character.charCount(cp);
        }
        return key.toString();
    }
    private static String clip(String text) {
        if (text.codePointCount(0, text.length()) <= MAX_WORDS) return text;
        return clean(text.substring(0, text.offsetByCodePoints(0, MAX_WORDS - 1))) + "…";
    }
    private static boolean space(int codepoint) {
        return Character.isWhitespace(codepoint) || Character.isSpaceChar(codepoint) || codepoint == 0x85;
    }
    private static String clean(String text) {
        int start = 0, end = text.length();
        while (start < end && space(text.codePointAt(start))) start += Character.charCount(text.codePointAt(start));
        while (end > start && space(text.codePointBefore(end))) end -= Character.charCount(text.codePointBefore(end));
        return text.substring(start, end).replace("\r\n", "\n");
    }
    private static String draftKey(String owner, String session) {
        return owner.isEmpty() || session.isEmpty() ? "" : owner + "/" + session;
    }
    private void toast(String text) { Toast.makeText(activity, text, Toast.LENGTH_SHORT).show(); }
    private String t(String en, String zh) { return ui.t(en, zh); }
}
