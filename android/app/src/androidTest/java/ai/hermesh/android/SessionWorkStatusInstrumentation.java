package ai.hermesh.android;

import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.view.View;
import android.widget.TextView;
import java.util.Objects;
import org.json.JSONArray;
import org.json.JSONObject;

final class SessionWorkStatusInstrumentation {
    private static final String MACHINE = "machine-work-status", SESSION = "session-work-status", RUN = "active-run";
    private static final String QUIET = "2026-06-07T01:02:03.123Z";

    static void verify(Instrumentation test, Activity activity) throws Exception {
        JSONObject preparing = projection("PREPARING", "", "");
        JSONObject queued = projection("QUEUED", "", "");
        JSONObject held = projection("QUEUED", "", "");
        held.getJSONObject("session").put("queueHeld", true);
        JSONObject offline = projection("QUEUED", "", "");
        offline.getJSONObject("session").put("offlineQueued", true);
        JSONObject oldTool = item(SESSION, "old-run", "old", "COMMAND_EXECUTION", "running", false);
        JSONObject unrelatedTool = item("different-session", RUN, "other", "FILE_CHANGE", "running", false);
        JSONObject unscoped = projection("RUNNING", "", QUIET, oldTool, unrelatedTool);
        JSONObject waiting = projection("RUNNING", RUN, QUIET, oldTool, unrelatedTool);
        JSONObject closedTool = item(SESSION, RUN, "closed", "TOOL_CALL", "completed", false);
        JSONObject closedReasoning = item(SESSION, RUN, "closed-thought", "REASONING", "completed", false);
        JSONObject analyzing = projection("RUNNING", RUN, QUIET, oldTool, closedTool);
        JSONObject generating = projection("RUNNING", RUN, QUIET, closedTool, closedReasoning);
        JSONObject reasoning = item(SESSION, RUN, "reasoning", "REASONING", "", true);
        JSONObject reply = item(SESSION, RUN, "reply", "ASSISTANT_MESSAGE", "", true);
        JSONObject metaTool = item(SESSION, RUN, "meta", "TOOL_CALL", "running", false)
                .put("toolName", "call mcp_hermesh__update_plan");
        JSONObject backgroundTool = item(SESSION, RUN, "background", "COMMAND_EXECUTION", "running", false);
        JSONObject thinking = projection("RUNNING", RUN, "", backgroundTool, reply, reasoning, metaTool)
                .put("backgroundTasks", new JSONArray().put(new JSONObject()
                        .put("sessionId", SESSION).put("runId", RUN).put("itemId", "background")
                        .put("status", "BACKGROUND_TASK_STATUS_RUNNING")));
        JSONObject replying = projection("RUNNING", RUN, "not a timestamp", closedReasoning, reply);
        JSONObject tool = item(SESSION, RUN, "tool", "COMMAND_EXECUTION", "running", false);
        JSONObject tools = projection("RUNNING", RUN, "", reply, tool);
        JSONObject waitingForUser = projection("WAITING_INPUT", RUN, "", tool);
        JSONObject idle = projection("IDLE", "", "", tool);

        test.runOnMainSync(() -> {
            HermeshUi ui = new HermeshUi(activity);
            SessionWorkStatus status = new SessionWorkStatus(ui);
            TextView line = (TextView) status.view();
            Dialog dialog = new Dialog(activity);
            try {
                dialog.setContentView(line);
                dialog.show();
                requireLine(status, null, true, "");
                requireLine(status, preparing, true, ui.t("Starting…", "正在启动…"));
                requireLine(status, queued, true, ui.t("Queued", "排队中"));
                requireLine(status, held, true, "");
                requireLine(status, offline, false, "");
                requireLine(status, unscoped, true, ui.t("Working…", "正在处理…"));
                requireLine(status, waiting, true, ui.t("Waiting for model response…", "正在等待模型回复…"));
                requireLine(status, analyzing, true, ui.t("Analyzing results…", "正在分析结果…"));
                requireLine(status, generating, true, ui.t("Generating content…", "正在生成内容…"));
                requireLine(status, thinking, true, ui.t("Thinking…", "正在思考…"));
                requireLine(status, replying, true, ui.t("Replying…", "正在回复…"));
                requireLine(status, tools, true, ui.t("Running tools…", "正在运行工具…"));
                requireLine(status, tools, false, ui.t("Reconnecting…", "正在重新连接…"));
                status.update("different-machine", SESSION, tools, true);
                require(!line.isShown() && line.getText().length() == 0, "A different machine clears the phase");
                status.update(MACHINE, "different-session", tools, true);
                require(!line.isShown() && line.getText().length() == 0, "A different session clears the phase");
                requireLine(status, replying, true, ui.t("Replying…", "正在回复…"));
                requireLine(status, waitingForUser, true, "");
                requireLine(status, idle, true, "");
            } finally {
                dialog.dismiss();
            }
        });
    }

    private static JSONObject projection(String status, String run, String quiet, JSONObject... items)
            throws Exception {
        JSONArray rows = new JSONArray();
        for (JSONObject item : items) rows.put(item);
        JSONObject progress = new JSONObject();
        if (!quiet.isEmpty()) progress.put("quietSince", quiet);
        return new JSONObject().put("session", new JSONObject().put("machineId", MACHINE).put("sessionId", SESSION)
                .put("status", "SESSION_STATUS_" + status).put("activeRunId", run).put("progress", progress))
                .put("items", rows);
    }

    private static JSONObject item(String session, String run, String id, String kind, String status, boolean streaming)
            throws Exception {
        return new JSONObject().put("sessionId", session).put("runId", run).put("itemId", id)
                .put("kind", "TURN_ITEM_KIND_" + kind).put("status", status).put("streaming", streaming)
                .put("text", "Never repeat the contents of a turn item in the status line.");
    }

    private static void requireLine(SessionWorkStatus status, JSONObject projection, boolean live, String expected) {
        status.update(MACHINE, SESSION, projection, live);
        TextView line = (TextView) status.view();
        require(Objects.equals(expected, line.getText().toString()) && line.isShown() == !expected.isEmpty(),
                "Expected phase '" + expected + "', got '" + line.getText() + "'");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
