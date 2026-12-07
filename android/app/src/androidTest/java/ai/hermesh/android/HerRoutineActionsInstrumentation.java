package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

import static ai.hermesh.android.HerService.RoutineAction.*;

final class HerRoutineActionsInstrumentation {
    private static final String MACHINE = "routine-action-machine", BOT = "routine-action-bot";
    private static final String TASK = "routine-action-task", TITLE = "Fixture timed note";
    private static final String FIRST = "2026-12-04T10:59:00Z", SECOND = "2026-12-04T11:09:00Z";
    private static final String PREFS = "her-routine-action-fixture";
    private record Task(JSONObject bot, JSONObject reply, JSONObject summary) {}

    static void verify(Instrumentation test, Activity activity) throws Exception {
        Task active = task("active", null, FIRST);
        Task changedIdle = task("active", false, SECOND);
        Task running = task("active", true, SECOND);
        Task pausedWhileRunning = task("paused", true, SECOND);
        Task finished = task("finished", false, SECOND);
        require(HerService.canPerformRoutineAction(active.summary, RUN_NOW)
                        && !HerService.canPerformRoutineAction(running.summary, RUN_NOW)
                        && !HerService.canPerformRoutineAction(pausedWhileRunning.summary, RUN_NOW)
                        && HerService.canPerformRoutineAction(pausedWhileRunning.summary, RESUME)
                        && !HerService.canPerformRoutineAction(active.summary, RESUME)
                        && !HerService.canPerformRoutineAction(finished.summary, RESUME)
                        && HerService.canPerformRoutineAction(finished.summary, RUN_NOW),
                "Only idle saved tasks can be run manually; only paused schedules can be resumed");

        JSONObject request = HerService.routineActionRequest(RESUME, "owner-fixture", "device-fixture",
                MACHINE, BOT, TASK, "routine-lease", "zh-CN", "paused", SECOND);
        require(request.length() == 9 && "owner-fixture".equals(request.opt("owner"))
                        && "device-fixture".equals(request.opt("device")) && MACHINE.equals(request.opt("machine"))
                        && BOT.equals(request.opt("bot")) && TASK.equals(request.opt("routine"))
                        && "routine-lease".equals(request.opt("connection")) && "zh-CN".equals(request.opt("locale"))
                        && "paused".equals(request.opt("expectedState")) && SECOND.equals(request.opt("lastStarted")),
                "The adapter receives only the confirmed state and exact scope");
        JSONObject runReceipt = new JSONObject().put("routine", TASK).put("runRequested", true);
        JSONObject resumeReceipt = new JSONObject().put("routine", TASK).put("resumeRequested", true);
        require(HerService.routineActionConfirmed(runReceipt, TASK, RUN_NOW)
                        && !HerService.routineActionConfirmed(runReceipt, TASK, RESUME)
                        && HerService.routineActionConfirmed(resumeReceipt, TASK, RESUME),
                "An adapter acknowledgment cannot be used for a different operation");

        HermeshUi ui = new HermeshUi(activity);
        JSONObject machine = new JSONObject().put("machineId", MACHINE).put("online", true)
                .put("her", new JSONObject().put("methods", new JSONArray().put("bots/routine")
                        .put(RUN_NOW.method).put(RESUME.method)));
        SharedPreferences preferences = activity.getSharedPreferences(PREFS, Activity.MODE_PRIVATE);
        require(preferences.edit().clear().commit(), "The isolated consent fixture is ready");
        HerSharingConsent sharing = new HerSharingConsent(activity, ui, preferences);
        String runNow = ui.t("Run now", "立即运行"), resume = ui.t("Resume schedule", "恢复计划");
        String workspaceTitle = ui.t("Workspace details", "工作区详情");
        String runTitle = ui.t("Run this scheduled task now?", "立即运行此定时任务？");
        String resumeTitle = ui.t("Resume this schedule?", "恢复此定时计划？");
        String sharingTitle = ui.t("Share data with third-party AI?", "要与第三方 AI 分享数据吗？");
        String runWaiting = ui.t("Run requested. Waiting for the task to update.", "已请求运行，正在等待任务状态更新。");
        String activeSchedule = ui.t("The schedule is active.", "定时计划已启用。");
        String check = ui.t("Check task status", "查看任务状态");
        AtomicReference<Task> current = new AtomicReference<>(active);
        AtomicReference<HerService.SettingsResult> pending = new AtomicReference<>();
        List<HerService.RoutineAction> sent = new ArrayList<>();
        JSONObject snapshot = new JSONObject();
        HerService service = new HerService(ignored -> {});
        HerDeliveryPreview preview = new HerDeliveryPreview(activity, ui, service, () -> "");
        AtomicReference<HerWorkspacePanel> workspace = new AtomicReference<>();
        test.runOnMainSync(() -> workspace.set(new HerWorkspacePanel(activity, ui, service, machine, active.bot, snapshot,
                (m, b, cue) -> { throw new AssertionError("Schedule controls must not send an arbitrary prompt"); }, preview,
                service::readEarlierAgentSteps, service::agentHistoryConnected, service::prepareRoutineStop,
                (m, b, read, routine, cursor, complete) -> {
                    require(MACHINE.equals(m) && BOT.equals(b) && TASK.equals(routine)
                                    && read == HerService.WorkspaceRead.ROUTINE,
                            "Readback stays on the exact task");
                    complete.complete(current.get().reply, null);
                }, (m, b, r, run) -> null, (m, b, routine, action) -> {
                    require(MACHINE.equals(m) && BOT.equals(b) && TASK.equals(routine) && action != STOP,
                            "Only the selected task and action can be offered");
                    return result -> {
                        require(pending.compareAndSet(null, result), "Only one routine action is in flight");
                        sent.add(action);
                        return true;
                    };
                }, sharing)));
        HerWorkspacePanel panel = workspace.get();
        try {
            test.runOnMainSync(() -> {
                panel.show();
                click(ui.t("Scheduled tasks", "定时任务"));
                click(TITLE);
                require(find(runNow) != null && find(resume) == null, "Active idle task offers Run now");
            });
            pressDialog(test, workspaceTitle, runNow, false);
            test.runOnMainSync(() -> publish(panel, current, changedIdle, machine, snapshot));
            pressDialog(test, runTitle, runNow, false);
            test.waitForIdleSync();
            test.runOnMainSync(() -> require(sent.isEmpty() && find(sharingTitle) == null,
                    "A new run marker invalidates old confirmation"));
            pressDialog(test, workspaceTitle, runNow, false);
            pressDialog(test, runTitle, runNow, false);
            pressDialog(test, sharingTitle, ui.t("Don’t allow", "不允许"), false);
            test.waitForIdleSync();
            test.runOnMainSync(() -> require(sent.isEmpty() && preferences.getAll().isEmpty(),
                    "Denying AI sharing does not run the task or save consent"));
            pressDialog(test, workspaceTitle, runNow, false);
            pressDialog(test, runTitle, runNow, true);
            pressDialog(test, sharingTitle, ui.t("Allow AI sharing", "允许向 AI 分享数据"), false);
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(sent.equals(List.of(RUN_NOW)), "One approved confirmation issues one run request");
                pending.getAndSet(null).complete(null, "deadline_exceeded");
                require(find(runNow) == null && find(check) != null && sent.size() == 1,
                        "A timeout does not retry and asks for authoritative status");
                click(check);
                require(sent.size() == 1 && find(runNow) != null, "An unchanged readback allows a new explicit confirmation");
                publish(panel, current, active, machine, snapshot);
            });
            pressDialog(test, workspaceTitle, runNow, false);
            pressDialog(test, runTitle, runNow, true);
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(sent.equals(List.of(RUN_NOW, RUN_NOW)), "Retry requires a new confirmation");
                pending.getAndSet(null).complete(runReceipt, null);
                require(find(runWaiting) != null && find(ui.t("The task is now running.", "任务正在运行。")) == null,
                        "A receipt does not assert the task started");
                publish(panel, current, running, machine, snapshot);
                require(find(ui.t("The task is now running.", "任务正在运行。")) != null && find(runNow) == null,
                        "Only the fresh running status confirms that a run is under way");
                publish(panel, current, pausedWhileRunning, machine, snapshot);
                require(find(resume) != null && find(runNow) == null, "A paused running task offers only Resume schedule");
            });
            pressDialog(test, workspaceTitle, resume, false);
            pressDialog(test, resumeTitle, resume, true);
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(sent.equals(List.of(RUN_NOW, RUN_NOW, RESUME)), "Resume dispatches only its own operation");
                pending.getAndSet(null).complete(resumeReceipt, null);
                require(find(activeSchedule) == null, "Resume acknowledgment does not change the displayed schedule");
                publish(panel, current, running, machine, snapshot);
                require(find(activeSchedule) != null && find(resume) == null && sent.size() == 3,
                        "Only the live active schedule confirms resume; it sends no run request");
            });
        } finally {
            test.runOnMainSync(() -> {
                panel.dismiss();
                preview.close();
                service.close();
            });
            activity.deleteSharedPreferences(PREFS);
        }
    }

    private static Task task(String state, Boolean running, String started) throws Exception {
        JSONObject row = new JSONObject().put("id", TASK).put("name", TITLE).put("state", state)
                .put("last_run", new JSONObject().put("started", started));
        if (running != null) row.put("running", running);
        return new Task(new JSONObject().put("id", BOT).put("default", true).put("routines", new JSONArray().put(row)),
                new JSONObject().put("routine", new JSONObject().put("summary", row)), row);
    }

    private static void publish(HerWorkspacePanel panel, AtomicReference<Task> current, Task task,
                                JSONObject machine, JSONObject snapshot) {
        current.set(task);
        panel.update(machine, task.bot, snapshot);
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
        if (!view.isShown()) return null;
        if (view instanceof TextView label && text.contentEquals(label.getText())) return view;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View found = find(group.getChildAt(i), text);
            if (found != null) return found;
        }
        return null;
    }

    private static View action(String label) {
        View view = find(label);
        while (view != null && !view.isClickable()) view = view.getParent() instanceof View parent ? parent : null;
        require(view != null, "Missing action: " + label);
        return view;
    }

    private static void click(String label) { require(action(label).performClick(), "Click: " + label); }

    // The task action and its confirmation have identical labels. Wait for the
    // focused dialog so the fixture can never tap the button underneath it.
    private static void pressDialog(Instrumentation test, String title, String label, boolean twice) {
        long deadline = SystemClock.uptimeMillis() + 3000;
        boolean[] pressed = {false};
        do {
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                for (View root : WindowInspector.getGlobalWindowViews()) {
                    if (!root.hasWindowFocus() || find(root, title) == null) continue;
                    View button = find(root, label);
                    if (button == null || !button.isClickable()) continue;
                    require(button.performClick(), "Confirm: " + label);
                    if (twice) button.performClick();
                    pressed[0] = true;
                    break;
                }
            });
            if (pressed[0]) return;
            SystemClock.sleep(16);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Missing action in “" + title + "”: " + label);
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
