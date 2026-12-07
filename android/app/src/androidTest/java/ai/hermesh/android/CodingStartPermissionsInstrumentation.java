package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static ai.hermesh.android.HerModelKeyInstrumentation.await;
import static ai.hermesh.android.HerModelKeyInstrumentation.window;
import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.click;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Drives the new Coding Session form against an isolated catalog and scoped start receipt. */
final class CodingStartPermissionsInstrumentation {
    private static final String OWNER = "o_eeeeeeeeeeeeeeeeeeeeeeee";
    private static final String DEVICE = "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee";
    private static final String MACHINE = "m_eeeeeeeeeeeeeeeeeeeeeeee", PROJECT = "permissions-fixture";
    private static final String MAIN = "claude", OTHER = "codex";
    private static final String MAIN_LABEL = "Claude fixture", OTHER_LABEL = "Codex fixture";
    private static final String SUPERVISED = "RUNTIME_MODE_SUPERVISED", EDITS = "RUNTIME_MODE_AUTO_EDITS";
    private static final String SMART = "RUNTIME_MODE_AUTO", FULL = "RUNTIME_MODE_FULL_ACCESS";
    private static final String TASK = "Compare two synthetic fixture texts";

    static void run(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        String unique = "coding-start-permissions-fixture-" + UUID.randomUUID();
        File recoveryPath = new File(activity.getCacheDir(), unique);
        SessionStartRecovery recovery = new SessionStartRecovery(recoveryPath);
        StartSessionDefaults defaults = new StartSessionDefaults(activity.getSharedPreferences(unique, Context.MODE_PRIVATE));
        StartProviderCache cache = new StartProviderCache(activity.getSharedPreferences(unique + "-catalogs", Context.MODE_PRIVATE));
        AtomicReference<JSONObject> catalog = new AtomicReference<>(catalog(SMART));
        AtomicReference<String> unexpectedRpc = new AtomicReference<>();
        AtomicInteger reads = new AtomicInteger();
        List<JSONObject> starts = new CopyOnWriteArrayList<>();
        List<JSONObject> accepted = new CopyOnWriteArrayList<>();
        AtomicReference<Boolean> offline = new AtomicReference<>(false);
        StartSessionDialog dialog = new StartSessionDialog(activity, (op, error) -> {}, accepted::add,
                cache, recovery, defaults, (method, request, timeout) -> {
            if (method.endsWith("/GetStatus")) return status();
            JSONObject exact = request.optJSONObject("request");
            if (OWNER.equals(request.optString("ownerId")) && DEVICE.equals(request.optString("deviceKeyId"))
                    && exact != null && MACHINE.equals(exact.optString("machineId"))
                    && PROJECT.equals(exact.optString("projectId"))) {
                if (method.endsWith("/ListProvidersScoped")) {
                    reads.incrementAndGet();
                    return catalog.get();
                }
                if (method.endsWith("/StartSessionScoped")) {
                    starts.add(exact);
                    return fields("session", fields("machineId", MACHINE, "projectId", PROJECT,
                            "sessionId", "s_permissions_fixture_" + starts.size()), "queuedOffline", offline.get());
                }
            }
            unexpectedRpc.compareAndSet(null, method);
            throw new IllegalArgumentException("Unexpected fixture request: " + method);
        });
        String form = ui.t("New coding session", "新建编码会话");
        String permissions = ui.t("Permission mode", "权限模式");
        String ask = ui.t("Ask before acting", "操作前先询问");
        String edits = ui.t("Allow edits inside the workspace", "允许在工作区内编辑");
        String smart = ui.t("Smart Auto", "智能自动");
        String full = ui.t("Full Access", "完全访问");
        String start = ui.t("Start", "开始");
        String cancel = activity.getString(android.R.string.cancel);
        try {
            onMain(test, () -> dialog.show(world(true)));
            enabled(test, form, start, true);
            click(test, form, ask);
            enabled(test, permissions, edits, true);
            enabled(test, permissions, smart, true);
            enabled(test, permissions, full, false);
            click(test, permissions, smart);
            click(test, form, MAIN_LABEL);
            click(test, ui.t("Coding agent", "编码代理"), OTHER_LABEL);
            // The new provider advertises Smart Auto too; the previous grant still cannot follow.
            click(test, form, ask);
            enabled(test, permissions, smart, true);
            click(test, permissions, ask);
            click(test, form, OTHER_LABEL);
            click(test, ui.t("Coding agent", "编码代理"), MAIN_LABEL);
            click(test, form, ask);
            click(test, permissions, smart);
            int firstRead = reads.get();
            edit(test, form, TASK);
            click(test, form, start);
            verifyStart(test, starts, accepted, 1, SMART);
            require(reads.get() > firstRead, "Smart Auto must reload the exact live catalog before submitting.");

            for (String ceiling : new String[] {null, "RUNTIME_MODE_FUTURE_UNKNOWN"}) {
                catalog.set(catalog(ceiling));
                onMain(test, () -> dialog.show(world(true)));
                enabled(test, form, start, true);
                click(test, form, ask);
                enabled(test, permissions, ask, true);
                enabled(test, permissions, edits, false);
                enabled(test, permissions, smart, false);
                enabled(test, permissions, full, false);
                click(test, permissions, ask);
                click(test, form, cancel);
            }
            require(starts.size() == 1, "Permission selection cannot start a session.");

            catalog.set(catalog(FULL));
            onMain(test, () -> dialog.show(world(true)));
            enabled(test, form, start, true);
            click(test, form, MAIN_LABEL);
            click(test, ui.t("Coding agent", "编码代理"), OTHER_LABEL);
            click(test, form, ask);
            enabled(test, permissions, full, false);
            click(test, permissions, ask);
            click(test, form, OTHER_LABEL);
            click(test, ui.t("Coding agent", "编码代理"), MAIN_LABEL);
            click(test, form, ask);
            click(test, permissions, smart);
            click(test, form, smart);
            click(test, permissions, full);
            click(test, full, cancel);
            require(starts.size() == 1, "Cancelling Full Access cannot submit a session.");
            click(test, form, smart);
            click(test, permissions, full);
            click(test, full, ui.t("Use Full Access", "使用完全访问"));
            enabled(test, form, full, true);
            require(starts.size() == 1, "Confirming a choice cannot submit before clicking Start.");
            edit(test, form, TASK);
            click(test, form, start);
            verifyStart(test, starts, accepted, 2, FULL);

            // On a previously confirmed exact target, an old catalog may fill in the model only.
            offline.set(true);
            onMain(test, () -> dialog.show(world(false)));
            String queue = ui.t("Queue session", "排队创建");
            enabled(test, form, queue, true);
            click(test, form, ask);
            enabled(test, permissions, smart, false);
            enabled(test, permissions, full, false);
            click(test, permissions, ask);
            edit(test, form, TASK);
            click(test, form, queue);
            verifyStart(test, starts, accepted, 3, SUPERVISED);
            require(accepted.get(2).optBoolean("queuedOffline"), "Expected the offline queue path.");

            offline.set(false);
            onMain(test, () -> dialog.show(world(true)));
            enabled(test, form, start, true);
            click(test, form, ask);
            click(test, permissions, smart);
            int beforeReview = reads.get();
            catalog.set(catalog(EDITS));
            edit(test, form, TASK);
            click(test, form, start);
            await(test, () -> reads.get() > beforeReview, "the final permission recheck");
            enabled(test, form, start, true);
            onMain(test, () -> {
                EditText prompt = (EditText) find(window(form), view -> view instanceof EditText);
                require(prompt != null && TASK.contentEquals(prompt.getText()),
                        "A lower permission ceiling must preserve the unsent draft.");
            });
            require(starts.size() == 3 && accepted.size() == 3 && unexpectedRpc.get() == null,
                    "The permission downgrade sent a start or the form attempted an unrelated RPC: " + unexpectedRpc.get());
        } finally {
            onMain(test, dialog::close);
            recovery.eraseWorkspace(OWNER);
            if (recoveryPath.isDirectory()) recoveryPath.delete();
            activity.deleteSharedPreferences(unique);
            activity.deleteSharedPreferences(unique + "-catalogs");
        }
    }

