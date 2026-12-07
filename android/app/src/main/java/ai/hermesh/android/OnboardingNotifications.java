package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;

import org.json.JSONObject;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** The optional notification choice after a newly trusted owner device finishes onboarding. */
final class OnboardingNotifications {
    private final Activity activity;
    private final HermeshUi ui;
    private final Supplier<JSONObject> status;
    private final BooleanSupplier configured, enabled;
    private final Consumer<PairingApprovalScan.Scope> enable;
    private final Runnable later;
    private PairingApprovalScan.Scope pending, resolved;
    private AlertDialog dialog;

    OnboardingNotifications(Activity activity, HermeshUi ui, Supplier<JSONObject> status,
                            BooleanSupplier configured, BooleanSupplier enabled,
                            Consumer<PairingApprovalScan.Scope> enable, Runnable later) {
        this.activity = activity;
        this.ui = ui;
        this.status = status;
        this.configured = configured;
        this.enabled = enabled;
        this.enable = enable;
        this.later = later;
    }

    /** A verified setup or new join receipt may precede the corresponding Watch status. */
    void arm(JSONObject verifiedCompletionStatus) {
        PairingApprovalScan.Scope selected = scope(verifiedCompletionStatus);
        if (selected == null || selected.equals(pending) || selected.equals(resolved)) return;
        dismiss();
        pending = selected;
    }

    boolean maybeShow() { return prompt() != null; }

    AlertDialog prompt() {
        PairingApprovalScan.Scope selected = pending;
        if (selected == null || activity.isFinishing() || activity.isDestroyed()) return null;
        if (!askable()) {
            resolved = selected;
            cancel();
            return null;
        }
        if (!selected.equals(scope(status.get()))) {
            dismiss();
            return null;
        }
        if (dialog != null) return dialog;
        AlertDialog shown = new AlertDialog.Builder(activity)
                .setTitle(ui.t("Turn on notifications", "开启通知"))
                .setMessage(ui.t("When available, Hermesh can notify you about questions, task updates, and Her’s replies. "
                                + "Delivery is encrypted and previews leave out conversation text. You can change this later in Settings.",
                        "推送可用时，Hermesh 会提醒你查看提问、任务动态和 Her 的回复。通知经加密传送，预览不会显示对话正文。你可以稍后在设置中更改。"))
                .setPositiveButton(ui.t("Turn On Notifications", "开启通知"), null)
                .setNegativeButton(ui.t("Not Now", "暂不开启"), null)
                .create();
        dialog = shown;
        shown.setOnCancelListener(window -> choose(shown, selected, false));
        shown.setOnDismissListener(window -> { if (dialog == shown) dialog = null; });
        shown.show();
        shown.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> choose(shown, selected, true));
        shown.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v -> choose(shown, selected, false));
        return shown;
    }

    private void choose(AlertDialog shown, PairingApprovalScan.Scope selected, boolean turnOn) {
        if (dialog != shown || !selected.equals(pending)) return;
        boolean current = selected.equals(scope(status.get()));
        if (current) resolved = selected;
        cancel();
        if (!current || activity.isFinishing() || activity.isDestroyed()) return;
        if (turnOn && askable()) enable.accept(selected);
        else later.run();
    }

    /** Closing a window during backgrounding does not count as a user decision. */
    void dismiss() {
        AlertDialog previous = dialog;
        dialog = null;
        if (previous != null) previous.dismiss();
    }

    /** A profile change invalidates the pending offer and all its old buttons. */
    void cancel() {
        pending = null;
        dismiss();
    }

    private boolean askable() { return configured.getAsBoolean() && !enabled.getAsBoolean(); }

    private static PairingApprovalScan.Scope scope(JSONObject status) {
        return status == null || status.optBoolean("machineOnly") ? null : PairingApprovalScan.Scope.from(status);
    }
}
