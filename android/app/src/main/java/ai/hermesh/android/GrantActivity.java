package ai.hermesh.android;

import org.json.JSONObject;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Owner-visible activity from the existing workspace snapshot. No additional reads or writes. */
final class GrantActivity {
    record Session(String title, String machine, String project, Instant updated) {}
    record Summary(Instant lastOnline, Instant lastUsed, int today, int total, List<Session> recent) {}

    static Summary summarize(JSONObject grant, List<JSONObject> sessions, Instant now, ZoneId zone) {
        String client = grant.optString("clientId");
        Instant seen = timestamp(grant.optString("lastSeen"));
        Instant lastUsed = seen;
        LocalDate today = now.atZone(zone).toLocalDate();
        List<Session> owned = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        int updatedToday = 0;
        for (JSONObject session : sessions) {
            String id = session.optString("sessionId");
            String machine = session.optString("machineId");
            if (id.isEmpty() || machine.isEmpty() || !belongsTo(client, session) || !visited.add(id)) continue;
            Instant created = timestamp(session.optString("createdAt"));
            Instant updated = timestamp(session.optString("updatedAt"));
            if (updated == null) updated = created;
            if (updated != null && today.equals(updated.atZone(zone).toLocalDate())) updatedToday++;
            if (created != null && (lastUsed == null || created.isAfter(lastUsed))) lastUsed = created;
            owned.add(new Session(session.optString("title"), machine, session.optString("projectId"), updated));
        }
        owned.sort(Comparator.comparing(Session::updated, Comparator.nullsLast(Comparator.reverseOrder())));
        return new Summary(seen, lastUsed, updatedToday, owned.size(),
                List.copyOf(owned.subList(0, Math.min(5, owned.size()))));
    }

    private static boolean belongsTo(String client, JSONObject session) {
        if (!client.matches("c_[a-z2-7]{24}") || !client.equals(session.optString("createdBy"))
                || session.optString("agent").equals("her")) return false;
        JSONObject model = session.optJSONObject("modelSelection");
        if (model != null && model.optString("instanceId").equals("her")) return false;
        JSONObject actor = session.optJSONObject("actor");
        if (actor == null) return true; // older summaries still carry the authenticated creator ID
        String kind = actor.optString("kind");
        String id = actor.optString("id");
        return (kind.isEmpty() || kind.equals("ACTOR_KIND_UNSPECIFIED") || kind.equals("ACTOR_KIND_EXTERNAL_AGENT"))
                && (id.isEmpty() || id.equals(client));
    }

    private static Instant timestamp(String value) {
        try { return Instant.parse(value); }
        catch (DateTimeParseException ignored) { return null; }
    }
}
