package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.SystemClock;
import android.widget.Toast;

import org.json.JSONObject;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** Authorize the selected Her computer with ChatGPT in the system browser. */
final class HerChatGptAuth implements AutoCloseable {
    private static final String BEGIN = "AndroidHerChatGPTBegin";
    private static final String POLL = "AndroidHerChatGPTPoll";
    private static final String CANCEL = "AndroidHerChatGPTCancel";
    private static final long LIFETIME = 5 * 60_000L;

    record Target(String owner, String device, String machine, String herSelection) {
        boolean valid() {
            return owner.matches("o_[a-z2-7]{24}") && device.matches("[a-z2-7]{52}")
                    && machine.matches("m_[a-z2-7]{24}");
        }
    }
    interface Rpc { JSONObject call(String method, JSONObject request, int timeout) throws Exception; }
    interface Browser { void open(String page); }

    private final Activity activity;
    private final HermeshUi ui;
    private final Predicate<Target> currentTarget;
    private final Runnable idle;
    private final Rpc rpc;
    private final Browser browser;
    private final Consumer<String> notices;
    private final ExecutorService work = Executors.newFixedThreadPool(2);
    private AlertDialog confirmation;
    private Target offered;
    private volatile Attempt current;
    private Notice notice;
    private boolean foreground = true, closed;

