package ai.hermesh.android;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Connector operations on a single owner environment; no raw method or config input. */
final class HerConnectors {
    record Entry(String id, String title) { }
    record Group(String id, String titleEn, String titleZh, List<Entry> entries) { }
    record AddTarget(String name, String address, String origin) { }
    enum SignIn { NONE, OAUTH, TOKEN, UNSUPPORTED }
    record Checked(AddTarget target, SignIn signIn, String transport, int tools) {
        boolean savable() { return signIn == SignIn.NONE || signIn == SignIn.OAUTH; }
        boolean acceptsToken() { return signIn == SignIn.TOKEN || signIn == SignIn.OAUTH; }
    }

    private static final List<Group> GROUPS = List.of(
            new Group("development", "Development", "开发", List.of(
                    new Entry("github", "GitHub"), new Entry("sentry", "Sentry"),
                    new Entry("vercel", "Vercel"), new Entry("neon", "Neon"),
                    new Entry("posthog", "PostHog"), new Entry("amplitude", "Amplitude"))),
            new Group("work", "Work", "工作", List.of(
                    new Entry("notion", "Notion"), new Entry("linear", "Linear"),
                    new Entry("airtable", "Airtable"), new Entry("canva", "Canva"),
                    new Entry("monday", "monday.com"), new Entry("todoist", "Todoist"),
                    new Entry("granola", "Granola"), new Entry("fireflies", "Fireflies"))),
            new Group("reference", "Search & Reference", "搜索和参考", List.of(
                    new Entry("context7", "Context7"), new Entry("deepwiki", "DeepWiki"),
                    new Entry("gitmcp", "GitMCP"), new Entry("exa", "Exa"),
                    new Entry("tavily", "Tavily"), new Entry("jina", "Jina"),
                    new Entry("apify", "Apify"), new Entry("huggingface", "Hugging Face"),
                    new Entry("microsoft-learn", "Microsoft Learn"), new Entry("aws-knowledge", "AWS Knowledge"),
                    new Entry("cloudflare-docs", "Cloudflare Docs"))));

    /** The transport can see only payloads created by this class. */
    static final class Call {
        final String method;
        final JSONObject params;

        private Call(String method, JSONObject params) {
            this.method = method;
            this.params = params;
        }
    }

    interface Transport {
        void call(String machine, Call call, HerService.SettingsResult complete);
    }

    private final HerService service;
    private final Transport transport;

    HerConnectors(HerService service) { this(service, service::connectorRequest); }

    HerConnectors(HerService service, Transport transport) {
        this.service = service;
        this.transport = transport;
    }

    static List<Group> groups() { return GROUPS; }

    void checkAddress(String machineId, AddTarget target, Consumer<Checked> completion) {
        read(machineId, probeCall(target, UUID.randomUUID().toString()),
                "Could not check the connector address.", (reply, error) ->
                        completion.accept(checked(target, error == null ? reply : null)));
    }

    /** Save only this tested HTTPS endpoint, if the user configuration did not change. */
    void add(String machineId, Checked checked, BooleanSupplier current, HerService.SettingsResult completion) {
        if (!checked.savable() || !current.getAsBoolean()) return;
        read(machineId, new Call("config/read", fields("layers", true)), "Could not verify the connector configuration.",
                (configuration, error) -> {
                    if (!current.getAsBoolean()) return;
                    if (error != null) {
                        completion.complete(null, error);
                        return;
                    }
                    Call write = scopedAdd(configuration, checked);
                    if (write == null) {
                        completion.complete(null, "The connector name is in use or the user configuration cannot be verified. Refresh and try again.");
                        return;
                    }
                    read(machineId, write, "Could not save the connector.", (written, writeError) -> {
                        if (!current.getAsBoolean()) return;
                        if (writeError != null || !written.optString("status").equals("ok")) {
                            completion.complete(null, writeError == null
                                    ? "Another configuration layer controls this connector." : writeError);
                            return;
                        }
                        verifyAdded(machineId, checked.target, current, completion);
                    });
                });
    }

