package ai.hermesh.android;

import android.util.JsonReader;
import android.util.JsonToken;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Coding sessions verified by Her's tool receipts or typed mesh news. */
final class HerCodingSessions {
    private static final Pattern CALL_ID = Pattern.compile("[A-Za-z0-9_.:-]{1,256}");
    private static final Set<String> LABELS = Set.of("title", "agent", "machine", "session_id", "machine_id");

    record Card(String sessionId, String machineId, String title, String agent, String machineName) {
        String key() { return "session:" + sessionId; }
    }

    record Projection(Map<String, Card> atCall, Map<String, List<Card>> afterReply) {}

    private record Call(int index, String tool, String target, JSONObject args) {}
    private record Result(int index, JSONObject value) {}
    private record Known(Card card, int confirmedAt, boolean toolResult) {}
    private record Placement(String call, Card card, boolean afterReply) {}
    private record Claim(boolean present, Card card, boolean queued) {}
    private static final Claim ABSENT = new Claim(false, null, false), INVALID = new Claim(true, null, false);

    private HerCodingSessions() {}

    /** One latest card per session. Synchronized rows are from the current trusted workspace. */
    static Projection projectPlacements(JSONArray items, Iterable<JSONObject> synchronizedSessions) {
        if (items == null) return new Projection(Map.of(), Map.of());
        Map<String, Call> calls = new HashMap<>();
        Map<String, Result> results = new HashMap<>();
        Set<String> ambiguousCalls = new HashSet<>();
        for (int i = 0; i < items.length(); i++) {
            JSONObject entry = items.optJSONObject(i);
            if (entry == null) continue;
            if ("tool_result".equals(entry.opt("type"))) {
                String id = string(entry, "call_id");
                if (CALL_ID.matcher(id).matches()
                        && results.putIfAbsent(id, new Result(i, entry.optJSONObject("result"))) != null) {
                    ambiguousCalls.add(id);
                }
            } else if ("message".equals(entry.opt("type"))) {
                JSONObject message = entry.optJSONObject("message");
                if (message == null || !"assistant".equals(message.opt("role"))) continue;
                JSONArray content = message.optJSONArray("content");
                for (int j = 0; content != null && j < content.length(); j++) {
                    JSONObject part = content.optJSONObject(j);
                    if (part == null || !"tool_call".equals(part.opt("type"))) continue;
                    String id = string(part, "id");
                    if (!CALL_ID.matcher(id).matches()) continue;
                    String tool = string(part, "name");
                    JSONObject args = part.optJSONObject("arguments");
                    boolean valid = !part.has("arguments_error") || part.isNull("arguments_error")
                            || "".equals(part.opt("arguments_error"));
                    String target = !valid ? "" : "call_tool".equals(tool) && args != null ? string(args, "name") : tool;
                    if (calls.putIfAbsent(id, new Call(i, tool, target,
                            "call_tool".equals(tool) && args != null ? args.optJSONObject("arguments") : args)) != null) {
                        ambiguousCalls.add(id);
                    }
                }
            }
        }

        Map<String, Known> known = new HashMap<>();
        Map<String, Placement> bySession = new LinkedHashMap<>();
        Set<String> ambiguousSessions = new HashSet<>();
        Set<String> news = new LinkedHashSet<>();
        Map<String, Card> synced = null;
        for (int i = 0; i < items.length(); i++) {
            JSONObject entry = items.optJSONObject(i);
            if (entry == null) continue;
            if ("task_end".equals(entry.opt("type"))) news.clear();
            if (!"message".equals(entry.opt("type"))) continue;
            JSONObject message = entry.optJSONObject("message");
            if (message == null) continue;
            if ("user".equals(message.opt("role"))) {
                JSONObject mail = entry.optJSONObject("mail");
                if (mail == null) news.clear();
                else if (synchronizedSessions != null && "news".equals(mail.opt("kind")) && mail.isNull("routine_id")) {
                    JSONObject from = mail.optJSONObject("from");
                    String id = from == null ? "" : string(from, "id");
                    if (SessionInfoPage.Ref.parse(id) != null && id.indexOf('/') < 0) {
                        if (eligible(known, id, i, false) != null) news.add(id);
                        else if (id.indexOf('_', 2) >= 0) {
                            if (synced == null) synced = newsSources(synchronizedSessions);
                            Card exact = synced.get(id);
                            if (exact != null) {
                                known.putIfAbsent(id, new Known(exact, i, false));
                                news.add(id);
                            }
                        }
                    }
                }
                continue;
            }
            if (!"assistant".equals(message.opt("role"))) continue;
            JSONArray parts = message.optJSONArray("content");
            for (int j = 0; parts != null && j < parts.length(); j++) {
                JSONObject part = parts.optJSONObject(j);
                if (part == null || !"tool_call".equals(part.opt("type"))) continue;
                String id = string(part, "id");
                Call call = calls.get(id);
                Result receipt = results.get(id);
                if (call == null || ambiguousCalls.contains(id) || receipt == null || receipt.index <= call.index
                        || !successful(id, call.tool, receipt.value)) continue;
                if ("send_to_user".equals(call.tool) && "send_to_user".equals(call.target) && shownReply(call.args)) {
                    for (String source : news) {
                        Card prior = eligible(known, source, i, false);
                        if (prior != null) place(bySession, id, prior, true);
                    }
                    continue;
                }
                boolean starts = "session_start".equals(call.target);
                if (!starts && !"session_send".equals(call.target) && !"session_answer".equals(call.target)) continue;
                if (!starts && call.args == null) continue;
                SessionInfoPage.Ref requested = starts ? null : SessionInfoPage.Ref.parse(string(call.args, "session_id"));
                if (!starts && requested == null) continue;
                Claim claim = sessionClaim(receipt.value);
                if (claim.queued && !"session_send".equals(call.target)) continue;
                Card card = claim.present ? claim.card : requested == null ? null : eligible(known, requested.sessionId(), i, true);
                if (card == null || !starts && (!card.sessionId.equals(requested.sessionId())
                        || !requested.machineId().isEmpty() && !card.machineId.equals(requested.machineId()))) continue;
                Known earlier = known.get(card.sessionId);
                if (earlier != null && !earlier.card.machineId.equals(card.machineId)) ambiguousSessions.add(card.sessionId);
                if (starts || earlier == null || !earlier.toolResult) known.put(card.sessionId, new Known(card, receipt.index, true));
                place(bySession, id, !starts && earlier != null ? earlier.card : card, false);
            }
        }
        Map<String, Card> atCall = new HashMap<>();
        Map<String, List<Card>> afterReply = new HashMap<>();
        for (Placement placement : bySession.values()) {
            if (ambiguousSessions.contains(placement.card.sessionId)) continue;
            if (placement.afterReply) afterReply.computeIfAbsent(placement.call, ignored -> new ArrayList<>()).add(placement.card);
            else atCall.put(placement.call, placement.card);
        }
        afterReply.replaceAll((id, cards) -> List.copyOf(cards));
        return new Projection(Map.copyOf(atCall), Map.copyOf(afterReply));
    }

