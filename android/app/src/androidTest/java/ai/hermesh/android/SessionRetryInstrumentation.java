package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.view.View;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class SessionRetryInstrumentation {
    static void run(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        JSONObject session = new JSONObject("""
                {"sessionId":"s_fixture","machineId":"m_fixture","status":"SESSION_STATUS_CRASHED",
                 "agent":"codex","modelSelection":{"instanceId":"codex","model":"sample"},
                 "runtimeMode":"RUNTIME_MODE_SUPERVISED","effectiveRuntimeMode":"RUNTIME_MODE_SUPERVISED",
                 "interactionMode":"INTERACTION_MODE_PLAN","progress":{"lastFailure":{"kind":"FAILURE_KIND_NETWORK"}}}
                """);
        JSONObject run = new JSONObject("""
                {"runId":"run_failed","sessionId":"s_fixture","ordinal":3,"status":"RUN_STATUS_FAILED",
                 "author":{"kind":"ACTOR_KIND_OWNER","id":"owner"},"providerSessionId":"ps_fixture",
                 "prompt":"Inspect the workspace fixture.","failure":{"kind":"FAILURE_KIND_NETWORK","retryable":true},
                 "runtimeMode":"RUNTIME_MODE_SUPERVISED","interactionMode":"INTERACTION_MODE_PLAN",
                 "modelSelection":{"instanceId":"codex","model":"sample"}}
                """);
        JSONObject projection = projection(session, run);
        require(!SessionRetry.supported(new JSONObject("{\"machineId\":\"m_fixture\",\"online\":true}"))
                        && SessionRetry.supported(new JSONObject("""
                            {"machineId":"m_fixture","online":true,"status":{"abilities":["session_coding_retry"]}}
                            """)),
                "Retry must only be offered on a reachable machine with the atomic retry capability.");
        require(SessionRetry.eligibleRun("owner-fixture", session, projection) == run,
                "The machine's canonical owner actor or transient failure was not recognized.");
        require(SessionRetry.eligibleRun("owner-fixture", session, projection(session,
                        new JSONObject(run.toString()).put("prompt", "!do not run"))) == null,
                "A failed shell shortcut was eligible for retry.");
        require(SessionRetry.eligibleRun("owner-fixture", session, projection(session,
                        new JSONObject(run.toString()).put("author", new JSONObject(Map.of(
                                "kind", "ACTOR_KIND_EXTERNAL_AGENT", "id", "owner"))))) == null,
                "A non-owner turn was eligible for retry.");
        require(SessionRetry.eligibleRun("owner-fixture", session, projection(session, new JSONObject(run.toString())
                        .put("failure", new JSONObject(Map.of("kind", "FAILURE_KIND_REFUSED", "retryable", true))))) == null,
                "A refused turn was eligible for retry.");
        JSONObject broadened = new JSONObject(session.toString()).put("interactionMode", "INTERACTION_MODE_CODE")
                .put("effectiveRuntimeMode", "RUNTIME_MODE_AUTO_EDITS");
        require(SessionRetry.eligibleRun("owner-fixture", broadened, projection(broadened, run)) == null,
                "Retry would gain permissions or leave Plan mode.");
        JSONObject later = new JSONObject(run.toString()).put("runId", "run_later").put("ordinal", 4)
                .put("status", "RUN_STATUS_COMPLETED");
        require(SessionRetry.eligibleRun("owner-fixture", session, projection(session, run, later)) == null,
                "An old failure was treated as the latest turn.");

        List<JSONObject> sent = new ArrayList<>(), applied = new ArrayList<>();
        JSONObject otherMachine = new JSONObject(session.toString()).put("machineId", "wrong");
        JSONObject retryRun = new JSONObject(Map.of("sessionId", "s_fixture", "runId", "run_retry",
                "status", "RUN_STATUS_PREPARING"));
        SessionRetry controller = new SessionRetry(activity, ui, (owner, device, method, request, result) -> {
            require("owner-fixture".equals(owner) && "device-fixture".equals(device) && "AndroidRetrySessionTurn".equals(method),
                    "Retry used the wrong scoped route.");
            require(request.length() == 4 && "m_fixture".equals(request.optString("machineId"))
                            && "s_fixture".equals(request.optString("sessionId")) && "run_failed".equals(request.optString("runId"))
                            && ui.t("en", "zh-CN").equals(request.optString("locale")),
                    "Retry request changed the target or accepted an arbitrary prompt or command.");
            sent.add(request);
            result.complete(new JSONObject(Map.of("session", sent.size() == 1 ? otherMachine : session, "run", retryRun)), null);
        }, (id, reply) -> {
            require("s_fixture".equals(id), "Retry applied to a different session.");
            applied.add(reply);
        });
        String title = ui.t("Retry failed turn", "重试失败轮次");
        String retry = ui.t("Retry", "重试");
        try {
            SessionModelInstrumentation.onMain(test, () -> {
                View action = controller.action("owner-fixture", "device-fixture", session, projection, true);
                require(action != null && action == controller.action("owner-fixture", "device-fixture", session, projection, true),
                        "A repeat state render rebuilt the same retry action.");
                require(action.performClick(), "The confirmation did not open.");
                require(controller.action("owner-fixture", "device-fixture", session, projection, false) == null,
                        "The retry action remained available with the execution machine offline.");
                require(!action.performClick() || sent.isEmpty(), "A stale action sent an unconfirmed retry.");
            });
            SessionModelInstrumentation.onMain(test, () ->
                    controller.action("owner-fixture", "device-fixture", session, projection, true).performClick());
            SessionModelInstrumentation.click(test, title, activity.getString(android.R.string.cancel));
            require(sent.isEmpty(), "Cancelling the confirmation sent a retry.");
            SessionModelInstrumentation.onMain(test, () ->
                    controller.action("owner-fixture", "device-fixture", session, projection, true).performClick());
            SessionModelInstrumentation.click(test, title, retry);
            require(sent.size() == 1 && applied.isEmpty(), "An unconfirmed or wrong-machine retry receipt was applied.");
            SessionModelInstrumentation.click(test, title, retry);
            require(sent.size() == 2 && applied.size() == 1, "Confirmed retry did not update the same session.");
        } finally {
            SessionModelInstrumentation.onMain(test, controller::dismiss);
        }
    }

    private static JSONObject projection(JSONObject session, JSONObject... runs) {
        JSONArray values = new JSONArray();
        for (JSONObject run : runs) values.put(run);
        return new JSONObject(Map.of("session", session, "runs", values));
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
