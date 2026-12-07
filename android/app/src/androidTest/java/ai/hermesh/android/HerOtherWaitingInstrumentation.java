package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

import static ai.hermesh.android.HerService.*;

final class HerOtherWaitingInstrumentation {
    private static final String OWNER = "owner", DEVICE = "phone", MACHINE = "computer", BOT = "assistant";
    private static final String MAIN = "current-main", OLD = "previous-main";
    private static final String MESSAGE = "Private older message content";
    private static final String EARLIER = "older-pending", LATER = "other-pending";

    static void verify(Instrumentation test, Activity activity) throws Exception {
        JSONObject older = row(EARLIER, MACHINE, BOT, OLD).put("error", "Private host error");
        JSONObject later = row(LATER, MACHINE, BOT, "a-named-chat");
        JSONArray records = new JSONArray().put(older).put(later)
                .put(row("main-alias", MACHINE, BOT, null))
                .put(row("exact-current", MACHINE, BOT, MAIN))
                .put(row("foreign-machine", "other-machine", BOT, OLD))
                .put(row("foreign-assistant", MACHINE, "other-bot", OLD))
                .put(row("unsettled", MACHINE, BOT, OLD).put("sending", true))
                .put(row("delivered", MACHINE, BOT, OLD).put("delivered", true))
                .put(row("failed", MACHINE, BOT, OLD).put("sendFailed", true))
                .put(row("host-copy", MACHINE, BOT, "route with spaces"));
        OtherWaitingScope scope = new OtherWaitingScope(OWNER, DEVICE, MACHINE, BOT, MAIN, 1, 1);
        OtherWaitingScope changedMain = new OtherWaitingScope(OWNER, DEVICE, MACHINE, BOT, "newer-main", 1, 1);
        OtherWaitingScope foreign = new OtherWaitingScope("different-owner", DEVICE, MACHINE, BOT, "newer-main", 2, 2);
        OtherWaitingState initial = HerService.projectOtherWaiting(scope, records);
        OtherWaitingState removed = HerService.projectOtherWaiting(scope, new JSONArray().put(later));
        require(initial.rows().size() == 2 && EARLIER.equals(initial.rows().get(0).offer().id())
                && LATER.equals(initial.rows().get(1).offer().id()), "Only exact pending rows for other conversations are kept in FIFO order");

        HermeshUi ui = new HermeshUi(activity);
        String name = ui.t("Other waiting messages", "其他待发消息");
        String first = ui.t("Discard Waiting message 1", "丢弃待发消息 1");
        String second = ui.t("Discard Waiting message 2", "丢弃待发消息 2");
        String discard = ui.t("Discard", "丢弃");
        String confirmation = ui.t("Discard this message?", "丢弃这条消息？");
        List<JSONObject> requests = new ArrayList<>();
        AtomicReference<AlertDialog> parent = new AtomicReference<>();
        AtomicReference<HerOtherWaiting> view = new AtomicReference<>();
        AtomicReference<SettingsResult> callback = new AtomicReference<>();
        try {
            test.runOnMainSync(() -> {
                HerOtherWaiting sheet = new HerOtherWaiting(activity, ui, (current, message, complete) -> {
                    require(scope.equals(current), "The original owner, device, helper and main conversation are still selected");
                    requests.add(HerService.waitingDiscardRequest(message));
                    callback.set(complete);
                    return true;
                }, () -> {});
                view.set(sheet);
                parent.set(new AlertDialog.Builder(activity).setTitle("Outbox recovery fixture")
                        .setView(sheet.entry()).setPositiveButton(android.R.string.ok, null).show());
                require(sheet.entry().getVisibility() == View.GONE, "No entry before a scoped durable read");
                sheet.update(initial);
                require(name.contentEquals(sheet.entry().getText()), "Expose the recovery entry only where other rows exist");
                click(sheet.entry());
                require(find(MESSAGE, false) == null && find("Private host error", false) == null
                        && find(OLD, false) == null && find(second, true) != null, "Show row metadata without text, errors or internal IDs");
                click(find(first, true));
                require(find(confirmation, false) != null && requests.isEmpty(), "Require a visible individual confirmation");
                click(find(activity.getString(android.R.string.cancel), false));
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(requests.isEmpty() && find(second, true) != null, "Cancel preserves both rows.");
                click(find(first, true));
                View stale = find(discard, false);
                view.get().update(HerService.projectOtherWaiting(changedMain, records));
                click(stale);
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(requests.isEmpty() && find(confirmation, false) == null,
                        "A previously opened confirmation cannot follow a superseding main conversation.");
                view.get().update(initial);
                click(view.get().entry());
                click(find(first, true));
                click(find(discard, false));
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                JSONObject request = requests.size() == 1 ? requests.get(0) : new JSONObject();
                require(request.length() == 6 && OWNER.equals(request.opt("owner")) && DEVICE.equals(request.opt("device"))
                        && MACHINE.equals(request.opt("machine")) && BOT.equals(request.opt("bot"))
                        && OLD.equals(request.opt("conversation")) && EARLIER.equals(request.opt("id")),
                        "Submit only the selected ID and its original native conversation, never the current main");
                require(find(first, true) != null && find(second, true) != null, "Confirming does not optimistically remove either row.");
                callback.get().complete(null, "aborted");
                require(find(first, true) != null && find(second, true) != null,
                        "A busy rejection preserves rows until a new authoritative read.");
                click(find(first, true));
                click(find(discard, false));
            });
            test.waitForIdleSync();
            JSONObject receipt = new JSONObject().put("id", EARLIER).put("discarded", true);
            test.runOnMainSync(() -> {
                require(requests.size() == 2 && requests.get(1).toString().equals(requests.get(0).toString()),
                        "Only a new confirmation can retry the exact same action.");
                view.get().update(removed);
                callback.get().complete(receipt, null);
                require(find(first, true) != null && find(second, true) == null, "Authoritative removal preserves the other message.");
                click(find(first, true));
                View stale = find(discard, false);
                view.get().update(HerService.projectOtherWaiting(foreign, records));
                click(stale);
            });
            test.waitForIdleSync();
            require(requests.size() == 2, "Changing workspace invalidates all previous confirmation actions.");
        } finally {
            test.runOnMainSync(() -> {
                if (view.get() != null) view.get().update(null);
                if (parent.get() != null) parent.get().dismiss();
            });
        }
    }

    private static JSONObject row(String id, String machine, String bot, String conversation) throws Exception {
        JSONObject row = new JSONObject().put("id", id).put("machineId", machine).put("botId", bot)
                .put("createdAt", "2026-12-04T09:30:00Z").put("text", MESSAGE).put("localPaths", new JSONArray().put("/secret"));
        if (conversation != null) row.put("conversation", conversation);
        return row;
    }

    private static View find(String label, boolean description) {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int i = windows.size() - 1; i >= 0; i--) {
            View result = find(windows.get(i), label, description);
            if (result != null) return result;
        }
        return null;
    }

    private static View find(View view, String label, boolean description) {
        CharSequence value = description ? view.getContentDescription() : view instanceof TextView t ? t.getText() : null;
        if (value != null && label.contentEquals(value)) return view;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View result = find(group.getChildAt(i), label, description);
            if (result != null) return result;
        }
        return null;
    }

    private static void click(View view) { require(view != null && view.performClick(), "Expected a clickable action"); }
    private static void require(boolean pass, String message) { if (!pass) throw new AssertionError(message); }
}