    private static boolean successful(String id, String tool, JSONObject result) {
        return result != null && id.equals(result.opt("call_id")) && tool.equals(result.opt("tool_name"))
                && Boolean.FALSE.equals(result.opt("is_error"));
    }

    private static boolean shownReply(JSONObject args) {
        if (args == null) return false;
        String type = string(args, "type");
        return !string(args, "text").isEmpty() || "attachment".equals(type) || "question".equals(type) || "card".equals(type)
                || args.has("files") || args.has("options");
    }

    private static Card eligible(Map<String, Known> known, String id, int at, boolean needsResult) {
        Known earlier = known.get(id);
        return earlier != null && earlier.confirmedAt < at && (!needsResult || earlier.toolResult) ? earlier.card : null;
    }

    private static void place(Map<String, Placement> bySession, String id, Card card, boolean afterReply) {
        bySession.remove(card.sessionId);
        bySession.put(card.sessionId, new Placement(id, card, afterReply));
    }

    private static Map<String, Card> newsSources(Iterable<JSONObject> sessions) {
        Map<String, Card> sources = new HashMap<>();
        Set<String> duplicates = new HashSet<>();
        for (JSONObject row : sessions) {
            if (row == null) continue;
            String id = string(row, "sessionId"), machine = string(row, "machineId");
            JSONObject model = row.optJSONObject("modelSelection");
            if (!canonical(id, machine) || id.indexOf('_', 2) < 0 || "her".equalsIgnoreCase(string(row, "agent"))
                    || model != null && "her".equals(model.opt("instanceId"))) continue;
            Card card = new Card(id, machine, label(row, "title", 160), label(row, "agent", 64), "");
            if (sources.putIfAbsent(id, card) != null) duplicates.add(id);
        }
        for (String id : duplicates) sources.remove(id);
        return sources;
    }

