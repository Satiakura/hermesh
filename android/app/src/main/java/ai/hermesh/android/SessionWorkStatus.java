package ai.hermesh.android;

import android.view.View;
import android.widget.TextView;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** A compact, read-only line showing the current coding turn's reported phase. */
final class SessionWorkStatus {
    private enum Phase {
        HIDDEN, RECONNECTING, STARTING, QUEUED, WORKING, TOOLS, THINKING, REPLYING,
        WAITING, ANALYZING, GENERATING
    }

    private static final String ITEM_PREFIX = "TURN_ITEM_KIND_";
    private static final Set<String> META_TOOLS = Set.of("update_focus", "update_steps", "todowrite",
            "todo_write", "update_plan", "todoread", "taskcreate", "taskupdate", "tasklist", "taskget");
    private final HermeshUi ui;
    private final TextView line;
    private Phase shown = Phase.HIDDEN;

    SessionWorkStatus(HermeshUi ui) {
        this.ui = ui;
        line = ui.text("", 13, HermeshUi.MUTED, false);
        ui.pad(line, 16, 6, 16, 6);
        line.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        line.setVisibility(View.GONE);
    }

    View view() { return line; }

    /** live means this owner's exact session projection was confirmed and its host is reachable. */
    void update(String machineId, String sessionId, JSONObject projection, boolean live) {
        Phase next = phase(machineId, sessionId, projection, live);
        if (next == shown) return;
        shown = next;
        line.setText(switch (next) {
            case HIDDEN -> "";
            case RECONNECTING -> ui.t("Reconnecting…", "正在重新连接…");
            case STARTING -> ui.t("Starting…", "正在启动…");
            case QUEUED -> ui.t("Queued", "排队中");
            case WORKING -> ui.t("Working…", "正在处理…");
            case TOOLS -> ui.t("Running tools…", "正在运行工具…");
            case THINKING -> ui.t("Thinking…", "正在思考…");
            case REPLYING -> ui.t("Replying…", "正在回复…");
            case WAITING -> ui.t("Waiting for model response…", "正在等待模型回复…");
            case ANALYZING -> ui.t("Analyzing results…", "正在分析结果…");
            case GENERATING -> ui.t("Generating content…", "正在生成内容…");
        });
        line.setVisibility(next == Phase.HIDDEN ? View.GONE : View.VISIBLE);
    }

    private static Phase phase(String machineId, String sessionId, JSONObject projection, boolean live) {
        if (machineId.isEmpty() || sessionId.isEmpty() || projection == null) return Phase.HIDDEN;
        JSONObject session = projection.optJSONObject("session");
        if (!matches(session, sessionId) || !machineId.equals(session.optString("machineId"))) return Phase.HIDDEN;
        return switch (session.optString("status")) {
            case "SESSION_STATUS_PREPARING" -> live ? Phase.STARTING : Phase.RECONNECTING;
            case "SESSION_STATUS_QUEUED" -> session.optBoolean("offlineQueued") || session.optBoolean("queueHeld")
                    ? Phase.HIDDEN : live ? Phase.QUEUED : Phase.RECONNECTING;
            case "SESSION_STATUS_RUNNING" -> live ? running(session, projection) : Phase.RECONNECTING;
            default -> Phase.HIDDEN;
        };
    }

    private static Phase running(JSONObject session, JSONObject projection) {
        String sessionId = session.optString("sessionId"), runId = session.optString("activeRunId");
        if (runId.isEmpty()) return Phase.WORKING;
        Set<String> background = backgroundItems(projection.optJSONArray("backgroundTasks"), sessionId, runId);
        boolean thinking = false, replying = false, backgroundTool = false;
        Phase wait = Phase.WAITING;
        JSONArray items = projection.optJSONArray("items");
        // Conversation snapshots already order the items by sequence. Older runs cannot affect the phase.
        for (int i = items == null ? -1 : items.length() - 1; i >= 0; i--) {
            JSONObject item = items.optJSONObject(i);
            if (!matches(item, sessionId) || !runId.equals(item.optString("runId"))) continue;
            String kind = item.optString("kind");
            if (!kind.startsWith(ITEM_PREFIX)) continue;
            kind = kind.substring(ITEM_PREFIX.length());
            if (tool(kind) && "running".equals(item.optString("status"))) {
                if (background.contains(item.optString("itemId"))) backgroundTool = true;
                else if (!metaTool(kind, item)) return Phase.TOOLS;
            }
            if (item.optBoolean("streaming")) {
                thinking |= "REASONING".equals(kind);
                replying |= "ASSISTANT_MESSAGE".equals(kind);
            }
            if (wait == Phase.WAITING) wait = switch (kind) {
                case "REASONING", "ASSISTANT_MESSAGE", "PROPOSED_PLAN" -> Phase.GENERATING;
                case "TOOL_CALL", "COMMAND_EXECUTION", "FILE_CHANGE", "TODO_LIST", "RUNTIME_REQUEST", "MESSAGE_SENT" ->
                        Phase.ANALYZING;
                default -> Phase.WAITING;
            };
        }
        if (thinking) return Phase.THINKING;
        if (replying) return Phase.REPLYING;
        if (backgroundTool) return Phase.TOOLS;
        JSONObject progress = session.optJSONObject("progress");
        return progress != null && timestamp(progress.optString("quietSince")) ? wait : Phase.WORKING;
    }

    private static Set<String> backgroundItems(JSONArray tasks, String sessionId, String runId) {
        Set<String> ids = new HashSet<>();
        for (int i = 0; tasks != null && i < tasks.length(); i++) {
            JSONObject task = tasks.optJSONObject(i);
            if (matches(task, sessionId) && runId.equals(task.optString("runId"))
                    && "BACKGROUND_TASK_STATUS_RUNNING".equals(task.optString("status"))
                    && !task.optString("itemId").isEmpty()) ids.add(task.optString("itemId"));
        }
        return ids;
    }

    private static boolean matches(JSONObject entry, String sessionId) {
        return entry != null && sessionId.equals(entry.optString("sessionId"));
    }

    private static boolean tool(String kind) {
        return "TOOL_CALL".equals(kind) || "COMMAND_EXECUTION".equals(kind) || "FILE_CHANGE".equals(kind);
    }

    private static boolean metaTool(String kind, JSONObject item) {
        if (!"TOOL_CALL".equals(kind) || !item.optString("command").isEmpty()) return false;
        String name = item.optString("toolName").trim().toLowerCase(Locale.ROOT);
        for (String prefix : new String[]{"run ", "call ", "tool: ", "tool "}) {
            if (name.startsWith(prefix)) {
                name = name.substring(prefix.length()).trim();
                break;
            }
        }
        int delimiter = name.lastIndexOf("__");
        if (delimiter >= 0) name = name.substring(delimiter + 2);
        else name = name.substring(Math.max(name.lastIndexOf('/'), name.lastIndexOf('.')) + 1);
        if (META_TOOLS.contains(name)) return true;
        if (!name.startsWith("mcp_")) return false;
        return name.endsWith("_update_focus") || name.endsWith("_update_steps")
                || name.endsWith("_todowrite") || name.endsWith("_todo_write") || name.endsWith("_update_plan");
    }

    private static boolean timestamp(String value) {
        if (value.isEmpty()) return false;
        try {
            Instant.parse(value);
            return true;
        } catch (DateTimeParseException malformed) {
            return false;
        }
    }
}