    void addWithToken(String machineId, Checked checked, byte[] token, BooleanSupplier current,
                      HerService.SettingsResult completion) {
        if (!checked.acceptsToken() || !validTarget(checked.target) || !current.getAsBoolean()) {
            HerConnectorToken.clear(token);
            return;
        }
        service.connectorTokenRequest(machineId, checked, token, (saved, error) -> {
            if (!current.getAsBoolean()) return;
            if (error != null || saved == null || !saved.optBoolean("saved")) {
                completion.complete(null, "Could not verify or save the connector.");
                return;
            }
            verifyAdded(machineId, checked.target, current, completion);
        });
    }

    private void verifyAdded(String machine, AddTarget target, BooleanSupplier current, HerService.SettingsResult completion) {
        list(machine, (fresh, error) -> {
            if (!current.getAsBoolean()) return;
            JSONObject row = find(fresh, target.name);
            boolean listed = error == null && row != null && target.origin.equals(row.optString("summary"));
            completion.complete(fresh, listed ? null : "The connector was saved, but could not be verified in the list.");
        });
    }

    static AddTarget addTarget(String input, Set<String> existing) {
        URI url = httpsEndpoint(input);
        if (url == null) return null;
        String host = url.getHost().toLowerCase(Locale.ROOT);
        Set<String> taken = new HashSet<>();
        for (String name : existing) taken.add(name.toLowerCase(Locale.ROOT));
        for (Group group : GROUPS) for (Entry entry : group.entries) taken.add(entry.id);
        List<String> labels = new ArrayList<>();
        Set<String> generic = Set.of("mcp", "api", "www", "server");
        for (String part : host.split("\\.")) if (!generic.contains(part)) labels.add(part);
        String base = labels.isEmpty() ? "server" : labels.get(Math.max(0, labels.size() - 2));
        if (!base.matches("[A-Za-z0-9_-]+") || base.chars().noneMatch(Character::isLetter)) base = "server";
        base = base.substring(0, Math.min(32, base.length()));
        String name = base;
        for (int i = 2; taken.contains(name); i++) {
            String suffix = "-" + i;
            name = base.substring(0, Math.min(base.length(), 32 - suffix.length())) + suffix;
        }
        String origin = "https://" + host + (url.getPort() == -1 ? "" : ":" + url.getPort());
        return new AddTarget(name, url.toASCIIString(), origin);
    }

