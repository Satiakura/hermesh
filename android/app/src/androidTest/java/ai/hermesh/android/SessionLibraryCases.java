package ai.hermesh.android;

import static ai.hermesh.android.SessionLibrary.*;

import org.json.JSONObject;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Exercises the same session view and search reducer used by the Android UI. */
final class SessionLibraryCases {
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 4);
    private static final Map<String, String> MACHINES = Map.of("m1", "Office Mac", "m2", "Home PC");

    static void verify() throws Exception {
        JSONObject running = session("running", "RUNNING", "2026-12-04T12:10:00Z")
                .put("progress", new JSONObject().put("turnStartedAt", "2026-12-04T10:00:00Z")
                        .put("lastMessageExcerpt", "Deploy green build"));
        JSONObject waiting = session("waiting", "WAITING_INPUT", "2026-12-03T12:10:00Z")
                .put("title", "Approve green build");
        JSONObject held = session("held", "QUEUED", "2026-12-02T12:10:00Z").put("queueHeld", true);
        JSONObject idle = session("idle", "IDLE", "2026-11-25T12:10:00Z");
        JSONObject pinned = session("pin", "IDLE", "2026-11-28T12:10:00Z").put("pinned", true);
        JSONObject failed = session("failed", "IDLE", "2026-12-04T09:00:00Z")
                .put("agent", "claude")
                .put("progress", new JSONObject().put("lastFailure", new JSONObject().put("kind", "FAILURE_KIND_AGENT_CRASHED")));
        JSONObject interrupted = session("interrupted", "IDLE", "2026-12-04T09:00:00Z")
                .put("progress", new JSONObject().put("lastFailure",
                        new JSONObject().put("kind", "FAILURE_KIND_INTERRUPTED")));
        JSONObject archived = session("archive", "ARCHIVED", "2026-12-04T12:10:00Z").put("pinned", true);
        List<JSONObject> sample = List.of(running, waiting, held, idle, pinned, failed, interrupted, archived);

        Map<String, List<JSONObject>> grouped = sections(sample, "", true, GroupBy.STATUS, SortBy.DEFAULT,
                true, State.ALL, Map.of());
        same(List.of("pinned", "attention", "active", "done", "archived"), new ArrayList<>(grouped.keySet()));
        same(List.of("failed", "waiting", "held"), ids(grouped.get("attention")));
        same(List.of("running"), ids(grouped.get("active")));
        same(List.of("archive"), ids(grouped.get("archived")));
        same(List.of("interrupted", "idle"), ids(grouped.get("done")));

        Map<String, List<JSONObject>> dates = sections(sample, "", false, GroupBy.DATE, SortBy.ACTIVE,
                false, State.ALL, Map.of());
        same(List.of("pinned", "earlier", "week", "yesterday", "today"), new ArrayList<>(dates.keySet()));
        same(List.of("failed", "interrupted", "running"), ids(dates.get("today")));

        Map<String, List<JSONObject>> search = sections(sample, "gReEn buILD ", false,
                GroupBy.MACHINE, SortBy.CREATED, false, State.ALL, Map.of());
        same(List.of("waiting", "running"), ids(search.get("results")));
        same(List.of("running"), ids(sections(sample, "Office Mac", false, GroupBy.STATUS, SortBy.DEFAULT,
                true, State.RUNNING, Map.of(Scope.MACHINE, new Criterion(Scope.MACHINE, "m1", "Office Mac")))
                .get("results")));
        same(List.of("failed"), ids(sections(sample, "", true, GroupBy.STATUS, SortBy.DEFAULT,
                true, State.FAILED, Map.of(Scope.PROVIDER, new Criterion(Scope.PROVIDER, "claude", "Claude")))
                .get("results")));
    }

    private static Map<String, List<JSONObject>> sections(List<JSONObject> input, String q, boolean archived,
            GroupBy group, SortBy sort, boolean newest, State state, Map<Scope, Criterion> filters) {
        return SessionLibrary.sections(input, MACHINES, q, archived, group, sort, newest,
                state, filters, TODAY, ZoneOffset.UTC);
    }

    private static JSONObject session(String id, String state, String updated) throws Exception {
        return new JSONObject().put("sessionId", id).put("status", "SESSION_STATUS_" + state)
                .put("updatedAt", updated).put("createdAt", "2026-11-01T00:00:00Z")
                .put("machineId", "m1").put("projectId", "app").put("agent", "codex");
    }

    private static List<String> ids(List<JSONObject> sessions) {
        if (sessions == null) throw new AssertionError("Missing session section");
        List<String> out = new ArrayList<>();
        for (JSONObject session : sessions) out.add(session.optString("sessionId"));
        return out;
    }

    private static void same(Object expected, Object actual) {
        if (!expected.equals(actual)) throw new AssertionError("Expected " + expected + ", got " + actual);
    }
}
