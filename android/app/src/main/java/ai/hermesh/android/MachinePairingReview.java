package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.INK;
import static ai.hermesh.android.HermeshUi.MATCH;
import static ai.hermesh.android.HermeshUi.MUTED;
import static ai.hermesh.android.HermeshUi.WRAP;

import android.app.Activity;
import android.app.AlertDialog;
import android.text.InputType;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/** Reviews one authenticated pending machine request in the workspace that opened it. */
final class MachinePairingReview {
    static final String PREVIEW = "PreviewMachinePairingScoped", APPROVE = "ApproveMachinePairingScoped";
    private static final Pattern CODE = Pattern.compile("(?:[0-9A-HJKMNP-TV-Z]{4}-){2}[0-9A-HJKMNP-TV-Z]{4}");
    private static final Pattern MACHINE = Pattern.compile("m_[a-z2-7]{24}");

    interface Rpc {
        void call(PairingApprovalScan.Scope scope, String method, JSONObject body, GrantsPage.Result result);
    }

    record Approved(PairingApprovalScan.Scope scope, String machine, String name, String digits) {}

    private record Target(String code, String machine) {
        static Target from(JSONObject request) {
            if (request == null || !"PAIRING_KIND_MACHINE".equals(request.optString("kind"))) return null;
            String code = request.optString("code"), machine = request.optString("subjectId");
            return CODE.matcher(code).matches() && MACHINE.matcher(machine).matches()
                    ? new Target(code, machine) : null;
        }

        JSONObject request(String name) {
            return new JSONObject(name == null ? Map.of("code", code, "expectedSubjectId", machine)
                    : Map.of("code", code, "expectedSubjectId", machine, "machineName", name));
        }
    }

    private final Activity activity;
    private final HermeshUi ui;
    private final Predicate<PairingApprovalScan.Scope> current;
    private final BooleanSupplier foreground;
    private final Rpc rpc;
    private final Consumer<Approved> approved;
    private final Consumer<String> failure;
    private final PairingDeferrals deferrals;
    private final BiConsumer<PairingApprovalScan.Scope, JSONObject> deferred;
    private PairingApprovalScan.Scope scope;
    private AlertDialog dialog;
    private AlertDialog putOffDialog;
    private long generation;
    private boolean submitting;

    MachinePairingReview(Activity activity, HermeshUi ui, Predicate<PairingApprovalScan.Scope> current,
                         BooleanSupplier foreground, Rpc rpc, Consumer<Approved> approved, Consumer<String> failure,
                         PairingDeferrals deferrals, BiConsumer<PairingApprovalScan.Scope, JSONObject> deferred) {
        this.activity = activity;
        this.ui = ui;
        this.current = current;
        this.foreground = foreground;
        this.rpc = rpc;
        this.approved = approved;
        this.failure = failure;
        this.deferrals = deferrals;
        this.deferred = deferred;
    }

    void show(PairingApprovalScan.Scope picked, JSONObject request) {
        if (submitting || picked == null || !active(generation, picked)) return;
        dismiss();
        Target target = Target.from(request);
        if (target == null) {
            unavailable();
            return;
        }
        scope = picked;
        long token = generation;
        rpc.call(picked, PREVIEW, target.request(null), (reply, error) -> {
            if (!active(token, picked)) return;
            JSONObject details = reply == null ? null : reply.optJSONObject("details");
            if (error != null || !target.equals(Target.from(details)) || !unexpired(details)) {
                unavailable();
                return;
            }
            boolean confirmed = details.optBoolean("confirmed");
            String verification = details.optString("verificationCode");
            if (!confirmed && !CODE.matcher(verification).matches()) {
                unavailable();
                return;
            }
            showDialog(token, picked, target, details, confirmed ? "" : verification);
        });
    }

