package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;
import static ai.hermesh.android.SessionModelInstrumentation.click;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import org.json.JSONArray;
import org.json.JSONObject;

final class SessionFailureRecoveryInstrumentation {
    private static final String OWNER = "fixture-owner", DEVICE = "fixture-device";
    private static final String MACHINE = "fixture-machine", SESSION = "fixture-session", FAILED = "run_failed";
    private static final String QUOTA = "FAILURE_KIND_QUOTA";
    private static final String PANEL = "Coding recovery fixture";
    private static final String DRAFT = "My unsent local draft";

    private record Call(String method, JSONObject request, BooleanSupplier current, SessionModelSettings.Result done) {}

    private SessionFailureRecoveryInstrumentation() {}

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        JSONObject project = json("projectId", "sample", "machineId", MACHINE, "agents", new JSONArray().put("alpha").put("beta"));
        JSONObject session = session(QUOTA);
        JSONObject compact = HermeshClient.compactCodingFailureRun(run(QUOTA));
        JSONObject projection = json("session", session, "codingFailureRun", compact);
        SessionFailureRecovery.Target target = SessionFailureRecovery.target(OWNER, DEVICE, session, projection, project);
        require(target != null && !compact.has("prompt") && !compact.has("attachments"),
                "Live failed run metadata was missing or included the user’s original text.");
        require(SessionFailureRecovery.target(OWNER, DEVICE, session("FAILURE_KIND_AUTH"),
                        json("session", session("FAILURE_KIND_AUTH"), "codingFailureRun",
                                HermeshClient.compactCodingFailureRun(run("FAILURE_KIND_AUTH"))), project) == null,
                "An authentication failure exposed coding recovery.");
        require(SessionFailureRecovery.target(OWNER, DEVICE, session, projection, new JSONObject()) == null,
                "Missing project restrictions should not expose recovery.");