    private static void verifyStart(Instrumentation test, List<JSONObject> starts, List<JSONObject> accepted,
                                    int number, String permission) {
        await(test, () -> accepted.size() == number, "acceptance of the exact scoped start");
        require(starts.size() == number, "Each explicit start must submit exactly one request.");
        JSONObject sent = starts.get(number - 1);
        JSONObject selection = sent.optJSONObject("modelSelection");
        require(permission.equals(sent.optString("runtimeMode")) && TASK.equals(sent.optString("initialPrompt"))
                        && selection != null && MAIN.equals(selection.optString("instanceId"))
                        && MACHINE.equals(sent.optString("machineId")) && PROJECT.equals(sent.optString("projectId"))
                        && "INTERACTION_MODE_CODE".equals(sent.optString("interactionMode"))
                        && !sent.optString("commandId").isEmpty(),
                "The start did not contain the exact chosen permission, provider, target, and draft.");
    }

    private static JSONObject catalog(String ceiling) throws Exception {
        JSONObject response = fields("providers", new JSONArray()
                .put(provider(MAIN, MAIN_LABEL, SUPERVISED, EDITS, SMART, FULL))
                .put(provider(OTHER, OTHER_LABEL, SUPERVISED, EDITS, SMART)));
        return ceiling == null ? response : response.put("maxRuntimeMode", ceiling);
    }

    private static JSONObject provider(String id, String label, String... modes) {
        JSONArray options = new JSONArray();
        for (String mode : modes) options.put(mode);
        return fields("instanceId", id, "displayName", label, "enabled", true, "installed", true,
                "authenticated", true, "capabilities", fields("supportedRuntimeModes", options));
    }

    private static JSONObject status() {
        return fields("ownerId", OWNER, "deviceKeyId", DEVICE, "relayConnected", true);
    }

    private static JSONObject world(boolean online) {
        return fields("status", status(), "machines", new JSONArray().put(
                        fields("machineId", MACHINE, "machineName", "Fixture computer", "online", online)),
                "projects", new JSONArray().put(fields("machineId", MACHINE, "projectId", PROJECT)));
    }

    private static void enabled(Instrumentation test, String title, String label, boolean expected) {
        await(test, () -> {
            View control = find(window(title), view -> view instanceof TextView text && label.contentEquals(text.getText()));
            return control != null && control.isEnabled() == expected;
        }, "the " + (expected ? "available" : "unavailable") + " control " + label);
    }

    private static void edit(Instrumentation test, String title, String value) {
        EditText prompt = await(test, () -> (EditText) find(window(title), view -> view instanceof EditText),
                "the initial prompt field");
        onMain(test, () -> prompt.setText(value));
    }

    private static View find(View root, Predicate<View> wanted) {
        if (root == null || !root.isShown()) return null;
        if (wanted.test(root)) return root;
        if (root instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View found = find(group.getChildAt(i), wanted);
            if (found != null) return found;
        }
        return null;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
