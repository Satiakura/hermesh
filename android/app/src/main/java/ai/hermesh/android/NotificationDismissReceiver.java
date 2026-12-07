package ai.hermesh.android;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** User dismissal revokes only this notification's immutable answer action. */
public final class NotificationDismissReceiver extends BroadcastReceiver {
    private static final String ANSWER = "ai.hermesh.android.notice_answer";

    static Intent intent(Context context, PendingIntent answer) {
        return new Intent(context, NotificationDismissReceiver.class).putExtra(ANSWER, answer);
    }

    @SuppressWarnings("deprecation") // The receiver runs on API 31 and is not externally addressable.
    @Override public void onReceive(Context context, Intent intent) {
        if (intent.getParcelableExtra(ANSWER) instanceof PendingIntent answer) answer.cancel();
    }
}
