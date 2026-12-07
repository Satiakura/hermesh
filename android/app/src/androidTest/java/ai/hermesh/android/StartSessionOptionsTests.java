package ai.hermesh.android;

import org.json.JSONObject;

import java.util.List;

/** Captured catalog/refs shapes exercised by Android's actual StartSession request builder. */
final class StartSessionOptionsTests {
    private StartSessionOptionsTests() {}

    static void run() throws Exception {
        JSONObject provider = new JSONObject("""
                {"instanceId":"codex","models":[
                  {"slug":"fast","optionDescriptors":[
                    {"id":"thought_level","type":"OPTION_DESCRIPTOR_TYPE_SELECT","role":"reasoning",
                     "currentValue":{"stringValue":"retired"},
                     "choices":[{"id":"low"},{"id":"medium","isDefault":true}]},
                    {"id":"fastMode","type":"OPTION_DESCRIPTOR_TYPE_BOOLEAN","currentValue":{"boolValue":false}}]},
                  {"slug":"large","isDefault":true,"optionDescriptors":[
                    {"id":"thought_level","type":"OPTION_DESCRIPTOR_TYPE_SELECT","role":"reasoning",
                     "currentValue":{"stringValue":"medium"},
                     "choices":[{"id":"medium"},{"id":"high","label":"High"}]}]}
                ]}
                """);
        JSONObject machine = new JSONObject("""
                {"status":{"agents":[{"name":"other","defaults":{"model":"unused"}},
                  {"name":"codex","defaults":{"model":"fast"},"own":{"model":"large","effort":"medium"}}]}}
                """);
        List<JSONObject> models = List.of(provider.getJSONArray("models").getJSONObject(0),
                provider.getJSONArray("models").getJSONObject(1));
        JSONObject configured = StartSessionDialog.modelEntry(models, StartSessionDialog.agentDefault(machine, provider, "model"));
        JSONObject catalogDefault = StartSessionDialog.modelEntry(models, "");
        require("fast".equals(configured.getString("slug")) && "large".equals(catalogDefault.getString("slug")),
                "configured host default and catalog default resolve independently");
        require("medium".equals(StartSessionDialog.agentDefault(machine, provider, "effort")),
                "the agent's own setting supplies a missing host default");
        require(StartSessionDialog.modelSelection("codex", false, configured, "").length() == 1,
                "an untouched default lets the host resolve its current settings");
        JSONObject explicit = StartSessionDialog.modelSelection("codex", true, configured, "high");
        JSONObject options = explicit.getJSONObject("options");
        require("fast".equals(explicit.getString("model"))
                        && "medium".equals(options.getJSONObject("thought_level").getString("stringValue"))
                        && !options.getJSONObject("fastMode").getBoolean("boolValue"),
                "an incompatible effort falls back to a valid choice, retaining typed defaults");
        JSONObject deliberateEffort = StartSessionDialog.modelSelection("codex", false, configured, "low");
        require("fast".equals(deliberateEffort.getString("model")) &&
                        "low".equals(deliberateEffort.getJSONObject("options").getJSONObject("thought_level").getString("stringValue")),
                "choosing effort binds the concrete default model and advertised option id");
        require("High".equals(StartSessionDialog.reasoning(catalogDefault, "high").label("high"))
                        && StartSessionDialog.reasoning(StartSessionDialog.modelEntry(models, "unlisted"), "") == null,
                "effort labels come from the selected model; unlisted models receive no guessed option");

        JSONObject project = new JSONObject("""
                {"projectId":"service","repo":true,"workspace":"WORKSPACE_WORKTREE","defaultBaseRef":"release"}
                """);
        StartSessionDialog.Branches refs = StartSessionDialog.Branches.read(new JSONObject("""
                {"repo":true,"branch":"main","defaultBranch":"main",
                 "branches":["topic","main","release","linked","hermesh/s_123"],
                 "worktreeBranches":["linked","main"]}
                """));
        require(refs.choices(true).equals(List.of("main", "topic", "release", "linked")) &&
                        refs.choices(false).equals(List.of("main", "topic", "release")),
                "an isolated worktree can start from other checkouts without exposing Hermesh transient refs");
        require(StartSessionDialog.workspaceRequest(project, "", refs, "", "", false) == null,
                "an untouched project uses the machine's default workspace strategy");
        JSONObject worktree = StartSessionDialog.workspaceRequest(project, "", refs, "topic", "linked", true);
        require("WORKSPACE_WORKTREE".equals(worktree.getString("mode"))
                        && "topic".equals(worktree.getString("baseRef")) && worktree.getBoolean("fromRemote")
                        && !worktree.has("branch") && !worktree.has("worktreePath"),
                "a remote worktree uses an explicit base without setting its branch or path");
        JSONObject fetchDefault = StartSessionDialog.workspaceRequest(project, "", refs, "", "", true);
        require("release".equals(fetchDefault.getString("baseRef")) && fetchDefault.getBoolean("fromRemote"),
                "fetching the worktree default uses the configured project base");
        JSONObject retired = StartSessionDialog.workspaceRequest(project, "WORKSPACE_WORKTREE", refs, "retired", "", true);
        require(retired.length() == 1 && "WORKSPACE_WORKTREE".equals(retired.optString("mode")),
                "the origin preference for a vanished explicit base never fetches a different branch");
        JSONObject inPlace = StartSessionDialog.workspaceRequest(project, "WORKSPACE_IN_PLACE", refs, "release", "topic", true);
        require("topic".equals(inPlace.getString("branch")) && !inPlace.has("baseRef") && !inPlace.has("fromRemote"),
                "switching the active project checkout cannot inherit worktree options");
        for (String unavailable : List.of("main", "linked", "hermesh/s_123", "unlisted")) {
            require(!StartSessionDialog.workspaceRequest(project, "WORKSPACE_IN_PLACE", refs, "", unavailable, false)
                    .has("branch"), "current or unavailable branches cannot trigger a checkout");
        }
        StartSessionDialog.Branches remoteDefault = new StartSessionDialog.Branches(
                "main", "default-on-origin", List.of("main"), List.of());
        require(!remoteDefault.canCheckout("default-on-origin") && remoteDefault.canUseBase("default-on-origin", true),
                "an advertised remote default can be fetched but is not a valid local checkout");
        JSONObject pinned = new JSONObject("""
                {"repo":true,"workspace":"WORKSPACE_WORKTREE","defaultBaseRef":"v1.0"}
                """);
        require(StartSessionDialog.workspaceRequest(pinned, "", refs, "", "", true) == null,
                "a tag default is left to the host and never fetched as a branch");
        require(StartSessionDialog.workspaceRequest(new JSONObject(), "WORKSPACE_WORKTREE", refs, "topic", "", true) == null,
                "non-Git projects never send Git parameters");
        JSONObject request = StartSessionDialog.startRequest("m1", "scratch", deliberateEffort, worktree,
                false, StartSessionDialog.Permission.SUPERVISED, "Build the example", "en");
        require(request.getJSONObject("workspace").length() == 1
                        && "WORKSPACE_IN_PLACE".equals(request.getJSONObject("workspace").getString("mode"))
                        && request.getJSONObject("modelSelection").equals(deliberateEffort),
                "Scratch uses only its in-place strategy while retaining the selected model options");
    }

    public static void main(String[] args) throws Exception {
        run();
    }

    private static void require(boolean result, String description) {
        if (!result) throw new AssertionError("New coding session: " + description);
    }
}
