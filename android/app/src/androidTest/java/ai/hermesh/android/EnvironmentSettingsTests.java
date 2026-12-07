package ai.hermesh.android;

import org.json.JSONArray;
import org.json.JSONObject;

final class EnvironmentSettingsTests {
    static void check() throws Exception {
        JSONObject machine = new JSONObject().put("machineId", "machine-fixture");
        require(EnvironmentSettings.canRemoveMachine(machine), "Standalone machine was not removable");
        require(!EnvironmentSettings.canRemoveMachine(machine.put("local", true)), "Local machine was removable");
        machine.remove("local");
        require(!EnvironmentSettings.canRemoveMachine(machine.put("deviceKeyId", "trusted-key")),
                "A trusted device's execution machine was removable");
        require(!EnvironmentSettings.canRemoveMachine(new JSONObject()), "A machine without an ID was removable");

        JSONObject project = new JSONObject().put("machineId", "machine-fixture").put("projectId", "project")
                .put("workspace", "WORKSPACE_WORKTREE").put("path", "/work/project");
        require(EnvironmentSettings.sameProject(project, new JSONObject(project.toString())),
                "An unchanged project was not editable");
        require(!EnvironmentSettings.sameProject(project, new JSONObject(project.toString()).put("path", "/other")),
                "A replaced project folder was accepted");
        require(!EnvironmentSettings.sameProject(project, new JSONObject(project.toString())
                        .put("description", "changed elsewhere")), "A stale project edit was accepted");
        require(!EnvironmentSettings.canEditProject(project.put("agents", new JSONArray().put("claude"))),
                "An edit could drop a legacy agent restriction");
        require(EnvironmentSettings.supports(null, "ListWorkspaces"), "Unknown machine version was disabled");
        require(!EnvironmentSettings.supports(new JSONObject().put("methods", new JSONArray().put("ListFolders")),
                "ListWorkspaces"), "A machine missing ListWorkspaces was advertised as supported");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
