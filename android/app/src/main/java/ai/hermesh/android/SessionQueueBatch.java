package ai.hermesh.android;

import static ai.hermesh.android.SessionQueue.Operation.*;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Plans and verifies a batch of queue RPCs. ManageQueue has no atomic batch operation. */
final class SessionQueueBatch {
    enum Action { MERGE, STEER_ALL }
    enum Block { NONE, UNAVAILABLE, PAUSED, OFFLINE, MIXED_OWNERS, QUOTES, COMMAND, ATTACHMENTS }
    enum Outcome { COMPLETE, QUEUE_CHANGED, UNCONFIRMED, STOPPED }

    record Step(SessionQueue.Operation operation, String runId, String text, JSONArray attachments) {}
    record Plan(SessionQueue.Snapshot snapshot, List<Step> steps) {}
    record Result(Outcome outcome, int verified, String detail) {}

    interface Read { SessionQueue.Snapshot get() throws Exception; }
    interface Apply { void call(Step step) throws Exception; }

    static Block blocked(SessionQueue.Snapshot queue, Action action) {
        List<SessionQueue.Entry> entries = queue.runs();
        if (entries.size() < 2 || queue.archived()) return Block.UNAVAILABLE;
        boolean allOwn = entries.stream().allMatch(SessionQueue.Entry::own);
        boolean offline = entries.get(0).offline();
        if (action == Action.MERGE && !allOwn) return Block.MIXED_OWNERS;
        if (action == Action.STEER_ALL && queue.paused()) return Block.PAUSED;
        if (entries.stream().anyMatch(entry -> entry.offline() != offline)
                || (action == Action.STEER_ALL && (queue.cached() || offline))
                || (queue.cached() && !offline)) return Block.OFFLINE;
        if (entries.stream().anyMatch(entry -> entry.own() && command(entry.text()))) return Block.COMMAND;
        // Promoting individual messages preserves their own quotes and attachments.
        if (!allOwn) return Block.NONE;
        if (entries.stream().anyMatch(entry -> entry.quotes().length() != 0)) return Block.QUOTES;
        boolean hasContent = false;
        for (SessionQueue.Entry entry : entries) {
            if (!entry.text().trim().isEmpty()) hasContent = true;
            for (int i = 0; i < entry.attachments().length(); i++) {
                JSONObject ref = entry.attachments().optJSONObject(i);
                if (ref == null || ref.optString("blobSha256").isEmpty()) return Block.ATTACHMENTS;
                hasContent = true;
            }
        }
        return hasContent ? Block.NONE : Block.UNAVAILABLE;
    }

    static Plan plan(SessionQueue.Snapshot snapshot, Action action) {
        if (blocked(snapshot, action) != Block.NONE) return null;
        List<SessionQueue.Entry> entries = snapshot.runs();
        List<Step> steps = new ArrayList<>();
        if (entries.stream().allMatch(SessionQueue.Entry::own)) {
            StringBuilder text = new StringBuilder();
            JSONArray attachments = new JSONArray();
            Set<String> references = new HashSet<>();
            for (SessionQueue.Entry entry : entries) {
                String line = entry.text().trim();
                if (!line.isEmpty()) {
                    if (text.length() != 0) text.append('\n');
                    text.append(line);
                }
                for (int i = 0; i < entry.attachments().length(); i++) {
                    JSONObject ref = entry.attachments().optJSONObject(i);
                    if (references.add(ref.toString())) attachments.put(ref);
                }
            }
            String first = entries.get(0).id();
            steps.add(new Step(EDIT, first, text.toString(), attachments));
            for (int i = 1; i < entries.size(); i++) steps.add(new Step(CANCEL, entries.get(i).id(), null, null));
            if (action == Action.STEER_ALL) steps.add(new Step(PROMOTE_TO_STEER, first, null, null));
        } else {
            for (SessionQueue.Entry entry : entries) steps.add(new Step(PROMOTE_TO_STEER, entry.id(), null, null));
        }
        return new Plan(snapshot, steps);
    }

    static Result execute(Plan plan, Read read, Apply apply, BooleanSupplier active) {
        int verified = 0;
        try {
            SessionQueue.Snapshot expectedSession = plan.snapshot();
            List<SessionQueue.Entry> expected = new ArrayList<>(expectedSession.runs());
            if (!active.getAsBoolean()) return new Result(Outcome.STOPPED, 0, "");
            SessionQueue.Snapshot current = read.get();
            if (!matches(expectedSession, expected, current)
                    || expectedSession.paused() != current.paused() || !sameRunningContext(expectedSession, current))
                return new Result(Outcome.QUEUE_CHANGED, 0, "");
            for (Step step : plan.steps()) {
                if (!active.getAsBoolean()) return new Result(Outcome.STOPPED, verified, "");
                if (step.operation() == PROMOTE_TO_STEER) {
                    boolean newRequest = !current.session().optString("pendingRequestId").isEmpty()
                            && !sameField(expectedSession.session(), current.session(), "pendingRequestId");
                    boolean changedBeforeMergedSteer = plan.steps().get(0).operation() == EDIT
                            && !sameRunningContext(expectedSession, current);
                    if (newRequest || changedBeforeMergedSteer)
                        return new Result(Outcome.UNCONFIRMED, verified, "");
                }
                apply.call(step);
                boolean wasPaused = current.paused();
                current = read.get();
                updateExpected(expected, step);
                if (!matches(expectedSession, expected, current)
                        || current.paused() != (wasPaused && step.operation() != PROMOTE_TO_STEER))
                    return new Result(Outcome.UNCONFIRMED, verified, "");
                verified++;
            }
            return new Result(Outcome.COMPLETE, verified, "");
        } catch (Exception | LinkageError failure) {
            String message = failure.getMessage();
            return new Result(Outcome.UNCONFIRMED, verified, message == null ? "" : message);
        }
    }

    private static boolean matches(SessionQueue.Snapshot original, List<SessionQueue.Entry> expected, SessionQueue.Snapshot current) {
        if (current.archived() || original.cached() != current.cached()
                || original.session().optString("sessionId").isEmpty()
                || !sameField(original.session(), current.session(), "sessionId")
                || expected.size() != current.runs().size()) return false;
        for (int i = 0; i < expected.size(); i++) {
            SessionQueue.Entry a = expected.get(i), b = current.runs().get(i);
            if (!a.id().equals(b.id()) || a.own() != b.own() || !a.text().equals(b.text())
                    || !a.options().equals(b.options()) || !a.quotes().toString().equals(b.quotes().toString())
                    || !a.attachments().toString().equals(b.attachments().toString())) return false;
        }
        return true;
    }

    private static void updateExpected(List<SessionQueue.Entry> expected, Step step) {
        if (step.operation() == EDIT) {
            SessionQueue.Entry first = expected.get(0);
            expected.set(0, new SessionQueue.Entry(first.id(), step.text(), step.attachments(), first.quotes(),
                    first.sender(), first.own(), first.offline(), first.order(), first.options()));
        } else {
            expected.removeIf(entry -> entry.id().equals(step.runId()));
        }
    }

    private static boolean sameField(JSONObject a, JSONObject b, String field) {
        return a.optString(field).equals(b.optString(field));
    }

    private static boolean sameRunningContext(SessionQueue.Snapshot a, SessionQueue.Snapshot b) {
        return sameField(a.session(), b.session(), "activeRunId")
                && sameField(a.session(), b.session(), "pendingRequestId");
    }

    private static boolean command(String text) {
        String disarmed = text.trim();
        return disarmed.startsWith("!") && !disarmed.startsWith("![");
    }
}
