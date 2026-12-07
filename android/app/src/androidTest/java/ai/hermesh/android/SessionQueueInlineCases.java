package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.AdapterView;
import android.widget.EditText;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

final class SessionQueueInlineCases {
    private static final SessionQueueInline.Scope SCOPE =
            new SessionQueueInline.Scope("fixture-owner", "fixture-device", "fixture-machine", "fixture-session");
    private static final String LOCAL = "offline_local", HOST = "host-queued", ORIGINAL = "first-visible-turn";

    static void verify(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        AtomicBoolean current = new AtomicBoolean(true), live = new AtomicBoolean(false);
        AtomicInteger reads = new AtomicInteger(), writes = new AtomicInteger();
        AtomicReference<JSONObject> projection = new AtomicReference<>();
        AtomicReference<JSONObject> footer = new AtomicReference<>();
        JSONObject attachment = new JSONObject().put("blobSha256", "fixture-hash").put("name", "fixture-note.txt");
        JSONObject original = run(ORIGINAL, "Original already in transcript", 10),
                local = run(LOCAL, "Local waiting queue text", 30).put("attachments", new JSONArray().put(attachment)),
                host = run(HOST, "Machine waiting queue text", 20);
        JSONObject session = new JSONObject().put("machineId", SCOPE.machine()).put("sessionId", SCOPE.session())
                .put("status", "SESSION_STATUS_RUNNING").put("queueHeld", true);
        JSONArray items = new JSONArray().put(new JSONObject().put("kind", "TURN_ITEM_KIND_USER_MESSAGE").put("runId", ORIGINAL));
        projection.set(new JSONObject().put("session", session).put("items", items)
                .put("runs", new JSONArray().put(original).put(local).put(host)));
        footer.set(new JSONObject().put("session", session).put("items", items)
                .put("queuedRuns", projection.get().getJSONArray("runs")));
        verifyRunStream();

        SessionQueue queue = new SessionQueue(activity, ui, (operation, error) -> { }, () -> { },
                (method, envelope, timeout) -> {
                    require(SCOPE.owner().equals(envelope.opt("ownerId")) && SCOPE.device().equals(envelope.opt("deviceKeyId")),
                            "inline request must bind the original owner/device");
                    JSONObject request = envelope.getJSONObject("request");
                    require(SCOPE.matches(request), "inline RPC must bind the original machine/session");
                    if ("GetSessionQueueInlineScoped".equals(method)) {
                        reads.incrementAndGet();
                        return new JSONObject().put("projection", projection.get()).put("fromCache", !live.get());
                    }
                    require("ManageQueueInlineScoped".equals(method) && LOCAL.equals(request.opt("runId"))
                                    && !request.optString("commandId").isEmpty(),
                            "inline mutation must only target the explicitly selected queued row");
                    int step = writes.incrementAndGet();
                    if (step == 1) {
                        require("QUEUE_OPERATION_EDIT".equals(request.opt("operation")) &&
                                        "Explicitly edited".equals(request.opt("text")) &&
                                        "fixture-hash".equals(request.getJSONArray("attachments").getJSONObject(0).opt("blobSha256")),
                                "edit must preserve the same attachment and change only the selected prompt");
                        JSONObject edited = run(LOCAL, "Explicitly edited", 30).put("attachments", new JSONArray().put(attachment));
                        projection.set(new JSONObject().put("session", session).put("items", items).put("runs", new JSONArray().put(host).put(edited)));
                    } else {
                        require(step == 2 && "QUEUE_OPERATION_CANCEL".equals(request.opt("operation")),
                                "withdraw must be explicit, exact and one time");
                        projection.set(new JSONObject().put("session", session).put("items", items).put("runs", new JSONArray().put(host)));
                    }
                    return new JSONObject().put("session", session).put("queuedRuns", projection.get().getJSONArray("runs"));
                });
        SessionQueueInline inline = new SessionQueueInline(ui, queue);
        queue.setInlineChangeListener((scope, receipt) -> {
            require(scope.equals(SCOPE), "mutation acknowledgment lost its scope");
            try {
                footer.set(new JSONObject().put("session", receipt.getJSONObject("session")).put("items", items)
                        .put("queuedRuns", receipt.getJSONArray("queuedRuns")));
                inline.update(SCOPE, footer.get(), live.get(), current::get, live::get);
            } catch (Exception malformed) {
                throw new AssertionError(malformed);
            }
        });
        String actions = ui.t("Message actions", "消息操作"),
                edit = ui.t("Edit", "编辑"), withdraw = ui.t("Withdraw", "撤回");
        try {
            onMain(test, () -> {
                inline.update(SCOPE, footer.get(), false, current::get, live::get);
                require(reads.get() == 0, "rendering the transcript must not fetch a queue");
                require(text(inline.view(), ui.t("Last synced queue", "上次同步的队列")) != null &&
                                text(inline.view(), ui.t("Queue paused", "队列已暂停")) != null &&
                                text(inline.view(), ui.t("Waiting on this device", "暂存于此设备")) != null,
                        "cached host state and genuinely local queue must be labelled separately");
                require(text(inline.view(), original.optString("prompt")) == null &&
                                text(inline.view(), local.optString("prompt")) != null &&
                                text(inline.view(), host.optString("prompt")) != null,
                        "the first transcript bubble must not also become queued");
                click(text(inline.view(), actions));
            });
            waitFor(test, edit);
            onMain(test, () -> {
                require(writes.get() == 0, "opening exact queued item must be read-only");
                click(windowText(edit));
            });
            waitFor(test, ui.t("Edit queued message", "编辑排队消息"));
            onMain(test, () -> {
                EditText field = (EditText) window(view -> view instanceof EditText);
                require(field != null && "Local waiting queue text".contentEquals(field.getText()), "editor must open the exact local row");
                field.setText("Explicitly edited");
                click(window(view -> view.getId() == android.R.id.button1 && view instanceof TextView label
                        && ui.t("Save", "保存").contentEquals(label.getText())));
            });
            waitForWrites(test, writes, 1);
            waitFor(test, "Explicitly edited");
            onMain(test, () -> {
                queue.dismissInline();
                click(text(inline.view(), actions));
            });
            waitFor(test, withdraw);
            onMain(test, () -> click(windowText(withdraw)));
            waitFor(test, ui.t("Withdraw this queued message?", "撤回这条排队消息？"));
            onMain(test, () -> {
                require(writes.get() == 1, "withdraw must wait for confirmation");
                click(window(view -> view.getId() == android.R.id.button1 && view instanceof TextView label
                        && withdraw.contentEquals(label.getText())));
            });
            waitForWrites(test, writes, 2);
            onMain(test, () -> {
                queue.dismissInline();
                live.set(true);
                inline.update(SCOPE, footer.get(), true, current::get, live::get);
                View captured = text(inline.view(), actions);
                require(captured != null, "live host queued row lost its action");
                current.set(false);
                int lastReads = reads.get();
                captured.performClick();
                require(reads.get() == lastReads && writes.get() == 2, "stale workspace must be a no-op");
            });
        } finally {
            onMain(test, queue::close);
        }
    }

