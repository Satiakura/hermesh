package ai.hermesh.android;

import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inspector.WindowInspector;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Uses the real Her transcript and native confirmation with a private mock of the scoped host boundary. */
final class HerManualLoginCardInstrumentation {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa", OTHER_OWNER = "o_dddddddddddddddddddddddd";
    private static final String DEVICE = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String OTHER_DEVICE = "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee";
    private static final String MACHINE = "m_cccccccccccccccccccccccc";
    private static final String BOT = "fixture-bot", OTHER_BOT = "other-fixture-bot";
    private static final String NAMED = "s_01arz3ndektsv4rrffq69g5fay";
    private static final String MAIN_NATIVE = "manual-fixture-main", NAMED_NATIVE = "manual-fixture-named";
    private static final String CONNECTION = "manual-fixture-connection";
    private static final String HOST = "signin.example.test", ORIGIN = "https://" + HOST;
    private static final String DIGEST = "abababababababababababababababababababababababababababababababab";
    private static final String OTHER_DIGEST = "cdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcd";
    private static final String SIGN_IN_CARD = "c_ab12cd34ef", VERIFY_CARD = "c_01ab23cd45";

    private record Call(HerReplyDraft.Target source, String card, String digest, HerService.SettingsResult complete) {}

    static void run(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        List<Call> reviews = new ArrayList<>(), declines = new ArrayList<>();
        AtomicReference<HerPage> page = new AtomicReference<>();
        AtomicReference<Dialog> window = new AtomicReference<>();
        AtomicReference<HerChatGptAuth> authorization = new AtomicReference<>();
        JSONObject own = world(OWNER, DEVICE, true), other = world(OTHER_OWNER, OTHER_DEVICE, true);
        String expires = Instant.now().plusSeconds(240).truncatedTo(ChronoUnit.SECONDS).toString();
        JSONObject sign = card(SIGN_IN_CARD, "fill", expires, false), verification = card(VERIFY_CARD, "fill", expires, true);
        try {
            onMain(test, () -> {
                HerChatGptAuth auth = new HerChatGptAuth(activity, ui, ignored -> false, () -> {},
                        (method, params, timeout) -> { throw new AssertionError("Unexpected authorization"); },
                        url -> { throw new AssertionError("The card must not launch a browser"); }, notice -> {});
                authorization.set(auth);
                HerPage shown = new HerPage(activity, () -> { throw new AssertionError("Unexpected environment action"); },
                        null, auth, unused -> { throw new AssertionError("Unexpected skill picker"); },
                        unused -> { throw new AssertionError("Unexpected file picker"); },
                        (owner, device, session, machine) -> { throw new AssertionError("Unexpected coding session"); },
                        (machine, task) -> {});
                shown.setManualLoginTransport((source, id) -> new HerManualLogin.Connection() {
                    @Override public boolean current() { return true; }
                    @Override public void review(HerService.SettingsResult done) {
                        reviews.add(new Call(source, id, "", done));
                    }
                    @Override public void decline(String digest, HerService.SettingsResult done) {
                        declines.add(new Call(source, id, digest, done));
                    }
                });
                page.set(shown);
                Dialog dialog = new Dialog(activity);
                window.set(dialog);
                dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
                dialog.setContentView(shown.view());
                dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
                dialog.show();
                dialog.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
                shown.showSession(own, MACHINE, "");
            });
            verifyAvailability(test, page.get(), ui, own, sign, expires, reviews, declines);
            verifySignIn(test, page.get(), ui, sign, expires, reviews, declines);
            verifyVerification(test, page.get(), ui, verification, expires, reviews, declines);
            verifyStale(test, page.get(), ui, own, other, sign, verification, expires, reviews, declines);
        } finally {
            onMain(test, () -> {
                if (page.get() != null) page.get().close();
                if (authorization.get() != null) authorization.get().close();
                if (window.get() != null) window.get().dismiss();
            });
        }
    }

