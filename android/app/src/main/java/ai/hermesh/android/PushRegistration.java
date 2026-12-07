package ai.hermesh.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import com.google.firebase.FirebaseApp;
import com.google.firebase.messaging.FirebaseMessaging;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Registers one selected device profile. An off/on change supersedes an older token request. */
final class PushRegistration implements AutoCloseable {
    private static final String PREFS = "android_push_registration";
    private static final String TOKEN_CHANGED = "firebase-token-changed";
    private static final String FCM = "PUSH_PLATFORM_FCM";
    private static final long REFRESH_MS = 600_000;
    private static final long RETRY_MS = 20_000;
    private final Context app;
    private final SharedPreferences prefs;
    private final HermeshClient client;
    private final Runnable changed;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService keys = Executors.newSingleThreadExecutor();
    private final Object binding = new Object();
    private final Runnable retry = this::pump;
    private JSONObject latest = new JSONObject();
    private Plan plan;
    private String suspendedOwner = "", suspendedDevice = "";
    private volatile int generation;
    private boolean foreground, busy, suspended, closed;
    private long nextAttempt;
    private enum State { OFF, WAITING, REGISTERED, ERROR }
    private State state = State.OFF;

    private record Plan(String owner, String device, boolean wanted, List<String> kinds) {
        boolean valid() { return !owner.isEmpty() && !device.isEmpty(); }
        String key() { return "registered:" + owner + ":" + device; }
    }

    PushRegistration(Context context, HermeshClient client, Runnable changed) {
        app = context.getApplicationContext();
        prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        this.client = client;
        this.changed = changed;
    }

    static void tokenChanged(Context context) {
        // Token stays in Firebase's storage. The next foreground sync reads it there.
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(TOKEN_CHANGED, System.currentTimeMillis()).apply();
    }

    boolean configured() {
        return FirebaseApp.getApps(app).stream().anyMatch(a -> FirebaseApp.DEFAULT_APP_NAME.equals(a.getName()));
    }

    boolean systemAllowed() {
        return PushSettings.systemAllowed(app);
    }

    String description(HermeshUi ui) {
        if (!configured()) return ui.t("This build has no Firebase configuration.", "当前安装包未配置 Firebase。");
        if (!PushSettings.enabled(app)) return ui.t("Background notifications are off.", "后台通知已关闭。");
        if (!systemAllowed()) return ui.t("Allow notifications in Android settings.", "请在 Android 系统设置中允许通知。");
        return switch (state) {
            case REGISTERED -> ui.t("Registered for this workspace.", "已为此工作台注册通知。");
            case ERROR -> ui.t("Registration failed. Check the relay’s Android push setup.", "注册失败，请检查中继的 Android 推送配置。");
            default -> ui.t("Waiting to register with the workspace.", "正在等待向工作台注册通知。");
        };
    }

    void setForeground(boolean active) {
        foreground = active;
        if (!active) main.removeCallbacks(retry);
    }

    void update(JSONObject snapshot) {
        if (closed) return;
        latest = snapshot;
        boolean valid = snapshot.optBoolean("initialized") && !snapshot.optBoolean("signedOut")
                && !snapshot.optBoolean("removed");
        String owner = snapshot.optString("ownerId"), device = snapshot.optString("deviceKeyId");
        if (suspended && valid && suspendedOwner.equals(owner) && suspendedDevice.equals(device)) return;
        suspended = false;
        boolean wanted = valid && configured() && PushSettings.enabled(app) && systemAllowed();
        Plan next = new Plan(valid ? owner : "", valid ? device : "", wanted,
                wanted ? List.copyOf(PushSettings.kinds(app)) : List.of());
        if (!next.equals(plan)) {
            Plan old = plan;
            plan = next;
            ++generation;
            nextAttempt = 0;
            if (!next.wanted || old != null && (!old.owner.equals(next.owner) || !old.device.equals(next.device))) {
                clearLocal();
            }
            setState(wanted ? State.WAITING : State.OFF);
        }
        pump();
    }

