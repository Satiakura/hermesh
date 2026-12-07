package ai.hermesh.android;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.util.Map;

final class CodingSessionCases {
    static void verify(Context context) {
        SharedPreferences prefs = context.getSharedPreferences("coding_draft_fixture", Context.MODE_PRIVATE);
        prefs.edit().clear().commit();
        try {
            CodingDrafts drafts = new CodingDrafts(prefs);
            drafts.put("owner-a", "same-session", "  first task\nnext line");
            drafts.put("owner-b", "same-session", "another workspace");
            drafts.put("owner-a", "", "draft for New Session");
            drafts.clearSent("owner-a", "same-session", "an older submitted value");
            drafts.flush();
            CodingDrafts restarted = new CodingDrafts(prefs);
            require("  first task\nnext line".equals(restarted.get("owner-a", "same-session"))
                    && "another workspace".equals(restarted.get("owner-b", "same-session"))
                    && "draft for New Session".equals(restarted.get("owner-a", "")),
                    "Coding drafts did not persist in separate workspace/session scopes.");
            restarted.clearSent("owner-a", "same-session", "  first task\nnext line");
            restarted.put("owner-b", "same-session", " \n\t");
            restarted.flush();
            CodingDrafts cleared = new CodingDrafts(prefs);
            require(cleared.get("owner-a", "same-session").isEmpty()
                    && cleared.get("owner-b", "same-session").isEmpty()
                    && "draft for New Session".equals(cleared.get("owner-a", "")),
                    "Successful send or blank draft cleared the wrong target.");
        } finally {
            prefs.edit().clear().commit();
        }

        JSONObject session = new JSONObject(Map.of("sessionId", "session-a", "machineId", "machine-a"));
        JSONObject archive = HermeshClient.archiveRequest(session, true);
        JSONObject undo = HermeshClient.archiveRequest(session, false);
        require(archive.optBoolean("hasArchived") && archive.optBoolean("archived")
                && archive.optInt("archiveGraceSeconds") == 6
                && "session-a".equals(archive.optString("sessionId"))
                && "machine-a".equals(archive.optString("machineId"))
                && undo.optBoolean("hasArchived") && !undo.optBoolean("archived")
                && undo.optInt("archiveGraceSeconds") == 0
                && !archive.optString("commandId").equals(undo.optString("commandId")),
                "Archive and its undo do not target one session with a cleanup grace window.");
        require(SessionFiles.lineStart("first\nsecond\nthird", 2) == 6
                && SessionFiles.lineStart("first\nsecond\nthird", 6) == -1,
                "A line anchor does not resolve within the actual text.");

        JSONObject formal = new JSONObject(Map.of("machineId", "machine-a", "sessionId", "formal-session"));
        require(HermeshClient.replacement("provisional-session", "machine-a", formal)
                        && !HermeshClient.replacement("provisional-session", "machine-b", formal)
                        && !HermeshClient.replacement("provisional-session", "", formal)
                        && !HermeshClient.replacement("formal-session", "machine-a", formal),
                "A queued session may adopt a distinct formal session ID only on the same machine.");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
