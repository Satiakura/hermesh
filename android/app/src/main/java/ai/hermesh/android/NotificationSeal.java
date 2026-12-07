package ai.hermesh.android;

import android.content.Context;
import android.content.Intent;
import android.os.UserManager;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.AtomicFile;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Set;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Profile-bound notice decryption and tap tickets without starting the owner core. */
final class NotificationSeal {
    static final String ACTION_TAP = "ai.hermesh.android.NOTIFICATION_OPEN";
    static final String ACTION_ANSWER = "ai.hermesh.android.NOTIFICATION_ANSWER";
    private static final String TICKET = "ai.hermesh.android.notice_ticket";
    private static final String KEY_ALIAS = "hermesh.notice.wrap.v1";
    private static final String KEYSTORE = "AndroidKeyStore";
    private static final int SEALED_MAX = 3000;
    private static final int BASE64_MAX = SEALED_MAX * 4 / 3;
    private static final int GCM_IV = 12;
    private static final int KEY_BLOB = 32 + GCM_IV + 16;
    private static final long NOTICE_AGE = Duration.ofHours(2).getSeconds();
    private static final long CLOCK_SKEW = Duration.ofMinutes(10).getSeconds();
    private static final long TICKET_AGE = Duration.ofDays(7).getSeconds();
    private static final long ANSWER_AGE = Duration.ofMinutes(10).getSeconds();
    private static final String HEX = "0123456789abcdef";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Object LOCK = new Object();
    private static final Set<String> SESSION_KINDS =
            Set.of("question", "session_request", "failure", "turn_done", "session_started");

    record Route(String kind, String machineId, String sessionId, String botId, String pairingCode,
                 String questionId, long answerExpiresAt) {
        static Route read(JSONObject json) {
            Route route = new Route(json.optString("kind"), json.optString("machineId"), json.optString("sessionId"),
                    json.optString("botId"), json.optString("pairingCode"), "", 0);
            if ("her".equals(route.kind) && validId(route.machineId) && optionalId(route.botId)
                    && route.sessionId.isEmpty() && route.pairingCode.isEmpty()) return route;
            if ("pairing".equals(route.kind) && validId(route.pairingCode)
                    && route.machineId.isEmpty() && route.sessionId.isEmpty() && route.botId.isEmpty()) return route;
            if (SESSION_KINDS.contains(route.kind) && validId(route.sessionId) && optionalId(route.machineId)
                    && route.botId.isEmpty() && route.pairingCode.isEmpty()) return route;
            return null;
        }

        Route answer(String question, long expiresAt) {
            if (!"question".equals(kind) || !machineId.matches("m_[a-z2-7]{24}")
                    || !sessionId.matches("[A-Za-z0-9_-]{1,128}")
                    || !question.matches("[A-Za-z0-9_-]{1,128}") || expiresAt <= 0) return null;
            return new Route(kind, machineId, sessionId, botId, pairingCode, question, expiresAt);
        }

        JSONObject ticket(long now) throws Exception {
            return new JSONObject().put("kind", kind).put("machineId", machineId).put("sessionId", sessionId)
                    .put("botId", botId).put("pairingCode", pairingCode).put("issuedAt", now);
        }
    }

    static final class Opened {
        private final Marker marker;
        private final Route route;
        private final String title, text, herKind, questionId;
        private final long at;

        private Opened(Marker marker, Route route, JSONObject json) {
            this.marker = marker;
            this.route = route;
            title = json.optString("title");
            text = json.optString("text");
            herKind = json.optString("herKind");
            questionId = json.opt("questionId") instanceof String question ? question : "";
            at = json.optLong("at");
        }

        Route route() { return route; }
        String title() { return title; }
        String text() { return text; }
        String herKind() { return herKind; }
        String profileBinding() { return marker.binding(); }
    }

    private record Marker(String binding, String epoch) {
        String encoded() { return binding + ":" + epoch; }
    }

    private NotificationSeal() {}

