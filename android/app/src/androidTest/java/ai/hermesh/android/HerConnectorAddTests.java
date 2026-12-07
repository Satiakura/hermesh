package ai.hermesh.android;

import org.json.JSONObject;

import java.util.Set;

final class HerConnectorAddTests {
    public static void main(String[] args) throws Exception { run(); }

    static void run() throws Exception {
        String address = "https://MCP.example.com:8443/v1/mcp";
        var target = HerConnectors.addTarget(" " + address + " ", Set.of("Example", "example-2"));
        require(target != null && "example-3".equals(target.name()) && address.equals(target.address())
                        && "https://mcp.example.com:8443".equals(target.origin()),
                "the endpoint is explicit and avoids existing connector names");
        for (String invalid : new String[]{"http://example.com/mcp", "file:///tmp/mcp", "https://example.com@other.example/mcp",
                "https://example.com/mcp?token=demo", "https://example.com/mcp#extra", "https://example.com/%0a",
                "https://example.com/%5Cpath", "https://localhost.", "https://example.com:65536/mcp",
                "https://example.com/${NOT_A_LITERAL}/mcp"}) {
            require(HerConnectors.addTarget(invalid, Set.of()) == null, "reject unsupported destination " + invalid);
        }
        HerConnectors.Call probe = HerConnectors.probeCall(target, "test-probe");
        JSONObject server = probe.params.getJSONObject("server");
        require("mcp/probe".equals(probe.method) && "test-probe".equals(probe.params.getString("probe_id"))
                        && server.length() == 2 && target.name().equals(server.getString("name"))
                        && target.address().equals(server.getString("url")),
                "the probe sends only the confirmed URL and generated connector name");

        JSONObject open = new JSONObject("""
                {"kind":"remote","transport":"streamable_http","auth":{"required":false},
                 "suggested":{"auth":"none"},"tools":[{"name":"read_help"}]}
                """);
        var checked = HerConnectors.checked(target, open);
        require(checked.signIn() == HerConnectors.SignIn.NONE && checked.tools() == 1, "open remote service verified");
        JSONObject configuration = new JSONObject("""
                {"config":{"mcp_servers":{"other":{"url":"https://other.example/mcp"}}},
                 "layers":[{"layer":"project","writable":false,"version":"absent"},
                           {"layer":"user","writable":true,"version":"e93b0c44298fc1c1"}]}
                """);
        HerConnectors.Call write = HerConnectors.scopedAdd(configuration, checked);
        JSONObject value = exactWrite(write, target);
        require(value.length() == 2 && "streamable_http".equals(value.getString("transport")),
                "open connector stores the matching transport and HTTPS URL without enabling any permission mode");
        configuration.getJSONObject("config").getJSONObject("mcp_servers").put("Example-3", new JSONObject());
        require(HerConnectors.scopedAdd(configuration, checked) == null, "a fresh conflict cannot overwrite another connector");
        configuration.getJSONObject("config").getJSONObject("mcp_servers").remove("Example-3");
        require(HerConnectors.scopedAdd(new JSONObject("{\"config\":{}}"), checked) == null,
                "cannot save without a writable user version");

        JSONObject needLogin = new JSONObject("""
                {"kind":"remote","transport":"sse","auth":{"required":true,"oauth":{"pkce":true}},
                 "suggested":{"auth":"oauth","client":"metadata_document"}}
                """);
        var checkedOauth = HerConnectors.checked(target, needLogin);
        require(checkedOauth.signIn() == HerConnectors.SignIn.OAUTH, "supported PKCE server can be configured");
        JSONObject oauth = exactWrite(HerConnectors.scopedAdd(configuration, checkedOauth), target);
        require(oauth.length() == 3 && "oauth".equals(oauth.getString("auth")) && "sse".equals(oauth.getString("transport")),
                "OAuth only records the sign-in type; no token, issuer override, or start request");
        needLogin.getJSONObject("suggested").put("client", "own");
        require(!HerConnectors.checked(target, needLogin).savable(), "private OAuth clients require unsupported setup");
        needLogin.getJSONObject("suggested").put("auth", "none");
        require(!HerConnectors.checked(target, needLogin).savable(), "a sign-in challenge cannot be silently treated as open");
        open.put("kind", "local");
        require(!HerConnectors.checked(target, open).savable(), "local command probe never qualifies");
        open.put("kind", "remote").put("auth", "not an object");
        require(!HerConnectors.checked(target, open).savable(), "malformed authentication requirements fail closed");
    }

    private static JSONObject exactWrite(HerConnectors.Call write, HerConnectors.AddTarget target) throws Exception {
        require(write != null && "config/write".equals(write.method) && "user".equals(write.params.getString("layer"))
                        && "e93b0c44298fc1c1".equals(write.params.getString("expected_version"))
                        && write.params.getJSONArray("edits").length() == 1,
                "the only mutation uses one edit and the inspected user version");
        JSONObject edit = write.params.getJSONArray("edits").getJSONObject(0), value = edit.getJSONObject("value");
        require(("mcp_servers." + target.name()).equals(edit.getString("key_path"))
                        && "replace".equals(edit.getString("merge")) && target.address().equals(value.getString("url")),
                "one scoped connector edit captures the exact endpoint");
        return value;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
