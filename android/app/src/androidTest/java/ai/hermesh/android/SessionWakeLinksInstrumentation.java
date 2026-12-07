package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.Map;

/** Bounds the actual timeline button and the task details reached by tapping it. */
final class SessionWakeLinksInstrumentation {
    private static final String OWNER = "owner-fixture", DEVICE = "device-fixture";
    private static final String MACHINE = "m_wake", SESSION = "s_wake";
    private static final String SOURCE = "run_orig", WAKE = "run_wake";
    private static final String TITLE = "Index fixture artifacts";
    private static final String START = "2026-12-04T12:00:00Z", FINISH = "2026-12-04T12:00:03Z",
            WAKE_AT = "2026-12-04T12:00:04Z";

    static void run(Instrumentation test, Activity activity) throws Exception {
        JSONObject session = new JSONObject(Map.of("machineId", MACHINE, "sessionId", SESSION, "agent", "codex"));
        JSONObject source = run(SOURCE, 1, "OWNER", "", START);
        JSONObject wake = run(WAKE, 2, "SYSTEM", TITLE, WAKE_AT);
        JSONObject task = task("task-exact", SESSION, TITLE, "COMPLETED", START, FINISH);
        JSONObject unrelated = task("task-other", SESSION, "Wrong task", "COMPLETED", START, FINISH);
        JSONObject foreign = task("task-foreign", "s_foreign", TITLE, "COMPLETED", START, FINISH);
        JSONObject original = projection(session, List.of(source, wake), List.of(task, unrelated, foreign));
        SessionWakeLinks.Entry exact = SessionWakeLinks.read(MACHINE, SESSION, original).get(WAKE);
        require(exact != null && exact.task() != null && exact.task().taskId().equals("task-exact"),
                "The unique completed task of a system continuation did not get a link.");
        require(SessionWakeLinks.read("m_wrong", SESSION, original).isEmpty()
                        && SessionWakeLinks.read(MACHINE, "s_wrong", original).isEmpty(),
                "Another machine or session exposed the wake link.");

        JSONObject spoof = run(WAKE, 2, "OWNER", TITLE, WAKE_AT);
        require(SessionWakeLinks.read(MACHINE, SESSION, projection(session, List.of(source, spoof), List.of(task))).isEmpty(),
                "A user-authored run exposed a system wake.");
        JSONObject duplicate = task("task-duplicate", SESSION, TITLE, "COMPLETED", START, FINISH);
        SessionWakeLinks.Entry ambiguous = SessionWakeLinks.read(MACHINE, SESSION,
                projection(session, List.of(source, wake), List.of(task, duplicate))).get(WAKE);
        require(ambiguous != null && ambiguous.task() == null && ambiguous.label().isEmpty(),
                "A duplicate task title produced a guessed link.");
        JSONObject future = task("task-exact", SESSION, TITLE, "COMPLETED", START, "2026-12-04T12:00:06Z");
        JSONObject running = task("task-exact", SESSION, TITLE, "RUNNING", START, FINISH);
        JSONObject command = task("task-exact", SESSION, TITLE, "COMPLETED", START, FINISH).put("command", TITLE);
        for (JSONObject invalid : List.of(future, running, command)) {
            SessionWakeLinks.Entry rejected = SessionWakeLinks.read(MACHINE, SESSION,
                    projection(session, List.of(source, wake), List.of(invalid))).get(WAKE);
            require(rejected != null && rejected.task() == null && rejected.label().isEmpty(),
                    "A future, running, or raw command title produced a link.");
        }
        JSONObject later = run("run_later", 3, "SYSTEM", TITLE, "2026-12-04T12:00:08Z");
        SessionWakeLinks.Entry repeated = SessionWakeLinks.read(MACHINE, SESSION,
                projection(session, List.of(source, wake, later), List.of(task))).get("run_later");
        require(repeated != null && repeated.task() == null, "A later wake reused an old completion.");

        HermeshUi ui = new HermeshUi(activity);
        SessionBackgroundTasks panel = new SessionBackgroundTasks(activity, ui, ignored -> false,
                (target, provider, result) -> { throw new AssertionError("A timeline link attempted to stop a task."); });
        String timeline = "Background wake fixture";
        String link = ui.t(TITLE + " finished", TITLE + " 已结束");
        String details = ui.t("Task details", "任务详情");
        String done = ui.t("Done", "完成");
        JSONObject replaced = projection(session, List.of(source, wake), List.of(
                task("task-exact", SESSION, TITLE, "COMPLETED", "2026-12-04T12:00:02Z", FINISH), unrelated));
        AlertDialog[] timelineDialog = {null};
        View[] originalLink = {null};
        try {
            SessionModelInstrumentation.onMain(test, () -> {
                panel.update(OWNER, DEVICE, session, original);
                LinearLayout body = ui.column();
                View generic = SessionWakeLinks.view(ui, ambiguous, () -> {
                    throw new AssertionError("An ambiguous background breadcrumb offered a button.");
                });
                require(!generic.isClickable(), "An unresolved wake was tappable.");
                ui.add(body, generic, HermeshUi.MATCH, HermeshUi.WRAP);
                originalLink[0] = SessionWakeLinks.view(ui, exact, () -> panel.showWake(OWNER, DEVICE, exact));
                ui.add(body, originalLink[0], HermeshUi.MATCH, HermeshUi.WRAP);
                timelineDialog[0] = new AlertDialog.Builder(activity).setTitle(timeline).setView(body)
                        .setPositiveButton(done, null).show();
            });
            SessionModelInstrumentation.click(test, timeline, link);
            SessionModelInstrumentation.onMain(test, () -> require(WindowInspector.getGlobalWindowViews().stream()
                    .anyMatch(window -> contains(window, details)
                            && contains(window, "Output for task-exact") && !contains(window, "Output for task-other")),
                    "The tapped timeline item did not open the exact finished task's output."));
            // The direct task detail has Back to tasks; the panel's list does not show that button.
            SessionBackgroundTasksInstrumentation.backToList(test, ui, TITLE, "timeline wake task");
            SessionModelInstrumentation.click(test, ui.t("Background tasks", "后台任务"), done);
            SessionModelInstrumentation.click(test, timeline, link);
            SessionModelInstrumentation.onMain(test, () -> panel.update(OWNER, DEVICE, session, replaced));
            awaitTimeline(test, timelineDialog[0], originalLink[0], details);
            SessionModelInstrumentation.onMain(test, () -> require(originalLink[0].performClick(),
                    "The still visible old link should receive the tap."));
            awaitTimeline(test, timelineDialog[0], originalLink[0], details);
        } finally {
            SessionModelInstrumentation.onMain(test, () -> {
                panel.dismiss();
                if (timelineDialog[0] != null) timelineDialog[0].dismiss();
            });
        }
    }

