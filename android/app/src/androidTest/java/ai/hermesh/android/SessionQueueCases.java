package ai.hermesh.android;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

final class SessionQueueCases {
    static void verify() throws Exception {
        JSONObject start = queued("r_initial", 100, "Visible initial prompt");
        JSONObject owner = queued("offline_cmd", 300, "A follow-up");
        JSONArray files = new JSONArray().put(new JSONObject().put("blobSha256", "fixture").put("name", "draft.md"));
        owner.put("attachments", files);
        JSONObject external = queued("r_remote", 200, "Internal wrapper")
                .put("author", new JSONObject().put("kind", "ACTOR_KIND_EXTERNAL_AGENT"));
        JSONObject done = queued("r_done", 400, "Finished").put("status", "RUN_STATUS_COMPLETED");
        JSONArray items = new JSONArray()
                .put(new JSONObject().put("runId", "r_initial").put("kind", "TURN_ITEM_KIND_USER_MESSAGE"))
                .put(new JSONObject().put("runId", "r_remote").put("kind", "TURN_ITEM_KIND_MESSAGE_RECEIVED")
                        .put("mailName", "Agent").put("text", "Raw message body"));
        JSONObject projection = new JSONObject()
                .put("session", new JSONObject().put("sessionId", "s").put("queueHeld", true))
                .put("runs", new JSONArray().put(owner).put(start).put(done).put(external)).put("items", items);
        JSONArray outbox = new JSONArray()
                .put(new JSONObject().put("commandId", "cmd").put("sessionId", "s").put("method", "DispatchMessage"))
                .put(new JSONObject().put("commandId", "outside").put("sessionId", "s_other").put("method", "DispatchMessage"))
                .put(new JSONObject().put("sessionId", "s").put("method", "ManageQueue").put("summary", "QUEUE_OPERATION_EDIT"));
        SessionQueue.Snapshot queue = SessionQueue.read(projection, outbox, "s", true);
        require(queue.paused() && queue.cached(), "lost held queue or offline state");
        require(queue.runs().size() == 2 && queue.runs().get(0).id().equals("r_remote")
                        && queue.runs().get(1).id().equals("offline_cmd"),
                "queued rows should be sorted, excluding visible and completed turns");
        SessionQueue.Entry mail = queue.runs().get(0);
        require(!mail.own() && !mail.offline() && mail.text().equals("Raw message body") && mail.sender().equals("Agent"),
                "inbound message should show its clean text and sender without edit access");
        SessionQueue.Entry local = queue.runs().get(1);
        require(local.own() && local.offline() && local.attachments().length() == 1, "offline follow-up attachment lost");
        require(queue.pending().size() == 1 && queue.pending().get(0).method().equals("ManageQueue")
                        && queue.pending().get(0).summary().isEmpty(),
                "outbox didn't suppress duplicate dispatches and internal operation names");

        JSONObject edit = SessionQueue.request("s", "m", SessionQueue.Operation.EDIT,
                local.id(), "", "Use the modified draft", local.attachments());
        require(edit.getString("operation").equals("QUEUE_OPERATION_EDIT") && !edit.getString("commandId").isEmpty()
                        && edit.getString("sessionId").equals("s") && edit.getString("machineId").equals("m")
                        && edit.getJSONArray("attachments").getJSONObject(0).getString("name").equals("draft.md")
                        && !edit.has("beforeRunId"),
                "queue edit should address one turn and preserve its attachments");
        JSONObject moved = SessionQueue.request("s", "m", SessionQueue.Operation.REORDER,
                mail.id(), local.id(), null, null);
        require(moved.getString("beforeRunId").equals(local.id()) && !moved.has("attachments") && !moved.has("text"),
                "queue reorder should not rewrite the message or its attachments");
        JSONObject res = new JSONObject().put("session", new JSONObject().put("sessionId", "s"))
                .put("queuedRuns", new JSONArray().put(external));
        var after = SessionQueue.reconcile(queue, res, "s");
        require(!after.paused() && after.runs().size() == 1 && after.runs().get(0).text().equals("Raw message body"),
                "authoritative queue result failed to remove the old row without losing displayed mail");

        verifyBatch();
    }

