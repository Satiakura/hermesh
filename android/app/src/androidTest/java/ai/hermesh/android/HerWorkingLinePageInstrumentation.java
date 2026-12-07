package ai.hermesh.android;

import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inspector.WindowInspector;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Mounts the real transcript, work selector, and selected Progress record. */
final class HerWorkingLinePageInstrumentation {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String DEVICE = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String MACHINE = "m_cccccccccccccccccccccccc";
    private static final String BOT = "fixture-working-bot";
    private static final String MAIN = "working-native-main";
    private static final String NAMED = "working-native-other";
    private static final String AGENT_ONE = "019374e5-01aa-71e3-921a-7fedcba98765";
    private static final String AGENT_TWO = "019374e5-01bb-71e3-921a-7fedcba98766";
    private static final String COMMON = "Prepare the status report";
    private static final String FIRST = "Report only from the first exact sub-agent.";
    private static final String SECOND = "Report only from the second exact sub-agent.";
    private static final String REPLACEMENT = "Report only from the new Her conversation.";
    private static final long RECENT = 1_730_000_000_000L;

    static void run(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        AtomicReference<HerPage> page = new AtomicReference<>();
        AtomicReference<Dialog> host = new AtomicReference<>();
        AtomicReference<HerChatGptAuth> auth = new AtomicReference<>();
        AtomicReference<HerReplyDraft.Target> verified = new AtomicReference<>(target(""));
        JSONObject world = world();
        JSONObject typing = state("", true, fields("task_id", "t1"));
        JSONObject single = state("", true, null, agent(AGENT_ONE, "first-agent", RECENT + 1, FIRST));
        JSONObject multiple = state("", true, null, agent(AGENT_TWO, "second-agent", RECENT, SECOND),
                agent(AGENT_ONE, "first-agent", RECENT + 1, FIRST));
        JSONObject pending = state("", true, fields("task_id", "t1", "approvals", new JSONArray().put(
                        fields("call_id", "fixture-approval", "name", "read", "args", fields("path", "fixture-readme")))),
                agent(AGENT_ONE, "first-agent", RECENT + 1, FIRST));
        JSONObject offline = state("", false, null, agent(AGENT_ONE, "first-agent", RECENT + 1, FIRST));
        JSONObject duplicate = state("", true, null, agent(AGENT_ONE, "first-agent", RECENT, FIRST),
                agent(AGENT_ONE, "fake-old", RECENT + 1, SECOND));
        JSONObject other = state(NAMED, true, null, agent(AGENT_ONE, "first-agent", RECENT, REPLACEMENT));
        String work = ui.t("Sub-agent · " + COMMON + ", at work", "子智能体 · " + COMMON + " 正在工作");
        String many = ui.t("2 sub-agents at work: " + COMMON + ", " + COMMON,
                "2 个子智能体正在工作：" + COMMON + "、" + COMMON);
        String chooser = ui.t("2 sub-agents at work", "2 个子智能体正在工作");
        String working = ui.t("Typing…", "正在输入…"), details = ui.t("Progress", "进度");
        String all = ui.t("See All in Progress", "查看全部进度");
        try {
            onMain(test, () -> {
                HerChatGptAuth signIn = new HerChatGptAuth(activity, ui, ignored -> false, () -> {},
                        (method, params, timeout) -> { throw new AssertionError("Unexpected auth RPC: " + method); },
                        ignored -> { throw new AssertionError("Unexpected browser"); }, ignored -> {});
                auth.set(signIn);
                HerPage mounted = new HerPage(activity, () -> {}, null, signIn, ignored -> {}, ignored -> {},
                        (owner, device, session, machine) -> { throw new AssertionError("Opened unrelated coding session"); },
                        (machine, task) -> {});
                page.set(mounted);
                mounted.setWorkingProgressTarget(verified::get);
                Dialog dialog = new Dialog(activity);
                host.set(dialog);
                dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
                dialog.setContentView(mounted.view());
                dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
                dialog.show();
                dialog.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
                mounted.showSession(world, MACHINE, "");
                mounted.onHerState(typing);
            });
            await(test, () -> host.get().getWindow().getDecorView().hasWindowFocus(), "fixture host focus");
            onMain(test, () -> {
                View line = desc(page.get().view(), working);
                require(line != null && !line.isClickable(), "Her's own typing is a status rather than an agent action");
                page.get().onHerState(pending);
                require(desc(page.get().view(), work) == null && desc(page.get().view(), working) == null,
                        "A pending approval has priority over the working line");
                page.get().onHerState(duplicate);
                require(desc(page.get().view(), work) == null && desc(page.get().view(), many) == null,
                        "An ambiguous agent identity does not become a clickable row");
                page.get().onHerState(offline);
                require(desc(page.get().view(), work) == null, "Cached activity cannot open a live record");
                page.get().onHerState(single);
                require(clickDesc(page.get().view(), work), "Open the single running child from the mounted transcript");
            });
            await(test, () -> titled(details, true) != null, "single child record");
            onMain(test, () -> {
                View record = titled(details, true);
                require(text(record, FIRST) != null && text(record, SECOND) == null,
                        "The real detail panel shows the exact child's transcript");
                closeRecord(record);
            });
            await(test, () -> host.get().getWindow().getDecorView().hasWindowFocus(), "return to Her");
            onMain(test, () -> {
                page.get().onHerState(multiple);
                require(clickDesc(page.get().view(), many), "Open the two-agent native chooser");
            });
            await(test, () -> titled(chooser, true) != null, "two-agent chooser");
            onMain(test, () -> {
                View window = titled(chooser, true);
                View first = text(window, COMMON + "\nfirst-agent"), second = text(window, COMMON + "\nsecond-agent");
                require(first != null && second != null && first != second, "Same-name children have distinct handles");
                require(action(window, second).performClick(), "Select the second exact child");
            });
            await(test, () -> titled(details, true) != null, "selected same-name record");
            onMain(test, () -> {
                View record = titled(details, true);
                require(text(record, SECOND) != null && text(record, FIRST) == null,
                        "Selecting a same-name sibling opens its own exact record");
                closeRecord(record);
            });
            await(test, () -> host.get().getWindow().getDecorView().hasWindowFocus(), "return after same-name selection");
            onMain(test, () -> require(clickDesc(page.get().view(), many), "Reopen the chooser for full Progress"));
            await(test, () -> titled(chooser, true) != null, "chooser for full Progress");
            onMain(test, () -> {
                View window = titled(chooser, true);
                require(action(window, text(window, all)).performClick(), "Open the actual grouped Progress feed");
            });
            await(test, () -> titled(details, true) != null, "grouped Progress feed");
            onMain(test, () -> {
                View record = titled(details, true);
                require(text(record, ui.t("Now", "正在进行")) != null
                        && text(record, FIRST) == null && text(record, SECOND) == null,
                        "See All opens the grouped list rather than an arbitrary agent");
                closeRecord(record);
            });
            await(test, () -> host.get().getWindow().getDecorView().hasWindowFocus(), "return after full Progress");
            onMain(test, () -> require(clickDesc(page.get().view(), many), "Reopen chooser before selection changes"));
            await(test, () -> titled(chooser, true) != null, "stale two-agent chooser");
            onMain(test, () -> {
                View old = titled(chooser, true);
                View stale = action(old, text(old, COMMON + "\nfirst-agent"));
                verified.set(target(NAMED));
                page.get().showSession(world, MACHINE, NAMED);
                page.get().onHerState(other);
                stale.performClick();
            });
            await(test, () -> host.get().getWindow().getDecorView().hasWindowFocus(), "stale chooser closes on selection change");
            onMain(test, () -> {
                require(titled(details, false) == null, "Old choices do not reopen another conversation's record");
                require(clickDesc(page.get().view(), work), "The new exact conversation Work button remains available");
            });
            await(test, () -> titled(details, true) != null, "new conversation's exact record");
            onMain(test, () -> {
                View record = titled(details, true);
                require(text(record, REPLACEMENT) != null && text(record, FIRST) == null,
                        "Same agent ID in fixture's new conversation only opens fresh context");
                verified.set(target(""));
                page.get().showSession(world, MACHINE, "");
                page.get().onHerState(single);
            });
            await(test, () -> host.get().getWindow().getDecorView().hasWindowFocus()
                    && titled(details, false) == null, "open Progress record closes on a different conversation");
        } finally {
            onMain(test, () -> {
                if (page.get() != null) page.get().close();
                if (auth.get() != null) auth.get().close();
                if (host.get() != null) host.get().dismiss();
            });
        }
    }

