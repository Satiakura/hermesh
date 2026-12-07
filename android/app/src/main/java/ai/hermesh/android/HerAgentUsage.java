package ai.hermesh.android;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.List;

/** Scalar usage for the sub-agent records Android has received. */
final class HerAgentUsage {
    private static final String KEY = "recordUsage";
    private static final int MAX_IDS = 512;
    private static final List<String> TOKEN_FIELDS = List.of("input", "output", "cache_read", "cache_write");

    private HerAgentUsage() {}

    static void install(JSONObject agent, JSONObject transcript) {
        agent.remove(KEY);
        JSONObject facts = facts(agent);
        JSONArray items = transcript == null ? null : transcript.optJSONArray("items");
        JSONObject active = agent.optJSONObject("active_task");
        if (active != null) put(facts, "task", active.optString("task_id"));
        if (items == null || !transcript.isNull("before") && !transcript.optString("before").isEmpty()
                || active != null) put(facts, "partial", true);
        if (items == null) return;
        put(facts, "hasSteps", true);
        int start = Math.max(0, items.length() - MAX_IDS);
        if (start > 0) put(facts, "partial", true);
        for (int i = start; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            switch (item.optString("type")) {
                case "message" -> calls(facts, item.optJSONObject("message"));
                case "tool_result" -> call(facts, item.optString("call_id"));
                case "task_end" -> finish(facts, item);
                default -> { }
            }
        }
    }

    static void reset(JSONObject agent) { agent.remove(KEY); }

    static void apply(JSONObject agent, JSONObject event) {
        JSONObject facts = facts(agent);
        String task = event.optString("task_id");
        switch (event.optString("type")) {
            case "task_started" -> {
                if (!task.isEmpty() && !task.equals(facts.optString("task"))) {
                    put(facts, "task", task);
                    put(facts, "hasSteps", true);
                    facts.remove("live");
                    facts.remove("turn");
                }
            }
            case "turn_completed" -> {
                long turn = number(event.opt("turn"), -1);
                long count = tokens(event.optJSONObject("usage"));
                if (task.isEmpty() || !task.equals(facts.optString("task")) || turn <= facts.optLong("turn", -1)
                        || count < 0) return;
                put(facts, "turn", turn);
                put(facts, "live", add(facts.optLong("live"), count));
            }
            case "task_completed", "task_failed", "task_interrupted" -> finish(facts, event);
            case "message_completed" -> calls(facts, event.optJSONObject("message"));
            case "tool_started", "tool_completed" -> call(facts, event.optString("call_id"));
            case "session_rewound" -> {
                reset(agent);
                put(facts(agent), "partial", true);
            }
            default -> { }
        }
    }

    static long time(Object value) {
        if (!(value instanceof Number timestamp)) return -1;
        double ms = timestamp.doubleValue();
        return ms >= 0 && ms < 253_402_300_800_000L ? timestamp.longValue() : -1;
    }

    static void display(JSONObject source, JSONObject target) {
        JSONObject facts = source.optJSONObject(KEY);
        if (facts == null) return;
        long finished = facts.optLong("finished", -1), live = facts.optLong("live", -1);
        if (finished >= 0 || live >= 0) put(target, "tokens", add(Math.max(0, finished), Math.max(0, live)));
        if (facts.optBoolean("hasSteps")) put(target, "steps", facts.optJSONObject("calls").length());
        if (facts.optBoolean("partial")) put(target, "usage_partial", true);
    }

    private static void finish(JSONObject facts, JSONObject item) {
        String task = item.optString("task_id");
        boolean active = !task.isEmpty() && task.equals(facts.optString("task"));
        if (remember(facts, "done", task)) {
            long count = totals(item.optJSONObject("usage"));
            if (count < 0 && active) {
                count = facts.optLong("live", -1);
                if (count >= 0) put(facts, "partial", true);
            }
            if (count >= 0) put(facts, "finished", add(facts.optLong("finished"), count));
        }
        if (active) {
            facts.remove("task");
            facts.remove("live");
            facts.remove("turn");
        }
    }

    private static void calls(JSONObject facts, JSONObject message) {
        if (message == null || !"assistant".equals(message.optString("role"))) return;
        JSONArray content = message.optJSONArray("content");
        if (content == null) return;
        if (content.length() > MAX_IDS) put(facts, "partial", true);
        for (int i = 0; i < Math.min(content.length(), MAX_IDS); i++) {
            JSONObject block = content.optJSONObject(i);
            if (block != null && block.optString("type").equals("tool_call")) call(facts, block.optString("id"));
        }
    }

    private static void call(JSONObject facts, String id) {
        remember(facts, "calls", id);
        put(facts, "hasSteps", true);
    }

    private static boolean remember(JSONObject facts, String key, String id) {
        JSONObject seen = facts.optJSONObject(key);
        if (id.isEmpty() || id.length() > 160 || seen.has(id)) return false;
        if (seen.length() >= MAX_IDS) {
            put(facts, "partial", true);
            return false;
        }
        put(seen, id, true);
        return true;
    }

    private static long totals(JSONObject usage) {
        JSONObject models = usage == null ? null : usage.optJSONObject("per_model");
        if (models == null || models.length() > MAX_IDS) return -1;
        long sum = -1;
        for (var keys = models.keys(); keys.hasNext(); ) {
            long value = tokens(models.optJSONObject(keys.next()));
            if (value >= 0) sum = add(Math.max(0, sum), value);
        }
        return sum;
    }

    private static long tokens(JSONObject usage) {
        if (usage == null) return -1;
        long sum = -1;
        for (String key : TOKEN_FIELDS) {
            long value = number(usage.opt(key), -1);
            if (value >= 0) sum = add(Math.max(0, sum), value);
        }
        return sum;
    }

    private static long number(Object value, long fallback) {
        if (!(value instanceof Integer || value instanceof Long)) return fallback;
        long raw = ((Number) value).longValue();
        return raw >= 0 ? raw : fallback;
    }

    private static long add(long a, long b) { return Long.MAX_VALUE - a < b ? Long.MAX_VALUE : a + b; }

    private static JSONObject facts(JSONObject agent) {
        JSONObject existing = agent.optJSONObject(KEY);
        if (existing != null) return existing;
        JSONObject dictionary = new JSONObject();
        put(dictionary, "calls", new JSONObject());
        put(dictionary, "done", new JSONObject());
        put(agent, KEY, dictionary);
        return dictionary;
    }

    private static void put(JSONObject object, String key, Object value) {
        try { object.put(key, value); }
        catch (JSONException e) { throw new IllegalArgumentException(e); }
    }
}
