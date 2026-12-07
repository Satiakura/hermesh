package ai.hermesh.android;

import static ai.hermesh.android.SessionModelInstrumentation.onMain;

import android.app.Activity;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.json.JSONObject;

final class SessionGitRefreshInstrumentation {
    private static final String MACHINE = "m_abcd2345efgh2345ijkl2345";
    private static final String ID = "s_abcd2345_01arnz3ndektsv4rrffq69g5fa";
    private static final SessionGitRefresh.Scope A = new SessionGitRefresh.Scope("owner-a", "device-a");
    private static final SessionGitRefresh.Scope B = new SessionGitRefresh.Scope("owner-b", "device-b");

    private record Call(SessionGitRefresh.Scope scope, String machine, List<String> ids,
                        boolean syncRemote, boolean force, BooleanSupplier current, Consumer<Set<String>> done) {}

    private SessionGitRefreshInstrumentation() {}

    static void run(Instrumentation test, Activity activity) {
        onMain(test, () -> {
            verifyScheduling();
            verifyReadback(activity);
        });
    }

    private static void verifyScheduling() {
        List<Call> calls = new ArrayList<>();
        SessionGitRefresh refresh = new SessionGitRefresh((scope, machine, ids, sync, force, current, done) ->
                calls.add(new Call(scope, machine, ids, sync, force, current, done)), () -> 1000L);
        SessionGitRefresh.Candidate focused = entry("first", "selected", true, false, false);
        SessionGitRefresh.Candidate visiblePR = entry("second", "open-pr", false, true, true);
        SessionGitRefresh.Candidate visibleDirty = entry("second", "dirty", false, true, false);
        SessionGitRefresh.Candidate hiddenPR = entry("third", "offscreen", false, false, true);
        SessionGitRefresh.Snapshot view = new SessionGitRefresh.Snapshot(A,
                List.of(hiddenPR, visibleDirty, visiblePR, focused));
        refresh.observe(view);
        expect(calls, 1, A, "first", List.of("selected"), true, false);
        calls.get(0).done().accept(Set.of("selected"));
        expect(calls, 2, A, "second", List.of("open-pr", "dirty"), true, false);
        calls.get(1).done().accept(Set.of("open-pr", "dirty"));
        refresh.observe(view);
        require(calls.size() == 2, "A repeated layout snapshot sent more Git refreshes.");

        List<SessionGitRefresh.Outcome> outcomes = new ArrayList<>();
        refresh.refresh(view, visiblePR.key(), outcomes::add);
        expect(calls, 3, A, "second", List.of("open-pr"), true, true);
        require(outcomes.isEmpty(), "Manual refresh appeared before the host response.");
        calls.get(2).done().accept(Set.of("open-pr"));
        require(outcomes.equals(List.of(new SessionGitRefresh.Outcome(1, 1))), "Manual result count was wrong.");

        refresh.refresh(view, focused.key(), outcomes::add);
        expect(calls, 4, A, "first", List.of("selected"), true, true);
        refresh.leave();
        refresh.observe(new SessionGitRefresh.Snapshot(B, List.of(focused)));
        require(!calls.get(3).current().getAsBoolean() && calls.size() == 4,
                "A backgrounded request remained current or crossed profiles in flight.");
        calls.get(3).done().accept(Set.of("selected"));
        expect(calls, 5, B, "first", List.of("selected"), true, false);
        require(outcomes.size() == 1, "A late result reported success after changing workspaces.");
        calls.get(4).done().accept(Set.of("selected"));

        List<SessionGitRefresh.Candidate> many = new ArrayList<>();
        for (int i = 0; i < 26; i++) many.add(entry("bounded", "row-" + i, false, i % 2 == 0, i % 2 == 0));
        refresh.refresh(new SessionGitRefresh.Snapshot(B, many), null, outcomes::add);
        require(calls.size() == 6 && calls.get(5).ids().size() == 20
                        && calls.get(5).ids().subList(0, 13).stream().noneMatch(id -> Integer.parseInt(id.substring(4)) % 2 != 0),
                "Forced refresh exceeded budget or preferred offscreen rows over visible PRs.");
        calls.get(5).done().accept(Set.of("row-0"));
        require(outcomes.get(1).equals(new SessionGitRefresh.Outcome(20, 1)), "Partial machine receipt was not reported.");
    }

