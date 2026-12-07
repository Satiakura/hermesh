package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.Button;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Drives the real model providers sheet without disconnecting a real account. */
final class HerChatGptDisconnectInstrumentation {
    private static final String MACHINE = "Fixture Her computer";
    private static final String REF = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String WRONG = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private record Request(String ref, HerService.SettingsResult result) {}

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        String providers = ui.t("Model providers", "模型服务");
        String disconnect = ui.t("Disconnect ChatGPT", "断开 ChatGPT");
        String review = ui.t("Disconnect ChatGPT?", "断开 ChatGPT？");
        String cancel = activity.getString(android.R.string.cancel);
        String failed = ui.t("Could not confirm the disconnect. Check the current subscription status before trying again.",
                "无法确认是否已断开。请先查看当前订阅状态，再重试。");
        String unconfirmed = ui.t("ChatGPT disconnected on this computer. Revocation at ChatGPT could not be confirmed.",
                "已在此电脑上断开 ChatGPT，但无法确认 ChatGPT 端是否已撤销授权。");
        AtomicReference<JSONObject> shown = new AtomicReference<>(catalog("connected", REF));
        HerModelProviders[] panel = {null};
        List<Request> requests = new ArrayList<>();
        int[] changes = {0}, reads = {0};
        Consumer<Boolean> openPanel = disconnectSupported -> {
            panel[0] = new HerModelProviders(activity, ui, MACHINE, true, true, false, done -> {
                reads[0]++;
                done.complete(shown.get(), null);
            }, null, () -> changes[0]++);
            panel[0].setChatGptDisconnect(disconnectSupported, (ref, done) -> requests.add(new Request(ref, done)));
            panel[0].show();
        };
        try {
            onMain(test, () -> openPanel.accept(false));
            View staleProviders = mountedProviders(test, providers, ui.t("Connected", "已连接"), "legacy/cancel/stale");
            onMain(test, () -> {
                require(text(staleProviders, disconnect) == null, "Legacy machines may not offer a disconnect");
                panel[0].update(true, true, false, false, false, true);
            });
            openReview(test, "first review (cancel)", providers, review, disconnect);
            await(test, "First review: expected the machine-specific Cancel action", () -> {
                require(requests.isEmpty(), "Review sent a disconnect without an explicit confirmation");
                return click(button(reviewWindow(review, true), android.R.id.button2, cancel));
            });
            await(test, "Cancel did not close the review", () -> reviewWindow(review, false) == null);
            onMain(test, () -> require(requests.isEmpty(), "Cancel sent a disconnect request"));
            openReview(test, "stale-scope review", providers, review, disconnect);
            AtomicReference<View> oldConfirm = new AtomicReference<>();
            AtomicReference<View> staleReview = new AtomicReference<>();
            await(test, "Stale-scope review: missing the confirm button before host change", () -> {
                View root = reviewWindow(review, true);
                View positive = button(root, android.R.id.button1, disconnect);
                if (!ready(positive)) return false;
                oldConfirm.set(positive);
                staleReview.set(root);
                panel[0].update(false, true, false, false, false, true);
                return true;
            });
            awaitDetached(test, staleReview.get(), "Changing scope did not close the exact review");
            onMain(test, () -> {
                panel[0].update(true, true, false, false, false, true);
                require(oldConfirm.get().performClick(), "The detached button no longer has the original listener");
            });
            test.waitForIdleSync();
            onMain(test, () -> {
                require(requests.isEmpty(), "A stale confirmation could disconnect after the machine changed");
                requireProviderOpen(panel[0], staleProviders, "after dispatching the stale review");
                panel[0].dismiss();
            });
            awaitDetached(test, staleProviders, "Stale-scope provider window did not detach before receipt test");

            onMain(test, () -> openPanel.accept(true));
            View liveProviders = mountedProviders(test, providers, ui.t("Connected", "已连接"), "first submit/retry");
            View firstReview = confirm(test, "first submit", providers, review, disconnect);
            awaitDetached(test, firstReview, "First confirmed review did not detach before wrong receipt");
            onMain(test, () -> {
                requireProviderOpen(panel[0], liveProviders, "before the wrong receipt");
                require(requests.size() == 1 && REF.equals(requests.get(0).ref) && changes[0] == 0,
                        "Expected exactly one scoped request without optimistic feedback");
                int before = reads[0];
                requests.get(0).result.complete(receipt(WRONG, true), null);
                requireProviderOpen(panel[0], liveProviders, "immediately after the wrong receipt");
                require(reads[0] == before + 1 && changes[0] == 0,
                        "Wrong receipt must re-read current status without reporting a change");
            });
            await(test, "Wrong receipt cannot report success", () -> text(liveProviders, failed) != null);
            View retryReview = confirm(test, "retry after wrong receipt", providers, review, disconnect);
            awaitDetached(test, retryReview, "Retry review did not detach before its receipt");
            onMain(test, () -> {
                requireProviderOpen(panel[0], liveProviders, "before the retry receipt");
                require(requests.size() == 2 && changes[0] == 0 && REF.equals(requests.get(1).ref),
                        "Expected one retry for the same reviewed account");
                shown.set(catalog("idle", ""));
                requests.get(1).result.complete(receipt(REF, false), null);
                requireProviderOpen(panel[0], liveProviders, "after the retry receipt");
            });
            await(test, "A locally disconnected account must show uncertain remote revocation",
                    () -> text(liveProviders, unconfirmed) != null);
            onMain(test, () -> {
                require(changes[0] == 1 && requests.size() == 2 && text(liveProviders, disconnect) == null
                                && text(liveProviders, ui.t("Not connected", "未连接")) != null,
                        "The confirmed local result should update subscription status and remove disconnect");
            });
        } finally {
            onMain(test, () -> { if (panel[0] != null) panel[0].dismiss(); });
        }
    }

    private static JSONObject catalog(String state, String ref) {
        return fields("providers", new JSONArray(), "subscription", state,
                "subscriptionDisconnectRef", ref.isEmpty() ? null : ref);
    }

    private static JSONObject receipt(String ref, boolean revoked) {
        return fields("disconnectRef", ref, "disconnected", true, "revocationConfirmed", revoked);
    }

    private static void openReview(Instrumentation test, String phase, String providers, String review, String label) {
        await(test, phase + ": previous review is still attached", () -> reviewWindow(review, false) == null);
        await(test, phase + ": could not activate the focused providers action",
                () -> click(text(providerWindow(providers, true), label)));
    }

    private static View confirm(Instrumentation test, String phase, String providers, String review, String label) {
        openReview(test, phase, providers, review, label);
        AtomicReference<View> pressed = new AtomicReference<>();
        await(test, phase + ": could not explicitly confirm disconnect", () -> {
            View root = reviewWindow(review, true);
            if (!click(button(root, android.R.id.button1, label))) return false;
            pressed.set(root);
            return true;
        });
        return pressed.get();
    }

    private static View mountedProviders(Instrumentation test, String title, String connected, String phase) {
        AtomicReference<View> mounted = new AtomicReference<>();
        await(test, phase + ": connected provider window did not mount", () -> {
            View root = providerWindow(title, true);
            if (text(root, connected) == null) return false;
            mounted.set(root);
            return true;
        });
        return mounted.get();
    }

    private static void awaitDetached(Instrumentation test, View decor, String phase) {
        await(test, phase, () -> !decor.isAttachedToWindow());
        test.waitForIdleSync();
    }

    private static void requireProviderOpen(HerModelProviders panel, View decor, String phase) {
        require(panel.showing() && decor.isAttachedToWindow() && decor.isShown(),
                "Provider window closed " + phase + " (showing=" + panel.showing()
                        + ", attached=" + decor.isAttachedToWindow() + ", visible=" + decor.isShown() + ")");
    }

    private static View button(View root, int id, String label) {
        return root != null && root.findViewById(id) instanceof Button button
                && label.contentEquals(button.getText()) ? button : null;
    }

    private static boolean ready(View view) {
        return view != null && view.isAttachedToWindow() && view.isShown() && view.isLaidOut() && view.isEnabled();
    }

    private static boolean click(View view) {
        return ready(view) && view.performClick();
    }

    private static View providerWindow(String title, boolean focused) {
        return window(title, focused, root -> text(root, MACHINE) != null);
    }

    private static View reviewWindow(String title, boolean focused) {
        return window(title, focused, root -> root.findViewById(android.R.id.message) instanceof TextView message
                && message.getText().toString().contains(MACHINE));
    }

    private static View window(String title, boolean focused, java.util.function.Predicate<View> matchesMachine) {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int i = windows.size() - 1; i >= 0; i--) {
            View root = windows.get(i);
            if (!root.isAttachedToWindow() || !root.isShown()
                    || focused && (!root.hasWindowFocus() || !root.isLaidOut())) continue;
            TextView heading = nativeTitle(root);
            if (heading != null && heading.isShown() && title.contentEquals(heading.getText()) && matchesMachine.test(root)) {
                return root;
            }
        }
        return null;
    }

    private static TextView nativeTitle(View root) {
        int titleId = root.getResources().getIdentifier("alertTitle", "id", "android");
        View heading = titleId == 0 ? null : root.findViewById(titleId);
        if (heading == null) heading = root.findViewById(android.R.id.title);
        return heading instanceof TextView text ? text : null;
    }

    private static TextView text(View view, String label) {
        if (view == null || !view.isShown()) return null;
        if (view instanceof TextView text && label.contentEquals(text.getText())) return text;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            TextView found = text(group.getChildAt(i), label);
            if (found != null) return found;
        }
        return null;
    }

    private static void await(Instrumentation test, String phase, BooleanSupplier check) {
        long end = SystemClock.uptimeMillis() + 4000;
        do {
            boolean[] matched = {false};
            onMain(test, () -> matched[0] = check.getAsBoolean());
            if (matched[0]) return;
            SystemClock.sleep(25);
        } while (SystemClock.uptimeMillis() < end);
        List<String> titles = new ArrayList<>();
        onMain(test, () -> {
            for (View root : WindowInspector.getGlobalWindowViews()) {
                if (!root.isAttachedToWindow()) continue;
                TextView title = nativeTitle(root);
                titles.add((title == null ? "<untitled>" : title.getText().toString())
                        + " [focus=" + root.hasWindowFocus() + ", shown=" + root.isShown()
                        + ", laidOut=" + root.isLaidOut() + "]");
            }
        });
        throw new AssertionError("ChatGPT disconnect: " + phase + "; attached window titles: " + titles);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError("ChatGPT disconnect: " + message);
    }
}
