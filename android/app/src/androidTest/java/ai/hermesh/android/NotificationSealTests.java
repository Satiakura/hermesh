package ai.hermesh.android;

import android.app.Notification;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;

import org.json.JSONObject;

import java.io.File;
import java.nio.file.Files;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;

/** Native HPKE plus Android's persistent, app-private Keystore tap handoff. */
final class NotificationSealTests {
    private static final long NOW = 1_780_000_100L;
    private static final String PUBLIC = "B6N8vBQgk8i3VdwbEOhstCY3StFqqFPtC9/AsrhtHHw=";
    // Independently generated synthetic RFC 9180 interoperability fixture.
    private static final String SEALED = "VxR2nRFr92Q2rnS8eT0sMK0ZA8WaxSc4BcfiaYtBDDbKuBonJz23qYHl5vDF9EGl"
            + "SH6BCHajky7PAvhHZ6Bi9H+ugF1WHOeZNoFLN5HPXCpAD/Ic4nJQ2W5bEM+rjX/TR+UjNHjN/DqgmUlGPJR"
            + "IqGGEuJlHUzNNSQqWc2Ufhi60W0ZhMZP8VJF32zg7m90em4E4aNheRF1O";
    private static final String QUICK_SEALED = "2HqcuLieyRHOjnzJfPYbb8N5NtI37mfymVbYkxEwGAauU+f8kEbFPTf9IAqvSy5R4hhGxxU6Qh5jppRJyrlGx8spspH+b"
            + "MHV1sxZ7Chz+A3dB7fYVrhTxIQ35nOb04zRGyFOGeAe/TsUnd9CzGysYZXU2z5tSYyZE0xGi0PsOpHDNakKCe2SBeupYpJxG6"
            + "SQsldK6g7D80twM2YWHwZbjvMEbibC7Qi0OW1vha5TgFx3ha/RsrCRAp8E";

    private NotificationSealTests() {}

    static void run(Context context) throws Exception {
        String alias = "hermesh.notice.fixture." + UUID.randomUUID();
        File directory = Files.createTempDirectory(context.getNoBackupFilesDir().toPath(), "notice-fixture-").toFile();
        byte[] secret = Base64.getDecoder().decode("AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=");
        try {
            String a = NotificationSeal.binding(status("o_fixture_a", "device_a"));
            String b = NotificationSeal.binding(status("o_fixture_b", "device_a"));
            String anotherDevice = NotificationSeal.binding(status("o_fixture_a", "device_b"));
            require(!a.equals(b) && !a.equals(anotherDevice), "both owner and trusted device key the notice storage");
            require(NotificationSeal.binding(status("o_fixture_a", "device_a").put("signedOut", true)).isEmpty(),
                    "signed-out workspace cannot receive notices");
            var store = new NotificationSeal.Store(directory, alias);
            require(store.open(SEALED, NOW) == null, "cold delivery without an activated profile is ignored");
            require(NotificationSeal.open(context.createDeviceProtectedStorageContext(), SEALED) == null,
                    "device-protected storage cannot open private notifications");
            store.sync(a);
            require(store.open(SEALED, NOW) == null, "delivery never provisions a notification key");
            store.writePrivate(a, secret);
            // A new store instance models a cold process reading persisted files.
            store = new NotificationSeal.Store(directory, alias);
            require(PUBLIC.equals(store.publicKey(a)), "registered public key matches native X25519");
            var notice = store.open(SEALED, NOW);
            require(notice != null && "question".equals(notice.route().kind())
                            && "s_fixture".equals(notice.route().sessionId()) && notice.route().machineId().isEmpty()
                            && "Fixture title".equals(notice.title()) && "Which file?".equals(notice.text()),
                    "cold native open shows only verified, sanitized fields");
            require(store.open(SEALED, NOW + 86_400) == null, "stale incoming envelopes do not display");

            String ticket = store.issue(notice, NOW);
            require(ticket != null && notice.route().equals(store.openTap(ticket, a, NOW)),
                    "an authenticated ticket routes on a fresh app open");
            require(store.openTap(ticket, b, NOW) == null && store.openTap(ticket, a, NOW + 800_000) == null,
                    "a different or long-expired profile ticket cannot navigate");
            require(store.issue(notice, NOW, true) == null, "older questions are only ordinary taps");

            NotificationSeal.Opened quick = store.open(QUICK_SEALED, NOW);
            require(quick != null && "m_abcdefghijklmnopqrstuvwx".equals(quick.route().machineId())
                    && quick.route().questionId().isEmpty(), "quick metadata is not an ordinary route");
            String ordinary = store.issue(quick, NOW);
            String answer = store.issue(quick, NOW, true);
            var answerRoute = store.openTap(answer, a, NOW, true);
            require(answerRoute != null && "req_fixture".equals(answerRoute.questionId())
                    && "s_fixture".equals(answerRoute.sessionId())
                    && quick.route().machineId().equals(answerRoute.machineId())
                    && answerRoute.answerExpiresAt() == NOW + 600,
                    "answer ticket opens only for the exact question and carries a bounded expiration");
            require(store.openTap(ordinary, a, NOW).questionId().isEmpty()
                    && store.openTap(answer, b, NOW, true) == null
                    && store.openTap(answer, a, NOW + 600, true) == null
                    && store.issue(quick, NOW + 600, true) == null,
                    "ordinary routing excludes answer hints; a stale notice cannot mint a fresh answer ticket");
            var purpose = store;
            rejects(() -> purpose.openTap(ordinary, a, NOW, true));
            rejects(() -> purpose.openTap(answer, a, NOW));

            byte[] altered = Base64.getUrlDecoder().decode(ticket);
            altered[altered.length - 1] ^= 1;
            var beforeSwitch = store;
            rejects(() -> beforeSwitch.openTap(Base64.getUrlEncoder().encodeToString(altered), a, NOW));
            byte[] alteredNotice = Base64.getDecoder().decode(SEALED);
            alteredNotice[alteredNotice.length - 1] ^= 1;
            rejects(() -> beforeSwitch.open(Base64.getEncoder().encodeToString(alteredNotice), NOW));

            store.sync(b);
            require(store.publicKey(a) == null && store.openTap(ticket, a, NOW) == null
                            && store.open(SEALED, NOW) == null && store.issue(notice, NOW) == null,
                    "switching profiles invalidates incoming and previously opened notifications");
            store.sync(a);
            require(PUBLIC.equals(store.publicKey(a)), "switching back keeps the public registration key");
            rejects(() -> beforeSwitch.openTap(ticket, a, NOW)); // old activation epoch
            rejects(() -> beforeSwitch.openTap(answer, a, NOW, true));
            store.clear();
            require(store.open(SEALED, NOW) == null, "deactivation survives closing the app");
            action(context);
        } finally {
            Arrays.fill(secret, (byte) 0);
            KeyStore keystore = KeyStore.getInstance("AndroidKeyStore");
            keystore.load(null);
            keystore.deleteEntry(alias);
            File[] files = directory.listFiles();
            if (files != null) for (File file : files) Files.deleteIfExists(file.toPath());
            Files.deleteIfExists(directory.toPath());
        }
    }

