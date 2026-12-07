package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.widget.LinearLayout;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.json.JSONObject;

import static ai.hermesh.android.HermeshUi.*;

/** One verified request to add a trusted signing device to the selected workspace. */
final class TrustedDeviceReview {
    private static final Pattern CODE = Pattern.compile("(?:[0-9A-HJKMNP-TV-Z]{4}-){2}[0-9A-HJKMNP-TV-Z]{4}");
    private static final Pattern DEVICE = Pattern.compile("[a-z2-7]{52}");
    private static final String KIND = "PAIRING_KIND_DEVICE";

    interface Approver {
        void request(String code, PairingApprovalScan.Scope scope, GrantsPage.Result done);
    }

    private record Target(String code, String subject, String label, String hostname, String platform,
                          Instant expires, boolean confirmed, String verification) {}

    private final Activity activity;
    private final HermeshUi ui;
    private final Predicate<PairingApprovalScan.Scope> current;
    private final BooleanSupplier foreground;
    private final Approver approve;
    private final Consumer<String> failure;
    private final PairingDeferrals deferrals;
    private final BiPredicate<PairingApprovalScan.Scope, JSONObject> defer;
    private PairingApprovalScan.Scope scope;
    private AlertDialog dialog, putOff;
    private long generation;
    private boolean submitting;

    TrustedDeviceReview(Activity activity, HermeshUi ui, Predicate<PairingApprovalScan.Scope> current,
                        BooleanSupplier foreground, Approver approve, Consumer<String> failure,
                        PairingDeferrals deferrals, BiPredicate<PairingApprovalScan.Scope, JSONObject> defer) {
        this.activity = activity;
        this.ui = ui;
        this.current = current;
        this.foreground = foreground;
        this.approve = approve;
        this.failure = failure;
        this.deferrals = deferrals;
        this.defer = defer;
    }

