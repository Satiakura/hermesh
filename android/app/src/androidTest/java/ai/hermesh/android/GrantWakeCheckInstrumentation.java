package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static ai.hermesh.android.HerModelKeyInstrumentation.action;
import static ai.hermesh.android.HerModelKeyInstrumentation.await;
import static ai.hermesh.android.HerModelKeyInstrumentation.click;
import static ai.hermesh.android.HerModelKeyInstrumentation.require;
import static ai.hermesh.android.HerModelKeyInstrumentation.window;
import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Drives the configured wake's exact manual check using only mock reads and an isolated result. */
final class GrantWakeCheckInstrumentation {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa", DEVICE = "b".repeat(52);
    private static final String FIRST_GRANT = "g_01arz3ndektsv4rrffq69g5fav", GRANT = "g_01arz3ndektsv4rrffq69g5fb0";
    private static final String FIRST_CLIENT = "c_ffffffffffffffffffffffff", CLIENT = "c_gggggggggggggggggggggggg";
    private static final String LABEL = "Same name wake check fixture", NAME = "reviewer";
    private static final String START = "b".repeat(64), REPLACEMENT = "c".repeat(64), NEWEST = "d".repeat(64);
    private static final String PRIVATE_URL = "https://wake-private.example.test/hidden-path";
    private static final String PRIVATE_AUTH = "fixture-bearer-private";

