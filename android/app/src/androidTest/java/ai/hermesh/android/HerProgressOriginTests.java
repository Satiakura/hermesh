package ai.hermesh.android;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.List;

final class HerProgressOriginTests {
    private static final String SESSION = "native-session";
    private static final String AGENT = "agent-1";

    static void check() throws Exception {
        JSONObject live = snapshot();
        event(live, """
                {"seq":1,"type":"task_started","task_id":"t1"}
                """);
        event(live, """
                {"seq":2,"type":"message_completed","message_id":"u1","message":{"role":"user","ts":1780000000000,"content":[
                   {"type":"text","text":"Review the notes\\n\\nAttached files:\\n- /private/cache"},
                   {"type":"text","text":"<resource uri=\\"her-reply:q\\">private quoted material</resource>"}]}}
                """);
        event(live, """
                {"seq":3,"type":"message_completed","message_id":"a1","message":{"role":"assistant","content":[
                   {"type":"tool_call","id":"spawn-1","name":"spawn_agent","arguments":{"task":"private task arguments"}}]}}
                """);
        event(live, """
                {"seq":4,"type":"agent_started","agent_id":"agent-1","call_id":"spawn-1","name":"Reviewer","session_file":"/private/agent"}
                """);
        require(resolve(live) == null, "An unconfirmed tool call must not show a source.");
        event(live, """
                {"seq":5,"type":"tool_completed","call_id":"spawn-1","result":{"call_id":"spawn-1",
                  "tool_name":"spawn_agent","is_error":false,"details":{"agent_id":"agent-1","session_file":"/private/agent"}}}
                """);
        HerProgressOrigin.Origin owner = resolve(live);
        require(owner != null && owner.kind() == HerProgressOrigin.Kind.OWNER && owner.messageId().equals("u1")
                        && owner.text().equals("Review the notes") && owner.at() == 1780000000000L
                        && owner.routine().isEmpty() && owner.run().isEmpty(),
                "The live native start, owner input and successful spawn should attest only visible source words.");
        JSONObject displayed = HerAgentRecords.displaySnapshot(live, true);
        JSONObject row = displayed.getJSONArray("agents").getJSONObject(0);
        require("spawn-1".equals(row.optString("call_id")) && !row.toString().contains("private")
                        && HerProgressOrigin.resolve(displayed, "other-conversation", AGENT) == null
                        && HerProgressOrigin.resolve(HerAgentRecords.displaySnapshot(live), SESSION, AGENT) == null,
                "Do not publish tool args, file paths or a display proof for another or unverified snapshot.");

        event(live, """
                {"seq":6,"type":"message_completed","message_id":"u2","message":{"role":"user","content":[{"type":"text","text":"Steer it instead"}]}}
                """);
        require(resolve(live) == null, "A second input in the same task removes the causal source.");
        event(live, """
                {"seq":7,"type":"session_rewound","message_id":"unloaded","removed_agents":["agent-1"]}
                """);
        require(resolve(live) == null, "A rewind retires source proof with its agent.");

        JSONObject history = closedOwner();
        require(resolve(history) != null, "A fully bounded historical task can restore the same proof.");
        history.getJSONObject("transcript").put("before", "i25");
        require(resolve(history) == null, "Do not infer a task start from a truncated history page.");
        JSONArray withBoundary = new JSONArray().put(new JSONObject("""
                {"type":"task_end","task_id":"t1","outcome":"completed"}
                """));
        JSONArray complete = history.getJSONObject("transcript").getJSONArray("items");
        for (int i = 0; i < complete.length(); i++) withBoundary.put(complete.getJSONObject(i));
        history.getJSONObject("transcript").put("items", withBoundary);
        require(resolve(history) != null, "A known previous task end bounds fully loaded history after a page cutoff.");

        for (String blocked : List.of(
                "{\"type\":\"message\",\"message_id\":\"u2\",\"message\":{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"Steer\"}]}}",
                "{\"type\":\"message\",\"message_id\":\"wake\",\"message\":{\"role\":\"user\"},\"mail\":{\"kind\":\"news\"}}",
                "{\"type\":\"card_resolved\",\"card_id\":\"card\"}",
                "{\"type\":\"message\",\"message_id\":\"a2\",\"message\":{\"role\":\"assistant\",\"content\":[{\"type\":\"tool_call\",\"id\":\"spawn-1\",\"name\":\"another\"}]}}",
                "{\"type\":\"tool_result\",\"call_id\":\"spawn-1\",\"result\":{\"is_error\":true}}",
                "{\"type\":\"message\",\"message_id\":\"u1\",\"message\":{\"role\":\"assistant\",\"content\":[]}}")) {
            JSONObject ambiguous = closedOwner();
            JSONArray items = ambiguous.getJSONObject("transcript").getJSONArray("items");
            items.put(4, items.getJSONObject(3));
            items.put(3, new JSONObject(blocked));
            require(resolve(ambiguous) == null, "Never choose a source after a competing or ambiguous boundary.");
        }
        JSONObject mismatched = closedOwner();
        mismatched.getJSONObject("transcript").getJSONArray("items").getJSONObject(2)
                .getJSONObject("result").getJSONObject("details").put("agent_id", "another-agent");
        require(resolve(mismatched) == null, "The spawn result must identify this exact agent.");
        JSONObject duplicates = closedOwner();
        duplicates.getJSONArray("agents").put(new JSONObject().put("agent_id", "another-agent").put("call_id", "spawn-1"));
        require(resolve(duplicates) == null, "Two agents must not claim the same native spawn call.");

        JSONObject routine = closedOwner();
        JSONObject input = routine.getJSONObject("transcript").getJSONArray("items").getJSONObject(0);
        input.put("mail", new JSONObject("""
                {"id":"m1","kind":"routine","status":"completed","routine_id":"rt-1","from":{"id":"run-1","name":"Morning notes"}}
                """));
        HerProgressOrigin.Origin source = resolve(routine);
        require(source != null && source.kind() == HerProgressOrigin.Kind.ROUTINE && source.text().equals("Morning notes")
                        && source.routine().equals("rt-1") && source.run().equals("run-1"),
                "Routine source comes from typed mail, not from its prompt text.");
        input.getJSONObject("mail").remove("routine_id");
        source = resolve(routine);
        require(source != null && source.routine().isEmpty() && source.run().isEmpty(),
                "Older routine mail may explain the source but cannot link an unverified run.");

        JSONObject gap = closedOwner();
        gap.getJSONObject("transcript").put("origin_history_gap", true);
        require(resolve(gap) == null, "Missing history cannot attest an implicit task start.");
        event(gap, """
                {"seq":1,"type":"task_started","task_id":"t3"}
                """);
        event(gap, """
                {"seq":2,"type":"message_completed","message_id":"photo","message":{"role":"user","content":[
                    {"type":"image","mime_type":"image/png","data":"image-bytes-must-not-be-in-proof"}]}}
                """);
        event(gap, """
                {"seq":3,"type":"message_completed","message_id":"a3","message":{"role":"assistant","content":[
                    {"type":"tool_call","name":"spawn_agent","id":"spawn-3","arguments":{}}]}}
                """);
        event(gap, """
                {"seq":4,"type":"agent_started","agent_id":"agent-1","call_id":"spawn-3"}
                """);
        event(gap, """
                {"seq":5,"type":"tool_completed","call_id":"spawn-3","result":{"call_id":"spawn-3","tool_name":"spawn_agent",
                    "is_error":false,"details":{"agent_id":"agent-1"}}}
                """);
        owner = resolve(gap);
        require(owner != null && owner.kind() == HerProgressOrigin.Kind.OWNER && owner.messageId().equals("photo")
                        && owner.text().isEmpty() && !owner.json().toString().contains("image-bytes"),
                "Fresh exact live proof works after a gap, never projecting image bytes.");
    }

