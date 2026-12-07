package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

final class HerNotificationSettingsTests {
    static void run(Instrumentation instrumentation, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        AtomicInteger applied = new AtomicInteger();
        AtomicBoolean current = new AtomicBoolean(true);
        AtomicReference<AlertDialog> dialog = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            try {
                JSONObject packet = HerService.notificationRequest("account", "device", "machine", "her", "live", false, "zh-CN");
                require(packet.length() == 7 && "account".equals(packet.optString("owner"))
                        && "device".equals(packet.optString("device")) && "machine".equals(packet.optString("machine"))
                        && "her".equals(packet.optString("bot")) && "live".equals(packet.optString("connection"))
                        && Boolean.FALSE.equals(packet.opt("muted")), "Only the confirmed mute preference and its typed scope cross the bridge.");
                require(HerNotificationSettings.confirmed(new JSONObject(Map.of("botId", "her", "muted", false)), "her", false)
                        && !HerNotificationSettings.confirmed(new JSONObject(Map.of("botId", "other", "muted", false)), "her", false)
                        && !HerNotificationSettings.confirmed(new JSONObject(Map.of("botId", "her", "muted", "false")), "her", false),
                        "Accept only a typed receipt for this assistant.");
                AlertDialog initial = HerNotificationSettings.confirmation(activity, ui, "Fixture Her", "Fixture computer",
                        false, current::get, applied::incrementAndGet);
                dialog.set(initial);
                initial.show();
                require(text(initial.getWindow().getDecorView(), ui.t("Mute Her notifications?", "静音 Her 通知？"))
                        && text(initial.getWindow().getDecorView(), "Fixture Her · Fixture computer")
                        && text(initial.getWindow().getDecorView(), ui.t("across your devices", "各台设备")),
                        "The confirmation identifies the assistant, computer, and effect on other devices.");
                require(applied.get() == 0, "Opening the confirmation must not send a change.");
                initial.getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        instrumentation.waitForIdleSync();
        try {
            if (failure.get() != null) throw new AssertionError("Her notification confirmation", failure.get());
            require(applied.get() == 0, "Cancel must not change notification state.");
            instrumentation.runOnMainSync(() -> {
                AlertDialog next = HerNotificationSettings.confirmation(activity, ui, "Fixture Her", "Fixture computer",
                        false, current::get, applied::incrementAndGet);
                dialog.set(next);
                next.show();
                current.set(false);
                next.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            });
            instrumentation.waitForIdleSync();
            require(applied.get() == 0, "A confirmation for a changed workspace must not send.");
            instrumentation.runOnMainSync(() -> {
                current.set(true);
                AlertDialog next = HerNotificationSettings.confirmation(activity, ui, "Fixture Her", "Fixture computer",
                        true, current::get, applied::incrementAndGet);
                dialog.set(next);
                next.show();
                if (!ui.t("Turn on", "开启").contentEquals(next.getButton(AlertDialog.BUTTON_POSITIVE).getText())) {
                    failure.set(new AssertionError("A muted assistant must offer to turn notifications on."));
                }
                next.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            });
            instrumentation.waitForIdleSync();
            if (failure.get() != null) throw new AssertionError("Her notification confirmation", failure.get());
            require(applied.get() == 1, "The current confirmed action sends exactly once.");
        } finally {
            instrumentation.runOnMainSync(() -> {
                AlertDialog shown = dialog.get();
                if (shown != null) shown.dismiss();
            });
        }
    }

    private static boolean text(View view, String value) {
        if (view instanceof TextView label && label.getText().toString().contains(value)) return true;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) if (text(group.getChildAt(i), value)) return true;
        }
        return false;
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