    private static void verifyAvailability(Instrumentation test, HerPage page, HermeshUi ui, JSONObject world,
                                           JSONObject sign, String expires, List<Call> reviews, List<Call> declines) {
        String signIn = ui.t("Review sign-in request", "查看登录请求");
        String verify = ui.t("Review verification request", "查看验证请求");
        JSONObject expired = card("c_xx12ab34cd", "fill", "2020-01-01T00:00:00Z", false);
        JSONObject desktop = card("c_cd34ab12ef", "app_fill", expires, false);
        JSONObject takeover = card("c_ef34ab12cd", "chrome_takeover", expires, false);
        JSONObject unrelated = card("c_de34ab12ed", "fill", expires, false);
        put(unrelated, "kind", "connect");
        JSONObject ended = state("", MAIN_NATIVE, true, call("ended", sign), result("ended", sign),
                fields("type", "card_resolved", "card_id", SIGN_IN_CARD, "outcome", "declined"));
        JSONObject duplicate = state("", MAIN_NATIVE, true, call("duplicate", sign), result("duplicate", sign), result("duplicate", sign));
        JSONObject repeated = state("", MAIN_NATIVE, true,
                call("first", sign), result("first", sign), call("second", sign), result("second", sign));
        List<JSONObject> blocked = List.of(
                state("", MAIN_NATIVE, false, call("offline", sign), result("offline", sign)),
                state(NAMED, NAMED_NATIVE, true, call("unselected", sign), result("unselected", sign)),
                state("", MAIN_NATIVE, true, call("expired", expired), result("expired", expired)),
                state("", MAIN_NATIVE, true, call("unsupported", unrelated), result("unsupported", unrelated)),
                state("", MAIN_NATIVE, true, call("desktop", desktop), result("desktop", desktop)),
                state("", MAIN_NATIVE, true, call("takeover", takeover), result("takeover", takeover)),
                state("", MAIN_NATIVE, true, call("mismatched-id", expired), result("mismatched-id", sign)),
                state("", MAIN_NATIVE, true, call("draft", sign)), ended, duplicate, repeated);
        onMain(test, () -> {
            for (int i = 0; i < blocked.size(); i++) {
                page.onHerState(blocked.get(i));
                require(!actionable(text(page.view(), signIn)) && !actionable(text(page.view(), verify)),
                        "Invalid, non-live, duplicate, ended or unrelated evidence cannot offer a manual action, case " + i);
            }
            page.updateWorld(world(OWNER, DEVICE, false));
            page.onHerState(state("", MAIN_NATIVE, true, call("older-host", sign), result("older-host", sign)));
            require(!actionable(text(page.view(), signIn)), "An older host cannot offer the mobile manual action");
            page.updateWorld(world);
            require(reviews.isEmpty() && declines.isEmpty(), "Rendering does not review or decline automatically");
        });
    }

    private static void verifySignIn(Instrumentation test, HerPage page, HermeshUi ui, JSONObject card,
                                     String expires, List<Call> reviews, List<Call> declines) {
        String open = ui.t("Review sign-in request", "查看登录请求");
        String title = ui.t("Sign-in request", "登录请求"), confirm = ui.t("Sign In Manually", "手动登录");
        HerReplyDraft.Target target = target(OWNER, DEVICE, "", MAIN_NATIVE);
        onMain(test, () -> page.onHerState(state("", MAIN_NATIVE, true, call("first-valid", card), result("first-valid", card))));
        View trigger = pressCard(test, page, open);
        awaitOnMain(test, "Opening starts with only a fresh review",
                () -> activeDialog(title) != null && text(activeDialog(title), confirm) == null);
        onMain(test, () -> {
            trigger.performClick();
            require(reviews.size() == 1 && declines.isEmpty(), "Only one fresh review may be in flight");
            assertCall(reviews.get(0), target, SIGN_IN_CARD, "");
            reviews.get(0).complete.complete(review(OTHER_BOT, MAIN_NATIVE, SIGN_IN_CARD, expires, false), null);
        });
        verifyFailure(test, ui, title, confirm);
        dialogButton(test, title, android.R.id.button2, () -> require(declines.isEmpty(), "Wrong scope must not decline"));

        pressCard(test, page, open);
        onMain(test, () -> {
            require(reviews.size() == 2 && declines.isEmpty(), "Retrying after dismissal must request a fresh review");
            assertCall(reviews.get(1), target, SIGN_IN_CARD, "");
            reviews.get(1).complete.complete(review(BOT, MAIN_NATIVE, SIGN_IN_CARD, expires, false), null);
        });
        awaitOnMain(test, "Reviewed sign-in must show the exact site", () -> {
            View dialog = activeDialog(title);
            return dialog != null && actionable(text(dialog, confirm)) && text(dialog, ORIGIN) != null
                    && text(dialog, "Not a manual input field") == null;
        });
        dialogButton(test, title, android.R.id.button2, () -> require(declines.isEmpty(), "Cancel leaves the source card untouched"));

        pressCard(test, page, open);
        onMain(test, () -> {
            require(reviews.size() == 3 && declines.isEmpty(), "A second explicit review still makes no mutation");
            reviews.get(2).complete.complete(review(BOT, MAIN_NATIVE, SIGN_IN_CARD, expires, false), null);
        });
        pressConfirm(test, title, confirm);
        onMain(test, () -> {
            require(declines.size() == 1, "A confirmed manual action requests one decline");
            Call sent = declines.get(0);
            assertCall(sent, target, SIGN_IN_CARD, DIGEST);
            sent.complete.complete(receipt(BOT, MAIN_NATIVE, SIGN_IN_CARD, OTHER_DIGEST), null);
        });
        verifyFailure(test, ui, title, confirm);
        dialogButton(test, title, android.R.id.button2, () -> require(declines.size() == 1, "A mismatched receipt cannot auto-retry"));
    }

