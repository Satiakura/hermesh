package ai.hermesh.android;

import android.os.SystemClock;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

import org.json.JSONObject;

/** Coalesces foreground viewport changes and runs at most one exact-machine Git batch at a time. */
final class SessionGitRefresh {
    static final int LIMIT = 20;
    private static final long DAY = 86_400_000L, COOLDOWN = 5_000L;

    record Scope(String owner, String device) {}
    record Key(String machine, String session) {}
    record Candidate(Key key, boolean focused, boolean visible, boolean remote, boolean needsAttention, long updated) {}
    record Snapshot(Scope scope, List<Candidate> candidates) {}
    record Outcome(int requested, int refreshed) {}

    interface Transport {
        void refresh(Scope scope, String machine, List<String> ids, boolean syncRemote, boolean force,
                     BooleanSupplier current, Consumer<Set<String>> complete);
    }

    private record Manual(Snapshot snapshot, Key only, Consumer<Outcome> complete) {}
    private static final class Job {
        final Scope scope;
        final ArrayDeque<List<Candidate>> batches;
        final Consumer<Outcome> complete;
        int requested, refreshed;

        Job(Scope scope, List<Candidate> targets, Consumer<Outcome> complete) {
            this.scope = scope;
            this.complete = complete;
            Map<String, List<Candidate>> byMachine = new LinkedHashMap<>();
            for (Candidate target : targets) {
                byMachine.computeIfAbsent(target.key().machine(), unused -> new ArrayList<>()).add(target);
            }
            batches = new ArrayDeque<>(byMachine.values());
        }
    }

    private final Transport transport;
    private final LongSupplier now;
    private final Map<Key, Long> cooldown = new HashMap<>();
    private Scope cooldownScope;
    private Snapshot observed;
    private Set<Candidate> ambient = Set.of();
    private Manual manual;
    private Job job;
    private boolean ambientPending, inFlight;
    private volatile long generation;

    SessionGitRefresh(Transport transport) { this(transport, SystemClock::elapsedRealtime); }

    SessionGitRefresh(Transport transport, LongSupplier now) {
        this.transport = transport;
        this.now = now;
    }

    void observe(Snapshot view) {
        if (view == null) {
            if (observed != null) leave();
            return;
        }
        scope(view.scope());
        observed = view;
        Set<Candidate> front = new HashSet<>();
        for (Candidate entry : view.candidates()) {
            if (entry.focused() || entry.visible() && !entry.needsAttention()) front.add(entry);
        }
        if (!ambient.equals(front)) {
            ambient = front;
            ambientPending = !front.isEmpty();
            drain();
        }
    }

    void refresh(Snapshot view, Key only, Consumer<Outcome> complete) {
        if (view == null || manual != null || job != null && job.complete != null) {
            complete.accept(new Outcome(0, 0));
            return;
        }
        scope(view.scope());
        observed = view;
        manual = new Manual(view, only, complete);
        drain();
    }

    void leave() {
        generation++;
        observed = null;
        ambient = Set.of();
        manual = null;
        job = null;
        ambientPending = false;
    }

    private void scope(Scope current) {
        if (!current.equals(cooldownScope)) {
            leave();
            cooldownScope = current;
            cooldown.clear();
        }
    }

    private void drain() {
        if (inFlight || observed == null) return;
        if (manual != null && (job == null || job.complete == null)) {
            Manual request = manual;
            manual = null;
            job = new Job(request.snapshot().scope(), select(request.snapshot(), request.only(), true), request.complete());
        }
        if (job == null && ambientPending) {
            ambientPending = false;
            job = new Job(observed.scope(), select(observed, null, false), null);
        }
        if (job == null) return;
        Job current = job;
        boolean force = current.complete != null;
        while (!current.batches.isEmpty()) {
            List<Candidate> batch = current.batches.removeFirst();
            List<Candidate> targets = batch.stream().filter(candidate -> observed.candidates().stream().anyMatch(latest ->
                    latest.key().equals(candidate.key()) && (force || latest.focused()
                            || latest.visible() && !latest.needsAttention()))).collect(java.util.stream.Collectors.toList());
            if (targets.isEmpty()) continue;
            List<String> ids = targets.stream().map(row -> row.key().session()).collect(java.util.stream.Collectors.toList());
            boolean sync = force || targets.stream().anyMatch(row -> row.focused() || row.visible() && row.remote());
            long token = generation;
            long sent = now.getAsLong();
            for (Candidate target : targets) cooldown.put(target.key(), sent);
            current.requested += ids.size();
            inFlight = true;
            transport.refresh(current.scope, targets.get(0).key().machine(), ids, sync, force,
                    () -> generation == token, received -> {
                        inFlight = false;
                        if (job == current && generation == token) {
                            for (Candidate target : targets) {
                                if (received.contains(target.key().session())) current.refreshed++;
                                else cooldown.remove(target.key(), sent);
                            }
                        }
                        drain();
                    });
            return;
        }
        job = null;
        if (current.complete != null) current.complete.accept(new Outcome(current.requested, current.refreshed));
        if (ambientPending || manual != null) drain();
    }