    private static void action(Context context) throws Exception {
        Intent target = new Intent(context, MainActivity.class).setAction(NotificationSeal.ACTION_ANSWER)
                .setIdentifier("fixture-" + UUID.randomUUID());
        PendingIntent answer = PendingIntent.getActivity(context, 0, target,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_ONE_SHOT);
        Intent deletion = NotificationDismissReceiver.intent(context, answer)
                .setIdentifier("fixture-" + UUID.randomUUID());
        PendingIntent remove = PendingIntent.getBroadcast(context, 0, deletion,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_ONE_SHOT);
        try {
            Notification quick = PushNotifications.preview(context, PushNotifications.Channel.SESSION_REQUEST,
                    "question", null, answer, remove);
            require(quick.visibility == Notification.VISIBILITY_SECRET && quick.publicVersion == null
                    && quick.actions != null && quick.actions.length == 1
                    && quick.actions[0].isAuthenticationRequired() && quick.actions[0].actionIntent.isActivity()
                    && quick.actions[0].actionIntent.isImmutable()
                    && (quick.actions[0].getRemoteInputs() == null || quick.actions[0].getRemoteInputs().length == 0),
                    "only an authenticated immutable Activity shortcut is shown; no text/choices on lock screen");
            require(remove.equals(quick.deleteIntent), "the system dismissal callback is attached to the question");
            Notification nonquestion = PushNotifications.preview(context, PushNotifications.Channel.SESSION_REQUEST,
                    "session_request", null, answer, remove);
            require((nonquestion.actions == null || nonquestion.actions.length == 0) && nonquestion.deleteIntent == null,
                    "tool/plan/secret requests do not get the answer action");
            new NotificationDismissReceiver().onReceive(context, deletion);
            require(PendingIntent.getActivity(context, 0, target,
                            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_ONE_SHOT | PendingIntent.FLAG_NO_CREATE) == null,
                    "dismissing the notification revokes its answer PendingIntent");
        } finally {
            answer.cancel();
            remove.cancel();
        }
    }

    private static JSONObject status(String owner, String device) throws Exception {
        return new JSONObject().put("initialized", true).put("ownerId", owner).put("deviceKeyId", device);
    }

    private interface Read { Object get() throws Exception; }

    private static void rejects(Read call) throws Exception {
        Object result;
        try {
            result = call.get();
        } catch (javax.crypto.AEADBadTagException | NativeCore.RpcException expected) {
            return;
        }
        require(result == null, "altered encrypted data was unexpectedly accepted");
    }

    private static void require(boolean truth, String description) {
        if (!truth) throw new AssertionError("Notification: " + description);
    }
}
