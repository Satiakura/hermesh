package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Exercises the mounted progress card with the same typed projection delivered by the live session. */
final class SessionTodoProgressInstrumentation {
    private static final String MACHINE = "m_checklist", SESSION = "s_checklist", RUN = "run_current";

    static void run(Instrumentation test, Activity activity) throws Exception {
        JSONObject current = checklist(SESSION, RUN, "Inspecting local fixture results",
                step("Read fixture summary", "complete"), step("Render native card", "in_progress"),
                step("Verify parallel step", "active"), step("Review fixture", "pending"));
        JSONObject previous = checklist(SESSION, "run_old", "", step("Old run cannot leak", "in_progress"));
        JSONObject foreign = checklist("s_foreign", RUN, "", step("Foreign session cannot leak", "in_progress"));
        JSONObject legacy = new JSONObject(Map.of("sessionId", SESSION, "runId", RUN, "kind", "TURN_ITEM_KIND_TOOL_CALL",
                "toolName", "update_plan", "input", "{\"steps\":[{\"text\":\"Unverified raw tool input\"}]}"));
        JSONObject running = projection("RUNNING", RUN, previous, current, foreign, legacy);
        JSONObject waiting = projection("WAITING_INPUT", RUN, current);
        JSONObject duplicateFocus = projection("RUNNING", RUN,
                checklist(SESSION, RUN, "Needs review", step("Read fixture summary", "done"), step("Needs review", "Error")));
        JSONObject settled = projection("RUNNING", RUN, current,
                checklist(SESSION, RUN, "", step("Read fixture summary", "completed"), step("Needs review", "skipped")));
        JSONObject reassigned = projection("RUNNING", "run_new", current, previous);
        JSONObject idle = projection("IDLE", "", current);

        String wake = "run_wake", latest = "run_latest";
        JSONObject origin = compact(RUN, 2, "OWNER", "COMPLETED");
        JSONObject parent = compact(wake, 3, "SYSTEM", "COMPLETED");
        JSONObject system = compact(latest, 4, "SYSTEM", "RUNNING");
        require(origin != null && origin.length() == 4 && !origin.has("prompt") && !origin.has("author"),
                "The checklist projection copied sensitive or unrelated run fields.");
        require(HermeshClient.checklistRun("s_foreign", rawRun(RUN, 2, "OWNER", "COMPLETED")) == null,
                "The compact checklist accepted another session's run.");
        JSONObject outsideChain = compact("run_old", 1, "OWNER", "COMPLETED");
        JSONObject rolledBack = compact("run_rolled_back", 4, "OWNER", "ROLLED_BACK");
        JSONObject unstarted = compact("run_not_started", 5, "OWNER", "QUEUED");
        JSONArray ancestry = new JSONArray(List.of(outsideChain, origin, parent, system, rolledBack, unstarted));
        JSONObject focusOnly = checklist(SESSION, latest, "Reading the completed background result");
        JSONObject continuing = projection("RUNNING", latest, current, focusOnly, previous).put("checklistRuns", ancestry);
        JSONObject gap = projection("RUNNING", latest, current, focusOnly)
                .put("checklistRuns", new JSONArray(List.of(origin, system)));
        JSONObject oldCache = projection("RUNNING", latest, current, focusOnly);
        JSONObject newestUser = compact("run_new", 5, "OWNER", "RUNNING");
        JSONObject newTurn = projection("RUNNING", "run_new", current, focusOnly)
                .put("checklistRuns", new JSONArray(List.of(origin, parent, system, newestUser)));
        JSONObject awaiting = projection("IDLE", "", current, focusOnly, previous).put("checklistRuns", ancestry);
        awaiting.getJSONObject("session").put("progress", new JSONObject(Map.of("turnCount", 4))).put("activeBackgroundCount", 1);
        awaiting.put("backgroundTasks", new JSONArray(List.of(task(SESSION, RUN, "RUNNING", true))));
        JSONObject otherTask = new JSONObject(awaiting.toString()).put("backgroundTasks", new JSONArray(List.of(
                task(SESSION, "run_old", "RUNNING", true), task("s_foreign", RUN, "RUNNING", true),
                task(SESSION, RUN, "COMPLETED", true), task(SESSION, RUN, "RUNNING", false))));
        JSONObject missingRun = new JSONObject(awaiting.toString());
        missingRun.getJSONObject("session").getJSONObject("progress").put("turnCount", 5);
        SessionModelInstrumentation.onMain(test, () -> {
            HermeshUi ui = new HermeshUi(activity);
            SessionTodoProgress card = new SessionTodoProgress(ui);
            View view = card.view();
            AlertDialog dialog = new AlertDialog.Builder(activity).setTitle("Coding checklist fixture").setView(view).create();
            dialog.show();
            try {
                card.update(MACHINE, SESSION, running, true);
                List<String> displayed = labels(view);
                require(view.isShown() && displayed.contains(ui.t("Current turn checklist", "当前轮次清单")),
                        "The live checklist did not appear.");
                require(displayed.equals(List.of(ui.t("Current turn checklist", "当前轮次清单"),
                        "✓", "Read fixture summary", "●", "Render native card  ·  2/4", "●", "Verify parallel step  ·  3/4",
                        "○", "Review fixture", "Inspecting local fixture results")),
                        "Live steps, ordering, or focus did not match the exact active run: " + displayed);
                List<String> a11y = descriptions(view);
                require(a11y.size() == 4 && a11y.get(1).contains(ui.t("Parallel", "并行"))
                                && a11y.get(2).contains(ui.t("Parallel", "并行"))
                                && a11y.get(3).contains(ui.t("Pending", "待处理")),
                        "Accessibility labels did not describe the running and pending steps: " + a11y);

                card.update(MACHINE, SESSION, waiting, true);
                require(view.isShown(), "An authoritative waiting-for-input turn lost its checklist.");
                card.update(MACHINE, SESSION, duplicateFocus, true);
                require(labels(view).contains("Needs review  ·  2/2") && !labels(view).contains("Needs review")
                                && descriptions(view).get(1).contains(ui.t("Failed", "失败")),
                        "The latest failed step was not emphasized or repeated its focus.");
                card.update(MACHINE, SESSION, settled, true);
                requireHidden(view, "Settled steps remained visible while the agent worked on its reply.");
                card.update(MACHINE, SESSION, running, false);
                requireHidden(view, "Disconnected cached steps remained visible.");
                card.update(MACHINE, SESSION, reassigned, true);
                requireHidden(view, "A new run inherited the older run's progress.");
                card.update("m_other", SESSION, running, true);
                requireHidden(view, "Another machine inherited this machine's progress.");
                card.update(MACHINE, "s_other", running, true);
                requireHidden(view, "Another session inherited this session's progress.");
                card.update(MACHINE, SESSION, running, true);
                require(view.isShown(), "Verified reconnect did not restore the current checklist.");
                card.update(MACHINE, SESSION, idle, true);
                requireHidden(view, "An idle session reported stale progress.");

                card.update(MACHINE, SESSION, continuing, true);
                require(labels(view).contains("Render native card  ·  2/4")
                                && labels(view).contains("Reading the completed background result")
                                && !labels(view).contains("Old run cannot leak  ·  1/1"),
                        "An authenticated system continuation lost its parent's checklist or crossed a user boundary.");
                card.update(MACHINE, SESSION, gap, true);
                requireHidden(view, "A continuation borrowed progress across missing run metadata.");
                card.update(MACHINE, SESSION, oldCache, true);
                requireHidden(view, "An old compact snapshot used an unverified ancestor.");
                card.update(MACHINE, SESSION, newTurn, true);
                requireHidden(view, "A new user turn borrowed progress from the previous system continuation.");
                card.update(MACHINE, SESSION, awaiting, true);
                require(view.isShown() && labels(view).contains("Render native card  ·  2/4"),
                        "Idle progress disappeared while a matched running awaited task remained.");
                card.update(MACHINE, SESSION, otherTask, true);
                requireHidden(view, "Unrelated, detached, or completed tasks revived idle progress.");
                card.update(MACHINE, SESSION, missingRun, true);
                requireHidden(view, "Idle progress used a prior turn while the latest run record was missing.");
            } finally {
                dialog.dismiss();
            }
        });
    }

