package ai.hermesh.android;

import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;

/** FCM carries opaque data only. Decryption and profile validation are local. */
public final class PushFirebaseService extends FirebaseMessagingService {
    @Override public void onMessageReceived(RemoteMessage message) {
        String sealed = message.getData().get("n");
        if (sealed != null) PushNotifications.deliver(this, sealed);
    }

    @Override public void onNewToken(String token) {
        PushRegistration.tokenChanged(this);
    }
}