        List<Call> calls = new ArrayList<>();
        List<JSONObject> applied = new ArrayList<>();
        AtomicReference<SessionFailureRecovery.Target> current = new AtomicReference<>(target);
        JSONObject catalog = json("providers", new JSONArray()
                .put(provider("alpha", "Old agent", true, "fixture-expired", "Old model"))
                .put(provider("beta", "Beta coding", true, "precise-model", "Precise model"))
                .put(provider("her", "Her", true, "her-model", "Her model"))
                .put(provider("unlisted", "Unlisted coding", true, "hidden-model", "Hidden model")));
        SessionFailureRecovery controller = new SessionFailureRecovery(activity, ui,
                (owner, device, method, request, authority, done) -> {
                    require(OWNER.equals(owner) && DEVICE.equals(device) && authority.getAsBoolean(),
                            "Coding method left its current workspace.");
                    calls.add(new Call(method, request, authority, done));
                    if ("ListProviders".equals(method)) done.complete(catalog, null);
                }, current::get, (id, reply) -> { require(SESSION.equals(id), "Wrong session applied."); applied.add(reply); });
        String action = ui.t("Try another agent", "试用其他编码代理");
        String pick = ui.t("Choose a recovery model", "选择继续任务的模型");
        String confirm = ui.t("Continue the failed turn?", "继续失败轮次？");
        String send = ui.t("Continue task", "继续任务");
        String chosen = "Beta coding · Precise model";
        AlertDialog[] parent = {null};
        EditText[] draft = {null};
        try {
            onMain(test, () -> {
                LinearLayout body = ui.column();
                draft[0] = ui.input("", true);
                draft[0].setText(DRAFT);
                ui.add(body, draft[0], MATCH, WRAP);
                View button = controller.action(project);
                require(button != null, "The live failed owner turn did not offer recovery.");
                ui.add(body, button, MATCH, WRAP);
                parent[0] = new AlertDialog.Builder(activity).setTitle(PANEL).setView(body).show();
            });
            click(test, PANEL, action);
            onMain(test, () -> {
                require(calls.size() == 1 && "ListProviders".equals(calls.get(0).method())
                                && calls.get(0).request().optBoolean("refresh")
                                && MACHINE.equals(calls.get(0).request().optString("machineId"))
                                && "sample".equals(calls.get(0).request().optString("projectId")),
                        "The offer did not request a fresh, scoped provider catalog.");
                View chooser = window(pick);
                require(chooser != null && text(chooser, "Old agent · Old model") == null
                                && text(chooser, "Her · Her model") == null
                                && text(chooser, "Unlisted coding · Hidden model") == null,
                        "Quota recovery offered the same agent, Her, or an unrelated project provider.");
            });
            click(test, pick, chosen);
            onMain(test, () -> require(hasText(window(confirm), text -> text.contains(chosen)
                            && text.contains(ui.t("summary", "会话摘要"))
                            && text.contains(ui.t("draft is kept", "草稿会保留"))),
                    "Confirmation did not name the provider or disclose the summary and preserved draft."));
            click(test, confirm, activity.getString(android.R.string.cancel));
            require(calls.size() == 1, "Cancel started a continuation.");

            click(test, PANEL, action);
            click(test, pick, chosen);
            onMain(test, () -> current.set(null));
            click(test, confirm, send);
            onMain(test, () -> {
                require(calls.size() == 2, "An outdated failure confirmation reached the execution machine.");
                controller.dismiss();
                current.set(target);
            });

            click(test, PANEL, action);
            click(test, pick, chosen);
            click(test, confirm, send);
            onMain(test, () -> {
                require(calls.size() == 4 && applied.isEmpty(), "Recovery submitted twice or applied before the receipt.");
                Call sent = calls.get(3);
                JSONObject request = sent.request();
                Set<String> keys = new java.util.HashSet<>();
                request.keys().forEachRemaining(keys::add);
                require(SessionFailureRecovery.APPLY.equals(sent.method())
                                && keys.equals(Set.of("machineId", "sessionId", "failedRunId",
                                    "expectedFailureKind", "locale", "modelSelection"))
                                && MACHINE.equals(request.optString("machineId")) && SESSION.equals(request.optString("sessionId"))
                                && FAILED.equals(request.optString("failedRunId")) && QUOTA.equals(request.optString("expectedFailureKind"))
                                && DRAFT.contentEquals(draft[0].getText()),
                        "Exact failure scope changed or the unsent draft leaked into the recovery request.");
                JSONObject selection = request.optJSONObject("modelSelection");
                require(selection != null && selection.length() == 2 && "beta".equals(selection.optString("instanceId"))
                                && "precise-model".equals(selection.optString("model")),
                        "Recovery included stale model options or picked another provider.");
                sent.done().complete(json("session", session, "run", json("sessionId", SESSION,
                        "runId", "run_accepted", "recoveryOfRunId", FAILED, "modelSelection", selection)), null);
                require(applied.size() == 1 && DRAFT.contentEquals(draft[0].getText()) && !sent.current().getAsBoolean(),
                        "The exact receipt did not settle once while preserving the current draft.");
            });
        } finally {
            onMain(test, () -> {
                controller.dismiss();
                if (parent[0] != null) parent[0].dismiss();
            });
        }
    }

    private static JSONObject provider(String instance, String name, boolean authenticated, String model, String title) {
        return json("instanceId", instance, "displayName", name, "driver", instance, "enabled", true, "installed", true,
                "authenticated", authenticated, "models", new JSONArray().put(json("slug", model, "name", title)),
                "capabilities", json("supportedRuntimeModes", new JSONArray().put("RUNTIME_MODE_SUPERVISED")));
    }

    private static JSONObject session(String failure) {
        return json("machineId", MACHINE, "sessionId", SESSION, "projectId", "sample", "status", "SESSION_STATUS_IDLE",
                "runtimeMode", "RUNTIME_MODE_SUPERVISED", "interactionMode", "INTERACTION_MODE_PLAN",
                "modelSelection", json("instanceId", "alpha", "model", "fixture-expired"),
                "progress", json("lastFailure", json("kind", failure)));
    }

    private static JSONObject run(String failure) {
        return json("sessionId", SESSION, "runId", FAILED, "ordinal", 3, "status", "RUN_STATUS_FAILED",
                "runtimeMode", "RUNTIME_MODE_SUPERVISED", "interactionMode", "INTERACTION_MODE_PLAN",
                "modelSelection", json("instanceId", "alpha", "model", "fixture-expired"),
                "author", json("kind", "ACTOR_KIND_OWNER", "id", OWNER),
                "failure", json("kind", failure), "prompt", "Do not project this previous prompt into recovery UI.",
                "attachments", new JSONArray().put(json("name", "private")));
    }

    private static JSONObject json(Object... pairs) {
        Map<String, Object> values = new java.util.LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) values.put((String) pairs[i], pairs[i + 1]);
        return new JSONObject(values);
    }

    private static View window(String title) {
        for (View root : WindowInspector.getGlobalWindowViews()) if (text(root, title) != null) return root;
        return null;
    }

    private static View text(View view, String label) {
        return hasText(view, value -> value.equals(label)) ? view : null;
    }

    private static boolean hasText(View view, java.util.function.Predicate<String> match) {
        if (view instanceof TextView text && match.test(text.getText().toString())) return true;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) if (hasText(group.getChildAt(i), match)) return true;
        }
        return false;
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