    private static JSONObject snapshot() throws JSONException {
        return new JSONObject("""
                {"session":{"session_id":"native-session"},"transcript":{"items":[]},"agents":[]}
                """);
    }

    private static JSONObject closedOwner() throws JSONException {
        return new JSONObject("""
                {"session":{"session_id":"native-session"},
                 "agents":[{"agent_id":"agent-1","call_id":"spawn-1","status":"completed"}],
                 "transcript":{"items":[
                   {"type":"message","message_id":"u1","message":{"role":"user","content":[{"type":"text","text":"Read the notes"}]}},
                   {"type":"message","message_id":"a1","message":{"role":"assistant","content":[{"type":"tool_call","id":"spawn-1","name":"spawn_agent","arguments":{}}]}},
                   {"type":"tool_result","call_id":"spawn-1","result":{"call_id":"spawn-1","tool_name":"spawn_agent","is_error":false,"details":{"agent_id":"agent-1"}}},
                   {"type":"task_end","task_id":"t2","outcome":"completed"}]}}
                """);
    }

    private static void event(JSONObject snapshot, String event) throws JSONException {
        HerService.reduce(snapshot, new JSONObject(event));
    }

    private static HerProgressOrigin.Origin resolve(JSONObject raw) {
        return HerProgressOrigin.resolve(HerAgentRecords.displaySnapshot(raw, true), SESSION, AGENT);
    }

    private static void require(boolean value, String why) {
        if (!value) throw new AssertionError(why);
    }
}
