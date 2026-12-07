package ai.hermesh.android;

import org.json.JSONObject;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Work sent from a named Her conversation, from one synchronized workspace snapshot. */
final class SessionFamily {
    private static final int INITIAL_LIMIT = 5;
    private static final Pattern TARGET = Pattern.compile("[A-Za-z0-9_-]{1,128}");

    enum Phase { ATTENTION, ACTIVE, DONE }
    enum Mark { WAITING, FAILED, UNREAD, NONE }

    record Summary(int count, Phase phase, Instant updated) {}
    record Slice(List<JSONObject> visible, int hiddenCount) {}
    private record Key(String session, String machine) {}

    private final Map<Key, JSONObject> parents;
    private final Map<Key, List<JSONObject>> children;

    private SessionFamily(Map<Key, JSONObject> parents, Map<Key, List<JSONObject>> children) {
        this.parents = Map.copyOf(parents);
        this.children = Map.copyOf(children);
    }

    static SessionFamily build(List<JSONObject> rows) {
        Map<String, JSONObject> unique = new HashMap<>();
        Set<String> ambiguous = new HashSet<>();
        for (JSONObject row : rows) {
            String id = target(row, "sessionId");
            if (!id.isEmpty() && unique.putIfAbsent(id, row) != null) ambiguous.add(id);
        }
        ambiguous.forEach(unique::remove);
        Map<Key, JSONObject> parents = new HashMap<>();
        Map<Key, List<JSONObject>> children = new HashMap<>();
        for (JSONObject child : unique.values()) {
            Key childKey = key(child);
            if (childKey == null || archived(child) || !coding(child)) continue;
            JSONObject lineage = child.optJSONObject("lineage");
            if (lineage == null || !"her".equals(lineage.opt("relationship"))) continue;
            JSONObject parent = unique.get(target(lineage, "parentSessionId"));
            Key parentKey = key(parent);
            if (parentKey == null || parentKey.equals(childKey) || archived(parent) || !HerStartTargets.her(parent)) continue;
            parents.put(childKey, parent);
            children.computeIfAbsent(parentKey, ignored -> new ArrayList<>()).add(child);
        }
        for (Map.Entry<Key, List<JSONObject>> family : children.entrySet()) {
            List<JSONObject> work = family.getValue();
            work.sort(Comparator.comparing(SessionFamily::updated).reversed()
                    .thenComparing(row -> row.optString("sessionId")));
            family.setValue(List.copyOf(work));
        }
        return new SessionFamily(parents, children);
    }

    List<JSONObject> children(JSONObject parent) {
        Key target = key(parent);
        return target == null ? List.of() : children.getOrDefault(target, List.of());
    }

    JSONObject parent(JSONObject child) {
        Key target = key(child);
        return target == null ? null : parents.get(target);
    }

    Summary summary(JSONObject row) {
        List<JSONObject> work = children(row);
        boolean attention = attention(row), active = active(row);
        Instant latest = updated(row);
        for (JSONObject child : work) {
            attention |= attention(child);
            active |= active(child);
            Instant date = updated(child);
            if (date.isAfter(latest)) latest = date;
        }
        return new Summary(work.size(), attention ? Phase.ATTENTION : active ? Phase.ACTIVE : Phase.DONE, latest);
    }

    Mark mark(JSONObject row, Set<String> unreadIds) {
        if (waiting(row)) return Mark.WAITING;
        boolean failed = failed(row), busy = active(row), unread = unreadIds.contains(target(row, "sessionId"));
        for (JSONObject child : children(row)) {
            if (waiting(child)) return Mark.WAITING;
            failed |= failed(child);
            busy |= active(child);
            unread |= unreadIds.contains(target(child, "sessionId"));
        }
        return failed ? Mark.FAILED : !busy && unread ? Mark.UNREAD : Mark.NONE;
    }

    Slice slice(JSONObject parent, boolean showAll, String selectedId) {
        List<JSONObject> work = children(parent);
        if (showAll || work.size() <= INITIAL_LIMIT) return new Slice(work, 0);
        Set<String> keep = new HashSet<>();
        for (JSONObject child : work) {
            String id = target(child, "sessionId");
            if (id.equals(selectedId) || attention(child) || active(child)) keep.add(id);
        }
        for (JSONObject child : work) {
            if (keep.size() >= INITIAL_LIMIT) break;
            keep.add(target(child, "sessionId"));
        }
        List<JSONObject> visible = new ArrayList<>();
        for (JSONObject child : work) if (keep.contains(target(child, "sessionId"))) visible.add(child);
        return new Slice(List.copyOf(visible), work.size() - visible.size());
    }

    private static Key key(JSONObject row) {
        String id = target(row, "sessionId"), machine = target(row, "machineId");
        return id.isEmpty() || machine.isEmpty() ? null : new Key(id, machine);
    }

    private static String target(JSONObject row, String field) {
        return row != null && row.opt(field) instanceof String value && TARGET.matcher(value).matches() ? value : "";
    }

    private static boolean coding(JSONObject row) {
        Object agent = row.opt("agent");
        JSONObject model = row.optJSONObject("modelSelection");
        Object instance = model == null ? null : model.opt("instanceId");
        if (row.has("modelSelection") && model == null || agent != null && !(agent instanceof String)
                || instance != null && !(instance instanceof String) || "her".equals(agent) || "her".equals(instance)) return false;
        return agent instanceof String agentName && !agentName.isBlank()
                || instance instanceof String providerName && !providerName.isBlank();
    }

    private static boolean status(JSONObject row, String status) {
        return row != null && ("SESSION_STATUS_" + status).equals(row.opt("status"));
    }

    private static boolean archived(JSONObject row) { return status(row, "ARCHIVED"); }

    private static boolean waiting(JSONObject row) {
        return status(row, "WAITING_INPUT") || status(row, "QUEUED") && Boolean.TRUE.equals(row.opt("queueHeld"));
    }

    private static boolean failed(JSONObject row) {
        if (status(row, "CRASHED")) return true;
        if (!status(row, "IDLE")) return false;
        JSONObject progress = row.optJSONObject("progress");
        JSONObject failure = progress == null ? null : progress.optJSONObject("lastFailure");
        return failure != null && !"FAILURE_KIND_INTERRUPTED".equals(failure.opt("kind"));
    }

    private static boolean attention(JSONObject row) { return waiting(row) || failed(row); }

    private static boolean active(JSONObject row) {
        return status(row, "PREPARING") || status(row, "RUNNING")
                || status(row, "QUEUED") && !Boolean.TRUE.equals(row.opt("queueHeld"))
                || status(row, "IDLE") && row.optLong("activeBackgroundCount") > 0;
    }

    private static Instant updated(JSONObject row) {
        if (row != null && row.opt("updatedAt") instanceof String date) {
            try {
                return Instant.parse(date);
            } catch (DateTimeParseException ignored) {
                // Older summaries can have no usable date.
            }
        }
        return Instant.EPOCH;
    }
}
