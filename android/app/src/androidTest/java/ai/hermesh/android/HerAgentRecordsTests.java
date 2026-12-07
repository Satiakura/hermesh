package ai.hermesh.android;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.List;

final class HerAgentRecordsTests {
    static void check() throws Exception {
        JSONObject snapshot = new JSONObject("""
                {"session":{"session_id":"conversation"},"last_seq":10,
                 "transcript":{"items":[{"type":"message","message_id":"main-only"}],"before":"i99"},
                 "agents":[{"agent_id":"agent-1","name":"Reviewer","description":"Review the notes","status":"running",
                   "session_file":"/private/other-conversation",
                   "active_task":{"task_id":"agent-turn","approvals":[{"call_id":"offer","name":"edit","args":{"path":"private"}}]},
                   "transcript":{"before":"agent-1/i42","items":[
                     {"type":"message","message_id":"task-brief","message":{"role":"user","content":[
                       {"type":"text","text":"You are a sub-agent.\\n<task>Check the notes</task>"}]}},
                     {"type":"message","message_id":"first","message":{"role":"assistant","content":[
                       {"type":"thinking","text":"private reasoning"},{"type":"tool_call","arguments":{"text":"private input"}},
                       {"type":"text","text":"First update"}]}},
                     {"type":"tool_result","result":{"text":"private tool output"}}
                   ]}},
                  {"agent_id":"agent-2","status":"completed","transcript":{"before":"i90","items":[]}}]}
                """);
        HerAgentRecords.install(snapshot);
        JSONObject initial = agent(snapshot, 0);
        require(initial.optBoolean("waiting") && !initial.has("active_task") && !initial.has("session_file"),
                "Expose waiting status without leaking the sub-agent's approval or session path.");
        require("offer".equals(HerApproval.pending(snapshot).call()), "Keep the existing scoped approval active.");
        JSONArray tail = steps(snapshot, 0);
        require(tail.length() == 2 && "Check the notes".equals(tail.getJSONObject(0).optString("text"))
                        && "First update".equals(tail.getJSONObject(1).optString("text")),
                "Render visible sub-agent messages and not wrapper instructions, reasoning, calls or results.");
        require("agent-1/i42".equals(initial.getJSONObject("transcript").optString("before"))
                        && !agent(snapshot, 1).getJSONObject("transcript").has("before"),
                "A main-conversation cursor must not be used for a sub-agent.");

        nested(snapshot, 11, """
                {"seq":5,"type":"message_completed","message_id":"new","message":{"role":"assistant","content":[
                  {"type":"text","text":"Latest visible report"},{"type":"image","data":"private image"}]}}
                """);
        nested(snapshot, 12, """
                {"seq":6,"type":"message_completed","message_id":"new","message":{"role":"assistant","content":[
                  {"type":"text","text":"Duplicate replay"}]}}
                """);
        nested(snapshot, 13, """
                {"seq":7,"type":"approval_resolved","call_id":"offer"}
                """);
        nested(snapshot, 14, """
                {"seq":8,"type":"task_completed","task_id":"agent-turn","ts":1796380000123,"usage":{"private":"discard"}}
                """);
        JSONArray updated = steps(snapshot, 0);
        require(updated.length() == 4 && "Latest visible report".equals(updated.getJSONObject(2).optString("text"))
                        && "task:agent-turn".equals(updated.getJSONObject(3).optString("id"))
                        && updated.getJSONObject(3).getLong("ts") == 1796380000123L
                        && !updated.getJSONObject(3).has("usage"),
                "Apply nested live events once and project only a completed task's metadata.");
        require(HerApproval.pending(snapshot) == null && !agent(snapshot, 0).optBoolean("waiting"),
                "A resolved request must still disappear from the private approval flow.");
        HerService.reduce(snapshot, new JSONObject("""
                {"seq":15,"type":"agent_status","agent_id":"agent-1","status":"failed","elapsed_ms":8123,
                 "summary":"Could not finish","error":{"message":"The source was unavailable","data":{"private":"discard"}}}
                """));
        JSONObject failure = agent(snapshot, 0);
        require("The source was unavailable".equals(failure.optString("error")) && failure.optLong("elapsed_ms") == 8123
                        && "Could not finish".equals(failure.optString("summary")),
                "Retain the failure summary and time but never expose wire error data.");
        require(HerAgentRecords.displaySnapshot(snapshot).getJSONObject("transcript").getJSONArray("items").length() == 1,
                "Do not splice a sub-agent record into its parent transcript.");

        JSONObject history = new JSONObject("""
                {"before":"agent-1/i5","items":[{"type":"message","message_id":"older","message":{"role":"assistant","content":[
                    {"type":"text","text":"Earlier report"},{"type":"thinking","text":"private older thought"}]}}]}
                """);
        JSONObject projected = HerAgentRecords.history(history, "agent-1", "agent-1/i42");
        require("agent-1/i5".equals(projected.optString("before"))
                        && "Earlier report".equals(projected.getJSONArray("items").getJSONObject(0).optString("text")),
                "Return only safe rows and a strictly earlier cursor for this sub-agent.");
        for (String bad : List.of("i5", "agent-2/i5", "agent-1/i42", "agent-1/i43", "agent-1/i05")) {
            try {
                HerAgentRecords.history(new JSONObject().put("before", bad).put("items", new JSONArray()),
                        "agent-1", "agent-1/i42");
                throw new AssertionError("Accepted a wrong scoped cursor: " + bad);
            } catch (JSONException expected) {
                // Cursor must move backward in this sub-agent's own record.
            }
        }
        JSONObject fields = HerService.agentHistoryRequest("workspace", "device", "machine", "bot", "conversation",
                "attached", "agent-1", "agent-1/i42");
        require(fields.length() == 8 && "attached".equals(fields.optString("connection"))
                        && "agent-1".equals(fields.optString("agent")) && "agent-1/i42".equals(fields.optString("before"))
                        && "conversation".equals(fields.optString("session")) && "workspace".equals(fields.optString("owner"))
                        && "device".equals(fields.optString("device")) && "machine".equals(fields.optString("machine"))
                        && "bot".equals(fields.optString("bot")),
                "The history read includes the complete authorized target and nothing else.");
        checkBoundedSnapshot();
        checkAuthoritativeActivity();
    }

