package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static ai.hermesh.android.HerService.RoutineAction.RUN_NOW;
import static ai.hermesh.android.HerService.RoutineAction.STOP;
import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Exercises recovery from the actual run detail shown by a scheduled-task chat source. */
final class HerRoutineRunRecoveryInstrumentation {
    private static final String MACHINE = "fixture-run-computer", BOT = "fixture-run-assistant";
    private static final String TASK = "fixture-recovery-task", RUN = "fixture-failed-run", TITLE = "Fixture recovery task";
    private static final String BEFORE = "2026-12-04T10:59:00Z", AFTER = "2026-12-04T11:09:00Z";

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        String workspace = ui.t("Workspace details", "工作区详情"), detail = ui.t("Run details", "运行详情");
        String retry = ui.t("Run Again", "重新运行"), stop = ui.t("Stop", "停止");
        String stopTitle = ui.t("Stop the current run?", "停止当前运行？");
        String stopConfirm = ui.t("Stop current run", "停止当前运行");
        String retryTitle = ui.t("Run this scheduled task again?", "重新运行此定时任务？");
        String ask = ui.t("Ask Fixture Her to check", "请 Fixture Her 检查");
        String prefs = "fixture-her-run-recovery-consent";
        var preferences = activity.getSharedPreferences(prefs, Context.MODE_PRIVATE);
        require(preferences.edit().clear().putBoolean("accepted", true).commit(), "Fixture sharing consent");
        JSONObject machine = fields("machineId", MACHINE, "online", true, "her", fields("methods",
                new JSONArray().put("bots/routine").put("bots/routine_run").put(STOP.method).put(RUN_NOW.method)));
        JSONObject snapshot = new JSONObject();
        HerService service = new HerService(ignored -> {});
        HerDeliveryPreview preview = new HerDeliveryPreview(activity, ui, service, () -> "");
        var panel = new AtomicReference<HerWorkspacePanel>();
        var response = new AtomicReference<HerService.SettingsResult>();
        List<HerService.RoutineAction> sent = new ArrayList<>();
        List<HerService.WorkspaceRead> reads = new ArrayList<>();
        try {
            onMain(test, () -> {
                HerWorkspacePanel mounted = new HerWorkspacePanel(activity, ui, service, machine, bot(false, BEFORE),
                        snapshot, (m, b, cue) -> { throw new AssertionError("Recovery does not draft or send a prompt"); },
                        preview, service::readEarlierAgentSteps, service::agentHistoryConnected, (m, b, task) -> {
                            exact(m, b, task);
                            return end -> submit(sent, response, STOP, end);
                        }, (m, b, read, task, cursor, end) -> {
                            exact(m, b, task);
                            require(read == HerService.WorkspaceRead.ROUTINE && cursor.isEmpty(),
                                    "Only the acknowledged task opens");
                            reads.add(read);
                            end.complete(fields("routine", fields("summary", row(false, AFTER))), null);
                        }, (m, b, task, run) -> null, (m, b, task, action) -> {
                            exact(m, b, task);
                            require(action == RUN_NOW, "Run feedback cannot mutate the schedule");
                            return end -> submit(sent, response, RUN_NOW, end);
                        }, new HerSharingConsent(activity, ui, preferences));
                panel.set(mounted);
                require(mounted.showScheduledRun(TASK, RUN, TITLE, new Source(RUN, true)), "Open deleted task report");
                require(find(ask) != null && find(retry) == null && find(stop) == null,
                        "A deleted run can still be diagnosed but never restarted or stopped");
                require(mounted.showScheduledRun(TASK, RUN, TITLE, new Source("wrong-run", false)), "Open source read");
                require(find(ask) == null && find(retry) == null && find(stop) == null,
                        "An unverified run never exposes actions");
                require(mounted.showScheduledRun(TASK, RUN, TITLE, new Source(RUN, false)), "Open verified failed run");
                View oldRetry = find(retry);
                require(oldRetry != null && find(ask) != null && find(stop) == null, "Idle task offers only Run Again");
                mounted.update(machine, bot(true, BEFORE), snapshot);
                oldRetry.performClick();
                require(find(retryTitle) == null && find(stop) != null && find(retry) == null,
                        "A newly active task offers Stop; the detached retry button is inert");
            });
            press(test, workspace, stop);
            onMain(test, () -> panel.get().update(machine, bot(true, AFTER), snapshot));
            press(test, stopTitle, stopConfirm);
            onMain(test, () -> require(sent.isEmpty(), "A new latest run invalidates the old Stop confirmation"));
            press(test, workspace, stop);
            press(test, stopTitle, stopConfirm);
            onMain(test, () -> {
                require(sent.equals(List.of(STOP)), "One Stop goes to the exact selected task");
                response.getAndSet(null).complete(fields("routine", TASK, "stopRequested", true), null);
                require(find(detail) != null && reads.isEmpty(), "Stopping leaves the historical run open");
                panel.get().update(machine, bot(false, AFTER), snapshot);
            });
            press(test, workspace, retry);
            press(test, retryTitle, retry);
            onMain(test, () -> {
                require(sent.equals(List.of(STOP, RUN_NOW)) && reads.isEmpty() && find(detail) != null,
                        "Run Again sends once and waits for the exact acknowledgment before opening the task");
                response.getAndSet(null).complete(fields("routine", TASK, "runRequested", true), null);
                require(reads.equals(List.of(HerService.WorkspaceRead.ROUTINE)) && find(TITLE) != null
                                && find(detail) == null,
                        "A verified acknowledgment opens only the original scheduled task");
            });
        } finally {
            onMain(test, () -> {
                if (panel.get() != null) panel.get().dismiss();
                preview.close();
                service.close();
            });
            activity.deleteSharedPreferences(prefs);
        }
    }

    private static JSONObject bot(boolean running, String started) {
        return fields("id", BOT, "name", "Fixture Her", "default", true, "routines", new JSONArray().put(row(running, started)));
    }

    private static JSONObject row(boolean running, String started) {
        return fields("id", TASK, "name", TITLE, "state", "active", "running", running,
                "last_run", fields("started", started));
    }

    private record Source(String id, boolean deleted) implements HerWorkspacePanel.RoutineSourceRead {
        @Override public boolean current() { return true; }
        @Override public void read(HerService.SettingsResult end) {
            end.complete(fields("routineName", TITLE, "routineDeleted", deleted,
                    "run", fields("id", id, "outcome", "failed", "report", "Exact fixture failure")), null);
        }
    }

    private static boolean submit(List<HerService.RoutineAction> sent, AtomicReference<HerService.SettingsResult> response,
                                  HerService.RoutineAction action, HerService.SettingsResult end) {
        require(response.compareAndSet(null, end), "Only one exact action in flight");
        sent.add(action);
        return true;
    }

    private static void exact(String machine, String bot, String task) {
        require(MACHINE.equals(machine) && BOT.equals(bot) && TASK.equals(task),
                "A failed-run action stays on the exact computer, Her and scheduled task");
    }

    private static void press(Instrumentation test, String title, String text) {
        long deadline = SystemClock.uptimeMillis() + 3_000;
        boolean[] done = {false};
        do {
            onMain(test, () -> {
                for (View root : WindowInspector.getGlobalWindowViews()) {
                    if (!root.hasWindowFocus() || find(root, title) == null) continue;
                    View action = find(root, text);
                    if (action != null && action.isClickable() && action.isEnabled()) done[0] = action.performClick();
                    break;
                }
            });
            if (done[0]) return;
            SystemClock.sleep(20);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Missing action in “" + title + "”: " + text);
    }

    private static View find(String text) {
        for (View root : WindowInspector.getGlobalWindowViews()) {
            View view = find(root, text);
            if (view != null) return view;
        }
        return null;
    }

    private static View find(View root, String text) {
        if (!root.isShown()) return null;
        if (root instanceof TextView view && text.contentEquals(view.getText())) return view;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View view = find(group.getChildAt(i), text);
                if (view != null) return view;
            }
        }
        return null;
    }

    private static void require(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }
}
