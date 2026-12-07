package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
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
import static ai.hermesh.android.HerModelKeyInstrumentation.require;
import static ai.hermesh.android.HerModelKeyInstrumentation.window;
import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Drives the real grant wake confirmation and live readback against an isolated relay fixture. */
final class GrantWakeStopInstrumentation {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String DEVICE = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String OTHER_GRANT = "g_01arz3ndektsv4rrffq69g5fav";
    private static final String GRANT = "g_01arz3ndektsv4rrffq69g5fb0";
    private static final String OTHER_CLIENT = "c_ffffffffffffffffffffffff";
    private static final String CLIENT = "c_gggggggggggggggggggggggg";
    private static final String LABEL = "Same name wake stop fixture";
    private static final String NAME = "reviewer";
    private static final String DEFAULT = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String ORIGINAL = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String REPLACEMENT = "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc";

    private record Call(JSONObject request, GrantsPage.Result result) {
        void complete(JSONObject response) { result.complete(response, null); }
        void fail() { result.complete(null, "fixture: outcome not received"); }
    }

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        String listTitle = ui.t("Agent grants", "智能体授权");
        String row = LABEL + " · " + ui.t("Offline", "离线");
        String section = ui.t("Wake on New Messages", "有新消息时唤醒");
        String namedWake = ui.t("Wake " + NAME, "唤醒 " + NAME);
        String defaultWake = ui.t("Wake " + LABEL, "唤醒 " + LABEL);
        String stop = ui.t("Stop Waking…", "停止唤醒…");
        String confirmNamed = ui.t("Stop waking " + NAME + "?", "停止唤醒 " + NAME + "？");
        String confirmDefault = ui.t("Stop waking " + LABEL + "?", "停止唤醒 " + LABEL + "？");
        String keepWaiting = ui.t("Hermesh will stop calling its webhook. Its messages will still be waiting.",
                "Hermesh 将停止调用它的 Webhook。等待中的消息仍会保留。");
        String namedExplanation = ui.t("Agent: ", "智能体：") + LABEL + "\n\n" + keepWaiting;
        String unsure = ui.t("Could not confirm the change. Check wake status before trying again.",
                "无法确认更改。请先检查唤醒状态。");
        String checkStatus = ui.t("Check Status", "检查状态");
        String expiry = Instant.now().plusSeconds(86400L).toString();
        JSONObject original = world(expiry, true);
        AtomicReference<JSONObject> current = new AtomicReference<>(original);
        AtomicReference<GrantsPage> grants = new AtomicReference<>();
        List<Call> reads = new ArrayList<>(), stops = new ArrayList<>();
        GrantsPage.Rpc rpc = (method, request, complete) -> {
            require(OWNER.equals(request.opt("owner")) && DEVICE.equals(request.opt("device")),
                    "Wake stop requests must stay in the original trusted workspace.");
            if (GrantsPage.LIST_WAKES.equals(method)) {
                require(request.length() == 4, "Wake read must specify only the exact trusted grant scope.");
                reads.add(new Call(request, complete));
            } else if (GrantsPage.STOP_WAKE.equals(method)) {
                require(request.length() == 6, "Wake stop must additionally bind the reviewed name and revision.");
                stops.add(new Call(request, complete));
            } else {
                throw new AssertionError("Unexpected wake stop fixture method: " + method);
            }
        };
        JSONObject originalWakes = snapshot(wake("", DEFAULT, 3), wake(NAME, ORIGINAL, 7));
        JSONObject replacedWakes = snapshot(wake("", DEFAULT, 3), wake(NAME, REPLACEMENT, 9));
        JSONObject defaultOnly = snapshot(wake("", DEFAULT, 13));