    private static void verifyBatch() throws Exception {
        JSONArray firstFiles = new JSONArray().put(ref("digest-a", "proposal.md"));
        JSONArray secondFiles = new JSONArray().put(ref("digest-a", "proposal.md")).put(ref("digest-b", "test.txt"))
                .put(ref("digest-a", "another-name.md"));
        JSONObject first = queued("a", 10, "first text").put("attachments", firstFiles);
        JSONObject second = queued("b", 20, "second text").put("attachments", secondFiles);
        JSONObject third = queued("c", 30, "third text");
        SessionQueue.Snapshot live = queue(false, false, first, second, third);
        SessionQueueBatch.Plan merge = SessionQueueBatch.plan(live, SessionQueueBatch.Action.MERGE);
        require(merge != null && merge.steps().size() == 3
                && merge.steps().get(0).operation() == SessionQueue.Operation.EDIT
                && merge.steps().get(0).runId().equals("a")
                && merge.steps().get(0).text().equals("first text\nsecond text\nthird text")
                && merge.steps().get(0).attachments().length() == 3
                && merge.steps().get(0).attachments().getJSONObject(2).getString("name").equals("another-name.md"),
                "merge must edit the first turn and keep attachment references with distinct names");
        SessionQueueBatch.Plan steer = SessionQueueBatch.plan(live, SessionQueueBatch.Action.STEER_ALL);
        require(steer != null && steer.steps().size() == 4
                        && steer.steps().get(3).operation() == SessionQueue.Operation.PROMOTE_TO_STEER
                        && steer.steps().get(3).runId().equals("a"),
                "all-owner steering sends the one combined entry");

        JSONArray marks = new JSONArray().put(new JSONObject().put("itemId", "source").put("text", "quoted").put("mark", true));
        JSONObject marked = queued("mark", 20, "").put("quotes", marks);
        SessionQueue.Snapshot ownQuotes = queue(false, false, first, marked);
        require(ownQuotes.runs().get(1).quotes().length() == 1
                        && SessionQueueBatch.blocked(ownQuotes, SessionQueueBatch.Action.MERGE) == SessionQueueBatch.Block.QUOTES
                        && SessionQueueBatch.blocked(ownQuotes, SessionQueueBatch.Action.STEER_ALL) == SessionQueueBatch.Block.QUOTES,
                "combined edits cannot transport structured quotes");
        JSONObject external = queued("external", 10, "Agent message")
                .put("author", new JSONObject().put("kind", "ACTOR_KIND_EXTERNAL_AGENT"));
        SessionQueue.Snapshot mixed = queue(false, false, external, marked);
        SessionQueueBatch.Plan mixedSteer = SessionQueueBatch.plan(mixed, SessionQueueBatch.Action.STEER_ALL);
        require(mixedSteer != null && mixedSteer.steps().size() == 2
                && mixedSteer.steps().stream().allMatch(step -> step.operation() == SessionQueue.Operation.PROMOTE_TO_STEER
                        && step.text() == null && step.attachments() == null),
                "mixed-author steering must preserve each queued run and its metadata");
        require(SessionQueueBatch.plan(queue(true, false, first, second), SessionQueueBatch.Action.STEER_ALL) == null
                        && SessionQueueBatch.plan(queue(false, true, first, second), SessionQueueBatch.Action.MERGE) == null
                        && SessionQueueBatch.plan(queue(false, true, queued("offline_1", 10, "A"),
                                queued("offline_2", 20, "B")), SessionQueueBatch.Action.MERGE) != null,
                "paused and stale queues must only offer supported batch actions");
        require(SessionQueueBatch.blocked(queue(false, false, queued("cmd", 10, "! a direct shortcut"), third),
                SessionQueueBatch.Action.STEER_ALL) == SessionQueueBatch.Block.COMMAND,
                "shell shortcut must be handled outside the batch");
        JSONObject broken = queued("b", 20, "Missing blob")
                .put("attachments", new JSONArray().put(new JSONObject().put("name", "missing.md")));
        require(SessionQueueBatch.blocked(queue(false, false, first, broken), SessionQueueBatch.Action.MERGE)
                        == SessionQueueBatch.Block.ATTACHMENTS,
                "a reference without a real blob must never be silently dropped during merge");

        JSONObject combined = queued("a", 10, merge.steps().get(0).text()).put("attachments", merge.steps().get(0).attachments());
        SessionQueue.Snapshot edited = queue(false, false, combined, second, third);
        SessionQueue.Snapshot oneRemoved = queue(false, false, combined, third);
        SessionQueue.Snapshot merged = queue(false, false, combined);
        var observations = List.of(live, edited, oneRemoved, merged).iterator();
        List<SessionQueue.Operation> calls = new ArrayList<>();
        var finished = SessionQueueBatch.execute(merge, observations::next, step -> calls.add(step.operation()), () -> true);
        require(finished.outcome() == SessionQueueBatch.Outcome.COMPLETE && finished.verified() == 3
                        && calls.equals(List.of(SessionQueue.Operation.EDIT, SessionQueue.Operation.CANCEL, SessionQueue.Operation.CANCEL)),
                "the batch must verify the durable queue before removing the next item");

        var observationsAfterFailure = List.of(live, edited).iterator();
        calls.clear();
        var partial = SessionQueueBatch.execute(steer, observationsAfterFailure::next, step -> {
            calls.add(step.operation());
            if (step.operation() == SessionQueue.Operation.CANCEL) throw new IOException("machine stopped");
        }, () -> true);
        require(partial.outcome() == SessionQueueBatch.Outcome.UNCONFIRMED && partial.verified() == 1
                        && calls.equals(List.of(SessionQueue.Operation.EDIT, SessionQueue.Operation.CANCEL)),
                "partial merge must stop after an unconfirmed cancellation, retaining the confirmed edit");

        var changed = SessionQueueBatch.execute(steer, () -> queue(false, false, first, third),
                step -> { throw new AssertionError("stale plan must not change the queue"); }, () -> true);
        require(changed.outcome() == SessionQueueBatch.Outcome.QUEUE_CHANGED, "a stale confirmation must be rejected");

        SessionQueue.Snapshot withNewRequest = queue(false, false, combined);
        withNewRequest.session().put("pendingRequestId", "new-question");
        var afterNewRequest = List.of(live, edited, oneRemoved, withNewRequest).iterator();
        calls.clear();
        var interrupted = SessionQueueBatch.execute(steer, afterNewRequest::next, step -> calls.add(step.operation()), () -> true);
        require(interrupted.outcome() == SessionQueueBatch.Outcome.UNCONFIRMED && interrupted.verified() == 3
                        && !calls.contains(SessionQueue.Operation.PROMOTE_TO_STEER),
                "a request that appeared after confirmation must not be implicitly dismissed");

        calls.clear();
        var uncertain = SessionQueueBatch.execute(mixedSteer, () -> mixed, step -> calls.add(step.operation()), () -> true);
        require(uncertain.outcome() == SessionQueueBatch.Outcome.UNCONFIRMED && calls.size() == 1,
                "a promotion that stays queued must not send subsequent messages ahead of it");
    }

    private static SessionQueue.Snapshot queue(boolean paused, boolean cached, JSONObject... runs) throws Exception {
        JSONArray rows = new JSONArray();
        for (JSONObject run : runs) rows.put(run);
        JSONObject projection = new JSONObject().put("session", new JSONObject().put("sessionId", "s").put("queueHeld", paused))
                .put("runs", rows);
        return SessionQueue.read(projection, null, "s", cached);
    }

    private static JSONObject ref(String sha, String name) throws Exception {
        return new JSONObject().put("blobSha256", sha).put("name", name);
    }

    private static JSONObject queued(String id, int order, String prompt) throws Exception {
        return new JSONObject().put("runId", id).put("status", "RUN_STATUS_QUEUED")
                .put("queueOrder", order).put("prompt", prompt);
    }

    private static void require(boolean result, String message) {
        if (!result) throw new AssertionError(message);
    }
}
