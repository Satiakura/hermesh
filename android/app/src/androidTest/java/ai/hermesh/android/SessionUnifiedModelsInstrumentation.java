package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.click;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** The real New Session and existing Session Model dialogs select the provider and slug together. */
final class SessionUnifiedModelsInstrumentation {
    private static final String OWNER = "o_dddddddddddddddddddddddd";
    private static final String DEVICE = "dddddddddddddddddddddddddddddddddddddddddddddddddddd";
    private static final String MACHINE = "m_dddddddddddddddddddddddd";
    private static final String PROJECT = "fixture-project";
    private static final String CLAUDE = "Claude fixture", CODEX = "Codex fixture", SHARED = "Same model name";

    static void verify(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        String pickerTitle = ui.t("Model", "模型");
        String cancel = activity.getString(android.R.string.cancel);
        String agentDefault = ui.t("Agent default", "代理默认模型") + " · " + SHARED;
        JSONObject enabled = fields("enabled", true, "installed", true, "authenticated", true);
        JSONObject catalog = fields("providers", new JSONArray()
                .put(provider(enabled, "claude", CLAUDE,
                        models(fields("slug", "shared", "name", SHARED, "shortName", "claude-alias", "isDefault", true,
                                "optionDescriptors", flags("originalOnly", false)))))
                .put(provider(enabled, "codex", CODEX,
                        models(fields("slug", "baseline", "name", "Codex default model", "isDefault", true),
                                fields("slug", "shared", "name", SHARED, "shortName", "needle-alias",
                                        "optionDescriptors", flags("newOnly", true)))))
                .put(provider(enabled, "gemini", "Excluded fixture",
                        models(fields("slug", "shared", "name", "Excluded model"))))
                .put(provider(fields("enabled", true, "installed", true, "authenticated", false), "cursor",
                        "Signed out fixture", models(fields("slug", "shared", "name", "Signed out model")))));
        JSONObject project = fields("machineId", MACHINE, "projectId", PROJECT,
                "agents", new JSONArray().put("claude").put("codex").put("cursor"));

        // New Session uses the actual bounded offline catalog, including model short names, without a direct network read.
        String seed = "unified-model-fixture-" + UUID.randomUUID();
        File recoveryDir = new File(activity.getCacheDir(), seed);
        SessionStartRecovery recovery = new SessionStartRecovery(recoveryDir);
        StartProviderCache cache = new StartProviderCache(activity.getSharedPreferences(seed + "-cache", Context.MODE_PRIVATE));
        cache.save(OWNER, DEVICE, MACHINE, PROJECT, catalog);
        JSONObject status = fields("ownerId", OWNER, "deviceKeyId", DEVICE);
        JSONObject offline = fields("status", status, "machines", new JSONArray().put(fields("machineId", MACHINE,
                "machineName", "Model fixture computer", "online", false)), "projects", new JSONArray().put(project));
        AtomicReference<JSONObject> start = new AtomicReference<>(), accepted = new AtomicReference<>();
        AtomicReference<String> failure = new AtomicReference<>();
        AtomicReference<String> unexpectedRpc = new AtomicReference<>();
        StartSessionDialog newSession = new StartSessionDialog(activity, (op, error) -> failure.set(error), accepted::set,
                cache, recovery, new StartSessionDefaults(activity.getSharedPreferences(seed, Context.MODE_PRIVATE)),
                (path, body, timeout) -> {
                    if (path.endsWith("/GetStatus")) return status;
                    JSONObject request = body.optJSONObject("request");
                    boolean workspace = OWNER.equals(body.optString("ownerId")) && DEVICE.equals(body.optString("deviceKeyId"));
                    boolean target = request != null && MACHINE.equals(request.optString("machineId"))
                            && PROJECT.equals(request.optString("projectId"));
                    if (path.endsWith("/StartSessionScoped") && workspace && target && start.compareAndSet(null, request)) {
                        return fields("queuedOffline", true, "session", fields("sessionId", "s_model_new",
                                "machineId", MACHINE, "projectId", PROJECT));
                    }
                    String detail = "Unexpected offline New Session RPC " + path + " (workspace matches=" + workspace
                            + ", target matches=" + target + ", refresh=" + (request == null ? null : request.opt("refresh"))
                            + ", start already recorded=" + (start.get() != null) + ")";
                    unexpectedRpc.compareAndSet(null, detail);
                    throw new IOException(detail);
                });
        try {
            String title = ui.t("New coding session", "新建编码会话");
            onMain(test, () -> newSession.show(offline));
            click(test, title, agentDefault);
            filter(test, pickerTitle, "shared", 2);
            filter(test, pickerTitle, "needle-alias", 1);
            click(test, pickerTitle, SHARED);
            inDialog(test, title, window -> find(window, EditText.class) != null,
                    window -> find(window, EditText.class).setText("Fixture user draft"), "editing the prompt");
            check(start.get() == null, "Selecting an offline model dispatched a session");
            click(test, title, ui.t("Queue session", "排队创建"));
            long deadline = SystemClock.uptimeMillis() + 4_000;
            while (accepted.get() == null && failure.get() == null && unexpectedRpc.get() == null
                    && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(35);
            check(unexpectedRpc.get() == null, unexpectedRpc.get());
            check(accepted.get() != null && accepted.get().optBoolean("queuedOffline"), "No exact offline start: " + failure.get());
            assertSelection(start.get().getJSONObject("modelSelection"));
        } catch (AssertionError uiFailure) {
            String detail = unexpectedRpc.get();
            if (detail != null && !detail.equals(uiFailure.getMessage())) throw new AssertionError(detail, uiFailure);
            throw uiFailure;
        } finally {
            onMain(test, newSession::close);
            recovery.eraseWorkspace(OWNER);
            if (recoveryDir.isDirectory()) recoveryDir.delete();
            activity.deleteSharedPreferences(seed);
            activity.deleteSharedPreferences(seed + "-cache");
        }

        // Both providers expose the SAME model slug; only the provider should differ here.
        JSONObject session = fields("machineId", MACHINE, "projectId", PROJECT, "sessionId", "s_model_existing",
                "agent", "claude", "progress", fields("turnCount", "2"),
                "modelSelection", fields("instanceId", "claude", "model", "shared",
                        "options", fields("originalOnly", fields("boolValue", false))));
        AtomicReference<JSONObject> update = new AtomicReference<>(), applied = new AtomicReference<>();
        SessionModelSettings existing = new SessionModelSettings(activity, ui, (owner, device, method, body, result) -> {
            check(OWNER.equals(owner) && DEVICE.equals(device) && MACHINE.equals(body.optString("machineId")),
                    "Existing model settings used another workspace or machine");
            if ("ListProviders".equals(method)) {
                check(PROJECT.equals(body.optString("projectId")), "Existing picker loaded unrelated project models");
                result.complete(catalog, null);
            } else {
                check("UpdateSession".equals(method) && "s_model_existing".equals(body.optString("sessionId"))
                        && update.compareAndSet(null, body.optJSONObject("modelSelection")), "Unexpected or duplicate update");
                result.complete(fields("session", fields("machineId", MACHINE, "sessionId", "s_model_existing",
                        "modelSelection", update.get())), null);
            }
        }, (id, result) -> applied.set(result));
        try {
            String title = ui.t("Model and reasoning", "模型与推理");
            onMain(test, () -> existing.show(OWNER, DEVICE, session, new JSONObject(), project));
            click(test, title, SHARED);
            filter(test, pickerTitle, "Excluded", 0);
            filter(test, pickerTitle, "Signed out", 0);
            filter(test, pickerTitle, CODEX, 2);
            click(test, pickerTitle, cancel);
            check(update.get() == null, "Cancelling the model picker sent an update");

            click(test, title, SHARED);
            filter(test, pickerTitle, "needle-alias", 1);
            click(test, pickerTitle, SHARED);
            String save = ui.t("Save", "保存");
            String switchTitle = ui.t("Switch to ", "切换至 ") + CODEX + "?";
            check(update.get() == null, "Selecting an exact model applied it without saving");
            click(test, title, save);
            click(test, switchTitle, cancel);
            check(update.get() == null, "Cancelling provider confirmation changed the existing session");
            click(test, title, save);
            click(test, switchTitle, ui.t("Switch agent", "切换代理"));
            check(applied.get() != null, "Explicitly saved cross-provider change was not applied");
            assertSelection(update.get());
        } finally {
            onMain(test, existing::dismiss);
        }
    }

    private static JSONObject provider(JSONObject flags, String id, String label, JSONArray entries) {
        return fields("instanceId", id, "displayName", label, "models", entries,
                "enabled", flags.optBoolean("enabled"), "installed", flags.optBoolean("installed"),
                "authenticated", flags.optBoolean("authenticated"));
    }

    private static JSONArray models(JSONObject... entries) {
        JSONArray models = new JSONArray();
        for (JSONObject entry : entries) models.put(entry);
        return models;
    }

    private static JSONArray flags(String id, boolean value) {
        return new JSONArray().put(fields("id", id, "type", "OPTION_DESCRIPTOR_TYPE_BOOLEAN",
                "currentValue", fields("boolValue", value)));
    }

    private static void assertSelection(JSONObject selection) {
        JSONObject options = selection == null ? null : selection.optJSONObject("options");
        check(options != null && "codex".equals(selection.optString("instanceId"))
                && "shared".equals(selection.optString("model"))
                && options.length() == 1 && options.optJSONObject("newOnly").optBoolean("boolValue"),
                "Duplicate catalog slug was not submitted with its exact provider and typed options");
    }

    private static void filter(Instrumentation test, String title, String query, int expected) {
        inDialog(test, title, window -> find(window, EditText.class) != null && find(window, ListView.class) != null, window -> {
            find(window, EditText.class).setText(query);
            ListView results = find(window, ListView.class);
            int choices = 0, headings = 0;
            for (int i = 0; i < results.getCount(); i++) {
                if (results.getAdapter().isEnabled(i)) choices++;
                else headings++;
            }
            check(choices == expected && (expected == 0 ? headings == 0 : headings > 0),
                    "Unexpected visible choices or provider headings for " + query);
        }, "filtering “" + query + "”");
        test.waitForIdleSync();
    }

    private static void inDialog(Instrumentation test, String title, Predicate<View> ready, Consumer<View> operation,
                                 String action) {
        // Showing/dismissing Dialog windows goes through WindowManager. The UI thread can be idle
        // before the system grants focus; wait for the real widget tree as well as the title.
        long deadline = SystemClock.uptimeMillis() + 4_000;
        do {
            boolean[] ran = {false};
            onMain(test, () -> {
                View window = WindowInspector.getGlobalWindowViews().stream()
                        .filter(v -> v.hasWindowFocus() && ready.test(v) && hasTitle(v, title))
                        .findFirst().orElse(null);
                if (window == null) return;
                operation.accept(window);
                ran[0] = true;
            });
            if (ran[0]) return;
            SystemClock.sleep(35);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Expected mounted dialog “" + title + "” before " + action);
    }

    private static boolean hasTitle(View view, String title) {
        if (view instanceof TextView text && title.contentEquals(text.getText())) return true;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) if (hasTitle(group.getChildAt(i), title)) return true;
        }
        return false;
    }

    private static <T extends View> T find(View view, Class<T> type) {
        if (type.isInstance(view)) return type.cast(view);
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                T child = find(group.getChildAt(i), type);
                if (child != null) return child;
            }
        }
        return null;
    }

    private static void check(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
}
