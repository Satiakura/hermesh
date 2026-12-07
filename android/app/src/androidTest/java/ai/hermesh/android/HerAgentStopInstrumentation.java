package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static ai.hermesh.android.SessionModelInstrumentation.onMain;

final class HerAgentStopInstrumentation {
    private static final String HOST = "m_abcdefghijklmnopqrstuvwx", BOT = "her-stop-fixture";
    private static final String SESSION = "019374e5-01bb-71e3-921a-7fedcba98766";
    private static final String AGENT = "019374e5-01aa-71e3-921a-7fedcba98765";
    private static final String METHOD = "session/agent_stop_exact", TITLE = "Prepare a progress report";

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        HerService service = new HerService(ignored -> { });
        HerDeliveryPreview preview = new HerDeliveryPreview(activity, ui, service, () -> "");
        JSONObject machine = HerService.fields("machineId", HOST, "online", true,
                "her", HerService.fields("methods", new JSONArray().put(METHOD)));
        JSONObject oldHost = HerService.fields("machineId", HOST, "online", true,
                "her", HerService.fields("methods", new JSONArray().put("bots/open")));
        JSONObject bot = HerService.fields("id", BOT);
        JSONObject wire = world("t3", "running");
        HerAgentRecords.install(wire);
        JSONObject first = HerAgentRecords.displaySnapshot(wire);
        HerService.reduce(wire, HerService.fields("seq", 31, "type", "agent_event", "agent_id", AGENT,
                "event", HerService.fields("seq", 17, "type", "task_started", "task_id", "t4")));
        JSONObject second = HerAgentRecords.displaySnapshot(wire);
        HerService.reduce(wire, HerService.fields("seq", 32, "type", "agent_status", "agent_id", AGENT,
                "status", "interrupted"));
        JSONObject stopped = HerAgentRecords.displaySnapshot(wire);
        require("t3".equals(HerAgentRecords.runningTask(first, AGENT))
                        && "t4".equals(HerAgentRecords.runningTask(second, AGENT))
                        && HerAgentRecords.runningTask(stopped, AGENT).isEmpty(),
                "Mounted display receives exact task IDs from native snapshots and stream events");
        require(first.optJSONArray("agents").optJSONObject(0).optJSONObject("active_task").length() == 1,
                "Stop projection retains the task ID without exposing approval details");
        String progress = ui.t("Progress", "进度"), stop = ui.t("Stop task", "停止任务");
        String details = ui.t("Workspace details", "工作区详情");
        String confirm = ui.t("Stop this task?", "停止此任务？");
        String pending = ui.t("Requesting stop…", "正在请求停止…");
        String requested = ui.t("Stop requested", "已请求停止");
        String terminal = ui.t("Stopped", "已停止");
        AtomicReference<HerWorkspacePanel> panel = new AtomicReference<>();
        AtomicReference<Consumer<Boolean>> completion = new AtomicReference<>();
        AtomicInteger sent = new AtomicInteger();
        try {
            onMain(test, () -> {
                HerWorkspacePanel mounted = new HerWorkspacePanel(activity, ui, service, oldHost, bot, first,
                        (m, b, draft) -> { throw new AssertionError("Agent stop must not send a draft"); }, preview,
                        (m, b, s, id, before, read) -> { throw new AssertionError("Agent stop must not read history"); },
                        (m, b, s) -> HOST.equals(m) && BOT.equals(b) && SESSION.equals(s));
                mounted.setAgentStop((m, b, s, id, task) -> {
                    require(HOST.equals(m) && BOT.equals(b) && SESSION.equals(s) && AGENT.equals(id)
                            && ("t3".equals(task) || "t4".equals(task)), "Reviewed exact child and active task only");
                    return new HerWorkspacePanel.AgentStopRequest(() -> true, callback -> {
                        require("t4".equals(task), "Previous active task must not submit");
                        require(sent.incrementAndGet() == 1 && completion.compareAndSet(null, callback), "No duplicate stop");
                    });
                });
                panel.set(mounted);
                mounted.show();
            });
            awaitRoot(test, details);
            onMain(test, () -> {
                click(details, progress);
                click(details, TITLE);
                require(find(details, stop) == null, "An older host cannot use a legacy Stop action");
                panel.get().update(machine, bot, first);
                click(details, stop);
            });
            awaitRoot(test, confirm);
            onMain(test, () -> require(button(confirm, android.R.id.button2).performClick(),
                    "Cancel using the real platform control"));
            awaitRoot(test, details);
            onMain(test, () -> {
                require(root(confirm, false) == null && sent.get() == 0, "Cancel sends no stop");
                click(details, stop);
            });
            awaitRoot(test, confirm);
            onMain(test, () -> {
                View old = button(confirm, android.R.id.button1);
                panel.get().update(machine, bot, second);
                old.performClick();
            });
            awaitRoot(test, details);
            onMain(test, () -> {
                require(sent.get() == 0, "A changed task invalidates the open confirmation");
                click(details, stop);
            });
            awaitRoot(test, confirm);
            onMain(test, () -> require(button(confirm, android.R.id.button1).performClick(),
                    "Confirm the current active task"));
            awaitRoot(test, details);
            test.waitForIdleSync();
            onMain(test, () -> {
                require(sent.get() == 1 && find(details, pending) != null && find(details, terminal) == null,
                        "Pending stop stays separate from the terminal event");
                completion.getAndSet(null).accept(true);
                require(find(details, requested) != null && find(details, stop) == null && find(details, terminal) == null,
                        "Acknowledged request does not claim the sub-agent is stopped");
                panel.get().update(machine, bot, stopped);
                require(find(details, terminal) != null && find(details, requested) == null && sent.get() == 1,
                        "Only the live terminal snapshot ends the task");
                require(HerAgentRecords.runningTask(HerService.fields(
                        "session", HerService.fields("session_id", SESSION),
                        "agents", new JSONArray().put(agent(AGENT, "t7", "running"))
                                .put(agent(AGENT, "t8", "running")).put(agent(SESSION, "t1", "running"))), AGENT).isEmpty(),
                        "Duplicate or ambiguous historical agent rows cannot expose Stop");
                require(HerAgentRecords.runningTask(HerService.fields(
                        "session", HerService.fields("session_id", SESSION),
                        "agents", new JSONArray().put(agent(SESSION, "t1", "running"))), SESSION).isEmpty(),
                        "A root agent cannot be targeted");
            });
        } finally {
            onMain(test, () -> {
                if (panel.get() != null) panel.get().dismiss();
                preview.close();
                service.close();
            });
        }
    }

    private static JSONObject world(String task, String status) {
        return HerService.fields("session", HerService.fields("session_id", SESSION),
                "agents", new JSONArray().put(agent(AGENT, task, status)));
    }

    private static JSONObject agent(String id, String task, String status) {
        return HerService.fields("agent_id", id, "description", TITLE, "status", status,
                "active_task", HerService.fields("task_id", task,
                        "approvals", new JSONArray().put(HerService.fields("call_id", "private-request"))));
    }

    private static View button(String title, int id) {
        View root = root(title, true);
        View found = root == null ? null : root.findViewById(id);
        require(found != null && found.isShown() && found.isEnabled(), "Missing native button in " + title);
        return found;
    }

    private static void click(String title, String label) {
        View view = find(title, label);
        require(view != null && view.isClickable() && view.performClick(), "Missing action: " + label);
    }

    private static void awaitRoot(Instrumentation test, String title) {
        long deadline = SystemClock.uptimeMillis() + 4_000;
        do {
            boolean[] ready = { false };
            onMain(test, () -> ready[0] = root(title, true) != null);
            if (ready[0]) return;
            SystemClock.sleep(30);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Her sub-agent Stop dialog did not mount: " + title);
    }

    private static View root(String title, boolean focused) {
        List<View> roots = WindowInspector.getGlobalWindowViews();
        for (int i = roots.size() - 1; i >= 0; i--) {
            View window = roots.get(i);
            if ((!focused || window.hasWindowFocus()) && find(window, title) != null) return window;
        }
        return null;
    }

    private static View find(String title, String label) {
        View window = root(title, false);
        return window == null ? null : find(window, label);
    }

    private static View find(View view, String label) {
        if (!view.isAttachedToWindow() || !view.isShown()) return null;
        if (view instanceof TextView text && label.contentEquals(text.getText())) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = find(group.getChildAt(i), label);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void require(boolean ready, String message) {
        if (!ready) throw new AssertionError("Her sub-agent Stop: " + message);
    }
}
