package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/** Holds the owner's root keys in Android Keystore and mediates every use of them. */
final class DeviceSigner implements AutoCloseable {
    private static final String KEYSTORE = "AndroidKeyStore";
    private static final String ALIAS_PREFIX = "hermesh.owner.";
    private static final String IDENTITY = "hermesh.identity.v1.";
    private static final String ADMIN_COMMAND = IDENTITY + "AdminCommand";
    private static final String ERASE_ORDER = IDENTITY + "EraseOrder";
    private static final String BASE32 = "abcdefghijklmnopqrstuvwxyz234567";
    private static final Pattern REQUEST_ID = Pattern.compile("[A-Z0-9]{16}");
    private static final Pattern KEY_ID = Pattern.compile("[a-z2-7]{52}");
    private static final int AUTH_WINDOW_SECONDS = 30;
    private static final int AUTHENTICATORS = BiometricManager.Authenticators.BIOMETRIC_STRONG
            | BiometricManager.Authenticators.DEVICE_CREDENTIAL;
    private static final byte[] WATCH_REQUEST = utf8("{\"cancel\":true}");
    private static final int MAX_BATCH_SIZE = 32;
    private static final Set<String> MANAGED_PROVIDERS = Set.of("claude", "codex", "copilot",
            "opencode", "qwen", "auggie", "kimi", "qoder", "qoder-cn", "codebuddy", "grok");

    private final Activity activity;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService reader = worker("hermesh-signer-watch");
    private final ExecutorService keyWorker = worker("hermesh-signer-key");
    private final Map<String, Batch> pending = new LinkedHashMap<>();
    private final Set<String> keyRequests = new HashSet<>();

    // All UI state (including watch identity) belongs to the main thread.
    private boolean foreground;
    private boolean disposed;
    private Watch watch;
    private Batch active;
    private AlertDialog dialog;
    private CancellationSignal auth;
    private volatile ScreenApproval expectedScreen;
    private ScreenApproval screenAuth;
    private volatile HerPowerApproval expectedHerPower;
    private HerPowerApproval herPowerAuth;
    private volatile EraseApproval expectedErase;
    private volatile MaintenanceApproval expectedMaintenance;

    DeviceSigner(Activity activity) {
        this.activity = activity;
    }

    ScreenApproval expectScreen(String owner, String machine, String name, boolean interactive) {
        ScreenApproval screen = new ScreenApproval(owner, machine, name, Instant.now().plusSeconds(75), interactive);
        expectedScreen = screen;
        return screen;
    }

    void clearScreen(ScreenApproval screen) {
        if (screen != null && expectedScreen == screen) expectedScreen = null;
    }

    boolean isAuthenticating() { return auth != null; }

    boolean isAuthenticatingScreen() { return auth != null && screenAuth != null; }

    HerPowerApproval expectHerPower(String owner, String machine, String name, boolean enabled) {
        HerPowerApproval power = new HerPowerApproval(owner, machine, name, Instant.now().plusSeconds(75), enabled);
        expectedHerPower = power;
        return power;
    }

    void clearHerPower(HerPowerApproval power) {
        if (power != null && expectedHerPower == power) expectedHerPower = null;
    }

    boolean isAuthenticatingHerPower() {
        return auth != null && herPowerAuth != null && herPowerAuth == expectedHerPower
                && Instant.now().isBefore(herPowerAuth.until);
    }

    EraseApproval expectErase(String owner, String key) {
        Instant now = Instant.now();
        EraseApproval approval = new EraseApproval(owner, key, now, now.plusSeconds(100));
        expectedErase = approval;
        return approval;
    }

    void clearErase(EraseApproval approval) {
        if (expectedErase == approval) expectedErase = null;
    }

    MaintenanceApproval expectMaintenance(String owner, String key, String machine, String name, JSONObject operation) {
        MaintenanceApproval approval = new MaintenanceApproval(owner, key, machine, name,
                operation.optString("requestId"), operation.optString("provider"), operation.optString("action"),
                operation.optString("expectedVersion"), operation.optString("targetVersion"), Instant.now().plusSeconds(145));
        expectedMaintenance = approval;
        return approval;
    }

    void clearMaintenance(MaintenanceApproval approval) {
        if (expectedMaintenance == approval) expectedMaintenance = null;
    }

    void clearWorkspaceChanges() {
        expectedErase = null;
        expectedMaintenance = null;
    }

    void start() {
        main.post(() -> {
            if (disposed) return;
            foreground = true;
            ensureWatch();
            showNext();
        });
    }

    void stop() {
        main.post(() -> {
            foreground = false;
            // Android may cover the activity with its device credential screen.
            // Let that system prompt return before stopping the signer.
            if (auth == null) stopWatch();
        });
    }

    void cancelBackgroundAuthentication() {
        if (foreground) return;
        if (active != null && auth != null) {
            refuse(active, new ArrayList<>(active.requests.values()));
        }
        stopWatch();
    }

    @Override
    public void close() {
        main.post(() -> {
            disposed = true;
            expectedScreen = null;
            expectedHerPower = null;
            clearWorkspaceChanges();
            foreground = false;
            stopWatch();
            reader.shutdownNow();
            keyWorker.shutdown();
        });
    }

    private void ensureWatch() {
        if (watch != null || !foreground || disposed) return;
        Watch current = new Watch();
        watch = current;
        reader.execute(() -> read(current));
    }

