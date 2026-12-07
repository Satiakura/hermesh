package ai.hermesh.android;

import org.json.JSONObject;

import static ai.hermesh.android.HerService.fields;

final class CodingPlanRouteCases {
    private static final String LIVE = "RESPONSE_MODE_LIVE_RPC", PARKED = "RESPONSE_MODE_RESUME_TURN";
    private static final String PENDING = "RUNTIME_REQUEST_STATUS_PENDING", RESOLVED = "RUNTIME_REQUEST_STATUS_RESOLVED";
    private static final String ACCEPTED = "APPROVAL_DECISION_ACCEPT_ONCE", CHANGES = "APPROVAL_DECISION_DECLINE";
    private static final String MARKDOWN = "# Rollout\nReview the rollback steps.\n";

    static void verify() {
        JSONObject live = request(LIVE, PENDING, MARKDOWN), parked = request(PARKED, PENDING, MARKDOWN);
        CodingPlanReviewPanel.Scope active = scope(false, live), paused = scope(true, parked);
        require(HermeshClient.codingPlanMatches(active, waiting("run", false), live), "The current live plan should match");
        require(HermeshClient.codingPlanMatches(paused, waiting("", false), parked), "The exact parked plan should match");
        require(!HermeshClient.codingPlanMatches(active, waiting("other-run", false), live)
                && !HermeshClient.codingPlanMatches(paused, waiting("other-run", false), parked)
                && !HermeshClient.codingPlanMatches(paused, waiting("", true), parked),
                "A stale or held run must not receive a decision");
        require(!HermeshClient.codingPlanMatches(paused, waiting("", false), live)
                && !HermeshClient.codingPlanMatches(paused, waiting("", false), request(PARKED, PENDING, MARKDOWN.stripTrailing())),
                "The response mode and exact plan bytes are part of the decision");
        require(HermeshClient.sameCodingPlanSnapshot(parked, request(PARKED, PENDING, MARKDOWN))
                && !HermeshClient.sameCodingPlanSnapshot(parked, request(PARKED, PENDING, MARKDOWN + "."))
                && !HermeshClient.sameCodingPlanSnapshot(parked, request(PARKED, RESOLVED, MARKDOWN)),
                "A receipt may merge after a copied snapshot, but never overwrite a different or settled review");
        put(parked, "expiresAt", "2000-01-01T00:00:00Z");
        require(!HermeshClient.codingPlanMatches(paused, waiting("", false), parked), "A stale deadline must block actions");

        require(HermeshClient.codingPlanReceipt(active, approval(LIVE, "run", "owner", false), true, ""),
                "A confirmed live approval should stay in its original run");
        require(HermeshClient.codingPlanReceipt(paused, approval(PARKED, "new-run", "paired-signer", false), true, ""),
                "A parked approval must confirm a new running Code turn");
        require(!HermeshClient.codingPlanReceipt(paused, approval(PARKED, "run", "device", false), true, "")
                && !HermeshClient.codingPlanReceipt(paused, approval(PARKED, "new-run", "", false), true, "")
                && !HermeshClient.codingPlanReceipt(paused, approval(PARKED, "new-run", "device", true), true, ""),
                "A repeat run, an unidentified signer or the offline queue must not be shown as success");
        JSONObject bad = approval(PARKED, "new-run", "device", false);
        put(bad.optJSONObject("session"), "interactionMode", "INTERACTION_MODE_PLAN");
        require(!HermeshClient.codingPlanReceipt(paused, bad, true, ""), "A running Plan turn is not Code");

        JSONObject changes = request(PARKED, RESOLVED, MARKDOWN);
        put(changes, "resolvedDecision", CHANGES);
        put(changes, "resolvedFeedback", "Add the rollback steps.");
        put(changes, "resolvedBy", fields("kind", "ACTOR_KIND_OWNER", "id", "owner"));
        JSONObject revised = fields("session", fields("machineId", "machine", "sessionId", "session"), "request", changes);
        require(HermeshClient.codingPlanReceipt(paused, revised, false, "Add the rollback steps.")
                && !HermeshClient.codingPlanReceipt(paused, revised, false, "Other instructions")
                && !HermeshClient.codingPlanReceipt(paused, revised, true, ""),
                "Sending feedback must not be mistaken for approving or confirming another draft");
    }

    private static CodingPlanReviewPanel.Scope scope(boolean resume, JSONObject plan) {
        return new CodingPlanReviewPanel.Scope("owner", "device", "machine", "session", "run", "request", resume,
                CodingPlanReviewPanel.fingerprint(plan));
    }

    private static JSONObject waiting(String active, boolean held) {
        return fields("machineId", "machine", "sessionId", "session", "activeRunId", active,
                "status", "SESSION_STATUS_WAITING_INPUT", "interactionMode", "INTERACTION_MODE_PLAN",
                "queueHeld", held, "pendingRequestId", "request");
    }

    private static JSONObject request(String mode, String state, String markdown) {
        return fields("sessionId", "session", "runId", "run", "requestId", "request", "responseMode", mode,
                "kind", "RUNTIME_REQUEST_KIND_PLAN_REVIEW", "status", state,
                "planReview", fields("planId", "plan-a", "title", "Rollout", "markdown", markdown));
    }

    private static JSONObject approval(String mode, String active, String actor, boolean queued) {
        JSONObject result = request(mode, RESOLVED, MARKDOWN);
        put(result, "resolvedDecision", ACCEPTED);
        put(result, "resolvedBy", fields("kind", "ACTOR_KIND_OWNER", "id", actor));
        return fields("session", fields("machineId", "machine", "sessionId", "session", "activeRunId", active,
                        "interactionMode", "INTERACTION_MODE_CODE", "status", "SESSION_STATUS_RUNNING"),
                "request", result, "queuedOffline", queued);
    }

    private static void put(JSONObject target, String key, Object value) {
        try { target.put(key, value); } catch (org.json.JSONException failure) { throw new AssertionError(failure); }
    }

    private static void require(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }
}
