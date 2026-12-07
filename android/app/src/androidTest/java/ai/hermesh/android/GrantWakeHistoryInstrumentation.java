package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.EditText;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static ai.hermesh.android.HerModelKeyInstrumentation.action;
import static ai.hermesh.android.HerModelKeyInstrumentation.await;
import static ai.hermesh.android.HerModelKeyInstrumentation.click;
import static ai.hermesh.android.HerModelKeyInstrumentation.window;
import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Drives the actual grants page and wake detail through a controlled read-only transport. */
final class GrantWakeHistoryInstrumentation {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String DEVICE = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String OTHER_DEVICE = "cccccccccccccccccccccccccccccccccccccccccccccccccccc";
    private static final String FIRST_GRANT = "g_01arz3ndektsv4rrffq69g5fav";
    private static final String SECOND_GRANT = "g_01arz3ndektsv4rrffq69g5fb0";
    private static final String FIRST_CLIENT = "c_ffffffffffffffffffffffff";
    private static final String SECOND_CLIENT = "c_gggggggggggggggggggggggg";
    private static final String NAME = "Wake test agent";
    private static final String URL = "https://not-a-real-wake.invalid/private-wake-value";
    private static final String SECRET = "fixture-private-header-value";
    private static final String TIME = "2026-10-15T17:00:00Z";

    private record Call(JSONObject request, GrantsPage.Result result) {
        void complete(JSONObject reply) { result.complete(reply, null); }
    }

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        String listTitle = ui.t("Agent grants", "智能体授权");
        String sameRow = NAME + " · " + ui.t("Offline", "离线");
        String section = ui.t("Wake on New Messages", "有新消息时唤醒");
        String prefix = ui.t("Wake ", "唤醒 ");
        String selectedWake = prefix + NAME;
        String brokenWake = prefix + "reviewer";
        String foreignWake = prefix + "foreign";
        String retry = ui.t("Retry", "重试");
        String issue = ui.t("Could not read wake status. Try again when connected.", "无法读取唤醒状态。请确认连接后重试。");
        String waiting = ui.t("Waiting messages", "等待中的消息");
        String recent = ui.t("Recent", "最近记录");
        String accepted = ui.t("A try · Accepted", "测试 · 已接收");
        String missed = ui.t("New messages · Not reached", "新消息 · 无法连接");
        String on = ui.t("Turned On", "已开启");
        String broken = ui.t("Not working", "无法工作");
        String notWoken = ui.t("Not woken yet", "尚未唤醒");
        String expiry = Instant.now().plusSeconds(2 * 86400L).toString();
        JSONObject original = world(DEVICE, expiry);
        AtomicReference<JSONObject> live = new AtomicReference<>(original);
        AtomicReference<GrantsPage> grants = new AtomicReference<>();
        List<Call> calls = new ArrayList<>();
        GrantsPage.Rpc rpc = (method, request, callback) -> {
            require(GrantsPage.LIST_WAKES.equals(method), "Wake screen unexpectedly sent " + method);
            require(request.length() == 4 && OWNER.equals(request.opt("owner")) && DEVICE.equals(request.opt("device")),
                    "The read must bind the original trusted device and owner.");
            calls.add(new Call(request, callback));
        };