    private void read(Watch current) {
        try {
            long id = NativeCore.openStream("WatchSigningRequests", WATCH_REQUEST);
            current.stream = id;
            while (!current.cancelled) {
                byte[] frame = NativeCore.nextFrame(id);
                if (frame == null) break;
                JSONObject request = object(frame);
                main.post(() -> {
                    if (watch == current) receive(request);
                });
            }
        } catch (NativeCore.RpcException | JSONException ignored) {
            // Core starts and pauses independently of this Activity. Reconnect below.
        } finally {
            if (current.stream != 0) NativeCore.closeStream(current.stream);
            main.post(() -> {
                if (watch != current) return;
                watch = null;
                main.postDelayed(this::ensureWatch, 1000);
            });
        }
    }

    private void stopWatch() {
        Watch stopped = watch;
        watch = null;
        if (stopped != null) {
            stopped.cancelled = true;
            if (stopped.stream != 0) NativeCore.closeStream(stopped.stream);
        }
        for (Batch batch : pending.values()) {
            batch.cancelled = true;
            main.removeCallbacks(batch.settle);
        }
        pending.clear();
        dismissApproval();
        active = null;
    }

    private void receive(JSONObject request) {
        String batchId = request.optString("batchId");
        if (request.optBoolean("cancel")) {
            Batch batch = pending.remove(batchId);
            if (batch != null) {
                batch.cancelled = true;
                main.removeCallbacks(batch.settle);
                if (active == batch) {
                    dismissApproval();
                    active = null;
                }
            }
            showNext();
            return;
        }
        String requestId = request.optString("requestId");
        if (request.optBoolean("show") || !REQUEST_ID.matcher(requestId).matches()) return;
        if (request.optBoolean("createRootKey") || request.optBoolean("deleteRootKey")) {
            if (keyRequests.add(requestId)) keyWorker.execute(() -> handleKey(request));
            return;
        }
        if (batchId.isEmpty()) {
            keyWorker.execute(() -> reject(request));
            return;
        }
        Batch batch = pending.get(batchId);
        if (batch == null) {
            batch = new Batch(batchId);
            pending.put(batchId, batch);
        }
        if (batch.requests.containsKey(requestId)) return;
        // A batch is shown only once its frames have settled. If a frame does
        // arrive later, revoke the displayed approval and show all requests again.
        if (active == batch) {
            dismissApproval();
            active = null;
        }
        batch.requests.put(requestId, request);
        batch.revision++;
        batch.ready = false;
        main.removeCallbacks(batch.settle);
        main.postDelayed(batch.settle, 180);
    }

    private void handleKey(JSONObject request) {
        String id = request.optString("requestId");
        try {
            KeyStore store = keyStore();
            if (request.optBoolean("createRootKey")) {
                KeyguardManager lock = activity.getSystemService(KeyguardManager.class);
                if (lock == null || !lock.isDeviceSecure()) {
                    throw new SignerException(text(
                            "请先在 Android 设置中启用 PIN、图案或密码，再重新配对。",
                            "Set a PIN, pattern or password in Android Settings, then retry pairing."));
                }
                String alias = ALIAS_PREFIX + id;
                if (!store.containsAlias(alias)) {
                    KeyPairGenerator generator = KeyPairGenerator.getInstance(
                            KeyProperties.KEY_ALGORITHM_EC, KEYSTORE);
                    generator.initialize(new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                            .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                            .setDigests(KeyProperties.DIGEST_SHA256)
                            .setUserAuthenticationRequired(true)
                            .setUserAuthenticationParameters(AUTH_WINDOW_SECONDS,
                                    KeyProperties.AUTH_BIOMETRIC_STRONG | KeyProperties.AUTH_DEVICE_CREDENTIAL)
                            .build());
                    generator.generateKeyPair();
                    store = keyStore();
                }
                complete(request, "publicKey", store.getCertificate(alias).getPublicKey().getEncoded());
            } else {
                String alias = aliasFor(store, request.optString("rootKeyId"));
                if (alias != null) store.deleteEntry(alias);
                complete(request, null, null);
            }
        } catch (SignerException ex) {
            reject(request);
            warn(ex.getMessage());
        } catch (Exception ex) {
            reject(request);
            warn(text("无法使用 Android 密钥库。", "Couldn't use Android Keystore."));
        } finally {
            main.post(() -> keyRequests.remove(id));
        }
    }

    private void showNext() {
        if (active != null || !foreground || disposed || activity.isFinishing()) return;
        Batch batch = pending.values().stream().filter(item -> item.ready).findFirst().orElse(null);
        if (batch == null) return;
        active = batch;
        int revision = batch.revision;
        List<JSONObject> requests = new ArrayList<>(batch.requests.values());
        ScreenApproval screen = expectedScreen;
        HerPowerApproval power = expectedHerPower;
        EraseApproval erase = expectedErase;
        MaintenanceApproval maintenance = expectedMaintenance;
        keyWorker.execute(() -> {
            try {
                List<Approval> approvals = prepare(requests, screen, power, erase, maintenance);
                main.post(() -> {
                    if (current(batch, revision)) askApproval(batch, revision, approvals);
                });
            } catch (Exception ex) {
                main.post(() -> {
                    if (!current(batch, revision)) return;
                    refuse(batch, requests);
                    warn(text("无法完整验证请求内容，已拒绝签名。",
                            "The request could not be fully verified and was declined."));
                });
            }
        });
    }

    private boolean current(Batch batch, int revision) {
        return !disposed && active == batch && !batch.cancelled && batch.revision == revision;
    }

