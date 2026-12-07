package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.provider.Settings;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/** Device preferences for RegisterPush. Android's notification permission is a separate choice. */
final class PushSettings {
    private static final String PREFS = "encrypted_push";
    private static final String ENABLED = "enabled";
    private static final String STARTED = "sessions_started", QUESTIONS = "questions", RESULTS = "results",
            HER_REPLIES = "her_replies", HER_REQUESTS = "her_requests";

    record Choices(boolean sessionsStarted, boolean questions, boolean results, boolean herReplies, boolean herRequests) {
        List<String> kinds() {
            List<String> kinds = new ArrayList<>();
            if (sessionsStarted) kinds.add("session_started");
            if (questions) {
                kinds.add("question");
                kinds.add("session_request");
            }
            if (results) {
                kinds.add("failure");
                kinds.add("turn_done");
            }
            if (herReplies && herRequests) kinds.add("her");
            else if (herReplies) kinds.add("her_reply");
            else if (herRequests) kinds.add("her_request");
            return kinds;
        }

        boolean allows(String kind, String herKind) {
            return switch (kind) {
                case "pairing" -> true;
                case "session_started" -> sessionsStarted;
                case "question", "session_request" -> questions;
                case "failure", "turn_done" -> results;
                case "her" -> switch (herKind) {
                    case "question", "approval" -> herRequests;
                    case "message" -> herReplies;
                    default -> false;
                };
                default -> false;
            };
        }
    }

    static boolean enabled(Context context) {
        return prefs(context).getBoolean(ENABLED, false);
    }

    static void setEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(ENABLED, enabled).apply();
        if (enabled) PushNotifications.ensureChannels(context);
        else PushNotifications.clear(context);
    }

    static List<String> kinds(Context context) { return choices(context).kinds(); }

    static boolean allows(Context context, String kind, String herKind) {
        return enabled(context) && choices(context).allows(kind, herKind);
    }

    static boolean systemAllowed(Context context) {
        if (Build.VERSION.SDK_INT >= 33
                && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        return manager != null && manager.areNotificationsEnabled();
    }

    private static Choices choices(Context context) {
        SharedPreferences prefs = prefs(context);
        return new Choices(prefs.getBoolean(STARTED, true), prefs.getBoolean(QUESTIONS, true),
                prefs.getBoolean(RESULTS, true), prefs.getBoolean(HER_REPLIES, true), prefs.getBoolean(HER_REQUESTS, true));
    }

    static void show(Activity activity, boolean configured, Runnable enable, Runnable changed) {
        HermeshUi ui = new HermeshUi(activity);
        boolean enabled = enabled(activity);
        boolean allowed = systemAllowed(activity);
        LinearLayout body = ui.column();
        ui.pad(body, 18, 8, 18, 12);
        ScrollView scrolling = ui.scroll(body);
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(ui.t("Notifications", "通知"))
                .setView(scrolling).setPositiveButton(android.R.string.ok, null).create();
        String status = !configured ? ui.t("Encrypted push is not configured in this build.", "此版本尚未配置加密推送。")
                : !enabled ? ui.t("Push notifications are off on this device.", "此设备未开启推送通知。")
                : !allowed ? ui.t("Android is blocking Hermesh notifications.", "Android 已阻止 Hermesh 通知。")
                : ui.t("Push notifications are enabled on this device.", "此设备已开启推送通知。");
        ui.add(body, ui.text(status, 15, configured && enabled && allowed ? GREEN : MUTED, true), MATCH, WRAP);
        ui.space(body, 8);
        if (configured && !enabled && enable != null) {
            ui.add(body, ui.action(ui.t("Enable notifications", "开启通知"), true, () -> {
                dialog.dismiss();
                enable.run();
            }), MATCH, WRAP);
            ui.space(body, 8);
        }
        if (configured && enabled) {
            if (!allowed && enable != null) {
                ui.add(body, ui.action(ui.t("Allow Android notifications", "允许 Android 通知"), true, () -> {
                    dialog.dismiss();
                    enable.run();
                }), MATCH, WRAP);
                ui.space(body, 6);
            }
            ui.add(body, ui.action(ui.t("Turn off notifications", "关闭通知"), false, () -> {
                setEnabled(activity, false);
                dialog.dismiss();
                if (changed != null) changed.run();
            }), MATCH, WRAP);
            ui.space(body, 8);
        }
        if (configured) {
            ui.add(body, ui.action(ui.t("Android notification settings", "Android 通知设置"), false,
                    () -> { dialog.dismiss(); openSystemSettings(activity, ui); }), MATCH, WRAP);
            ui.space(body, 12);
        }
        section(ui, body, ui.t("Session updates", "会话动态"));
        toggle(activity, ui, body, HER_REPLIES, ui.t("Her replies", "Her 的回复"), configured, changed);
        toggle(activity, ui, body, RESULTS, ui.t("Session results", "会话结果"), configured, changed);
        toggle(activity, ui, body, STARTED, ui.t("New sessions", "新会话"), configured, changed);
        ui.space(body, 8);
        section(ui, body, ui.t("Needs your attention", "待你处理"));
        toggle(activity, ui, body, HER_REQUESTS, ui.t("Her questions and approvals", "Her 的提问和批准请求"), configured, changed);
        toggle(activity, ui, body, QUESTIONS, ui.t("Session questions and permissions", "会话提问和权限请求"), configured, changed);
        ui.add(body, ui.text(ui.t("Connection requests are included whenever push is enabled.",
                "开启推送时始终包含连接请求。"), 13, MUTED, false), MATCH, WRAP);
        ui.space(body, 9);
        ui.add(body, ui.text(ui.t("Notification previews omit conversation text, commands, and pairing codes. Open Hermesh to review a request.",
                "通知预览不显示对话正文、命令或配对码。请打开 Hermesh 查看请求。"), 13, MUTED, false), MATCH, WRAP);
        dialog.show();
    }

    private static void section(HermeshUi ui, LinearLayout body, String title) {
        View heading = ui.title(title, 17);
        ui.add(body, heading, MATCH, WRAP);
    }

    private static void toggle(Activity activity, HermeshUi ui, LinearLayout body, String key, String label,
                               boolean configured, Runnable changed) {
        Switch control = new Switch(activity);
        control.setText(label);
        control.setMinHeight(ui.dp(48));
        control.setTextColor(ui.color(INK));
        control.setChecked(prefs(activity).getBoolean(key, true));
        control.setEnabled(configured);
        control.setOnCheckedChangeListener((button, value) -> {
            prefs(activity).edit().putBoolean(key, value).apply();
            PushNotifications.clearMuted(activity);
            if (changed != null) changed.run();
        });
        ui.add(body, control, MATCH, WRAP);
    }

    private static void openSystemSettings(Activity activity, HermeshUi ui) {
        try {
            activity.startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, activity.getPackageName()));
        } catch (ActivityNotFoundException unavailable) {
            Toast.makeText(activity, ui.t("Open the Hermesh notification settings in Android Settings.",
                    "请在 Android 设置中打开 Hermesh 的通知设置。"), Toast.LENGTH_SHORT).show();
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
