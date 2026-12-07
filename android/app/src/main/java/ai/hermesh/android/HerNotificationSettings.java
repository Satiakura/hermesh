package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;

import org.json.JSONObject;

import java.util.function.BooleanSupplier;

/** The shared notification preference of one assistant on one execution machine. */
final class HerNotificationSettings {
    private HerNotificationSettings() {}

    static AlertDialog confirmation(Activity activity, HermeshUi ui, String assistant, String computer,
                                    boolean muted, BooleanSupplier stillCurrent, Runnable apply) {
        String title = muted ? ui.t("Turn Her notifications on?", "开启 Her 通知？")
                : ui.t("Mute Her notifications?", "静音 Her 通知？");
        String detail = muted
                ? ui.t("This turns notifications for this assistant back on across your devices. Each device’s notification settings still apply.",
                       "这会重新开启该助手在各台设备上的通知。各设备本身的通知设置仍然有效。")
                : ui.t("This mutes notifications from this assistant across your devices. You can still open Her and read its messages.",
                       "这会将该助手在各台设备上的通知静音。你仍然可以打开 Her 查看消息。");
        return new AlertDialog.Builder(activity).setTitle(title)
                .setMessage(assistant + " · " + computer + "\n\n" + detail)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(muted ? ui.t("Turn on", "开启") : ui.t("Mute", "静音"), (d, which) -> {
                    if (stillCurrent.getAsBoolean()) apply.run();
                }).create();
    }

    static boolean confirmed(JSONObject receipt, String botId, boolean muted) {
        return receipt != null && botId.equals(receipt.optString("botId"))
                && Boolean.valueOf(muted).equals(receipt.opt("muted"));
    }
}
