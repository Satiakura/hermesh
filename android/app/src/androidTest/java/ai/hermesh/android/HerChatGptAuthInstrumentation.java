package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static ai.hermesh.android.SessionModelInstrumentation.click;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Uses the real dialogs and a fake browser/native boundary. No real account is contacted. */
final class HerChatGptAuthInstrumentation {
    private static final HerChatGptAuth.Target TARGET = new HerChatGptAuth.Target(
            "o_aaaaaaaaaaaaaaaaaaaaaaaa", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
            "m_cccccccccccccccccccccccc", "fixture-session");
    private static final String PAGE = "https://auth.openai.com/api/accounts/authorize?fixture=1";

    static void run(Instrumentation test, Activity activity) throws Exception {
        for (String bad : new String[]{
                "https://auth.openai.com@evil.example/api/accounts/authorize?fixture=1",
                "https://auth.openai.com.evil.example/api/accounts/authorize?fixture=1",
                "http://auth.openai.com/api/accounts/authorize?fixture=1",
                "https://auth.openai.com:443/api/accounts/authorize?fixture=1",
                "https://auth.openai.com/api/accounts/%61uthorize?fixture=1",
                "https://auth.openai.com/api/accounts/authorize?fixture=1#fragment",
                "https://auth.openai.com/api/accounts/authorize",
        }) check(!HerChatGptAuth.authorizePage(bad), "Allowed a URL outside the exact browser route");
        check(HerChatGptAuth.authorizePage(PAGE), "Rejected the fixed authorization route");

        HermeshUi ui = new HermeshUi(activity);
        String providers = ui.t("Model providers", "模型服务");
        String signIn = ui.t("Sign in to ChatGPT", "登录 ChatGPT");
        String confirm = ui.t("Sign in to ChatGPT?", "登录 ChatGPT？");
        AtomicReference<HerChatGptAuth.Target> target = new AtomicReference<>(TARGET);
        AtomicReference<Flow> incoming = new AtomicReference<>();
        Map<String, Flow> flows = new ConcurrentHashMap<>();
        AtomicInteger browser = new AtomicInteger(), refreshes = new AtomicInteger(), idle = new AtomicInteger();
        AtomicReference<String> notice = new AtomicReference<>(), subscription = new AtomicReference<>("idle");
        HerChatGptAuth auth = new HerChatGptAuth(activity, ui, value -> value.equals(target.get()),
                idle::incrementAndGet, (method, arguments, timeout) -> {
                    String id = arguments.optString("id");
                    check(arguments.length() == 4 && TARGET.owner().equals(arguments.optString("owner"))
                                    && TARGET.device().equals(arguments.optString("device"))
                                    && TARGET.machine().equals(arguments.optString("machine"))
                                    && id.matches("[0-9a-f-]{36}"),
                            "Called native without the exact attempt and trusted target");
                    if ("AndroidHerChatGPTBegin".equals(method)) {
                        Flow flow = incoming.get();
                        check(flow != null && flows.putIfAbsent(id, flow) == null, "Unexpected duplicate attempt");
                        flow.started.countDown();
                        waitFor(flow.begin, "Fixture did not release Begin");
                        return object("page", flow.page);
                    }
                    Flow flow = flows.get(id);
                    check(flow != null, "Poll or cancel changed the attempt ID");
                    if ("AndroidHerChatGPTCancel".equals(method)) {
                        flow.cancelled.countDown();
                        return new JSONObject();
                    }
                    check("AndroidHerChatGPTPoll".equals(method), "Unexpected native method");
                    flow.polled.countDown();
                    waitFor(flow.poll, "Fixture did not release Poll");
                    return object("connected", true);
                }, page -> {
                    check(PAGE.equals(page), "The browser received a different or unsafe release URL");
                    browser.incrementAndGet();
                }, notice::set);
        AtomicReference<HerModelProviders> fixture = new AtomicReference<>();
        onMain(test, () -> fixture.set(new HerModelProviders(activity, ui, "Selected fixture computer", true, true, false,
                result -> result.complete(new JSONObject(Map.of("subscription", subscription.get(),
                        "subscriptionCanSignIn", "idle".equals(subscription.get()),
                        "providers", new JSONArray())), null),
                (ref, expected, shown, result) -> { throw new AssertionError("Unexpected model visibility edit"); }, () -> {})));
        HerModelProviders panel = fixture.get();
        java.util.function.Consumer<BooleanSupplier> signInClick = eligible -> auth.confirm(TARGET,
                "Selected fixture computer", eligible, () -> {
                    refreshes.incrementAndGet();
                    subscription.set("connected");
                    panel.refreshChatGpt();
                });
        try {
            onMain(test, () -> { panel.setChatGptSignIn(false, signInClick); panel.show(); });
            see(test, providers, ui.t("Not connected", "未连接"));
            check(!visible(test, providers, signIn), "An unsupported host offered remote ChatGPT sign-in");
            onMain(test, () -> panel.update(true, true, false, true));
            click(test, providers, signIn);
            clickConfirmation(test, confirm, AlertDialog.BUTTON_NEGATIVE);
            check(flows.isEmpty() && browser.get() == 0, "Cancelling the confirmation started authorization");

            Flow stopsBeforeBrowser = new Flow(PAGE);
            incoming.set(stopsBeforeBrowser);
            click(test, providers, signIn);
            clickConfirmation(test, confirm, AlertDialog.BUTTON_POSITIVE);
            waitFor(stopsBeforeBrowser.started, "Did not start the authorized request");
            onMain(test, () -> auth.foreground(false));
            waitFor(stopsBeforeBrowser.cancelled, "Backgrounding before browser launch did not cancel");
            stopsBeforeBrowser.begin.countDown();
            await(() -> idle.get() > 0, "Cancelled pre-browser request did not end");
            onMain(test, () -> auth.foreground(true));
            see(test, providers, signIn);
            check(browser.get() == 0 && notice.get() == null, "Late Begin started a browser or showed a result");

            Flow wrongPage = new Flow("https://example.org/api/accounts/authorize?fixture=1");
            incoming.set(wrongPage);
            wrongPage.begin.countDown();
            int beforeRejectedPage = idle.get();
            click(test, providers, signIn);
            clickConfirmation(test, confirm, AlertDialog.BUTTON_POSITIVE);
            waitFor(wrongPage.cancelled, "Rejected authorization page did not cancel");
            await(() -> idle.get() > beforeRejectedPage, "Rejected authorization did not release the old attempt");
            check(browser.get() == 0 && notice.get() != null && refreshes.get() == 0,
                    "Unsafe response launched a browser or marked the account connected");
            notice.set(null);

            Flow stale = new Flow(PAGE);
            incoming.set(stale);
            click(test, providers, signIn);
            clickConfirmation(test, confirm, AlertDialog.BUTTON_POSITIVE);
            waitFor(stale.started, "Did not start the authorization that will become stale");
            stale.begin.countDown();
            await(() -> browser.get() == 1, "The browser did not receive the authorization that will become stale");
            waitFor(stale.polled, "Browser handoff did not begin waiting for authorization");
            onMain(test, () -> {
                check(auth.awaitingBrowser(), "The loopback core was not held during browser authorization");
                auth.foreground(false);
                target.set(new HerChatGptAuth.Target(TARGET.owner(), TARGET.device(), TARGET.machine(), "new-selection"));
                auth.invalidate();
            });
            waitFor(stale.cancelled, "Selection change did not cancel the captured attempt");
            stale.poll.countDown();
            onMain(test, () -> { target.set(TARGET); auth.foreground(true); });
            see(test, providers, signIn);
            check(refreshes.get() == 0 && notice.get() == null, "A late stale receipt affected the current selection");

            Flow success = new Flow(PAGE);
            incoming.set(success);
            click(test, providers, signIn);
            clickConfirmation(test, confirm, AlertDialog.BUTTON_POSITIVE);
            waitFor(success.started, "Did not start the authorization to be completed");
            success.begin.countDown();
            waitFor(success.polled, "Successful attempt never entered Poll");
            onMain(test, () -> auth.foreground(false));
            check(refreshes.get() == 0 && notice.get() == null, "Sign-in was marked successful prematurely");
            success.poll.countDown();
            await(() -> {
                boolean[] awaiting = {true};
                onMain(test, () -> awaiting[0] = auth.awaitingBrowser());
                return !awaiting[0];
            }, "Confirmed browser return did not release the core");
            check(refreshes.get() == 0 && notice.get() == null, "Background result touched foreground UI");
            onMain(test, () -> auth.foreground(true));
            see(test, providers, ui.t("Connected", "已连接"));
            check(refreshes.get() == 1 && browser.get() == 2
                    && ui.t("Signed in to ChatGPT on the selected computer.", "已在所选电脑上登录 ChatGPT。").equals(notice.get())
                    && !visible(test, providers, signIn), "Confirmed status did not refresh or left a duplicate sign-in action");
        } finally {
            for (Flow flow : flows.values()) {
                flow.begin.countDown();
                flow.poll.countDown();
            }
            onMain(test, () -> { auth.close(); panel.dismiss(); });
        }
    }