        try {
            onMain(test, () -> grants.set(GrantsPage.open(activity, original, rpc, current::get, ignored -> {
                throw new AssertionError("Wake stop does not approve agents.");
            })));
            View other = grantRow(test, listTitle, row, 0);
            onMain(test, () -> click(other, "open the first same-name grant"));
            answerRead(test, reads, 1, OTHER_GRANT, OTHER_CLIENT, fields("grantId", OTHER_GRANT,
                    "clientId", OTHER_CLIENT, "wakes", new JSONArray()));
            close(test, LABEL);

            View selected = grantRow(test, listTitle, row, 1);
            onMain(test, () -> click(selected, "open the selected same-name grant"));
            answerRead(test, reads, 2, GRANT, CLIENT, originalWakes);
            pressAction(test, LABEL, namedWake);
            answerRead(test, reads, 3, GRANT, CLIENT, originalWakes);

            pressAction(test, namedWake, stop);
            await(test, () -> has(window(confirmNamed), namedExplanation),
                    "a confirmation naming the selected robot and that its messages keep waiting");
            View cancel = button(test, confirmNamed, android.R.id.button2);
            onMain(test, () -> click(cancel, "cancel stop"));
            await(test, () -> window(confirmNamed) == null && action(window(namedWake), stop) != null,
                    "return to the still configured wake");
            onMain(test, () -> require(stops.isEmpty() && reads.size() == 3, "Cancel must never stop or re-read."));

            pressAction(test, namedWake, stop);
            View confirm = button(test, confirmNamed, android.R.id.button1);
            onMain(test, () -> {
                click(confirm, "confirm stop");
                confirm.performClick();
            });
            Call first = awaitCall(test, stops, 1);
            onMain(test, () -> {
                exactStop(first, NAME, ORIGINAL);
                require(stops.size() == 1, "Repeated taps must leave exactly one stop in flight.");
                // The wrong agent reports no wake. This cannot be taken as evidence that our stop succeeded.
                first.complete(fields("grantId", OTHER_GRANT, "clientId", OTHER_CLIENT, "wakes", new JSONArray()));
            });
            Call recovery = awaitCall(test, reads, 4);
            onMain(test, () -> {
                exact(recovery, GRANT, CLIENT);
                recovery.fail();
            });
            await(test, () -> has(window(namedWake), unsure) && action(window(namedWake), checkStatus) != null,
                    "a recoverable unknown result without inferring success from the wrong grant");
            onMain(test, () -> require(action(window(namedWake), stop) == null && stops.size() == 1,
                    "An unknown result must wait for readback and never retry the destructive action."));
            pressAction(test, namedWake, checkStatus);
            answerRead(test, reads, 5, GRANT, CLIENT, replacedWakes);
            await(test, () -> has(window(namedWake), "9") && action(window(namedWake), stop) != null,
                    "the replaced wake is shown instead of reusing the old configuration");

            pressAction(test, namedWake, stop);
            View confirmReplacement = button(test, confirmNamed, android.R.id.button1);
            onMain(test, () -> click(confirmReplacement, "review and stop the now-current configuration"));
            Call second = awaitCall(test, stops, 2);
            onMain(test, () -> {
                exactStop(second, NAME, REPLACEMENT);
                second.complete(defaultOnly);
            });
            await(test, () -> window(namedWake) == null && action(window(LABEL), defaultWake) != null
                            && action(window(LABEL), namedWake) == null,
                    "confirmed removal of only the named wake, leaving the default wake");

            pressAction(test, LABEL, defaultWake);
            answerRead(test, reads, 6, GRANT, CLIENT, defaultOnly);
            await(test, () -> has(window(defaultWake), "13") && action(window(defaultWake), stop) != null,
                    "remaining default wake retains its waiting messages");
            pressAction(test, defaultWake, stop);
            View staleConfirmation = button(test, confirmDefault, android.R.id.button1);
            onMain(test, () -> {
                current.set(world(expiry, false));
                grants.get().update();
                staleConfirmation.performClick();
            });
            await(test, () -> window(confirmDefault) == null && window(defaultWake) == null
                            && window(LABEL) != null && !has(window(LABEL), section),
                    "grant revocation closes the old confirmation and removes its detail");
            onMain(test, () -> require(stops.size() == 2, "A revoked grant cannot submit its stale confirmation."));
            close(test, LABEL);

            onMain(test, () -> current.set(original));
            View refreshed = grantRow(test, listTitle, row, 1);
            onMain(test, () -> click(refreshed, "open selected grant again"));
            answerRead(test, reads, 7, GRANT, CLIENT, defaultOnly);
            pressAction(test, LABEL, defaultWake);
            answerRead(test, reads, 8, GRANT, CLIENT, defaultOnly);
            pressAction(test, defaultWake, stop);
            View confirmOwn = button(test, confirmDefault, android.R.id.button1);
            onMain(test, () -> click(confirmOwn, "stop the default wake"));
            Call own = awaitCall(test, stops, 3);
            onMain(test, () -> {
                exactStop(own, "", DEFAULT);
                own.complete(snapshot());
            });
            await(test, () -> window(defaultWake) == null && window(LABEL) != null && !has(window(LABEL), section),
                    "the successful readback hides the now-empty section");
        } finally {
            if (grants.get() != null) onMain(test, grants.get()::dismiss);
        }
    }

    private static JSONObject world(String expiry, boolean available) {
        JSONArray clients = new JSONArray().put(grant(OTHER_GRANT, OTHER_CLIENT, expiry));
        if (available) clients.put(grant(GRANT, CLIENT, expiry));
        return fields("status", fields("ownerId", OWNER, "deviceKeyId", DEVICE, "initialized", true,
                        "relayConnected", true, "relayUrl", "https://relay.example.test"), "clients", clients);
    }

    private static JSONObject grant(String grant, String client, String expiry) {
        return fields("grantId", grant, "clientId", client, "label", LABEL, "expiresAt", expiry, "grantVersion", "1");
    }

    private static JSONObject wake(String name, String revision, int waiting) {
        return fields("name", name, "state", "on", "lastStatus", 204,
                "waiting", waiting, "recent", new JSONArray(), "revision", revision);
    }

    private static JSONObject snapshot(JSONObject... wakes) {
        JSONArray rows = new JSONArray();
        for (JSONObject wake : wakes) rows.put(wake);
        return fields("grantId", GRANT, "clientId", CLIENT, "wakes", rows);
    }

    private static void exact(Call call, String grant, String client) {
        require(grant.equals(call.request().opt("grantId")) && client.equals(call.request().opt("clientId")),
                "A same-label neighbor cannot substitute for the selected grant and client.");
    }

    private static void exactStop(Call call, String name, String revision) {
        exact(call, GRANT, CLIENT);
        require(name.equals(call.request().opt("name")) && revision.equals(call.request().opt("revision")),
                "Stop must use the reviewed wake name and configuration revision.");
    }

    private static Call awaitCall(Instrumentation test, List<Call> calls, int ordinal) {
        return await(test, () -> calls.size() >= ordinal ? calls.get(ordinal - 1) : null, "scoped request " + ordinal);
    }

    private static void answerRead(Instrumentation test, List<Call> reads, int ordinal, String grant,
                                   String client, JSONObject response) {
        Call call = awaitCall(test, reads, ordinal);
        onMain(test, () -> {
            exact(call, grant, client);
            call.complete(response);
        });
    }

    private static void pressAction(Instrumentation test, String title, String label) {
        View item = await(test, () -> action(window(title), label), label + " in " + title);
        onMain(test, () -> click(item, label));
    }

    private static View button(Instrumentation test, String title, int id) {
        return await(test, () -> {
            View dialog = window(title);
            return dialog == null ? null : dialog.findViewById(id);
        }, "button in " + title);
    }

    private static void close(Instrumentation test, String title) {
        View close = button(test, title, android.R.id.button1);
        onMain(test, () -> click(close, "close " + title));
        await(test, () -> window(title) == null, "dismissal of " + title);
    }

    private static View grantRow(Instrumentation test, String title, String label, int ordinal) {
        return await(test, () -> {
            int[] matches = {0};
            return find(window(title), v -> v.isClickable() && v.isEnabled() && v instanceof TextView words
                    && label.contentEquals(words.getText()) && matches[0]++ == ordinal);
        }, "same-name grant row " + ordinal);
    }

    private static boolean has(View root, String label) {
        return find(root, v -> v instanceof TextView words && label.contentEquals(words.getText())) != null;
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
}