    HerChatGptAuth(Activity activity, HermeshUi ui, Predicate<Target> currentTarget, Runnable idle) {
        this(activity, ui, currentTarget, idle, HerChatGptAuth::nativeRpc, page -> {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(page)).addCategory(Intent.CATEGORY_BROWSABLE);
            intent.setSelector(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_BROWSER));
            activity.startActivity(intent);
        }, text -> Toast.makeText(activity, text, Toast.LENGTH_LONG).show());
    }

    HerChatGptAuth(Activity activity, HermeshUi ui, Predicate<Target> currentTarget, Runnable idle,
                 Rpc rpc, Browser browser, Consumer<String> notices) {
        this.activity = activity;
        this.ui = ui;
        this.currentTarget = currentTarget;
        this.idle = idle;
        this.rpc = rpc;
        this.browser = browser;
        this.notices = notices;
    }

    boolean awaitingBrowser() {
        Attempt attempt = current;
        return attempt != null && attempt.browser;
    }

    void confirm(Target target, String computer, BooleanSupplier available, Runnable refresh) {
        if (!foreground || !active(target) || current != null || confirmation != null || !available.getAsBoolean()) return;
        AlertDialog shown = new AlertDialog.Builder(activity)
                .setTitle(t("Sign in to ChatGPT?", "登录 ChatGPT？"))
                .setMessage(t("Her on ", "运行 Her 的电脑：") + computer + "\n\n" + t(
                        "Authorize this computer in your browser to use your ChatGPT subscription. The authorization is kept on that computer.",
                        "请在浏览器中授权此电脑使用你的 ChatGPT 订阅。授权保存在这台电脑上。"))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Open browser", "打开浏览器"), null).create();
        confirmation = shown;
        offered = target;
        shown.setOnDismissListener(ignored -> {
            if (confirmation == shown) {
                confirmation = null;
                offered = null;
            }
        });
        shown.show();
        shown.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(ignored -> {
            if (confirmation != shown || !foreground || !active(target) || !available.getAsBoolean()) return;
            dismissConfirmation();
            begin(new Attempt(target, computer, refresh));
        });
    }

    void foreground(boolean value) {
        foreground = value;
        if (!value) {
            if (!awaitingBrowser()) cancel();
            return;
        }
        invalidate();
        Notice pending = notice;
        notice = null;
        if (pending != null && active(pending.target)) {
            if (pending.refresh != null) pending.refresh.run();
            notices.accept(pending.text);
        }
    }

    void invalidate() {
        if (offered != null && !active(offered)) dismissConfirmation();
        Attempt attempt = current;
        if (attempt != null && !active(attempt.target)) end(attempt, false, "");
        if (notice != null && !active(notice.target)) notice = null;
    }

    void cancel() {
        dismissConfirmation();
        notice = null;
        Attempt was = current;
        if (was != null) end(was, false, "");
    }

    @Override public void close() {
        cancel();
        closed = true;
        work.shutdown();
    }

    private boolean active(Target target) {
        return !closed && target != null && target.valid() && !activity.isFinishing() && !activity.isDestroyed()
                && currentTarget.test(target);
    }

    private void dismissConfirmation() {
        AlertDialog previous = confirmation;
        confirmation = null;
        offered = null;
        if (previous != null) previous.dismiss();
    }

    private void begin(Attempt attempt) {
        current = attempt;
        attempt.progress = new AlertDialog.Builder(activity)
                .setTitle(t("Signing in to ChatGPT", "正在登录 ChatGPT"))
                .setMessage(attempt.computer + "\n\n" + t("Preparing the secure sign-in…", "正在准备安全登录…"))
                .setNegativeButton(android.R.string.cancel, (d, which) -> end(attempt, false, "")).create();
        attempt.progress.setOnCancelListener(d -> end(attempt, false, ""));
        attempt.progress.setCanceledOnTouchOutside(false);
        attempt.progress.show();
        work.execute(() -> {
            if (current != attempt) return;
            try {
                JSONObject reply = rpc.call(BEGIN, attempt.request(), 50_000);
                if (current != attempt) {
                    // Cancel and Begin can cross in flight. Clean up a login that was just created.
                    bestEffortCancel(attempt);
                    return;
                }
                String page = reply != null && reply.length() == 1 && reply.opt("page") instanceof String url ? url : "";
                activity.runOnUiThread(() -> openBrowser(attempt, page));
            } catch (Exception ignored) {
                activity.runOnUiThread(() -> end(attempt, false, failure()));
            }
        });
    }

    private void openBrowser(Attempt attempt, String page) {
        if (current != attempt) return;
        if (!foreground || !active(attempt.target)) {
            end(attempt, false, "");
            return;
        }
        if (!authorizePage(page)) {
            end(attempt, false, t("Her did not return the expected ChatGPT authorization page.",
                    "Her 未返回预期的 ChatGPT 授权页面。"));
            return;
        }
        attempt.browser = true;
        try {
            browser.open(page);
        } catch (RuntimeException unavailable) {
            end(attempt, false, t("Could not open a browser.", "无法打开浏览器。"));
            return;
        }
        attempt.progress.setMessage(attempt.computer + "\n\n" + t(
                "Complete authorization in your browser, then return to Hermesh. You can still cancel here.",
                "请在浏览器中完成授权后返回 Hermesh。你仍可在这里取消。"));
        work.execute(() -> {
            try {
                while (current == attempt && SystemClock.elapsedRealtime() - attempt.started < LIFETIME) {
                    JSONObject reply = rpc.call(POLL, attempt.request(), 60_000);
                    if (reply != null && reply.length() == 1 && Boolean.TRUE.equals(reply.opt("pending"))) {
                        SystemClock.sleep(150); // Do not spin if a host returns an immediate pending reply.
                        continue;
                    }
                    boolean connected = reply != null && reply.length() == 1 && Boolean.TRUE.equals(reply.opt("connected"));
                    activity.runOnUiThread(() -> end(attempt, connected, connected
                            ? t("Signed in to ChatGPT on the selected computer.", "已在所选电脑上登录 ChatGPT。") : failure()));
                    return;
                }
            } catch (Exception ignored) { /* Never surface remote data or authorization details. */ }
            activity.runOnUiThread(() -> end(attempt, false, failure()));
        });
    }

    private void end(Attempt attempt, boolean connected, String message) {
        if (current != attempt) return;
        current = null;
        if (attempt.progress != null) attempt.progress.dismiss();
        if (active(attempt.target)) {
            if (connected && foreground) attempt.refresh.run();
            if (!message.isEmpty()) {
                if (foreground) notices.accept(message);
                else notice = new Notice(attempt.target, message, connected ? attempt.refresh : null);
            }
        }
        if (connected) {
            idle.run();
        } else {
            work.execute(() -> {
                bestEffortCancel(attempt);
                activity.runOnUiThread(idle);
            });
        }
    }

    private void bestEffortCancel(Attempt attempt) {
        try { rpc.call(CANCEL, attempt.request(), 6_000); }
        catch (Exception ignored) { /* The exact native attempt also expires. */ }
    }

    static boolean authorizePage(String page) {
        if (page == null || page.length() > 12 * 1024) return false;
        try {
            URI uri = URI.create(page);
            return "https".equals(uri.getScheme()) && "auth.openai.com".equals(uri.getRawAuthority())
                    && "/api/accounts/authorize".equals(uri.getRawPath()) && uri.getRawFragment() == null
                    && uri.getRawQuery() != null && !uri.getRawQuery().isEmpty();
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private String failure() {
        return t("Could not confirm ChatGPT sign-in. Check the browser or try again.",
                "无法确认 ChatGPT 登录。请检查浏览器，或重试。");
    }

    private String t(String en, String zh) { return ui.t(en, zh); }

    private static JSONObject nativeRpc(String operation, JSONObject request, int timeout) throws Exception {
        return new JSONObject(new String(NativeCore.unary(operation,
                request.toString().getBytes(StandardCharsets.UTF_8), timeout), StandardCharsets.UTF_8));
    }

    private record Notice(Target target, String text, Runnable refresh) {}

    private static final class Attempt {
        final String id = UUID.randomUUID().toString();
        final Target target;
        final String computer;
        final Runnable refresh;
        final long started = SystemClock.elapsedRealtime();
        AlertDialog progress;
        boolean browser;

        Attempt(Target target, String computer, Runnable refresh) {
            this.target = target;
            this.computer = computer;
            this.refresh = refresh;
        }

        JSONObject request() {
            return new JSONObject(Map.of("id", id, "owner", target.owner, "device", target.device, "machine", target.machine));
        }
    }
}
