package ai.hermesh.android;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Last successful agent catalogs, kept per workspace device and exact execution target. */
final class StartProviderCache {
    private static final int ENTRY_LIMIT = 24;
    private static final int BYTE_LIMIT = 192 * 1024;
    private static final String HER = "@her:scratch";
    private final SharedPreferences local;

    StartProviderCache(Context context) {
        this(context.getSharedPreferences("coding-start-catalogs", Context.MODE_PRIVATE));
    }

    StartProviderCache(SharedPreferences local) {
        this.local = local;
    }

    JSONObject load(String owner, String device, String machine, String project) {
        String raw = local.getString(key(owner, device, machine, project), "");
        return raw.isEmpty() ? null : decode(raw);
    }

    JSONObject loadHer(String owner, String device, String machine) {
        return load(owner, device, machine, HER);
    }

    void saveHer(String owner, String device, String machine, JSONObject reply) {
        JSONObject provider = HerStartTargets.provider(reply);
        JSONArray providers = new JSONArray();
        if (provider != null) {
            JSONObject entry = pick(provider, "instanceId", "driver", "enabled", "installed", "authenticated");
            JSONObject caps = provider.optJSONObject("capabilities");
            if (caps != null) put(entry, "capabilities", pick(caps, "supportsImages", "supportsFiles"));
            JSONArray models = new JSONArray();
            for (JSONObject model : StartSessionDialog.rows(provider, "models")) {
                if (model.optString("slug").isEmpty()) continue;
                JSONObject row = pick(model, "slug", "name", "shortName", "isLegacy");
                if (model.has("isLegacy") && !(model.opt("isLegacy") instanceof Boolean)) put(row, "isLegacy", true);
                models.put(row);
            }
            put(entry, "models", models);
            providers.put(entry);
        }
        write(owner, device, machine, HER, new JSONObject(Map.of("at", System.currentTimeMillis(), "providers", providers)));
    }

    void save(String owner, String device, String machine, String project, JSONObject reply) {
        write(owner, device, machine, project, snapshot(reply));
    }

    private synchronized void write(String owner, String device, String machine, String project, JSONObject entry) {
        String key = key(owner, device, machine, project);
        put(entry, "owner", owner);
        String encoded = entry.toString();
        SharedPreferences.Editor edit = local.edit();
        if (encoded.getBytes(StandardCharsets.UTF_8).length > BYTE_LIMIT) {
            edit.remove(key).apply(); // Do not keep authorizing a superseded catalog.
            return;
        }
        Map<String, ?> stored = local.getAll();
        if (!stored.containsKey(key) && stored.size() >= ENTRY_LIMIT) {
            String oldest = null;
            long at = Long.MAX_VALUE;
            for (Map.Entry<String, ?> row : stored.entrySet()) {
                JSONObject prior = row.getValue() instanceof String value ? decode(value) : null;
                long date = prior == null ? 0 : prior.optLong("at");
                if (oldest == null || date < at) {
                    oldest = row.getKey();
                    at = date;
                }
            }
            if (oldest != null) edit.remove(oldest);
        }
        edit.putString(key, encoded).apply();
    }

    synchronized boolean eraseWorkspace(String owner) {
        SharedPreferences.Editor edit = local.edit();
        for (Map.Entry<String, ?> entry : local.getAll().entrySet()) {
            JSONObject value = entry.getValue() instanceof String raw ? decode(raw) : null;
            if (value != null && owner.equals(value.optString("owner"))) edit.remove(entry.getKey());
        }
        return edit.commit();
    }

    static String key(String owner, String device, String machine, String project) {
        return SessionAttachments.hash(new JSONArray().put(owner).put(device).put(machine).put(project)
                .toString().getBytes(StandardCharsets.UTF_8));
    }

    static JSONObject snapshot(JSONObject reply) {
        JSONArray providers = new JSONArray();
        for (JSONObject provider : StartSessionDialog.rows(reply, "providers")) {
            // Keep protocol fields needed to filter a project and build a model selection.
            if (!StartSessionDialog.usable(provider, new JSONObject())) continue;
            JSONObject p = pick(provider, "instanceId", "driver", "acpFlavor", "displayName",
                    "enabled", "installed", "authenticated");
            JSONObject caps = provider.optJSONObject("capabilities");
            if (caps != null) put(p, "capabilities", pick(caps, "supportsImages", "supportsFiles"));
            JSONArray models = new JSONArray();
            for (JSONObject model : StartSessionDialog.rows(provider, "models")) {
                if (model.optString("slug").isEmpty()) continue;
                JSONObject m = pick(model, "slug", "name", "shortName", "isDefault");
                JSONArray descriptors = new JSONArray();
                for (JSONObject descriptor : StartSessionDialog.rows(model, "optionDescriptors")) {
                    JSONObject d = modelOption(descriptor);
                    if (d != null) descriptors.put(d);
                }
                put(m, "optionDescriptors", descriptors);
                models.put(m);
            }
            put(p, "models", models);
            providers.put(p);
        }
        return new JSONObject(Map.of("at", System.currentTimeMillis(), "providers", providers));
    }

    private static JSONObject modelOption(JSONObject source) {
        if (source.optString("id").isEmpty()) return null;
        JSONObject d = pick(source, "id", "type", "role");
        JSONObject current = source.optJSONObject("currentValue");
        String kind = source.optString("type");
        if ("OPTION_DESCRIPTOR_TYPE_SELECT".equals(kind)) {
            JSONArray choices = new JSONArray();
            boolean hasCurrent = false;
            String value = current == null ? "" : current.optString("stringValue");
            for (JSONObject choice : StartSessionDialog.rows(source, "choices")) {
                String id = choice.optString("id");
                if (id.isEmpty()) continue;
                choices.put(pick(choice, "id", "label", "isDefault"));
                hasCurrent |= id.equals(value);
            }
            if (choices.length() == 0) return null;
            put(d, "choices", choices);
            if (hasCurrent) put(d, "currentValue", pick(current, "stringValue"));
        } else if ("OPTION_DESCRIPTOR_TYPE_BOOLEAN".equals(kind)) {
            if (current != null && current.opt("boolValue") instanceof Boolean) {
                put(d, "currentValue", pick(current, "boolValue"));
            }
        } else {
            return null;
        }
        return d;
    }

    private static JSONObject decode(String raw) {
        try {
            return new JSONObject(raw);
        } catch (JSONException invalid) {
            return null;
        }
    }

    private static JSONObject pick(JSONObject from, String... keys) {
        JSONObject result = new JSONObject();
        for (String key : keys) {
            Object value = from.opt(key);
            if (value instanceof String || value instanceof Boolean) put(result, key, value);
        }
        return result;
    }

    private static void put(JSONObject into, String key, Object value) {
        try {
            into.put(key, value);
        } catch (JSONException impossible) {
            throw new IllegalArgumentException(key, impossible);
        }
    }
}
