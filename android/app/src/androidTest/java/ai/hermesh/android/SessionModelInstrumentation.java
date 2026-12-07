package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.AdapterView;
import android.widget.CompoundButton;
import android.widget.ListView;
import android.widget.RadioButton;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/** Drives the real Android dialog with a scoped fake owner and verifies its exact requests. */
final class SessionModelInstrumentation {
    static void run(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        JSONObject session = new JSONObject("""
                {"sessionId":"s_fixture","machineId":"m_fixture","projectId":"docs","agent":"codex",
                 "status":"SESSION_STATUS_RUNNING","activeRunId":"active","activeDaemonCount":1,
                 "progress":{"turnCount":3},"activeProviderSessionId":"bound-provider",
                 "modelSelection":{"instanceId":"codex","model":"fast","options":{
                     "effort":{"stringValue":"medium"},"fastMode":{"boolValue":false}}}}
                """);
        JSONObject projection = new JSONObject("""
                {"runs":[
                   {"status":"RUN_STATUS_COMPLETED","modelSelection":{"instanceId":"codex"}},
                   {"status":"RUN_STATUS_QUEUED","modelSelection":{"instanceId":"claude"}}]}
                """).put("session", session);
        JSONObject project = new JSONObject("""
                {"machineId":"m_fixture","projectId":"docs","agents":["codex","claude"]}
                """);
        JSONObject catalog = new JSONObject("""
                {"providers":[
                   {"instanceId":"codex","driver":"codex","displayName":"Codex fixture","enabled":true,
                    "installed":true,"authenticated":true,"models":[
                       {"slug":"fast","name":"Fast model","isDefault":true,"optionDescriptors":[
                         {"id":"effort","type":"OPTION_DESCRIPTOR_TYPE_SELECT","role":"reasoning","choices":[
                             {"id":"medium","label":"Medium fixture","isDefault":true},{"id":"high","label":"High fixture"}]},
                         {"id":"fastMode","type":"OPTION_DESCRIPTOR_TYPE_BOOLEAN","currentValue":{"boolValue":false}}]},
                       {"slug":"pro","name":"Pro model","optionDescriptors":[
                         {"id":"effort","type":"OPTION_DESCRIPTOR_TYPE_SELECT","role":"reasoning","choices":[
                             {"id":"medium","label":"Medium fixture","isDefault":true},{"id":"high","label":"High fixture"}]},
                         {"id":"fastMode","type":"OPTION_DESCRIPTOR_TYPE_BOOLEAN","currentValue":{"boolValue":false}}]}]},
                   {"instanceId":"claude","driver":"claude","displayName":"Claude fixture","enabled":true,
                    "installed":true,"authenticated":true,"models":[{"slug":"claude-fixture","name":"Claude model"}]},
                   {"instanceId":"other","enabled":true,"installed":true,"authenticated":true,
                    "models":[{"slug":"other-fixture","name":"Project-excluded model"}]}]}
                """);

        List<JSONObject> updates = new ArrayList<>(), applied = new ArrayList<>();
        boolean[] queued = {false};
        SessionModelSettings settings = new SessionModelSettings(activity, ui, (owner, device, method, request, result) -> {
            require("owner-fixture".equals(owner) && "device-fixture".equals(device), "Wrong trusted profile.");
            if ("ListProviders".equals(method)) {
                require("m_fixture".equals(request.optString("machineId")) && "docs".equals(request.optString("projectId")),
                        "The catalog was requested for another target.");
                result.complete(catalog, null);
            } else {
                require("UpdateSession".equals(method) && "m_fixture".equals(request.optString("machineId"))
                                && "s_fixture".equals(request.optString("sessionId")) && !request.optString("commandId").isBlank()
                                && request.length() == 4,
                        "Save must send only exact target, command ID and model selection.");
                updates.add(request);
                JSONObject receipt = queued[0] ? new JSONObject(Map.of("session", session, "transitionApplied", "queued_offline"))
                        : new JSONObject(Map.of("session", new JSONObject(Map.of(
                            "sessionId", "s_fixture", "machineId", "m_fixture", "modelSelection", request.optJSONObject("modelSelection")))));
                result.complete(receipt, null);
            }
        }, (id, reply) -> {
            require("s_fixture".equals(id) && reply != null, "Wrong session received the update.");
            applied.add(reply);
        });
        String formTitle = ui.t("Model and reasoning", "模型与推理");
        String modelTitle = ui.t("Model", "模型");
        String effortTitle = ui.t("Reasoning effort", "推理强度");
        String agentTitle = ui.t("Coding agent", "编码代理");
        String switchTitle = ui.t("Switch to ", "切换至 ") + "Claude fixture?";
        try {
            onMain(test, () -> settings.show("owner-fixture", "device-fixture", session, projection, project));
            click(test, formTitle, "Fast model");
            click(test, modelTitle, "Pro model");
            click(test, formTitle, "Medium fixture");
            clickSingleChoice(test, effortTitle, "High fixture");
            click(test, formTitle, ui.t("Save", "保存"));
            require(updates.size() == 1 && applied.size() == 1, "Same-agent model update did not apply.");
            JSONObject choice = updates.get(0).getJSONObject("modelSelection");
            JSONObject options = choice.getJSONObject("options");
            require("pro".equals(choice.getString("model")) && "high".equals(options.getJSONObject("effort").getString("stringValue"))
                            && !options.getJSONObject("fastMode").getBoolean("boolValue"),
                    "Model/effort did not retain the other typed setting.");

            String cancel = activity.getString(android.R.string.cancel);
            queued[0] = true;
            onMain(test, () -> settings.show("owner-fixture", "device-fixture", session, projection, project));
            click(test, formTitle, "Codex fixture");
            click(test, agentTitle, "Claude fixture");
            click(test, formTitle, ui.t("Save", "保存"));
            require(updates.size() == 1, "Switching a conversation's agent must first ask for confirmation.");
            click(test, switchTitle, cancel);
            require(updates.size() == 1, "Cancelling the provider-switch warning sent an update.");
            click(test, formTitle, ui.t("Save", "保存"));
            click(test, switchTitle, ui.t("Switch agent", "切换代理"));
            require(updates.size() == 2, "Confirmed provider transition did not send one update; count=" + updates.size());
            require(applied.size() == 1, "An offline queued update was applied optimistically; count=" + applied.size());
            String target = updates.get(1).getJSONObject("modelSelection").getString("instanceId");
            require("claude".equals(target), "Confirmed provider transition chose " + target + " instead of Claude.");
        } finally {
            onMain(test, settings::dismiss);
        }
    }