    private static void verifyVerification(Instrumentation test, HerPage page, HermeshUi ui, JSONObject card,
                                           String expires, List<Call> reviews, List<Call> declines) {
        String open = ui.t("Review verification request", "查看验证请求");
        String title = ui.t("Verification request", "验证请求"), confirm = ui.t("Verify Manually", "手动验证");
        HerReplyDraft.Target target = target(OWNER, DEVICE, "", MAIN_NATIVE);
        onMain(test, () -> page.onHerState(state("", MAIN_NATIVE, true, call("otp", card), result("otp", card))));
        pressCard(test, page, open);
        onMain(test, () -> {
            require(reviews.size() == 4 && declines.size() == 1, "Opening verification only reads its summary");
            assertCall(reviews.get(3), target, VERIFY_CARD, "");
            reviews.get(3).complete.complete(review(BOT, MAIN_NATIVE, VERIFY_CARD, expires, true), null);
        });
        View oldButton = pressConfirm(test, title, confirm);
        onMain(test, () -> {
            oldButton.performClick();
            require(declines.size() == 2, "A repeated confirmation while applying must not submit twice");
            Call sent = declines.get(1);
            assertCall(sent, target, VERIFY_CARD, DIGEST);
            sent.complete.complete(receipt(BOT, MAIN_NATIVE, VERIFY_CARD, DIGEST), null);
        });
        String declined = "Her · " + ui.t("Interactive card · Declined", "交互卡片 · 已拒绝");
        awaitOnMain(test, "Exact acknowledgement closes review and removes the completed action",
                () -> activeDialog(title) == null && !actionable(text(page.view(), open)) && text(page.view(), declined) != null);
    }