    private static URI httpsEndpoint(String input) {
        String value = input.trim();
        if (value.length() > 1_024 || value.codePoints().anyMatch(code ->
                Character.isISOControl(code) || Character.getType(code) == Character.FORMAT)) return null;
        try {
            URI url = URI.create(value);
            String path = url.getPath();
            if (!"https".equalsIgnoreCase(url.getScheme()) || url.getHost() == null || url.getRawUserInfo() != null
                    || url.getRawQuery() != null || url.getRawFragment() != null || url.getPort() == 0
                    || url.getPort() > 65535 || path == null || path.codePoints().anyMatch(code ->
                    Character.isISOControl(code) || Character.getType(code) == Character.FORMAT || code == '\\')) return null;
            String host = url.getHost().toLowerCase(Locale.ROOT);
            if (host.equals("localhost") || host.endsWith(".localhost") || host.equals("localhost.")) return null;
            return url;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    static Call probeCall(AddTarget target, String probeId) {
        if (!validTarget(target)) throw new IllegalArgumentException("Invalid connector target");
        return new Call("mcp/probe", fields("probe_id", probeId,
                "server", fields("name", target.name, "url", target.address)));
    }

    static Checked checked(AddTarget target, JSONObject response) {
        if (response == null || !"remote".equals(response.opt("kind"))
                || response.opt("error") != null && response.opt("error") != JSONObject.NULL) {
            return new Checked(target, SignIn.UNSUPPORTED, "", 0);
        }
        String transport = response.optString("transport");
        JSONObject suggested = response.optJSONObject("suggested"), auth = response.optJSONObject("auth");
        if (suggested == null || !Set.of("streamable_http", "sse").contains(transport)
                || auth == null && !response.isNull("auth")) {
            return new Checked(target, SignIn.UNSUPPORTED, "", 0);
        }
        Object required = auth == null ? false : auth.opt("required");
        SignIn signIn = switch (suggested.optString("auth")) {
            case "none" -> Boolean.FALSE.equals(required) ? SignIn.NONE : SignIn.UNSUPPORTED;
            case "oauth" -> {
                JSONObject oauth = auth == null ? null : auth.optJSONObject("oauth");
                String client = suggested.optString("client");
                yield Boolean.TRUE.equals(required) && oauth != null && Boolean.TRUE.equals(oauth.opt("pkce"))
                        && Set.of("managed", "metadata_document", "registration", "builtin").contains(client)
                        ? SignIn.OAUTH : "own".equals(client) ? SignIn.TOKEN : SignIn.UNSUPPORTED;
            }
            case "token" -> SignIn.TOKEN;
            default -> SignIn.UNSUPPORTED;
        };
        JSONArray tools = response.optJSONArray("tools");
        return new Checked(target, signIn, transport, tools == null ? 0 : tools.length());
    }

    static Call scopedAdd(JSONObject configuration, Checked checked) {
        AddTarget target = checked.target;
        if (configuration == null || !checked.savable() || !validTarget(target)
                || !Set.of("streamable_http", "sse").contains(checked.transport)) return null;
        JSONObject config = configuration.optJSONObject("config");
        if (config == null) return null;
        JSONObject servers = config.optJSONObject("mcp_servers");
        if (config.has("mcp_servers") && servers == null) return null;
        for (Iterator<String> keys = servers == null ? java.util.Collections.emptyIterator() : servers.keys(); keys.hasNext();) {
            if (target.name.equalsIgnoreCase(keys.next())) return null;
        }
        String version = "";
        JSONArray layers = configuration.optJSONArray("layers");
        for (int i = 0; layers != null && i < layers.length(); i++) {
            JSONObject layer = layers.optJSONObject(i);
            if (layer == null || !"user".equals(layer.opt("layer"))) continue;
            if (!version.isEmpty() || !Boolean.TRUE.equals(layer.opt("writable"))) return null;
            version = layer.optString("version");
            if (!version.matches("absent|[a-f0-9]{16}")) return null;
        }
        if (version.isEmpty()) return null;
        JSONObject connector = fields("url", target.address, "transport", checked.transport);
        if (checked.signIn == SignIn.OAUTH) put(connector, "auth", "oauth");
        JSONObject edit = fields("key_path", "mcp_servers." + target.name, "value", connector, "merge", "replace");
        return new Call("config/write", fields("layer", "user", "expected_version", version,
                "edits", new JSONArray().put(edit)));
    }

    private static boolean validTarget(AddTarget target) {
        AddTarget parsed = addTarget(target.address, Set.of());
        return parsed != null && target.name.matches("[a-z0-9_-]{1,32}") && parsed.origin.equals(target.origin);
    }

    void list(String machineId, HerService.SettingsResult completion) {
        read(machineId, new Call("mcp/list", new JSONObject()), "Could not read connectors on this machine.",
                (reply, error) -> {
                    if (error != null) {
                        completion.complete(null, error);
                        return;
                    }
                    JSONObject projected = connectors(machineId, reply);
                    completion.complete(projected, projected == null ? "The connector list is unavailable." : null);
                });
    }

    void tools(String machineId, String connectorName, HerService.SettingsResult completion) {
        if (connectorName.isBlank() || connectorName.length() > 128
                || connectorName.codePoints().anyMatch(Character::isISOControl)) {
            completion.complete(null, "Select an existing connector.");
            return;
        }
        read(machineId, new Call("mcp/tools", fields("name", connectorName)), "Could not read tools for this connector.",
                (reply, error) -> {
                    JSONArray rows = reply == null ? null : reply.optJSONArray("tools");
                    if (rows == null) {
                        completion.complete(null, error == null ? "The tool list is unavailable." : error);
                        return;
                    }
                    JSONArray tools = new JSONArray();
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject tool = rows.optJSONObject(i);
                        if (tool == null || tool.optString("name").isBlank()) continue;
                        tools.put(fields("name", text(tool, "name", 160), "title", text(tool, "title", 160),
                                "description", text(tool, "description", 1500)));
                    }
                    completion.complete(fields("tools", tools, "source", text(reply, "source", 16),
                            "checked_at", text(reply, "checked_at", 64)), null);
                });
    }

    void setEnabled(String machineId, JSONObject selected, boolean enabled, BooleanSupplier current,
                    HerService.SettingsResult completion) {
        if (!current.getAsBoolean()) return;
        if (selected == null || !selected.optBoolean("canToggle") || selected.optString("scope").isEmpty()) {
            completion.complete(null, "This connector cannot be changed on Android.");
            return;
        }
        list(machineId, (fresh, readError) -> {
            if (!current.getAsBoolean()) return;
            if (readError != null) {
                completion.complete(null, readError);
                return;
            }
            Call write = scopedEdit(fresh, selected, enabled);
            if (write == null) {
                completion.complete(fresh, "The connector changed. Review it before trying again.");
                return;
            }
            read(machineId, write, "Could not change this connector.", (reply, writeError) -> {
                if (!current.getAsBoolean()) return;
                if (writeError != null) {
                    completion.complete(fresh, writeError);
                    return;
                }
                String status = reply.optString("status");
                if (!status.equals("ok") && !status.equals("overridden")) {
                    completion.complete(fresh, "Could not verify whether the connector setting was saved.");
                    return;
                }
                list(machineId, (updated, refreshError) -> {
                    if (!current.getAsBoolean()) return;
                    JSONObject after = find(updated, selected.optString("name"));
                    if (status.equals("overridden") || after != null && after.optBoolean("enabled") != enabled) {
                        completion.complete(updated, "Another configuration layer controls this connector.");
                    } else if (refreshError != null || after == null) {
                        completion.complete(updated, "The setting was saved, but the connector could not be refreshed.");
                    } else {
                        completion.complete(updated, null);
                    }
                });
            });
        });
    }

    private void read(String machineId, Call call, String failure, HerService.SettingsResult completion) {
        transport.call(machineId, call, (reply, error) ->
                completion.complete(reply, error != null || reply == null ? failure : null));
    }

    static JSONObject connectors(String machine, JSONObject reply) {
        JSONArray rows = reply == null ? null : reply.optJSONArray("servers");
        if (rows == null) return null;
        JSONArray servers = new JSONArray();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject raw = rows.optJSONObject(i);
            if (raw == null) continue;
            String name = raw.optString("name");
            if (name.isBlank() || name.length() > 128 || name.codePoints().anyMatch(Character::isISOControl)) continue;
            String transport = text(raw, "transport", 16);
            String layer = text(raw, "layer", 20);
            String disabledBy = text(raw, "disabled_by", 20);
            boolean validRemote = transport.equals("http") || transport.equals("sse");
            String origin = validRemote ? origin(raw.optString("summary")) : "";
            boolean editable = raw.optBoolean("editable");
            boolean enabled = raw.optBoolean("enabled");
            boolean managed = !raw.optString("connector").isEmpty();
            JSONObject rawStatus = raw.optJSONObject("status");
            boolean canToggle = name.matches("[A-Za-z0-9_-]{1,32}") && editable && layer.equals("user")
                    && !origin.isEmpty() && !managed && (disabledBy.isEmpty() || disabledBy.equals("user"))
                    && raw.opt("enabled") instanceof Boolean && !text(rawStatus, "state", 24).equals("untrusted");
            JSONObject status = fields("state", text(rawStatus, "state", 24), "source", text(rawStatus, "source", 16),
                    "checked_at", text(rawStatus, "checked_at", 64));
            if (rawStatus != null && rawStatus.opt("tools") instanceof Number count) {
                put(status, "tools", count.intValue());
            }
            String target = canToggle ? fingerprint(machine, raw) : "";
            String authScope = !managed && origin.startsWith("https://") && "oauth".equals(raw.opt("auth"))
                    ? authFingerprint(machine, raw) : "";
            servers.put(fields("name", name, "layer", layer, "editable", editable, "enabled", enabled,
                    "disabled_by", disabledBy, "transport", transport, "summary", origin,
                    "description", text(raw, "description", 300), "auth", text(raw, "auth", 20),
                    "auth_state", text(raw, "auth_state", 24), "auth_partial", raw.optBoolean("auth_partial"),
                    "managed", managed, "status", status, "canToggle", canToggle, "group", group(name), "scope", target,
                    "authScope", authScope));
        }
        return fields("servers", servers);
    }

