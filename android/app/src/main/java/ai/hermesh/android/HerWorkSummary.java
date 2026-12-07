package ai.hermesh.android;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Read-only projection of the team's work counts from a successful Her tool receipt. */
final class HerWorkSummary {
    private static final Pattern CALL_ID = Pattern.compile("[A-Za-z0-9_.:-]{1,256}");
    private static final long MAX_COUNT = 0xffff_ffffL; // Go workCounts uses uint32.
    private static final int MAX_DAYS = 31;
    private static final int MAX_HOURLY_BUCKETS = 26; // A local day can grow when clocks fall back.
    private static final int VISIBLE_GROUPS = 3;

    record Group(String id, String name, long sessions, long turns) {}
    record Summary(int days, long sessions, long done, long turns, long failedTurns, long tokens,
                   List<Long> buckets, List<Group> agents, List<Group> senders) {}

    private record Call(int index, String tool, boolean workSummary) {}
    private record Result(int index, JSONObject value) {}

    private HerWorkSummary() {}

    /** Keyed by the uniquely matched assistant call where each card belongs. */
    static Map<String, Summary> project(JSONArray items) {
        if (items == null) return Map.of();
        Map<String, Call> calls = new HashMap<>();
        Map<String, Result> results = new HashMap<>();
        Set<String> ambiguous = new HashSet<>();
        for (int i = 0; i < items.length(); i++) {
            JSONObject entry = items.optJSONObject(i);
            if (entry == null) continue;
            if ("tool_result".equals(entry.opt("type"))) {
                String id = string(entry, "call_id");
                if (CALL_ID.matcher(id).matches()
                        && results.putIfAbsent(id, new Result(i, entry.optJSONObject("result"))) != null) ambiguous.add(id);
            } else if ("message".equals(entry.opt("type"))) {
                JSONObject message = entry.optJSONObject("message");
                if (message == null || !"assistant".equals(message.opt("role"))) continue;
                JSONArray parts = message.optJSONArray("content");
                for (int j = 0; parts != null && j < parts.length(); j++) {
                    JSONObject part = parts.optJSONObject(j);
                    if (part == null || !"tool_call".equals(part.opt("type"))) continue;
                    String id = string(part, "id");
                    if (!CALL_ID.matcher(id).matches()) continue;
                    String tool = string(part, "name");
                    JSONObject args = part.optJSONObject("arguments");
                    boolean work = (part.isNull("arguments_error") || "".equals(part.opt("arguments_error")))
                            && ("work_summary".equals(tool) || "call_tool".equals(tool)
                            && args != null && "work_summary".equals(args.opt("name")));
                    if (calls.putIfAbsent(id, new Call(i, tool, work)) != null) ambiguous.add(id);
                }
            }
        }
        Map<String, Summary> projected = new HashMap<>();
        for (Map.Entry<String, Call> entry : calls.entrySet()) {
            String id = entry.getKey();
            Call call = entry.getValue();
            Result receipt = results.get(id);
            if (!call.workSummary || ambiguous.contains(id) || receipt == null || receipt.index <= call.index) continue;
            JSONObject result = receipt.value;
            if (result == null || !id.equals(result.opt("call_id")) || !call.tool.equals(result.opt("tool_name"))
                    || !Boolean.FALSE.equals(result.opt("is_error"))) continue;
            Summary summary = fromDetails(result.optJSONObject("details"));
            if (summary != null) projected.put(id, summary);
        }
        return Map.copyOf(projected);
    }

    static Summary fromDetails(JSONObject details) {
        JSONObject work = details == null ? null : details.optJSONObject("work");
        if (work == null) return null;
        long sessions = uint(work.opt("sessions"), MAX_COUNT);
        long days = work.isNull("days") ? 1 : uint(work.opt("days"), MAX_DAYS);
        long done = count(work, "done"), turns = count(work, "turns"), failed = count(work, "failed_turns");
        long input = total(work, "input_tokens"), output = total(work, "output_tokens");
        if (sessions < 0 || days < 1 || done < 0 || done > sessions || turns < 0 || failed < 0
                || !work.isNull("turns") && failed > turns || input < 0 || output < 0 || input > Long.MAX_VALUE - output) return null;
        return new Summary((int) days, sessions, done, turns, failed, input + output,
                buckets(work.optJSONArray("buckets"), days == 1 ? MAX_HOURLY_BUCKETS : (int) days, sessions),
                groups(work.optJSONArray("by_agent"), "agent", sessions, work.isNull("turns") ? MAX_COUNT : turns),
                groups(work.optJSONArray("by_client"), "client", sessions, work.isNull("turns") ? MAX_COUNT : turns));
    }

    private static List<Long> buckets(JSONArray values, int limit, long sessions) {
        if (values == null || values.length() > limit) return List.of();
        List<Long> buckets = new ArrayList<>();
        for (int i = 0; i < values.length(); i++) {
            long count = uint(values.opt(i), sessions);
            if (count < 0) return List.of();
            buckets.add(count);
        }
        return List.copyOf(buckets);
    }

    private static List<Group> groups(JSONArray values, String key, long sessions, long turns) {
        if (values == null) return List.of();
        List<Group> groups = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        // The CLI already ranks by sessions, then turns. Keep the first three valid unique groups.
        for (int i = 0; i < Math.min(values.length(), 64) && groups.size() < VISIBLE_GROUPS; i++) {
            JSONObject row = values.optJSONObject(i);
            if (row == null) continue;
            String id = string(row, key);
            if (id.isEmpty() || id.length() > 128 || id.codePoints().anyMatch(c -> Character.isISOControl(c)
                    || Character.getType(c) == Character.FORMAT || Character.isSpaceChar(c) || Character.isWhitespace(c))) continue;
            long groupSessions = count(row, "sessions"), groupTurns = count(row, "turns");
            if (groupSessions < 0 || groupSessions > sessions || groupTurns < 0 || groupTurns > turns || !seen.add(id)) continue;
            groups.add(new Group(id, safeName(string(row, "name")), groupSessions, groupTurns));
        }
        return List.copyOf(groups);
    }

    private static long count(JSONObject object, String key) {
        return object.isNull(key) ? 0 : uint(object.opt(key), MAX_COUNT);
    }

    private static long total(JSONObject object, String key) {
        return object.isNull(key) ? 0 : uint(object.opt(key), Long.MAX_VALUE);
    }

    private static long uint(Object raw, long max) {
        if (!(raw instanceof Integer || raw instanceof Long)) return -1;
        long value = ((Number) raw).longValue();
        return value >= 0 && value <= max ? value : -1;
    }

    private static String string(JSONObject object, String key) {
        return object.opt(key) instanceof String text ? text : "";
    }

    private static String safeName(String name) {
        String bounded = name.substring(0, Math.min(name.length(), 1_024))
                .replaceAll("[\\p{Cc}\\p{Cf}\\p{Cs}\\p{Zl}\\p{Zp}]+", " ").strip();
        if (bounded.codePointCount(0, bounded.length()) <= 100) return bounded;
        return bounded.substring(0, bounded.offsetByCodePoints(0, 100));
    }
}
