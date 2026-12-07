package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.text.Selection;
import android.text.Spannable;
import android.view.ActionMode;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

final class HerQuoteInstrumentation {
    private HerQuoteInstrumentation() {}
    private static final HerReplyDraft.Target MAIN = new HerReplyDraft.Target("owner", "device", "machine", "", "her", "", "native-session");

    static void verify(Instrumentation instrumentation, Activity activity) throws Exception {
        List<HerReplyDraft.Message> messages = transcriptEligibility();
        scopedRequest(messages.get(0), messages.get(1));
        exerciseSelection(instrumentation, activity, messages.get(0), messages.get(1));
    }

    private static List<HerReplyDraft.Message> transcriptEligibility() throws Exception {
        JSONObject state = new JSONObject("""
            {"snapshot":{"transcript":{"items":[
              {"type":"message","message_id":"own.1","message":{"role":"user","content":[
                {"type":"text","text":"My first line.\\r\\nAnd second line."},
                {"type":"text","text":"<resource uri=\\"file:///internal\\">Not shown.</resource>"}
              ]}},
              {"type":"message","message_id":"mail.1","mail":{"kind":"to_user"},"message":{"role":"user","content":[
                {"type":"text","text":"Mail is not an owner quote source."}
              ]}},
              {"type":"message","message_id":"a1","message":{"role":"assistant","content":[
                {"type":"tool_call","id":"delivered.1","name":"send_to_user","arguments":{"text":"Her’s confirmed words."}},
                {"type":"tool_call","id":"pending","name":"send_to_user","arguments":{"text":"Still pending"}},
                {"type":"tool_call","id":"unknown","name":"send_to_user","arguments":{"text":"Missing success"}},
                {"type":"tool_call","id":"question","name":"send_to_user","arguments":{"type":"question","text":"Which one?"}},
                {"type":"tool_call","id":"mismatch","name":"send_to_user","arguments":{"text":"Wrong receipt"}},
                {"type":"tool_call","id":"attachment","name":"send_to_user","arguments":{"type":"attachment","text":"Words with a file"}}
              ]}},
              {"type":"tool_result","call_id":"delivered.1","result":{"call_id":"delivered.1","tool_name":"send_to_user","is_error":false}},
              {"type":"tool_result","call_id":"unknown","result":{"call_id":"unknown","tool_name":"send_to_user"}},
              {"type":"tool_result","call_id":"question","result":{"call_id":"question","tool_name":"send_to_user","is_error":false}},
              {"type":"tool_result","call_id":"mismatch","result":{"call_id":"other","tool_name":"send_to_user","is_error":false}},
              {"type":"tool_result","call_id":"attachment","result":{"call_id":"attachment","tool_name":"send_to_user","is_error":false}}
            ]},"queued":[{"id":"queued.1","message":{"role":"user","content":[{"type":"text","text":"Queued words"}]}}],
            "active_task":{"tools":[{"call_id":"pending"}]}}}
            """);
        List<HerPage.Line> rows = HerPage.transcriptRows(state);
        List<HerReplyDraft.Message> sources = new java.util.ArrayList<>();
        for (HerPage.Line row : rows) if (row.quoteSource() != null) sources.add(row.quoteSource());
        require(rows.size() == 9 && sources.size() == 2 && sources.get(0).own()
                && sources.get(0).words().equals("My first line.\nAnd second line.") && !sources.get(1).own(),
                "only the delivered owner and confirmed plain Her bubbles can be quoted");
        return sources;
    }