    static Call scopedEdit(JSONObject fresh, JSONObject selected, boolean enabled) {
        String name = selected.optString("name");
        JSONObject current = find(fresh, name);
        if (current == null || !name.matches("[A-Za-z0-9_-]{1,32}") || !current.optBoolean("canToggle")
                || !selected.optString("scope").equals(current.optString("scope"))
                || current.optString("scope").isEmpty() || current.optBoolean("enabled") == enabled) return null;
        Object value = enabled && current.optString("disabled_by").equals("user") ? JSONObject.NULL : enabled;
        JSONObject edit = fields("key_path", "mcp_servers." + name + ".enabled", "value", value, "merge", "replace");
        return new Call("config/write", fields("layer", "user", "edits", new JSONArray().put(edit)));
    }

    private static JSONObject find(JSONObject response, String name) {
        JSONArray servers = response == null ? null : response.optJSONArray("servers");
        JSONObject found = null;
        for (int i = 0; servers != null && i < servers.length(); i++) {
            JSONObject row = servers.optJSONObject(i);
            if (row != null && name.equals(row.optString("name"))) {
                if (found != null) return null;
                found = row;
            }
        }
        return found;
    }

    private static String group(String name) {
        String key = name.toLowerCase(Locale.ROOT);
        for (Group group : GROUPS) for (Entry entry : group.entries()) if (entry.id().equals(key)) return group.id();
        return "other";
    }

