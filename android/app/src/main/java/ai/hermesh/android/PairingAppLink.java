package ai.hermesh.android;

import java.net.URI;

/** Incoming web links are narrower than addresses the user enters on the Join screen. */
final class PairingAppLink {
    enum Kind { INVITE, APPROVAL }
    record Parsed(Kind kind, String value) {}

    private PairingAppLink() {}

    static Parsed parse(String raw) {
        if (raw == null || raw.length() > 4096) return null;
        try {
            URI uri = URI.create(raw);
            if (!"https".equalsIgnoreCase(uri.getScheme())
                    || !"hermesh.io".equalsIgnoreCase(uri.getRawAuthority())) return null;
            String path = uri.getRawPath();
            if ("/j".equals(path)) {
                if (uri.getRawQuery() == null && uri.getRawFragment() != null) {
                    try {
                        PairingAddress invite = PairingAddress.parse(raw);
                        if (PairingAddress.sameRelay(invite.relay, HostedSignIn.OFFICIAL_CENTER)
                                || PairingAddress.sameRelay(invite.relay, AgentPairingGuide.OFFICIAL_RELAY)) {
                            return new Parsed(Kind.INVITE, raw);
                        }
                    } catch (IllegalArgumentException invalid) {
                        // A malformed invite cannot supply a join address.
                    }
                }
                return new Parsed(Kind.INVITE, "");
            }
            if (path.startsWith("/p/")) {
                String code = path.substring(3);
                String normalized = uri.getRawQuery() == null && uri.getRawFragment() == null
                        && code.matches("[A-Za-z0-9-]+") ? PairingAddress.approvalCode(code) : null;
                return new Parsed(Kind.APPROVAL, normalized == null ? "" : normalized);
            }
        } catch (IllegalArgumentException invalid) {
            // The URI does not identify an official route.
        }
        return null;
    }
}
