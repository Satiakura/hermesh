package ai.hermesh.android;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Exact targets and protocol values for the new Her conversation form. */
final class HerStartTargets {
    private static final String HER = "her", SCRATCH = "scratch";
    private static final Pattern MACHINE = Pattern.compile("m_[a-z2-7]{24}");
    private static final Pattern SESSION = Pattern.compile("s_(?:[a-z2-7]{8}_)?[0-7][0-9a-hjkmnp-tv-z]{25}");
    private static final Pattern COMMAND = Pattern.compile("[A-Za-z0-9_-]{8,128}");
    private static final Pattern MODEL = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_./:~@+\\-]{0,255}");

    static List<JSONObject> machines(JSONObject world) {
        JSONArray items = world == null ? null : world.optJSONArray("machines");
        if (items == null) return List.of();
        Set<String> seen = new HashSet<>(), repeated = new HashSet<>();
        List<JSONObject> ready = new ArrayList<>();
        for (int i = 0; i < items.length(); i++) {
            JSONObject machine = items.optJSONObject(i);
            if (machine == null || !(machine.opt("machineId") instanceof String id) || !MACHINE.matcher(id).matches()) continue;
            if (!seen.add(id)) repeated.add(id);
            JSONObject her = machine.optJSONObject("her"), status = machine.optJSONObject("status");
            if (her == null || !Boolean.TRUE.equals(her.opt("enabled")) || !Boolean.TRUE.equals(her.opt("running"))
                    || !Boolean.TRUE.equals(her.opt("modelReady")) || !empty(her, "unsupported") || !empty(her, "error")
                    || machine.has("status") && status == null || status != null && !off(status, "paused")
                    || !off(machine, "syncing") || !booleanField(machine, "online") || !booleanField(machine, "local")) continue;
            boolean connected = machine.optBoolean("online") || machine.optBoolean("local");
            if (connected ? status == null || !empty(machine, "unreachable")
                    : !empty(machine, "unreachable") && !"offline".equals(machine.opt("unreachable"))) continue;
            ready.add(machine);
        }
        ready.removeIf(row -> repeated.contains(row.optString("machineId")));
        Collator names = Collator.getInstance(Locale.getDefault());
        ready.sort(Comparator.comparing((JSONObject row) -> row.optString("machineName", row.optString("machineId")), names)
                .thenComparing(row -> row.optString("machineId")));
        return List.copyOf(ready);
    }

    static JSONObject provider(JSONObject reply) {
        JSONArray items = reply == null ? null : reply.optJSONArray("providers");
        JSONObject match = null;
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject row = items.optJSONObject(i);
            if (row == null || !HER.equals(row.opt("instanceId"))) continue;
            if (match != null) return null;
            match = row;
        }
        return ready(match) ? match : null;
    }

    private static boolean ready(JSONObject provider) {
        if (provider == null || !HER.equals(provider.opt("instanceId")) || !HER.equals(provider.opt("driver"))
                || !Boolean.TRUE.equals(provider.opt("enabled")) || !Boolean.TRUE.equals(provider.opt("installed"))
                || !Boolean.TRUE.equals(provider.opt("authenticated"))) return false;
        return empty(provider, "compatibility") || "COMPATIBILITY_STATUS_SUPPORTED".equals(provider.opt("compatibility"))
                || "COMPATIBILITY_STATUS_GRACEFUL".equals(provider.opt("compatibility"));
    }

    static boolean supportsFiles(JSONObject provider) {
        JSONObject capabilities = provider == null ? null : provider.optJSONObject("capabilities");
        return capabilities != null && Boolean.TRUE.equals(capabilities.opt("supportsFiles"));
    }

    // No local default is chosen: the host uses Her's current main model.
    static JSONObject selection(JSONObject provider, String model) {
        if (model == null) return null;
        if (model.isEmpty()) return fields("instanceId", HER);
        if (!ready(provider) || !validModel(model)) return null;
        JSONArray models = provider.optJSONArray("models");
        boolean found = false;
        for (int i = 0; models != null && i < models.length(); i++) {
            JSONObject row = models.optJSONObject(i);
            if (row == null || !model.equals(row.opt("slug"))) continue;
            if (found || !off(row, "isLegacy")) return null;
            found = true;
        }
        return found ? fields("instanceId", HER, "model", model) : null;
    }

    // A caller may add verified initial photo refs before submitting. An empty
    // prompt on its own is never submitted by the form.
    static JSONObject request(String machine, JSONObject selection, String prompt, String locale, String command) {
        if (machine == null || !MACHINE.matcher(machine).matches() || command == null || !COMMAND.matcher(command).matches()
                || selection == null || !HER.equals(selection.opt("instanceId"))
                || prompt == null || prompt.length() > 128 << 10 || prompt.getBytes(StandardCharsets.UTF_8).length > 128 << 10
                || prompt.indexOf(0) >= 0 || locale == null || locale.length() > 64) return null;
        JSONObject target = fields("instanceId", HER);
        if (selection.has("model")) {
            if (selection.length() != 2 || !(selection.opt("model") instanceof String model) || !validModel(model)) return null;
            target = fields("instanceId", HER, "model", model);
        } else if (selection.length() != 1) {
            return null;
        }
        return fields("commandId", command, "machineId", machine, "projectId", SCRATCH, "modelSelection", target,
                "initialPrompt", prompt.trim(), "locale", locale, "runtimeMode", "RUNTIME_MODE_SUPERVISED",
                "interactionMode", "INTERACTION_MODE_CODE", "workspace", fields("mode", "WORKSPACE_IN_PLACE"));
    }

    static boolean her(JSONObject session) {
        if (session == null) return false;
        Object agent = session.opt("agent");
        JSONObject selection = session.optJSONObject("modelSelection");
        Object instance = selection == null ? null : selection.opt("instanceId");
        if (session.has("modelSelection") && selection == null) return false;
        return (HER.equals(agent) || HER.equals(instance))
                && (agent == null || "".equals(agent) || HER.equals(agent))
                && (instance == null || "".equals(instance) || HER.equals(instance));
    }

    static boolean receipt(JSONObject reply, String machine) {
        JSONObject session = reply == null ? null : reply.optJSONObject("session");
        if (!her(session) || machine == null || !MACHINE.matcher(machine).matches()
                || !machine.equals(session.opt("machineId")) || !SCRATCH.equals(session.opt("projectId"))
                || !(session.opt("sessionId") instanceof String id) || !SESSION.matcher(id).matches()
                || !booleanField(reply, "queuedOffline") || !booleanField(session, "offlineQueued")) return false;
        boolean queued = Boolean.TRUE.equals(reply.opt("queuedOffline"));
        return queued == Boolean.TRUE.equals(session.opt("offlineQueued"))
                && (!queued || "SESSION_STATUS_QUEUED".equals(session.opt("status")));
    }

    private static boolean validModel(String model) { return MODEL.matcher(model).matches() && !"default".equals(model); }
    private static boolean empty(JSONObject row, String key) { return !row.has(key) || "".equals(row.opt(key)); }
    private static boolean off(JSONObject row, String key) { return !row.has(key) || Boolean.FALSE.equals(row.opt(key)); }
    private static boolean booleanField(JSONObject row, String key) { return !row.has(key) || row.opt(key) instanceof Boolean; }

    private static JSONObject fields(Object... pairs) {
        JSONObject row = new JSONObject();
        try {
            for (int i = 0; i < pairs.length; i += 2) row.put((String) pairs[i], pairs[i + 1]);
        } catch (JSONException impossible) {
            throw new AssertionError(impossible);
        }
        return row;
    }

    private HerStartTargets() {}
}
