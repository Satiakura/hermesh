package ai.hermesh.android;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Filters for Her's sent-file metadata. None of these read file bytes. */
record HerDeliveryFilter(String query, Type type, Source source) {
    static final int QUERY_LIMIT = 160;
    static final HerDeliveryFilter ALL = new HerDeliveryFilter("", Type.ALL, null);

    enum Type { ALL, DOCUMENTS, MEDIA }
    enum SourceKind { CONVERSATION, ROUTINE, SESSION }

    record Source(SourceKind kind, String key) {
        Source {
            if (kind == null || key == null || (kind == SourceKind.CONVERSATION ? !key.isEmpty()
                    : key.trim().isEmpty() || key.length() > 256 || key.codePoints().anyMatch(Character::isISOControl))) {
                throw new IllegalArgumentException("Invalid file source.");
            }
        }

        JSONObject wire() throws JSONException {
            JSONObject value = new JSONObject().put("kind", kind.name().toLowerCase(Locale.ROOT));
            return switch (kind) {
                case CONVERSATION -> value;
                case ROUTINE -> value.put("id", key);
                case SESSION -> value.put("name", key);
            };
        }
    }

    record Facet(Source source, String label, int files, int media, boolean deleted) {
        int count(Type type) {
            return switch (type) {
                case ALL -> files;
                case DOCUMENTS -> files - media;
                case MEDIA -> media;
            };
        }
    }

    HerDeliveryFilter {
        query = clean(query == null ? "" : query).trim();
        if (query.length() > QUERY_LIMIT) {
            int end = Character.isHighSurrogate(query.charAt(QUERY_LIMIT - 1)) ? QUERY_LIMIT - 1 : QUERY_LIMIT;
            query = query.substring(0, end).trim();
        }
        if (type == null) throw new IllegalArgumentException("Invalid file type.");
    }

    boolean active() { return !query.isEmpty() || type != Type.ALL || source != null; }

    JSONObject request(String bot, long before, int limit) throws JSONException {
        if (bot.trim().isEmpty() || before < 0 || limit <= 0) throw new IllegalArgumentException("Invalid file page.");
        JSONObject params = new JSONObject().put("bot_id", bot).put("limit", limit);
        if (!query.isEmpty()) params.put("query", query);
        if (type != Type.ALL) params.put("media", type == Type.MEDIA);
        if (source != null) params.put("source", source.wire());
        if (before > 0) params.put("before", before);
        return params;
    }

    long next(long before, JSONObject reply) {
        long cursor = reply.optLong("next");
        return cursor > 0 && (before == 0 || cursor < before) ? cursor : 0;
    }

    JSONArray rows(JSONArray incoming, boolean offline) {
        JSONArray result = new JSONArray();
        if (incoming == null) return result;
        String lower = query.toLowerCase(Locale.ROOT);
        for (int i = 0; i < incoming.length(); i++) {
            JSONObject row = incoming.optJSONObject(i);
            if (row == null || row.optString("path").trim().isEmpty() || row.optString("name").trim().isEmpty()) continue;
            boolean media = switch (row.optString("kind")) {
                case "image", "audio", "video" -> true;
                default -> false;
            };
            if (type != Type.ALL && media != (type == Type.MEDIA)) continue;
            if (offline && !matchesKept(row, lower)) continue;
            result.put(row);
        }
        return result;
    }

    private boolean matchesKept(JSONObject row, String lower) {
        JSONArray versions = row.optJSONArray("versions");
        JSONObject latest = versions == null ? null : versions.optJSONObject(0);
        if (source != null) {
            if (latest == null) return false;
            JSONObject origin = latest.optJSONObject("source");
            boolean matches = switch (source.kind) {
                case CONVERSATION -> origin == null;
                case ROUTINE -> origin != null && "routine".equals(origin.optString("kind"))
                        && source.key.equals(origin.optString("id"));
                case SESSION -> origin != null && "session".equals(origin.optString("kind"))
                        && source.key.equals(origin.optString("name"));
            };
            if (!matches) return false;
        }
        if (lower.isEmpty() || row.optString("name").toLowerCase(Locale.ROOT).contains(lower)) return true;
        for (int i = 0; versions != null && i < versions.length(); i++) {
            JSONObject version = versions.optJSONObject(i);
            if (version == null) continue;
            JSONObject origin = version.optJSONObject("source");
            if (version.optString("text").toLowerCase(Locale.ROOT).contains(lower)
                    || origin != null && origin.optString("name").toLowerCase(Locale.ROOT).contains(lower)) return true;
        }
        return false;
    }

    static List<Facet> facets(JSONObject response) {
        JSONArray rows = response == null ? null : response.optJSONArray("sources");
        List<Facet> facets = new ArrayList<>();
        Set<Source> seen = new HashSet<>();
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            JSONObject raw = row.optJSONObject("filter");
            if (raw == null) continue;
            try {
                Source source = switch (raw.optString("kind")) {
                    case "conversation" -> new Source(SourceKind.CONVERSATION, "");
                    case "routine" -> new Source(SourceKind.ROUTINE, raw.optString("id"));
                    case "session" -> new Source(SourceKind.SESSION, raw.optString("name"));
                    default -> null;
                };
                int files = row.optInt("files"), media = row.optInt("media", -1);
                if (source == null || files < 0 || media < 0 || media > files || !seen.add(source)) continue;
                String label = clean(row.optString("name", source.key)).trim();
                if (label.length() > QUERY_LIMIT) {
                    int end = Character.isHighSurrogate(label.charAt(QUERY_LIMIT - 1)) ? QUERY_LIMIT - 1 : QUERY_LIMIT;
                    label = label.substring(0, end);
                }
                facets.add(new Facet(source, label, files, media, row.optBoolean("gone")));
            } catch (IllegalArgumentException ignored) {
                // A malformed or unsupported source cannot be selected.
            }
        }
        return List.copyOf(facets);
    }

    private static String clean(String value) {
        return value.replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]", " ");
    }
}
