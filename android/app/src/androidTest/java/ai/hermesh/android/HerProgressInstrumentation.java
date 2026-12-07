package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

final class HerProgressInstrumentation {
    private static final String MACHINE = "m_abcdefghijklmnopqrstuvwx";
    private static final String BOT = "bot-fixture";
    private static final String CONVERSATION = "s_her-fixture";
    private static final String FIRST = "agent-1", SECOND = "agent-2";
    private static final String FIRST_TITLE = "Review release notes", SECOND_TITLE = "Summarize local changes";

    private record Read(String machine, String bot, String session, String agent, String cursor,
                        HerService.SettingsResult result) {}

    static void verify(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        String progress = ui.t("Progress", "进度"), back = ui.t("Back", "返回"), done = ui.t("Done", "完成");
        String earlier = ui.t("Earlier steps", "更早步骤");
        String errorText = ui.t("Could not read earlier steps. Try again when Her is connected.",
                "无法读取更早步骤。请连接 Her 后重试。");
        JSONObject machine = new JSONObject().put("machineId", MACHINE).put("online", true);
        JSONObject bot = new JSONObject().put("id", BOT).put("name", "Her fixture");
        JSONObject initialReply = message("message:latest", "assistant", "Initial delegated answer.");
        JSONObject rawTool = new JSONObject().put("id", "tool:hidden").put("type", "tool").put("text", "Hidden tool payload.");
        JSONObject failingStep = new JSONObject().put("id", "task:failed").put("type", "task_end").put("outcome", "failed");
        JSONObject first = agent(FIRST, FIRST_TITLE, "completed", page(FIRST + "/i8", initialReply, rawTool))
                .put("tokens", 131).put("steps", 7).put("usage_partial", true).put("elapsed_ms", 45000);
        JSONObject second = agent(SECOND, SECOND_TITLE, "failed",
                page(SECOND + "/i3", message("message:second", "assistant", "Second agent only."), failingStep))
                .put("error", "The configured service declined this work.");
        JSONObject initial = snapshot(CONVERSATION, first, second);
        JSONObject newer = agent(SECOND, SECOND_TITLE, "running",
                page(SECOND + "/i3", message("message:second", "assistant", "Second agent only."),
                        message("message:new", "assistant", "A live update for the selected task.")))
                .put("tokens", 28).put("steps", 2).put("since_ms", System.currentTimeMillis() - 90_000);
        JSONObject updated = snapshot(CONVERSATION, first, newer);
        JSONObject replacement = snapshot("s_other-fixture", first, second);
        JSONObject wrongPage = page(SECOND + "/i3", message("message:wrong", "assistant", "Wrong agent page."));
        JSONObject validPage = page(FIRST + "/i4", message("message:earlier", "user", "Read the saved notes."), initialReply);
        JSONObject delayed = page("", message("message:delayed", "assistant", "Closed record must not get this."));

        AtomicReference<Read> pending = new AtomicReference<>();
        AtomicBoolean connected = new AtomicBoolean(true);
        HerService service = new HerService(ignored -> { });
        HerDeliveryPreview preview = new HerDeliveryPreview(activity, ui, service, () -> "");
        AtomicReference<HerWorkspacePanel> panel = new AtomicReference<>();
        try {
            onMain(test, () -> {
                HerWorkspacePanel sheet = new HerWorkspacePanel(activity, ui, service, machine, bot, initial,
                        (m, b, cue) -> { throw new AssertionError("Progress must not send a draft"); }, preview,
                        (m, b, s, a, c, result) -> require(pending.compareAndSet(null, new Read(m, b, s, a, c, result)),
                                "At most one history read for the selected record"),
                        (m, b, s) -> connected.get() && MACHINE.equals(m) && BOT.equals(b) && CONVERSATION.equals(s));
                panel.set(sheet);
                sheet.show();
            });
            onMain(test, () -> {
                click(progress);
                click(FIRST_TITLE);
                require(find("Initial delegated answer.") != null && find("Second agent only.") == null
                                && find("Hidden tool payload.") == null,
                        "The selected record displays only its own safe message rows");
                java.text.NumberFormat numbers = java.text.NumberFormat.getIntegerInstance();
                require(find(ui.t("Recorded tokens: ", "已记录词元：") + numbers.format(131)) != null
                                && find(ui.t("Recorded steps: ", "已记录步骤：") + numbers.format(7)) != null
                                && find(ui.t("Time spent: ", "用时：") + android.text.format.DateUtils.formatElapsedTime(45)) != null,
                        "The selected record shows scoped usage and labels a partial window.");
                require(find(earlier) instanceof TextView history && history.getLayoutParams() instanceof LinearLayout.LayoutParams placement
                                && placement.width == ViewGroup.LayoutParams.WRAP_CONTENT
                                && placement.gravity == Gravity.CENTER_HORIZONTAL
                                && find(ui.t("Done", "已完成")) instanceof TextView status
                                && status.getBackground() instanceof GradientDrawable,
                        "The record uses a centered compact history action and an inset state pill");
                click(earlier);
                take(pending, FIRST, FIRST + "/i8").result.complete(wrongPage, null);
                require(find(errorText) != null && find("Wrong agent page.") == null && find(earlier) != null,
                        "Reject a mismatched cursor and keep a manual retry");
                click(earlier);
                take(pending, FIRST, FIRST + "/i8").result.complete(validPage, null);
                require(find("Read the saved notes.") != null && count("Initial delegated answer.") == 1,
                        "Earlier steps prepend and do not duplicate overlapping messages");
                require(find("Read the saved notes.") instanceof TextView instruction
                                && instruction.isTextSelectable() && instruction.getBackground() instanceof GradientDrawable
                                && find("Initial delegated answer.") instanceof TextView reply
                                && reply.isTextSelectable() && reply.getBackground() == null,
                        "Her's selectable instructions use a bubble while the selectable reply stays in the text column");
                click(earlier);
                take(pending, FIRST, FIRST + "/i4").result.complete(null, "scope_changed");
                require(find("Read the saved notes.") == null && find(earlier) != null,
                        "A reconnect abandons its old page cursor");
                click(earlier);
                take(pending, FIRST, FIRST + "/i8").result.complete(validPage, null);
                click(earlier);
                Read stale = take(pending, FIRST, FIRST + "/i4");
                click(back);
                click(SECOND_TITLE);
                stale.result.complete(delayed, null);
                require(find("Closed record must not get this.") == null && find("Read the saved notes.") == null
                                && find("Second agent only.") != null && find("The configured service declined this work.") != null
                                && find(ui.t("This step failed.", "此步骤失败。")) != null,
                        "A delayed page for a closed record never enters a different agent's record");
                connected.set(false);
                panel.get().update(machine, bot, updated);
                require(find("A live update for the selected task.") != null && find("Initial delegated answer.") == null
                                && find(earlier) == null && find(ui.t("Tokens: ", "词元：") + numbers.format(28)) != null
                                && find(ui.t("Steps: ", "步骤：") + numbers.format(2)) != null,
                        "Live state refreshes the selected task's usage and offline history is unavailable");
                panel.get().update(machine, bot, replacement);
                require(find(SECOND_TITLE) != null && find("Second agent only.") == null && find(earlier) == null,
                        "Changing the parent conversation exits the selected record");
                click(done);
            });
        } finally {
            onMain(test, () -> {
                if (panel.get() != null) panel.get().dismiss();
                preview.close();
                service.close();
            });
        }
    }

