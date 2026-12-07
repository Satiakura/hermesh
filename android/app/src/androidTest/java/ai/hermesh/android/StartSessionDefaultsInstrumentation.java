package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.EditText;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static ai.hermesh.android.SessionModelInstrumentation.click;
import static ai.hermesh.android.SessionModelInstrumentation.clickSingleChoice;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** The real new-session form and recovery UI, with an isolated store and simulated bounded RPC. */
final class StartSessionDefaultsInstrumentation {
    private static final String OWNER = "o_ffffffffffffffffffffffff";
    private static final String DEVICE = "ffffffffffffffffffffffffffffffffffffffffffffffffffff";
    private static final String OTHER_DEVICE = "gggggggggggggggggggggggggggggggggggggggggggggggggggg";
    private static final String MACHINE_A = "m_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String MACHINE_B = "m_bbbbbbbbbbbbbbbbbbbbbbbb";

    static void run(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        String unique = "start-defaults-test-" + UUID.randomUUID();
        File retryDir = new File(activity.getCacheDir(), unique);
        SessionStartRecovery recovery = new SessionStartRecovery(retryDir);
        StartSessionDefaults defaults = new StartSessionDefaults(activity.getSharedPreferences(unique, Context.MODE_PRIVATE));
        StartProviderCache cache = new StartProviderCache(activity.getSharedPreferences(unique + "-catalogs", Context.MODE_PRIVATE));
        AtomicReference<String> device = new AtomicReference<>(DEVICE);
        AtomicReference<JSONObject> firstRequest = new AtomicReference<>();
        AtomicReference<JSONObject> accepted = new AtomicReference<>();
        AtomicReference<String> problem = new AtomicReference<>();
        JSONObject initialCatalog = catalog(false);
        AtomicReference<JSONObject> catalog = new AtomicReference<>(initialCatalog);
        StartSessionDialog dialog = new StartSessionDialog(activity, (op, details) -> problem.set(details), accepted::set,
                cache, recovery, defaults, (path, request, timeout) -> {
            if (path.endsWith("/GetStatus")) return object("ownerId", OWNER, "deviceKeyId", device.get());
            if (path.endsWith("/ListProvidersScoped") && OWNER.equals(request.optString("ownerId"))
                    && device.get().equals(request.optString("deviceKeyId"))) return catalog.get();
            if (!path.endsWith("/StartSessionScoped") || !OWNER.equals(request.optString("ownerId"))
                    || !DEVICE.equals(request.optString("deviceKeyId"))) {
                throw new IllegalArgumentException("Unexpected scoped start request: " + path);
            }
            JSONObject start = request.getJSONObject("request");
            if (firstRequest.compareAndSet(null, start)) {
                return object("session", object("sessionId", "wrong_receipt", "machineId", MACHINE_A, "projectId", "tz-target"));
            }
            if (!firstRequest.get().toString().equals(start.toString())) {
                throw new IllegalArgumentException("Recovery changed the original start");
            }
            return object("queuedOffline", true,
                    "session", object("sessionId", "queued_fixture", "machineId", MACHINE_B, "projectId", "tz-target"));
        });
        String title = ui.t("New coding session", "新建编码会话");
        String start = ui.t("Start", "开始");
        String recoveryTitle = ui.t("Unconfirmed session start", "会话创建结果待确认");
        String cancel = activity.getString(android.R.string.cancel);
        JSONObject online = world(DEVICE, false, true);
        try {
            onMain(test, () -> dialog.show(online));
            click(test, title, "Alpha fixture");
            click(test, ui.t("Execution machine", "执行机器"), "Beta fixture");
            click(test, title, "tz-other");
            click(test, ui.t("Project", "项目"), "tz-target");
            click(test, title, "Claude fixture");
            click(test, ui.t("Coding agent", "编码代理"), "Codex fixture");
            click(test, title, ui.t("Agent default", "代理默认模型") + " · Codex basic");
            click(test, ui.t("Model", "模型"), "Codex pro");
            click(test, title, "Balanced fixture");
            clickSingleChoice(test, ui.t("Reasoning effort", "推理强度"), "Intense fixture");
            click(test, title, ui.t("Ask before acting", "操作前先询问"));
            click(test, ui.t("Permission mode", "权限模式"), ui.t("Allow edits inside the workspace", "允许在工作区内编辑"));
            await(() -> {
                boolean[] edited = {false};
                onMain(test, () -> {
                    EditText prompt = (EditText) visible(title, null);
                    if (prompt == null) return;
                    prompt.setText("Private fake task");
                    edited[0] = true;
                });
                return edited[0];
            }, "Could not find the new-session prompt");
            click(test, title, start);
            see(test, recoveryTitle, recoveryTitle);
            check(defaults.load(OWNER, DEVICE).isEmpty(), "An unconfirmed receipt became a new default");
            click(test, recoveryTitle, ui.t("Retry same start", "重试原请求"));
            await(() -> accepted.get() != null, "Retry did not receive its queued acknowledgment");
            check(accepted.get().optBoolean("queuedOffline"), "Expected an offline acknowledgment");
            JSONObject original = firstRequest.get();
            check(MACHINE_B.equals(original.optString("machineId")) && "tz-target".equals(original.optString("projectId"))
                            && "RUNTIME_MODE_AUTO_EDITS".equals(original.optString("runtimeMode")),
                    "Fixture did not exercise a user-selected target and runtime");
            List<StartSessionDefaults.Choice> remembered = defaults.load(OWNER, DEVICE);
            check(remembered.size() == 1 && remembered.get(0).matches(MACHINE_B, "tz-target")
                    && "codex".equals(remembered.get(0).provider()) && "pro".equals(remembered.get(0).model())
                    && "intense".equals(remembered.get(0).effort()) && remembered.get(0).json().length() == 6,
                    "The accepted receipt did not keep exactly the safe choices");

            JSONObject offline = world(DEVICE, true, true);
            onMain(test, () -> dialog.show(offline));
            see(test, title, ui.t("Queue session", "排队创建"));
            see(test, title, "Beta fixture" + ui.t(" · Offline", " · 离线"));
            see(test, title, "tz-target");
            see(test, title, "Codex fixture");
            see(test, title, "Codex pro");
            see(test, title, "Intense fixture");
            see(test, title, ui.t("Ask before acting", "操作前先询问"));
            click(test, title, cancel);

            catalog.set(catalog(true));
            onMain(test, () -> dialog.show(online));
            see(test, title, "Beta fixture");
            see(test, title, "tz-target");
            see(test, title, ui.t("Agent default", "代理默认模型") + " · Codex basic");
            see(test, title, "Balanced fixture");
            click(test, title, cancel);

            JSONObject droppedProject = world(DEVICE, false, false);
            onMain(test, () -> dialog.show(droppedProject));
            see(test, title, ui.t("Temporary workspace", "临时工作区"));
            see(test, title, ui.t("The last machine or project is unavailable. Check the selected destination before starting.",
                    "上次使用的机器或项目不可用。开始前请检查当前选中的目标。"));
            click(test, title, cancel);

            device.set(OTHER_DEVICE);
            JSONObject differentDevice = world(OTHER_DEVICE, false, true);
            onMain(test, () -> dialog.show(differentDevice));
            see(test, title, "Alpha fixture");
            see(test, title, "ta");
            see(test, title, "Claude fixture");
            click(test, title, cancel);
            check(problem.get() == null, "Unexpected new-session error: " + problem.get());
            check(defaults.load(OWNER + "other", DEVICE).isEmpty() && defaults.load(OWNER, OTHER_DEVICE).isEmpty(),
                    "Choices leaked to a different workspace or device");
            check(defaults.eraseWorkspace(OWNER) && defaults.load(OWNER, DEVICE).isEmpty(),
                    "Workspace erasure did not clear its local defaults");
        } finally {
            onMain(test, dialog::close);
            recovery.eraseWorkspace(OWNER);
            if (retryDir.isDirectory()) retryDir.delete();
            activity.deleteSharedPreferences(unique);
            activity.deleteSharedPreferences(unique + "-catalogs");
        }
    }

