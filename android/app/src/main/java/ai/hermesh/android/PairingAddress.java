package ai.hermesh.android;

import java.io.UnsupportedEncodingException;
import java.net.URI;
import java.net.URLDecoder;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.regex.Pattern;

/** The connection address or invite shown by a trusted Hermesh device. */
final class PairingAddress {
    private static final Pattern APPROVAL_CODE = Pattern.compile("[A-Za-z0-9]{4}-[A-Za-z0-9]{4}-[A-Za-z0-9]{4}");

    final String relay;
    final String owner;
    final String inviteKey;

    private PairingAddress(String relay, String owner, String inviteKey) {
        this.relay = relay;
        this.owner = owner;
        this.inviteKey = inviteKey;
    }

    static PairingAddress parse(String text) {
        try {
            URI uri = withDefaultScheme(text);
            boolean schemeInvite = "hermesh".equalsIgnoreCase(uri.getScheme())
                    && "invite".equalsIgnoreCase(uri.getHost())
                    && uri.getUserInfo() == null && uri.getPort() == -1
                    && uri.getRawPath().isEmpty() && uri.getRawFragment() == null;
            boolean webInvite = "https".equalsIgnoreCase(uri.getScheme())
                    && "/j".equals(uri.getRawPath())
                    && uri.getHost() != null && uri.getUserInfo() == null
                    && uri.getRawQuery() == null && uri.getRawFragment() != null;
            if (schemeInvite || webInvite) {
                var parameters = parameters(schemeInvite ? uri.getRawQuery() : uri.getRawFragment());
                String relay = parameters.getOrDefault("relay", "");
                String key = parameters.getOrDefault("key", "");
                byte[] decoded = Base64.getUrlDecoder().decode(key);
                if (decoded.length < 16 || decoded.length > 128 || !relay.contains("://")) {
                    throw new IllegalArgumentException();
                }
                return new PairingAddress(relay(uriOf(relay)),
                        requireOwner(parameters.get("owner")), Base64.getEncoder().encodeToString(decoded));
            }
            checkRelay(uri);
            String path = stripTrailingSlash(uri.getRawPath());
            int lastSlash = path.lastIndexOf('/');
            if (lastSlash < 0) throw new IllegalArgumentException();
            return new PairingAddress(origin(uri) + path.substring(0, lastSlash),
                    requireOwner(path.substring(lastSlash + 1)), "");
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Enter the connection address or invitation from your trusted Hermesh device.");
        }
    }

    /** Extract the code to look up in the current workspace; never connect to the link's host. */
    static String approvalCode(String text) {
        if (text == null) return null;
        String input = text.trim();
        String bare = normalizeApprovalCode(input);
        if (bare != null) return bare;
        try {
            URI uri = uriOf(input);
            if ("hermesh".equalsIgnoreCase(uri.getScheme())) {
                String path = uri.getRawPath();
                if (!"pair".equalsIgnoreCase(uri.getRawAuthority())
                        || (!"".equals(path) && !"/".equals(path)) || uri.getRawFragment() != null) return null;
                return normalizeApprovalCode(parameters(uri.getRawQuery()).get("code"));
            }
            checkRelay(uri);
            String path = uri.getRawPath();
            if (!path.startsWith("/p/") || uri.getRawAuthority().endsWith(":")) return null;
            return normalizeApprovalCode(decode(stripTrailingSlash(path.substring(3))));
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static String normalizeApprovalCode(String code) {
        return code != null && APPROVAL_CODE.matcher(code).matches() ? code.toUpperCase(Locale.ROOT) : null;
    }

    static String server(String text) {
        try {
            return relay(withDefaultScheme(text));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Enter a valid HTTP or HTTPS relay address.");
        }
    }

    static boolean sameRelay(String candidate, String saved) {
        try {
            return relayWithPort(candidate).equals(relayWithPort(saved));
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static URI relayWithPort(String text) {
        URI uri = uriOf(server(text));
        int port = uri.getPort() == -1 ? ("https".equals(uri.getScheme()) ? 443 : 80) : uri.getPort();
        return uriOf(uri.getScheme() + "://" + uri.getHost() + ":" + port + uri.getRawPath());
    }

    private static String requireOwner(String owner) {
        if (owner == null || !owner.matches("o_[A-Za-z0-9]{24}")) {
            throw new IllegalArgumentException();
        }
        return owner;
    }

    private static URI uriOf(String text) {
        if (text.length() > 4096) throw new IllegalArgumentException();
        return URI.create(text);
    }

    private static URI withDefaultScheme(String text) {
        String value = text.trim();
        return uriOf(value.contains("://") ? value : "https://" + value);
    }

    private static String decode(String value) {
        try {
            return URLDecoder.decode(value, "UTF-8");
        } catch (UnsupportedEncodingException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static HashMap<String, String> parameters(String raw) {
        if (raw == null) throw new IllegalArgumentException();
        HashMap<String, String> parameters = new HashMap<>();
        for (String pair : raw.split("&")) {
            String[] entry = pair.split("=", 2);
            if (entry.length != 2 || parameters.putIfAbsent(decode(entry[0]), decode(entry[1])) != null) {
                throw new IllegalArgumentException();
            }
        }
        return parameters;
    }

    private static String relay(URI uri) {
        checkRelay(uri);
        return origin(uri) + stripTrailingSlash(uri.getRawPath());
    }

    private static String origin(URI uri) {
        return uri.getScheme().toLowerCase(Locale.ROOT) + "://" + uri.getRawAuthority();
    }

    private static String stripTrailingSlash(String path) {
        int end = path.length();
        while (end > 0 && path.charAt(end - 1) == '/') end--;
        return path.substring(0, end);
    }

    private static void checkRelay(URI uri) {
        String scheme = uri.getScheme();
        String path = uri.getPath();
        if (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme)
                || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getPort() == 0 || uri.getPort() > 65535
                || uri.getRawQuery() != null || uri.getRawFragment() != null
                || path == null || path.contains("\\") || path.contains("//")) {
            throw new IllegalArgumentException();
        }
        for (String segment : path.split("/")) {
            if (segment.equals(".") || segment.equals("..")) throw new IllegalArgumentException();
        }
    }
}