    private static String origin(String text) {
        try {
            URI url = URI.create(text);
            String scheme = url.getScheme(), host = url.getHost();
            if (host != null && ("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme))
                    && url.getRawUserInfo() == null) {
                return scheme.toLowerCase(Locale.ROOT) + "://" + host.toLowerCase(Locale.ROOT)
                        + (url.getPort() == -1 ? "" : ":" + url.getPort());
            }
        } catch (IllegalArgumentException ignored) {
            // Only well-formed HTTP(S) origins are eligible for an edit or preview.
        }
        return "";
    }

    private static String fingerprint(String machine, JSONObject raw) {
        JSONArray scope = new JSONArray();
        scope.put(machine);
        for (String key : List.of("name", "layer", "file", "transport", "summary", "identity", "connector",
                "auth", "enabled", "disabled_by")) scope.put(raw.optString(key));
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256")
                    .digest(scope.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static String authFingerprint(String machine, JSONObject raw) {
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            digestField(hash, machine);
            for (String key : List.of("name", "layer", "file", "transport", "summary", "identity", "connector",
                    "auth", "enabled", "disabled_by")) digestField(hash, raw.optString(key));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hash.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static void digestField(MessageDigest hash, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        hash.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
        hash.update(bytes);
    }

    private static String text(JSONObject value, String field, int limit) {
        String text = value == null ? "" : value.optString(field);
        return text.length() > limit ? text.substring(0, limit) : text;
    }

    private static JSONObject fields(Object... values) {
        JSONObject object = new JSONObject();
        for (int i = 0; i < values.length; i += 2) put(object, (String) values[i], values[i + 1]);
        return object;
    }

    private static void put(JSONObject object, String key, Object value) {
        try {
            object.put(key, value);
        } catch (JSONException e) {
            throw new IllegalArgumentException(e);
        }
    }
}