    static void click(Instrumentation test, String title, String label) {
        long deadline = SystemClock.uptimeMillis() + 4000;
        do {
            boolean[] clicked = {false};
            onMain(test, () -> {
                View target = WindowInspector.getGlobalWindowViews().stream()
                        .filter(v -> v.hasWindowFocus() && find(v, title) != null)
                        .map(v -> find(v, label)).filter(v -> v != null).findFirst().orElse(null);
                if (target == null) return;
                while (!target.isClickable() && target.getParent() instanceof View parent) {
                    if (parent instanceof AdapterView<?> list) {
                        int position = list.getPositionForView(target);
                        if (position != AdapterView.INVALID_POSITION) {
                            clicked[0] = list.performItemClick(target, position, list.getItemIdAtPosition(position));
                            return;
                        }
                    }
                    target = parent;
                }
                if (!target.isEnabled()) return;
                if (target instanceof CompoundButton toggle) {
                    // A native control can toggle without an OnClickListener, in which case
                    // performClick may return false even though the selection took effect.
                    boolean before = toggle.isChecked();
                    clicked[0] = toggle.performClick() || before != toggle.isChecked()
                            || (toggle instanceof RadioButton && toggle.isChecked());
                } else {
                    clicked[0] = target.performClick();
                }
            });
            if (clicked[0]) {
                // Platform AlertDialog buttons post their selection and dismissal handlers.
                test.waitForIdleSync();
                return;
            }
            SystemClock.sleep(40);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Could not open control “" + label + "” in “" + title + "”.");
    }

    static void clickSingleChoice(Instrumentation test, String title, String label) {
        long deadline = SystemClock.uptimeMillis() + 4_000;
        ListView[] scrolled = {null};
        boolean[] sawList = {false}, sawChoice = {false};
        do {
            boolean[] clicked = {false};
            onMain(test, () -> {
                ListView list = WindowInspector.getGlobalWindowViews().stream()
                        .filter(window -> window.hasWindowFocus() && find(window, title) != null)
                        .map(SessionModelInstrumentation::singleChoiceList).filter(view -> view != null).findFirst().orElse(null);
                if (list == null || list.getAdapter() == null) return;
                sawList[0] = true;
                var adapter = list.getAdapter();
                for (int position = 0; position < adapter.getCount(); position++) {
                    if (!(adapter.getItem(position) instanceof CharSequence text) || !label.contentEquals(text)) continue;
                    sawChoice[0] = true;
                    if (!adapter.isEnabled(position)) return;
                    View row = list.getChildAt(position - list.getFirstVisiblePosition());
                    if (row == null || !row.isAttachedToWindow() || !row.isLaidOut() || !row.isShown()
                            || list.getPositionForView(row) != position || find(row, label) == null) {
                        if (scrolled[0] != list) {
                            list.setSelection(position);
                            scrolled[0] = list;
                        }
                        return;
                    }
                    clicked[0] = list.performItemClick(row, position, adapter.getItemId(position));
                    return;
                }
            });
            if (clicked[0]) {
                test.waitForIdleSync();
                return;
            }
            SystemClock.sleep(40);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError(!sawList[0] ? "Single-choice dialog did not mount: " + title
                : !sawChoice[0] ? "No adapter choice “" + label + "” in “" + title + "”."
                : "Could not activate mounted choice “" + label + "” in “" + title + "”.");
    }

    private static ListView singleChoiceList(View view) {
        if (!view.isShown()) return null;
        if (view instanceof ListView list && list.getChoiceMode() == ListView.CHOICE_MODE_SINGLE) return list;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                ListView found = singleChoiceList(group.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    private static View find(View root, String label) {
        if (root.getVisibility() != View.VISIBLE) return null;
        if (root instanceof TextView view && label.contentEquals(view.getText())) return view;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = find(group.getChildAt(i), label);
                if (child != null) return child;
            }
        }
        return null;
    }

    static void onMain(Instrumentation test, Runnable operation) {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        test.runOnMainSync(() -> {
            try { operation.run(); } catch (Throwable error) { failure.set(error); }
        });
        if (failure.get() != null) throw new AssertionError("Session settings fixture failed", failure.get());
    }

    private static void require(boolean condition, String problem) {
        if (!condition) throw new AssertionError(problem);
    }
}