    private static void scopedRequest(HerReplyDraft.Message own, HerReplyDraft.Message her) throws Exception {
        HerReplyDraft.Selection reply = HerReplyDraft.selection(MAIN, her, "");
        HerReplyDraft.Selection mark = HerReplyDraft.selection(MAIN, own, "first line").withNote("Can you clarify?");
        List<HerReplyDraft.Selection> quotes = List.of(reply, mark);
        HerReplyDraft.Attempt attempt = HerReplyDraft.Attempt.forSend(null, quotes, "  My draft  ");
        JSONObject request = HerReplyDraft.request(attempt, "connection", "en");
        JSONArray pick = request.getJSONArray("quotes");
        require(attempt.validFor(MAIN) && request.length() == 11 && request.getString("owner").equals("owner")
                && request.getString("device").equals("device") && request.getString("machine").equals("machine")
                && request.getString("session").equals("native-session") && request.getString("conversation").isEmpty()
                && request.getString("text").equals("My draft") && request.getString("connection").equals("connection")
                && pick.getJSONObject(0).length() == 1 && pick.getJSONObject(0).getString("ref").equals(her.ref())
                && pick.getJSONObject(1).length() == 4 && pick.getJSONObject(1).getString("selection").equals("first line")
                && pick.getJSONObject(1).getBoolean("mark") && pick.getJSONObject(1).getString("note").equals("Can you clarify?")
                && !request.toString().contains(her.words()), "native verifies the exact ref and optional excerpt, not client-claimed source flags");
        require(attempt.id().equals(HerReplyDraft.Attempt.forSend(attempt, quotes, "My draft\n").id())
                && !attempt.id().equals(HerReplyDraft.Attempt.forSend(attempt, quotes, "Edited draft").id()),
                "retry IDs belong to the exact draft and ordered quotes");
        HerReplyDraft.Target different = new HerReplyDraft.Target("owner", "device", "machine", "", "her", "", "new-main");
        require(!attempt.validFor(different) && HerReplyDraft.adding(quotes, HerReplyDraft.selection(different, her, "")) == null,
                "a different current native conversation cannot take or overwrite old quotes");
        require(HerReplyDraft.canSend("  ", quotes) && !HerReplyDraft.canSend("  ", List.of(reply))
                && HerReplyDraft.selection(MAIN, own, "a word not in the source") == null,
                "only a mark may be sent alone, and a selected portion must exist in the source");

        HerReplyDraft.Attempt markOnly = HerReplyDraft.Attempt.forSend(null, List.of(mark), " ");
        JSONObject saved = HerService.fields("id", markOnly.id(), "machineId", "machine", "botId", "her",
                "conversation", "native-session", "quotes", new JSONArray(List.of(mark.quote().json())));
        JSONObject receipt = HerService.fields("waiting", saved);
        require(HerService.quotedWaiting(MAIN, markOnly, receipt) == saved
                && "native-session".equals(HerService.waitingConversation(saved, "", "native-session"))
                && HerPage.transcriptRows(HerService.fields("waiting", new JSONArray(List.of(saved)))).get(0).sentQuote().equals(List.of(mark.quote())),
                "a durable mark-only row is visible and stays bound to its canonical main session");
        require("".equals(HerService.waitingConversation(saved, "", "new-main")) && HerService.quotedWaiting(different, markOnly, receipt) == null,
                "an old waiting mark does not follow a replacement main conversation");
        JSONObject changed = new JSONObject(saved.toString());
        changed.getJSONArray("quotes").getJSONObject(0).put("note", "Another note");
        require(HerService.quotedWaiting(MAIN, markOnly, HerService.fields("waiting", changed)) == null,
                "a non-exact waiting quote cannot confirm the attempt");
    }

    private static void exerciseSelection(Instrumentation test, Activity activity, HerReplyDraft.Message own, HerReplyDraft.Message her) {
        AtomicReference<ReplyFixture> fixture = new AtomicReference<>();
        main(test, () -> fixture.set(new ReplyFixture(activity, own, her)));
        ReplyFixture f = fixture.get();
        try {
            main(test, () -> {
                ActionMode toolbar = f.toolbar(f.herView, "confirmed");
                require(toolbar.getMenu().findItem(HerReplyDraft.REPLY) != null && toolbar.getMenu().findItem(HerReplyDraft.WHOLE) != null,
                        "the native selection toolbar exposes selected and whole message reply");
                f.scope++;
                toolbar.getMenu().performIdentifierAction(HerReplyDraft.REPLY, 0);
                require(f.quotes.isEmpty(), "changing conversation invalidates an open selection menu");
                f.toolbar(f.herView, "confirmed").getMenu().performIdentifierAction(HerReplyDraft.REPLY, 0);
                f.toolbar(f.herView, "words").getMenu().performIdentifierAction(HerReplyDraft.WHOLE, 0);
                require(f.quotes.size() == 2 && f.quotes.get(0).excerpt().equals("confirmed")
                        && f.quotes.get(1).excerpt().isEmpty(), "selected and entire replies from the same bubble remain distinct");
                f.toolbar(f.ownView, "second line").getMenu().performIdentifierAction(HerReplyDraft.MARK, 0);
                require(f.mark != null && f.mark.isShowing() && f.quotes.size() == 2,
                        "the owner’s selected words open Mark without adding a chip or sending");
                f.mark.getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
            });
            main(test, () -> {
                require(f.quotes.size() == 2 && !f.mark.isShowing(), "cancel leaves the draft intact");
                f.toolbar(f.ownView, "second line").getMenu().performIdentifierAction(HerReplyDraft.MARK, 0);
                EditText note = (EditText)find(f.mark.getWindow().getDecorView(), view -> view instanceof EditText);
                require(note != null, "the real mark dialog exposes an optional edit field");
                note.setText("Clarify this, please");
                f.mark.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
                require(f.quotes.size() == 3 && f.quotes.get(2).quote().note().equals("Clarify this, please")
                        && f.composer.getText().toString().equals("Keep this draft"), "Done keeps the selected mark and note without changing the composer");
                View remove = find(f.chips.getChildAt(0), view -> view instanceof TextView t
                        && f.ui.t("Remove quote", "移除引用").contentEquals(t.getText()));
                require(remove != null && remove.performClick() && f.quotes.size() == 2
                        && f.quotes.get(0).excerpt().isEmpty() && f.composer.getText().toString().equals("Keep this draft"),
                        "remove clears only its own quote chip");
            });
        } finally {
            main(test, () -> {
                if (f.mark != null) f.mark.dismiss();
                if (f.menu != null) f.menu.finish();
                f.host.dismiss();
            });
        }
    }