    /** Persist a fresh trusted status, or clear the active delivery profile if signed out. */
    static boolean syncProfile(Context context, JSONObject status) {
        synchronized (LOCK) {
            Store store = store(context);
            if (store == null) return false;
            try {
                store.sync(binding(status));
                return true;
            } catch (Exception ignored) {
                store.clear();
                return false;
            }
        }
    }

    /** Call before changing profiles or beginning sign-out to invalidate pending taps immediately. */
    static void clearProfile(Context context) {
        synchronized (LOCK) {
            Store store = store(context);
            if (store != null) store.clear();
        }
    }

    /** Standard Base64 for RegisterPush.noticePublicKey, local-only generation. */
    static String publicKey(Context context, JSONObject status) {
        synchronized (LOCK) {
            Store store = store(context);
            if (store == null) return null;
            try {
                return store.publicKey(binding(status));
            } catch (Exception | LinkageError ignored) {
                return null;
            }
        }
    }

    /** Incoming payloads never create a new local key or change the selected profile. */
    static Opened open(Context context, String sealed) {
        synchronized (LOCK) {
            Store store = store(context);
            if (store == null) return null;
            try {
                return store.open(sealed, now());
            } catch (Exception | LinkageError ignored) {
                return null;
            }
        }
    }

    /** An exported activity receives only an app-issued, authenticated local ticket. */
    static Intent tapIntent(Context context, Opened notice, Class<?> activity) {
        return ticketIntent(context, notice, activity, false);
    }

    static Intent answerIntent(Context context, Opened notice, Class<?> activity) {
        return ticketIntent(context, notice, activity, true);
    }

    static boolean isTapAction(String action) {
        return ACTION_TAP.equals(action) || ACTION_ANSWER.equals(action);
    }

    private static Intent ticketIntent(Context context, Opened notice, Class<?> activity, boolean answer) {
        synchronized (LOCK) {
            Store store = store(context);
            if (store == null || notice == null) return null;
            try {
                String ticket = store.issue(notice, now(), answer);
                if (ticket == null) return null;
                return new Intent(context, activity).setAction(answer ? ACTION_ANSWER : ACTION_TAP)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        .putExtra(TICKET, ticket);
            } catch (Exception ignored) {
                return null;
            }
        }
    }

    /** Trust no route extras, and recheck the current core status before routing. */
    static Route openTap(Context context, Intent intent, JSONObject status) {
        if (intent == null || !isTapAction(intent.getAction())) return null;
        synchronized (LOCK) {
            Store store = store(context);
            if (store == null) return null;
            try {
                return store.openTap(intent.getStringExtra(TICKET), binding(status), now(),
                        ACTION_ANSWER.equals(intent.getAction()));
            } catch (Exception ignored) {
                return null;
            }
        }
    }

    private static long now() { return Instant.now().getEpochSecond(); }

    static String binding(JSONObject status) throws Exception {
        if (status == null || !status.optBoolean("initialized") || status.optBoolean("signedOut")
                || status.optBoolean("removed") || status.optBoolean("machineOnly")) return "";
        String owner = status.optString("ownerId"), device = status.optString("deviceKeyId");
        if (!validId(owner) || !validId(device)) return "";
        byte[] bytes = ("hermesh-notice-profile-v1\0" + owner + "\0" + device).getBytes(StandardCharsets.UTF_8);
        return hex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static boolean validId(String value) { return value.matches("[a-zA-Z0-9_.:-]{1,256}"); }
    private static boolean optionalId(String value) { return value.isEmpty() || validId(value); }

    private static boolean recent(long time, long now, long age) {
        return time > 0 && time >= now - age && time <= now + CLOCK_SKEW;
    }

    private static byte[] random(int size) {
        byte[] bytes = new byte[size];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) result.append(HEX.charAt((b & 0xff) >>> 4)).append(HEX.charAt(b & 15));
        return result.toString();
    }

