package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.net.Uri;

import org.json.JSONObject;

import java.net.URI;
import java.util.Arrays;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** The hosted account service handles reauthentication and deletion in the browser. */
final class HostedAccountDeletion {
    private HostedAccountDeletion() {}

    static Uri browserUri(JSONObject status, String enabledOrigins) {
        if (!status.optBoolean("initialized") || !status.optBoolean("hosted")
                || status.optBoolean("signedOut") || status.optBoolean("removed") || status.optBoolean("machineOnly")
                || status.optString("ownerId").isEmpty() || status.optString("deviceKeyId").isEmpty()
                || enabledOrigins.isBlank()) return null;
        String console = status.optString("consoleUrl");
        String origin = HostedSignIn.centerFromConsole(console);
        if (origin == null || URI.create(console).getRawAuthority().endsWith(":")
                || Arrays.stream(enabledOrigins.trim().split("\\s+")).noneMatch(origin::equals)) return null;
        return Uri.parse(origin + "/account/delete");
    }

    static AlertDialog show(Activity activity, JSONObject status, Supplier<JSONObject> currentStatus,
                            String enabledOrigins, Consumer<Uri> open) {
        Uri uri = browserUri(status, enabledOrigins);
        if (uri == null) return null;
        String owner = status.optString("ownerId");
        String deviceKey = status.optString("deviceKeyId");
        HermeshUi ui = new HermeshUi(activity);
        return new AlertDialog.Builder(activity)
                .setTitle(ui.t("Open account deletion page?", "打开账号删除页面？"))
                .setMessage(String.format(Locale.ROOT, ui.t(
                        "Your browser opens the account page at %s. Sign in there to review and confirm deletion.",
                        "浏览器将打开 %s 上的账号页面。请在网页上重新登录、查看详情并确认删除。"), uri.getAuthority()))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(ui.t("Open in browser", "在浏览器中打开"), (dialog, button) -> {
                    JSONObject current = currentStatus.get();
                    if (owner.equals(current.optString("ownerId")) && deviceKey.equals(current.optString("deviceKeyId"))
                            && uri.equals(browserUri(current, enabledOrigins))) open.accept(uri);
                }).show();
    }
}
