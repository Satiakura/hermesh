package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.SharedPreferences;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.TextView;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Exercises the real first-use dialog without sending to Her or touching the device's consent. */
final class HerSharingConsentTests {
    static void check(Instrumentation instrumentation, Activity activity) {
        String name = "her-sharing-instrumentation";
        SharedPreferences preferences = activity.getSharedPreferences(name, Activity.MODE_PRIVATE);
        require(preferences.edit().clear().commit(), "the isolated consent fixture is ready");
        HermeshUi ui = new HermeshUi(activity);
        HerSharingConsent consent = new HerSharingConsent(activity, ui, preferences);
        AtomicInteger sends = new AtomicInteger();
        AtomicBoolean current = new AtomicBoolean(true);
        String allow = ui.t("Allow AI sharing", "允许向 AI 分享数据");
        String decline = ui.t("Don’t allow", "不允许");
        String title = ui.t("Share data with third-party AI?", "要与第三方 AI 分享数据吗？");
        try {
            instrumentation.runOnMainSync(() -> consent.request("demo/sample", current::get, sends::incrementAndGet));
            instrumentation.waitForIdleSync();
            instrumentation.runOnMainSync(() -> {
                require(find(title, true) != null && find("demo", false) != null
                                && find("sample", false) != null,
                        "the alert shows the disclosure and the known provider/model");
                require(sends.get() == 0 && preferences.getAll().isEmpty(),
                        "showing the alert has no consent or send side effect");
                require(click(decline), "a user can decline the first-use disclosure");
            });
            instrumentation.waitForIdleSync();
            require(sends.get() == 0 && preferences.getAll().isEmpty(), "declining sends and saves nothing");

            instrumentation.runOnMainSync(() -> consent.request("", current::get, sends::incrementAndGet));
            instrumentation.waitForIdleSync();
            instrumentation.runOnMainSync(() -> {
                require(find(title, true) != null, "an unknown model still requires the disclosure");
                current.set(false);
                require(click(allow), "the stale dialog can be dismissed");
            });
            instrumentation.waitForIdleSync();
            require(sends.get() == 0 && preferences.getAll().isEmpty(),
                    "a changed recipient or draft cannot send or save consent from a stale alert");

            current.set(true);
            instrumentation.runOnMainSync(() -> {
                consent.request("", current::get, sends::incrementAndGet);
                consent.dismiss();
            });
            instrumentation.waitForIdleSync();
            require(sends.get() == 0 && preferences.getAll().isEmpty(), "closing Her cancels pending consent");

            instrumentation.runOnMainSync(() -> {
                consent.request("demo/sample", current::get, sends::incrementAndGet);
                consent.request("other/model", current::get, () -> { throw new AssertionError("duplicate send"); });
            });
            instrumentation.waitForIdleSync();
            instrumentation.runOnMainSync(() -> require(click(allow), "allow the current send"));
            instrumentation.waitForIdleSync();
            require(sends.get() == 1 && preferences.getAll().equals(java.util.Map.of("accepted", true)),
                    "approval releases one action and stores only a local boolean");

            instrumentation.runOnMainSync(() -> {
                HerSharingConsent reopened = new HerSharingConsent(activity, ui, preferences);
                reopened.request("demo/sample", current::get, sends::incrementAndGet);
                require(find(title, true) == null && sends.get() == 2,
                        "subsequent sends do not repeat the first-use disclosure");
            });
        } finally {
            instrumentation.runOnMainSync(consent::dismiss);
            activity.deleteSharedPreferences(name);
        }
    }

    private static boolean click(String label) {
        TextView button = find(label, true);
        return button != null && button.performClick();
    }

    private static TextView find(String text, boolean exact) {
        for (View window : WindowInspector.getGlobalWindowViews()) {
            TextView result = find(window, text, exact);
            if (result != null) return result;
        }
        return null;
    }

    private static TextView find(View root, String text, boolean exact) {
        if (!root.isShown()) return null;
        if (root instanceof TextView label) {
            String shown = label.getText().toString();
            if (exact ? shown.equals(text) : shown.contains(text)) return label;
        }
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                TextView result = find(group.getChildAt(i), text, exact);
                if (result != null) return result;
            }
        }
        return null;
    }

    private static void require(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }
}