    private static HerReplyDraft.Target target(String selected) {
        return new HerReplyDraft.Target(OWNER, DEVICE, MACHINE, selected, BOT, selected, selected.isEmpty() ? MAIN : NAMED);
    }

    private static JSONObject world() {
        return fields("status", fields("ownerId", OWNER, "deviceKeyId", DEVICE, "initialized", true, "relayConnected", true),
                "machines", new JSONArray().put(fields("machineId", MACHINE, "machineName", "Fixture computer",
                        "online", true, "her", fields("enabled", true, "running", true, "modelReady", true))),
                "sessions", new JSONArray().put(fields("sessionId", NAMED, "machineId", MACHINE,
                        "agent", "her", "title", "Fixture named conversation", "status", "SESSION_STATUS_IDLE")));
    }

    private static JSONObject state(String selected, boolean online, JSONObject active, JSONObject... agents) {
        JSONObject raw = fields("session", fields("session_id", selected.isEmpty() ? MAIN : NAMED),
                "agents", new JSONArray(List.of(agents)), "active_task", active,
                "transcript", fields("items", new JSONArray()));
        HerAgentRecords.install(raw);
        return fields("machineId", MACHINE, "sessionId", selected, "conversation", selected, "online", online,
                "bot", fields("id", BOT, "default", true), "snapshot", HerAgentRecords.displaySnapshot(raw),
                "taskRecord", selected.isEmpty() ? null : fields("sessionId", selected, "machineId", MACHINE,
                        "agent", "her", "title", "Fixture named conversation", "status", "SESSION_STATUS_IDLE"));
    }

