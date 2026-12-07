package ai.hermesh.android;

import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

import static ai.hermesh.android.HermeshUi.*;

final class HerRoutineRevealInstrumentation {
    private static final String MACHINE = "reveal-machine", BOT = "reveal-bot", TASK = "reveal-task";
    private static final String RUN = "delivered-run", QUIET = "quiet-run", CALL = "actual-delivery", DECOY = "newer-delivery";
    private static final String COPY = "A report with the same words";

    static void verify(Instrumentation test, Activity activity) throws Exception {
        JSONArray items = new JSONArray()
                .put(mail("letter-quiet", TASK, QUIET)).put(assistant("a-quiet", "older-exact"))
                .put(result("older-exact", false)).put(end("end-quiet"))
                .put(mail("letter", TASK, RUN)).put(assistant("a-failed", "failed-call")).put(result("failed-call", true))
                .put(assistant("a", CALL)).put(result(CALL, false)).put(end("end-current"))
                .put(mail("letter-later", "other-task", RUN)).put(assistant("a-other-task", DECOY))
                .put(result(DECOY, false)).put(end("end-later"))
                .put(assistant("outside-task", "outside-call")).put(result("outside-call", false))
                .put(mail("letter-both-1", TASK, "ambiguous-run")).put(mail("letter-both-2", TASK, "different-run"))
                .put(assistant("ambiguous-assistant", "ambiguous-call")).put(result("ambiguous-call", false));
        JSONObject before = chat(MACHINE, BOT, "", "", "native-before", items);
        JSONObject after = chat(MACHINE, BOT, "", "", "native-after", items);
        HerPage.RoutineAnchor chosen = HerPage.routineAnchor(before, MACHINE, BOT, TASK, RUN);
        require(chosen != null && CALL.equals(chosen.row())
                        && !chosen.equals(HerPage.routineAnchor(after, MACHINE, BOT, TASK, RUN))
                        && HerPage.routineAnchor(before, "other-machine", BOT, TASK, RUN) == null
                        && HerPage.routineAnchor(before, MACHINE, "other-bot", TASK, RUN) == null
                        && HerPage.routineAnchor(before, MACHINE, BOT, TASK, "ambiguous-run") == null
                        && HerPage.routineAnchor(before, MACHINE, BOT, TASK, "no-such-run") == null
                        && HerPage.routineAnchor(chat(MACHINE, BOT, "a-secondary-task", "other-conversation",
                                "secondary-native", items), MACHINE, BOT, TASK, RUN) == null,
                "Resolve the completed, exact task/run message only from the selected main conversation");
        JSONObject selected = new JSONObject().put("id", TASK).put("name", "Report fixture");
        JSONObject bot = new JSONObject().put("id", BOT).put("default", true)
                .put("routines", new JSONArray().put(selected));
        JSONObject machine = new JSONObject().put("machineId", MACHINE).put("online", true);
        JSONObject basic = new JSONObject().put("routine", selected);
        JSONObject quiet = new JSONObject().put("run", new JSONObject().put("id", QUIET).put("outcome", "quiet"));
        JSONObject delivered = new JSONObject().put("run", new JSONObject().put("id", RUN).put("outcome", "reported")
                .put("delivered", "2026-12-04T11:00:23Z"));
        JSONObject list = new JSONObject().put("runs", new JSONArray().put(quiet.getJSONObject("run"))
                .put(delivered.getJSONObject("run")));

        HermeshUi ui = new HermeshUi(activity);
        String show = ui.t("Show in chat", "在对话中查看");
        String missing = ui.t("This result is not among the loaded messages in this machine’s main conversation. Open it and load earlier messages if needed.",
                "这条结果不在此电脑的主对话已加载的消息中。请打开主对话，必要时加载更早的消息。");
        AtomicReference<JSONObject> live = new AtomicReference<>(before);
        AtomicReference<HerWorkspacePanel> workspace = new AtomicReference<>();
        AtomicReference<Dialog> transcriptDialog = new AtomicReference<>();
        AtomicReference<ScrollView> scroll = new AtomicReference<>();
        Map<String, View> rows = new HashMap<>();
        AtomicInteger jumped = new AtomicInteger();
        HerService service = new HerService(ignored -> {});
        HerDeliveryPreview preview = new HerDeliveryPreview(activity, ui, service, () -> "");
        try {
            test.runOnMainSync(() -> {
                LinearLayout timeline = ui.column();
                for (int i = 0; i < 18; i++) ui.add(timeline, ui.text("Earlier entry", 14, INK, false), MATCH, 48);
                for (HerPage.Line message : HerPage.transcriptRows(before)) {
                    View row = ui.text(message.text(), 14, INK, false);
                    rows.put(message.id(), row);
                    ui.add(timeline, row, MATCH, 48);
                }
                scroll.set(ui.scroll(timeline));
                Dialog parent = new Dialog(activity);
                transcriptDialog.set(parent);
                parent.setContentView(scroll.get());
                parent.getWindow().setLayout(ui.dp(320), ui.dp(340));
                parent.show();
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                HerWorkspacePanel panel = new HerWorkspacePanel(activity, ui, service, machine, bot,
                        new JSONObject(), (m, b, cue) -> { throw new AssertionError("Revealing a result cannot send"); },
                        preview, service::readEarlierAgentSteps, service::agentHistoryConnected, service::prepareRoutineStop,
                        (m, b, type, routine, cursor, complete) -> {
                            require(MACHINE.equals(m) && BOT.equals(b) && TASK.equals(routine), "Routine reads stay in scope");
                            JSONObject reply = switch (type) {
                                case ROUTINE -> basic;
                                case RUNS -> list;
                                case RUN -> QUIET.equals(cursor) ? quiet : RUN.equals(cursor) ? delivered : null;
                                default -> null;
                            };
                            require(reply != null, "Only the chosen routine and run are read");
                            complete.complete(reply, null);
                        }, (m, b, routine, run) -> {
                            HerPage.RoutineAnchor target = HerPage.routineAnchor(live.get(), m, b, routine, run);
                            return target == null ? null : () -> {
                                if (!target.equals(HerPage.routineAnchor(live.get(), m, b, routine, run))) return false;
                                View row = rows.get(target.row());
                                require(row != null, "The revealed result must be actually rendered");
                                workspace.get().dismiss();
                                HerPage.revealRoutineRow(ui, scroll.get(), row);
                                jumped.incrementAndGet();
                                return true;
                            };
                        });
                workspace.set(panel);
                panel.show();
                click(ui.t("Scheduled tasks", "定时任务"));
                click("Report fixture");
                click(ui.t("Nothing to report", "无内容需报告"));
                require(find(show) == null && find(missing) == null, "A run with no delivery marker does not offer a link");
                click(ui.t("Back", "返回"));
                click(ui.t("Reported", "已报告"));
                require(find(show) != null, "The delivered run offers its exact loaded message");
                live.set(after);
                click(show);
                require(jumped.get() == 0 && find(show) == null && find(missing) != null,
                        "A stale anchor stays in Run details and honestly reports the missing loaded result");
                live.set(before);
                click(ui.t("Back", "返回"));
                click(ui.t("Reported", "已报告"));
                click(show);
                require(jumped.get() == 1 && scroll.get().getScrollY() > 0 && rows.get(CALL).isActivated()
                                && !rows.get(DECOY).isActivated(),
                        "The visible chat scrolls to and marks the exact result instead of the newer matching text");
            });
        } finally {
            test.runOnMainSync(() -> {
                if (workspace.get() != null) workspace.get().dismiss();
                if (transcriptDialog.get() != null) transcriptDialog.get().dismiss();
                preview.close();
                service.close();
            });
        }
    }