    private static void verifyRunStream() throws Exception {
        HermeshClient.Conversation conversation = new HermeshClient.Conversation(SCOPE.session(), SCOPE.machine(), 1);
        JSONObject waiting = new JSONObject().put("machineId", SCOPE.machine()).put("sessionId", SCOPE.session())
                .put("queuedRunCount", 1).put("progress", new JSONObject().put("lastEventSeq", "7"));
        JSONObject live = new JSONObject(waiting.toString()).put("queuedRunCount", 0)
                .put("progress", new JSONObject().put("lastEventSeq", "10"));
        JSONObject queued = run(HOST, "Before it began", 10);
        conversation.resetTail(new JSONObject().put("session", waiting).put("runs", new JSONArray().put(queued)), false);
        require(conversation.snapshot().getJSONArray("queuedRuns").length() == 1, "tail refresh discarded the queued run");
        conversation.apply(new JSONObject().put("session", live).put("sessionId", SCOPE.session()).put("seq", "10")
                .put("run", run(HOST, "Now started", 10).put("status", "RUN_STATUS_RUNNING")));
        require(conversation.snapshot().getJSONArray("queuedRuns").length() == 0 && !conversation.acceptsQueueSend(waiting),
                "late send receipt must not resurrect a streamed started run");
        conversation.apply(new JSONObject().put("sessionId", "another-session").put("seq", "90")
                .put("run", queued));
        require(conversation.acceptsQueueSend(live), "another session's frame cannot alter queue ordering");
    }

    private static JSONObject run(String id, String prompt, double order) throws Exception {
        return new JSONObject().put("sessionId", SCOPE.session()).put("runId", id)
                .put("status", "RUN_STATUS_QUEUED").put("prompt", prompt).put("queueOrder", order);
    }

    private static void waitForWrites(Instrumentation test, AtomicInteger writes, int expected) {
        for (int i = 0; i < 70 && writes.get() < expected; i++) SystemClock.sleep(40);
        onMain(test, () -> require(writes.get() == expected, "expected queue mutation " + expected));
    }

    private static void waitFor(Instrumentation test, String label) {
        AtomicBoolean found = new AtomicBoolean();
        for (int i = 0; i < 70 && !found.get(); i++) {
            onMain(test, () -> found.set(windowText(label) != null));
            if (!found.get()) SystemClock.sleep(40);
        }
        require(found.get(), "missing queued message control: " + label);
    }

    private static View windowText(String label) {
        return window(view -> view instanceof TextView text && label.contentEquals(text.getText()));
    }

    private static View text(View parent, String label) {
        return find(parent, view -> view instanceof TextView text && label.contentEquals(text.getText()), false);
    }

    private static View window(Predicate<View> match) {
        var windows = WindowInspector.getGlobalWindowViews();
        for (int index = windows.size() - 1; index >= 0; index--) {
            View found = find(windows.get(index), match, true);
            if (found != null) return found;
        }
        return null;
    }

    private static View find(View view, Predicate<View> match, boolean shown) {
        if (shown && !view.isShown()) return null;
        if (match.test(view)) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = find(group.getChildAt(i), match, shown);
                if (child != null) return child;
            }
        }
        return null;
    }

    private static void onMain(Instrumentation test, Runnable work) {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        test.runOnMainSync(() -> {
            try { work.run(); } catch (Throwable error) { failure.set(error); }
        });
        if (failure.get() != null) throw new AssertionError(failure.get());
    }

    private static void click(View view) {
        require(view != null, "queue control missing");
        View item = view;
        while (item.getParent() instanceof View parent) {
            if (parent instanceof AdapterView<?> list) {
                int position = list.getPositionForView(item);
                require(position != AdapterView.INVALID_POSITION
                                && list.performItemClick(item, position, list.getItemIdAtPosition(position)),
                        "queue menu option did not click");
                return;
            }
            item = parent;
        }
        while (!view.isClickable() && view.getParent() instanceof View parent) view = parent;
        require(view.isEnabled() && view.performClick(), "queue control did not click");
    }

    private static void require(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
}