    private static List<Approval> prepare(List<JSONObject> requests, ScreenApproval expectedScreen,
                                          HerPowerApproval expectedHerPower, EraseApproval expectedErase,
                                          MaintenanceApproval expectedMaintenance) throws Exception {
        if (requests.size() > MAX_BATCH_SIZE) throw new SignerException("Signing batch too large");
        KeyStore store = keyStore();
        Hints hints = Hints.load(requests);
        List<Approval> approvals = new ArrayList<>();
        for (JSONObject request : requests) {
            String type = request.getString("type");
            String keyId = request.getString("rootKeyId");
            String alias = aliasFor(store, keyId);
            if (alias == null) throw new SignerException("No matching owner key");
            byte[] body = bytes(request, "body");
            byte[] message = bytes(request, "message");
            byte[] prefix = utf8("hermesh-sig-v1\0" + type + "\0");
            byte[] expected = Arrays.copyOf(prefix, prefix.length + body.length);
            System.arraycopy(body, 0, expected, prefix.length, body.length);
            if (!MessageDigest.isEqual(message, expected)) {
                throw new SignerException("Signing input differs from the preview");
            }
            JSONObject decoded = object(NativeCore.signingBody(type, body));
            if (ERASE_ORDER.equals(type)) {
                if (requests.size() != 1) throw new SignerException("Unexpected erase signing batch");
                approvals.add(new Approval(request, alias, message, erasePreview(decoded, keyId, expectedErase, Instant.now()),
                        null, null, expectedErase, null));
            } else if (ADMIN_COMMAND.equals(type)) {
                if (requests.size() != 1) throw new SignerException("Unexpected admin signing batch");
                if (decoded.has("setHer")) {
                    approvals.add(new Approval(request, alias, message,
                            herPowerPreview(decoded, expectedHerPower, Instant.now()), null, expectedHerPower, null, null));
                } else if (decoded.has("maintainProvider")) {
                    approvals.add(new Approval(request, alias, message,
                            maintenancePreview(decoded, keyId, expectedMaintenance, Instant.now()),
                            null, null, null, expectedMaintenance));
                } else {
                    approvals.add(new Approval(request, alias, message,
                            screenPreview(decoded, expectedScreen, Instant.now()), expectedScreen, null, null, null));
                }
            } else {
                approvals.add(new Approval(request, alias, message, preview(type, decoded, keyId, hints),
                        null, null, null, null));
            }
        }
        return approvals;
    }

    private void askApproval(Batch batch, int revision, List<Approval> approvals) {
        if (!stillExpected(approvals)) {
            refuse(batch, requests(approvals));
            return;
        }
        StringBuilder details = new StringBuilder();
        for (Approval approval : approvals) {
            if (details.length() != 0) details.append("\n\n");
            details.append(approval.preview);
        }
        dialog = new AlertDialog.Builder(activity)
                .setTitle(text("确认授权", "Confirm authorization"))
                .setMessage(details)
                .setPositiveButton(text("继续验证", "Authenticate"),
                        (window, button) -> authenticate(batch, revision, approvals))
                .setNegativeButton(text("拒绝", "Decline"),
                        (window, button) -> refuse(batch, requests(approvals)))
                .setOnCancelListener(window -> refuse(batch, requests(approvals)))
                .show();
        dialog.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
    }

