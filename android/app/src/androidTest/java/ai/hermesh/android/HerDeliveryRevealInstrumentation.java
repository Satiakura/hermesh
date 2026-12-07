package ai.hermesh.android;

import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONObject;

import static ai.hermesh.android.HermeshUi.*;

final class HerDeliveryRevealInstrumentation {
    private static final String MACHINE = "fixture-machine", BOT = "fixture-bot", SESSION = "main-before-clear";
    private static final String FILE = "same.txt", CALL = "actual-source", COPY = "Same caption";
    private static final String HASH = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String OTHER_HASH = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final HerReplyDraft.Target TARGET = target(SESSION);

    static void verify(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        JSONObject version = metadata(HASH).put("session_id", SESSION).put("call_id", CALL);
        JSONObject sentFile = new JSONObject().put("name", FILE);
        HerDeliveryPreview.Ref selected = HerDeliveryPreview.fromVersion(BOT, sentFile, version);
        HerDeliveryPreview.Ref cleared = HerDeliveryPreview.fromVersion(BOT, sentFile,
                new JSONObject(version.toString()).put("session_id", "cleared-session"));
        HerDeliveryPreview.Ref emptyCall = HerDeliveryPreview.fromVersion(BOT, sentFile,
                new JSONObject(version.toString()).put("call_id", ""));
        require(selected != null && cleared != null && emptyCall != null, "Fixture contains verified sent versions");
        List<HerPage.Line> latest = messages("near-identical", HASH);
        List<HerPage.Line> intermediate = messages(CALL, OTHER_HASH);
        List<HerPage.Line> exact = messages(CALL, HASH);
        require(latest.size() == 1 && intermediate.size() == 1 && exact.size() == 1
                && exact.get(0).files().size() == 1, "Fixture uses the real sent file transcript projection");
        JSONArray records = new JSONArray();
        for (int i = 0; i < 100; i++) records.put(new JSONObject());
        JSONObject earlier = new JSONObject().put("items", records).put("before", "i20");
        require(HerService.revealHistoryPage(earlier, "i120")
                && !HerService.revealHistoryPage(earlier, "i20")
                && !HerService.revealHistoryPage(earlier, "agent/i120")
                && !HerService.revealHistoryPage(earlier.put("before", "i100"), "i120")
                && !HerService.revealHistoryPage(new JSONObject().put("before", "i20"), "i120")
                && HerService.revealHistoryPage(new JSONObject().put("items", records), "i100"),
                "Accept only a contiguous earlier main page, including the terminal page");
        AtomicReference<HerDeliveryNavigation.Transcript> state = new AtomicReference<>(
                new HerDeliveryNavigation.Transcript(TARGET, latest, "p1"));
        AtomicReference<Consumer<Boolean>> returned = new AtomicReference<>();
        AtomicReference<Dialog> detail = new AtomicReference<>(), chat = new AtomicReference<>();
        AtomicReference<TextView> action = new AtomicReference<>();
        AtomicReference<ScrollView> scroll = new AtomicReference<>();
        AtomicReference<View> origin = new AtomicReference<>(), other = new AtomicReference<>();
        AtomicInteger invalid = new AtomicInteger(), revealed = new AtomicInteger(), unavailable = new AtomicInteger();
        List<String> requests = new ArrayList<>();
        HerDeliveryNavigation navigation = new HerDeliveryNavigation(state::get, (scope, cursor, complete) -> {
            require(TARGET.equals(scope), "Earlier pages use the exact owner, device, host, bot, and session");
            requests.add(cursor);
            returned.set(complete);
            return true;
        }, () -> detail.get().dismiss(), anchor -> {
            List<HerPage.Line> rows = state.get().rows();
            int row = HerDeliveryNavigation.row(rows, anchor.file());
            require(row == 1 && rows.get(row).equals(exact.get(0)), "Only the exact version and call become the anchor");
            HerPage.revealMessageRow(ui, scroll.get(), origin.get(), ui.t("Original file message", "文件的原消息"));
            revealed.incrementAndGet();
        }, unavailable::incrementAndGet);

        try {
            test.runOnMainSync(() -> {
                LinearLayout timeline = ui.column();
                for (int i = 0; i < 20; i++) ui.add(timeline, ui.text("Earlier entry", 14, INK, false), MATCH, 48);
                other.set(ui.text(COPY, 14, INK, false));
                origin.set(ui.text(COPY, 14, INK, false));
                ui.add(timeline, other.get(), MATCH, 48);
                ui.add(timeline, origin.get(), MATCH, 48);
                scroll.set(ui.scroll(timeline));
                chat.set(new Dialog(activity));
                chat.get().setContentView(scroll.get());
                chat.get().getWindow().setLayout(ui.dp(320), ui.dp(340));
                chat.get().show();

                require(HerWorkspacePanel.deliveryRevealAction(ui, MACHINE, BOT, SESSION, cleared,
                        () -> true, navigation::show, invalid::incrementAndGet) == null
                        && HerWorkspacePanel.deliveryRevealAction(ui, MACHINE, "other-bot", SESSION, selected,
                            () -> true, navigation::show, invalid::incrementAndGet) == null
                        && HerWorkspacePanel.deliveryRevealAction(ui, MACHINE, BOT, SESSION, emptyCall,
                            () -> true, navigation::show, invalid::incrementAndGet) == null,
                        "Cleared conversations, other bots, and versions without source IDs offer no action");
                detail.set(new Dialog(activity));
                action.set(HerWorkspacePanel.deliveryRevealAction(ui, MACHINE, BOT, SESSION, selected,
                        () -> detail.get().isShowing(), navigation::show, invalid::incrementAndGet));
                require(action.get() != null && action.get().getText().toString().equals(
                        ui.t("Show in conversation", "在对话中查看")), "Current sent version offers an actual action");
                detail.get().setContentView(action.get());
                detail.get().show();
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(action.get().isShown() && action.get().performClick() && !detail.get().isShowing()
                        && revealed.get() == 0 && requests.equals(List.of("p1")), "Tap opens the chat and starts with its saved cursor");
                state.set(new HerDeliveryNavigation.Transcript(TARGET, intermediate, "p2"));
                returned.get().accept(true);
                require(revealed.get() == 0 && requests.equals(List.of("p1", "p2")),
                        "Do not reveal the same file name, another version, or another delivery of the same bytes");
                state.set(new HerDeliveryNavigation.Transcript(TARGET, List.of(intermediate.get(0), exact.get(0)), ""));
                returned.get().accept(true);
                require(revealed.get() == 1 && scroll.get().getScrollY() > 0 && origin.get().isActivated()
                        && !other.get().isActivated(), "Scroll to and mark only the verified original row");

                state.set(new HerDeliveryNavigation.Transcript(TARGET, latest, "old"));
                detail.get().show();
                require(action.get().performClick() && requests.equals(List.of("p1", "p2", "old")), "Start a new paging attempt");
                state.set(new HerDeliveryNavigation.Transcript(target("new-main"), exact, "fresh"));
                returned.get().accept(true);
                require(revealed.get() == 1 && unavailable.get() == 0 && requests.size() == 3,
                        "A late old-main page cannot scroll the cleared or replaced conversation");
                require(action.get().performClick() && requests.size() == 3 && invalid.get() == 0,
                        "A detached file action does not run");

                state.set(new HerDeliveryNavigation.Transcript(TARGET, latest, "repeated"));
                detail.get().show();
                require(action.get().performClick(), "Retry from an explicit new tap");
                returned.get().accept(true);
                require(unavailable.get() == 1 && requests.equals(List.of("p1", "p2", "old", "repeated")),
                        "Stop on a repeated cursor and explain that the source is unavailable");

                requests.clear();
                state.set(new HerDeliveryNavigation.Transcript(TARGET, latest, "bounded-0"));
                detail.get().show();
                require(action.get().performClick(), "Start a bounded search");
                for (int i = 1; i <= HerDeliveryNavigation.MAX_HISTORY_PAGES; i++) {
                    state.set(new HerDeliveryNavigation.Transcript(TARGET, latest, "bounded-" + i));
                    returned.get().accept(true);
                }
                require(requests.size() == 50 && unavailable.get() == 2 && revealed.get() == 1,
                        "Stop after the same 50 earlier pages as iPhone even if more history exists");
            });
        } finally {
            test.runOnMainSync(() -> {
                if (detail.get() != null) detail.get().dismiss();
                if (chat.get() != null) chat.get().dismiss();
            });
        }
    }

