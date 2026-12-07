package ai.hermesh.android;

import org.json.JSONObject;

import java.util.List;

final class MachineAgentTests {
    private MachineAgentTests() {}

    static void run() throws Exception {
        JSONObject machine = new JSONObject("""
                {"machineId":"machine","online":true,"status":{"agents":[
                  {"name":"codex","available":true,"loggedIn":true,
                   "models":[{"id":"a","name":"A","efforts":["medium","high"]},
                             {"id":"b","name":"B","efforts":["medium"]},
                             {"id":"c","name":"C"}],
                   "defaults":{"agent":"codex","model":"a","effort":"high","speed":"AGENT_SPEED_FAST"},
                   "own":{"agent":"codex","model":"b","effort":"medium"}},
                  {"name":"claude","disabled":true,"models":[{"id":"sonnet"}]},
                  {"name":"cursor","available":true,"models":[{"id":"auto"}]},
                  {"name":"opencode","available":true,"loggedIn":true,"modelsState":"error","models":[{"id":"cached"}]},
                  {"name":"goose","problem":"AGENT_PROBLEM_NOT_FOUND"},
                  {"name":"her","available":true}
                ]}}
                """);
        List<MachineAgents.Agent> agents = MachineAgents.agents(machine);
        require(MachineAgents.live(machine) && agents.size() == 4, "only reported coding agents appear");
        MachineAgents.Agent codex = agents.get(0), disabled = agents.get(1), signedOut = agents.get(2);
        require(codex.canEdit() && codex.canToggle(), "an online provider with verified models can be managed");
        require(disabled.canToggle() && !disabled.canEdit(), "a disabled agent remains available for re-enabling");
        require(signedOut.canToggle() && !signedOut.canEdit(), "model defaults require sign-in");
        require(!agents.get(3).canEdit(), "a failed model lookup cannot authorize edits based on stale models");
        require(codex.efforts("").equals(List.of("medium")) && codex.efforts("c").isEmpty(),
                "effort options follow the selected or native model");
        MachineAgents.Defaults next = codex.selectModel(codex.defaults(), "b");
        require(next.effort().isEmpty() && codex.supports(next), "incompatible effort is reset when the model changes");
        MachineAgents.Defaults shared = codex.selectModel(new MachineAgents.Defaults("a", "medium", next.speed()), "b");
        require("medium".equals(shared.effort()), "compatible effort survives a model change");
        require(!codex.supports(new MachineAgents.Defaults("unlisted", "", next.speed()))
                        && !codex.supports(new MachineAgents.Defaults("b", "high", next.speed())),
                "unsupported models and efforts cannot be persisted");
        JSONObject request = MachineAgents.defaultsRequest("machine", "codex", next);
        JSONObject settings = request.getJSONObject("defaults");
        require("machine".equals(request.getString("machineId")) && "codex".equals(settings.getString("agent"))
                        && "b".equals(settings.getString("model")) && settings.getString("effort").isEmpty()
                        && "AGENT_SPEED_FAST".equals(settings.getString("speed")),
                "model and effort updates preserve existing Codex speed using the typed LocalService envelope");
        JSONObject clear = MachineAgents.defaultsRequest("machine", "codex", MachineAgents.Defaults.EMPTY)
                .getJSONObject("defaults");
        require(clear.getString("model").isEmpty() && clear.getString("effort").isEmpty() && !clear.has("speed"),
                "empty overrides follow the agent's own settings");
        require(!MachineAgents.live(new JSONObject("{\"online\":true}"))
                        && !MachineAgents.live(new JSONObject("{\"status\":{}}")),
                "online metadata alone and offline snapshots cannot authorize changes");
    }

    public static void main(String[] args) throws Exception { run(); }

    private static void require(boolean result, String description) {
        if (!result) throw new AssertionError("Machine coding agents: " + description);
    }
}