    private void showDialog(long token, PairingApprovalScan.Scope picked, Target target,
                            JSONObject details, String verification) {
        String label = plain(details.optString("label"));
        String hostname = plain(details.optString("hostname"));
        String platform = plain(details.optString("platform"));
        String report = hostname.isEmpty() ? platform : platform.isEmpty() ? hostname : hostname + " · " + platform;
        LinearLayout body = ui.column();
        ui.pad(body, 24, 2, 24, 8);
        if (!report.isEmpty()) {
            ui.add(body, ui.text(ui.t("Reported by this machine, not yet verified: ",
                    "机器自报信息，尚未验证：") + report, 14, MUTED, false), MATCH, WRAP);
            ui.space(body, 10);
        }
        String comparison = verification.isEmpty()
                ? ui.t("The pairing code matches this machine’s key.", "配对码与此机器的密钥匹配。")
                : ui.t("Make sure this verification code matches what the machine shows.",
                        "请确认此验证码与机器上显示的一致。");
        ui.add(body, ui.text(comparison, 14, INK, false), MATCH, WRAP);
        ui.add(body, ui.text(verification.isEmpty() ? target.code() : verification, 19, INK, true), MATCH, WRAP);
        ui.space(body, 12);
        EditText input = ui.input(ui.t("Machine name", "机器名称"), false);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        input.setImeOptions(input.getImeOptions() | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        String proposed = machineName(label);
        input.setText(proposed == null ? "" : proposed);
        ui.add(body, input, MATCH, WRAP);
        ui.add(body, ui.text(ui.t("Projects appear as “machine/project” after pairing.",
                "配对后，项目会以“机器/项目”的形式显示。"), 13, MUTED, false), MATCH, WRAP);
        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setTitle(label.isEmpty() ? ui.t("Approve machine pairing", "批准机器配对")
                        : ui.t("Approve pairing for ", "批准配对：") + label)
                .setView(ui.scroll(body))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(ui.t("Approve", "批准"), null);
        boolean canPutOff = deferrals.eligible(picked, details);
        if (canPutOff) builder.setNeutralButton(PairingDeferrals.action(ui), null);
        AlertDialog review = builder.create();
        dialog = review;
        review.setOnDismissListener(ignored -> {
            if (dialog == review) dismiss();
        });
        review.show();
        body.setFocusableInTouchMode(true);
        body.requestFocus();
        if (canPutOff) review.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view -> {
            if (submitting || dialog != review || !active(token, picked)) return;
            if (!deferrals.eligible(picked, details)) {
                unavailable();
                return;
            }
            putOffDialog = PairingDeferrals.confirm(activity, ui, () -> {
                if (submitting || dialog != review || !active(token, picked)) return;
                if (!deferrals.eligible(picked, details)) {
                    unavailable();
                    return;
                }
                deferred.accept(picked, details);
                dismiss();
            });
        });
        review.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            if (submitting || dialog != review || !active(token, picked)) return;
            if (!unexpired(details)) {
                unavailable();
                return;
            }
            String name = machineName(input.getText().toString());
            if (name == null) {
                input.setError(ui.t("Enter a machine name without “/”, at most 64 bytes.",
                        "请输入不含“/”且不超过 64 字节的机器名称。"));
                return;
            }
            submitting = true;
            dialog = null;
            review.dismiss();
            rpc.call(picked, APPROVE, target.request(name), (reply, error) -> {
                if (token != generation) return;
                dismiss();
                if (!current.test(picked)) return;
                String digits = reply == null ? "" : reply.optString("matchCode");
                if (error == null && reply != null && target.machine().equals(reply.optString("machineId"))
                        && (digits.isEmpty() || digits.matches("[0-9]{2}"))) {
                    approved.accept(new Approved(picked, target.machine(), name, digits));
                } else {
                    failure.accept(ui.t("Could not confirm machine pairing. Check the request and try again.",
                            "无法确认机器配对。请核对请求后重试。"));
                }
            });
        });
    }

    void dismissIfChanged(JSONObject status) {
        if (scope != null && !scope.matches(status)) dismiss();
    }

    void dismiss() {
        generation++;
        scope = null;
        submitting = false;
        if (putOffDialog != null) putOffDialog.dismiss();
        putOffDialog = null;
        AlertDialog open = dialog;
        dialog = null;
        if (open != null) open.dismiss();
    }

    private void unavailable() {
        dismiss();
        failure.accept(ui.t("This machine pairing request is unavailable or has changed.",
                "此机器配对请求已失效或已更改。"));
    }

    private boolean active(long token, PairingApprovalScan.Scope picked) {
        return token == generation && foreground.getAsBoolean() && current.test(picked)
                && !activity.isFinishing() && !activity.isDestroyed();
    }

    private static boolean unexpired(JSONObject details) {
        try {
            return details != null && Instant.parse(details.optString("expiresAt")).isAfter(Instant.now());
        } catch (DateTimeParseException invalid) {
            return false;
        }
    }

    private static String machineName(String text) {
        if (text.length() > 256) return null;
        String name = plain(text);
        return name.isEmpty() || name.indexOf('/') >= 0 || name.getBytes(StandardCharsets.UTF_8).length > 64
                ? null : name;
    }

    private static String plain(String text) {
        StringBuilder result = new StringBuilder();
        boolean space = false;
        for (int offset = 0; offset < text.length() && offset < 192; ) {
            int cp = text.codePointAt(offset);
            offset += Character.charCount(cp);
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp) || Character.isISOControl(cp)
                    || Character.getType(cp) == Character.FORMAT) {
                space = result.length() != 0;
            } else {
                if (space) result.append(' ');
                space = false;
                result.appendCodePoint(cp);
            }
        }
        return result.toString();
    }
}
