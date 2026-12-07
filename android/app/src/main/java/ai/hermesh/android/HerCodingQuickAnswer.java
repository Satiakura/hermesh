package ai.hermesh.android;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Projects a one-tap offer from the current synchronized coding session only. */
final class HerCodingQuickAnswer {
    private static final String ABILITY = "session_quick_coding_answer";
    private static final int MAX_OPTIONS = 8;
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final Pattern HIDDEN = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]");

    record Offer(String machine, String session, String run, String request, String item,
                 String question, List<String> labels) {}

    private HerCodingQuickAnswer() {}

    static Offer from(JSONObject machine, JSONObject session) {
        return from(machine, session, Instant.now());
    }

    static Offer from(JSONObject machine, JSONObject session, Instant now) {
        if (machine == null || session == null || !Boolean.TRUE.equals(machine.opt("online"))
                || !absentOrFalse(machine, "syncing") || !string(machine, "unreachable").isEmpty()
                || !absentOrFalse(session, "offlineQueued")
                || !"SESSION_STATUS_WAITING_INPUT".equals(session.opt("status"))) return null;
        JSONObject status = machine.optJSONObject("status");
        if (status == null || !absentOrFalse(status, "paused") || !advertised(status.optJSONArray("abilities"))) return null;

        String machineId = string(machine, "machineId"), sessionId = string(session, "sessionId");
        String run = string(session, "activeRunId"), request = string(session, "pendingRequestId");
        String agent = string(session, "agent");
        if (!machineId.equals(string(session, "machineId")) || SessionInfoPage.Ref.parse(machineId + "/" + sessionId) == null
                || !ID.matcher(run).matches() || !ID.matcher(request).matches() || agent.isEmpty()
                || "her".equalsIgnoreCase(agent)
                || "her".equalsIgnoreCase(string(session.optJSONObject("modelSelection"), "instanceId"))) return null;

        JSONObject progress = session.optJSONObject("progress");
        JSONObject pending = progress == null ? null : progress.optJSONObject("pendingQuestion");
        if (pending == null || !request.equals(pending.opt("questionId")) || !Boolean.TRUE.equals(pending.opt("localAnswerAvailable"))
                || !Boolean.TRUE.equals(pending.opt("scopedQuickAnswerAvailable"))
                || !unexpired(pending, now)) return null;
        JSONArray items = pending.optJSONArray("items");
        if (items == null || items.length() == 0) return null;

        JSONObject choice = null;
        Set<String> itemIds = new HashSet<>();
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) return null;
            String itemId = string(item, "id");
            if (!validChoice(itemId, 128) || !itemIds.add(itemId)) return null;
            Object optional = item.opt("optional");
            if (optional != null && !(optional instanceof Boolean)) return null;
            if (items.length() != 1 && Boolean.TRUE.equals(optional)) continue;
            if (choice != null) return null;
            choice = item;
        }
        if (choice == null || !absentOrFalse(choice, "secret") || !absentOrFalse(choice, "multiSelect")) return null;
        JSONArray options = choice.optJSONArray("options");
        if (options == null || options.length() == 0 || options.length() > MAX_OPTIONS) return null;
        List<String> labels = new ArrayList<>(options.length());
        Set<String> unique = new HashSet<>();
        for (int i = 0; i < options.length(); i++) {
            String label = string(options.optJSONObject(i), "label");
            if (!validChoice(label, 512) || !unique.add(label)) return null;
            labels.add(label);
        }
        String question = displayText(string(choice, "text"));
        if (question.isEmpty()) question = displayText(string(choice, "header"));
        return new Offer(machineId, sessionId, run, request, string(choice, "id"), question, List.copyOf(labels));
    }

    private static boolean advertised(JSONArray abilities) {
        for (int i = 0; abilities != null && i < abilities.length(); i++) {
            if (ABILITY.equals(abilities.opt(i))) return true;
        }
        return false;
    }

    private static boolean unexpired(JSONObject pending, Instant now) {
        if (!pending.has("expiresAt")) return true;
        try { return Instant.parse(string(pending, "expiresAt")).isAfter(now); }
        catch (DateTimeParseException e) { return false; }
    }

    private static boolean validChoice(String value, int bytes) {
        return value.length() <= bytes && !HIDDEN.matcher(value).find()
                && value.codePoints().noneMatch(c -> c >= 0xd800 && c <= 0xdfff)
                && value.codePoints().anyMatch(c -> !Character.isWhitespace(c) && !Character.isSpaceChar(c))
                && value.getBytes(StandardCharsets.UTF_8).length <= bytes;
    }

    private static String displayText(String raw) {
        String text = HIDDEN.matcher(raw).replaceAll(" ").trim();
        int count = text.codePointCount(0, text.length());
        return count <= 320 ? text : text.substring(0, text.offsetByCodePoints(0, 320)) + "…";
    }

    private static boolean absentOrFalse(JSONObject value, String key) {
        return !value.has(key) || Boolean.FALSE.equals(value.opt(key));
    }

    private static String string(JSONObject value, String key) {
        return value != null && value.opt(key) instanceof String text ? text : "";
    }
}
