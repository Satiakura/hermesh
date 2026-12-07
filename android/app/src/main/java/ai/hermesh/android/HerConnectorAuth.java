package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.widget.Toast;

import org.json.JSONObject;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/** Browser authorization for an existing Her remote connector. */
final class HerConnectorAuth implements AutoCloseable {
    enum Action { SIGN_IN, SIGN_OUT, NONE }

    private final Activity activity;
    private final Supplier<String> owner;
    private final Runnable idle;
    private final ExecutorService work = Executors.newFixedThreadPool(2);
    private AlertDialog confirmation;
    private volatile Attempt current;
    private boolean closed;

    HerConnectorAuth(Activity activity, Supplier<String> owner, Runnable idle) {
        this.activity = activity;
        this.owner = owner;
        this.idle = idle;
    }

    static Action action(JSONObject row) {
        String transport = row.optString("transport");
        JSONObject status = row.optJSONObject("status");
        if (row.optBoolean("managed") || !row.optString("auth").equals("oauth")
                || !transport.equals("http") && !transport.equals("sse")
                || !row.optString("name").matches("[A-Za-z0-9_-]{1,64}")
                || !row.optString("authScope").matches("[A-Za-z0-9_-]{43}")
                || status != null && "untrusted".equals(status.optString("state"))
                || !https(row.optString("summary"))) return Action.NONE;
        if (row.optString("auth_state").equals("logged_in")) return Action.SIGN_OUT;
        return row.optBoolean("enabled") ? Action.SIGN_IN : Action.NONE;
    }

    boolean awaitingBrowser() {
        Attempt attempt = current;
        return attempt != null && attempt.browser;
    }

    boolean busy(String machine, JSONObject row) {
        Attempt attempt = current;
        return attempt != null && attempt.machine.equals(machine) && attempt.name.equals(row.optString("name"));
    }

    void confirm(String machine, JSONObject row, String displayName, Runnable refresh) {
        Action action = action(row);
        String account = owner.get();
        if (closed || current != null || confirmation != null || action == Action.NONE
                || !machine.matches("m_[a-z2-7]{24}") || !account.matches("o_[a-z2-7]{24}")) return;
        String name = row.optString("name"), origin = row.optString("summary"), scope = row.optString("authScope");
        boolean signIn = action == Action.SIGN_IN;
        AlertDialog shown = new AlertDialog.Builder(activity)
                .setTitle(signIn ? t("Sign in to connector?", "登录连接器？") : t("Sign out of connector?", "退出连接器？"))
                .setMessage(displayName + "\n" + origin + "\n\n" + (signIn
                        ? t("Authorize this connector in your browser. Its authorization is saved on the Her computer.",
                            "请在浏览器中授权。授权保存在运行 Her 的电脑上。")
                        : t("Remove this connector’s authorization from the Her computer. Other assistants on that computer may lose access.",
                            "移除运行 Her 的电脑上的此连接器授权。该电脑上的其他助手也可能无法访问。")))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(signIn ? t("Open browser", "打开浏览器") : t("Sign out", "退出登录"),
                        (ignored, which) -> begin(new Attempt(account, machine, name, origin, scope, signIn, refresh)))
                .create();
        confirmation = shown;
        shown.setOnDismissListener(ignored -> { if (confirmation == shown) confirmation = null; });
        shown.show();
    }

    private void begin(Attempt attempt) {
        if (closed || current != null || !attempt.owner.equals(owner.get())) return;
        current = attempt;
        attempt.refresh.run();
        work.execute(() -> {
            if (current != attempt) return;
            try {
                JSONObject target = new JSONObject()
                        .put("id", attempt.id).put("owner", attempt.owner).put("machine", attempt.machine)
                        .put("name", attempt.name).put("origin", attempt.origin).put("scope", attempt.scope);
                JSONObject result = rpc(attempt.signIn ? "AndroidConnectorSignIn" : "AndroidConnectorSignOut", target, 65_000);
                activity.runOnUiThread(() -> {
                    if (!active(attempt)) return;
                    if (attempt.signIn) openBrowser(attempt, result.optString("page"));
                    else finish(attempt, t("Signed out of connector.", "已退出连接器。"));
                });
            } catch (Exception ignored) {
                activity.runOnUiThread(() -> finish(attempt, t("Could not change connector authorization.", "无法更改连接器授权。")));
            }
        });
    }

