package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.content.Context;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.AdapterView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.json.JSONObject;

import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Exercises the real message actions and confirmation without touching a paired workspace. */
final class SessionForkFromMessageTests {
    static void check(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        JSONObject session = new JSONObject("""
                {"machineId":"m_fixture","sessionId":"s_source","createdBy":"owner","status":"SESSION_STATUS_IDLE",
                  "runtimeMode":"RUNTIME_MODE_SUPERVISED","effectiveRuntimeMode":"RUNTIME_MODE_SUPERVISED",
                  "actor":{"kind":"ACTOR_KIND_OWNER"},"modelSelection":{"instanceId":"scripted"},
                  "workspaceStrategy":{"mode":"WORKSPACE_WORKTREE"}}
                """);
        String draft = " 保留原始文本。\nUnsent prompt  ";
        JSONObject item = new JSONObject(Map.of("machineId", "m_fixture", "sessionId", "s_source",
                "itemId", "i_fixture", "runId", "r_fixture", "seq", "12", "kind", "TURN_ITEM_KIND_USER_MESSAGE",
                "status", "completed", "actor", new JSONObject(Map.of("kind", "ACTOR_KIND_OWNER")), "text", draft));
        JSONObject fork = new JSONObject("""
                {"machineId":"m_fixture","sessionId":"s_fork","status":"SESSION_STATUS_IDLE",
                  "runtimeMode":"RUNTIME_MODE_SUPERVISED","effectiveRuntimeMode":"RUNTIME_MODE_SUPERVISED",
                  "workspaceStrategy":{"mode":"WORKSPACE_WORKTREE"},
                  "lineage":{"relationship":"fork","parentSessionId":"s_source","forkedFromRunOrdinal":1}}
                """);
        JSONObject receipt = new JSONObject(Map.of("session", fork, "draftText", draft,
                "sourceItemId", "i_fixture", "beforeRunOrdinal", 2));
        JSONObject badReceipt = new JSONObject(Map.of("session", fork, "draftText", draft,
                "sourceItemId", "another item", "beforeRunOrdinal", 2));
        AtomicReference<JSONObject> status = new AtomicReference<>(workspace("d_fixture"));
        AtomicReference<SessionForkFromMessage.Result> pending = new AtomicReference<>();
        List<JSONObject> requests = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        List<String> opened = new ArrayList<>();
        SessionForkFromMessage controller = new SessionForkFromMessage(activity, ui, status::get,
                (owner, device, request, result) -> {
                    require("o_fixture".equals(owner) && "d_fixture".equals(device), "exact workspace and device");
                    requests.add(request);
                    pending.set(result);
                }, new SessionForkFromMessage.Listener() {
                    @Override public void forked(String owner, String device, String source, JSONObject dest, String copiedDraft) {
                        require("s_source".equals(source) && "s_fork".equals(dest.optString("sessionId")), "confirmed lineage");
                        opened.add(copiedDraft);
                    }
                    @Override public void failed(String message) { errors.add(message); }
                });
        TranscriptViews transcript = new TranscriptViews(ui);
        transcript.setForkFromMessage(message -> SessionForkFromMessage.eligible(session, message),
                message -> controller.show(session, message));
        AtomicReference<AlertDialog> host = new AtomicReference<>();
        String actions = ui.t("Message actions", "消息操作");
        String option = ui.t("Fork from here…", "从这里分叉…");
        String title = ui.t("Fork from here?", "从这里分叉？");
        String confirm = ui.t("Create fork", "创建分叉");
        String cancel = ui.t("Cancel", "取消");
        try {
            onMain(test, () -> host.set(new AlertDialog.Builder(activity).setView(transcript.item(item)).show()));
            open(test, host.get(), actions, option);
            confirmation(test, title, android.R.id.button2, cancel, button -> {
                require(requests.isEmpty(), "opening the confirmation does not create a fork");
                require(button.performClick() && requests.isEmpty(), "cancel creates nothing");
            });
            open(test, host.get(), actions, option);
            confirmation(test, title, android.R.id.button1, confirm, create -> {
                require(create.performClick(), "create the fork explicitly");
                require(!create.isEnabled(), "wait for the first receipt");
                create.performClick();
                require(requests.size() == 1, "double tap creates only one request");
                JSONObject sent = requests.get(0);
                require("m_fixture".equals(sent.optString("machineId")) && "s_source".equals(sent.optString("sessionId"))
                        && "i_fixture".equals(sent.optString("itemId")) && "r_fixture".equals(sent.optString("runId"))
                        && sent.optLong("itemSeq") == 12 && sent.length() == 6, "request only the exact source, with no draft dispatch");
                pending.get().complete(badReceipt, null);
                require(opened.isEmpty() && errors.size() == 1 && create.isEnabled(), "mismatched receipt cannot open or seed a draft");
                require(create.performClick() && requests.size() == 2, "explicit retry");
                require(sent.optString("commandId").equals(requests.get(1).optString("commandId")), "retry with the same command");
                pending.get().complete(receipt, null);
                require(opened.equals(List.of(draft)), "copy exact text once on confirmed receipt");
            });
            open(test, host.get(), actions, option);
            confirmation(test, title, android.R.id.button1, confirm, create -> {
                JSONObject oldProfile = status.getAndSet(workspace("d_replaced"));
                require(create.performClick() && requests.size() == 2, "confirmation cannot cross a trusted device change");
                status.set(oldProfile);
            });
            open(test, host.get(), actions, option);
            confirmation(test, title, android.R.id.button1, confirm, create -> {
                require(create.performClick() && requests.size() == 3, "explicit fork from current device");
                status.set(workspace("d_replaced"));
                pending.get().complete(receipt, null);
                require(opened.equals(List.of(draft)), "late receipt from a previous device cannot seed a draft");
                checkDraftCopy(activity, draft);
            });
        } finally {
            onMain(test, () -> {
                controller.dismiss();
                if (host.get() != null) host.get().dismiss();
            });
        }
    }

