package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;

import org.json.JSONObject;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashSet;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** A local dismissal of one request, never a pairing operation on the relay. */
final class PairingDeferrals {
    private static final Pattern CODE = Pattern.compile("(?:[0-9A-HJKMNP-TV-Z]{4}-){2}[0-9A-HJKMNP-TV-Z]{4}");
    private static final Pattern CLIENT = Pattern.compile("c_[a-z2-7]{24}");
    private static final Pattern MACHINE = Pattern.compile("m_[a-z2-7]{24}");
    private static final Pattern DEVICE = Pattern.compile("[a-z2-7]{52}");
    private static final int LIMIT = 128;

    private record Request(PairingApprovalScan.Scope scope, String kind, String code, String subject,
                           Instant expiresAt) {}

    private final LinkedHashSet<Request> hidden = new LinkedHashSet<>();
    private final Supplier<Instant> now;

    PairingDeferrals() { this(Instant::now); }

    PairingDeferrals(Supplier<Instant> now) { this.now = now; }

    boolean eligible(PairingApprovalScan.Scope scope, JSONObject details) {
        return identity(scope, details, now.get()) != null;
    }

    boolean sameRequest(PairingApprovalScan.Scope scope, JSONObject reviewed, JSONObject latest) {
        Instant time = now.get();
        Request request = identity(scope, reviewed, time);
        return request != null && request.equals(identity(scope, latest, time));
    }

    boolean putOff(PairingApprovalScan.Scope scope, JSONObject details) {
        Request request = current(scope, details);
        if (request == null || !hidden.add(request)) return false;
        if (hidden.size() > LIMIT) hidden.remove(hidden.iterator().next());
        return true;
    }

    boolean hidden(PairingApprovalScan.Scope scope, JSONObject details) {
        Request request = current(scope, details);
        return request != null && hidden.contains(request);
    }

    /** Call only after finding the exact request in an authenticated lookup of an entered code. */
    boolean reopen(PairingApprovalScan.Scope scope, JSONObject details) {
        Request request = current(scope, details);
        return request != null && hidden.remove(request);
    }

    private Request current(PairingApprovalScan.Scope scope, JSONObject details) {
        Instant time = now.get();
        hidden.removeIf(request -> !request.expiresAt().isAfter(time));
        return identity(scope, details, time);
    }

    private static Request identity(PairingApprovalScan.Scope scope, JSONObject details, Instant now) {
        if (scope == null || details == null) return null;
        String kind = details.optString("kind");
        String subject = details.optString("subjectId");
        boolean valid = switch (kind) {
            case "PAIRING_KIND_CLIENT" -> CLIENT.matcher(subject).matches();
            case "PAIRING_KIND_MACHINE" -> MACHINE.matcher(subject).matches();
            case "PAIRING_KIND_DEVICE" -> DEVICE.matcher(subject).matches();
            default -> false;
        };
        String code = details.optString("code");
        if (!valid || !CODE.matcher(code).matches()) return null;
        try {
            Instant expiry = Instant.parse(details.optString("expiresAt"));
            return expiry.isAfter(now) ? new Request(scope, kind, code, subject, expiry) : null;
        } catch (DateTimeParseException invalid) {
            return null;
        }
    }

    static String action(HermeshUi ui) { return ui.t("Put off…", "暂缓处理…"); }

    static AlertDialog confirm(Activity activity, HermeshUi ui, Runnable accepted) {
        return new AlertDialog.Builder(activity)
                .setTitle(ui.t("Put off this pairing request?", "暂缓处理这条配对请求？"))
                .setMessage(ui.t("Hide this request on this device. Its approval status stays the same. Enter the same pairing code or open its link to review it again.",
                        "仅在此设备上隐藏该请求，审批状态不变。重新输入同一配对码或打开对应链接即可再次查看。"))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(ui.t("Put off here", "在此设备上暂缓"), (dialog, which) -> accepted.run())
                .show();
    }
}
