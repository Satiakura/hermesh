package ai.hermesh.android;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.net.IDN;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Validates the two host proxy scopes and compares only credential-redacted readback. */
final class ExecutionNetworkProxy {
    enum Mode {
        SYSTEM, DIRECT, CUSTOM, INHERIT;

        String wire() { return "PROXY_MODE_" + (this == INHERIT ? "UNSPECIFIED" : name()); }
    }

    private static final List<String> CODING_AGENTS = List.of("claude", "codex", "gemini", "antigravity",
            "cursor", "copilot", "opencode", "qwen", "goose", "auggie", "kimi", "kiro", "qoder",
            "qoder-cn", "deepseek", "codebuddy", "grok");
    private static final Set<String> BUILTIN_BYPASS = Set.of("localhost", "127.0.0.1", "::1", "[::1]", "<local>");

    record State(Mode mode, String url, String username, boolean hasPassword, List<String> bypass,
                 String detectedSystemUrl) {
        JSONObject expected() {
            return fields("mode", mode.wire(), "url", url, "username", username,
                    "hasPassword", hasPassword, "bypassList", new JSONArray(bypass));
        }

        boolean sameConfig(State other) {
            return other != null && mode == other.mode && url.equals(other.url) && username.equals(other.username)
                    && hasPassword == other.hasPassword && bypass.equals(other.bypass);
        }
    }

    // Not a record: holding an unsent password must not put it in the default toString().
    static final class Change {
        private final JSONObject config;
        private final State result;

        Change(JSONObject config, State result) {
            this.config = config;
            this.result = result;
        }

        JSONObject config() { return config; }
        boolean matches(State actual) { return result.sameConfig(actual); }
    }

    record Probe(boolean ok, long millis) {}

    static JSONObject exactMachine(JSONObject response, String machine) {
        if (machine == null || !machine.matches("m_[a-z2-7]{24}")) return null;
        return exact(response == null ? null : response.optJSONArray("machines"), "machineId", machine);
    }

    static boolean online(JSONObject machine) {
        return machine != null && machine.optJSONObject("status") != null
                && (Boolean.TRUE.equals(machine.opt("online")) || Boolean.TRUE.equals(machine.opt("local")))
                && (!machine.has("syncing") || Boolean.FALSE.equals(machine.opt("syncing")))
                && (!machine.has("unreachable") || "".equals(machine.opt("unreachable")));
    }

    static boolean supported(JSONObject machine) {
        JSONObject status = machine == null ? null : machine.optJSONObject("status");
        if (status == null) return false;
        JSONArray methods = status.optJSONArray("methods");
        if (methods == null) return !status.has("methods");
        if (methods.length() == 0) return true;
        for (int i = 0; i < methods.length(); i++) {
            if ("TestNetworkProxy".equals(methods.opt(i))) return true;
        }
        return false;
    }

    static List<String> agents(JSONObject machine) {
        JSONObject status = machine == null ? null : machine.optJSONObject("status");
        if (status == null) return List.of();
        JSONArray rows = status.optJSONArray("agents");
        List<String> result = new ArrayList<>();
        for (String agent : CODING_AGENTS) {
            int count = occurrences(rows, "name", agent);
            // The host may suppress missing rows. The bundled provider catalog still
            // allows an exception for a CLI that has not been installed yet.
            if (count == 1 || count == 0 && !"gemini".equals(agent)) result.add(agent);
        }
        return List.copyOf(result);
    }

    static State state(JSONObject machine, String agent) {
        JSONObject status = machine == null ? null : machine.optJSONObject("status");
        if (status == null || agent == null || !agent.isEmpty() && !CODING_AGENTS.contains(agent)) return null;
        String detected = detectedAddress(status.optJSONObject("networkProxy"));
        if (agent.isEmpty()) return parse(status, false, detected);
        JSONArray rows = status.optJSONArray("agents");
        if (rows == null && status.has("agents")) return null;
        JSONObject row = exact(rows, "name", agent);
        if (row == null) return occurrences(rows, "name", agent) == 0 ? empty(Mode.INHERIT, detected) : null;
        return parse(row, true, detected);
    }