    private static void awaitTimeline(Instrumentation test, AlertDialog timeline, View link, String details) {
        long deadline = SystemClock.uptimeMillis() + 4000;
        do {
            boolean[] ready = {false};
            SessionModelInstrumentation.onMain(test, () -> ready[0] = timeline.isShowing()
                    && link.isAttachedToWindow() && link.isShown()
                    && WindowInspector.getGlobalWindowViews().stream().noneMatch(window ->
                    window != timeline.getWindow().getDecorView() && window.isAttachedToWindow() && contains(window, details)));
            if (ready[0]) return;
            SystemClock.sleep(30);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("A replaced background task must close its details and keep the original timeline open.");
    }

    private static JSONObject run(String id, int ordinal, String author, String reason, String started) {
        return HermeshClient.checklistRun(SESSION, new JSONObject(Map.of("sessionId", SESSION, "runId", id,
                "status", "RUN_STATUS_COMPLETED", "ordinal", ordinal, "author", new JSONObject(Map.of("kind", "ACTOR_KIND_" + author)),
                "wakeReason", reason, "startedAt", started)));
    }

    private static JSONObject task(String id, String session, String title, String status, String start, String finish) {
        return new JSONObject(Map.of("taskId", id, "sessionId", session, "runId", SOURCE,
                "title", title, "status", "BACKGROUND_TASK_STATUS_" + status, "kind", "BACKGROUND_TASK_KIND_COMMAND",
                "startedAt", start, "completedAt", finish, "outputTail", "Output for " + id));
    }

    private static JSONObject projection(JSONObject summary, List<JSONObject> runs, List<JSONObject> tasks) {
        JSONArray items = new JSONArray();
        for (JSONObject run : runs) items.put(new JSONObject(Map.of("sessionId", SESSION, "runId", run.optString("runId"))));
        return new JSONObject(Map.of("session", summary, "checklistRuns", new JSONArray(runs),
                "backgroundTasks", new JSONArray(tasks), "items", items));
    }

    private static boolean contains(View view, String label) {
        if (view.getVisibility() != View.VISIBLE) return false;
        if (view instanceof TextView text && label.contentEquals(text.getText())) return true;
        if (view instanceof ViewGroup children)
            for (int i = 0; i < children.getChildCount(); i++) if (contains(children.getChildAt(i), label)) return true;
        return false;
    }

    private static void require(boolean valid, String failure) {
        if (!valid) throw new AssertionError(failure);
    }
}
