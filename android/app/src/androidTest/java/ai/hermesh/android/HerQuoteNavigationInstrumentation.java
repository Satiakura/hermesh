package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

import static ai.hermesh.android.HermeshUi.*;

final class HerQuoteNavigationInstrumentation {
    private static final String SOURCE = "source-message", DECOY = "different-message", PHRASE = "exact marked words";
    private static final String ORIGINAL = "Before the quote\n" + PHRASE + "\nAfter the quote";
    private record Bubble(LinearLayout view, TextView words, List<View> chips) {}

    static void verify(Instrumentation test, Activity activity) throws Exception {
        JSONArray items = new JSONArray().put(message(DECOY, ORIGINAL)).put(message(SOURCE, ORIGINAL));
        for (int i = 0; i < 20; i++) items.put(message("padding-" + i, "A separate message " + i));
        items.put(message("partial", "Partial reply", resource(SOURCE, PHRASE, true, true, true)))
                .put(message("whole", "Full reply", resource(SOURCE, ORIGINAL, true, false, false)))
                .put(message("missing", "Missing source", resource("earlier-id", PHRASE, true, true, false)))
                .put(message("wrong-author", "Wrong author", resource(SOURCE, PHRASE, false, true, false)));
        JSONObject snapshot = new JSONObject().put("session", new JSONObject().put("session_id", "native-main"))
                .put("transcript", new JSONObject().put("items", items));
        List<HerPage.Line> rows = HerPage.transcriptRows(new JSONObject().put("snapshot", snapshot)
                .put("bot", new JSONObject().put("id", "her")));
        require(rows.size() == 26 && rows.get(22).sentQuote().size() == 1, "Render actual normalized Her quote resources");

        HermeshUi ui = new HermeshUi(activity);
        HerReplyDraft.Target scope = new HerReplyDraft.Target("owner", "phone", "computer", "", "her", "", "native-main");
        HerReplyDraft.Target superseded = new HerReplyDraft.Target("owner", "phone", "computer", "", "her", "", "new-main");
        AtomicReference<HerReplyDraft.Target> current = new AtomicReference<>(scope);
        AtomicReference<ScrollView> scroll = new AtomicReference<>();
        AtomicReference<AlertDialog> dialog = new AtomicReference<>();
        AtomicReference<HerQuoteNavigation> navigation = new AtomicReference<>();
        List<Bubble> bubbles = new ArrayList<>();
        List<String> notices = new ArrayList<>();
        try {
            test.runOnMainSync(() -> {
                LinearLayout column = ui.column();
                scroll.set(ui.scroll(column));
                navigation.set(new HerQuoteNavigation(ui, scroll.get(), current::get, () -> true, notices::add));
                for (HerPage.Line row : rows) {
                    LinearLayout bubble = ui.column();
                    TextView words = ui.text(row.text(), 15, INK, false);
                    List<View> chips = new ArrayList<>();
                    for (HerReplyDraft.Quote quote : row.sentQuote()) {
                        View chip = navigation.get().panel(row, quote);
                        chips.add(chip);
                        ui.add(bubble, chip, MATCH, WRAP);
                    }
                    ui.add(bubble, words, MATCH, 65);
                    ui.add(column, bubble, MATCH, WRAP);
                    navigation.get().register(row, bubble, words);
                    bubbles.add(new Bubble(bubble, words, chips));
                }
                AlertDialog shown = new AlertDialog.Builder(activity).setTitle("Quote navigation fixture")
                        .setView(scroll.get()).setPositiveButton(android.R.string.ok, null).create();
                dialog.set(shown);
                shown.show();
                shown.getWindow().setLayout(ui.dp(330), ui.dp(420));
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                ScrollView viewport = scroll.get();
                viewport.scrollTo(0, 20_000);
                int bottom = viewport.getScrollY();
                require(bottom > ui.dp(450), "The original starts outside the visible reply area.");
                click(bubbles.get(22));
                Spanned marked = (Spanned) bubbles.get(1).words.getText();
                BackgroundColorSpan[] highlights = marked.getSpans(0, marked.length(), BackgroundColorSpan.class);
                require(viewport.getScrollY() < bottom && highlights.length == 1
                                && PHRASE.contentEquals(marked.subSequence(marked.getSpanStart(highlights[0]), marked.getSpanEnd(highlights[0])))
                                && flashes(bubbles.get(0).words) == 0,
                        "Tap the mark to scroll to the exact earlier ID and highlight only the selected phrase, even with identical text elsewhere.");
                click(bubbles.get(23));
                require(bubbles.get(1).view.isActivated() && !bubbles.get(0).view.isActivated() && flashes(bubbles.get(1).words) == 0,
                        "Tapping a whole quote marks the same original bubble and clears the former word highlight.");
                viewport.scrollTo(0, 20_000);
                click(bubbles.get(24));
                click(bubbles.get(25));
                require(viewport.getScrollY() == bottom && notices.equals(List.of(
                                ui.t("The original message isn’t loaded. Try loading earlier messages.", "原消息尚未加载。请尝试加载更早消息。"),
                                ui.t("The original message isn’t loaded. Try loading earlier messages.", "原消息尚未加载。请尝试加载更早消息。"))),
                        "Missing history and wrong author leave the viewport alone and explain the original is unavailable.");
                current.set(superseded);
                click(bubbles.get(22));
                require(viewport.getScrollY() == bottom && notices.size() == 2 && flashes(bubbles.get(1).words) == 0,
                        "A quote panel captured in the previous conversation cannot jump after a main-chat change.");
            });
        } finally {
            test.runOnMainSync(() -> {
                if (navigation.get() != null) navigation.get().clear();
                if (dialog.get() != null) dialog.get().dismiss();
            });
        }
    }

    private static JSONObject message(String id, String text, String... quotes) throws Exception {
        JSONArray blocks = new JSONArray().put(new JSONObject().put("type", "text").put("text", text));
        for (String quote : quotes) blocks.put(new JSONObject().put("type", "text").put("text", quote));
        return new JSONObject().put("type", "message").put("message_id", id)
                .put("message", new JSONObject().put("role", "user").put("content", blocks));
    }

    private static String resource(String ref, String text, boolean own, boolean partial, boolean mark) {
        return "<resource uri=\"her-reply:" + ref + "\">\n" + (mark ? "A note on" : "Replying to")
                + " this earlier message of " + (own ? "mine" : "yours") + ", quoted in " + (partial ? "part:" : "full:")
                + "\n> " + text.replace("\n", "\n> ") + (mark ? "\nMy note: fixture" : "") + "\n</resource>";
    }

    private static int flashes(TextView view) {
        CharSequence text = view.getText();
        return text instanceof Spanned span ? span.getSpans(0, span.length(), BackgroundColorSpan.class).length : 0;
    }

    private static void click(Bubble row) {
        require(row.chips.size() == 1 && row.chips.get(0).performClick(), "Expected a clickable quote.");
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