    private static JSONObject world(String device, boolean betaOffline, boolean targetPresent) {
        JSONArray machines = new JSONArray()
                .put(object("machineId", MACHINE_A, "machineName", "Alpha fixture", "online", true))
                .put(object("machineId", MACHINE_B, "machineName", "Beta fixture", "online", !betaOffline));
        JSONArray projects = new JSONArray()
                .put(object("machineId", MACHINE_A, "projectId", "ta"))
                .put(object("machineId", MACHINE_B, "projectId", "tz-other"));
        if (targetPresent) projects.put(object("machineId", MACHINE_B, "projectId", "tz-target"));
        return object("status", object("ownerId", OWNER, "deviceKeyId", device, "relayConnected", true),
                "machines", machines, "projects", projects);
    }

    private static JSONObject catalog(boolean retireModel) throws Exception {
        JSONObject catalog = new JSONObject("""
                {"maxRuntimeMode":"RUNTIME_MODE_AUTO_EDITS","providers":[
                   {"instanceId":"claude","displayName":"Claude fixture","enabled":true,"installed":true,"authenticated":true},
                   {"instanceId":"codex","displayName":"Codex fixture","enabled":true,"installed":true,"authenticated":true,
                    "capabilities":{"supportedRuntimeModes":["RUNTIME_MODE_AUTO_EDITS"]},"models":[
                      {"slug":"basic","name":"Codex basic","isDefault":true,"optionDescriptors":[
                        {"id":"effort","role":"reasoning","type":"OPTION_DESCRIPTOR_TYPE_SELECT",
                         "choices":[{"id":"balanced","label":"Balanced fixture","isDefault":true}]}]},
                      {"slug":"pro","name":"Codex pro","optionDescriptors":[
                        {"id":"effort","role":"reasoning","type":"OPTION_DESCRIPTOR_TYPE_SELECT",
                         "choices":[{"id":"balanced","label":"Balanced fixture","isDefault":true},
                                    {"id":"intense","label":"Intense fixture"}]}]}]}
                ]}
                """);
        if (retireModel) catalog.getJSONArray("providers").getJSONObject(1).getJSONArray("models").remove(1);
        return catalog;
    }