    private static void checkDraftCopy(Activity activity, String draft) {
        String key = "fork-draft-test-" + UUID.randomUUID();
        var preferences = activity.getSharedPreferences(key, Context.MODE_PRIVATE);
        try {
            CodingDrafts drafts = new CodingDrafts(preferences);
            drafts.put("owner", "source", "existing original");
            for (int i = 0; i < 49; i++) drafts.put("owner", "filler" + i, "existing filler");
            require(!drafts.seedForkDraft("owner", "fork", draft), "an automatic copy cannot evict an existing draft");
            drafts.put("owner", "filler48", "");
            require(drafts.seedForkDraft("owner", "fork", draft), "copy to an empty slot");
            require(!drafts.seedForkDraft("owner", "fork", "replacement"), "never replace an existing destination draft");
            CodingDrafts restored = new CodingDrafts(preferences);
            require("existing original".equals(restored.get("owner", "source")) && draft.equals(restored.get("owner", "fork")),
                    "original and unmodified new draft can be restored together");
        } finally {
            activity.deleteSharedPreferences(key);
        }
    }

    private static JSONObject workspace(String device) {
        return new JSONObject(Map.of("ownerId", "o_fixture", "deviceKeyId", device, "relayConnected", true));
    }

    private static void open(Instrumentation test, AlertDialog host, String actions, String option) {
        withControl(test, actions, () -> {
            View dialog = host.getWindow().getDecorView();
            return dialog.hasWindowFocus() ? find(dialog, view -> actions.contentEquals(
                    view.getContentDescription() == null ? "" : view.getContentDescription())) : null;
        }, button -> require(button.performClick(), "open message actions"));
        withControl(test, option, () -> focusedRoot(window -> find(window, view -> text(view, option))), row -> {
            View item = row;
            while (item.getParent() instanceof View parent) {
                if (parent instanceof AdapterView<?> list) {
                    int position = list.getPositionForView(item);
                    require(position != AdapterView.INVALID_POSITION && list.performItemClick(item, position,
                            list.getItemIdAtPosition(position)), "choose fork from the selected message");
                    return;
                }
                item = parent;
            }
            throw new AssertionError("fork choice did not belong to the actual popup");
        });
    }

    private static void confirmation(Instrumentation test, String title, int id, String label, Consumer<View> action) {
        withControl(test, title + " / " + label, () -> focusedRoot(window -> {
            if (find(window, view -> text(view, title)) == null) return null;
            View button = window.findViewById(id);
            return text(button, label) ? button : null;
        }), action);
    }

    private static View focusedRoot(Function<View, View> lookup) {
        for (View root : WindowInspector.getGlobalWindowViews()) {
            if (root.hasWindowFocus()) {
                View result = lookup.apply(root);
                if (result != null) return result;
            }
        }
        return null;
    }

    private static void withControl(Instrumentation test, String name, Supplier<View> lookup, Consumer<View> click) {
        // WindowManager can attach/layout the new window or hand off focus after the UI thread goes idle.
        long deadline = SystemClock.uptimeMillis() + 4_000;
        do {
            boolean[] ran = {false};
            onMain(test, () -> {
                View control = lookup.get();
                if (control == null || !control.isAttachedToWindow() || !control.isLaidOut()
                        || !control.isShown() || !control.isEnabled()) return;
                click.accept(control);
                ran[0] = true;
            });
            if (ran[0]) return;
            SystemClock.sleep(35);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Could not find mounted fork control “" + name + "”");
    }

    private static boolean text(View view, String expected) {
        return view instanceof TextView label && expected.contentEquals(label.getText());
    }

    private static View find(View view, Predicate<View> predicate) {
        if (!view.isShown()) return null;
        if (predicate.test(view)) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = find(group.getChildAt(i), predicate);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
