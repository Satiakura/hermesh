package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.KeyguardManager;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.SystemClock;

import static ai.hermesh.android.SessionModelInstrumentation.click;

/** The real install guide returns to the normal sign-in path without reaching an account service. */
final class LinuxInstallGuideInstrumentation {
    private LinuxInstallGuideInstrumentation() {}

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        String welcome = ui.t("Welcome to Hermesh", "欢迎使用 Hermesh");
        String more = ui.t("More options", "更多选项");
        String install = ui.t("Install Hermesh on your computer", "先在电脑上安装 Hermesh");
        IntentFilter filter = new IntentFilter(Intent.ACTION_VIEW);
        filter.addCategory(Intent.CATEGORY_BROWSABLE);
        filter.addDataScheme("https");
        Instrumentation.ActivityMonitor browser = test.addMonitor(filter,
                new Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null), true);
        try {
            click(test, welcome, more);
            click(test, more, ui.t("Not installed on a computer yet", "还没在电脑上安装"));
            click(test, install, ui.t("Only a Linux server?", "只有 Linux 服务器？"));
            KeyguardManager keyguard = activity.getSystemService(KeyguardManager.class);
            if (keyguard == null || !keyguard.isDeviceSecure()) {
                click(test, ui.t("Screen lock required to pair", "配对需要安全锁屏"),
                        activity.getString(android.R.string.cancel));
                if (browser.getHits() != 0) throw new AssertionError("Linux setup bypassed the screen-lock check.");
            } else {
                long deadline = SystemClock.uptimeMillis() + 5_000;
                while (browser.getHits() == 0 && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(50);
                if (browser.getHits() != 1) throw new AssertionError("Linux install sign-in did not open exactly one intercepted browser activity.");
            }
        } finally {
            test.removeMonitor(browser);
        }
    }
}
