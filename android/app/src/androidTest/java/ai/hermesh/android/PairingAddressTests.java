package ai.hermesh.android;

import java.util.List;

final class PairingAddressTests {
    private static final String CODE = "A12B-C3DM-987Z";
    private static final String OWNER = "o_abcdefghijklmnopqrstuvwx";
    private static final String KEY = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8";
    private static final String RELAY = "https://relay.example.invalid/tenant";

    private PairingAddressTests() {}

    static void check() {
        for (String input : List.of(" a12b-c3dm-987z\n", "hermesh://pair?code=a12b-c3dm-987z",
                "hermesh://pair/?%63ode=A12B%2DC3DM%2D987Z", "https://example.invalid/p/" + CODE,
                "http://[2001:db8::1]:8080/p/" + CODE + "/")) {
            require(CODE.equals(PairingAddress.approvalCode(input)), "Code form rejected: " + input);
        }
        for (String input : List.of("", "hermesh://pair", "hermesh://pair?code=", "https://example.invalid/p/",
                "hermesh://pair?code=" + CODE + "&%63ode=" + CODE,
                "hermesh://pair:443?code=" + CODE, "hermesh://pair:?code=" + CODE,
                "hermesh://attacker@pair?code=" + CODE, "hermesh://pair/unsafe?code=" + CODE,
                "hermesh://pair?code=" + CODE + "#anything", "https://user@example.invalid/p/" + CODE,
                "https://example.invalid:0/p/" + CODE, "https://example.invalid:65536/p/" + CODE,
                "https://example.invalid:/p/" + CODE, "https://example.invalid/other/p/" + CODE,
                "https://example.invalid/p/%2e%2e/" + CODE, "https://example.invalid/p/%2f" + CODE,
                "https://example.invalid/p/" + CODE + "/other", "https://example.invalid/p/" + CODE + "?code=OTHER",
                "https://example.invalid/p/" + CODE + "//", "file://example.invalid/p/" + CODE,
                "hermesh://join?owner=" + OWNER, "A12B-C3DM-98ß", "A12B–C3DM–987Z")) {
            require(PairingAddress.approvalCode(input) == null, "Unexpected approval code from: " + input);
        }
        require(PairingAddress.approvalCode(null) == null, "Absent input is not a code");
        require(PairingAddress.sameRelay(RELAY, "https://RELAY.example.invalid:443/tenant/"),
                "Implicit HTTPS port and host case must find the saved relay");
        require(PairingAddress.sameRelay("http://[2001:db8::1]/tenant", "http://[2001:db8::1]:80/tenant"),
                "Implicit HTTP port must match the explicit port on IPv6");
        require(!PairingAddress.sameRelay(RELAY, "https://relay.example.invalid:8443/tenant")
                        && !PairingAddress.sameRelay(RELAY, "https://relay.example.invalid/different")
                        && !PairingAddress.sameRelay(RELAY, "https://another.example.invalid/tenant"),
                "A saved workspace is associated with its actual relay");

        String fields = "relay=https%3A%2F%2Frelay.example.invalid%2Ftenant&owner=" + OWNER + "&key=" + KEY
                + "&name=Mac%2BPro";
        for (String input : List.of("hermesh://invite?" + fields, "https://console.example.invalid/j#" + fields)) {
            PairingAddress invite = PairingAddress.parse(input);
            require(RELAY.equals(invite.relay) && OWNER.equals(invite.owner) && (KEY + "=").equals(invite.inviteKey),
                    "Both invitation carriers must preserve the embedded relay, owner and key");
            require(PairingAddress.approvalCode(input) == null, "Invitations must never be routed as approval codes");
        }
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError("Pairing address: " + message);
    }
}