    private static void verifyReadback(Activity activity) {
        JSONObject before = session("old display title", "IDLE", "", "UNPUSHED", 23);
        JSONObject reply = session("stale host title", "IDLE", "", "PUSHED", 23);
        JSONObject merged = HermeshClient.mergeRefreshedGit(before, before, reply);
        require(merged != null && "old display title".equals(merged.optString("title")),
                "Git readback replaced unrelated session data.");
        SessionLibrary library = new SessionLibrary(activity, new HermeshUi(activity));
        library.groups(List.of(merged), List.of(), "display", false);
        View card = library.gitPreview(merged);
        require(hasText(card, new HermeshUi(activity).t("Committed & pushed", "已提交并推送")),
                "Git preview did not display the returned status.");

        JSONObject running = session("new title", "RUNNING", "run-new", "UNPUSHED", 24);
        JSONObject newerGit = session("new title", "IDLE", "", "DIRTY", 23);
        JSONObject newerSeq = session("new title", "IDLE", "", "UNPUSHED", 25);
        JSONObject background = session("still running in background", "IDLE", "", "UNPUSHED", 23);
        try { background.put("activeBackgroundCount", 1); }
        catch (org.json.JSONException impossible) { throw new AssertionError(impossible); }
        require(HermeshClient.mergeRefreshedGit(running, before, reply) == null
                        && HermeshClient.mergeRefreshedGit(newerGit, before, reply) == null
                        && HermeshClient.mergeRefreshedGit(background, before, reply) == null
                        && HermeshClient.mergeRefreshedGit(newerSeq, before, reply) == null,
                "A late Git result overwrote a current run, state, or watch event.");
        require(SessionGitRefresh.candidate(before, true, true) != null
                        && SessionGitRefresh.candidate(running, true, true) == null
                        && SessionGitRefresh.candidate(session("No updates", "IDLE", "", "MERGED", 26), true, true) == null
                        && SessionGitRefresh.candidate(session("Archived", "ARCHIVED", "", "UNPUSHED", 27), true, true) == null,
                "Non-coding, active, archived, or terminal sessions were eligible.");
    }

    private static SessionGitRefresh.Candidate entry(String machine, String id, boolean focused, boolean visible, boolean remote) {
        return new SessionGitRefresh.Candidate(new SessionGitRefresh.Key(machine, id),
                focused, visible, remote, false, System.currentTimeMillis());
    }

    private static JSONObject session(String title, String status, String run, String git, int seq) {
        return new JSONObject(Map.of("sessionId", ID, "machineId", MACHINE, "title", title, "projectId", "fixture",
                "status", "SESSION_STATUS_" + status, "activeRunId", run, "updatedAt", Instant.now().toString(),
                "gitStatus", new JSONObject(Map.of("state", "GIT_STATE_" + git, "branch", "fixture")),
                "progress", new JSONObject(Map.of("lastEventSeq", String.valueOf(seq)))));
    }

    private static void expect(List<Call> calls, int number, SessionGitRefresh.Scope scope,
                               String machine, List<String> ids, boolean sync, boolean force) {
        require(calls.size() == number, "Wanted operation " + number + ", saw " + calls.size());
        Call call = calls.get(number - 1);
        require(call.scope().equals(scope) && call.machine().equals(machine) && call.ids().equals(ids)
                        && call.syncRemote() == sync && call.force() == force && call.current().getAsBoolean(),
                "Incorrect Git request: " + call);
    }

    private static boolean hasText(View root, String expected) {
        if (root instanceof TextView text && expected.contentEquals(text.getText())) return true;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                if (hasText(group.getChildAt(i), expected)) return true;
            }
        }
        return false;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