    static Change change(String agent, State prior, Mode mode, String address, boolean auth, String username,
                         String password, String bypassText) {
        if (prior == null || mode == null || agent == null || (!agent.isEmpty() && !CODING_AGENTS.contains(agent))
                || agent.isEmpty() && mode == Mode.INHERIT || !agent.isEmpty() && mode == Mode.SYSTEM) return null;
        if (mode != Mode.CUSTOM) {
            State after = mode == Mode.INHERIT ? empty(mode, prior.detectedSystemUrl)
                    : new State(mode, prior.url, prior.username, prior.hasPassword, prior.bypass, prior.detectedSystemUrl);
            return new Change(fields("mode", mode.wire()), after);
        }
        String url = address(address), user = auth && username != null ? username.strip() : "";
        String pass = auth && password != null ? password : "";
        List<String> bypass = bypass(bypassText);
        if (url == null || bypass == null || auth && user.isEmpty() || !credential(user) || !credential(pass))
            return null;
        boolean keep = auth && pass.isEmpty() && prior.hasPassword;
        // Never reuse saved credentials for a new endpoint, user or provider.
        if (keep && (!url.equals(prior.url) || !user.equals(prior.username))) return null;
        return new Change(fields("mode", mode.wire(), "url", url, "username", user, "password", pass,
                "keepPassword", keep, "bypassList", new JSONArray(bypass)),
                new State(mode, url, user, keep || !pass.isEmpty(), bypass, prior.detectedSystemUrl));
    }

    static Probe probe(JSONObject reply) {
        if (reply == null || reply.has("ok") && !(reply.opt("ok") instanceof Boolean)) return null;
        Object time = reply.opt("millis");
        if (reply.has("millis") && !(time instanceof Integer || time instanceof Long)) return null;
        long millis = time instanceof Number n ? n.longValue() : 0;
        return millis < 0 || millis > 0xffff_ffffL ? null : new Probe(reply.optBoolean("ok"), millis);
    }

    private static State parse(JSONObject container, boolean agent, String detected) {
        JSONObject row = container.optJSONObject("networkProxy");
        Mode fallback = agent ? Mode.INHERIT : Mode.SYSTEM;
        if (row == null) return container.has("networkProxy") ? null : empty(fallback, detected);
        Object value = row.opt("mode");
        Mode mode;
        if (!row.has("mode") || Mode.INHERIT.wire().equals(value)) mode = fallback;
        else if (Mode.SYSTEM.wire().equals(value)) mode = fallback;
        else if (Mode.DIRECT.wire().equals(value)) mode = Mode.DIRECT;
        else if (Mode.CUSTOM.wire().equals(value)) mode = Mode.CUSTOM;
        else return null;
        String url = text(row, "url"), user = text(row, "username");
        if (url == null || user == null || row.has("password") || row.has("hasPassword")
                && !(row.opt("hasPassword") instanceof Boolean)) return null;
        boolean hasPassword = row.optBoolean("hasPassword");
        if (!credential(user) || hasPassword && user.isEmpty() || !url.isEmpty() && !url.equals(address(url))
                || mode == Mode.CUSTOM && url.isEmpty()) return null;
        List<String> bypass = new ArrayList<>();
        JSONArray list = row.optJSONArray("bypassList");
        if (list == null && row.has("bypassList")) return null;
        for (int i = 0; list != null && i < list.length(); i++) {
            if (!(list.opt(i) instanceof String item)) return null;
            bypass.add(item);
        }
        List<String> normalized = bypass(String.join(",", bypass));
        if (!bypass.equals(normalized) || mode == Mode.INHERIT
                && (!url.isEmpty() || !user.isEmpty() || hasPassword || !bypass.isEmpty())) return null;
        return new State(mode, url, user, hasPassword, normalized, detected);
    }

    private static State empty(Mode mode, String detected) {
        return new State(mode, "", "", false, List.of(), detected);
    }

    private static String detectedAddress(JSONObject row) {
        if (row == null) return "";
        String parsed = address(text(row, "detectedSystemUrl"));
        return parsed == null ? "" : parsed;
    }

