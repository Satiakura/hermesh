package ai.hermesh.android;

import static ai.hermesh.android.SessionModelInstrumentation.click;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;

/** Drives the actual approval and local deferral dialogs without sending a grant mutation. */
final class AgentPairingDeferralInstrumentation {
    private static final String CODE = "A12B-C3DM-987Z";
    private static final String OTHER_CODE = "A12C-C3DM-987Z";
    private static final String LABEL = "Fixture agent";
    private static final String OTHER_LABEL = "Other fixture request";
    private static final String SUBJECT = "c_" + "a".repeat(24);

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        String title = ui.t("Agent grants", "智能体授权");
        String review = ui.t("Approve ", "批准 ") + LABEL;
        String row = ui.t("Review ", "审查 ") + LABEL;
        String otherRow = ui.t("Review ", "审查 ") + OTHER_LABEL;
        String confirmation = ui.t("Put off this pairing request?", "暂缓处理这条配对请求？");
        String explanation = ui.t("Hide this request on this device. Its approval status stays the same. Enter the same pairing code or open its link to review it again.",
                "仅在此设备上隐藏该请求，审批状态不变。重新输入同一配对码或打开对应链接即可再次查看。");
        String putOff = PairingDeferrals.action(ui);
        String putOffHere = ui.t("Put off here", "在此设备上暂缓");
        String cancel = activity.getString(android.R.string.cancel);

        JSONObject status = new JSONObject(Map.of("ownerId", "o_" + "b".repeat(24),
                "deviceKeyId", "c".repeat(52), "relayUrl", "https://relay.example.invalid",
                "initialized", true, "relayConnected", true));
        PairingApprovalScan.Scope scope = PairingApprovalScan.Scope.from(status);
        String expiry = Instant.now().plusSeconds(600).toString();
        JSONObject agent = request(CODE, LABEL, expiry);
        JSONObject sibling = request(OTHER_CODE, OTHER_LABEL, expiry);
        JSONObject world = new JSONObject(Map.of("status", status, "pairings", new JSONArray(List.of(agent, sibling))));
        PairingDeferrals deferrals = new PairingDeferrals();
        BiPredicate<PairingApprovalScan.Scope, JSONObject> defer = (selected, details) -> {
            require(scope.equals(selected), "Deferral changed the selected workspace");
            return deferrals.putOff(selected, details);
        };

        JSONObject machine = new JSONObject(Map.of("machineId", "m_" + "d".repeat(24), "machineName", "Build box",
                "online", true, "status", new JSONObject(Map.of("agents", new JSONArray(List.of(
                        new JSONObject(Map.of("name", "codex", "available", true, "loggedIn", true))))))));
        boolean[] noMachines = {false};
        GrantsPage.Rpc rpc = (method, input, done) -> {
            require("ListMachines".equals(method), "Deferral sent an unexpected RPC: " + method);
            done.complete(new JSONObject(Map.of("machines", noMachines[0]
                    ? new JSONArray() : new JSONArray(List.of(machine)))), null);
        };
        GrantsPage[] page = {null};
        try {
            onMain(test, () -> page[0] = GrantsPage.open(activity, world, rpc, () -> world,
                    ignored -> { throw new AssertionError("Deferral approved a grant"); }, deferrals, defer));
            click(test, title, row);
            await(test, "Approval should offer the neutral deferral action",
                    () -> neutral(window(review), putOff));
            click(test, review, putOff);
            await(test, "Confirmation must explain that approval stays unchanged",
                    () -> shown(window(confirmation), explanation) && !deferrals.hidden(scope, agent));
            click(test, confirmation, cancel);
            await(test, "Cancel should keep the pairing request",
                    () -> window(confirmation) == null && shown(window(title), row) && !deferrals.hidden(scope, agent));
            boolean[] stillReviewing = {false};
            onMain(test, () -> stillReviewing[0] = window(review) != null);
            if (!stillReviewing[0]) click(test, title, row);
            click(test, review, putOff);
            click(test, confirmation, putOffHere);
            await(test, "Deferral should remove only the selected request from Agent grants",
                    () -> window(review) == null && window(confirmation) == null
                            && !shown(window(title), row) && shown(window(title), otherRow)
                            && deferrals.hidden(scope, agent) && !deferrals.hidden(scope, sibling));

            onMain(test, () -> {
                JSONObject wrong = PairingApprovalScan.details(CODE, new JSONObject(Map.of("details", sibling)));
                require(wrong == null && !deferrals.reopen(scope, wrong) && deferrals.hidden(scope, agent),
                        "A different pairing lookup restored the deferred request");
                JSONObject exact = PairingApprovalScan.details(CODE, new JSONObject(Map.of("details", agent)));
                require(deferrals.reopen(scope, exact), "Looking up the exact request should restore it");
                page[0].dismiss();
                page[0] = GrantsPage.open(activity, world, rpc, () -> world,
                        ignored -> { throw new AssertionError("Restoring a request approved it"); }, deferrals, defer);
            });
            await(test, "Restored request should be back in Agent grants",
                    () -> shown(window(title), row) && shown(window(title), otherRow));
            onMain(test, () -> {
                page[0].dismiss();
                noMachines[0] = true;
                page[0] = GrantsPage.review(activity, world, agent, rpc, () -> world,
                        ignored -> { throw new AssertionError("Deferral approved a grant"); }, deferrals, defer);
            });
            await(test, "Direct review should offer deferral even without an eligible machine",
                    () -> neutral(window(review), putOff));
            click(test, review, putOff);
            click(test, confirmation, putOffHere);
            await(test, "Direct review deferral should close and stay local",
                    () -> window(review) == null && window(confirmation) == null
                            && deferrals.hidden(scope, agent) && !deferrals.hidden(scope, sibling));
        } finally {
            onMain(test, () -> { if (page[0] != null) page[0].dismiss(); });
        }
    }

    private static JSONObject request(String code, String label, String expiry) {
        return new JSONObject(Map.of("kind", "PAIRING_KIND_CLIENT", "code", code, "subjectId", SUBJECT,
                "label", label, "expiresAt", expiry, "confirmed", true));
    }

    private static boolean neutral(View root, String value) {
        return root != null && root.findViewById(android.R.id.button3) instanceof TextView action
                && action.isShown() && action.isEnabled() && value.contentEquals(action.getText());
    }

    private static View window(String title) {
        for (View root : WindowInspector.getGlobalWindowViews()) {
            if (root.isAttachedToWindow() && shown(root, title)) return root;
        }
        return null;
    }

    private static boolean shown(View root, String value) {
        if (root == null || !root.isShown()) return false;
        if (root instanceof TextView text && value.contentEquals(text.getText())) return true;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) if (shown(group.getChildAt(i), value)) return true;
        }
        return false;
    }

    private static void await(Instrumentation test, String message, BooleanSupplier condition) {
        long deadline = SystemClock.uptimeMillis() + 5000;
        do {
            boolean[] ready = {false};
            onMain(test, () -> ready[0] = condition.getAsBoolean());
            if (ready[0]) return;
            SystemClock.sleep(25);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError(message);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
