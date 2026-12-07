package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;

import java.util.function.BooleanSupplier;

/** A local first-use disclosure. It does not authorize anything on the execution machine. */
final class HerSharingConsent {
    private static final String ACCEPTED = "accepted";
    private final Activity activity;
    private final HermeshUi ui;
    private final SharedPreferences preferences;
    private AlertDialog prompt;

    HerSharingConsent(Activity activity, HermeshUi ui) {
        this(activity, ui, activity.getSharedPreferences("her-sharing", Activity.MODE_PRIVATE));
    }

    HerSharingConsent(Activity activity, HermeshUi ui, SharedPreferences preferences) {
        this.activity = activity;
        this.ui = ui;
        this.preferences = preferences;
    }

    void request(String reference, BooleanSupplier stillCurrent, Runnable proceed) {
        request(reference, stillCurrent, proceed, () -> {});
    }

    void request(String reference, BooleanSupplier stillCurrent, Runnable proceed, Runnable cancelled) {
        if (prompt != null || !active(stillCurrent)) {
            cancelled.run();
            return;
        }
        if (preferences.getBoolean(ACCEPTED, false)) {
            proceed.run();
            return;
        }
        AlertDialog alert = new AlertDialog.Builder(activity)
                .setTitle(ui.t("Share data with third-party AI?", "要与第三方 AI 分享数据吗？"))
                .setMessage(disclosure(reference))
                .setNegativeButton(ui.t("Don’t allow", "不允许"), null)
                .setPositiveButton(ui.t("Allow AI sharing", "允许向 AI 分享数据"), (d, which) -> {
                    if (prompt != d || !active(stillCurrent)) return;
                    preferences.edit().putBoolean(ACCEPTED, true).apply();
                    prompt = null;
                    proceed.run();
                }).create();
        prompt = alert;
        alert.setOnDismissListener(d -> {
            if (prompt == alert) {
                prompt = null;
                cancelled.run();
            }
        });
        alert.show();
    }

    private String disclosure(String reference) {
        String detail = ui.t(
                "Data: messages, chat history, images, attachment contents, memory, and tool results, which may include data from connected services.\n\n"
                        + "Purpose: generate replies and carry out Her’s tasks, including scheduled tasks on your computer.\n\n"
                        + "Her sends data through your computer to the AI service configured there, including any custom provider or gateway.",
                "数据：消息、聊天记录、图片、附件内容、记忆和工具结果，其中可能包含来自已连接服务的数据。\n\n"
                        + "用途：生成回复并执行 Her 的任务，包括在电脑上运行的定时任务。\n\n"
                        + "Her 会通过你的电脑将数据发送到该电脑配置的 AI 服务，包括自定义服务商或网关。");
        int slash = reference.indexOf('/');
        if (slash <= 0 || slash == reference.length() - 1) return detail;
        return ui.t("Provider: ", "服务商：") + reference.substring(0, slash) + "\n"
                + ui.t("Model: ", "模型：") + reference.substring(slash + 1) + "\n\n" + detail;
    }

    private boolean active(BooleanSupplier stillCurrent) {
        return !activity.isFinishing() && !activity.isDestroyed() && stillCurrent.getAsBoolean();
    }

    void dismiss() {
        AlertDialog alert = prompt;
        prompt = null;
        if (alert != null) alert.dismiss();
    }
}
