package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;

import android.view.Gravity;
import android.view.View;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Read-only timeline breadcrumbs for machine-recorded background continuations. */
final class SessionWakeLinks {
    record TaskRef(String taskId, String originRun, String startedAt) {}
    record Entry(String runId, String label, TaskRef task) {}

    static Map<String, Entry> read(String machine, String session, JSONObject projection) {
        if (machine.isEmpty() || session.isEmpty() || projection == null) return Map.of();
        JSONObject summary = projection.optJSONObject("session");
        if (summary == null || !machine.equals(summary.optString("machineId")) || !session.equals(summary.optString("sessionId"))
                || "her".equals(summary.optString("agent"))) return Map.of();
        JSONObject selection = summary.optJSONObject("modelSelection");
        if (selection != null && "her".equals(selection.optString("instanceId"))) return Map.of();
        Set<String> visible = new HashSet<>();
        JSONArray items = projection.optJSONArray("items");
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item != null && session.equals(item.optString("sessionId"))) visible.add(item.optString("runId"));
        }
        JSONArray runs = projection.optJSONArray("checklistRuns");
        Map<String, JSONObject> byId = new HashMap<>();
        for (int i = 0; runs != null && i < runs.length(); i++) {
            JSONObject run = runs.optJSONObject(i);
            if (run != null) byId.put(run.optString("runId"), run);
        }
        JSONArray tasks = projection.optJSONArray("backgroundTasks");
        Map<String, Entry> entries = new LinkedHashMap<>();
        for (int i = 0; runs != null && i < runs.length(); i++) {
            JSONObject run = runs.optJSONObject(i);
            if (run == null || !"ACTOR_KIND_SYSTEM".equals(run.optString("authorKind"))) continue;
            String id = run.optString("runId"), reason = safeLabel(run.optString("wakeLabel"));
            if (id.isEmpty() || reason.isEmpty() || !visible.contains(id)) continue;
            Set<String> chain = SessionTodoProgress.exactTurnChain(id, runs);
            if (!chain.contains(id)) continue;
            Entry exact = matchingTask(session, run, reason, chain, byId, tasks);
            entries.put(id, exact == null ? new Entry(id, "", null) : exact);
        }
        return entries;
    }

    static View view(HermeshUi ui, Entry wake, Runnable open) {
        TextView row;
        if (wake.task() == null || open == null) {
            row = ui.text(ui.t("Background work resumed this turn", "后台工作接续了此轮"), 13, MUTED, false);
            ui.pad(row, 8, 5, 8, 5);
        } else {
            row = ui.action(ui.t(wake.label() + " finished", wake.label() + " 已结束"), BLUE_INK, LIGHT, 0, open);
            row.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        }
        ui.limit(row, 2);
        return row;
    }

    private static Entry matchingTask(String session, JSONObject wake, String reason, Set<String> chain,
                                      Map<String, JSONObject> runs, JSONArray tasks) {
        if ("background_task".equals(reason)) return null;
        String id = wake.optString("runId");
        Instant wokeAt = instant(wake.optString("wakeStartedAt"));
        if (wokeAt == null) return null;
        JSONObject matched = null;
        for (int i = 0; tasks != null && i < tasks.length(); i++) {
            JSONObject task = tasks.optJSONObject(i);
            if (task == null || !session.equals(task.optString("sessionId"))) continue;
            if (!reason.equals(safeLabel(task.optString("title"))) && !reason.equals(task.optString("taskId"))) continue;
            // The legacy wire reports a label rather than an ID. Never choose the first duplicate.
            if (matched != null) return null;
            matched = task;
        }
        if (matched == null) return null;
        String taskId = matched.optString("taskId"), origin = matched.optString("runId"), start = matched.optString("startedAt");
        String title = safeLabel(matched.optString("title"));
        if (taskId.isEmpty() || taskId.length() > 512 || id.equals(origin) || !chain.contains(origin)
                || title.isEmpty() || title.equals(safeLabel(matched.optString("command")))) return null;
        switch (matched.optString("status")) {
            case "BACKGROUND_TASK_STATUS_COMPLETED", "BACKGROUND_TASK_STATUS_FAILED", "BACKGROUND_TASK_STATUS_STOPPED" -> { }
            default -> { return null; }
        }
        Instant started = instant(start), finished = instant(matched.optString("completedAt"));
        if (started == null || finished == null || finished.isBefore(started) || finished.isAfter(wokeAt)) return null;
        long preceding = wake.optLong("ordinal") - 1;
        for (String ancestor : chain) {
            JSONObject prior = runs.get(ancestor);
            if (prior == null || prior.optLong("ordinal") != preceding
                    || !"ACTOR_KIND_SYSTEM".equals(prior.optString("authorKind"))) continue;
            // The kernel can reuse lastWake. Do not link the same older completion to a later wake.
            Instant lastWake = instant(prior.optString("wakeStartedAt"));
            if (lastWake == null || !finished.isAfter(lastWake)) return null;
        }
        return new Entry(id, title, new TaskRef(taskId, origin, start));
    }

    static Instant instant(String timestamp) {
        if (timestamp.isEmpty() || timestamp.length() > 40) return null;
        try {
            return Instant.parse(timestamp);
        } catch (DateTimeParseException invalid) {
            return null;
        }
    }

    static String safeLabel(String raw) {
        String text = raw.trim();
        if (text.length() > 160) return "";
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isISOControl(c) || c >= '\u202a' && c <= '\u202e' || c >= '\u2066' && c <= '\u2069') return "";
        }
        return text;
    }
}
