package ai.hermesh.android;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/** Display fields from one saved routine run. No raw step content is retained. */
final class HerRoutineRunDetails {
    private static final int MAX_ITEMS = 2048;
    static final int MAX_STEPS = 96;
    private HerRoutineRunDetails() {}

    static JSONObject project(JSONObject reply, String expected) throws JSONException {
        JSONObject source = reply.optJSONObject("run");
        if (source == null || expected.isEmpty() || !expected.equals(source.optString("id"))) {
            throw new JSONException("This is not the selected run.");
        }
        JSONObject row = new JSONObject();
        row.put("id", expected);
        String outcome = source.isNull("outcome") ? "" : source.optString("outcome");
        row.put("outcome", switch (outcome) {
            case "", "reported", "quiet", "failed", "interrupted", "skipped" -> outcome;
            default -> "unknown";
        });
        for (String key : new String[]{"scheduled", "started", "ended", "delivered"}) {
            String value = source.optString(key);
            if (date(value) != null) row.put(key, value);
        }
        row.put("late", Boolean.TRUE.equals(source.opt("late")));
        for (String key : new String[]{"note", "report"}) {
            Object value = source.opt(key);
            if (value instanceof String text) {
                int cut = Math.min(text.length(), 32_000);
                if (cut < text.length() && Character.isHighSurrogate(text.charAt(cut - 1))) cut--;
                row.put(key, cut == text.length() ? text : text.substring(0, cut) + "…");
            }
        }
        long tokens = tokens(source.optJSONObject("usage"));
        if (tokens > 0) row.put("tokens", tokens);
        RunSteps steps = new RunSteps();
        steps.read(reply.optJSONArray("transcript"));
        if (steps.rows.length() > 0) row.put("steps", steps.rows);
        if (steps.limited) row.put("stepsLimited", true);
        return new JSONObject().put("run", row);
    }

    private static final class RunSteps {
        final JSONArray rows = new JSONArray();
        final Map<String, Call> calls = new HashMap<>();
        boolean limited;

        void read(JSONArray transcript) throws JSONException {
            if (transcript == null) return;
            int end = Math.min(transcript.length(), MAX_ITEMS);
            limited = end < transcript.length();
            for (int i = 0; i < end; i++) {
                JSONObject item = transcript.optJSONObject(i);
                if (item == null) continue;
                switch (item.optString("type")) {
                    case "message" -> readMessage(item.optJSONObject("message"));
                    case "tool_result" -> readResult(item);
                    case "task_end" -> {
                        if ("failed".equals(item.opt("outcome"))) add("failed");
                        else if ("interrupted".equals(item.opt("outcome"))) add("interrupted");
                    }
                    default -> {}
                }
            }
            JSONObject last = rows.optJSONObject(rows.length() - 1);
            if (!limited && last != null && "message".equals(last.opt("kind"))) rows.remove(rows.length() - 1);
        }

        private void readMessage(JSONObject message) throws JSONException {
            if (message == null || !"assistant".equals(message.opt("role"))) return;
            JSONArray content = message.optJSONArray("content");
            if (content == null) return;
            int end = Math.min(content.length(), 128);
            if (end < content.length()) limited = true;
            for (int i = 0; i < end; i++) {
                JSONObject part = content.optJSONObject(i);
                if (part == null) continue;
                switch (part.optString("type")) {
                    case "thinking" -> {
                        if (Boolean.TRUE.equals(part.opt("redacted"))) add("privateThought");
                        else if (hasText(part)) add("thought");
                    }
                    case "text" -> {
                        if (hasText(part)) add("message");
                    }
                    case "tool_call" -> {
                        String id = field(part, "id");
                        String name = field(part, "name");
                        if (!callId(id) || name.isEmpty() || calls.containsKey(id)) continue;
                        JSONObject step = add("tool");
                        if (step == null) continue;
                        String label = name;
                        if ("call_tool".equals(name)) {
                            // A wrapped call's allowlisted tool identifier is the only argument used.
                            JSONObject args = part.optJSONObject("arguments");
                            label = args == null ? "" : field(args, "name");
                        }
                        step.put("tool", category(label));
                        calls.put(id, new Call(name, label, step));
                    }
                    default -> {}
                }
            }
        }

        private void readResult(JSONObject item) throws JSONException {
            JSONObject result = item.optJSONObject("result");
            String id = field(item, "call_id");
            if (result == null || !callId(id) || !id.equals(result.opt("call_id"))
                    || !(result.opt("is_error") instanceof Boolean error)) return;
            String name = field(result, "tool_name");
            if (name.isEmpty()) return;
            Call call = calls.get(id);
            JSONObject step;
            if (call == null) {
                step = add("tool");
                if (step == null) return;
                step.put("tool", category(name));
                calls.put(id, new Call(name, name, step));
            } else {
                if (!name.equals(call.name()) && !name.equals(call.target())) return;
                step = call.step();
            }
            if (!step.has("status")) step.put("status", error ? "failed" : "completed");
        }

        private JSONObject add(String kind) throws JSONException {
            if (rows.length() >= MAX_STEPS) {
                limited = true;
                return null;
            }
            JSONObject step = new JSONObject().put("kind", kind);
            rows.put(step);
            return step;
        }
    }

    private record Call(String name, String target, JSONObject step) {}

    private static boolean hasText(JSONObject row) {
        return row.opt("text") instanceof String text && !text.isBlank();
    }

    private static String field(JSONObject row, String key) {
        return row.opt(key) instanceof String value && value.length() <= 256 ? value : "";
    }

    private static boolean callId(String id) {
        return !id.isBlank() && id.chars().noneMatch(Character::isISOControl);
    }

    private static String category(String name) {
        return switch (name) {
            case "read" -> "read";
            case "write", "edit" -> "edit";
            case "grep", "find", "ls", "web_search" -> "search";
            case "bash" -> "command";
            case "send_to_user" -> "message";
            default -> "other";
        };
    }

    static Long durationSeconds(JSONObject row, Instant now) {
        Instant start = date(row.optString("started"));
        Instant end = date(row.optString("ended"));
        if (end == null && row.optString("outcome").isEmpty()) end = now;
        return start == null || end == null || end.isBefore(start) ? null : Duration.between(start, end).getSeconds();
    }

    static long lateSeconds(JSONObject row) {
        Instant due = date(row.optString("scheduled"));
        Instant start = date(row.optString("started"));
        return !row.optBoolean("late") || due == null || start == null || !start.isAfter(due)
                ? 0 : Duration.between(due, start).getSeconds();
    }

    private static Instant date(String value) {
        if (value.isEmpty() || value.length() > 64) return null;
        try {
            Instant timestamp = Instant.parse(value);
            return timestamp.getEpochSecond() >= 0 && timestamp.getEpochSecond() < 253_402_300_800L ? timestamp : null;
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    private static long tokens(JSONObject usage) {
        JSONObject models = usage == null ? null : usage.optJSONObject("per_model");
        if (models == null) return 0;
        long sum = 0;
        for (Iterator<String> keys = models.keys(); keys.hasNext(); ) {
            JSONObject model = models.optJSONObject(keys.next());
            if (model == null) continue;
            for (String key : new String[]{"input", "output", "cache_read", "cache_write"}) {
                Object raw = model.opt(key);
                if ((raw instanceof Integer || raw instanceof Long) && ((Number) raw).longValue() > 0) {
                    long number = ((Number) raw).longValue();
                    if (number > Long.MAX_VALUE - sum) return Long.MAX_VALUE;
                    sum += number;
                }
            }
        }
        return sum;
    }
}
