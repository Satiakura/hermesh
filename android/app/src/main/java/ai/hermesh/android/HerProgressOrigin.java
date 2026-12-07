package ai.hermesh.android;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** A read-only explanation of which visible input accompanied a native spawn. */
final class HerProgressOrigin {
    enum Kind { OWNER, ROUTINE }
    record Origin(Kind kind, String messageId, String text, String routine, String run, long at) {
        JSONObject json() {
            return HerService.fields("kind", kind == Kind.OWNER ? "owner" : "routine", "message_id", messageId,
                    "text", text, "routine", routine, "run", run, "at", at);
        }
    }

    private static final int MAX_ROWS = 2_048, MAX_BLOCKS = 128, OWNER_TEXT = 1_000, ROUTINE_TEXT = 120;
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_.:-]{1,128}");
    private static final Pattern TASK = Pattern.compile("t[1-9][0-9]{0,9}");
    private static final Set<String> END = Set.of("completed", "failed", "interrupted");

    private static final class Interval {
        final boolean anchored;
        final String task, trigger, preceding;
        String terminal = "";
        Origin origin;
        boolean blocked, sawAssistant, closed;

        Interval(boolean anchored, String task, String trigger, String preceding) {
            this.anchored = anchored;
            this.task = task;
            this.trigger = trigger;
            this.preceding = preceding;
        }
    }

    private record Spawn(Interval interval, String assistantId, int at) {}
    private record Result(Interval interval, String agent, int at) {}

    private HerProgressOrigin() {}

    static boolean validId(String value) { return ID.matcher(value).matches(); }

    /** Only an admitted native conversation's raw snapshot can supply these inputs. */
    static Map<String, Origin> derive(JSONObject snapshot, String exactNativeSession) {
        JSONArray agents = agents(snapshot, exactNativeSession);
        JSONObject transcript = object(snapshot, "transcript");
        JSONArray items = transcript == null ? null : transcript.optJSONArray("items");
        if (agents == null || items == null || !hasCall(agents)) return Map.of();

        Map<String, Spawn> calls = new HashMap<>();
        Map<String, Result> results = new HashMap<>();
        Set<String> callIds = new HashSet<>(), resultIds = new HashSet<>(), ambiguousCalls = new HashSet<>();
        Set<String> messages = new HashSet<>(), ambiguousMessages = new HashSet<>();
        Set<String> tasks = new HashSet<>(), repeatedTasks = new HashSet<>();
        int start = Math.max(0, items.length() - MAX_ROWS);
        Object before = transcript.opt("before");
        Interval current = new Interval(start == 0 && !transcript.optBoolean("origin_history_gap") &&
                (before == null || before == JSONObject.NULL), "", "", "");
        for (int i = start; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) { current.blocked = true; continue; }
            switch (item.optString("type")) {
                case "task_start" -> {
                    String id = id(item.opt("task_id")), trigger = item.optString("trigger");
                    boolean valid = TASK.matcher(id).matches() && ("user".equals(trigger) || "mail".equals(trigger));
                    if (!id.isEmpty() && !tasks.add(id)) repeatedTasks.add(id);
                    current = new Interval(valid, id, trigger, "");
                }
                case "task_end" -> {
                    String id = id(item.opt("task_id"));
                    boolean valid = TASK.matcher(id).matches() && END.contains(item.optString("outcome"));
                    if (!valid || !current.task.isEmpty() && !id.equals(current.task)) current.blocked = true;
                    if (valid && !id.equals(current.task) && !tasks.add(id)) repeatedTasks.add(id);
                    // A historical interval whose start was implicit is named by its terminal task.
                    if (valid) current.terminal = id;
                    current.closed = valid;
                    current = new Interval(valid, "", "", id);
                }
                case "message" -> {
                    JSONObject message = item.optJSONObject("message");
                    String id = id(item.opt("message_id"));
                    if (id.isEmpty()) current.blocked = true;
                    else if (!messages.add(id)) ambiguousMessages.add(id);
                    String role = message == null ? "" : message.optString("role");
                    if ("user".equals(role)) {
                        Origin input = input(item, message, id);
                        if (current.origin != null || current.sawAssistant || input == null ||
                                "user".equals(current.trigger) && input.kind != Kind.OWNER ||
                                "mail".equals(current.trigger) && input.kind != Kind.ROUTINE) current.blocked = true;
                        else current.origin = input;
                    } else if ("assistant".equals(role) && item.isNull("mail")) {
                        current.sawAssistant = true;
                        JSONArray content = message.optJSONArray("content");
                        if (content == null || content.length() > MAX_BLOCKS) { current.blocked = true; continue; }
                        for (int j = 0; j < content.length(); j++) {
                            JSONObject block = content.optJSONObject(j);
                            if (block == null) { current.blocked = true; continue; }
                            if (!"tool_call".equals(block.opt("type"))) continue;
                            String call = id(block.opt("id"));
                            if (call.isEmpty()) { current.blocked = true; continue; }
                            if (!callIds.add(call)) ambiguousCalls.add(call);
                            if ("spawn_agent".equals(block.opt("name")) && block.isNull("arguments_error")) {
                                calls.put(call, new Spawn(current, id, i));
                            }
                        }
                    } else current.blocked = true;
                }
                case "tool_result" -> {
                    String call = id(item.opt("call_id"));
                    if (call.isEmpty()) { current.blocked = true; continue; }
                    if (!resultIds.add(call)) ambiguousCalls.add(call);
                    JSONObject result = item.optJSONObject("result");
                    JSONObject details = object(result, "details");
                    if (result != null && details != null && call.equals(result.opt("call_id")) &&
                            "spawn_agent".equals(result.opt("tool_name")) && Boolean.FALSE.equals(result.opt("is_error"))) {
                        String agent = id(details.opt("agent_id"));
                        if (!agent.isEmpty()) results.put(call, new Result(current, agent, i));
                    }
                }
                default -> current.blocked = true; // unresolved card/wake/unknown row or a rewind gap
            }
        }

        JSONObject active = object(snapshot, "active_task");
        String activeTask = active == null ? "" : id(active.opt("task_id"));
        Set<String> repeatedAgents = duplicates(agents, "agent_id");
        ambiguousCalls.addAll(duplicates(agents, "call_id"));
        Map<String, Origin> verified = new HashMap<>();
        for (int i = 0; i < agents.length(); i++) {
            JSONObject agent = agents.optJSONObject(i);
            if (agent == null) continue;
            String agentId = id(agent.opt("agent_id")), callId = id(agent.opt("call_id"));
            Spawn spawn = calls.get(callId);
            Result result = results.get(callId);
            if (!HerAgentRecords.validAgent(agentId) || agentId.equals(exactNativeSession) || repeatedAgents.contains(agentId) ||
                    ambiguousCalls.contains(callId) || spawn == null || result == null || !agentId.equals(result.agent) ||
                    spawn.interval != result.interval || spawn.at >= result.at) continue;
            Interval interval = spawn.interval;
            Origin source = interval.origin;
            String task = interval.task.isEmpty() ? interval.terminal : interval.task;
            if (interval.anchored && !interval.blocked && source != null && !task.isEmpty() && !repeatedTasks.contains(task) &&
                    !repeatedTasks.contains(interval.preceding) &&
                    (interval.closed || interval == current && task.equals(activeTask)) &&
                    !ambiguousMessages.contains(source.messageId) && !ambiguousMessages.contains(spawn.assistantId)) {
                verified.put(agentId, source);
            }
        }
        return Map.copyOf(verified);
    }

    static Origin resolve(JSONObject displayedSnapshot, String exactNativeSession, String agentId) {
        return resolveAll(displayedSnapshot, exactNativeSession).get(agentId);
    }

    static Map<String, Origin> resolveAll(JSONObject displayedSnapshot, String exactNativeSession) {
        JSONArray rows = agents(displayedSnapshot, exactNativeSession);
        if (rows == null) return Map.of();
        Set<String> duplicateAgents = duplicates(rows, "agent_id"), duplicateCalls = duplicates(rows, "call_id");
        Map<String, Origin> out = new HashMap<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i), data = object(row, "source");
            if (data == null) continue;
            String agent = id(row.opt("agent_id")), call = id(row.opt("call_id")), message = id(data.opt("message_id"));
            if (!HerAgentRecords.validAgent(agent) || agent.equals(exactNativeSession) || call.isEmpty() || message.isEmpty() ||
                    duplicateAgents.contains(agent) || duplicateCalls.contains(call)) continue;
            Kind kind = switch (data.optString("kind")) {
                case "owner" -> Kind.OWNER;
                case "routine" -> Kind.ROUTINE;
                default -> null;
            };
            if (kind == null || !(data.opt("text") instanceof String text) ||
                    !text.equals(plain(text, kind == Kind.OWNER ? OWNER_TEXT : ROUTINE_TEXT, kind == Kind.OWNER))) continue;
            String routine = id(data.opt("routine")), run = id(data.opt("run"));
            if (kind == Kind.OWNER || routine.isEmpty() || run.isEmpty()) routine = run = "";
            out.put(agent, new Origin(kind, message, text, routine, run, timestamp(data.opt("at"))));
        }
        return Map.copyOf(out);
    }

    private static JSONArray agents(JSONObject snapshot, String exactNativeSession) {
        JSONObject session = object(snapshot, "session");
        if (session == null || !validId(exactNativeSession) || !exactNativeSession.equals(session.opt("session_id"))) return null;
        JSONArray rows = snapshot.optJSONArray("agents");
        return rows != null && rows.length() <= MAX_ROWS ? rows : null;
    }

    private static boolean hasCall(JSONArray agents) {
        for (int i = 0; i < agents.length(); i++) {
            JSONObject row = agents.optJSONObject(i);
            if (row != null && !id(row.opt("call_id")).isEmpty()) return true;
        }
        return false;
    }

    private static Set<String> duplicates(JSONArray rows, String field) {
        Set<String> seen = new HashSet<>(), repeated = new HashSet<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            String key = row == null ? "" : id(row.opt(field));
            if (!key.isEmpty() && !seen.add(key)) repeated.add(key);
        }
        return repeated;
    }

    private static Origin input(JSONObject item, JSONObject message, String messageId) {
        if (messageId.isEmpty()) return null;
        long at = timestamp(message.opt("ts"));
        if (!item.isNull("mail")) {
            JSONObject mail = item.optJSONObject("mail"), from = object(mail, "from");
            if (from == null || !"routine".equals(mail.opt("kind")) || id(mail.opt("id")).isEmpty()) return null;
            String routine = id(mail.opt("routine_id")), run = id(from.opt("id"));
            if (routine.isEmpty() || run.isEmpty()) routine = run = "";
            return new Origin(Kind.ROUTINE, messageId, plain(from.opt("name"), ROUTINE_TEXT, false), routine, run, at);
        }
        JSONArray blocks = message.optJSONArray("content");
        if (blocks == null || blocks.length() > MAX_BLOCKS) return null;
        StringBuilder words = new StringBuilder();
        boolean image = false;
        for (int i = 0; i < blocks.length() && words.length() < OWNER_TEXT; i++) {
            JSONObject block = blocks.optJSONObject(i);
            if (block == null) continue;
            if ("image".equals(block.opt("type")) && block.opt("mime_type") instanceof String mime &&
                    mime.matches("image/[A-Za-z0-9.+-]{1,32}") && block.opt("data") instanceof String data && !data.isEmpty()) {
                image = true;
            }
            if (!"text".equals(block.opt("type")) || !(block.opt("text") instanceof String text)) continue;
            String lead = text.trim();
            if (lead.startsWith("<resource ") || lead.startsWith("<agent_message") || lead.startsWith("<routine_report")
                    || lead.startsWith("<sent_to_user") || lead.startsWith("<task>") || lead.startsWith("Attached files")) continue;
            int files = text.indexOf("\n\nAttached files:");
            if (files >= 0) text = text.substring(0, files);
            text = plain(text, OWNER_TEXT - words.length() - (words.length() == 0 ? 0 : 1), true);
            if (text.isEmpty()) continue;
            if (words.length() != 0) words.append('\n');
            words.append(text);
        }
        return words.length() == 0 && !image ? null : new Origin(Kind.OWNER, messageId, words.toString(), "", "", at);
    }

    private static long timestamp(Object value) {
        return value instanceof Number ? Math.max(0, HerAgentUsage.time(value)) : 0;
    }

    private static String plain(Object value, int max, boolean multiline) {
        if (!(value instanceof String source) || max <= 0) return "";
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < source.length() && i < 4 * max; ) {
            int point = source.codePointAt(i), type = Character.getType(point);
            i += Character.charCount(point);
            if (type == Character.FORMAT || type == Character.SURROGATE) continue;
            if (Character.isISOControl(point) || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR) {
                if (multiline && point == '\n') out.append('\n');
                else if (point == '\t' || !multiline && (point == '\r' || point == '\n')) out.append(' ');
                else continue;
            } else {
                if (out.length() + Character.charCount(point) > max) break;
                out.appendCodePoint(point);
            }
            if (out.length() >= max) break;
        }
        return HerReplyDraft.clean(out.toString());
    }

    private static JSONObject object(JSONObject row, String field) { return row == null ? null : row.optJSONObject(field); }
    private static String id(Object value) { return value instanceof String id && validId(id) ? id : ""; }
}