    private void authenticate(Batch batch, int revision, List<Approval> approvals) {
        dialog = null;
        if (!current(batch, revision)) return;
        if (!stillExpected(approvals)) {
            refuse(batch, requests(approvals));
            return;
        }
        CancellationSignal signal = new CancellationSignal();
        auth = signal;
        screenAuth = approvals.get(0).screen;
        herPowerAuth = approvals.get(0).herPower;
        try {
            new BiometricPrompt.Builder(activity)
                    .setTitle(text("Hermesh 授权请求", "Authorize Hermesh"))
                    .setSubtitle(text("使用生物识别或屏幕锁确认", "Use biometrics or your screen lock"))
                    .setAllowedAuthenticators(AUTHENTICATORS)
                    .build()
                    .authenticate(signal, activity.getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
                        @Override
                        public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                            if (!current(batch, revision) || auth != signal) return;
                            // Keep the watcher through a system credential Activity and through
                            // issuing the signatures, then honor any queued background transition.
                            keyWorker.execute(() -> sign(batch, revision, approvals));
                        }

                        @Override
                        public void onAuthenticationError(int error, CharSequence message) {
                            if (!current(batch, revision) || auth != signal) return;
                            auth = null;
                            refuse(batch, requests(approvals));
                            if (error != BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED
                                    && error != BiometricPrompt.BIOMETRIC_ERROR_CANCELED) warn(message);
                            if (!foreground) stopWatch();
                        }
                    });
        } catch (RuntimeException ex) {
            auth = null;
            refuse(batch, requests(approvals));
            warn(text("无法打开 Android 身份验证。", "Couldn't open Android authentication."));
        }
    }

    private void sign(Batch batch, int revision, List<Approval> approvals) {
        boolean failed = false;
        List<byte[]> signatures = new ArrayList<>();
        try {
            if (!stillExpected(approvals)) throw new SignerException("Admin request is no longer active");
            KeyStore store = keyStore();
            for (Approval approval : approvals) {
                if (batch.cancelled || batch.revision != revision) return;
                PrivateKey key = (PrivateKey) store.getKey(approval.alias, null);
                Signature signer = Signature.getInstance("SHA256withECDSA");
                signer.initSign(key);
                signer.update(approval.message);
                signatures.add(signer.sign());
            }
            for (int i = 0; i < approvals.size(); i++) {
                if (batch.cancelled || batch.revision != revision) return;
                if (!stillExpected(approvals)) throw new SignerException("Admin request is no longer active");
                complete(approvals.get(i).request, "signature", signatures.get(i));
            }
        } catch (Exception ex) {
            failed = true;
            for (Approval approval : approvals) reject(approval.request);
        } finally {
            boolean didFail = failed;
            main.post(() -> {
                if (!current(batch, revision)) return;
                auth = null;
                finish(batch);
                if (didFail) warn(text("Android 未能签署该请求。", "Android couldn't sign this request."));
                if (!foreground) stopWatch();
            });
        }
    }

    private void refuse(Batch batch, List<JSONObject> requests) {
        if (active != batch) return;
        keyWorker.execute(() -> requests.forEach(DeviceSigner::reject));
        finish(batch);
    }

    private void finish(Batch batch) {
        pending.remove(batch.id);
        dismissApproval();
        active = null;
        showNext();
    }

    private void dismissApproval() {
        screenAuth = null;
        herPowerAuth = null;
        if (dialog != null) {
            dialog.dismiss();
            dialog = null;
        }
        if (auth != null) {
            CancellationSignal signal = auth;
            auth = null;
            signal.cancel();
        }
    }

    private boolean stillExpected(List<Approval> approvals) {
        Instant now = Instant.now();
        return approvals.stream().allMatch(a -> (a.screen == null
                || a.screen == expectedScreen && now.isBefore(a.screen.until))
                && (a.herPower == null || a.herPower == expectedHerPower && now.isBefore(a.herPower.until))
                && (a.erase == null || a.erase == expectedErase && now.isBefore(a.erase.until))
                && (a.maintenance == null || a.maintenance == expectedMaintenance && now.isBefore(a.maintenance.until)));
    }

    private void warn(CharSequence text) {
        main.post(() -> {
            if (!disposed && text != null && text.length() > 0) {
                Toast.makeText(activity, text, Toast.LENGTH_LONG).show();
            }
        });
    }

    private static List<JSONObject> requests(List<Approval> approvals) {
        return approvals.stream().map(approval -> approval.request).collect(
                java.util.stream.Collectors.toList());
    }

    private static void complete(JSONObject request, String field, byte[] value)
            throws JSONException, NativeCore.RpcException {
        JSONObject reply = new JSONObject().put("requestId", request.getString("requestId"));
        if (field != null) reply.put(field, Base64.encodeToString(value, Base64.NO_WRAP));
        NativeCore.unary("CompleteSigningRequest", utf8(reply.toString()), 10_000);
    }

    private static void reject(JSONObject request) {
        try {
            JSONObject reply = new JSONObject().put("requestId", request.getString("requestId"))
                    .put("rejected", true);
            NativeCore.unary("CompleteSigningRequest", utf8(reply.toString()), 10_000);
        } catch (JSONException | NativeCore.RpcException ignored) {
            // A timed out request was already removed by the core.
        }
    }

    private static KeyStore keyStore() throws Exception {
        KeyStore store = KeyStore.getInstance(KEYSTORE);
        store.load(null);
        return store;
    }

    private static String aliasFor(KeyStore store, String id) throws Exception {
        if (!KEY_ID.matcher(id).matches()) return null;
        Enumeration<String> aliases = store.aliases();
        while (aliases.hasMoreElements()) {
            String alias = aliases.nextElement();
            if (!alias.startsWith(ALIAS_PREFIX)) continue;
            Certificate cert = store.getCertificate(alias);
            if (cert != null && fingerprint(cert.getPublicKey().getEncoded()).equals(id)) return alias;
        }
        return null;
    }

    static String fingerprint(byte[] spki) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(spki);
        StringBuilder output = new StringBuilder(52);
        int value = 0;
        int bits = 0;
        for (byte b : hash) {
            value = (value << 8) | (b & 0xff);
            bits += 8;
            while (bits >= 5) {
                bits -= 5;
                output.append(BASE32.charAt((value >>> bits) & 31));
            }
        }
        if (bits != 0) output.append(BASE32.charAt((value << (5 - bits)) & 31));
        return output.toString();
    }

    static String preview(String type, JSONObject body, String keyId, Hints hints) throws Exception {
        if (!type.startsWith(IDENTITY)) throw new SignerException("Unknown signing request");
        String title;
        String explanation = "";
        Set<String> hashed = Set.of();
        switch (type.substring(IDENTITY.length())) {
            case "PairingRequest":
                ensureFields(body, "kind", "subjectPublicKey", "label", "hostname", "platform",
                        "ownerId", "createdAt", "inviteProof");
                if (!"PAIRING_KIND_DEVICE".equals(body.optString("kind"))
                        || !"android".equals(body.optString("platform"))
                        || !keyId.equals(fingerprint(bytes(body, "subjectPublicKey")))) {
                    throw new SignerException("Pairing does not identify this Android key");
                }
                title = text("申请加入为可信设备", "Request access as a trusted device");
                hashed = Set.of("subjectPublicKey", "inviteProof");
                break;
            case "OwnerDeviceCert":
                ensureFields(body, "ownerId", "devicePublicKey", "label", "issuedAt");
                bytes(body, "devicePublicKey");
                title = text("授权本机同步账号", "Authorize this device to sync the account");
                hashed = Set.of("devicePublicKey");
                break;
            case "RootCert":
                ensureFields(body, "ownerId", "rootKeys", "version", "issuedAt", "custodialPolicy");
                long version = body.optLong("version");
                String policy = body.optString("custodialPolicy", "CUSTODIAL_POLICY_UNSPECIFIED");
                if (version < 1 || !Set.of("CUSTODIAL_POLICY_UNSPECIFIED", "CUSTODIAL_POLICY_ALLOWED",
                        "CUSTODIAL_POLICY_DENIED").contains(policy)) {
                    throw new SignerException("Unsupported owner certificate");
                }
                JSONArray keys = body.getJSONArray("rootKeys");
                Map<String, String> next = new LinkedHashMap<>();
                for (int i = 0; i < keys.length(); i++) {
                    JSONObject key = keys.getJSONObject(i);
                    ensureFields(key, "publicKey", "label", "platform");
                    String id = fingerprint(bytes(key, "publicKey"));
                    if (next.putIfAbsent(id, key.optString("label")) != null) {
                        throw new SignerException("Duplicate trusted-device key");
                    }
                    key.remove("publicKey");
                    key.put("keyId", id);
                }
                if (!next.containsKey(keyId) || version == 1 && (keys.length() != 1
                        || !body.optString("ownerId").equals("o_" + keyId.substring(0, 24)))) {
                    throw new SignerException("This request does not retain the current trusted device");
                }
                RootPreview root = rootPreview(version, next, keyId, policy, hints.devices);
                title = root.title;
                explanation = root.details;
                break;
            case "MachineCert":
                ensureFields(body, "ownerId", "machineId", "machinePublicKey", "issuedAt", "deviceKeyId");
                String machineId = body.optString("machineId");
                if (!machineId.equals("m_" + fingerprint(bytes(body, "machinePublicKey")).substring(0, 24))) {
                    throw new SignerException("Machine key does not match its ID");
                }
                JSONObject machine = hints.machines.get(machineId);
                title = machine == null
                        ? text("允许此电脑接入账号", "Connect this computer to the account")
                        : text("为电脑重新签发凭证", "Reissue this computer's credential")
                        + ": " + displayValue(machine.optString("machineName", machineId));
                hashed = Set.of("machinePublicKey");
                break;
            case "Grant":
                ensureFields(body, "ownerId", "grantId", "version", "clientId", "clientPublicKey",
                        "clientLabel", "machineIds", "projectIds", "agents", "taskVisibility",
                        "maxConcurrentSessions", "notBefore", "expiresAt", "custodian",
                        "clientIcon", "clientImage", "herMachineId", "maxRuntimeMode");
                long grantVersion = body.optLong("version");
                String clientId = body.optString("clientId");
                if (grantVersion < 1 || body.optString("grantId").isEmpty()
                        || !clientId.equals("c_" + fingerprint(bytes(body, "clientPublicKey")).substring(0, 24))) {
                    throw new SignerException("Agent key does not match this grant");
                }
                title = (grantVersion == 1 ? text("授予代理访问权限", "Grant access to this agent")
                        : text("重新签发代理授权", "Reissue this agent's access grant"))
                        + ": " + displayValue(body.optString("clientLabel", clientId));
                explanation = grantPreview(body, hints.clients.get(body.optString("grantId")));
                hashed = Set.of("clientPublicKey", "clientImage");
                break;
            default:
                throw new SignerException("Unsupported signing request");
        }
        for (String key : hashed) {
            if (body.has(key)) body.put(key, text("指纹：", "Fingerprint: ") + fingerprint(bytes(body, key)));
        }
        StringBuilder display = new StringBuilder(title).append(explanation);
        describe(body, display, "");
        return display.toString();
    }

    static String screenPreview(JSONObject body, ScreenApproval expected, Instant now) throws Exception {
        ensureFields(body, "ownerId", "targetMachineId", "commandId", "expiresAt", "openScreen");
        JSONObject command = body.optJSONObject("openScreen");
        Instant expires = Instant.parse(body.getString("expiresAt"));
        if (expected == null || !now.isBefore(expected.until) || !now.isBefore(expires)
                || expires.isAfter(now.plusSeconds(60)) || command == null || command.length() != 0
                || !body.optString("commandId").matches("[A-Z0-9]{16}")
                || !expected.owner.matches("o_[a-z2-7]{24}") || !expected.machine.matches("m_[a-z2-7]{24}")
                || !expected.owner.equals(body.optString("ownerId"))
                || !expected.machine.equals(body.optString("targetMachineId"))) {
            throw new SignerException("Screen signing target does not match the requested workspace");
        }
        String action = expected.interactive ? text("控制远程桌面", "Control remote desktop")
                : text("查看远程屏幕", "View remote screen");
        return action + ": " + displayValue(expected.name)
                + "\n" + text("电脑 ID", "Computer ID") + ": " + expected.machine;
    }

    static String herPowerPreview(JSONObject body, HerPowerApproval expected, Instant now) throws Exception {
        ensureFields(body, "ownerId", "targetMachineId", "commandId", "expiresAt", "setHer");
        JSONObject command = body.getJSONObject("setHer");
        ensureFields(command, "enabled", "erase");
        Object enabled = command.has("enabled") ? command.get("enabled") : false;
        Object erase = command.has("erase") ? command.get("erase") : false;
        Instant expires = Instant.parse(body.getString("expiresAt"));
        if (expected == null || !now.isBefore(expected.until) || !now.isBefore(expires)
                || expires.isAfter(now.plusSeconds(300))
                || !(enabled instanceof Boolean) || !enabled.equals(expected.enabled) || !Boolean.FALSE.equals(erase)
                || !REQUEST_ID.matcher(body.optString("commandId")).matches()
                || !expected.owner.matches("o_[a-z2-7]{24}") || !expected.machine.matches("m_[a-z2-7]{24}")
                || !expected.owner.equals(body.optString("ownerId"))
                || !expected.machine.equals(body.optString("targetMachineId"))) {
            throw new SignerException("Her power request does not match the requested workspace and action");
        }
        return (expected.enabled ? text("启用 Her", "Turn on Her") : text("停用 Her", "Turn off Her"))
                + ": " + displayValue(expected.name)
                + "\n" + text("电脑 ID", "Computer ID") + ": " + expected.machine;
    }

    static String erasePreview(JSONObject body, String key, EraseApproval expected, Instant now) throws Exception {
        ensureFields(body, "ownerId", "eraseId", "issuedAt");
        Instant issued = Instant.parse(body.getString("issuedAt"));
        if (expected == null || !now.isBefore(expected.until) || issued.isBefore(expected.started.minusSeconds(5))
                || issued.isAfter(now.plusSeconds(5)) || !expected.owner.matches("o_[a-z2-7]{24}")
                || !KEY_ID.matcher(key).matches() || !expected.key.equals(key)
                || !expected.owner.equals(body.optString("ownerId")) || !body.optString("eraseId").matches("[0-9a-f]{32}")) {
            throw new SignerException("Erase order does not match the requested workspace and device");
        }
        return text("清除整个工作台", "Erase this entire workspace") + "\n" + expected.owner + "\n"
                + text("这将取消其他设备的配对，并清除 Hermesh 的工作台数据。此操作无法撤销。",
                "This unpairs the other devices and erases Hermesh data for this workspace. It cannot be undone.");
    }

    static String maintenancePreview(JSONObject body, String key, MaintenanceApproval expected, Instant now)
            throws Exception {
        ensureFields(body, "ownerId", "targetMachineId", "commandId", "expiresAt", "maintainProvider");
        JSONObject operation = body.getJSONObject("maintainProvider");
        ensureFields(operation, "requestId", "provider", "action", "expectedVersion", "targetVersion");
        Instant expires = Instant.parse(body.getString("expiresAt"));
        if (expected == null || !now.isBefore(expected.until) || !now.isBefore(expires)
                || expires.isAfter(now.plusSeconds(300)) || !KEY_ID.matcher(key).matches() || !expected.key.equals(key)
                || !REQUEST_ID.matcher(body.optString("commandId")).matches()
                || !expected.owner.matches("o_[a-z2-7]{24}") || !expected.machine.matches("m_[a-z2-7]{24}")
                || !expected.owner.equals(body.optString("ownerId")) || !expected.machine.equals(body.optString("targetMachineId"))
                || !expected.request.matches("[A-Za-z0-9_-]{8,80}") || !expected.request.equals(operation.optString("requestId"))
                || !MANAGED_PROVIDERS.contains(expected.provider) || !expected.provider.equals(operation.optString("provider"))
                || !expected.action.equals(operation.optString("action"))
                || !expected.expectedVersion.equals(operation.optString("expectedVersion"))
                || !expected.targetVersion.equals(operation.optString("targetVersion"))) {
            throw new SignerException("Provider request does not match the selected workspace, machine and operation");
        }
        String action = switch (expected.action) {
            case "install" -> text("安装编码智能体", "Install coding agent");
            case "update" -> text("更新编码智能体", "Update coding agent");
            case "verify" -> text("检查编码智能体", "Verify coding agent");
            case "cancel" -> text("取消安装或更新", "Cancel install or update");
            case "enable_auto" -> text("开启编码智能体自动更新", "Turn on automatic coding agent updates");
            case "disable_auto" -> text("关闭编码智能体自动更新", "Turn off automatic coding agent updates");
            default -> throw new SignerException("Unsupported Android provider operation");
        };
        return action + ": " + expected.provider + "\n" + displayValue(expected.name) + " (" + expected.machine + ")"
                + (expected.targetVersion.isEmpty() ? "" : "\n" + text("目标版本", "Target version")
                + ": " + displayValue(expected.targetVersion));
    }

    private static RootPreview rootPreview(long version, Map<String, String> next, String signingKey,
                                           String policy, Map<String, JSONObject> previous) {
        if (version == 1) {
            return new RootPreview(text("创建账号的管理密钥", "Create this account's owner identity"),
                    "\n" + text("此 Android 将成为第一台可信设备。", "This Android becomes the first trusted device."));
        }
        StringBuilder details = new StringBuilder();
        boolean compare = previous.containsKey(signingKey);
        boolean added = false, removed = false;
        if (compare) {
            for (Map.Entry<String, JSONObject> device : previous.entrySet()) {
                if (next.containsKey(device.getKey())) continue;
                removed = true;
                JSONObject was = device.getValue();
                details.append('\n').append(text("移除：", "Remove: "))
                        .append(displayValue(was.optString("label", device.getKey()))).append(" (")
                        .append(safeDisplay(device.getKey())).append(')');
                String machine = was.optString("machineId");
                if (!machine.isEmpty()) {
                    details.append('\n').append(text("此设备的电脑也将解除连接：", "Also disconnect its computer: "))
                            .append(displayValue(machine));
                }
            }
            for (Map.Entry<String, String> device : next.entrySet()) {
                if (previous.containsKey(device.getKey())) continue;
                added = true;
                details.append('\n').append(text("添加：", "Add: "))
                        .append(displayValue(device.getValue())).append(" (").append(device.getKey()).append(')');
            }
            if (removed) details.append('\n').append(text("移除后，此设备将不能批准新设备、电脑或代理。",
                    "The removed device will no longer be able to approve devices, computers, or agents."));
            if (added) details.append('\n').append(text("新设备可以批准设备、电脑和代理。", "New trusted devices can approve devices, computers, and agents."));
        } else {
            details.append('\n').append(text("无法读取原有设备名单；签名后将采用下面这份名单。",
                    "The previous device list is unavailable. Signing sets the list shown below."));
        }
        String title = text("更新可信设备名单", "Update the trusted devices");
        if (removed && !added) title = text("移除可信设备", "Remove trusted devices");
        else if (added && !removed) title = text("添加可信设备", "Add trusted devices");
        if ("CUSTODIAL_POLICY_ALLOWED".equals(policy)) {
            if (compare && !added && !removed) title = text("设置 MCP 为开启", "Set MCP connections to on");
            details.append('\n').append(text("MCP 开启：每个连接仍需批准；服务端保存连接的密钥。",
                    "MCP is on: each connection still requires approval, and its server holds its key."));
        } else if ("CUSTODIAL_POLICY_DENIED".equals(policy)) {
            if (compare && !added && !removed) title = text("设置 MCP 为关闭", "Set MCP connections to off");
            details.append('\n').append(text("MCP 关闭：已连接的 MCP 应用将失去访问权限。",
                    "MCP is off: connected MCP apps lose access."));
        }
        return new RootPreview(title, details.toString());
    }

    private static String grantPreview(JSONObject grant, JSONObject previous) {
        StringBuilder details = new StringBuilder();
        if (grant.optLong("version") > 1) {
            if (previous != null && previous.optLong("grantVersion") < grant.optLong("version")
                    && grant.optString("clientId").equals(previous.optString("clientId"))) {
                change(details, "clientLabel", previous.opt("label"), grant.opt("clientLabel"));
                change(details, "expiresAt", previous.opt("expiresAt"), grant.opt("expiresAt"));
                change(details, "custodian", previous.opt("custodian"), grant.opt("custodian"));
                JSONObject spec = previous.optJSONObject("spec");
                if (spec != null) for (String field : List.of("machineIds", "projectIds", "agents",
                        "taskVisibility", "maxConcurrentSessions", "maxRuntimeMode")) {
                    change(details, field, spec.opt(field), grant.opt(field));
                }
            } else {
                details.append('\n').append(text("无法比较旧授权，请核对下列新权限。",
                        "The previous grant could not be compared. Review the new permissions below."));
            }
            details.append('\n').append(text("此凭证取代旧版本。", "This credential replaces the previous version."));
        }
        if (grant.optString("maxRuntimeMode", "RUNTIME_MODE_UNSPECIFIED").equals("RUNTIME_MODE_UNSPECIFIED")) {
            details.append('\n').append(text("此授权未另设权限模式上限；将采用电脑上的策略。",
                    "This grant sets no additional runtime limit; the computer's policy applies."));
        }
        return details.toString();
    }

    private static void change(StringBuilder out, String field, Object before, Object after) {
        String oldValue = comparisonValue(before);
        String newValue = comparisonValue(after);
        if (!oldValue.equals(newValue)) {
            out.append('\n').append(fieldName(field)).append(": ").append(oldValue).append(" → ").append(newValue);
        }
    }

    private static String comparisonValue(Object value) {
        if (value == null || value == JSONObject.NULL || "".equals(value)) return "—";
        if (value instanceof JSONArray values) {
            Set<String> entries = new java.util.TreeSet<>();
            for (int i = 0; i < values.length(); i++) entries.add(displayValue(values.opt(i)));
            return String.join(", ", entries);
        }
        return displayValue(value);
    }

    private static void describe(JSONObject body, StringBuilder out, String indent) throws JSONException {
        var keys = body.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            Object value = body.get(key);
            out.append('\n').append(indent).append(fieldName(key)).append(":");
            if (value instanceof JSONArray list) {
                for (int i = 0; i < list.length(); i++) {
                    Object entry = list.get(i);
                    if (entry instanceof JSONObject row) {
                        out.append('\n').append(indent).append("  ").append(i + 1).append('.');
                        describe(row, out, indent + "    ");
                    } else {
                        out.append(i == 0 ? " " : ", ").append(displayValue(entry));
                    }
                }
            } else {
                out.append(' ').append(displayValue(value));
            }
        }
    }

    private static String fieldName(String field) {
        return switch (field) {
            case "ownerId" -> text("账号 ID", "Account ID");
            case "devicePublicKey", "subjectPublicKey", "machinePublicKey", "clientPublicKey", "keyId"
                    -> text("密钥", "Key");
            case "deviceKeyId" -> text("所属可信设备的密钥", "Associated trusted device key");
            case "kind" -> text("类型", "Type");
            case "label", "clientLabel" -> text("名称", "Name");
            case "hostname" -> text("主机名", "Hostname");
            case "platform" -> text("系统", "Platform");
            case "createdAt", "issuedAt" -> text("签发时间", "Issued at");
            case "inviteProof" -> text("邀请凭据", "Invitation proof");
            case "rootKeys" -> text("可信设备", "Trusted devices");
            case "version" -> text("版本", "Version");
            case "custodialPolicy" -> text("MCP 连接策略", "MCP access policy");
            case "machineId", "machineIds" -> text("电脑", "Computers");
            case "grantId" -> text("授权 ID", "Grant ID");
            case "clientId" -> text("代理 ID", "Agent ID");
            case "projectIds" -> text("项目", "Projects");
            case "agents" -> text("代理", "Providers");
            case "taskVisibility" -> text("可见会话", "Session visibility");
            case "maxConcurrentSessions" -> text("最大并发会话数", "Maximum concurrent sessions");
            case "notBefore" -> text("生效时间", "Valid from");
            case "expiresAt" -> text("到期时间", "Expires");
            case "custodian" -> text("密钥托管方", "Key custodian");
            case "clientIcon", "clientImage" -> text("代理图标", "Agent icon");
            case "herMachineId" -> text("运行 Her 的电脑", "Computer running Her");
            case "maxRuntimeMode" -> text("最高权限模式", "Maximum permission mode");
            default -> field;
        };
    }

    private static String displayValue(Object value) {
        if ("*".equals(value)) return text("全部", "All");
        if ("PAIRING_KIND_DEVICE".equals(value)) return text("可信设备", "Trusted device");
        if ("TASK_VISIBILITY_OWN".equals(value)) return text("此代理自己的会话", "This agent's sessions");
        if ("TASK_VISIBILITY_ALL".equals(value)) return text("所有会话", "All sessions");
        if ("RUNTIME_MODE_SUPERVISED".equals(value)) return text("监督模式", "Supervised");
        if ("RUNTIME_MODE_AUTO_EDITS".equals(value)) return text("自动编辑", "Auto edits");
        if ("RUNTIME_MODE_AUTO".equals(value)) return text("自动模式", "Auto");
        if ("RUNTIME_MODE_FULL_ACCESS".equals(value)) return text("完全访问", "Full access");
        if ("CUSTODIAL_POLICY_ALLOWED".equals(value)) return text("开启", "On");
        if ("CUSTODIAL_POLICY_DENIED".equals(value)) return text("关闭", "Off");
        // Preserve quote boundaries when names include newlines, tabs or other formatting.
        if (value instanceof String string) return safeDisplay(JSONObject.quote(string));
        return safeDisplay(value.toString());
    }

    private static void ensureFields(JSONObject body, String... names) throws SignerException {
        Set<String> allowed = Set.of(names);
        var keys = body.keys();
        while (keys.hasNext()) {
            if (!allowed.contains(keys.next())) throw new SignerException("Unknown signing field");
        }
    }

    private static String safeDisplay(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (Character.getType(ch) == Character.FORMAT || Character.isISOControl(ch)
                    || ch == '\u2028' || ch == '\u2029') {
                out.append(String.format(Locale.ROOT, "\\u%04x", (int) ch));
            } else {
                out.append(ch);
            }
        }
        return out.toString();
    }

    private static byte[] bytes(JSONObject obj, String key) throws JSONException {
        return Base64.decode(obj.getString(key), Base64.DEFAULT);
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static JSONObject object(byte[] bytes) throws JSONException {
        return new JSONObject(new String(bytes, StandardCharsets.UTF_8));
    }

    private static ExecutorService worker(String name) {
        return Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, name);
            thread.setDaemon(true);
            return thread;
        });
    }

    private static String text(String zh, String en) {
        return Locale.getDefault().getLanguage().equals("zh") ? zh : en;
    }

    record Hints(Map<String, JSONObject> devices, Map<String, JSONObject> machines, Map<String, JSONObject> clients) {
        static Hints load(List<JSONObject> requests) {
            boolean root = false, machine = false, grant = false;
            for (JSONObject request : requests) {
                switch (request.optString("type")) {
                    case IDENTITY + "RootCert" -> root = true;
                    case IDENTITY + "MachineCert" -> machine = true;
                    case IDENTITY + "Grant" -> grant = true;
                }
            }
            return new Hints(root ? list("ListDevices", "devices", "keyId") : Map.of(),
                    machine ? list("ListMachines", "machines", "machineId") : Map.of(),
                    grant ? list("ListClients", "clients", "grantId") : Map.of());
        }

        private static Map<String, JSONObject> list(String method, String rows, String id) {
            Map<String, JSONObject> items = new LinkedHashMap<>();
            try {
                JSONArray result = object(NativeCore.unary(method, utf8("{}"), 2_000)).optJSONArray(rows);
                for (int i = 0; result != null && i < result.length(); i++) {
                    JSONObject item = result.getJSONObject(i);
                    items.put(item.getString(id), item);
                }
            } catch (JSONException | NativeCore.RpcException ignored) {
                // The signed body remains available; do not guess at the previous state.
                return Map.of();
            }
            return items;
        }
    }

    private record RootPreview(String title, String details) {}

    private static final class Watch {
        volatile long stream;
        volatile boolean cancelled;
    }

    private final class Batch {
        final String id;
        final Map<String, JSONObject> requests = new LinkedHashMap<>();
        final Runnable settle = () -> {
            ready = true;
            showNext();
        };
        boolean ready;
        volatile int revision;
        volatile boolean cancelled;

        Batch(String id) {
            this.id = id;
        }
    }

    record ScreenApproval(String owner, String machine, String name, Instant until, boolean interactive) {}
    record HerPowerApproval(String owner, String machine, String name, Instant until, boolean enabled) {}
    record EraseApproval(String owner, String key, Instant started, Instant until) {}
    record MaintenanceApproval(String owner, String key, String machine, String name, String request, String provider,
                               String action, String expectedVersion, String targetVersion, Instant until) {}
    private record Approval(JSONObject request, String alias, byte[] message, String preview, ScreenApproval screen,
                            HerPowerApproval herPower, EraseApproval erase, MaintenanceApproval maintenance) {}

    private static final class SignerException extends Exception {
        private static final long serialVersionUID = 1L;

        SignerException(String message) {
            super(message);
        }
    }
}
