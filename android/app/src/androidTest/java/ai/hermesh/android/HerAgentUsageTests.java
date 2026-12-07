package ai.hermesh.android;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class HerAgentUsageTests {
    static void check() throws JSONException {
        JSONObject snapshot = new JSONObject("""
                {"last_seq":10,"agents":[{"agent_id":"agent-1","status":"running","since":1796380000123.75,
                  "active_task":{"task_id":"live"},"transcript":{"before":"agent-1/i9","items":[
                    {"type":"message","message_id":"message-1","message":{"role":"assistant","content":[
                      {"type":"tool_call","id":"call-1","name":"private-name","arguments":{"private":"discard"}}]}},
                    {"type":"tool_result","call_id":"call-1","result":{"private":"discard"}},
                    {"type":"tool_result","call_id":"older-call","result":{"private":"discard"}},
                    {"type":"task_end","task_id":"old","outcome":"completed","usage":{"per_model":{
                      "model-one":{"input":10,"output":5,"cache_read":2},
                      "model-two":{"cache_write":3,"cost":{"amount":200},"reasoning":99}}}}
                  ]}}]}
                """);
        HerAgentRecords.install(snapshot);
        JSONObject initial = agent(snapshot);
        require(initial.getLong("tokens") == 20 && initial.getInt("steps") == 2 && initial.optBoolean("usage_partial")
                        && initial.getLong("since_ms") == 1796380000123L,
                "Count the cached work, with a partial marker, and preserve the reported running start time.");
        require(!initial.toString().contains("call-1") && !initial.toString().contains("private")
                        && !initial.toString().contains("model-one"),
                "The usage view must expose only totals, not call identifiers, tool input, or model details.");

        nested(snapshot, 11, """
                {"seq":3,"type":"turn_completed","task_id":"live","turn":1,"usage":{"input":6,"output":1}}
                """);
        nested(snapshot, 12, """
                {"seq":4,"type":"turn_completed","task_id":"live","turn":1,"usage":{"input":600}}
                """);
        nested(snapshot, 13, """
                {"seq":5,"type":"tool_started","call_id":"new-call","name":"private-name"}
                """);
        nested(snapshot, 14, """
                {"seq":6,"type":"tool_completed","call_id":"new-call","result":{"private":"discard"}}
                """);
        require(agent(snapshot).getLong("tokens") == 27 && agent(snapshot).getInt("steps") == 3,
                "Count each live turn and call once, even if the call's result or an overlapping event arrives.");

        nested(snapshot, 15, """
                {"seq":7,"type":"task_completed","task_id":"live","usage":{"per_model":{"model-one":{
                    "input":10,"output":4,"cache_read":8,"cache_write":1}}}}
                """);
        HerService.reduce(snapshot, new JSONObject("""
                {"seq":16,"type":"agent_status","status":"completed","agent_id":"agent-1","elapsed_ms":45000,
                 "usage":{"per_model":{"model-one":{"input":5000}}}}
                """));
        JSONObject settled = agent(snapshot);
        require(settled.getLong("tokens") == 43 && settled.getLong("elapsed_ms") == 45_000
                        && settled.optBoolean("usage_partial") && !settled.has("since_ms"),
                "Replace live turn usage with final task usage once, not with last-round status usage.");

        JSONObject empty = new JSONObject().put("agents", new JSONArray().put(new JSONObject()
                .put("agent_id", "agent-1").put("status", "running")
                .put("transcript", new JSONObject().put("items", new JSONArray()))));
        HerAgentRecords.install(empty);
        require(!agent(empty).has("tokens") && agent(empty).getInt("steps") == 0 && !agent(empty).optBoolean("usage_partial"),
                "A known empty record has zero steps; unknown tokens must not be presented as zero.");
        nested(empty, 1, """
                {"seq":1,"type":"task_started","task_id":"only"}
                """);
        nested(empty, 2, """
                {"seq":2,"type":"turn_completed","task_id":"only","turn":1,
                 "usage":{"input":9223372036854775807,"output":50,"cache_read":-1,"cache_write":"10"}}
                """);
        require(agent(empty).getLong("tokens") == Long.MAX_VALUE, "Large token counts saturate without overflow.");
    }

    private static JSONObject agent(JSONObject source) throws JSONException {
        return HerAgentRecords.displaySnapshot(source).getJSONArray("agents").getJSONObject(0);
    }

    private static void nested(JSONObject snapshot, long seq, String event) throws JSONException {
        HerService.reduce(snapshot, new JSONObject().put("seq", seq).put("type", "agent_event")
                .put("agent_id", "agent-1").put("event", new JSONObject(event)));
    }

    private static void require(boolean matches, String message) {
        if (!matches) throw new AssertionError(message);
    }
}