    private List<Candidate> select(Snapshot view, Key exact, boolean force) {
        long elapsed = now.getAsLong();
        long wall = System.currentTimeMillis();
        cooldown.entrySet().removeIf(stamp -> elapsed - stamp.getValue() >= COOLDOWN);
        Set<Key> seen = new HashSet<>();
        return view.candidates().stream()
                .filter(row -> (exact == null || row.key().equals(exact)) && seen.add(row.key()))
                .filter(row -> force || !cooldown.containsKey(row.key()))
                .filter(row -> exact != null || row.focused() || !row.needsAttention() && (force
                        ? row.visible() || wall - row.updated() <= (row.remote() ? 7 : 2) * DAY
                        : row.visible() && (row.remote() || wall - row.updated() <= 7 * DAY)))
                .sorted(Comparator.comparingInt(SessionGitRefresh::priority)
                        .thenComparing(Comparator.comparingLong(Candidate::updated).reversed()))
                .limit(LIMIT).collect(java.util.stream.Collectors.toList());
    }

    private static int priority(Candidate row) {
        return row.focused() ? 0 : row.visible() ? row.remote() ? 1 : 2 : row.remote() ? 3 : 4;
    }

    static Candidate candidate(JSONObject row, boolean focused, boolean visible) {
        String id = row.optString("sessionId"), machine = row.optString("machineId"), state = row.optString("status");
        if (SessionInfoPage.Ref.parse(machine + "/" + id) == null || row.optBoolean("offlineQueued")
                || !row.optString("activeRunId").isEmpty() || row.optLong("activeBackgroundCount") > 0
                || !state.equals("SESSION_STATUS_IDLE") && !state.equals("SESSION_STATUS_CRASHED")
                || "her".equalsIgnoreCase(row.optString("agent"))) return null;
        JSONObject model = row.optJSONObject("modelSelection");
        if (model != null && "her".equalsIgnoreCase(model.optString("instanceId"))) return null;
        JSONObject git = row.optJSONObject("gitStatus");
        String gitState = git == null ? "" : git.optString("state");
        String prState = git == null ? "" : git.optString("prState");
        boolean hasPR = git != null && (git.optLong("prNumber") > 0 || !git.optString("prUrl").isEmpty());
        if (row.optString("projectId").isEmpty() && !hasPR) return null;
        boolean local = "GIT_STATE_DIRTY".equals(gitState) || "GIT_STATE_UNPUSHED".equals(gitState);
        if (!local && ("PULL_REQUEST_STATE_MERGED".equals(prState) || "PULL_REQUEST_STATE_CLOSED".equals(prState))) {
            return null;
        }
        boolean remote = !local && (hasPR || "GIT_STATE_PUSHED".equals(gitState)
                || "PULL_REQUEST_STATE_OPEN".equals(prState) || "PULL_REQUEST_STATE_DRAFT".equals(prState));
        if (!local && !remote && !gitState.isEmpty() && !"GIT_STATE_UNSPECIFIED".equals(gitState)) return null;
        long updated;
        try { updated = Instant.parse(row.optString("updatedAt")).toEpochMilli(); }
        catch (RuntimeException malformed) { updated = 0; }
        JSONObject progress = row.optJSONObject("progress");
        JSONObject failure = progress == null ? null : progress.optJSONObject("lastFailure");
        boolean attention = "SESSION_STATUS_CRASHED".equals(state)
                || failure != null && !"FAILURE_KIND_INTERRUPTED".equals(failure.optString("kind"));
        return new Candidate(new Key(machine, id), focused, visible, remote, attention, updated);
    }
}
