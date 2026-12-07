package ai.hermesh.android;

import org.json.JSONObject;

final class PairingApprovalScanTests {
    private static final String CODE = "A12B-C3DM-987Z";

    private PairingApprovalScanTests() {}

    static void run() throws Exception {
        require(CODE.equals(PairingApprovalScan.code(" https://console.example.invalid/p/" + CODE + " ")),
                "Scanned web link must produce only the pairing code.");
        require(CODE.equals(PairingApprovalScan.code("hermesh://pair?code=a12b-c3dm-987z")),
                "Scanned app link must produce the normalized pairing code.");
        require(PairingApprovalScan.code("hermesh://invite?code=" + CODE) == null
                        && PairingApprovalScan.code(" ".repeat(4096) + CODE) == null,
                "Invitation and oversized QR data must not enter approval.");

        JSONObject active = new JSONObject().put("ownerId", "owner").put("deviceKeyId", "device")
                .put("relayUrl", "https://relay.example.invalid/workspace").put("initialized", true);
        PairingApprovalScan.Scope scope = PairingApprovalScan.Scope.from(active);
        require(scope != null && scope.matches(active), "The scanner must bind to the active trusted device.");
        for (String changed : new String[] {"ownerId", "deviceKeyId", "relayUrl"}) {
            JSONObject next = new JSONObject(active.toString()).put(changed, changed.equals("relayUrl")
                    ? "https://relay.example.invalid/another-workspace" : "different");
            require(!scope.matches(next), "A change in " + changed + " must invalidate the scan.");
        }
        JSONObject missing = new JSONObject(active.toString());
        missing.remove("deviceKeyId");
        require(!scope.matches(new JSONObject(active.toString()).put("removed", true))
                        && !scope.matches(new JSONObject(active.toString()).put("signedOut", true))
                        && !scope.matches(new JSONObject(active.toString()).put("initialized", false))
                        && PairingApprovalScan.Scope.from(missing) == null,
                "A removed, signed-out, or missing trusted device must not use this scan.");
        JSONObject details = new JSONObject().put("code", CODE).put("kind", "PAIRING_KIND_MACHINE");
        JSONObject reply = new JSONObject().put("details", details);
        require(PairingApprovalScan.details(CODE, reply) == details
                        && PairingApprovalScan.details("ZZZZ-ZZZZ-ZZZZ", reply) == null
                        && PairingApprovalScan.details(CODE, new JSONObject()) == null,
                "Only the exact pairing lookup receipt may open review.");
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