    private static JSONObject projection(String status, String run, JSONObject... items) {
        JSONArray rows = new JSONArray();
        for (JSONObject item : items) rows.put(item);
        return new JSONObject(Map.of("session", new JSONObject(Map.of("sessionId", SESSION, "machineId", MACHINE,
                "status", "SESSION_STATUS_" + status, "activeRunId", run)), "items", rows));
    }

    private static JSONObject checklist(String session, String run, String focus, JSONObject... steps) {
        JSONArray rows = new JSONArray();
        for (JSONObject step : steps) rows.put(step);
        return new JSONObject(Map.of("sessionId", session, "runId", run, "text", focus, "status", "completed",
                "kind", "TURN_ITEM_KIND_TODO_LIST", "todoSteps", rows));
    }

    private static JSONObject step(String text, String status) {
        return new JSONObject(Map.of("text", text, "status", status));
    }

    private static JSONObject rawRun(String id, int ordinal, String author, String status) {
        return new JSONObject(Map.of("runId", id, "sessionId", SESSION, "ordinal", ordinal, "status", "RUN_STATUS_" + status,
                "prompt", "A private prompt must not enter the checklist view", "author",
                new JSONObject(Map.of("kind", "ACTOR_KIND_" + author, "label", "Private fixture author"))));
    }

    private static JSONObject compact(String id, int ordinal, String author, String status) {
        return HermeshClient.checklistRun(SESSION, rawRun(id, ordinal, author, status));
    }

    private static JSONObject task(String session, String run, String status, boolean awaited) {
        return new JSONObject(Map.of("sessionId", session, "runId", run, "status", "BACKGROUND_TASK_STATUS_" + status,
                "awaited", awaited));
    }

    private static List<String> labels(View root) {
        List<String> values = new ArrayList<>();
        collect(root, values, false);
        return values;
    }

    private static List<String> descriptions(View root) {
        List<String> values = new ArrayList<>();
        collect(root, values, true);
        return values;
    }

    private static void collect(View root, List<String> values, boolean contentDescriptions) {
        if (root.getVisibility() != View.VISIBLE) return;
        CharSequence label = contentDescriptions ? root.getContentDescription()
                : root instanceof TextView text ? text.getText() : null;
        if (label != null && label.length() > 0) values.add(label.toString());
        if (root instanceof ViewGroup group)
            for (int i = 0; i < group.getChildCount(); i++) collect(group.getChildAt(i), values, contentDescriptions);
    }

    private static void requireHidden(View view, String message) {
        require(view.getVisibility() == View.GONE && labels(view).isEmpty(), message);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
