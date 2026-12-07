package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.TextView;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.json.JSONObject;

import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Exercises the actual trusted-device dialogs without approving a real device. */
final class TrustedDeviceReviewInstrumentation {
    private static final String OWNER = "o_" + "a".repeat(24), DEVICE = "b".repeat(52);
    private static final String NEW_DEVICE = "c".repeat(52), WRONG_DEVICE = "d".repeat(52);
    private static final String RELAY = "https://pairing-fixture.example.test";
    private static final String CODE = "JKMN-12AB-4567", VERIFY = "QRS1-2345-6789";
    private static final String LABEL = "Fixture phone";

    private record Approval(String code, PairingApprovalScan.Scope scope, GrantsPage.Result complete) {}

    static void verify(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        JSONObject status = status(OWNER);
        PairingApprovalScan.Scope scope = PairingApprovalScan.Scope.from(status);
        AtomicReference<JSONObject> current = new AtomicReference<>(status);
        AtomicReference<TrustedDeviceReview> review = new AtomicReference<>();
        List<Approval> approvals = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        PairingDeferrals deferrals = new PairingDeferrals();
        String title = ui.t("Approve pairing for ", "批准配对：") + LABEL;
        String match = ui.t("Enter this code on the new device", "在新设备上输入此验证码");
        String defer = ui.t("Put off this pairing request?", "暂缓处理这条配对请求？");
        String approve = ui.t("Approve", "批准");
        String cancel = activity.getString(android.R.string.cancel);
        JSONObject pending = request(false, Instant.now().plusSeconds(120), NEW_DEVICE);
        JSONObject verified = request(true, Instant.now().plusSeconds(120), NEW_DEVICE);
        try {
            onMain(test, () -> {
                TrustedDeviceReview opened = new TrustedDeviceReview(activity, ui, selected -> selected.matches(current.get()),
                        () -> true, (code, selected, done) -> approvals.add(new Approval(code, selected, done)),
                        failures::add, deferrals, deferrals::putOff);
                review.set(opened);
                opened.show(scope, request(false, Instant.EPOCH, NEW_DEVICE));
                opened.show(scope, request(false, Instant.now().plusSeconds(120), "malformed-key"));
                require(approvals.isEmpty() && failures.size() == 2 && window(title) == null,
                        "Invalid and expired subjects cannot show an approval");
                opened.show(scope, pending);
            });
            await(test, "Review should show platform, hostname, full authority and comparison code", () -> {
                View root = window(title);
                return text(root, VERIFY, true) != null && text(root, "Android · reported-host", false) != null
                        && text(root, ui.t("approve machines, personal agents, and new devices", "批准机器、个人代理和新设备"), false) != null
                        && text(root, ui.t("in your hands", "在你手中"), false) != null;
            });
            press(test, title, android.R.id.button2, cancel, null);
            await(test, "Cancel closes the review without signing", () -> window(title) == null && approvals.isEmpty());
            onMain(test, () -> review.get().show(scope, pending));
            View pendingReview = press(test, title, android.R.id.button3, PairingDeferrals.action(ui), null);
            View confirmation = press(test, defer, android.R.id.button1, ui.t("Put off here", "在此设备上暂缓"), pendingReview);
            await(test, "Put off closes both windows and remains local, with no approval",
                    () -> !shown(pendingReview) && !shown(confirmation) && window(title) == null && window(defer) == null
                            && deferrals.hidden(scope, pending) && approvals.isEmpty());

            onMain(test, () -> review.get().show(scope, verified));
            await(test, "Verified review should not ask to compare a separate code", () -> {
                View root = window(title);
                return text(root, ui.t("There is no separate code to compare", "无需再比对验证码"), false) != null
                        && text(root, VERIFY, true) == null;
            });
            press(test, title, android.R.id.button1, approve, null);
            onMain(test, () -> {
                require(approvals.size() == 1 && CODE.equals(approvals.get(0).code()) && scope.equals(approvals.get(0).scope()),
                        "One explicit approval sends only the reviewed code in the original workspace");
                approvals.get(0).complete().complete(fields("keyId", WRONG_DEVICE, "matchCode", "77"), null);
                require(failures.size() == 3 && window(match) == null, "A different key's receipt cannot show digits");
                review.get().show(scope, verified);
            });
            press(test, title, android.R.id.button1, approve, null);
            onMain(test, () -> {
                require(approvals.size() == 2, "A new tap is required after a wrong receipt");
                current.set(status("o_" + "e".repeat(24)));
                review.get().dismissIfChanged(current.get());
                approvals.get(1).complete().complete(fields("keyId", NEW_DEVICE, "matchCode", "77"), null);
                require(window(match) == null, "Old-workspace replies cannot show match digits");
                current.set(status);
                review.get().show(scope, verified);
            });
            press(test, title, android.R.id.button1, approve, null);
            onMain(test, () -> {
                require(approvals.size() == 3, "Only three deliberate approvals reached the private transport");
                approvals.get(2).complete().complete(fields("keyId", NEW_DEVICE, "matchCode", "42"), null);
            });
            await(test, "Only the exact reviewed key shows the two digits", () -> text(window(match), "42", true) != null);
        } finally {
            onMain(test, () -> { if (review.get() != null) review.get().dismiss(); });
        }
    }

    private static JSONObject status(String owner) {
        return fields("initialized", true, "ownerId", owner, "deviceKeyId", DEVICE, "relayUrl", RELAY);
    }

    private static JSONObject request(boolean confirmed, Instant expires, String subject) {
        return fields("kind", "PAIRING_KIND_DEVICE", "code", CODE, "subjectId", subject, "expiresAt", expires.toString(),
                "label", "Fixture\u202e phone", "hostname", "reported-host", "platform", "android",
                "confirmed", confirmed, "verificationCode", VERIFY);
    }

    private static View press(Instrumentation test, String title, int id, String label, View parent) {
        View[] pressed = {null};
        await(test, "Missing action " + label + " in " + title, () -> {
            if (parent != null && !shown(parent)) return false;
            List<View> roots = WindowInspector.getGlobalWindowViews();
            for (int i = roots.size() - 1; i >= 0; i--) {
                View root = roots.get(i);
                if (root == parent || !shown(root) || text(root, title, true) == null) continue;
                if (root.findViewById(id) instanceof TextView button && button.isShown()
                        && label.contentEquals(button.getText()) && button.isEnabled() && button.isClickable()
                        && button.performClick()) {
                    pressed[0] = root;
                    return true;
                }
            }
            return false;
        });
        test.waitForIdleSync();
        return pressed[0];
    }

    private static View window(String title) {
        for (View root : WindowInspector.getGlobalWindowViews()) {
            if (shown(root) && text(root, title, true) != null) return root;
        }
        return null;
    }

    private static boolean shown(View root) {
        return root.isAttachedToWindow() && root.isShown();
    }

    private static View text(View root, String value, boolean exact) {
        if (root == null || !root.isShown()) return null;
        if (root instanceof TextView candidate
                && (exact ? value.contentEquals(candidate.getText()) : candidate.getText().toString().contains(value))) return root;
        if (root instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View found = text(group.getChildAt(i), value, exact);
            if (found != null) return found;
        }
        return null;
    }

    private static void await(Instrumentation test, String message, BooleanSupplier onUi) {
        long end = SystemClock.uptimeMillis() + 5000;
        do {
            boolean[] ready = {false};
            onMain(test, () -> ready[0] = onUi.getAsBoolean());
            if (ready[0]) return;
            SystemClock.sleep(20);
        } while (SystemClock.uptimeMillis() < end);
        throw new AssertionError(message);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
