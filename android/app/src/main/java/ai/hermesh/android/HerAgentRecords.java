package ai.hermesh.android;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** The read-only portion of a Her sub-agent's transcript. */
final class HerAgentRecords {
    private static final int TAIL = 80, HISTORY = 40, TEXT = 2_000, DISPLAY_AGENTS = 64;
    private static final Pattern AGENT_ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final Pattern LIVE_AGENT_ID = Pattern.compile("[a-f0-9]{8}-[a-f0-9]{4}-7[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}");
    private static final Pattern TASK_ID = Pattern.compile("t[1-9][0-9]{0,9}");
    private static final Pattern ITEM_ID = Pattern.compile("[A-Za-z0-9_.:-]{1,160}");
    private static final List<String> OUTCOMES = List.of("completed", "failed", "interrupted");
    private static final List<String> STATES = List.of("running", "closed", "completed", "failed", "interrupted");
    private static final long CLOCK_SKEW_MS = 24 * 60 * 60 * 1000;

    private HerAgentRecords() {}

    static boolean validAgent(String id) { return AGENT_ID.matcher(id).matches(); }

    static String runningTask(JSONObject snapshot, String id) {
        if (snapshot == null) return "";
        JSONObject session = snapshot.optJSONObject("session");
        if (session == null) return "";
        JSONArray rows = snapshot.optJSONArray("agents");
        JSONObject matched = null;
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null || !id.equals(row.opt("agent_id"))) continue;
            if (matched != null) return "";
            matched = row;
        }
        return runningTask(matched, id, session.optString("session_id"));
    }

    private static String runningTask(JSONObject agent, String id, String session) {
        if (agent == null || !LIVE_AGENT_ID.matcher(id).matches() || session.isEmpty() || id.equals(session) ||
                !"running".equals(agent.opt("status"))) return "";
        JSONObject task = agent.optJSONObject("active_task");
        if (task == null || !(task.opt("task_id") instanceof String key) || !TASK_ID.matcher(key).matches()) return "";
        return Long.parseLong(key.substring(1)) <= 0xffffffffL ? key : "";
    }

    static long cursorIndex(String agent, String cursor) {
        if (!validAgent(agent) || !cursor.startsWith(agent + "/i")) return -1;
        String digits = cursor.substring(agent.length() + 2);
        if (digits.isEmpty() || digits.charAt(0) == '0' || digits.length() > 19
                || !digits.chars().allMatch(c -> c >= '0' && c <= '9')) return -1;
        try { return Long.parseLong(digits); }
        catch (NumberFormatException ignored) { return -1; }
    }

    static void install(JSONObject snapshot) {
        JSONArray agents = snapshot.optJSONArray("agents");
        for (int i = 0; agents != null && i < agents.length(); i++) {
            JSONObject agent = agents.optJSONObject(i);
            if (agent == null) continue;
            JSONObject raw = agent.optJSONObject("transcript");
            HerAgentUsage.install(agent, raw);
            put(agent, "record", project(raw, agent.optString("agent_id"), TAIL));
            agent.remove("recordSeq");
            agent.remove("transcript");
        }
    }

    static void noteStatus(JSONObject agent, JSONObject event) {
        long since = HerAgentUsage.time(event.opt("ts"));
        if (since > 0) put(agent, "since", since);
    }

    static String before(JSONObject agent) {
        JSONObject record = agent == null ? null : agent.optJSONObject("record");
        return record == null ? "" : record.optString("before");
    }

    static boolean apply(JSONObject agent, JSONObject event) {
        long sequence = event.optLong("seq");
        if (sequence <= agent.optLong("recordSeq")) return false;
        put(agent, "recordSeq", sequence);
        HerAgentUsage.apply(agent, event);
        String type = event.optString("type");
        JSONObject current = agent.optJSONObject("record");
        if (current == null) current = project(null, agent.optString("agent_id"), TAIL);
        JSONArray items = current.optJSONArray("items");
        if ("session_rewound".equals(type)) {
            JSONObject rewound = new JSONObject();
            JSONArray keep = new JSONArray();
            String from = "message:" + event.optString("message_id");
            boolean found = false;
            for (int i = 0; i < items.length(); i++) {
                JSONObject row = items.optJSONObject(i);
                if (from.equals(row.optString("id"))) { found = true; break; }
                keep.put(row);
            }
            put(rewound, "items", found ? keep : new JSONArray());
            if (found) {
                put(rewound, "before", before(agent));
                if (current.optBoolean("truncated")) put(rewound, "truncated", true);
            }
            put(agent, "record", rewound);
            return true;
        }
        JSONObject addition = switch (type) {
            case "message_completed" -> message(event);
            case "task_completed", "task_failed", "task_interrupted" -> task(event, type.substring(5));
            default -> null;
        };
        if (addition == null || has(items, addition.optString("id"))) return true;
        JSONArray next = new JSONArray();
        for (int i = Math.max(0, items.length() - TAIL + 1); i < items.length(); i++) next.put(items.opt(i));
        next.put(addition);
        JSONObject updated = new JSONObject();
        put(updated, "items", next);
        put(updated, "before", before(agent));
        if (current.optBoolean("truncated") || items.length() == TAIL) put(updated, "truncated", true);
        put(agent, "record", updated);
        return true;
    }

    static JSONObject history(JSONObject wire, String agent, String from) throws JSONException {
        JSONArray items = wire.optJSONArray("items");
        if (items == null || items.length() > HISTORY || cursorIndex(agent, from) < 0) {
            throw new JSONException("Invalid sub-agent history.");
        }
        String before = wire.isNull("before") ? "" : wire.optString("before");
        if (!before.isEmpty() && (cursorIndex(agent, before) < 0 || cursorIndex(agent, before) >= cursorIndex(agent, from))) {
            throw new JSONException("Wrong sub-agent history cursor.");
        }
        return project(wire, agent, HISTORY);
    }

    static JSONObject displaySnapshot(JSONObject snapshot) {
        return displaySnapshot(snapshot, false);
    }

    static JSONObject displaySnapshot(JSONObject snapshot, boolean exactTranscript) {
        if (snapshot == null) return null;
        JSONArray agents = snapshot.optJSONArray("agents");
        if (agents == null) return snapshot;
        JSONObject result = new JSONObject();
        for (var keys = snapshot.keys(); keys.hasNext(); ) {
            String key = keys.next();
            if (!key.equals("agents")) put(result, key, snapshot.opt(key));
        }
        JSONArray projected = new JSONArray();
        Set<String> seen = new HashSet<>(), duplicates = new HashSet<>(), included = new HashSet<>();
        JSONObject conversation = snapshot.optJSONObject("session");
        String session = conversation == null ? "" : conversation.optString("session_id");
        Map<String, HerProgressOrigin.Origin> sources = exactTranscript ? HerProgressOrigin.derive(snapshot, session) : Map.of();
        for (int i = 0; i < agents.length(); i++) {
            String id = agentId(agents.optJSONObject(i), session);
            if (!id.isEmpty() && !seen.add(id)) duplicates.add(id);
        }
        // Do not let settled rows crowd live work out of the bounded projection.
        // Most-recent launch (snapshot order) wins within either tier if oversize.
        for (boolean running : new boolean[]{true, false}) {
            for (int i = agents.length() - 1; i >= 0 && included.size() < DISPLAY_AGENTS; i--) {
                JSONObject agent = agents.optJSONObject(i);
                String id = agentId(agent, session);
                if (!id.isEmpty() && !duplicates.contains(id) && running == "running".equals(agent.opt("status"))) {
                    included.add(id);
                }
            }
        }
        for (int i = 0; i < agents.length(); i++) {
            JSONObject raw = agents.optJSONObject(i);
            String id = agentId(raw, session);
            if (!included.contains(id)) continue;
            JSONObject agent = new JSONObject();
            put(agent, "agent_id", id);
            if (raw.opt("call_id") instanceof String call && HerProgressOrigin.validId(call)) put(agent, "call_id", call);
            HerProgressOrigin.Origin source = sources.get(id);
            if (source != null) put(agent, "source", source.json());
            for (String key : List.of("name", "description", "summary")) {
                String value = text(raw.opt(key), key.equals("name") ? 120 : 600);
                if (!value.isEmpty()) put(agent, key, value);
            }
            String status = raw.optString("status");
            if (STATES.contains(status)) put(agent, "status", status);
            JSONObject active = raw.optJSONObject("active_task");
            JSONArray approvals = active == null ? null : active.optJSONArray("approvals");
            if (status.equals("running") && approvals != null && approvals.length() > 0) put(agent, "waiting", true);
            if (active != null) {
                String task = runningTask(raw, id, session);
                if (!task.isEmpty()) {
                    JSONObject exact = new JSONObject();
                    put(exact, "task_id", task);
                    put(agent, "active_task", exact);
                }
            }
            long elapsed = raw.optLong("elapsed_ms", -1);
            if (elapsed >= 0) put(agent, "elapsed_ms", elapsed);
            long since = HerAgentUsage.time(raw.opt("since"));
            if (since > 0 && since <= System.currentTimeMillis() + CLOCK_SKEW_MS) {
                put(agent, "updated_ms", since);
                if (status.equals("running")) put(agent, "since_ms", since);
            }
            HerAgentUsage.display(raw, agent);
            Object rawError = raw.opt("error");
            String error = text(rawError instanceof JSONObject detail ? detail.opt("message") : rawError, 300);
            if (!error.isEmpty()) put(agent, "error", error);
            JSONObject record = raw.optJSONObject("record");
            put(agent, "transcript", record == null ? project(null, id, TAIL) : record);
            projected.put(agent);
        }
        put(result, "agents", projected);
        return result;
    }

    private static String agentId(JSONObject agent, String session) {
        if (agent == null || !(agent.opt("agent_id") instanceof String id) || !validAgent(id) || id.equals(session)) return "";
        return id;
    }

    private static JSONObject project(JSONObject raw, String agent, int limit) {
        JSONArray items = new JSONArray();
        JSONObject projected = new JSONObject();
        JSONArray records = raw == null ? null : raw.optJSONArray("items");
        int size = records == null ? 0 : records.length();
        String before = raw == null || raw.isNull("before") ? "" : raw.optString("before");
        long index = cursorIndex(agent, before);
        if (index >= 0) put(projected, "before", before);
        int dropped = Math.max(0, size - limit);
        if (dropped > 0) {
            // A snapshot's raw items are contiguous at its cursor. Relocate the
            // anchor past the local cut so the dropped prefix remains pageable.
            long base = index >= 0 ? index : raw.isNull("before") && validAgent(agent) ? 0 : -1;
            if (base >= 0 && base <= Long.MAX_VALUE - dropped) {
                put(projected, "before", agent + "/i" + (base + dropped));
            } else put(projected, "truncated", true);
        }
        for (int i = dropped; i < size; i++) {
            JSONObject candidate = records.optJSONObject(i);
            if (candidate == null) continue;
            JSONObject row = switch (candidate.optString("type")) {
                case "message" -> message(candidate);
                case "task_end" -> task(candidate, candidate.optString("outcome"));
                default -> null;
            };
            if (row != null && !has(items, row.optString("id"))) items.put(row);
        }
        put(projected, "items", items);
        return projected;
    }

    private static JSONObject message(JSONObject input) {
        String id = input.optString("message_id");
        JSONObject message = input.optJSONObject("message");
        if (!ITEM_ID.matcher(id).matches() || message == null) return null;
        String role = message.optString("role");
        if (!role.equals("assistant") && !role.equals("user")) return null;
        JSONArray content = message.optJSONArray("content");
        StringBuilder body = new StringBuilder();
        for (int i = 0; content != null && i < Math.min(content.length(), 128) && body.length() < TEXT; i++) {
            JSONObject part = content.optJSONObject(i);
            if (part == null || !"text".equals(part.optString("type"))) continue;
            Object value = part.opt("text");
            if (role.equals("user") && value instanceof String source) value = taskBrief(source);
            String words = text(value, TEXT - body.length() - (body.length() == 0 ? 0 : 1));
            if (!words.isEmpty()) {
                if (body.length() != 0) body.append('\n');
                body.append(words);
            }
        }
        if (body.length() == 0) return null;
        JSONObject row = new JSONObject();
        put(row, "id", "message:" + id);
        put(row, "type", "message");
        put(row, "role", role);
        put(row, "text", body.toString());
        return row;
    }

    private static JSONObject task(JSONObject input, String outcome) {
        String id = input.optString("task_id");
        if (!ITEM_ID.matcher(id).matches() || !OUTCOMES.contains(outcome)) return null;
        JSONObject row = new JSONObject();
        put(row, "id", "task:" + id);
        put(row, "type", "task_end");
        put(row, "outcome", outcome);
        if (input.opt("ts") instanceof Number timestamp && timestamp.longValue() > 0) put(row, "ts", timestamp.longValue());
        return row;
    }

    private static boolean has(JSONArray items, String id) {
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item != null && id.equals(item.optString("id"))) return true;
        }
        return false;
    }

    private static String taskBrief(String value) {
        String source = value.trim();
        if (!source.startsWith("You are a sub-agent")) return source;
        int open = source.lastIndexOf("<task>");
        if (open < 0) return "";
        int start = open + "<task>".length();
        int close = source.lastIndexOf("</task>");
        return source.substring(start, close >= start ? close : source.length());
    }

    private static String text(Object value, int limit) {
        if (!(value instanceof String source) || limit < 1) return "";
        StringBuilder result = new StringBuilder();
        for (int offset = 0; offset < source.length() && offset < 4 * limit; ) {
            int point = source.codePointAt(offset);
            offset += Character.charCount(point);
            if (Character.getType(point) == Character.FORMAT || Character.isISOControl(point) && point != '\n' && point != '\t') continue;
            if (result.length() + Character.charCount(point) > limit) break;
            result.appendCodePoint(point);
        }
        return result.toString().trim();
    }

    private static void put(JSONObject object, String key, Object value) {
        try { object.put(key, value); }
        catch (JSONException e) { throw new IllegalArgumentException(e); }
    }
}