    void suspendProfile() {
        if (suspended) return;
        suspended = true;
        suspendedOwner = latest.optString("ownerId");
        suspendedDevice = latest.optString("deviceKeyId");
        ++generation;
        plan = null;
        nextAttempt = 0;
        main.removeCallbacks(retry);
        clearLocal();
        setState(State.OFF);
    }

    void resumeProfile(JSONObject snapshot) {
        suspended = false;
        update(snapshot);
    }

    private void clearLocal() {
        synchronized (binding) {
            NotificationSeal.clearProfile(app);
        }
        PushNotifications.clearViewing();
        PushNotifications.clear(app);
    }

    private void pump() {
        main.removeCallbacks(retry);
        Plan next = plan;
        if (closed || !foreground || suspended || busy || next == null || !next.valid()
                || !latest.optBoolean("relayConnected") || !client.isWorkspaceDevice(next.owner, next.device)) return;
        if (!next.wanted && !prefs.getBoolean(next.key(), false)) return;
        long observedTokenChange = prefs.getLong(TOKEN_CHANGED, 0);
        boolean rotated = next.wanted && observedTokenChange > prefs.getLong(next.key() + ":token", 0);
        long wait = nextAttempt - SystemClock.elapsedRealtime();
        if (wait > 0 && (!rotated || state != State.REGISTERED)) {
            main.postDelayed(retry, wait);
            return;
        }
        // A failed/token-stale callback must not issue an RPC for a replacement profile.
        int expected = generation;
        busy = true;
        if (!next.wanted) {
            dispatch(next, expected, "", "", observedTokenChange);
            return;
        }
        JSONObject snapshot = latest;
        keys.execute(() -> {
            String key = null;
            try {
                synchronized (binding) {
                    if (expected == generation) {
                        NotificationSeal.syncProfile(app, snapshot);
                        key = NotificationSeal.publicKey(app, snapshot);
                    }
                }
            } catch (Exception | LinkageError ignored) { }
            String resolved = key;
            main.post(() -> {
                if (closed || expected != generation || resolved == null || resolved.isEmpty()) {
                    finish(next, expected, false);
                    return;
                }
                try {
                    FirebaseMessaging.getInstance().getToken().addOnCompleteListener(task -> main.post(() -> {
                        String token = task.isSuccessful() ? task.getResult() : null;
                        if (closed || expected != generation || token == null || token.isEmpty()) {
                            finish(next, expected, false);
                            return;
                        }
                        if (!systemAllowed()) {
                            update(latest);
                            finish(next, expected, false);
                            return;
                        }
                        if (!foreground) {
                            busy = false;
                            return;
                        }
                        dispatch(next, expected, token, resolved, prefs.getLong(TOKEN_CHANGED, 0));
                    }));
                } catch (RuntimeException unavailable) {
                    finish(next, expected, false);
                }
            });
        });
    }

    private void dispatch(Plan next, int expected, String token, String key, long observedTokenChange) {
        if (!token.isEmpty()) prefs.edit().putBoolean(next.key(), true).apply();
        JSONObject request = new JSONObject(Map.of("platform", FCM, "token", token,
                "noticePublicKey", key, "kinds", new JSONArray(next.kinds)));
        client.registerPush(next.owner, next.device, request, (ignored, error) -> {
            if (error == null) {
                if (token.isEmpty()) prefs.edit().remove(next.key()).remove(next.key() + ":token").apply();
                else prefs.edit().putLong(next.key() + ":token", observedTokenChange).apply();
            }
            finish(next, expected, error == null);
        });
    }

    private void finish(Plan submitted, int expected, boolean success) {
        busy = false;
        if (closed) return;
        if (expected == generation && submitted.equals(plan)) {
            nextAttempt = SystemClock.elapsedRealtime() + (success ? REFRESH_MS : RETRY_MS);
            setState(success ? submitted.wanted ? State.REGISTERED : State.OFF
                    : submitted.wanted ? State.ERROR : State.OFF);
        }
        pump();
    }

    private void setState(State next) {
        if (state == next) return;
        state = next;
        changed.run();
    }

    @Override public void close() {
        closed = true;
        ++generation;
        main.removeCallbacks(retry);
        keys.shutdownNow();
        // Do not clear the local binding when the UI closes: FCM can wake a cold process.
    }
}
