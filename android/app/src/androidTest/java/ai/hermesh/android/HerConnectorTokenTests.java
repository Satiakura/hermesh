package ai.hermesh.android;

import org.json.JSONObject;

import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Set;

final class HerConnectorTokenTests {
    public static void main(String[] args) throws Exception { run(); }

    static void run() throws Exception {
        for (String invalid : new String[]{"", " ", "a b", "\na", "a\n", "a\0", "a\u202e", "a\\a", "a\"a"}) {
            require(HerConnectorToken.read(invalid) == null, "empty and ambiguous token inputs are refused");
        }
        char[] oversized = new char[4097];
        Arrays.fill(oversized, 'x');
        require(HerConnectorToken.read(CharBuffer.wrap(oversized)) == null, "tokens are not truncated");
        Arrays.fill(oversized, '\0');
        char[] fixture = {' ', 'x', 'y', '1', '_', '.', '=', ' '};
        byte[] token = HerConnectorToken.read(CharBuffer.wrap(fixture));
        Arrays.fill(fixture, '\0');
        require(token != null && token.length == 6, "a manually entered ASCII bearer is accepted");
        var target = HerConnectors.addTarget("https://fixture.example.invalid/mcp", Set.of());
        var checked = new HerConnectors.Checked(target, HerConnectors.SignIn.TOKEN, "streamable_http", 0);
        require(!checked.savable() && checked.acceptsToken(), "token requirement cannot use unauthenticated save");
        byte[] request = HerConnectorToken.request("original-owner", "trusted-key", "selected-machine", checked, token);
        int separator = 0;
        while (separator < request.length && request[separator] != '\n') separator++;
        require(request.length == separator + 1 + token.length, "only opaque bearer bytes follow the private descriptor");
        JSONObject descriptor = new JSONObject(new String(request, 0, separator, StandardCharsets.UTF_8));
        require(descriptor.length() == 7 && "original-owner".equals(descriptor.optString("owner"))
                        && "trusted-key".equals(descriptor.optString("device"))
                        && "selected-machine".equals(descriptor.optString("machine"))
                        && target.address().equals(descriptor.optString("address"))
                        && "streamable_http".equals(descriptor.optString("transport")),
                "the descriptor binds the immutable workspace, computer, and exact endpoint, without a credential field");
        for (int i = 0; i < token.length; i++) {
            require(request[separator + 1 + i] == token[i], "bearer buffer remains unmodified in transit");
        }
        HerConnectorToken.clear(token);
        HerConnectorToken.clear(request);
        require(java.util.Arrays.equals(token, new byte[token.length])
                        && java.util.Arrays.equals(request, new byte[request.length]), "transient request buffers are cleared");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
