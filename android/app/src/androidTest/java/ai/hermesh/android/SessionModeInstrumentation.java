package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class SessionModeInstrumentation {
    private static final String CODE = "INTERACTION_MODE_CODE";
    private static final String PLAN = "INTERACTION_MODE_PLAN";
    private static final String SUPERVISED = "RUNTIME_MODE_SUPERVISED";
    private static final String AUTO_EDITS = "RUNTIME_MODE_AUTO_EDITS";

    static void run(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        JSONObject session = new JSONObject(Map.of("sessionId", "s_fixture", "machineId", "m_fixture",
                "agent", "codex", "interactionMode", CODE, "runtimeMode", AUTO_EDITS,
                "effectiveRuntimeMode", AUTO_EDITS, "status", "SESSION_STATUS_RUNNING"));
        JSONObject planReceipt = new JSONObject(session.toString()).put("interactionMode", PLAN);
        JSONObject tightenedReceipt = new JSONObject(planReceipt.toString()).put("runtimeMode", SUPERVISED)
                .put("effectiveRuntimeMode", SUPERVISED);
        require(SessionModeSettings.changeRequest(session, CODE, false, "unchanged") == null,
                "Untouched modes would send a request.");
        require(!SessionModeSettings.eligible(new JSONObject(session.toString()).put("agent", "her"))
                        && !SessionModeSettings.eligible(new JSONObject(session.toString()).put("status", "SESSION_STATUS_ARCHIVED")),
                "Her and archived sessions became editable.");
        require(SessionModeSettings.changeRequest(new JSONObject(session.toString()).put("queuedRunCount", 1),
                        PLAN, true, "queued") == null,
                "Older queued messages could later restore their original modes.");
        JSONObject both = SessionModeSettings.changeRequest(session, PLAN, true, "positive");
        require(both != null && SUPERVISED.equals(both.optString("runtimeMode"))
                        && PLAN.equals(both.optString("interactionMode")) && both.length() == 5,
                "Bundled requests must still carry only the two explicit changes.");
        require(!SessionModeSettings.confirmed(session, both, new JSONObject(Map.of(
                        "session", new JSONObject(tightenedReceipt.toString()).put("machineId", "another"))))
                        && !SessionModeSettings.confirmed(session, both, new JSONObject(Map.of(
                        "session", new JSONObject(tightenedReceipt.toString()).put("effectiveRuntimeMode", AUTO_EDITS)))),
                "A different machine or unconfirmed permissions were accepted.");

        List<JSONObject> sent = new ArrayList<>(), confirmed = new ArrayList<>();
        SessionModeSettings settings = new SessionModeSettings(activity, ui, (owner, device, method, request, result) -> {
            require("owner-fixture".equals(owner) && "device-fixture".equals(device) && "UpdateSessionMode".equals(method),
                    "Mode update lost its trusted profile or used an unrestricted method.");
            require("s_fixture".equals(request.optString("sessionId"))
                            && "m_fixture".equals(request.optString("machineId")) && !request.optString("commandId").isEmpty(),
                    "Mode update lost its exact request target.");
            sent.add(request);
            switch (sent.size()) {
                case 1 -> result.complete(new JSONObject(Map.of("session", planReceipt, "transitionApplied", "queued_offline")), null);
                case 2 -> result.complete(new JSONObject(Map.of("session", planReceipt)), null);
                case 3 -> result.complete(new JSONObject(Map.of("session", tightenedReceipt)), null);
                default -> throw new AssertionError("The dialog sent an unexpected update.");
            }
        }, (id, reply) -> {
            require("s_fixture".equals(id), "Model result went to another session.");
            confirmed.add(reply);
        });
        String title = ui.t("Session mode", "会话模式");
        String save = ui.t("Save", "保存");
        try {
            SessionModelInstrumentation.onMain(test, () -> settings.show("owner-fixture", "device-fixture", session));
            SessionModelInstrumentation.click(test, title, ui.t("Plan", "规划"));
            require(sent.isEmpty(), "Picking Plan saved before the user confirmed.");
            SessionModelInstrumentation.click(test, title, save);
            require(sent.size() == 1 && confirmed.isEmpty() && PLAN.equals(sent.get(0).optString("interactionMode"))
                            && !sent.get(0).has("runtimeMode"),
                    "Plan implicitly changed permissions or a queued result was treated as confirmed.");
            SessionModelInstrumentation.click(test, title, save);
            require(sent.size() == 2 && confirmed.size() == 1
                            && sent.get(0).optString("commandId").equals(sent.get(1).optString("commandId")),
                    "Explicit retry must use the original command and wait for confirmation.");

            SessionModelInstrumentation.onMain(test, () -> settings.show("owner-fixture", "device-fixture", planReceipt));
            SessionModelInstrumentation.click(test, title, ui.t("Ask before acting", "操作前先询问"));
            SessionModelInstrumentation.click(test, title, save);
            require(sent.size() == 3 && confirmed.size() == 2 && SUPERVISED.equals(sent.get(2).optString("runtimeMode"))
                            && !sent.get(2).has("interactionMode"),
                    "Permission tightening changed the current Plan mode.");
        } finally {
            SessionModelInstrumentation.onMain(test, settings::dismiss);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