    private static JSONObject agent(String id, String name, long time, String words) {
        JSONObject message = fields("type", "message", "message_id", "work-report",
                "message", fields("role", "assistant", "content", new JSONArray().put(fields("type", "text", "text", words))));
        return fields("agent_id", id, "name", name, "description", COMMON, "status", "running", "since", time,
                "active_task", fields("task_id", "t1"),
                "transcript", fields("items", new JSONArray().put(message)));
    }

    private static View desc(View root, String label) {
        return find(root, v -> v.getContentDescription() != null && label.contentEquals(v.getContentDescription()));
    }

    private static View text(View root, String label) {
        return find(root, v -> v instanceof TextView t && label.contentEquals(t.getText()));
    }

    private static boolean clickDesc(View root, String label) {
        View view = desc(root, label);
        return view != null && view.isClickable() && view.performClick();
    }

    private static View action(View root, View item) {
        for (View view = item; view != null && view != root;
             view = view.getParent() instanceof View parent ? parent : null) {
            if (view.isShown() && view.isEnabled() && view.isClickable()) return view;
        }
        throw new AssertionError("Her working line native choice not actionable");
    }

    private static View titled(String title, boolean focused) {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int i = windows.size() - 1; i >= 0; i--) {
            View window = windows.get(i);
            if ((!focused || window.hasWindowFocus()) && window.isAttachedToWindow() && text(window, title) != null) return window;
        }
        return null;
    }

    private static View find(View view, Predicate<View> match) {
        if (view == null || !view.isShown()) return null;
        if (match.test(view)) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = find(group.getChildAt(i), match);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void closeRecord(View record) {
        View done = record.findViewById(android.R.id.button1);
        require(done != null && done.isShown() && done.performClick(), "Native Done closes the exact Progress record");
    }

    private static void await(Instrumentation test, java.util.function.BooleanSupplier ready, String state) {
        long deadline = SystemClock.uptimeMillis() + 4_000;
        do {
            boolean[] result = {false};
            onMain(test, () -> result[0] = ready.getAsBoolean());
            if (result[0]) return;
            SystemClock.sleep(30);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Her working line: timed out waiting for " + state);
    }

    private static void require(boolean passed, String error) {
        if (!passed) throw new AssertionError("Her working line: " + error);
    }
}
