package ai.hermesh.android;

import org.json.JSONObject;

final class HerConnectorAuthTests {
    static void check() throws Exception {
        JSONObject projected = HerConnectors.connectors("m_aaaaaaaaaaaaaaaaaaaaaaaa", new JSONObject("""
                {"servers":[{"name":"tracker","enabled":true,"layer":"user","summary":"https://workspace.example.test/mcp",
                 "transport":"http","auth":"oauth"}]}
                """));
        JSONObject row = projected.getJSONArray("servers").getJSONObject(0);
        require(row.getString("authScope").equals("TXjAnjmvG-JgnIpM3zoysRI8aVcEaLiyVNT8phbctB8"),
                "configuration fingerprint must match the Go authorization check");
        require(HerConnectorAuth.action(row) == HerConnectorAuth.Action.SIGN_IN, "configured remote OAuth offers sign-in");
        row.put("auth_state", "logged_in");
        require(HerConnectorAuth.action(row) == HerConnectorAuth.Action.SIGN_OUT, "only an authenticated connector offers sign-out");
        row.put("managed", true);
        require(HerConnectorAuth.action(row) == HerConnectorAuth.Action.NONE, "host programs cannot launch from the phone");
        require(!HerConnectorAuth.https("http://127.0.0.1/callback") &&
                !HerConnectorAuth.https("intent://authorize/#Intent;scheme=hermesh;end") &&
                !HerConnectorAuth.https("https://trusted.example@other.example/authorize"),
                "browser starts only with a credential-free HTTPS address");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
