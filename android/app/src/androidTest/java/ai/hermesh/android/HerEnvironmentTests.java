package ai.hermesh.android;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

final class HerEnvironmentTests {
    static void check() throws Exception {
        List<HerEnvironment.Model> models = HerEnvironment.readModels(new JSONObject("""
                {"models":[
                  {"id":"demo/sample","name":"Sample","provider":"demo","available":true,"shown":true,
                   "thinking_levels":["off","high","high"]},
                  {"id":"demo/hidden","available":true},
                  {"id":"demo/unavailable","shown":true}
                ],"providers":[{"id":"demo","name":"Demo"}]}
                """));
        require(models.get(0).label().equals("Sample · Demo"), "model catalog must use the provider's display name");
        require(models.stream().filter(HerEnvironment.Model::selectable).count() == 1,
                "hidden and unavailable models must not become selectable");
        require(models.get(0).levels().equals(List.of("default", "off", "high")),
                "thinking settings must come from the chosen model");

        HerEnvironment.Storage storage = HerEnvironment.readStorage(new JSONObject("""
                {"home":"/home/her/.her","total":12000000000,
                 "parts":[{"kind":"files","bytes":10},{"kind":"conversations","bytes":12000000000}]}
                """));
        require(storage != null && storage.total() == 12_000_000_000L
                        && storage.parts().get(0).kind().equals("conversations"),
                "storage sizes must remain 64-bit and largest first");
        require(HerEnvironment.readStorage(new JSONObject()) == null, "missing storage total is unknown");
        require(HerEnvironment.supports(new JSONObject(), "storage/usage")
                        && !HerEnvironment.supports(new JSONObject("{\"methods\":[\"models/list\"]}"), "storage/usage"),
                "only a known capabilities list disables unsupported reads");

        JSONObject read = HerService.environmentReadCall("machine", HerService.EnvironmentRead.STORAGE, "zh-CN");
        require(read.getString("machineId").equals("machine"), "storage read selects the chosen machine");
        JSONObject request = read.getJSONObject("call").getJSONObject("request");
        require(request.getString("method").equals("storage/usage") && params(request).length() == 0,
                "storage reads cannot carry mutation arguments");
        require(!read.getJSONObject("call").has("connectionId"), "details can load without a chat connection");

        JSONObject change = HerService.modelChangeCall("machine", "live", "conversation", "demo/sample", "high", "en-US");
        JSONObject call = change.getJSONObject("call");
        JSONObject operation = params(call.getJSONObject("request"));
        require(call.getString("connectionId").equals("live") && operation.getString("session_id").equals("conversation"),
                "a mutation must target the selected live conversation");
        JSONObject op = operation.getJSONObject("op");
        require(op.length() == 3 && op.getString("type").equals("set_model")
                        && op.getString("model").equals("demo/sample") && op.getString("thinking").equals("high"),
                "only model and thinking may change");
        JSONObject changeModelOnly = HerService.modelChangeCall("machine", "live", "conversation", "demo/sample", null, "en");
        require(!params(changeModelOnly.getJSONObject("call").getJSONObject("request")).getJSONObject("op").has("thinking"),
                "changing the model lets Her pick the compatible thinking level");

        JSONObject snapshot = new JSONObject("""
                {"session":{"session_id":"conversation","model":"demo/old","thinking":"off"},"last_seq":3}
                """);
        HerService.reduce(snapshot, new JSONObject("""
                {"seq":4,"type":"settings_changed","model":"demo/sample","thinking":"high"}
                """));
        require(snapshot.getJSONObject("session").getString("model").equals("demo/sample")
                        && snapshot.getJSONObject("session").getString("thinking").equals("high"),
                "the live change must come from the server event");

        List<HerEnvironmentPower.Target> power = HerEnvironmentPower.targets(new JSONArray("""
                [{"machineId":"m_aaaaaaaaaaaaaaaaaaaaaaaa","machineName":"Ready","online":true,
                   "status":{"her":{}},"her":{"enabled":true}},
                 {"machineId":"m_bbbbbbbbbbbbbbbbbbbbbbbb","machineName":"Running","online":true,
                   "status":{"her":{"enabled":true,"running":true}}},
                 {"machineId":"m_cccccccccccccccccccccccc","machineName":"Offline","her":{"enabled":true}},
                 {"machineId":"m_dddddddddddddddddddddddd","machineName":"Old","online":true,"status":{}},
                 {"machineId":"m_eeeeeeeeeeeeeeeeeeeeeeee","machineName":"Unsupported","online":true,
                  "status":{"her":{"unsupported":"no her"}}},
                 {"machineId":"m_invalid","machineName":"Not a paired machine","online":true,"status":{"her":{}}}]
                """));
        require(power.size() == 5 && power.stream().filter(HerEnvironmentPower.Target::available).count() == 2,
                "only a live supported paired machine, or one that can be stopped, is actionable");
        require(power.get(0).state() == HerEnvironmentPower.State.OFF && !power.get(0).enabled()
                        && power.get(1).state() == HerEnvironmentPower.State.RUNNING,
                "prefer the live status to cached Her data and show actionable machines first");
    }

    public static void main(String[] args) throws Exception { check(); }

    private static JSONObject params(JSONObject request) throws Exception {
        return new JSONObject(new String(Base64.getDecoder().decode(request.getString("params")), StandardCharsets.UTF_8));
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }
}