    private void openBrowser(Attempt attempt, String page) {
        if (!https(page)) {
            finish(attempt, t("The provider did not return a secure authorization page.", "服务商未返回安全的授权页面。"));
            return;
        }
        attempt.browser = true;
        try {
            Intent browser = new Intent(Intent.ACTION_VIEW, Uri.parse(page)).addCategory(Intent.CATEGORY_BROWSABLE);
            browser.setSelector(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_BROWSER));
            activity.startActivity(browser);
        } catch (RuntimeException unavailable) {
            finish(attempt, t("Could not open a browser.", "无法打开浏览器。"));
            return;
        }
        work.execute(() -> {
            try {
                JSONObject id = new JSONObject().put("id", attempt.id);
                while (current == attempt) {
                    JSONObject reply = rpc("AndroidConnectorPoll", id, 55_000);
                    if (!reply.optBoolean("pending")) {
                        boolean connected = reply.optBoolean("connected");
                        activity.runOnUiThread(() -> finish(attempt, connected
                                ? t("Connector signed in.", "已登录连接器。")
                                : t("Could not finish sign-in.", "无法完成登录。")));
                        return;
                    }
                }
            } catch (Exception ignored) {
                activity.runOnUiThread(() -> finish(attempt, t("Connector sign-in did not finish. Check the browser or try again.",
                        "未能完成连接器登录。请检查浏览器或重试。")));
            }
        });
    }

    private boolean active(Attempt attempt) {
        return !closed && current == attempt && attempt.owner.equals(owner.get())
                && !activity.isFinishing() && !activity.isDestroyed();
    }

    private void finish(Attempt attempt, String text) {
        boolean show = active(attempt);
        if (current != attempt) return;
        clear();
        if (show) Toast.makeText(activity, text, Toast.LENGTH_LONG).show();
    }

    void cancel() {
        if (confirmation != null) confirmation.dismiss();
        confirmation = null;
        clear();
    }

    private void clear() {
        Attempt was = current;
        if (was == null) return;
        current = null;
        work.execute(() -> {
            try { rpc("AndroidConnectorCancel", new JSONObject().put("id", was.id), 2_000); }
            catch (Exception ignored) { }
        });
        was.refresh.run();
        idle.run();
    }

    @Override public void close() {
        cancel();
        closed = true;
        work.shutdown();
    }

    static boolean https(String value) {
        if (value.length() > 12 * 1024) return false;
        try {
            URI url = URI.create(value);
            return "https".equals(url.getScheme()) && url.getHost() != null
                    && url.getRawUserInfo() == null && url.getRawFragment() == null;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static JSONObject rpc(String operation, JSONObject request, int timeout) throws Exception {
        return new JSONObject(new String(NativeCore.unary(operation,
                request.toString().getBytes(StandardCharsets.UTF_8), timeout), StandardCharsets.UTF_8));
    }

    private static String t(String en, String zh) {
        return Locale.getDefault().getLanguage().equals("zh") ? zh : en;
    }

    private static final class Attempt {
        final String id = UUID.randomUUID().toString();
        final String owner, machine, name, origin, scope;
        final boolean signIn;
        final Runnable refresh;
        boolean browser;

        Attempt(String owner, String machine, String name, String origin, String scope, boolean signIn, Runnable refresh) {
            this.owner = owner;
            this.machine = machine;
            this.name = name;
            this.origin = origin;
            this.scope = scope;
            this.signIn = signIn;
            this.refresh = refresh;
        }
    }
}
