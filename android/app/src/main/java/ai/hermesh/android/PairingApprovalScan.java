package ai.hermesh.android;

import org.json.JSONObject;

/** Only a pairing code leaves the camera; it is looked up in the selected workspace. */
final class PairingApprovalScan {
    private PairingApprovalScan() {}

    static String code(String input) {
        return input == null || input.length() > 4096 ? null : PairingAddress.approvalCode(input);
    }

    record Scope(String owner, String device, String relay) {
        static Scope from(JSONObject status) {
            Scope scope = new Scope(status.optString("ownerId"), status.optString("deviceKeyId"),
                    status.optString("relayUrl"));
            return scope.matches(status) ? scope : null;
        }

        boolean matches(JSONObject status) {
            return !owner.isEmpty() && !device.isEmpty() && !relay.isEmpty()
                    && status.optBoolean("initialized") && !status.optBoolean("signedOut")
                    && !status.optBoolean("removed") && owner.equals(status.optString("ownerId"))
                    && device.equals(status.optString("deviceKeyId"))
                    && PairingAddress.sameRelay(relay, status.optString("relayUrl"));
        }
    }

    static JSONObject details(String code, JSONObject reply) {
        JSONObject details = reply == null ? null : reply.optJSONObject("details");
        return code != null && details != null && code.equals(details.optString("code")) ? details : null;
    }
}
