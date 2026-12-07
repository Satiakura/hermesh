package ai.hermesh.android;

import org.json.JSONObject;

/** Connector settings presentation only; no account, prompts, browser, or connector calls. */
final class HerConnectorPanelTests {
    private HerConnectorPanelTests() { }

    static void check() throws Exception {
        var rows = HerConnectorPanel.readConnectors(new JSONObject("""
                {"servers":[
                  {"name":"notion","group":"work","layer":"user","transport":"http","enabled":false,
                   "editable":true,"canToggle":true,"status":{"state":"ok","tools":5}},
                  {"name":"github","group":"development","layer":"user","transport":"sse","editable":true,
                   "canToggle":true,"auth":"oauth","auth_state":"logged_in","auth_partial":true,
                   "status":{"state":"needs_login"}},
                  {"name":"fixture-local","group":"other","layer":"user","transport":"stdio","editable":true,"canToggle":true},
                  {"name":"fixture-project","group":"other","layer":"project","transport":"http",
                   "editable":true,"canToggle":true},
                  {"name":"fixture-policy","group":"other","layer":"user","transport":"http",
                   "editable":true,"canToggle":false},
                  {"name":"notion","group":"other","layer":"project","transport":"stdio"}]}
                """));
        require(rows.size() == 5 && "GitHub".equals(rows.get(0).title()), "deduplicate and prioritize sign-in");
        var work = rows.stream().filter(row -> row.name().equals("notion")).findFirst().orElseThrow();
        require("Notion".equals(work.title()) && "work".equals(work.group()) && work.canToggle()
                && work.tools() == 5 && !work.enabled(), "remote connector state and category");
        require(rows.get(0).partial(), "partial permissions state is retained");
        require(rows.stream().filter(row -> row.name().startsWith("fixture-")).noneMatch(HerConnectorPanel.Connector::canToggle),
                "local, project and policy connectors cannot be changed");

        var tools = HerConnectorPanel.readTools(new JSONObject("""
                {"tools":[
                  {"name":"find_records","title":"Look up records","description":"Alternative"},
                  {"name":"find_records","title":"Duplicate"},
                  {"name":"read_docs","title":"","description":"<script>plain text</script>"},
                  {"name":""}]}
                """));
        require(tools.size() == 2 && "Look up records".equals(tools.get(0).description())
                && "<script>plain text</script>".equals(tools.get(1).description()), "advertised tools render as plain text");
    }

    public static void main(String[] args) throws Exception { check(); }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError("Her connectors: " + message);
    }
}
