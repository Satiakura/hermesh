package ai.hermesh.android;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.SystemClock;
import android.util.AtomicFile;
import android.util.JsonReader;
import android.util.JsonToken;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import javax.net.ssl.HttpsURLConnection;

/** Hosted account sign-in in the system browser, using the center's existing PKCE flow. */
final class HostedSignIn {
    static final String OFFICIAL_CENTER = "https://hermesh.io";
    private static final long LIFETIME_MS = 15 * 60_000L;
    private static final int DISCOVERY_LIMIT = 16 * 1024;
    private static final Base64.Encoder BASE64_URL = Base64.getUrlEncoder().withoutPadding();
    private static final SecureRandom RANDOM = new SecureRandom();
    private final AtomicFile pending;

    HostedSignIn(Context context) {
        // Survives Android killing the app while the browser is in front, but is never backed up.
        pending = new AtomicFile(new File(context.getNoBackupFilesDir(), "hosted-sign-in.json"));
    }

    Intent begin(String center, String resumeOwner, List<String> knownOwners, boolean another)
            throws IOException {
        String origin = httpsOrigin(URI.create(center), true);
        String resume = resumeOwner == null || resumeOwner.isEmpty() ? "" : owner(resumeOwner);
        List<String> owners = resume.isEmpty() ? knownOwners : List.of(resume);
        for (String id : owners) owner(id);
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        String verifier = BASE64_URL.encodeToString(random);
        String url = origin + "/app-login?challenge=" + challenge(verifier)
                + (owners.isEmpty() ? "" : "&owners=" + String.join("%2C", owners))
                + (another ? "&another=1" : "");
        JSONObject transaction = new JSONObject();
        try {
            transaction.put("center", origin).put("verifier", verifier)
                    .put("resumeOwner", resume).put("another", another)
                    .put("startedAt", System.currentTimeMillis());
        } catch (JSONException impossible) {
            throw new AssertionError(impossible);
        }
        FileOutputStream output = pending.startWrite();
        try {
            output.write(transaction.toString().getBytes(StandardCharsets.UTF_8));
            pending.finishWrite(output);
        } catch (IOException e) {
            pending.failWrite(output);
            throw e;
        }
        return new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE);
    }

    /**
     * Accepts one callback only during a login this app opened. A custom URI scheme
     * does not authenticate the sender: the center checks the link code against
     * the verifier, and a join must still be approved on another trusted device.
     */
    Callback consume(Uri uri) throws IOException {
        if (uri == null || !"hermesh".equals(uri.getScheme())
                || !"link".equals(uri.getHost()) && !"join".equals(uri.getHost())) return null;
        final Result result = parse(uri.toString());
        try {
            JSONObject transaction = new JSONObject(new String(pending.readFully(), StandardCharsets.UTF_8));
            String center = httpsOrigin(URI.create(transaction.getString("center")), true);
            String verifier = transaction.getString("verifier");
            String resumeOwner = transaction.getString("resumeOwner");
            long age = System.currentTimeMillis() - transaction.getLong("startedAt");
            if (age < 0 || age >= LIFETIME_MS || !verifier.matches("[A-Za-z0-9_-]{43}")) {
                cancel();
                throw expired();
            }
            if (!resumeOwner.isEmpty() && (result.code.isEmpty()
                    || !result.owner.isEmpty() && !resumeOwner.equals(result.owner))) {
                throw new IOException("Sign in with the account that owns this device.");
            }
            cancel();
            return new Callback(center, resumeOwner, result.code.isEmpty() ? "" : verifier,
                    result.code, result.owner, result.account, transaction.optBoolean("another"),
                    SystemClock.elapsedRealtime() + LIFETIME_MS - age);
        } catch (FileNotFoundException e) {
            throw expired();
        } catch (JSONException | IllegalArgumentException e) {
            cancel();
            throw expired();
        }
    }

    void cancel() {
        pending.delete();
    }

    /** /app-login lives at the origin of the hosted account console. */
    static String centerFromConsole(String consoleUrl) {
        if (consoleUrl == null || consoleUrl.isEmpty()) return null;
        try {
            return httpsOrigin(URI.create(consoleUrl), false);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Only the HTTPS origin saved when opening the browser may decide its relay. Call off UI thread. */
    static String discoverRelay(String center) throws IOException {
        return discoverRelay(center, false, HostedSignIn::openDiscovery);
    }

    /** Self-hosted claim: only an actual missing HTTPS discovery endpoint permits direct fallback. */
    static String discoverSelfHostedRelay(String center) throws IOException {
        return discoverRelay(center, true, HostedSignIn::openDiscovery);
    }

    interface DiscoveryConnection {
        HttpsURLConnection open(URI address) throws IOException;
    }

    private static HttpsURLConnection openDiscovery(URI address) throws IOException {
        return (HttpsURLConnection) address.toURL().openConnection();
    }

    static String discoverRelay(String center, boolean requireConnectUrl, DiscoveryConnection open) throws IOException {
        String origin = httpsOrigin(URI.create(center), true);
        var connection = open.open(URI.create(origin + "/.well-known/hermesh.json"));
        connection.setConnectTimeout(10_000);
        connection.setReadTimeout(10_000);
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setRequestProperty("Accept", "application/json");
        long deadline = SystemClock.elapsedRealtime() + 15_000;
        try {
            int status = connection.getResponseCode();
            if (status == 404) return origin;
            if (status != 200) throw new IOException("The Hermesh service returned HTTP " + status + ".");
            try (var input = connection.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[1024];
                for (int n; (n = input.read(buffer)) != -1; ) {
                    if (requireConnectUrl && (Thread.currentThread().isInterrupted()
                            || SystemClock.elapsedRealtime() >= deadline)) {
                        throw new IOException("The Hermesh relay lookup timed out.");
                    }
                    if (out.size() + n > DISCOVERY_LIMIT) {
                        throw new IOException("The Hermesh service returned an oversized relay configuration.");
                    }
                    out.write(buffer, 0, n);
                }
                if (requireConnectUrl) return strictRelay(out.toByteArray());
                JSONObject document = new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
                if (!document.has("connect_url")) return origin;
                Object remote = document.get("connect_url");
                if (!(remote instanceof String address)) throw new IllegalArgumentException();
                return address.isEmpty() ? origin : httpsOrigin(URI.create(address), true);
            } catch (JSONException | IllegalArgumentException e) {
                throw new IOException("The Hermesh service returned an invalid relay address.");
            }
        } finally {
            connection.disconnect();
        }
    }

    private static String strictRelay(byte[] document) throws IOException {
        String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(document)).toString();
        try (JsonReader reader = new JsonReader(new StringReader(json))) {
            reader.beginObject();
            String address = null;
            while (reader.hasNext()) {
                if (!"connect_url".equals(reader.nextName())) {
                    reader.skipValue();
                } else {
                    if (address != null || reader.peek() != JsonToken.STRING) throw new IllegalArgumentException();
                    address = reader.nextString();
                }
            }
            reader.endObject();
            if (address == null || address.isEmpty() || reader.peek() != JsonToken.END_DOCUMENT) {
                throw new IllegalArgumentException();
            }
            return httpsOrigin(URI.create(address), true);
        }
    }

    static String challenge(String verifier) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(verifier.getBytes(StandardCharsets.US_ASCII));
            return BASE64_URL.encodeToString(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static Result parse(String text) throws IOException {
        try {
            if (text.length() > 4096) throw new IllegalArgumentException();
            URI url = URI.create(text);
            if (url.getUserInfo() != null || url.getPort() != -1 || url.getRawFragment() != null
                    || !List.of("", "/").contains(url.getRawPath()) || url.getRawQuery() == null) {
                throw new IllegalArgumentException();
            }
            Map<String, String> query = new HashMap<>();
            for (String pair : url.getRawQuery().split("&", -1)) {
                int sep = pair.indexOf('=');
                if (sep <= 0) throw new IllegalArgumentException();
                String key = URLDecoder.decode(pair.substring(0, sep), "UTF-8");
                String value = URLDecoder.decode(pair.substring(sep + 1), "UTF-8");
                if (query.putIfAbsent(key, value) != null) throw new IllegalArgumentException();
            }
            String owner = query.getOrDefault("owner", "");
            if (!owner.isEmpty()) owner(owner);
            String account = query.getOrDefault("account", "");
            if (account.length() > 512 || account.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException();
            }
            if ("join".equals(url.getHost())) {
                if (owner.isEmpty() || query.containsKey("code")) throw new IllegalArgumentException();
                return new Result("", owner, account);
            }
            String code = query.getOrDefault("code", "");
            if (!code.matches("[!-~]{1,512}")) throw new IllegalArgumentException();
            return new Result(code, owner, account);
        } catch (IllegalArgumentException e) {
            throw new IOException("The Hermesh sign-in link is invalid.");
        }
    }

    private static String owner(String id) {
        if (id == null || !id.matches("o_[a-z2-7]{24}")) {
            throw new IllegalArgumentException("The Hermesh owner ID is invalid.");
        }
        return id;
    }

    private static String httpsOrigin(URI uri, boolean denyPath) {
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                || uri.getUserInfo() != null || uri.getPort() == 0 || uri.getPort() > 65535
                || (denyPath && (uri.getRawQuery() != null || uri.getRawFragment() != null
                || !uri.getRawPath().matches("/*")))) {
            throw new IllegalArgumentException("Use a valid HTTPS Hermesh service address.");
        }
        return "https://" + uri.getHost().toLowerCase(Locale.ROOT)
                + (uri.getPort() == -1 || uri.getPort() == 443 ? "" : ":" + uri.getPort());
    }

    private static IOException expired() {
        return new IOException("This sign-in has expired. Start again in Hermesh.");
    }

    record Callback(String center, String resumeOwner, String verifier, String code,
                    String owner, String account, boolean another, long expiresAtElapsed) {
        boolean isJoin() { return code.isEmpty(); }

        // Never include a verifier or claim code in diagnostics.
        @Override public String toString() { return "HostedSignIn.Callback"; }
    }

    private record Result(String code, String owner, String account) {}
}
