package ai.hermesh.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.service.notification.StatusBarNotification;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

/** Only authenticated notices may produce a redacted Android notification or tap target. */
final class PushNotifications {
    private static final int NOTICE_ID = 1;
    private static final String TAG_PREFIX = "hermesh.push.";
    private static final long ONE_HOUR = 60 * 60 * 1000L;
    private static volatile Viewing viewing;

    private record Viewing(String binding, String session, String machine, String bot, String pairing) {}

    enum Channel {
        SESSION_REQUEST("hermesh.session.requests", "Session questions and permissions", "会话提问和权限请求", true),
        SESSION_RESULT("hermesh.session.results", "Session results", "会话结果", false),
        SESSION_STARTED("hermesh.session.started", "New sessions", "新会话", false),
        HER_REPLY("hermesh.her.replies", "Her replies", "Her 的回复", false),
        HER_REQUEST("hermesh.her.requests", "Her questions and approvals", "Her 的提问和批准请求", true),
        PAIRING("hermesh.connections", "Connection requests", "连接请求", true);

        final String id, english, chinese;
        final boolean sensitive;

        Channel(String id, String english, String chinese, boolean sensitive) {
            this.id = id;
            this.english = english;
            this.chinese = chinese;
            this.sensitive = sensitive;
        }

        int visibility() { return sensitive ? Notification.VISIBILITY_SECRET : Notification.VISIBILITY_PRIVATE; }

        int importance() {
            return sensitive ? NotificationManager.IMPORTANCE_HIGH
                    : this == SESSION_STARTED ? NotificationManager.IMPORTANCE_LOW : NotificationManager.IMPORTANCE_DEFAULT;
        }

        boolean allowed(Context context) {
            return switch (this) {
                case SESSION_REQUEST -> PushSettings.allows(context, "question", "");
                case SESSION_RESULT -> PushSettings.allows(context, "turn_done", "");
                case SESSION_STARTED -> PushSettings.allows(context, "session_started", "");
                case HER_REPLY -> PushSettings.allows(context, "her", "message");
                case HER_REQUEST -> PushSettings.allows(context, "her", "question");
                case PAIRING -> PushSettings.allows(context, "pairing", "");
            };
        }
    }

    static Channel channel(String kind, String herKind) {
        return switch (kind) {
            case "question", "session_request" -> Channel.SESSION_REQUEST;
            case "failure", "turn_done" -> Channel.SESSION_RESULT;
            case "session_started" -> Channel.SESSION_STARTED;
            case "her" -> switch (herKind) {
                case "message" -> Channel.HER_REPLY;
                case "question", "approval" -> Channel.HER_REQUEST;
                default -> null;
            };
            case "pairing" -> Channel.PAIRING;
            default -> null;
        };
    }

    static void setViewing(JSONObject status, String session, String machine, String bot, String pairing) {
        try {
            String binding = NotificationSeal.binding(status);
            viewing = binding.isEmpty() ? null : new Viewing(binding, session, machine, bot, pairing);
        } catch (Exception ignored) {
            clearViewing();
        }
    }

    static void clearViewing() { viewing = null; }

