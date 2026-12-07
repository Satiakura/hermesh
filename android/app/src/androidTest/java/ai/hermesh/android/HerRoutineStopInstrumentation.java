package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.TextView;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

final class HerRoutineStopInstrumentation {
    private static final String MACHINE = "routine-machine", BOT = "routine-assistant";
    private static final String TASK = "routine-verified", TITLE = "Morning fixture";

    static void verify(Instrumentation test, Activity activity) throws Exception {
        JSONObject receipt = new JSONObject().put("routine", TASK).put("stopRequested", true);
        JSONObject wrong = new JSONObject().put("routine", "other-routine").put("stopRequested", true);
        JSONObject request = HerService.routineStopRequest("owner-fixture", "device-fixture",
                MACHINE, BOT, TASK, "live-bot-subscription", "zh-CN");
        require(request.length() == 7 && "owner-fixture".equals(request.optString("owner"))
                        && "device-fixture".equals(request.optString("device"))
                        && MACHINE.equals(request.optString("machine")) && BOT.equals(request.optString("bot"))
                        && TASK.equals(request.optString("routine"))
                        && "live-bot-subscription".equals(request.optString("connection"))
                        && "zh-CN".equals(request.optString("locale"))
                        && !request.has("enabled") && !request.has("runId"),
                "Stop uses a scoped live lease without changing the schedule");
        require(HerService.routineStopConfirmed(receipt, TASK) && !HerService.routineStopConfirmed(wrong, TASK),
                "Only the exact acknowledged stop is accepted");

        HermeshUi ui = new HermeshUi(activity);
        String stop = ui.t("Stop current run", "停止当前运行"), pause = ui.t("Pause task", "暂停任务");
        String confirmTitle = ui.t("Stop the current run?", "停止当前运行？");
        JSONObject machine = new JSONObject().put("machineId", MACHINE).put("online", true)
                .put("her", new JSONObject().put("methods", new JSONArray()
                        .put("bots/routine").put(HerService.PAUSE_ROUTINE).put(HerService.STOP_ROUTINE)));
        JSONObject first = bot(true, "2026-12-04T10:59:00Z");
        JSONObject ended = bot(false, "2026-12-04T10:59:00Z");
        JSONObject second = bot(true, "2026-12-04T11:09:00Z");
        JSONObject third = bot(true, "2026-12-04T11:19:00Z");
        JSONObject snapshot = new JSONObject();
        AtomicInteger sent = new AtomicInteger();
        AtomicReference<HerService.SettingsResult> pending = new AtomicReference<>();
        HerService service = new HerService(state -> {});
        HerDeliveryPreview preview = new HerDeliveryPreview(activity, ui, service, () -> "");
        AtomicReference<HerWorkspacePanel> view = new AtomicReference<>();
        test.runOnMainSync(() -> view.set(new HerWorkspacePanel(activity, ui, service, machine, first, snapshot,
                (m, b, cue) -> { throw new AssertionError("Stopping a run must not send a draft"); }, preview,
                service::readEarlierAgentSteps, service::agentHistoryConnected, (m, b, routine) -> {
                    require(MACHINE.equals(m) && BOT.equals(b) && TASK.equals(routine), "Stop targets only the selected routine");
                    return result -> {
                        require(pending.compareAndSet(null, result), "Only one stop is in flight");
                        sent.incrementAndGet();
                        return true;
                    };
                })));
        HerWorkspacePanel panel = view.get();
        try {
            test.runOnMainSync(() -> {
                panel.show();
                click(ui.t("Scheduled tasks", "定时任务"));
                click(TITLE);
                require(find(stop) != null && find(pause) != null, "Stop and Pause must remain distinct actions");
                click(stop);
                require(find(confirmTitle) != null && find(ui.t(
                        TITLE + "\n\nThe computer will stop whichever run of this task is still active when it handles the request. The schedule stays unchanged.",
                        TITLE + "\n\n电脑会在收到请求后停止此任务届时仍在进行的运行。定时计划保持不变。")) != null,
                        "Confirmation explains which active run stops and that the schedule stays unchanged");
                click(activity.getString(android.R.string.cancel));
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(sent.get() == 0, "Cancel does not send a request");
                click(stop);
                panel.update(machine, second, snapshot);
                click(stop);
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(sent.get() == 0 && find(confirmTitle) == null, "A changed run needs a new confirmation");
                panel.update(machine, first, snapshot);
                click(stop);
                View positive = clickable(find(stop));
                require(positive.performClick(), "Confirm stopping the active run");
                positive.performClick();
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(sent.get() == 1 && find(ui.t("Requesting stop…", "正在请求停止…")) != null,
                        "Repeated taps send exactly one stop for that confirmation");
                pending.getAndSet(null).complete(receipt, null);
                require(find(ui.t("Stop requested. Waiting for the task to update.", "已请求停止，正在等待任务状态更新。")) != null
                                && find(pause) != null && find(stop) == null,
                        "An acknowledgment does not claim the run ended or pause the schedule");
                panel.update(machine, ended, snapshot);
                require(find(ui.t("The task is no longer running.", "此任务当前没有运行。")) != null
                                && find(pause) != null && find(stop) == null,
                        "Live readback reports the finished run while the schedule stays enabled");
                panel.update(machine, third, snapshot);
                click(stop);
                click(stop);
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(sent.get() == 2, "A later active run can be stopped only by explicit confirmation");
                pending.getAndSet(null).complete(null, "deadline_exceeded");
                require(sent.get() == 2 && find(stop) == null && find(pause) != null && find(ui.t(
                                "Could not confirm the stop. Check the latest task status before trying again.",
                                "无法确认是否已停止，请先查看最新任务状态再重试。")) != null,
                        "An unconfirmed response does not resend, disable the schedule, or claim completion");
            });
        } finally {
            test.runOnMainSync(() -> {
                panel.dismiss();
                preview.close();
                service.close();
            });
        }
    }

    private static JSONObject bot(boolean running, String started) throws Exception {
        JSONObject routine = new JSONObject().put("id", TASK).put("name", TITLE).put("state", "active")
                .put("running", running).put("last_run", new JSONObject().put("started", started));
        return new JSONObject().put("id", BOT).put("default", true).put("routines", new JSONArray().put(routine));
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
        if (view instanceof TextView label && text.contentEquals(label.getText())) return view;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View found = find(group.getChildAt(i), text);
            if (found != null) return found;
        }
        return null;
    }

    private static View clickable(View view) {
        while (view != null && !view.isClickable()) view = view.getParent() instanceof View parent ? parent : null;
        return view;
    }

    private static void click(String label) {
        View action = clickable(find(label));
        require(action != null && action.performClick(), "Missing action: " + label);
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