    private record Call(JSONObject request, GrantsPage.Result result) {
        void answer(JSONObject reply) { result.complete(reply, null); }
    }

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        String grants = ui.t("Agent grants", "智能体授权");
        String row = LABEL + " · " + ui.t("Offline", "离线");
        String detail = ui.t("Wake " + NAME, "唤醒 " + NAME);
        String wakeOnce = ui.t("Wake It Once…", "唤醒一次…");
        String confirm = ui.t("Wake " + NAME + " once?", "唤醒 " + NAME + " 一次？");
        String accepted = ui.t("Wake request accepted.", "已接收唤醒请求。");
        String denied = ui.t("The wake request was not accepted: Key not accepted (401)",
                "唤醒请求未获接受：密钥未获接受（401）");
        String changed = ui.t("This wake changed. No wake was requested. Review it again.",
                "此唤醒已更改，未发送请求。请重新核对。");
        String uncertain = ui.t("Could not confirm the wake. Check its history before leaving this page.",
                "无法确认唤醒结果。请查看最近记录。");
        String checkStatus = ui.t("Check Status", "检查状态");
        String expiry = Instant.now().plusSeconds(86400).toString();
        AtomicReference<JSONObject> world = new AtomicReference<>(world(expiry, true));
        AtomicReference<GrantsPage> page = new AtomicReference<>();
        ArrayDeque<Call> reads = new ArrayDeque<>(), checks = new ArrayDeque<>();
        int[] sent = {0};
        GrantsPage.Rpc rpc = (method, params, done) -> {
            require(OWNER.equals(params.opt("owner")) && DEVICE.equals(params.opt("device"))
                            && GRANT.equals(params.opt("grantId")) && CLIENT.equals(params.opt("clientId")),
                    "Wake requests must stay on the trusted profile, grant, and client the user opened.");
            if (GrantsPage.LIST_WAKES.equals(method)) {
                require(params.length() == 4, "Reading wake status cannot select or change a webhook.");
                reads.add(new Call(params, done));
            } else if (GrantsPage.CHECK_WAKE.equals(method)) {
                require(params.length() == 7 && NAME.equals(params.opt("name")) && "1".equals(params.opt("grantVersion")),
                        "Wake once must add only the selected name and the reviewed wake and grant versions.");
                ++sent[0];
                checks.add(new Call(params, done));
            } else {
                throw new AssertionError("An unrelated mutation or legacy wake call was attempted: " + method);
            }
        };
        try {
            onMain(test, () -> page.set(GrantsPage.open(activity, world.get(), rpc, world::get,
                    ignored -> { throw new AssertionError("Wake once does not approve an agent."); })));
            View selected = await(test, () -> {
                int[] seen = {0};
                return find(window(grants), view -> view.isClickable() && view.isEnabled() && words(view, row)
                        && seen[0]++ == 1);
            }, "the selected same-name grant row");
            onMain(test, () -> click(selected, "open the exact grant"));
            answer(test, reads, snapshot(false, START, 7));
            press(test, LABEL, detail);
            answer(test, reads, snapshot(false, START, 7));
            await(test, () -> has(window(detail), "7") && action(window(detail), wakeOnce) == null,
                    "old relay support without a manual wake action");
            closeDetail(test, detail);

            press(test, LABEL, detail);
            answer(test, reads, snapshot(true, "malformed", 8));
            await(test, () -> has(window(detail), "8") && action(window(detail), wakeOnce) == null,
                    "a supported relay with no usable configuration revision");
            closeDetail(test, detail);

            press(test, LABEL, detail);
            answer(test, reads, snapshot(true, START, 7));
            press(test, detail, wakeOnce);
            String warning = ui.t("Agent: ", "智能体：") + LABEL + "\n\n" + ui.t(
                    "Hermesh will call this configured wake once. The agent or bot may run and read its waiting messages.",
                    "Hermesh 会调用已配置的唤醒一次。智能体或机器人可能运行并读取等待中的消息。");
            await(test, () -> has(window(confirm), warning), "confirmation of the named existing wake and its side effect");
            noSecrets(test, confirm);
            View cancel = button(test, confirm, android.R.id.button2);
            onMain(test, () -> click(cancel, "cancel waking"));
            await(test, () -> window(confirm) == null, "the cancelled confirmation");
            onMain(test, () -> require(reads.isEmpty() && sent[0] == 0, "Cancel must not mutate or preflight the wake."));

            approve(test, detail, wakeOnce, confirm);
            onMain(test, () -> require(sent[0] == 0, "The relay must be re-read before waking."));
            answer(test, reads, snapshot(true, REPLACEMENT, 9));
            await(test, () -> has(window(detail), "9") && has(window(detail), changed) && action(window(detail), wakeOnce) != null,
                    "the replacement configuration, offered only for a new review");
            onMain(test, () -> require(sent[0] == 0, "The previous review must not wake a replacement configuration."));

            approve(test, detail, wakeOnce, confirm);
            answer(test, reads, snapshot(true, REPLACEMENT, 9));
            Call first = take(test, checks, "the single exact wake check");
            onMain(test, () -> {
                require(reads.isEmpty() && sent[0] == 1 && REPLACEMENT.equals(first.request().opt("revision"))
                                && action(window(detail), wakeOnce) == null,
                        "Double confirmation cannot create two requests or leave another check active.");
                first.answer(receipt(REPLACEMENT, true, 202));
            });
            await(test, () -> has(window(detail), accepted) && action(window(detail), wakeOnce) != null,
                    "an accepted exact wake request");
            noSecrets(test, detail);

            approve(test, detail, wakeOnce, confirm);
            answer(test, reads, snapshot(true, REPLACEMENT, 9));
            Call rejected = take(test, checks, "a separately reviewed wake check");
            onMain(test, () -> rejected.answer(receipt(REPLACEMENT, false, 401)));
            await(test, () -> has(window(detail), denied) && action(window(detail), wakeOnce) != null,
                    "the redacted HTTP failure");
            noSecrets(test, detail);

            approve(test, detail, wakeOnce, confirm);
            answer(test, reads, snapshot(true, REPLACEMENT, 9));
            Call ambiguous = take(test, checks, "an exact check before an ambiguous reply");
            onMain(test, () -> ambiguous.answer(receipt(REPLACEMENT, true, 503)));
            await(test, () -> has(window(detail), uncertain) && !has(window(detail), accepted) && action(window(detail), wakeOnce) == null
                    && action(window(detail), checkStatus) != null, "only a status read after the contradictory result");
            press(test, detail, checkStatus);
            answer(test, reads, snapshot(true, REPLACEMENT, 10));
            await(test, () -> has(window(detail), "10") && action(window(detail), wakeOnce) == null,
                    "a status read cannot enable a second wake of the uncertain revision");
            noSecrets(test, detail);

            closeDetail(test, detail);
            press(test, LABEL, detail);
            answer(test, reads, snapshot(true, NEWEST, 11));
            press(test, detail, wakeOnce);
            View stale = button(test, confirm, android.R.id.button1);
            onMain(test, () -> {
                world.set(world(expiry, false));
                page.get().update();
                stale.performClick();
            });
            await(test, () -> window(confirm) == null && window(detail) == null,
                    "revocation dismissing the old exact confirmation");
            onMain(test, () -> require(sent[0] == 3 && reads.isEmpty() && checks.isEmpty(),
                    "A stale grant cannot read or submit its previous wake review."));
        } finally {
            if (page.get() != null) onMain(test, page.get()::dismiss);
        }
    }

    private static JSONObject world(String expiry, boolean available) {
        JSONArray grants = new JSONArray().put(grant(FIRST_GRANT, FIRST_CLIENT, expiry));
        if (available) grants.put(grant(GRANT, CLIENT, expiry));
        return fields("status", fields("ownerId", OWNER, "deviceKeyId", DEVICE, "initialized", true,
                "relayConnected", true, "relayUrl", "https://relay.example.test"), "clients", grants);
    }

    private static JSONObject grant(String grant, String client, String expiry) {
        return fields("grantId", grant, "clientId", client, "label", LABEL, "expiresAt", expiry, "grantVersion", "1");
    }

    private static JSONObject snapshot(boolean capability, String revision, int waiting) {
        return fields("grantId", GRANT, "clientId", CLIENT, "supportsCheckExact", capability,
                "wakes", new JSONArray().put(fields("name", NAME, "state", "on", "lastStatus", 204,
                        "waiting", waiting, "recent", new JSONArray(), "revision", revision,
                        "url", PRIVATE_URL, "secret", PRIVATE_AUTH)));
    }

    private static JSONObject receipt(String revision, boolean ok, int status) {
        JSONObject metadata = snapshot(true, revision, 9);
        JSONObject wake = metadata.optJSONArray("wakes").optJSONObject(0);
        wake.optJSONArray("recent").put(fields("at", "2026-12-07T00:00:00Z", "check", true, "as", NAME, "status", status,
                "reason", PRIVATE_URL));
        return fields("grantId", GRANT, "clientId", CLIENT, "supportsCheckExact", true, "wakes", metadata.optJSONArray("wakes"),
                "check", fields("ok", ok, "status", status, "reason", PRIVATE_AUTH), "url", PRIVATE_URL);
    }

    private static void approve(Instrumentation test, String detail, String wakeOnce, String confirm) {
        press(test, detail, wakeOnce);
        View button = button(test, confirm, android.R.id.button1);
        onMain(test, () -> {
            click(button, "confirm the exact wake");
            button.performClick();
        });
    }

    private static void noSecrets(Instrumentation test, String detail) {
        onMain(test, () -> require(find(window(detail), view -> {
            String text = view instanceof TextView line ? line.getText().toString() : "";
            String description = view.getContentDescription() == null ? "" : view.getContentDescription().toString();
            return text.contains(PRIVATE_URL) || text.contains(PRIVATE_AUTH)
                    || description.contains(PRIVATE_URL) || description.contains(PRIVATE_AUTH);
        }) == null, "The wake detail must not expose webhook URLs or authorization text."));
    }

    private static void answer(Instrumentation test, ArrayDeque<Call> calls, JSONObject payload) {
        Call next = take(test, calls, "the exact wake status read");
        onMain(test, () -> next.answer(payload));
    }

    private static Call take(Instrumentation test, ArrayDeque<Call> calls, String phase) {
        return await(test, calls::poll, phase);
    }

    private static void press(Instrumentation test, String title, String label) {
        View clicked = await(test, () -> action(window(title), label), label);
        onMain(test, () -> click(clicked, label));
    }

    private static View button(Instrumentation test, String title, int id) {
        return await(test, () -> {
            View dialog = window(title);
            return dialog == null ? null : dialog.findViewById(id);
        }, "dialog button on " + title);
    }

    private static void closeDetail(Instrumentation test, String title) {
        View close = button(test, title, android.R.id.button1);
        onMain(test, () -> click(close, "close previous wake detail"));
        await(test, () -> window(title) == null, "dismissal of the previous wake detail");
    }

    private static boolean has(View root, String label) {
        return find(root, view -> words(view, label)) != null;
    }

    private static boolean words(View view, String label) {
        return view instanceof TextView text && label.contentEquals(text.getText());
    }

    private static View find(View root, Predicate<View> predicate) {
        if (root == null || !root.isShown()) return null;
        if (predicate.test(root)) return root;
        if (root instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View found = find(group.getChildAt(i), predicate);
            if (found != null) return found;
        }
        return null;
    }
}