    private static void verifyStale(Instrumentation test, HerPage page, HermeshUi ui, JSONObject own, JSONObject other,
                                    JSONObject signCard, JSONObject verifyCard, String expires,
                                    List<Call> reviews, List<Call> declines) {
        String sign = ui.t("Review sign-in request", "查看登录请求");
        String verify = ui.t("Review verification request", "查看验证请求");
        String signTitle = ui.t("Sign-in request", "登录请求"), verifyTitle = ui.t("Verification request", "验证请求");
        String confirm = ui.t("Verify Manually", "手动验证");
        JSONObject named = state(NAMED, NAMED_NATIVE, true, call("named-otp", verifyCard), result("named-otp", verifyCard));
        onMain(test, () -> page.onHerState(state("", MAIN_NATIVE, true, call("late-review", signCard), result("late-review", signCard))));
        pressCard(test, page, sign);
        onMain(test, () -> {
            require(reviews.size() == 5, "The original conversation begins an isolated review");
            Call previous = reviews.get(4);
            page.showSession(own, MACHINE, NAMED);
            page.onHerState(named);
            previous.complete.complete(review(BOT, MAIN_NATIVE, SIGN_IN_CARD, expires, false), null);
        });
        awaitOnMain(test, "A late approval summary cannot reopen a replaced chat",
                () -> activeDialog(signTitle) == null && declines.size() == 2);

        pressCard(test, page, verify);
        onMain(test, () -> {
            require(reviews.size() == 6, "The new conversation starts its own new review");
            assertCall(reviews.get(5), target(OWNER, DEVICE, NAMED, NAMED_NATIVE), VERIFY_CARD, "");
            reviews.get(5).complete.complete(review(BOT, NAMED_NATIVE, VERIFY_CARD, expires, true), null);
        });
        pressConfirm(test, verifyTitle, confirm);
        onMain(test, () -> {
            require(declines.size() == 3, "The named scoped card may be sent once");
            Call previous = declines.get(2);
            assertCall(previous, target(OWNER, DEVICE, NAMED, NAMED_NATIVE), VERIFY_CARD, DIGEST);
            page.showSession(other, MACHINE, NAMED);
            page.onHerState(named);
            previous.complete.complete(receipt(BOT, NAMED_NATIVE, VERIFY_CARD, DIGEST), null);
        });
        awaitOnMain(test, "A late response must not mark another owner's matching card completed",
                () -> activeDialog(verifyTitle) == null && actionable(text(page.view(), verify)) && declines.size() == 3);
        pressCard(test, page, verify);
        onMain(test, () -> {
            require(reviews.size() == 7, "Replacement workspace remains able to inspect its own separate receipt");
            assertCall(reviews.get(6), target(OTHER_OWNER, OTHER_DEVICE, NAMED, NAMED_NATIVE), VERIFY_CARD, "");
        });
        dialogButton(test, verifyTitle, android.R.id.button2, () -> require(declines.size() == 3, "Only three explicit attempts submitted"));
    }

    private static JSONObject world(String owner, String device, boolean capable) {
        JSONObject her = fields("enabled", true, "running", true, "modelReady", true);
        if (capable) {
            put(her, "methods", new JSONArray().put("cards/mobile_manual_review").put("cards/mobile_manual_decline"));
        }
        JSONObject machine = fields("machineId", MACHINE, "name", "Manual sign-in fixture computer", "online", true, "her", her);
        JSONObject named = fields("sessionId", NAMED, "machineId", MACHINE, "title", "Named manual fixture conversation",
                "status", "SESSION_STATUS_IDLE", "agent", "her", "modelSelection", fields("instanceId", "her"));
        return fields("status", fields("initialized", true, "relayConnected", true, "ownerId", owner, "deviceKeyId", device),
                "machines", new JSONArray().put(machine), "sessions", new JSONArray().put(named));
    }

    private static JSONObject state(String task, String session, boolean online, JSONObject... records) {
        JSONObject state = fields("machineId", MACHINE, "sessionId", task, "conversation", task.isEmpty() ? "" : session,
                "connectionId", online ? CONNECTION : "", "online", online, "bot", fields("id", BOT, "default", true),
                "snapshot", fields("session", fields("session_id", session),
                        "transcript", fields("items", new JSONArray(List.of(records)))));
        if (!task.isEmpty()) put(state, "taskRecord", fields("sessionId", task, "machineId", MACHINE,
                "status", "SESSION_STATUS_IDLE", "title", "Named manual fixture conversation"));
        return state;
    }

    private static JSONObject call(String id, JSONObject card) {
        return fields("type", "message", "message_id", "assistant-" + id, "message",
                fields("role", "assistant", "content", new JSONArray().put(fields("type", "tool_call", "id", id,
                        "name", "send_to_user", "arguments",
                        fields("type", "card", "card", card.optString("id"), "text", "Review the fixture site")))));
    }

    private static JSONObject result(String id, JSONObject card) {
        return fields("type", "tool_result", "call_id", id, "result",
                fields("call_id", id, "tool_name", "send_to_user", "is_error", false, "details", fields("card", card)));
    }

    private static JSONObject card(String id, String mode, String expires, boolean verify) {
        JSONObject loginField = fields("id", "f1", "kind", verify ? "one_time_code" : "password",
                "label", "Not a manual input field", "secret", true);
        return fields("id", id, "kind", "site_login", "title", "Fixture site", "asked_by", "owner",
                "expires_at", expires, "ops", new JSONArray(), "body",
                fields("mode", mode, "origin", ORIGIN, "host", HOST, "fields", new JSONArray().put(loginField)));
    }

