package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.TextView;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import javax.net.ssl.HttpsURLConnection;

/** Real claim-destination dialog; lookup responses supplied at the existing HTTPS transport seam. */
final class SelfHostedRelaySetupInstrumentation {
    private static final String CENTER = "https://service.example.test";
    private static final String RELAY = "https://relay.example.test:8443";

    static void run(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        AtomicInteger requests = new AtomicInteger();
        AtomicBoolean current = new AtomicBoolean(true);
        AtomicLong now = new AtomicLong(100);
        AtomicReference<String> mode = new AtomicReference<>("split");
        List<String> ready = new ArrayList<>(), errors = new ArrayList<>();
        SelfHostedRelaySetup setup = new SelfHostedRelaySetup(activity, ui, center -> {
            requests.incrementAndGet();
            return HostedSignIn.discoverRelay(center, true, uri -> {
                require(uri.toString().equals(CENTER + "/.well-known/hermesh.json"),
                        "lookup sent data besides the entered service address");
                return switch (mode.get()) {
                    case "404" -> new DiscoveryResponse(uri, 404, "");
                    case "redirect" -> new DiscoveryResponse(uri, 302, "");
                    case "missing" -> new DiscoveryResponse(uri, 200, "{}");
                    default -> new DiscoveryResponse(uri, 200, "{\"connect_url\":\"" + RELAY + "\"}");
                };
            });
        }, now::get);
        String title = ui.t("Use this relay?", "使用此中继？"), submit = ui.t("Use relay", "使用中继");
        try {
            require(requests.get() == 0, "an unsubmitted address started discovery");
            test.runOnMainSync(() -> setup.start(CENTER, current::get, ready::add, errors::add));
            until(test, () -> find(title) != null, "redirected relay was not previewed");
            test.runOnMainSync(() -> {
                View message = findContaining(RELAY);
                require(message != null && ((TextView) message).getText().toString().contains(CENTER)
                        && ready.isEmpty() && errors.isEmpty(), "claim could start before both addresses were visible");
                press(submit);
            });
            until(test, () -> ready.equals(List.of(RELAY)) && requests.get() == 1,
                    "the exact reviewed URL was not handed off");
            until(test, () -> find(title) == null, "completed dialog remained open");

            test.runOnMainSync(() -> setup.start(CENTER, current::get, ready::add, errors::add));
            until(test, () -> find(title) != null, "second review did not open");
            test.runOnMainSync(() -> {
                current.set(false);
                press(submit);
            });
            until(test, () -> find(title) == null, "stale dialog remained open");
            test.runOnMainSync(() -> {
                require(ready.equals(List.of(RELAY)), "stale form accepted an old preview");
                current.set(true);
            });

            test.runOnMainSync(() -> setup.start(CENTER, current::get, ready::add, errors::add));
            until(test, () -> find(title) != null, "expiry test did not reach review");
            test.runOnMainSync(() -> {
                now.addAndGet(45_000);
                press(submit);
            });
            until(test, () -> find(title) == null, "expired dialog remained open");
            test.runOnMainSync(() ->
                    require(ready.equals(List.of(RELAY)), "an expired preview transferred claim authority"));

            test.runOnMainSync(() -> setup.start(CENTER, current::get, ready::add, errors::add));
            until(test, () -> find(title) != null, "cancellable review did not open");
            test.runOnMainSync(() -> press(activity.getString(android.R.string.cancel)));
            until(test, () -> find(title) == null, "cancelled dialog remained open");
            test.runOnMainSync(() ->
                    require(ready.equals(List.of(RELAY)), "cancelling discovery transferred claim authority"));

            mode.set("missing");
            test.runOnMainSync(() -> setup.start(CENTER, current::get, ready::add, errors::add));
            until(test, () -> errors.size() == 1, "HTTP 200 with missing connect_url did not fail");
            mode.set("redirect");
            test.runOnMainSync(() -> setup.start(CENTER, current::get, ready::add, errors::add));
            until(test, () -> errors.size() == 2, "redirect did not fail against the no-redirect policy");
            mode.set("404");
            test.runOnMainSync(() -> setup.start(CENTER, current::get, ready::add, errors::add));
            until(test, () -> ready.equals(List.of(RELAY, CENTER)), "explicit 404 did not preserve direct HTTPS setup");
            String plain = "http://192.0.2.10:7400";
            String httpTitle = ui.t("This relay uses unencrypted HTTP", "此中继使用未加密的 HTTP");
            String useHttp = ui.t("Use HTTP", "使用 HTTP");
            int before = requests.get();
            test.runOnMainSync(() -> setup.start(plain, current::get, ready::add, errors::add));
            until(test, () -> find(httpTitle) != null, "nonloopback HTTP lacked a warning");
            test.runOnMainSync(() -> {
                require(findContaining(plain) != null && ready.equals(List.of(RELAY, CENTER))
                        && requests.get() == before, "HTTP began setup or discovery before acknowledgement");
                press(activity.getString(android.R.string.cancel));
            });
            until(test, () -> find(httpTitle) == null, "HTTP warning could not be cancelled");
            test.runOnMainSync(() -> setup.start(plain, current::get, ready::add, errors::add));
            until(test, () -> find(httpTitle) != null, "repeat HTTP warning did not open");
            test.runOnMainSync(() -> press(useHttp));
            until(test, () -> ready.equals(List.of(RELAY, CENTER, plain)), "HTTP did not send exact selected address once");
            until(test, () -> find(httpTitle) == null, "confirmed HTTP warning stayed visible");
            test.runOnMainSync(() -> {
                setup.start("http://[::1]:7400", current::get, ready::add, errors::add);
                setup.start(CENTER + "/relay", current::get, ready::add, errors::add);
                require(ready.equals(List.of(RELAY, CENTER, plain, "http://[::1]:7400", CENTER + "/relay"))
                        && requests.get() == before, "existing exact relay endpoints were sent to discovery");
            });
            strictTransport();
        } finally {
            test.runOnMainSync(setup::close);
        }
    }