    void show(PairingApprovalScan.Scope selected, JSONObject request) {
        if (submitting || !foreground.getAsBoolean() || !active(selected)) return;
        dismiss();
        Target target = target(request);
        if (target == null || selected.device().equals(target.subject())) {
            unavailable();
            return;
        }
        scope = selected;
        long ticket = generation;
        LinearLayout body = ui.column();
        ui.pad(body, 24, 4, 24, 12);
        String platform = platform(target.platform()), hostname = target.hostname();
        String report = hostname.isEmpty() ? platform : platform.isEmpty() ? hostname : platform + " · " + hostname;
        if (!report.isEmpty()) {
            line(body, ui.t("Reported by the requesting device: ", "请求设备自报信息：") + report, MUTED, false);
            ui.space(body, 10);
        }
        if (target.confirmed()) {
            line(body, ui.t("This request has already been verified. There is no separate code to compare.",
                    "此配对请求已经核验，无需再比对验证码。"), INK, false);
        } else {
            line(body, ui.t("Make sure this verification code matches what the requesting device shows.",
                    "请确认此验证码与请求设备上显示的一致。"), INK, false);
            line(body, target.verification(), INK, true);
        }
        ui.space(body, 10);
        line(body, ui.t("A trusted device can read workspace sessions and approve machines, personal agents, and new devices. "
                        + "Approve only if you have this device in your hands.",
                "可信设备可以读取工作台会话，并批准机器、个人代理和新设备。只有当该设备在你手中时才批准。"), INK, false);
        String title = target.label().isEmpty() ? ui.t("Approve trusted device", "批准可信设备")
                : ui.t("Approve pairing for ", "批准配对：") + target.label();
        AlertDialog.Builder builder = new AlertDialog.Builder(activity).setTitle(title)
                .setView(ui.scroll(body)).setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(ui.t("Approve", "批准"), null);
        JSONObject reviewed = HerService.fields("kind", KIND, "code", target.code(),
                "subjectId", target.subject(), "expiresAt", target.expires().toString());
        boolean canPutOff = deferrals.eligible(selected, reviewed);
        if (canPutOff) builder.setNeutralButton(PairingDeferrals.action(ui), null);
        AlertDialog opened = builder.create();
        setDialog(opened);
        if (canPutOff) opened.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view -> {
            if (!reviewing(ticket, opened, selected, target)) return;
            putOff = PairingDeferrals.confirm(activity, ui, () -> {
                if (reviewing(ticket, opened, selected, target) && defer.test(selected, reviewed)) dismiss();
            });
        });
        opened.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            if (!reviewing(ticket, opened, selected, target)) return;
            submitting = true;
            dialog = null;
            opened.dismiss();
            approve.request(target.code(), selected, (receipt, error) -> {
                if (ticket != generation || !submitting) return;
                submitting = false;
                if (!active(selected)) {
                    dismiss();
                    return;
                }
                Object digits = receipt == null ? null : receipt.opt("matchCode");
                if (error != null || receipt == null || !target.subject().equals(receipt.opt("keyId"))
                        || !(digits instanceof String text) || !text.matches("[0-9]{2}")) {
                    unavailable();
                    return;
                }
                setDialog(new AlertDialog.Builder(activity)
                        .setTitle(ui.t("Enter this code on the new device", "在新设备上输入此验证码"))
                        .setMessage(text)
                        .setPositiveButton(android.R.string.ok, null).create());
            });
        });
    }

    private void setDialog(AlertDialog opened) {
        dialog = opened;
        opened.setOnDismissListener(ignored -> {
            if (dialog == opened) dismiss();
        });
        opened.show();
    }

    void dismissIfChanged(JSONObject status) {
        if (scope != null && !scope.matches(status)) dismiss();
    }

    void dismiss() {
        generation++;
        scope = null;
        submitting = false;
        if (putOff != null) putOff.dismiss();
        putOff = null;
        AlertDialog opened = dialog;
        dialog = null;
        if (opened != null) opened.dismiss();
    }

    private boolean active(PairingApprovalScan.Scope selected) {
        return selected != null && !activity.isFinishing() && !activity.isDestroyed() && current.test(selected);
    }

    private boolean reviewing(long ticket, AlertDialog opened, PairingApprovalScan.Scope selected, Target target) {
        if (generation != ticket || dialog != opened || submitting || !foreground.getAsBoolean() || !active(selected)) return false;
        if (target.expires().isAfter(Instant.now())) return true;
        unavailable();
        return false;
    }

    private void unavailable() {
        dismiss();
        failure.accept(ui.t("This trusted-device request is unavailable or could not be confirmed.",
                "此可信设备配对请求不可用或无法确认。"));
    }

    private static Target target(JSONObject request) {
        if (request == null || !KIND.equals(request.opt("kind"))) return null;
        String code = request.optString("code"), subject = request.optString("subjectId");
        String expires = request.optString("expiresAt");
        if (!CODE.matcher(code).matches() || !DEVICE.matcher(subject).matches()
                || expires.length() > 64
                || request.has("confirmed") && !(request.opt("confirmed") instanceof Boolean)) return null;
        try {
            Instant expiry = Instant.parse(expires);
            boolean confirmed = Boolean.TRUE.equals(request.opt("confirmed"));
            String verify = confirmed ? "" : request.optString("verificationCode");
            if (!expiry.isAfter(Instant.now()) || !confirmed && !CODE.matcher(verify).matches()) return null;
            return new Target(code, subject, plain(request.opt("label")), plain(request.opt("hostname")),
                    plain(request.opt("platform")), expiry, confirmed, verify);
        } catch (DateTimeParseException invalid) {
            return null;
        }
    }

    private void line(LinearLayout body, String text, int color, boolean strong) {
        ui.add(body, ui.text(text, strong ? 19 : 14, color, strong), MATCH, WRAP);
    }

    private String platform(String reported) {
        return switch (reported.toLowerCase(Locale.ROOT)) {
            case "ios" -> "iPhone";
            case "ipados" -> "iPad";
            case "macos", "darwin" -> "Mac";
            case "windows" -> "Windows";
            case "android" -> "Android";
            case "linux" -> "Linux";
            default -> reported;
        };
    }

    private static String plain(Object raw) {
        if (!(raw instanceof String text)) return "";
        StringBuilder result = new StringBuilder();
        boolean space = false;
        for (int i = 0; i < text.length() && i < 160;) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT
                    || Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
                space = result.length() != 0;
            } else {
                if (space) result.append(' ');
                result.appendCodePoint(cp);
                space = false;
            }
        }
        return result.toString();
    }
}