    static boolean deliver(Context context, String sealed) {
        if (!PushSettings.enabled(context) || !PushSettings.systemAllowed(context)) return false;
        NotificationSeal.Opened opened = NotificationSeal.open(context, sealed);
        if (opened == null) return false;
        NotificationSeal.Route route = opened.route();
        Channel channel = channel(route.kind(), opened.herKind());
        if (channel == null) return false;
        synchronized (PushNotifications.class) {
            if (!PushSettings.allows(context, route.kind(), opened.herKind())
                    || !PushSettings.systemAllowed(context) || alreadyShowing(opened)) return false;
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager == null) return false;
            createChannels(context, manager);
            NotificationChannel system = manager.getNotificationChannel(channel.id);
            if (system == null || system.getImportance() == NotificationManager.IMPORTANCE_NONE) return false;
            Intent target = NotificationSeal.tapIntent(context, opened, MainActivity.class);
            if (target == null) return false;
            String tag = tag(opened.profileBinding(), route.kind(), route.sessionId(), route.machineId(), route.botId(), route.pairingCode());
            // Identifier participates in PendingIntent matching but does not change the sealed
            // tap ticket. Different notices never replace each other's app-issued tap.
            target.setIdentifier(tag);
            PendingIntent tap = PendingIntent.getActivity(context, 0, target,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_ONE_SHOT | PendingIntent.FLAG_CANCEL_CURRENT);
            PendingIntent answer = null, dismissed = null;
            Intent answerTarget = channel == Channel.SESSION_REQUEST && "question".equals(route.kind())
                    ? NotificationSeal.answerIntent(context, opened, MainActivity.class) : null;
            if (answerTarget != null) {
                String answerId = tag + "." + UUID.randomUUID();
                answerTarget.setIdentifier(answerId);
                answer = PendingIntent.getActivity(context, 0, answerTarget,
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_ONE_SHOT);
                dismissed = PendingIntent.getBroadcast(context, 0,
                        NotificationDismissReceiver.intent(context, answer).setIdentifier(answerId),
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_ONE_SHOT);
            }
            try {
                // The older question may have allowed an answer even if this one does not.
                if ("question".equals(route.kind())) {
                    for (StatusBarNotification before : manager.getActiveNotifications()) {
                        if (before.getId() == NOTICE_ID && tag.equals(before.getTag())) {
                            cancelAction(before.getNotification());
                            break;
                        }
                    }
                }
                manager.notify(tag, NOTICE_ID, preview(context, channel, route.kind(), tap, answer, dismissed));
                return true;
            } catch (SecurityException permissionChanged) {
                tap.cancel();
                if (answer != null) answer.cancel();
                if (dismissed != null) dismissed.cancel();
                return false;
            }
        }
    }

    static void ensureChannels(Context context) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager != null) createChannels(context, manager);
    }

    private static void createChannels(Context context, NotificationManager manager) {
        HermeshUi ui = new HermeshUi(context);
        for (Channel category : Channel.values()) {
            NotificationChannel channel = new NotificationChannel(category.id, ui.t(category.english, category.chinese),
                    category.importance());
            channel.setLockscreenVisibility(category.visibility());
            manager.createNotificationChannel(channel);
        }
    }

    static Notification preview(Context context, Channel channel, String kind, PendingIntent tap) {
        return preview(context, channel, kind, tap, null, null);
    }

    static Notification preview(Context context, Channel channel, String kind, PendingIntent tap,
                                PendingIntent answer, PendingIntent dismissed) {
        HermeshUi ui = new HermeshUi(context);
        String title = switch (channel) {
            case SESSION_REQUEST -> ui.t("Session needs your attention", "你有一项会话待处理");
            case SESSION_RESULT -> kind.equals("failure") ? ui.t("Session turn failed", "会话轮次失败")
                    : ui.t("Session turn finished", "会话轮次已完成");
            case SESSION_STARTED -> ui.t("New session", "有新会话");
            case HER_REPLY -> ui.t("New reply from Her", "Her 有新回复");
            case HER_REQUEST -> ui.t("Her needs your attention", "Her 有事项待你处理");
            case PAIRING -> ui.t("New connection request", "有新连接请求");
        };
        String body = ui.t("Open Hermesh to review.", "请打开 Hermesh 查看。");
        Notification.Builder notification = new Notification.Builder(context, channel.id)
                .setSmallIcon(R.drawable.ic_notification)
                .setCategory(channel.sensitive ? Notification.CATEGORY_REMINDER : Notification.CATEGORY_STATUS)
                .setContentTitle(title).setContentText(body)
                .setContentIntent(tap).setAutoCancel(true)
                .setOnlyAlertOnce(true).setShowWhen(false).setTimeoutAfter(ONE_HOUR)
                .setVisibility(channel.visibility());
        if (channel == Channel.SESSION_REQUEST && "question".equals(kind) && answer != null) {
            notification.addAction(new Notification.Action.Builder(null, ui.t("Answer…", "回答…"), answer)
                    .setAuthenticationRequired(true).setAllowGeneratedReplies(false).build());
            if (dismissed != null) notification.setDeleteIntent(dismissed);
        }
        if (channel.visibility() == Notification.VISIBILITY_PRIVATE) {
            notification.setPublicVersion(new Notification.Builder(context, channel.id)
                    .setSmallIcon(R.drawable.ic_notification).setContentTitle("Hermesh").setContentText(body)
                    .setVisibility(Notification.VISIBILITY_PUBLIC).build());
        }
        return notification.build();
    }

    private static boolean alreadyShowing(NotificationSeal.Opened opened) {
        Viewing displayed = viewing;
        if (displayed == null || !opened.profileBinding().equals(displayed.binding())) return false;
        NotificationSeal.Route route = opened.route();
        return switch (route.kind()) {
            case "pairing" -> route.pairingCode().equals(displayed.pairing());
            case "her" -> route.machineId().equals(displayed.machine()) && route.botId().equals(displayed.bot());
            default -> route.sessionId().equals(displayed.session());
        };
    }

    static synchronized void clear(Context context) { clear(context, false); }

    static synchronized void clearMuted(Context context) { clear(context, true); }

    private static void clear(Context context, boolean mutedOnly) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null) return;
        List<Channel> channels = Arrays.asList(Channel.values());
        for (StatusBarNotification notice : manager.getActiveNotifications()) {
            if (notice.getTag() == null || !notice.getTag().startsWith(TAG_PREFIX)) continue;
            String id = notice.getNotification().getChannelId();
            if (!mutedOnly || channels.stream().noneMatch(channel -> channel.id.equals(id) && channel.allowed(context))) {
                if (notice.getNotification().contentIntent != null) notice.getNotification().contentIntent.cancel();
                cancelAction(notice.getNotification());
                manager.cancel(notice.getTag(), notice.getId());
            }
        }
    }

    private static void cancelAction(Notification notification) {
        if (notification.actions != null) {
            for (Notification.Action action : notification.actions) {
                if (action.actionIntent != null) action.actionIntent.cancel();
            }
        }
        if (notification.deleteIntent != null) notification.deleteIntent.cancel();
    }

    static String tag(String... fields) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String field : fields) {
                digest.update(field.getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
            }
            return TAG_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(Arrays.copyOf(digest.digest(), 16));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