        try {
            onMain(test, () -> grants.set(GrantsPage.open(activity, original, rpc, live::get, ignored -> {
                throw new AssertionError("The wake screen cannot approve agents.");
            })));
            openGrant(test, listTitle, sameRow, 0);
            await(test, () -> calls.size() == 1, "the first agent's wake request");
            onMain(test, () -> exact(calls.get(0), FIRST_GRANT, FIRST_CLIENT));
            close(test, NAME);
            openGrant(test, listTitle, sameRow, 1);
            await(test, () -> calls.size() == 2, "the second same-name agent's wake request");
            onMain(test, () -> {
                exact(calls.get(1), SECOND_GRANT, SECOND_CLIENT);
                calls.get(0).complete(foreign());
                require(!has(window(NAME), foreignWake), "A closed same-name grant must not populate the new detail.");
                calls.get(1).complete(foreign());
            });
            await(test, () -> has(window(NAME), issue) && action(window(NAME), retry) != null,
                    "a retryable error for a response carrying the other grant's identity");
            onMain(test, () -> {
                require(!has(window(NAME), foreignWake), "A mismatched response cannot show the other grant's wake.");
                click(action(window(NAME), retry), "retry the selected grant");
            });
            await(test, () -> calls.size() == 3, "the exact retried request");
            onMain(test, () -> {
                exact(calls.get(2), SECOND_GRANT, SECOND_CLIENT);
                calls.get(2).complete(second(3, 7, false));
            });
            await(test, () -> has(window(NAME), section) && action(window(NAME), selectedWake) != null
                    && action(window(NAME), brokenWake) != null, "the selected grant's two wake states");
            onMain(test, () -> {
                require(!has(window(NAME), foreignWake), "The two same-name grants kept separate history.");
                requireNoSecrets();
                click(action(window(NAME), selectedWake), "read the default wake history");
            });
            View selectedDialog = await(test, () -> {
                View dialog = window(selectedWake);
                return calls.size() == 4 && has(dialog, on) && has(dialog, waiting) && has(dialog, "3")
                        && has(dialog, recent) && has(dialog, accepted) && has(dialog, missed) ? dialog : null;
            }, "the known pending count and recent history while re-reading the exact grant");
            onMain(test, () -> {
                exact(calls.get(3), SECOND_GRANT, SECOND_CLIENT);
                calls.get(3).complete(second(4, 7, true));
            });
            await(test, () -> window(selectedWake) == selectedDialog && has(selectedDialog, "4")
                            && has(selectedDialog, on) && has(selectedDialog, accepted) && has(selectedDialog, missed),
                    "a fresh result updates the same dialog using the wake name across response ordering");
            onMain(test, () -> {
                View dialog = window(selectedWake);
                require(dialog != null && find(dialog, v -> v instanceof EditText) == null
                                && !shown(dialog.findViewById(android.R.id.button2))
                                && !shown(dialog.findViewById(android.R.id.button3)) && calls.size() == 4,
                        "Opening history is read-only and does not send a wake or edit request.");
                requireNoSecrets();
            });
            close(test, selectedWake);
            await(test, () -> action(window(NAME), brokenWake) != null, "the parent grant retaining its wake list");
            onMain(test, () -> click(action(window(NAME), brokenWake), "read a named wake's history"));
            await(test, () -> calls.size() == 5 && has(window(brokenWake), broken) && has(window(brokenWake), waiting)
                            && has(window(brokenWake), "7") && has(window(brokenWake), notWoken),
                    "the other wake's status and empty history while re-reading");
            onMain(test, () -> {
                exact(calls.get(4), SECOND_GRANT, SECOND_CLIENT);
                calls.get(4).complete(second(4, 8, false));
            });
            await(test, () -> has(window(brokenWake), "8") && has(window(brokenWake), broken),
                    "a fresh result updates the named wake independently");
            onMain(test, GrantWakeHistoryInstrumentation::requireNoSecrets);
            onMain(test, () -> {
                live.set(fields("status", original.optJSONObject("status"),
                        "clients", new JSONArray().put(grant(FIRST_GRANT, FIRST_CLIENT, expiry))));
                grants.get().update();
            });
            await(test, () -> window(brokenWake) == null && window(NAME) != null
                            && !has(window(NAME), selectedWake) && !has(window(NAME), brokenWake) && calls.size() == 5,
                    "a revoked grant clears the open wake detail without another read");
            close(test, NAME);

            onMain(test, () -> live.set(original));
            openGrant(test, listTitle, sameRow, 1);
            await(test, () -> calls.size() == 6, "a fresh read for the same grant");
            onMain(test, () -> {
                exact(calls.get(5), SECOND_GRANT, SECOND_CLIENT);
                live.set(world(OTHER_DEVICE, expiry));
                grants.get().update();
                calls.get(5).complete(second(4, 8, false));
            });
            test.waitForIdleSync();
            onMain(test, () -> {
                require(!has(window(NAME), selectedWake) && !has(window(NAME), brokenWake) && calls.size() == 6,
                        "A response from the previous trusted device cannot reopen the wake list.");
                requireNoSecrets();
            });
        } finally {
            if (grants.get() != null) onMain(test, grants.get()::dismiss);
        }
    }

    private static JSONObject world(String device, String expiry) {
        return fields("status", fields("ownerId", OWNER, "deviceKeyId", device, "initialized", true,
                        "relayConnected", true, "relayUrl", "https://relay.example.test"),
                "clients", new JSONArray().put(grant(FIRST_GRANT, FIRST_CLIENT, expiry))
                        .put(grant(SECOND_GRANT, SECOND_CLIENT, expiry)));
    }

    private static JSONObject grant(String grant, String client, String expiry) {
        return fields("grantId", grant, "clientId", client, "label", NAME, "expiresAt", expiry, "grantVersion", "1");
    }

    private static JSONObject foreign() {
        return fields("grantId", FIRST_GRANT, "clientId", FIRST_CLIENT,
                "wakes", new JSONArray().put(fields("name", "foreign", "state", "on", "waiting", 99, "lastStatus", 0,
                        "recent", new JSONArray(), "url", URL, "reason", SECRET)));
    }

    private static JSONObject second(int defaultWaiting, int namedWaiting, boolean reversed) {
        JSONArray recent = new JSONArray()
                .put(fields("at", TIME, "check", true, "as", "", "status", 204))
                .put(fields("at", "2026-10-15T16:58:00Z", "check", false, "as", "", "status", 0,
                        "reason", URL + " " + SECRET));
        JSONObject own = fields("name", "", "state", "on", "waiting", defaultWaiting, "lastRingAt", TIME, "lastStatus", 204,
                "recent", recent, "url", URL, "authorization", SECRET);
        JSONObject named = fields("name", "reviewer", "state", "broken", "waiting", namedWaiting, "lastStatus", 403,
                "recent", new JSONArray(), "reason", URL + " " + SECRET);
        JSONArray wakes = reversed ? new JSONArray().put(named).put(own) : new JSONArray().put(own).put(named);
        return fields("grantId", SECOND_GRANT, "clientId", SECOND_CLIENT, "signingSecret", SECRET, "wakes", wakes);
    }

    private static void exact(Call call, String grant, String client) {
        require(grant.equals(call.request().opt("grantId")) && client.equals(call.request().opt("clientId")),
                "Only the selected grant receipt and client ID must be requested.");
    }

    private static void openGrant(Instrumentation test, String title, String label, int ordinal) {
        View row = await(test, () -> {
            int[] index = {0};
            return find(window(title), view -> view.isClickable() && view.isEnabled()
                    && view instanceof TextView text && label.contentEquals(text.getText()) && index[0]++ == ordinal);
        }, "same-name grant row " + ordinal);
        onMain(test, () -> click(row, "open the selected same-name grant"));
    }

    private static void close(Instrumentation test, String title) {
        View button = await(test, () -> {
            View root = window(title);
            return root == null ? null : root.findViewById(android.R.id.button1);
        }, "the close button for " + title);
        onMain(test, () -> click(button, "close " + title));
        await(test, () -> window(title) == null, "close of " + title);
    }

    private static boolean has(View root, String text) {
        return find(root, view -> view instanceof TextView label && text.contentEquals(label.getText())) != null;
    }

    private static boolean shown(View view) { return view != null && view.isShown(); }

    private static void requireNoSecrets() {
        for (View root : WindowInspector.getGlobalWindowViews()) {
            require(find(root, view -> view instanceof TextView text && isPrivate(text.getText())
                            || isPrivate(view.getContentDescription())) == null,
                    "A wake URL or header appeared in text or accessibility content.");
        }
    }

    private static boolean isPrivate(CharSequence content) {
        return content != null && (content.toString().contains(URL) || content.toString().contains(SECRET));
    }

    private static View find(View view, Predicate<View> matches) {
        if (view == null || !view.isShown()) return null;
        if (matches.test(view)) return view;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View found = find(group.getChildAt(i), matches);
            if (found != null) return found;
        }
        return null;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError("Grant wake history: " + message);
    }
}
