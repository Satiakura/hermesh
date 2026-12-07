package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.KeyguardManager;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

/** Tests the real welcome screen without opening a browser or changing the device lock. */
final class HostedScreenLockInstrumentation {
    private HostedScreenLockInstrumentation() {}

    static void run(Instrumentation test, Activity activity) {
        KeyguardManager keyguard = activity.getSystemService(KeyguardManager.class);
        if (keyguard != null && keyguard.isDeviceSecure()) return;
        IntentFilter filter = new IntentFilter(Intent.ACTION_VIEW);
        filter.addCategory(Intent.CATEGORY_BROWSABLE);
        filter.addDataScheme("https");
        Instrumentation.ActivityMonitor browser = test.addMonitor(filter,
                new Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null), true);
        HermeshUi ui = new HermeshUi(activity);
        String welcome = ui.t("Welcome to Hermesh", "欢迎使用 Hermesh");
        String hosted = ui.t("Sign in with account", "使用账号登录");
        String gate = ui.t("Screen lock required to pair", "配对需要安全锁屏");
        String more = ui.t("More options", "更多选项");
        try {
            SessionModelInstrumentation.click(test, welcome, hosted);
            require(browser.getHits() == 0, "Fresh hosted sign-in opened a browser without secure screen lock.");
            SessionModelInstrumentation.click(test, gate, activity.getString(android.R.string.cancel));
            await(test, activity, hosted, true);
            await(test, activity, ui.t("Scan the QR code on your computer", "扫描电脑上的二维码"), true);

            SessionModelInstrumentation.click(test, welcome, more);
            SessionModelInstrumentation.click(test, more, ui.t("Use your own server…", "使用自己的服务器…"));
            await(test, activity, ui.t("Relay setup", "中继设置"), false);
            test.runOnMainSync(activity::onBackPressed);
            await(test, activity, hosted, true);
            require(browser.getHits() == 0, "The lock prompt or alternate setup opened a browser.");
        } finally {
            test.removeMonitor(browser);
        }
    }

    private static void await(Instrumentation test, Activity activity, String label, boolean actionable) {
        long deadline = SystemClock.uptimeMillis() + 5_000;
        do {
            boolean[] present = {false};
            test.runOnMainSync(() -> {
                View root = activity.getWindow().getDecorView();
                View view = root.hasWindowFocus() ? find(root, label) : null;
                present[0] = view != null && (!actionable || view.isEnabled() && view.isClickable());
            });
            if (present[0]) return;
            SystemClock.sleep(40);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Hosted screen-lock fixture could not find “" + label + "”.");
    }

    private static View find(View root, String label) {
        if (root.getVisibility() != View.VISIBLE) return null;
        if (root instanceof TextView text && label.contentEquals(text.getText())) return text;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = find(group.getChildAt(i), label);
                if (child != null) return child;
            }
        }
        return null;
    }

    private static void require(boolean valid, String error) {
        if (!valid) throw new AssertionError(error);
    }
}