    private static void checkBoundedSnapshot() throws JSONException {
        JSONArray raw = new JSONArray();
        for (int i = 0; i < 100; i++) {
            raw.put(new JSONObject().put("type", "task_end").put("task_id", "task-" + i).put("outcome", "completed"));
        }
        for (String wireCursor : List.of("agent-1/i42", "", "i42", "agent-1/i9223372036854775806")) {
            JSONObject page = new JSONObject().put("items", raw);
            if (!wireCursor.isEmpty()) page.put("before", wireCursor);
            JSONObject snapshot = new JSONObject().put("agents", new JSONArray(List.of(new JSONObject()
                    .put("agent_id", "agent-1").put("status", "running").put("description", "Keep this description")
                    .put("transcript", page))));
            HerAgentRecords.install(snapshot);
            JSONObject top = agent(snapshot, 0);
            JSONObject transcript = top.getJSONObject("transcript");
            JSONArray tail = transcript.getJSONArray("items");
            require(tail.length() == 80 && "task:task-20".equals(tail.getJSONObject(0).optString("id"))
                            && "task:task-99".equals(tail.getJSONObject(79).optString("id"))
                            && "Keep this description".equals(top.optString("description")) && "running".equals(top.optString("status")),
                    "Bound the recent raw snapshot while preserving its agent metadata.");
            String before = transcript.optString("before");
            switch (wireCursor) {
                case "agent-1/i42" -> require(before.equals("agent-1/i62") && !transcript.optBoolean("truncated"),
                        "Keep all dropped raw rows pageable by shifting the known anchor.");
                case "" -> require(before.equals("agent-1/i20") && !transcript.optBoolean("truncated"),
                        "An original snapshot without a cursor starts at index zero.");
                case "i42" -> require(before.isEmpty() && transcript.optBoolean("truncated"),
                        "Do not invent an anchor from an old ambiguous cursor.");
                default -> require(before.equals(wireCursor) && transcript.optBoolean("truncated"),
                        "Keep the server's anchor without overflowing its index.");
            }
        }
    }

