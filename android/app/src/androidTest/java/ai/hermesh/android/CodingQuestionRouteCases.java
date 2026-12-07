package ai.hermesh.android;

import org.json.JSONObject;

import static ai.hermesh.android.HerService.fields;

final class CodingQuestionRouteCases {
    private static final String LIVE = "RESPONSE_MODE_LIVE_RPC", PARKED = "RESPONSE_MODE_RESUME_TURN";
    private static final String PENDING = "RUNTIME_REQUEST_STATUS_PENDING", RESOLVED = "RUNTIME_REQUEST_STATUS_RESOLVED";

    static void verify() {
        CodingQuestionPanel.Scope live = new CodingQuestionPanel.Scope("owner", "device", "machine", "session", "old-run", "question");
        CodingQuestionPanel.Scope parked = new CodingQuestionPanel.Scope("owner", "device", "machine", "session", "old-run", "question", true);
        require(HermeshClient.guidedQuestionMatches(live, session("old-run", false, true), request(LIVE, PENDING, "")),
                "The exact active question did not match.");
        require(HermeshClient.guidedQuestionMatches(parked, session("", false, false), request(PARKED, PENDING, "")),
                "An exact parked question without a live waiter did not match.");
        require(!HermeshClient.guidedQuestionMatches(live, session("", false, false), request(PARKED, PENDING, "")),
                "A live submission could silently resume a parked question.");
        require(!HermeshClient.guidedQuestionMatches(parked, session("", true, false), request(PARKED, PENDING, "")),
                "A parked submission could bypass held work.");
        require(!HermeshClient.guidedQuestionMatches(parked, session("other-run", false, false), request(PARKED, PENDING, "")),
                "A parked submission could bypass another active run.");
        require(HermeshClient.codingQuestionReceipt(parked, receipt("continued-run", PARKED, false), false),
                "A committed continuation was not accepted.");
        require(!HermeshClient.codingQuestionReceipt(parked, receipt("old-run", PARKED, false), false)
                        && !HermeshClient.codingQuestionReceipt(parked, receipt("", PARKED, false), false),
                "A parked receipt could confirm success without a new continuation.");
        require(!HermeshClient.codingQuestionReceipt(parked, receipt("continued-run", PARKED, true), false)
                        && !HermeshClient.codingQuestionReceipt(live, receipt("continued-run", PARKED, false), false),
                "A queued or different-mode receipt was treated as confirmed.");
    }

    private static JSONObject session(String active, boolean held, boolean quick) {
        return fields("machineId", "machine", "sessionId", "session", "activeRunId", active, "queueHeld", held,
                "pendingRequestId", "question", "status", "SESSION_STATUS_WAITING_INPUT", "progress",
                fields("pendingQuestion", fields("questionId", "question", "localAnswerAvailable", true,
                        "scopedQuickAnswerAvailable", quick)));
    }

    private static JSONObject request(String mode, String state, String decision) {
        return fields("sessionId", "session", "runId", "old-run", "requestId", "question", "responseMode", mode,
                "kind", "RUNTIME_REQUEST_KIND_USER_INPUT", "status", state, "questionResolution", decision);
    }

    private static JSONObject receipt(String active, String mode, boolean queued) {
        return fields("session", fields("machineId", "machine", "sessionId", "session", "activeRunId", active,
                        "status", "SESSION_STATUS_RUNNING"),
                "request", request(mode, RESOLVED, "QUESTION_RESOLUTION_ANSWERED"), "queuedOffline", queued);
    }

    private static void require(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }
}