    private static void strictTransport() throws Exception {
        for (String invalid : List.of("", "{connect_url:'https://relay.example.test'}",
                "{\"connect_url\":\"\"}", "{\"connect_url\":null}",
                "{\"connect_url\":\"http://relay.example.test\"}",
                "{\"connect_url\":\"https://secret@relay.example.test\"}",
                "{\"connect_url\":\"" + RELAY + "/path\"}",
                "{\"connect_url\":\"" + RELAY + "?q=1\"}",
                "{\"connect_url\":\"" + RELAY + "\",\"connect_url\":\"" + CENTER + "\"}",
                "{\"connect_url\":\"" + RELAY + "\"} {}",
                "{\"connect_url\":\"" + RELAY + "\",\"about\":\"" + "x".repeat(17_000) + "\"}")) {
            try {
                HostedSignIn.discoverRelay(CENTER, true, uri -> new DiscoveryResponse(uri, 200, invalid));
            } catch (IOException expected) {
                continue;
            }
            throw new AssertionError("a malformed discovery document provided a claim destination");
        }
    }

    private static final class DiscoveryResponse extends HttpsURLConnection {
        private final int status;
        private final byte[] body;

        DiscoveryResponse(URI address, int status, String body) throws IOException {
            super(address.toURL());
            this.status = status;
            this.body = body.getBytes(StandardCharsets.UTF_8);
        }

        @Override public int getResponseCode() {
            require(!getInstanceFollowRedirects() && !getUseCaches() && getConnectTimeout() == 10_000
                    && getReadTimeout() == 10_000, "lookup did not preserve HTTPS bounds/no redirects");
            return status;
        }

        @Override public InputStream getInputStream() { return new ByteArrayInputStream(body); }
        @Override public boolean usingProxy() { return false; }
        @Override public void connect() {}
        @Override public void disconnect() {}
        @Override public String getCipherSuite() { return null; }
        @Override public Certificate[] getLocalCertificates() { return null; }
        @Override public Certificate[] getServerCertificates() { return new Certificate[0]; }
    }

    private static void until(Instrumentation test, BooleanSupplier condition, String description) {
        AtomicBoolean found = new AtomicBoolean();
        long deadline = SystemClock.elapsedRealtime() + 5_000;
        do {
            test.runOnMainSync(() -> found.set(condition.getAsBoolean()));
            if (found.get()) return;
            SystemClock.sleep(50);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError("Self-hosted relay setup: " + description);
    }

    private static void press(String label) {
        View button = find(label);
        require(button != null && button.performClick(), "missing action " + label);
    }

    private static View find(String exact) { return find(exact, false); }
    private static View findContaining(String part) { return find(part, true); }

    private static View find(String value, boolean partial) {
        for (View root : WindowInspector.getGlobalWindowViews()) {
            View result = find(root, value, partial);
            if (result != null) return result;
        }
        return null;
    }

    private static View find(View view, String value, boolean partial) {
        if (!view.isShown()) return null;
        if (view instanceof TextView text && (partial ? text.getText().toString().contains(value)
                : value.contentEquals(text.getText()))) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View result = find(group.getChildAt(i), value, partial);
                if (result != null) return result;
            }
        }
        return null;
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError("Self-hosted relay setup: " + message);
    }
}
