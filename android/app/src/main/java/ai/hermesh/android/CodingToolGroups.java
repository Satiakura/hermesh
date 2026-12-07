package ai.hermesh.android;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Projects one visible coding timeline into consecutive, same-turn tool groups. */
final class CodingToolGroups {
    record Key(String session, String run, String item, long seq, int fallbackIndex) {}
    enum Verb { READ, SEARCH, EDIT, SHELL, NETWORK, MCP, OTHER }
    record Bucket(Verb verb, int count) {}
    record Summary(List<Bucket> buckets, boolean running) {}
    record Row(Key key, List<JSONObject> items, List<Key> itemKeys, Summary summary) {
        boolean grouped() { return items.size() > 1; }
    }

    private enum Kind { TOOL, COMMAND, FILE, OTHER }
    private record Identity(String run, String item) {}
    private static final Summary NO_STEPS = new Summary(List.of(), false);
    private static final Pattern SEQUENCE = Pattern.compile("[1-9][0-9]{0,19}");
    private static final List<String> TOOL_PREFIXES = List.of("run ", "call ", "tool: ", "tool ");
    private static final Set<String> SEMANTIC_TOOLS = Set.of("ask_question", "askuserquestion", "request_user_input",
            "exitplanmode", "exit_plan_mode", "update_focus", "update_steps", "todowrite", "todo_write", "update_plan",
            "todoread", "taskcreate", "taskupdate", "tasklist", "taskget");

    static List<Row> rows(JSONArray items, String session) {
        if (items == null || items.length() == 0) return List.of();
        Set<Identity> identities = new HashSet<>(), repeated = new HashSet<>();
        Set<Long> sequences = new HashSet<>(), repeatedSeqs = new HashSet<>();
        Key[] inputKeys = new Key[items.length()];
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            Key key = item == null ? null : key(item, session);
            if (key != null) {
                inputKeys[i] = key;
                Identity identity = new Identity(key.run(), key.item());
                if (!identities.add(identity)) repeated.add(identity);
                if (!sequences.add(key.seq())) repeatedSeqs.add(key.seq());
            }
        }
        List<Row> result = new ArrayList<>();
        Fold fold = new Fold();
        Key previous = null;
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) {
                fold.finish(result);
                previous = null;
                continue;
            }
            Key key = inputKeys[i];
            Kind kind = kind(item);
            boolean identified = key != null && !repeated.contains(new Identity(key.run(), key.item()))
                    && !repeatedSeqs.contains(key.seq());
            if (!identified) key = new Key(session, "", "", 0, i);
            if (!identified || !foldable(item, kind)) {
                fold.finish(result);
                result.add(new Row(key, List.of(item), List.of(key), NO_STEPS));
                previous = null;
                continue;
            }
            if (previous == null || !key.run().equals(previous.run())
                    || Long.compareUnsigned(previous.seq(), key.seq()) >= 0) fold.finish(result);
            fold.add(key, item, kind);
            previous = key;
        }
        fold.finish(result);
        return List.copyOf(result);
    }

    private static Key key(JSONObject item, String session) {
        if (session == null || session.isEmpty() || !session.equals(item.opt("sessionId"))
                || !(item.opt("runId") instanceof String run) || run.trim().isEmpty()
                || !(item.opt("itemId") instanceof String id) || id.trim().isEmpty()) return null;
        Object raw = item.opt("seq");
        if (!(raw instanceof String || raw instanceof Integer || raw instanceof Long)) return null;
        String digits = raw.toString();
        if (!SEQUENCE.matcher(digits).matches()) return null;
        try {
            return new Key(session, run, id, Long.parseUnsignedLong(digits), -1);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static Kind kind(JSONObject item) {
        return switch (item.optString("kind")) {
            case "TURN_ITEM_KIND_TOOL_CALL", "TOOL_CALL" -> Kind.TOOL;
            case "TURN_ITEM_KIND_COMMAND_EXECUTION", "COMMAND_EXECUTION" -> Kind.COMMAND;
            case "TURN_ITEM_KIND_FILE_CHANGE", "FILE_CHANGE" -> Kind.FILE;
            default -> Kind.OTHER;
        };
    }

    private static boolean foldable(JSONObject item, Kind kind) {
        if (kind == Kind.OTHER || !item.isNull("failure") || !item.optString("requestId").isEmpty()
                || item.optLong("exitCode") != 0) return false;
        String status = item.optString("status");
        if (!status.isEmpty() && !"completed".equals(status) && !"running".equals(status)) return false;
        if (kind != Kind.TOOL) return true;
        // The iPhone treats progress/question adapters separately. Keep the
        // Android rows visible as barriers instead of folding their semantics away.
        String name = item.optString("toolName").trim().toLowerCase(Locale.ROOT);
        for (String prefix : TOOL_PREFIXES) {
            if (name.startsWith(prefix)) {
                name = name.substring(prefix.length()).trim();
                break;
            }
        }
        int namespaced = name.lastIndexOf("__");
        if (namespaced >= 0) name = name.substring(namespaced + 2);
        else name = name.substring(Math.max(name.lastIndexOf('/'), name.lastIndexOf('.')) + 1);
        if (SEMANTIC_TOOLS.contains(name)) return false;
        if (name.startsWith("mcp_")) {
            for (String tool : SEMANTIC_TOOLS) if (name.endsWith("_" + tool)) return false;
        }
        return true;
    }

    private static Verb verb(JSONObject item, Kind kind) {
        if (kind == Kind.FILE) return Verb.EDIT;
        if (kind == Kind.COMMAND) return Verb.SHELL;
        String name = item.optString("toolName");
        if (name.startsWith("mcp__")) return Verb.MCP;
        return switch (name) {
            case "Read", "NotebookRead", "read_file", "view" -> Verb.READ;
            case "Grep", "Glob", "LS", "search" -> Verb.SEARCH;
            case "Edit", "MultiEdit", "Write", "NotebookEdit", "apply_patch" -> Verb.EDIT;
            case "Bash", "BashOutput", "KillShell", "shell" -> Verb.SHELL;
            case "WebFetch", "WebSearch" -> Verb.NETWORK;
            default -> Verb.OTHER;
        };
    }

    private static final class Fold {
        final List<JSONObject> items = new ArrayList<>();
        final List<Key> keys = new ArrayList<>();
        final Map<Verb, Integer> counts = new LinkedHashMap<>();
        boolean running;

        void add(Key key, JSONObject item, Kind kind) {
            keys.add(key);
            items.add(item);
            counts.merge(verb(item, kind), 1, Integer::sum);
            running |= kind != Kind.FILE && ("running".equals(item.opt("status")) || item.optBoolean("streaming"));
        }

        void finish(List<Row> out) {
            if (keys.isEmpty()) return;
            List<Bucket> buckets = new ArrayList<>();
            counts.forEach((verb, count) -> buckets.add(new Bucket(verb, count)));
            out.add(new Row(keys.get(0), List.copyOf(items), List.copyOf(keys), new Summary(List.copyOf(buckets), running)));
            items.clear();
            keys.clear();
            counts.clear();
            running = false;
        }
    }

    private CodingToolGroups() {}
}