    private static Claim sessionClaim(JSONObject result) {
        JSONObject details = result.optJSONObject("details");
        if (details != null && details.has("session")) return new Claim(true, card(details.optJSONObject("session")), false);
        if (details == null && !result.isNull("details")) return INVALID;
        JSONArray content = result.optJSONArray("content");
        String text = "";
        for (int i = 0; content != null && i < content.length(); i++) {
            JSONObject block = content.optJSONObject(i);
            if (block != null && "text".equals(block.opt("type")) && string(block, "text").stripLeading().startsWith("{")) {
                if (content.length() != 1) return INVALID;
                text = string(block, "text");
            }
        }
        if (text.isEmpty()) return ABSENT;
        if (text.length() > 65_536) return INVALID;
        // The legacy CLI emits one JSON object, with explicit success, exit code and null error.
        // Android's general JSONObject parser accepts non-JSON extensions, so read this strictly.
        try (JsonReader reader = new JsonReader(new StringReader(text))) {
            reader.beginObject();
            Set<String> keys = new HashSet<>();
            boolean ok = false, exited = false, noError = false;
            Card card = null;
            JSONObject message = null;
            while (reader.hasNext()) {
                String key = reader.nextName();
                if (!keys.add(key)) return INVALID;
                switch (key) {
                    case "ok" -> ok = reader.nextBoolean();
                    case "exit_code" -> {
                        if (reader.peek() != JsonToken.NUMBER || !"0".equals(reader.nextString())) return INVALID;
                        exited = true;
                    }
                    case "error" -> {
                        reader.nextNull();
                        noError = true;
                    }
                    case "session" -> card = card(readCliFields(reader, LABELS));
                    case "message" -> message = readCliFields(reader, Set.of("to", "delivered"));
                    default -> reader.skipValue();
                }
            }
            reader.endObject();
            if (!ok || !exited || !noError || reader.peek() != JsonToken.END_DOCUMENT
                    || keys.contains("session") && card == null) return INVALID;
            SessionInfoPage.Ref to = message == null ? null : SessionInfoPage.Ref.parse(string(message, "to"));
            if (message != null && (to == null || !canonical(to.sessionId(), to.machineId()))) return INVALID;
            if (card != null) {
                return to == null || to.sessionId().equals(card.sessionId) && to.machineId().equals(card.machineId)
                        ? new Claim(true, card, false) : INVALID;
            }
            return to != null && "queued".equals(message.opt("delivered"))
                    ? new Claim(true, new Card(to.sessionId(), to.machineId(), "", "", ""), true) : INVALID;
        } catch (IOException | JSONException | IllegalStateException ignored) {
            return INVALID;
        }
    }

    private static JSONObject readCliFields(JsonReader reader, Set<String> fields) throws IOException, JSONException {
        JSONObject values = new JSONObject();
        reader.beginObject();
        Set<String> keys = new HashSet<>();
        while (reader.hasNext()) {
            String key = reader.nextName();
            if (!keys.add(key)) throw new IOException("Duplicate key");
            if (fields.contains(key)) {
                if (reader.peek() != JsonToken.STRING) throw new IOException("Invalid routing field");
                values.put(key, reader.nextString());
            } else reader.skipValue();
        }
        reader.endObject();
        return values;
    }

    private static Card card(JSONObject value) {
        if (value == null) return null;
        String session = string(value, "session_id"), machine = string(value, "machine_id");
        return canonical(session, machine)
                ? new Card(session, machine, label(value, "title", 160), label(value, "agent", 64), label(value, "machine", 100))
                : null;
    }

    private static boolean canonical(String session, String machine) {
        return session.length() <= 40 && machine.length() == 26 && SessionInfoPage.Ref.parse(machine + "/" + session) != null
                // New session IDs contain this machine's routing tag. Legacy IDs have no tag.
                && (session.indexOf('_', 2) < 0 || session.startsWith("s_" + machine.substring(2, 10) + "_"));
    }

    private static String label(JSONObject value, String key, int limit) {
        String text = string(value, key).replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]+", " ").strip();
        return text.substring(0, text.offsetByCodePoints(0, Math.min(limit, text.codePointCount(0, text.length()))));
    }

    private static String string(JSONObject value, String key) {
        return value.opt(key) instanceof String text ? text : "";
    }
}