    private static JSONObject chat(String machine, String bot, String task, String conversation, String session,
                                   JSONArray items) throws Exception {
        return new JSONObject().put("machineId", machine).put("sessionId", task).put("conversation", conversation)
                .put("bot", new JSONObject().put("id", bot).put("default", true))
                .put("snapshot", new JSONObject().put("session", new JSONObject().put("session_id", session))
                        .put("transcript", new JSONObject().put("items", items)));
    }

    private static JSONObject mail(String id, String routine, String run) throws Exception {
        return new JSONObject().put("type", "message").put("message_id", id)
                .put("mail", new JSONObject().put("kind", "routine").put("routine_id", routine)
                        .put("from", new JSONObject().put("id", run)))
                .put("message", new JSONObject().put("role", "user").put("content", new JSONArray()));
    }

    private static JSONObject assistant(String id, String call) throws Exception {
        JSONObject block = new JSONObject().put("type", "tool_call").put("name", "send_to_user").put("id", call)
                .put("arguments", new JSONObject().put("text", COPY));
        return new JSONObject().put("type", "message").put("message_id", id)
                .put("message", new JSONObject().put("role", "assistant").put("content", new JSONArray().put(block)));
    }

    private static JSONObject result(String call, boolean failed) throws Exception {
        return new JSONObject().put("type", "tool_result").put("call_id", call)
                .put("result", new JSONObject().put("call_id", call).put("tool_name", "send_to_user").put("is_error", failed));
    }

    private static JSONObject end(String id) throws Exception {
        return new JSONObject().put("type", "task_end").put("task_id", id).put("outcome", "completed");
    }

    private static View find(String text) {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int i = windows.size() - 1; i >= 0; i--) {
            View found = find(windows.get(i), text);
            if (found != null) return found;
        }
        return null;
    }

    private static View find(View view, String text) {
        if (view instanceof TextView textView && text.contentEquals(textView.getText())) return view;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View found = find(group.getChildAt(i), text);
            if (found != null) return found;
        }
        return null;
    }

    private static void click(String label) {
        View view = find(label);
        while (view != null && !view.isClickable()) view = view.getParent() instanceof View parent ? parent : null;
        require(view != null && view.performClick(), "Missing action: " + label);
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
