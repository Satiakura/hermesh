package ai.hermesh.android;

import org.json.JSONObject;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

final class SessionFamilyTests {
    private static final String MAC = "m_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String STUDIO = "m_bbbbbbbbbbbbbbbbbbbbbbbb";

    static void verify() throws Exception {
        JSONObject her = row("s_her", MAC, "her", "IDLE", 1);
        JSONObject running = work("s_run", STUDIO, "RUNNING", 3, her);
        JSONObject paused = work("s_held", MAC, "QUEUED", 4, her).put("queueHeld", true);
        JSONObject settled = work("s_done", MAC, "IDLE", 2, her);
        JSONObject fork = work("s_fork", STUDIO, "RUNNING", 10, her)
                .put("lineage", new JSONObject().put("parentSessionId", "s_her").put("relationship", "fork"));
        JSONObject archived = work("s_archived", STUDIO, "ARCHIVED", 11, her);
        JSONObject orphan = work("s_orphan", STUDIO, "WAITING_INPUT", 12, row("s_missing", MAC, "her", "IDLE", 2));
        JSONObject coding = row("s_coding", MAC, "codex", "IDLE", 10);
        JSONObject other = work("s_other", STUDIO, "PREPARING", 13, coding);
        JSONObject archivedHer = row("s_her_archived", STUDIO, "her", "ARCHIVED", 2);
        JSONObject activeWithoutParent = work("s_live", MAC, "RUNNING", 14, archivedHer);
        JSONObject conflictingHer = row("s_conflicting", MAC, "her", "IDLE", 2)
                .put("modelSelection", new JSONObject().put("instanceId", "codex"));
        JSONObject conflictingWork = work("s_conflict_work", STUDIO, "RUNNING", 15, conflictingHer);
        JSONObject differentHer = row("s_her_nearby", MAC, "her", "IDLE", 2);

        SessionFamily family = SessionFamily.build(List.of(her, running, paused, settled, fork, archived, orphan, coding,
                other, archivedHer, activeWithoutParent, conflictingHer, conflictingWork, differentHer));
        require(family.children(her).equals(List.of(paused, running, settled)) && family.parent(running) == her,
                "same-workspace cross-computer work follows its exact Her parent in newest-first order");
        for (JSONObject standalone : List.of(fork, archived, orphan, other, activeWithoutParent, conflictingWork)) {
            require(family.parent(standalone) == null, "a non-Her, missing, archived or fork link stays standalone");
        }
        require(family.children(differentHer).isEmpty() && family.children(archivedHer).isEmpty()
                && family.children(row("s_her", STUDIO, "her", "IDLE", 2)).isEmpty(),
                "another session or machine cannot claim these rows");
        require(family.summary(her).equals(new SessionFamily.Summary(3, SessionFamily.Phase.ATTENTION, minute(4)))
                && family.mark(her, Set.of("s_done")) == SessionFamily.Mark.WAITING,
                "held work keeps Her under Needs You; detached/archived events do not advance Her's clock");
        require(SessionFamily.build(List.of(her, running)).summary(her).phase() == SessionFamily.Phase.ACTIVE
                && SessionFamily.build(List.of(her, running, settled)).mark(her, Set.of("s_done")) == SessionFamily.Mark.NONE
                && SessionFamily.build(List.of(her, settled)).mark(her, Set.of("s_done")) == SessionFamily.Mark.UNREAD,
                "running takes precedence over unread; a settled child propagates unread");

        JSONObject duplicatedParent = row("s_her", STUDIO, "her", "IDLE", 5);
        JSONObject duplicateChild = row("s_run", MAC, "codex", "RUNNING", 7);
        require(SessionFamily.build(List.of(her, running, duplicatedParent)).parent(running) == null
                && SessionFamily.build(List.of(her, running, duplicateChild)).children(her).isEmpty()
                && SessionFamily.build(List.of(her, running, running)).children(her).isEmpty(),
                "ambiguous IDs never create a family entry");

        checkCollapsedSlice(her);
    }

    private static void checkCollapsedSlice(JSONObject her) throws Exception {
        List<JSONObject> rows = new ArrayList<>(List.of(her));
        List<JSONObject> work = new ArrayList<>();
        for (int i = 1; i <= 8; i++) {
            JSONObject child = work("s_task_" + i, i % 2 == 0 ? MAC : STUDIO, "IDLE", i, her);
            work.add(child);
            rows.add(child);
        }
        JSONObject waiting = work.get(1).put("status", "SESSION_STATUS_WAITING_INPUT");
        JSONObject failed = work.get(2).put("progress",
                new JSONObject().put("lastFailure", new JSONObject().put("kind", "FAILURE_KIND_EXITED")));
        JSONObject background = work.get(3).put("activeBackgroundCount", 1);
        JSONObject interrupted = work.get(4).put("progress",
                new JSONObject().put("lastFailure", new JSONObject().put("kind", "FAILURE_KIND_INTERRUPTED")));
        SessionFamily family = SessionFamily.build(rows);
        require(family.slice(her, false, "s_task_1").visible()
                        .equals(List.of(work.get(7), background, failed, waiting, work.get(0)))
                && family.slice(her, false, "s_task_1").hiddenCount() == 3
                && family.slice(her, true, "").visible().size() == 8,
                "collapsed family reserves waiting, failed, background and selected work, then the newest available slot");
        require(family.mark(her, Set.of("s_task_8")) == SessionFamily.Mark.WAITING
                && SessionFamily.build(List.of(her, failed, interrupted)).mark(her, Set.of()) == SessionFamily.Mark.FAILED
                && SessionFamily.build(List.of(her, interrupted)).summary(her).phase() == SessionFamily.Phase.DONE,
                "waiting outranks failure, and an intentional interruption does not mark the parent as failed");

        for (JSONObject child : work) child.put("status", "SESSION_STATUS_RUNNING");
        require(SessionFamily.build(rows).slice(her, false, "").visible().size() == 8,
                "work in progress is visible even when it exceeds the initial five rows");
    }

    private static JSONObject row(String id, String machine, String agent, String status, int time) throws Exception {
        return new JSONObject().put("sessionId", id).put("machineId", machine).put("agent", agent)
                .put("status", "SESSION_STATUS_" + status).put("updatedAt", minute(time).toString());
    }

    private static JSONObject work(String id, String machine, String status, int time, JSONObject her) throws Exception {
        return row(id, machine, "codex", status, time).put("lineage",
                new JSONObject().put("parentSessionId", her.optString("sessionId")).put("relationship", "her"));
    }

    private static Instant minute(int elapsed) { return Instant.parse("2026-12-07T01:00:00Z").plusSeconds(elapsed * 60L); }

    private static void require(boolean ok, String reason) {
        if (!ok) throw new AssertionError("Her delegated families: " + reason);
    }
}