    private static final class ReplyFixture {
        final Activity activity;
        final HermeshUi ui;
        final EditText composer;
        final TextView ownView, herView;
        final LinearLayout chips;
        final AlertDialog host;
        int scope = 1;
        AlertDialog mark;
        ActionMode menu;
        List<HerReplyDraft.Selection> quotes = List.of();

        ReplyFixture(Activity activity, HerReplyDraft.Message own, HerReplyDraft.Message her) {
            this.activity = activity;
            ui = new HermeshUi(activity);
            LinearLayout box = ui.column();
            ownView = bubble(own);
            herView = bubble(her);
            box.addView(ownView);
            box.addView(herView);
            chips = ui.column();
            box.addView(chips);
            composer = ui.input("Message Her…", true);
            composer.setText("Keep this draft");
            box.addView(composer);
            host = new AlertDialog.Builder(activity).setTitle("Her quote fixture").setView(box).create();
            host.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
            host.show();
        }

        private TextView bubble(HerReplyDraft.Message source) {
            TextView words = ui.text(source.words(), 15, HermeshUi.INK, false);
            words.setTextIsSelectable(true);
            HerReplyDraft.installSelection(words, ui, source, () -> scope,
                    selected -> keep(HerReplyDraft.selection(MAIN, source, selected)), selected -> {
                        int expected = scope;
                        mark = HerReplyDraft.markDialog(activity, ui, HerReplyDraft.selection(MAIN, source, selected),
                                () -> scope == expected, this::keep);
                    });
            return words;
        }

        ActionMode toolbar(TextView bubble, String words) {
            bubble.requestFocus();
            int start = bubble.getText().toString().indexOf(words);
            Selection.setSelection((Spannable)bubble.getText(), start, start + words.length());
            menu = bubble.startActionMode(bubble.getCustomSelectionActionModeCallback(), ActionMode.TYPE_FLOATING);
            require(menu != null, "a laid-out selectable bubble opens Android's real floating toolbar");
            menu.invalidate();
            return menu;
        }

        private void keep(HerReplyDraft.Selection quote) {
            quotes = HerReplyDraft.adding(quotes, quote);
            renderChips();
        }

        private void renderChips() {
            chips.removeAllViews();
            for (HerReplyDraft.Selection pick : quotes) chips.addView(HerReplyDraft.chip(ui, pick.quote(), true, null, () -> {
                java.util.ArrayList<HerReplyDraft.Selection> remaining = new java.util.ArrayList<>(quotes);
                remaining.remove(pick);
                quotes = List.copyOf(remaining);
                renderChips();
            }));
        }
    }

    private static void main(Instrumentation instrumentation, Runnable work) {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            try { work.run(); } catch (Throwable problem) { failure.set(problem); }
        });
        instrumentation.waitForIdleSync();
        if (failure.get() != null) throw new AssertionError("Her reply UI fixture failed", failure.get());
    }

    private static View find(View view, java.util.function.Predicate<View> wanted) {
        if (wanted.test(view)) return view;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View found = find(group.getChildAt(i), wanted);
            if (found != null) return found;
        }
        return null;
    }

    private static void require(boolean condition, String error) {
        if (!condition) throw new AssertionError(error);
    }
}