    private static Store store(Context context) {
        UserManager users = context.getSystemService(UserManager.class);
        // Credential-encrypted storage is available after the first unlock,
        // including subsequent times when the display is locked.
        if (context.isDeviceProtectedStorage() || users == null || !users.isUserUnlocked()) return null;
        File privateDir = context.getNoBackupFilesDir();
        return privateDir == null ? null : new Store(new File(privateDir, "notice"), KEY_ALIAS);
    }

    /** Package-visible for isolated native/Keystore instrumentation with its own alias and files. */
    static final class Store {
        private final File directory;
        private final String alias;
        private final AtomicFile active;

        Store(File directory, String alias) {
            this.directory = directory;
            this.alias = alias;
            active = file("active.v1");
        }

        void sync(String binding) throws Exception {
            if (binding.isEmpty()) {
                clear();
                return;
            }
            Marker old = marker();
            if (old != null && binding.equals(old.binding)) return;
            // Retire the previous activation before storing the new one.
            clear();
            write(active, new Marker(binding, hex(random(16))).encoded().getBytes(StandardCharsets.UTF_8));
        }

        void clear() { active.delete(); }

        String publicKey(String binding) throws Exception {
            Marker marker = marker();
            if (marker == null || !marker.binding.equals(binding)) return null;
            byte[] secret = privateKey(binding, true);
            try {
                byte[] key = NativeCore.noticePublicKey(secret);
                return key == null || key.length != 32 ? null : Base64.getEncoder().encodeToString(key);
            } finally {
                Arrays.fill(secret, (byte) 0);
            }
        }

        Opened open(String sealed, long now) throws Exception {
            if (sealed == null || sealed.length() > BASE64_MAX || sealed.length() <= 64) return null;
            Marker marker = marker();
            if (marker == null) return null;
            byte[] envelope = Base64.getDecoder().decode(sealed);
            if (envelope.length <= 48 || envelope.length > SEALED_MAX) return null;
            byte[] secret = privateKey(marker.binding, false);
            if (secret == null) return null;
            byte[] raw;
            try {
                raw = NativeCore.openNotice(secret, envelope);
            } finally {
                Arrays.fill(secret, (byte) 0);
            }
            if (raw == null) return null;
            try {
                JSONObject json = new JSONObject(new String(raw, StandardCharsets.UTF_8));
                Route route = Route.read(json);
                return route == null || !recent(json.optLong("at"), now, NOTICE_AGE) ? null : new Opened(marker, route, json);
            } finally {
                Arrays.fill(raw, (byte) 0);
            }
        }

        String issue(Opened notice, long now) throws Exception {
            return issue(notice, now, false);
        }

        String issue(Opened notice, long now, boolean answer) throws Exception {
            Marker marker = marker();
            if (marker == null || !marker.equals(notice.marker)) return null;
            JSONObject ticket = notice.route.ticket(now);
            if (answer) {
                long expiresAt = Math.min(notice.at, now) + ANSWER_AGE;
                Route route = notice.route.answer(notice.questionId, expiresAt);
                if (route == null || now >= expiresAt) return null;
                ticket.put("questionId", route.questionId()).put("answerExpiresAt", expiresAt);
            }
            byte[] raw = ticket.toString().getBytes(StandardCharsets.UTF_8);
            try {
                return Base64.getUrlEncoder().withoutPadding().encodeToString(
                        encrypt(raw, ticketDomain(marker, answer), false));
            } finally {
                Arrays.fill(raw, (byte) 0);
            }
        }

        Route openTap(String ticket, String binding, long now) throws Exception {
            return openTap(ticket, binding, now, false);
        }

        Route openTap(String ticket, String binding, long now, boolean answer) throws Exception {
            if (ticket == null || ticket.isEmpty() || ticket.length() > 2048) return null;
            Marker marker = marker();
            if (marker == null || !marker.binding.equals(binding)) return null;
            byte[] raw = decrypt(Base64.getUrlDecoder().decode(ticket), ticketDomain(marker, answer));
            try {
                JSONObject json = new JSONObject(new String(raw, StandardCharsets.UTF_8));
                long issuedAt = json.optLong("issuedAt");
                if (!recent(issuedAt, now, answer ? ANSWER_AGE : TICKET_AGE)) return null;
                Route route = Route.read(json);
                if (!answer || route == null) return route;
                long expiresAt = json.optLong("answerExpiresAt");
                if (expiresAt <= now || expiresAt > issuedAt + ANSWER_AGE) return null;
                return route.answer(json.optString("questionId"), expiresAt);
            } finally {
                Arrays.fill(raw, (byte) 0);
            }
        }