    private static void see(Instrumentation test, String title, String label) {
        await(() -> {
            boolean[] found = {false};
            onMain(test, () -> found[0] = visible(title, label) != null);
            return found[0];
        }, "Could not see “" + label + "” in “" + title + "”");
    }

    private static View visible(String title, String label) {
        return WindowInspector.getGlobalWindowViews().stream().filter(v -> v.hasWindowFocus() && find(v, title) != null)
                .map(v -> find(v, label)).filter(v -> v != null).findFirst().orElse(null);
    }

    private static View find(View root, String label) {
        if (root.getVisibility() != View.VISIBLE) return null;
        if (label == null ? root instanceof EditText
                : root instanceof TextView text && label.contentEquals(text.getText())) return root;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = find(group.getChildAt(i), label);
                if (child != null) return child;
            }
        }
        return null;
    }

    private static void await(java.util.function.BooleanSupplier test, String description) {
        long deadline = SystemClock.uptimeMillis() + 5_000;
        while (!test.getAsBoolean()) {
            check(SystemClock.uptimeMillis() < deadline, description);
            SystemClock.sleep(35);
        }
    }

    private static JSONObject object(Object... entries) {
        Map<String, Object> values = new java.util.LinkedHashMap<>();
        for (int i = 0; i < entries.length; i += 2) values.put((String) entries[i], entries[i + 1]);
        return new JSONObject(values);
    }

    private static void check(boolean condition, String description) {
        if (!condition) throw new AssertionError("New Session defaults: " + description);
    }
}
