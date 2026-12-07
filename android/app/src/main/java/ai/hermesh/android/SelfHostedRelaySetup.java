package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.net.InetAddresses;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.IOException;
import java.net.URI;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** Resolve an entered self-hosted HTTPS service without handling its claim code. */
final class SelfHostedRelaySetup implements AutoCloseable {
    private static final long REVIEW_MS = 45_000;

    interface Discovery {
        String resolve(String center) throws IOException;
    }

    private final Activity activity;
    private final HermeshUi ui;
    private final Discovery discovery;
    private final LongSupplier clock;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private Attempt pending;
    private AlertDialog dialog;
    private boolean closed;

    private final class Attempt {
        final String center;
        final BooleanSupplier current;
        final Consumer<String> ready, failure;
        final long expiresAt = clock.getAsLong() + REVIEW_MS;
        final Runnable expire = () -> {
            if (pending == this) cancel();
        };
        Future<?> fetch;

        Attempt(String center, BooleanSupplier current, Consumer<String> ready, Consumer<String> failure) {
            this.center = center;
            this.current = current;
            this.ready = ready;
            this.failure = failure;
        }
    }

    SelfHostedRelaySetup(Activity activity, HermeshUi ui) {
        this(activity, ui, HostedSignIn::discoverSelfHostedRelay, SystemClock::elapsedRealtime);
    }

    SelfHostedRelaySetup(Activity activity, HermeshUi ui, Discovery discovery, LongSupplier clock) {
        this.activity = activity;
        this.ui = ui;
        this.discovery = discovery;
        this.clock = clock;
    }

    void start(String typedAddress, BooleanSupplier current, Consumer<String> ready, Consumer<String> failure) {
        if (pending != null || !active(current)) return;
        final String address;
        try {
            address = PairingAddress.server(typedAddress);
        } catch (IllegalArgumentException invalid) {
            failure.accept(ui.t("Enter a valid HTTP or HTTPS relay address.", "请输入有效的 HTTP 或 HTTPS 中继地址。"));
            return;
        }
        URI endpoint = URI.create(address);
        if (plainHttp(endpoint)) {
            Attempt attempt = begin(address, current, ready, failure);
            show(attempt, new AlertDialog.Builder(activity)
                    .setTitle(ui.t("This relay uses unencrypted HTTP", "此中继使用未加密的 HTTP"))
                    .setMessage(address + ui.t(
                            "\n\nYour sessions stay end-to-end encrypted. Your claim code and which computers are online can be seen on this network. Someone could claim the relay before you do. Continue only on a network you trust, or use an HTTPS relay address.",
                            "\n\n会话仍采用端到端加密，但此网络上的其他人可能看到认领码和哪些电脑在线，也可能抢先认领中继。请仅在可信网络上继续，或改用 HTTPS 中继地址。"))
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(ui.t("Use HTTP", "使用 HTTP"), (d, which) -> proceed(attempt, address)).create());
            return;
        }
        // Loopback HTTP and specific HTTPS reverse-proxy paths remain direct relays.
        if ("http".equals(endpoint.getScheme()) || !endpoint.getRawPath().isEmpty()) {
            ready.accept(address);
            return;
        }
        Attempt attempt = begin(address, current, ready, failure);
        show(attempt, new AlertDialog.Builder(activity)
                .setTitle(ui.t("Finding the relay…", "正在查找中继…"))
                .setMessage(address).setNegativeButton(android.R.string.cancel, null).create());
        attempt.fetch = network.submit(() -> {
            String result = null;
            try {
                String reported = discovery.resolve(address);
                if (reported != null && reported.startsWith("https://")) {
                    String checked = PairingAddress.server(reported);
                    if (URI.create(checked).getRawPath().isEmpty()) result = checked;
                }
            } catch (IOException | IllegalArgumentException ignored) {
                // The lookup never holds a claim code; don't surface unsanitized remote messages.
            }
            String relay = result;
            main.post(() -> resolve(attempt, relay));
        });
    }

    private Attempt begin(String center, BooleanSupplier current, Consumer<String> ready, Consumer<String> failure) {
        Attempt attempt = new Attempt(center, current, ready, failure);
        pending = attempt;
        main.postDelayed(attempt.expire, REVIEW_MS);
        return attempt;
    }

    static boolean plainHttp(URI endpoint) {
        if (!"http".equals(endpoint.getScheme())) return false;
        String host = endpoint.getHost().toLowerCase(Locale.ROOT);
        if ("localhost".equals(host)) return false;
        try {
            // Numeric addresses only: testing the loopback exception must not resolve a hostname.
            return !InetAddresses.parseNumericAddress(host.replace("[", "").replace("]", "")).isLoopbackAddress();
        } catch (IllegalArgumentException hostname) {
            return true;
        }
    }

    private void resolve(Attempt attempt, String relay) {
        if (!reviewable(attempt)) return;
        if (relay == null) {
            cancel();
            attempt.failure.accept(ui.t("Could not discover the relay for this service. Check the address and try again.",
                    "无法找到此服务的中继。请核对地址后重试。"));
        } else if (PairingAddress.sameRelay(relay, attempt.center)) {
            proceed(attempt, relay);
        } else {
            show(attempt, new AlertDialog.Builder(activity)
                    .setTitle(ui.t("Use this relay?", "使用此中继？"))
                    .setMessage(ui.t("You entered:\n", "你输入的服务：\n") + attempt.center
                            + ui.t("\n\nIt lists this relay:\n", "\n\n该服务公布的中继：\n") + relay
                            + ui.t("\n\nConfirm that you trust this address. Setup will send your claim code there.",
                                    "\n\n请确认你信任此地址。设置时会向该地址发送认领码。"))
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(ui.t("Use relay", "使用中继"), (d, which) -> proceed(attempt, relay)).create());
        }
    }

    private void show(Attempt attempt, AlertDialog next) {
        AlertDialog old = dialog;
        dialog = next;
        if (old != null) old.dismiss();
        next.setOnDismissListener(ignored -> {
            if (pending == attempt && dialog == next) cancel();
        });
        next.show();
    }

    private void proceed(Attempt attempt, String relay) {
        if (!reviewable(attempt)) return;
        cancel();
        attempt.ready.accept(relay);
    }

    private boolean reviewable(Attempt attempt) {
        if (pending != attempt) return false;
        if (clock.getAsLong() < attempt.expiresAt && active(attempt.current)) return true;
        cancel();
        return false;
    }

    private boolean active(BooleanSupplier current) {
        return !closed && !activity.isFinishing() && !activity.isDestroyed() && current.getAsBoolean();
    }

    void cancel() {
        Attempt old = pending;
        pending = null;
        if (old != null) {
            main.removeCallbacks(old.expire);
            if (old.fetch != null) old.fetch.cancel(true);
        }
        AlertDialog closing = dialog;
        dialog = null;
        if (closing != null) closing.dismiss();
    }

    @Override public void close() {
        closed = true;
        cancel();
        network.shutdownNow();
    }
}