    private static void checkAuthoritativeActivity() throws JSONException {
        JSONObject snapshot = new JSONObject("""
                {"session":{"session_id":"conversation"},"agents":[
                 {"agent_id":"agent-1","name":"Shared name","status":"running"},
                 {"agent_id":"agent-2","name":"Shared name","status":"running"}]}
                """);
        HerService.reduce(snapshot, new JSONObject("""
                {"seq":1,"type":"agent_status","agent_id":"unknown","status":"running","name":"Invented"}
                """));
        HerService.reduce(snapshot, new JSONObject("""
                {"seq":2,"type":"agent_event","agent_id":"unknown","event":{"seq":1,"type":"task_started","task_id":"t1"}}
                """));
        require(agents(snapshot).length() == 2, "Neither status nor nested events may invent an agent.");
        nested(snapshot, 3, """
                {"seq":6,"type":"task_started","task_id":"t1"}
                """);
        nested(snapshot, 4, """
                {"seq":7,"type":"approval_requested","call_id":"review"}
                """);
        nested(snapshot, 5, """
                {"seq":5,"type":"approval_resolved","call_id":"review"}
                """);
        require(agent(snapshot, 0).optBoolean("waiting"), "An older sub-agent event cannot replace current activity.");
        HerService.reduce(snapshot, new JSONObject("""
                {"seq":6,"type":"agent_started","agent_id":"agent-1","name":"New launch"}
                """));
        require(agents(snapshot).length() == 2 && "agent-2".equals(agent(snapshot, 0).optString("agent_id"))
                        && "New launch".equals(agent(snapshot, 1).optString("name")) && !agent(snapshot, 1).optBoolean("waiting"),
                "A new start replaces the exact prior row and leaves similarly named agents alone.");
        HerService.reduce(snapshot, new JSONObject("""
                {"seq":7,"type":"session_rewound","message_id":"earlier-cut","removed_agents":["agent-1"]}
                """));
        HerService.reduce(snapshot, new JSONObject("""
                {"seq":8,"type":"agent_status","agent_id":"agent-1","status":"running"}
                """));
        require(agents(snapshot).length() == 1 && "agent-2".equals(agent(snapshot, 0).optString("agent_id")),
                "A rewound agent disappears and a late status cannot restore it.");
        HerService.reduce(snapshot, new JSONObject("""
                {"seq":9,"type":"agent_status","agent_id":"agent-2","status":"completed"}
                """));
        require("completed".equals(agent(snapshot, 0).optString("status")), "A known agent's terminal status stays visible.");

        JSONArray raw = new JSONArray().put(new JSONObject().put("agent_id", "long-running").put("status", "running"))
                .put(new JSONObject().put("agent_id", "dup").put("status", "running"));
        for (int i = 0; i < 70; i++) raw.put(new JSONObject().put("agent_id", "old-" + i).put("status", "completed"));
        raw.put(new JSONObject().put("agent_id", "dup").put("status", "failed"));
        snapshot.put("agents", raw);
        JSONArray display = agents(snapshot);
        require(display.length() == 64 && "long-running".equals(display.getJSONObject(0).optString("agent_id")),
                "A long-lived running row survives the bounded history projection.");
        for (int i = 0; i < display.length(); i++) require(!"dup".equals(display.getJSONObject(i).optString("agent_id")),
                "Do not display an agent with conflicting duplicate snapshot rows.");
    }

    private static void nested(JSONObject snapshot, int seq, String event) throws JSONException {
        HerService.reduce(snapshot, new JSONObject().put("seq", seq).put("type", "agent_event")
                .put("agent_id", "agent-1").put("event", new JSONObject(event)));
    }

    private static JSONObject agent(JSONObject snapshot, int index) throws JSONException {
        return agents(snapshot).getJSONObject(index);
    }

    private static JSONArray agents(JSONObject snapshot) throws JSONException {
        return HerAgentRecords.displaySnapshot(snapshot).getJSONArray("agents");
    }

    private static JSONArray steps(JSONObject snapshot, int index) throws JSONException {
        return agent(snapshot, index).getJSONObject("transcript").getJSONArray("items");
    }

    private static void require(boolean matches, String message) {
        if (!matches) throw new AssertionError(message);
    }
}