    private static JSONObject snapshot(String session, JSONObject... agents) throws Exception {
        JSONArray rows = new JSONArray();
        for (JSONObject agent : agents) rows.put(agent);
        return new JSONObject().put("session", new JSONObject().put("session_id", session)).put("agents", rows);
    }

    private static JSONObject agent(String id, String title, String status, JSONObject transcript) throws Exception {
        return new JSONObject().put("agent_id", id).put("description", title).put("status", status).put("transcript", transcript);
    }

    private static JSONObject message(String id, String role, String text) throws Exception {
        return new JSONObject().put("id", id).put("type", "message").put("role", role).put("text", text);
    }

    private static JSONObject page(String before, JSONObject... items) throws Exception {
        JSONArray rows = new JSONArray();
        for (JSONObject item : items) rows.put(item);
        return new JSONObject().put("items", rows).put("before", before);
    }

    private static Read take(AtomicReference<Read> pending, String agent, String cursor) {
        Read read = pending.getAndSet(null);
        require(read != null && MACHINE.equals(read.machine) && BOT.equals(read.bot) && CONVERSATION.equals(read.session)
                        && agent.equals(read.agent) && cursor.equals(read.cursor), "History read must use the selected scope and exact cursor");
        return read;
    }

    private static View find(String text) {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int i = windows.size() - 1; i >= 0; i--) {
            View found = find(windows.get(i), text);
            if (found != null) return found;
        }
        return null;
    }

    private static View find(View view, String text) {
        if (view instanceof TextView value && text.contentEquals(value.getText())) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = find(group.getChildAt(i), text);
                if (child != null) return child;
            }
        }
        return null;
    }

    private static int count(String text) {
        int found = 0;
        for (View root : WindowInspector.getGlobalWindowViews()) found += count(root, text);
        return found;
    }

    private static int count(View view, String text) {
        if (view instanceof TextView value && text.contentEquals(value.getText())) return 1;
        int found = 0;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) found += count(group.getChildAt(i), text);
        }
        return found;
    }

    private static void click(String text) {
        View found = find(text);
        require(found != null && found.performClick(), "Missing progress action: " + text);
    }

    private static void onMain(Instrumentation test, Runnable task) {
        AtomicReference<Throwable> error = new AtomicReference<>();
        test.runOnMainSync(() -> {
            try {
                task.run();
            } catch (Throwable failure) {
                error.set(failure);
            }
        });
        if (error.get() != null) throw new AssertionError("Her progress smoke failed", error.get());
        test.waitForIdleSync();
    }

    private static void require(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }
}