    private static HerReplyDraft.Target target(String session) {
        return new HerReplyDraft.Target("fixture-owner", "fixture-device", MACHINE, "", BOT, "", session);
    }

    private static JSONObject metadata(String hash) throws Exception {
        return new JSONObject().put("path", "/workspace/" + FILE).put("sha256", hash).put("size", 4)
                .put("mime_type", "text/plain").put("snapshot", "/her/bots/" + BOT + "/sent/" + hash + "/" + FILE);
    }

    private static List<HerPage.Line> messages(String call, String hash) throws Exception {
        JSONObject send = new JSONObject().put("type", "tool_call").put("name", "send_to_user").put("id", call)
                .put("arguments", new JSONObject().put("type", "attachment").put("text", COPY));
        JSONObject assistant = new JSONObject().put("type", "message").put("message_id", "assistant-" + call)
                .put("message", new JSONObject().put("role", "assistant").put("content", new JSONArray().put(send)));
        JSONObject receipt = new JSONObject().put("type", "tool_result").put("call_id", call)
                .put("result", new JSONObject().put("is_error", false)
                        .put("details", new JSONObject().put("files", new JSONArray().put(metadata(hash)))));
        return HerPage.transcriptRows(new JSONObject().put("bot", new JSONObject().put("id", BOT))
                .put("snapshot", new JSONObject().put("session", new JSONObject().put("session_id", SESSION))
                        .put("transcript", new JSONObject().put("items", new JSONArray().put(assistant).put(receipt)))));
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
