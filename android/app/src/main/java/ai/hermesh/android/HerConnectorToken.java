package ai.hermesh.android;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;

/** Short-lived bearer buffer; never put a token in a Java String or a UI result. */
final class HerConnectorToken {
    private static final int MAX = 4096;

    private HerConnectorToken() { }

    static byte[] read(CharSequence value) {
        int start = 0, end = value.length();
        while (start < end && value.charAt(start) == ' ') start++;
        while (end > start && value.charAt(end - 1) == ' ') end--;
        if (end - start == 0 || end - start > MAX) return null;
        for (int i = start; i < end; i++) {
            char c = value.charAt(i);
            if (c < '!' || c > '~' || c == '\\' || c == '"') return null;
        }
        byte[] bytes = new byte[end - start];
        for (int i = start; i < end; i++) bytes[i - start] = (byte) value.charAt(i);
        return bytes;
    }

    static byte[] request(String owner, String device, String machine, HerConnectors.Checked checked, byte[] token) {
        try {
            HerConnectors.AddTarget target = checked.target();
            JSONObject metadata = new JSONObject().put("id", UUID.randomUUID().toString())
                    .put("owner", owner).put("device", device).put("machine", machine)
                    .put("name", target.name()).put("address", target.address()).put("transport", checked.transport());
            byte[] descriptor = metadata.toString().getBytes(StandardCharsets.UTF_8);
            byte[] request = Arrays.copyOf(descriptor, descriptor.length + 1 + token.length);
            request[descriptor.length] = '\n';
            System.arraycopy(token, 0, request, descriptor.length + 1, token.length);
            return request;
        } catch (JSONException invalid) {
            throw new IllegalArgumentException("Invalid connector setup");
        }
    }

    static void clear(byte[] buffer) { Arrays.fill(buffer, (byte) 0); }
}