    private static String address(String input) {
        if (input == null) return null;
        String raw = input.strip();
        if (raw.isEmpty() || size(raw) > 2048 || raw.codePoints().anyMatch(c -> c <= 32 || c == 127)) return null;
        try {
            boolean hasScheme = raw.contains("://");
            URI uri = new URI(hasScheme ? raw : "http://" + raw);
            if (uri.getScheme() == null) return null;
            String scheme = uri.getScheme().toLowerCase(Locale.ROOT), port, host;
            int defaultPort = switch (scheme) {
                case "http" -> 80;
                case "https" -> 443;
                case "socks5", "socks5h" -> 1080;
                default -> -1;
            };
            String authority = uri.getRawAuthority(), path = uri.getPath();
            if (defaultPort < 1 || authority == null || authority.contains("@") || uri.getRawQuery() != null
                    || uri.getRawFragment() != null || path != null && !path.isEmpty() && !"/".equals(path)) return null;
            if (authority.startsWith("[")) {
                int end = authority.indexOf(']');
                if (end < 0 || uri.getHost() == null) return null;
                host = authority.substring(0, end + 1);
                if (authority.length() > end + 1 && authority.charAt(end + 1) != ':') return null;
                port = authority.length() > end + 1 ? authority.substring(end + 2) : "";
            } else {
                int colon = authority.lastIndexOf(':');
                host = colon < 0 ? authority : authority.substring(0, colon);
                if (IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES).length() > 254) return null;
                port = colon < 0 ? "" : authority.substring(colon + 1);
            }
            if (host.isEmpty() || ".".equals(host) || port.isEmpty() && (!hasScheme || authority.endsWith(":"))
                    || !port.isEmpty() && !port.matches("[0-9]{1,5}")) return null;
            int number = port.isEmpty() ? defaultPort : Integer.parseInt(port);
            return number < 1 || number > 65535 ? null : scheme + "://" + host + ":" + number;
        } catch (IllegalArgumentException | URISyntaxException ignored) {
            return null;
        }
    }

    private static List<String> bypass(String input) {
        if (input == null || input.length() > 16_384) return null;
        LinkedHashMap<String, String> values = new LinkedHashMap<>();
        int length = 0;
        for (String token : input.split("[,，;\\s]+")) {
            String item = token.strip();
            if (item.contains("://")) {
                try {
                    URI uri = new URI(item);
                    item = uri.getRawAuthority();
                    if (item == null || item.contains("@")) return null;
                } catch (URISyntaxException ignored) {
                    return null;
                }
            }
            item = item.replaceFirst("/+$", "");
            String folded = item.toLowerCase(Locale.ROOT);
            if (item.isEmpty() || BUILTIN_BYPASS.contains(folded) || values.containsKey(folded)) continue;
            if (!item.matches("[A-Za-z0-9._:*\\-\\[\\]/]+")) return null;
            length += item.length() + 1;
            if (length > 4096 || values.size() >= 64) return null;
            values.put(folded, item);
        }
        return List.copyOf(values.values());
    }

    private static JSONObject exact(JSONArray rows, String field, String value) {
        JSONObject match = null;
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null || !value.equals(row.opt(field))) continue;
            if (match != null) return null;
            match = row;
        }
        return match;
    }

    private static int occurrences(JSONArray rows, String field, String value) {
        int count = 0;
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row != null && value.equals(row.opt(field))) count++;
        }
        return count;
    }

    private static String text(JSONObject row, String key) {
        return !row.has(key) ? "" : row.opt(key) instanceof String value ? value : null;
    }

    private static int size(String text) { return text.getBytes(StandardCharsets.UTF_8).length; }

    private static boolean credential(String value) {
        return size(value) <= 512 && value.codePoints().noneMatch(c -> c < 32 || c == 127);
    }

    private static JSONObject fields(Object... pairs) {
        JSONObject row = new JSONObject();
        try {
            for (int i = 0; i < pairs.length; i += 2) row.put((String) pairs[i], pairs[i + 1]);
        } catch (JSONException impossible) {
            throw new AssertionError(impossible);
        }
        return row;
    }

    private ExecutionNetworkProxy() {}
}
