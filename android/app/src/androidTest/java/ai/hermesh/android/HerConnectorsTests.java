package ai.hermesh.android;

import org.json.JSONArray;
import org.json.JSONObject;

final class HerConnectorsTests {
    static void check() throws Exception {
        JSONObject raw = new JSONObject("""
                {"name":"github","layer":"user","editable":true,"enabled":true,"transport":"http",
                 "summary":"https://provider.example.test/private/mcp?do_not_display=value",
                 "account":"private-account","credentials":["private-credential"],
                 "status":{"state":"ok","tools":2,"error":"private-error-context"}}
                """);
        JSONObject list = view("machine-1", raw);
        JSONObject selected = first(list);
        require(selected.getBoolean("canToggle") && selected.getString("group").equals("development"),
                "The user-owned remote connector is not editable in its group");
        require(selected.getString("summary").equals("https://provider.example.test")
                        && !selected.toString().contains("private") && !selected.toString().contains("do_not_display"),
                "The UI projection retained unrelated endpoint or account details");
        HerConnectors.Call disable = HerConnectors.scopedEdit(list, selected, false);
        require(disable != null && disable.method.equals("config/write") && !disable.params.has("cwd")
                        && disable.params.getString("layer").equals("user"), "Invalid connector settings route");
        JSONArray edits = disable.params.getJSONArray("edits");
        JSONObject edit = edits.getJSONObject(0);
        require(edits.length() == 1 && edit.getString("key_path").equals("mcp_servers.github.enabled")
                        && edit.getString("merge").equals("replace") && !edit.getBoolean("value"),
                "Disabling changed more than the connector flag");

        JSONObject disabled = view("machine-1", copy(raw).put("enabled", false).put("disabled_by", "user"));
        HerConnectors.Call restore = HerConnectors.scopedEdit(disabled, first(disabled), true);
        require(restore != null && restore.params.getJSONArray("edits").getJSONObject(0).has("value")
                        && restore.params.getJSONArray("edits").getJSONObject(0).isNull("value"),
                "Enabling did not clear the existing user flag");
        require(HerConnectors.scopedEdit(disabled, selected, false) == null
                        && HerConnectors.scopedEdit(view("machine-2", raw), selected, false) == null
                        && HerConnectors.scopedEdit(view("machine-1", copy(raw)
                        .put("summary", "https://other.example.test/mcp")), selected, false) == null,
                "A stale or moved connector was edited");
        for (JSONObject unsafe : new JSONObject[]{
                copy(raw).put("name", "github.enabled"),
                copy(raw).put("transport", "stdio"),
                copy(raw).put("connector", "managed-example"),
                copy(raw).put("layer", "user_project"),
                copy(raw).put("disabled_by", "flag"),
                copy(raw).put("status", new JSONObject().put("state", "untrusted")),
                copy(raw).put("summary", "https://hidden-value@provider.example.test/mcp")}) {
            require(!first(view("machine-1", unsafe)).getBoolean("canToggle"), "An unscoped connector became editable");
        }
        require(HerConnectors.scopedEdit(HerConnectors.connectors("machine-1",
                new JSONObject().put("servers", new JSONArray().put(raw).put(raw))), selected, false) == null,
                "Editing an ambiguous connector was allowed");
        require(HerConnectors.groups().stream().anyMatch(g -> g.id().equals("reference")
                && g.entries().stream().anyMatch(e -> e.id().equals("context7"))), "iOS catalog group was not mapped");
    }

    private static JSONObject copy(JSONObject object) throws Exception { return new JSONObject(object.toString()); }

    private static JSONObject view(String machine, JSONObject row) throws Exception {
        return HerConnectors.connectors(machine, new JSONObject().put("servers", new JSONArray().put(row)));
    }

    private static JSONObject first(JSONObject list) throws Exception {
        return list.getJSONArray("servers").getJSONObject(0);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