        private static String ticketDomain(Marker marker, boolean answer) {
            return (answer ? "answer-v1:" : "tap-v1:") + marker.encoded();
        }

        private Marker marker() throws Exception {
            byte[] bytes = read(active, 97);
            if (bytes == null) return null;
            String value = new String(bytes, StandardCharsets.UTF_8);
            if (!value.matches("[0-9a-f]{64}:[0-9a-f]{32}")) return null;
            return new Marker(value.substring(0, 64), value.substring(65));
        }

        private byte[] privateKey(String binding, boolean create) throws Exception {
            byte[] encrypted = read(file(binding + ".v1"), KEY_BLOB);
            if (encrypted != null) return decrypt(encrypted, "key-v1:" + binding);
            if (!create) return null;
            byte[] secret = random(32);
            try {
                writePrivate(binding, secret);
                return secret;
            } catch (Exception error) {
                Arrays.fill(secret, (byte) 0);
                throw error;
            }
        }

        void writePrivate(String binding, byte[] secret) throws Exception {
            if (secret.length != 32 || !binding.matches("[0-9a-f]{64}")) throw new IOException("Invalid notice key");
            write(file(binding + ".v1"), encrypt(secret, "key-v1:" + binding, true));
        }

        private AtomicFile file(String name) { return new AtomicFile(new File(directory, name)); }

        private static byte[] read(AtomicFile file, int max) throws IOException {
            try (FileInputStream input = file.openRead()) {
                byte[] buf = new byte[max + 1];
                int length = 0;
                while (length < buf.length) {
                    int count = input.read(buf, length, buf.length - length);
                    if (count == -1) break;
                    length += count;
                }
                if (length > max) throw new IOException("Invalid notice storage");
                return Arrays.copyOf(buf, length);
            } catch (FileNotFoundException ignored) {
                return null;
            }
        }

        private void write(AtomicFile file, byte[] bytes) throws IOException {
            if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Notice storage unavailable");
            FileOutputStream out = file.startWrite();
            try {
                out.write(bytes);
                file.finishWrite(out);
            } catch (IOException failure) {
                file.failWrite(out);
                throw failure;
            }
        }

        private SecretKey wrappingKey(boolean create) throws Exception {
            KeyStore store = KeyStore.getInstance(KEYSTORE);
            store.load(null);
            if (store.getKey(alias, null) instanceof SecretKey key) return key;
            if (!create) throw new IOException("No notice wrapping key");
            KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
            generator.init(new KeyGenParameterSpec.Builder(alias,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
            return generator.generateKey();
        }

        private byte[] encrypt(byte[] data, String domain, boolean create) throws Exception {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, wrappingKey(create));
            cipher.updateAAD(domain.getBytes(StandardCharsets.UTF_8));
            byte[] iv = cipher.getIV();
            if (iv == null || iv.length != GCM_IV) throw new IOException("Invalid notice IV");
            byte[] sealed = cipher.doFinal(data);
            byte[] result = Arrays.copyOf(iv, GCM_IV + sealed.length);
            System.arraycopy(sealed, 0, result, GCM_IV, sealed.length);
            return result;
        }

        private byte[] decrypt(byte[] data, String domain) throws Exception {
            if (data.length < GCM_IV + 16) throw new IOException("Invalid notice storage");
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, wrappingKey(false), new GCMParameterSpec(128, data, 0, GCM_IV));
            cipher.updateAAD(domain.getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(data, GCM_IV, data.length - GCM_IV);
        }
    }
}