    private static JSONObject review(String bot, String session, String id, String expires, boolean verify) {
        return fields("bot", bot, "session", session, "card", id, "mode", "fill", "state", "open",
                "origin", ORIGIN, "host", HOST, "askedBy", "owner", "expiresAt", expires, "verifyOnly", verify, "digest", DIGEST);
    }

    private static JSONObject receipt(String bot, String session, String id, String digest) {
        return fields("bot", bot, "session", session, "card", id, "digest", digest, "declined", true);
    }

    private static HerReplyDraft.Target target(String owner, String device, String task, String nativeSession) {
        return new HerReplyDraft.Target(owner, device, MACHINE, task, BOT, task.isEmpty() ? "" : nativeSession, nativeSession);
    }

    private static void assertCall(Call call, HerReplyDraft.Target source, String card, String digest) {
        require(call.source.equals(source) && call.card.equals(card) && call.digest.equals(digest),
                "The request must carry the exact source and only its reviewed card and digest");
    }

    private static void verifyFailure(Instrumentation test, HermeshUi ui, String title, String confirm) {
        String failed = ui.t("Could not confirm this request. Check it on the execution computer.",
                "无法确认此请求。请在运行任务的电脑上查看。");
        awaitOnMain(test, "Failed or unverified review does not offer a positive action", () -> {
            View root = activeDialog(title);
            return root != null && text(root, failed) != null && !actionable(text(root, confirm));
        });
    }

    private static View pressCard(Instrumentation test, HerPage page, String label) {
        AtomicReference<View> tapped = new AtomicReference<>();
        awaitOnMain(test, "Missing the visible " + label + " card action", () -> {
            TextView action = text(page.view(), label);
            if (!visible(action) || !actionable(action)) return false;
            require(action.performClick(), "Card action was not dispatched");
            tapped.set(action);
            return true;
        });
        return tapped.get();
    }

    private static View pressConfirm(Instrumentation test, String title, String label) {
        AtomicReference<View> tapped = new AtomicReference<>();
        awaitOnMain(test, "Missing the reviewed " + label + " action", () -> {
            View root = activeDialog(title);
            TextView action = root == null ? null : text(root, label);
            if (!visible(action) || !actionable(action)) return false;
            require(action.performClick(), "Manual confirmation was not dispatched");
            tapped.set(action);
            return true;
        });
        return tapped.get();
    }

    private static void put(JSONObject value, String key, Object field) {
        try { value.put(key, field); }
        catch (Exception invalid) { throw new AssertionError("Malformed fixture JSON", invalid); }
    }

    private static TextView text(View root, String label) {
        if (root.getVisibility() != View.VISIBLE) return null;
        if (root instanceof TextView title && label.contentEquals(title.getText())) return title;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                TextView found = text(group.getChildAt(i), label);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static View activeDialog(String title) {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int i = windows.size() - 1; i >= 0; i--) {
            View window = windows.get(i);
            if (window.isAttachedToWindow() && window.isShown() && text(window, title) != null) return window;
        }
        return null;
    }

    private static boolean visible(View control) {
        return control != null && control.isAttachedToWindow() && control.isShown()
                && control.getGlobalVisibleRect(new Rect());
    }

    private static boolean actionable(View control) {
        return control != null && control.isEnabled() && control.isClickable();
    }

    private static void awaitOnMain(Instrumentation test, String message, BooleanSupplier ready) {
        long deadline = SystemClock.uptimeMillis() + 4_000;
        do {
            boolean[] found = {false};
            onMain(test, () -> found[0] = ready.getAsBoolean());
            if (found[0]) return;
            SystemClock.sleep(40);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Her manual sign-in card: " + message);
    }

    private static void dialogButton(Instrumentation test, String title, int id, Runnable checkBeforeClick) {
        awaitOnMain(test, "Missing dialog action in " + title, () -> {
            View shown = activeDialog(title);
            View button = shown == null ? null : shown.findViewById(id);
            if (!visible(button) || !button.isEnabled()) return false;
            checkBeforeClick.run();
            require(button.performClick(), "Dialog action was not dispatched");
            return true;
        });
        test.waitForIdleSync();
        awaitOnMain(test, "Dialog did not dismiss: " + title, () -> activeDialog(title) == null);
    }

    private static void require(boolean valid, String problem) {
        if (!valid) throw new AssertionError("Her manual sign-in card: " + problem);
    }
}
