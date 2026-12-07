package ai.hermesh.android;

import android.app.Notification;
import android.content.Context;

import java.util.List;

final class PushSettingsCases {
    static void verify() {
        var all = new PushSettings.Choices(true, true, true, true, true);
        require(all.kinds().equals(List.of("session_started", "question", "session_request", "failure", "turn_done", "her")),
                "RegisterPush choices must match the iPhone, with pairing implicit");
        var replies = new PushSettings.Choices(false, false, false, true, false);
        require(replies.kinds().equals(List.of("her_reply")) && replies.allows("her", "message")
                        && !replies.allows("her", "approval") && !replies.allows("her", "question"),
                "Her replies must not enable Her requests");
        var requests = new PushSettings.Choices(false, false, false, false, true);
        require(requests.kinds().equals(List.of("her_request")) && requests.allows("her", "approval")
                        && requests.allows("her", "question") && !requests.allows("her", "message"),
                "Her requests must not enable Her replies");
        var quiet = new PushSettings.Choices(false, false, false, false, false);
        require(quiet.kinds().isEmpty() && quiet.allows("pairing", "") && !quiet.allows("question", "")
                        && !quiet.allows("session_request", "") && !quiet.allows("turn_done", "")
                        && !quiet.allows("failure", "") && !quiet.allows("session_started", ""),
                "only connection requests are implicit while the device is opted in");
        require(!all.allows("delete", "") && !all.allows("her", "arbitrary") && PushNotifications.channel("delete", "") == null
                        && PushNotifications.channel("her", "arbitrary") == null,
                "an unknown operation or Her subtype must not create a channel route");
        for (String kind : List.of("question", "session_request", "pairing")) {
            require(PushNotifications.channel(kind, "").visibility() == Notification.VISIBILITY_SECRET,
                    "interactive notices must not be displayed on secure lock screens: " + kind);
        }
        require(PushNotifications.channel("her", "approval").visibility() == Notification.VISIBILITY_SECRET
                        && PushNotifications.channel("turn_done", "").visibility() == Notification.VISIBILITY_PRIVATE,
                "Her approvals are secret; results use the private generic summary");
        String first = PushNotifications.tag("profile-binding", "question", "s_private");
        require(first.equals(PushNotifications.tag("profile-binding", "question", "s_private"))
                        && !first.contains("s_private") && !first.contains("profile-binding")
                        && !first.equals(PushNotifications.tag("other-profile", "question", "s_private"))
                        && !first.equals(PushNotifications.tag("profile-binding", "turn_done", "s_private")),
                "notification identity must be opaque, stable within one target, and separated by profile and kind");
    }

    static void verifyAndroid(Context context) {
        Notification secret = PushNotifications.preview(context, PushNotifications.Channel.PAIRING, "pairing", null);
        require(secret.visibility == Notification.VISIBILITY_SECRET && secret.publicVersion == null
                        && (secret.actions == null || secret.actions.length == 0),
                "a connection request must hide its content and offer no approval action on the lock screen");
        Notification privateResult = PushNotifications.preview(context, PushNotifications.Channel.SESSION_RESULT, "turn_done", null);
        require(privateResult.visibility == Notification.VISIBILITY_PRIVATE && privateResult.publicVersion != null
                        && privateResult.getChannelId().equals(PushNotifications.Channel.SESSION_RESULT.id)
                        && "Hermesh".contentEquals(privateResult.publicVersion.extras.getCharSequence(Notification.EXTRA_TITLE))
                        && (privateResult.actions == null || privateResult.actions.length == 0),
                "a result notification must offer only a generic public summary and no remote actions");
    }

    private static void require(boolean result, String problem) {
        if (!result) throw new AssertionError(problem);
    }
}