    private static final class Flow {
        final String page;
        final CountDownLatch started = new CountDownLatch(1), begin = new CountDownLatch(1);
        final CountDownLatch polled = new CountDownLatch(1), poll = new CountDownLatch(1), cancelled = new CountDownLatch(1);
        Flow(String page) { this.page = page; }
    }

    private static JSONObject object(String key, Object value) { return new JSONObject(Map.of(key, value)); }

    private static void waitFor(CountDownLatch latch, String description) throws InterruptedException {
        check(latch.await(8, TimeUnit.SECONDS), description);
    }

    private static void await(BooleanSupplier ready, String description) {
        long until = SystemClock.uptimeMillis() + 4_000;
        while (!ready.getAsBoolean()) {
            check(SystemClock.uptimeMillis() < until, description);
            SystemClock.sleep(35);
        }
    }

    private static void see(Instrumentation test, String title, String label) {
        await(() -> visible(test, title, label), "Could not see “" + label + "” in “" + title + "”");
    }

    private static void clickConfirmation(Instrumentation test, String title, int button) {
        int id = button == AlertDialog.BUTTON_POSITIVE ? android.R.id.button1 : android.R.id.button2;
        await(() -> {
            boolean[] clicked = {false};
            onMain(test, () -> clicked[0] = WindowInspector.getGlobalWindowViews().stream()
                    .filter(window -> window.isAttachedToWindow() && window.isShown() && find(window, title))
                    .<View>map(window -> window.findViewById(id))
                    .filter(view -> view != null && view.isShown() && view.isEnabled())
                    .findFirst().map(View::performClick).orElse(false));
            return clicked[0];
        }, "Could not confirm or cancel “" + title + "”");
        test.waitForIdleSync();
    }

    private static boolean visible(Instrumentation test, String title, String label) {
        boolean[] found = {false};
        onMain(test, () -> found[0] = WindowInspector.getGlobalWindowViews().stream()
                .anyMatch(window -> window.hasWindowFocus() && find(window, title) && find(window, label)));
        return found[0];
    }

    private static boolean find(View view, String label) {
        if (view.getVisibility() != View.VISIBLE) return false;
        if (view instanceof TextView text && label.contentEquals(text.getText())) return true;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) if (find(group.getChildAt(i), label)) return true;
        }
        return false;
    }

    private static void check(boolean valid, String description) {
        if (!valid) throw new AssertionError("Her ChatGPT authorization: " + description);
    }
}
