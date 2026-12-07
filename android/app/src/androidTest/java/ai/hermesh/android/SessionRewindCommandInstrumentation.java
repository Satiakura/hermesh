package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static ai.hermesh.android.HerModelKeyInstrumentation.await;
import static ai.hermesh.android.HerModelKeyInstrumentation.require;
import static ai.hermesh.android.HermeshUi.MATCH;
import static ai.hermesh.android.HermeshUi.WRAP;
import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Uses the same local composer action and existing guarded review with a synthetic selected session. */
final class SessionRewindCommandInstrumentation {
    private static final String SESSION = "s_fixture";
    private static final String DRAFT = " /rewind \n";
    private static final String RUNNING = "RUN_STATUS_RUNNING", COMPLETED = "RUN_STATUS_COMPLETED";

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        SessionMessageRewind.Scope scope = new SessionMessageRewind.Scope("o_fixture", "d_fixture", "m_fixture", SESSION);
        SessionMessageRewind.Scope switched = new SessionMessageRewind.Scope("o_fixture", "d_other", "m_fixture", SESSION);
        JSONObject session = fields("sessionId", SESSION, "machineId", "m_fixture", "createdBy", "owner",
                "status", "SESSION_STATUS_IDLE", "runtimeMode", "RUNTIME_MODE_SUPERVISED",
                "effectiveRuntimeMode", "RUNTIME_MODE_SUPERVISED", "actor", fields("kind", "ACTOR_KIND_OWNER"),
                "modelSelection", fields("instanceId", "scripted"),
                "progress", fields("turnCount", 6, "lastEventSeq", "25"));
        JSONArray items = new JSONArray().put(item(SESSION, "i_old", "r_old", "First prompt", "completed"))
                .put(item(SESSION, "i_recent", "r_recent", "Recent prompt", "completed"))
                .put(item(SESSION, "i_steer", "r_recent", "Steered follow-up", "steered"))
                .put(item("s_other", "i_foreign", "r_foreign", "Foreign prompt", "completed"))
                .put(item(SESSION, "i_running", "r_running", "Unverified running prompt", "completed"))
                .put(item(SESSION, "i_unknown", "r_missing", "Missing run metadata", "completed"))
                .put(item(SESSION, "i_ambiguous1", "r_ambiguous", "One apparent root", "completed"))
                .put(item(SESSION, "i_ambiguous2", "r_ambiguous", "Another apparent root", "completed"));
        JSONArray runs = new JSONArray().put(run("r_old", 1, COMPLETED)).put(run("r_recent", 2, COMPLETED))
                .put(run("r_foreign", 3, COMPLETED)).put(run("r_running", 4, RUNNING))
                .put(run("r_ambiguous", 5, COMPLETED));
        JSONObject projection = fields("session", session, "items", items, "checklistRuns", runs, "liveProgress", true);
        AtomicReference<SessionRewindCommand.State> state =
                new AtomicReference<>(new SessionRewindCommand.State(scope, projection, true));
        AtomicReference<EditText> input = new AtomicReference<>();
        AtomicReference<TextView> send = new AtomicReference<>();
        AtomicReference<AlertDialog> host = new AtomicReference<>();
        AtomicReference<JSONArray> quotes = new AtomicReference<>(new JSONArray());
        List<String> notices = new ArrayList<>(), dispatched = new ArrayList<>(), calls = new ArrayList<>();
        List<JSONObject> targets = new ArrayList<>();
        SessionMessageRewind rewind = new SessionMessageRewind(activity, ui,
                () -> state.get() == null ? null : state.get().scope(), () -> input.get().length() == 0,
                (method, envelope, result) -> {
                    calls.add(method);
                    targets.add(envelope.optJSONObject("request"));
                }, applied -> { throw new AssertionError("A review must not mutate the session"); });
        SessionRewindCommand command = new SessionRewindCommand(activity, ui, state::get, rewind::show, notices::add);
        try {
            onMain(test, () -> {
                var form = ui.column();
                input.set(ui.input(ui.t("Message this session…", "发送消息到此会话…"), true));
                send.set(ui.action(ui.t("Send", "发送"), true, () -> {
                    if (!command.handle(input.get(), false, quotes.get())) dispatched.add(input.get().getText().toString());
                }));
                ui.add(form, input.get(), MATCH, WRAP);
                ui.add(form, send.get(), MATCH, WRAP);
                host.set(new AlertDialog.Builder(activity).setView(form).show());
                input.get().setText(DRAFT);
                send.get().performClick();
            });
            waitForPicker(test, true);
            onMain(test, () -> {
                ListView list = pickerList();
                require(list.getCount() == 2 && list.getCheckedItemPosition() == 0,
                        "Only the two authenticated root messages appear; the newest is selected");
                require(list.getItemAtPosition(0).toString().contains("Recent prompt")
                        && list.getItemAtPosition(1).toString().contains("First prompt"), "Newest turn is reviewed first");
                require(calls.isEmpty() && dispatched.isEmpty() && DRAFT.contentEquals(input.get().getText()),
                        "Opening the chooser never dispatches or clears the command");
                clickDialogButton(android.R.id.button2);
            });
            waitForPicker(test, false);
            onMain(test, () -> {
                require(DRAFT.contentEquals(input.get().getText()) && calls.isEmpty(), "Cancel preserves the command draft");
                send.get().performClick();
            });
            waitForPicker(test, true);
            onMain(test, () -> {
                ListView list = pickerList();
                require(list.performItemClick(list.getChildAt(1), 1, list.getItemIdAtPosition(1)),
                        "Selecting a real list row chooses an older turn");
                clickDialogButton(android.R.id.button1);
            });
            await(test, () -> rewind.window() != null, "the selected rewind review");
            onMain(test, () -> {
                require(input.get().length() == 0 && dispatched.isEmpty() && calls.equals(List.of(SessionMessageRewind.PREVIEW)),
                        "Choosing a current turn clears only the command and makes one read-only preview request");
                require("r_old".equals(targets.get(0).optString("runId"))
                        && "i_old".equals(targets.get(0).optString("itemId")) && SESSION.equals(targets.get(0).optString("sessionId")),
                        "Selecting an older turn sends its exact retained message for verification");
                require(!rewind.window().getButton(AlertDialog.BUTTON_POSITIVE).isEnabled(),
                        "The review cannot apply anything without a verified response");
                rewind.dismiss();
                input.get().setText(DRAFT);
                send.get().performClick();
            });
            waitForPicker(test, true);
            onMain(test, () -> {
                state.set(new SessionRewindCommand.State(switched, projection, true));
                clickDialogButton(android.R.id.button1);
            });
            waitForPicker(test, false);
            onMain(test, () -> {
                require(DRAFT.contentEquals(input.get().getText()) && calls.size() == 1 && dispatched.isEmpty(),
                        "A device-scope change cannot clear the composer or review the old choice");
                state.set(null);
                send.get().performClick();
                require(notices.size() == 1 && DRAFT.contentEquals(input.get().getText()) && dispatched.isEmpty(),
                        "Unavailable live history retains the command without sending");
                quotes.set(new JSONArray().put(fields("text", "This quote must travel with a literal message")));
                send.get().performClick();
                require(dispatched.equals(List.of(DRAFT)) && calls.size() == 1,
                        "A quote makes the exact spelling literal and leaves normal dispatch in charge");
                require(!SessionRewindCommand.matches(DRAFT, true, new JSONArray())
                        && !SessionRewindCommand.matches("/rewind please", false, new JSONArray()),
                        "Attachments and other text are never consumed as a command");
            });
        } finally {
            onMain(test, () -> {
                command.dismiss();
                rewind.dismiss();
                if (host.get() != null) host.get().dismiss();
            });
        }
    }

    private static JSONObject item(String session, String id, String run, String text, String status) {
        return fields("sessionId", session, "itemId", id, "runId", run, "seq", "4",
                "kind", "TURN_ITEM_KIND_USER_MESSAGE", "status", status, "actor", fields("kind", "ACTOR_KIND_OWNER"),
                "text", text);
    }

    private static JSONObject run(String id, long ordinal, String status) {
        return fields("runId", id, "ordinal", ordinal, "status", status, "authorKind", "ACTOR_KIND_OWNER");
    }

    private static void waitForPicker(Instrumentation test, boolean visible) {
        await(test, () -> (pickerList() != null) == visible, visible ? "rewind chooser" : "closed rewind chooser");
    }

    private static ListView pickerList() {
        return find(topWindow(), ListView.class, View.NO_ID);
    }

    private static void clickDialogButton(int id) {
        Button button = find(topWindow(), Button.class, id);
        require(button != null && button.performClick(), "The chooser action is reachable");
    }

    private static View topWindow() {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        return windows.isEmpty() ? null : windows.get(windows.size() - 1);
    }

    private static <T extends View> T find(View root, Class<T> type, int id) {
        if (root == null) return null;
        if (type.isInstance(root) && (id == View.NO_ID || root.getId() == id)) return type.cast(root);
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                T found = find(group.getChildAt(i), type, id);
                if (found != null) return found;
            }
        }
        return null;
    }
}
