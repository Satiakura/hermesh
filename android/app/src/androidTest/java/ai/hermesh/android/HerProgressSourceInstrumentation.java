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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Real Her transcript → running sub-agent → exact origin; only the attached transport is simulated. */
final class HerProgressSourceInstrumentation {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String DEVICE = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String MACHINE = "m_cccccccccccccccccccccccc";
    private static final String BOT = "origin-bot-fixture", MAIN = "origin-native-main", NAMED = "origin-native-other";
    private static final String CHILD = "019374e5-01aa-71e3-921a-7fedcba98765", CHILD_LABEL = "Gather the evidence";
    private static final String SOURCE = "Please group the results.", OTHER = "Only in the new conversation.";
    private static final String ROUTINE = "r_testdaily", RUN = "daily-run-exact", ROUTINE_TITLE = "Daily evidence";
    private static final String REPORT = "The exact scheduled run report.";
    private static final long AT = 1_730_000_000_000L;

    static void run(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        String ownerSource = ui.t("What you said", "来自你的一句话"), routineSource = ui.t("What set it off", "来自定时任务");
        String progress = ui.t("Progress", "进度"), open = ui.t("Open the Conversation", "打开对话");
        String wholeRun = ui.t("Open This Run", "查看这次运行"), runDetails = ui.t("Run details", "运行详情");
        String work = ui.t("Sub-agent · " + CHILD_LABEL + ", at work", "子智能体 · " + CHILD_LABEL + " 正在工作");
        AtomicReference<HerPage> page = new AtomicReference<>();
        AtomicReference<Dialog> host = new AtomicReference<>();
        AtomicReference<HerChatGptAuth> auth = new AtomicReference<>();
        AtomicReference<HerReplyDraft.Target> attached = new AtomicReference<>(target(""));
        AtomicInteger routineReads = new AtomicInteger();
        JSONObject world = world();
        JSONObject withOwner = state("", false, true);
        JSONObject withRoutine = state("", true, false);
        JSONObject replacement = state(NAMED, false, false);
        try {
            onMain(test, () -> {
                HerChatGptAuth authFixture = new HerChatGptAuth(activity, ui, ignored -> false, () -> {},
                        (method, params, timeout) -> { throw new AssertionError("Unexpected auth RPC: " + method); },
                        ignored -> { throw new AssertionError("Unexpected browser"); }, ignored -> {});
                auth.set(authFixture);
                HerPage mounted = new HerPage(activity, () -> {}, null, authFixture, ignored -> {}, ignored -> {},
                        (owner, device, session, machine) -> { throw new AssertionError("Opened unrelated coding session"); },
                        (machine, task) -> {});
                page.set(mounted);
                mounted.setWorkingProgressTarget(attached::get);
                mounted.setProgressRoutineRead((target, agent, source) -> {
                    require(target("").equals(target) && CHILD.equals(agent)
                                    && "routine-source".equals(source.messageId())
                                    && ROUTINE.equals(source.routine()) && RUN.equals(source.run()),
                            "Routine read binds the original native task, exact routine and exact prior run");
                    return new HerWorkspacePanel.RoutineSourceRead() {
                        @Override public boolean current() { return target.equals(attached.get()); }
                        @Override public void read(HerService.SettingsResult result) {
                            routineReads.incrementAndGet();
                            result.complete(fields("routineName", ROUTINE_TITLE, "run", fields("id", RUN,
                                    "outcome", "reported", "report", REPORT)), null);
                        }
                    };
                });
                Dialog dialog = new Dialog(activity);
                host.set(dialog);
                dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
                dialog.setContentView(mounted.view());
                dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
                dialog.show();
                dialog.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
                mounted.showSession(world, MACHINE, "");
                mounted.onHerState(withOwner);
            });
            await(test, () -> parentFocused(host.get()), "mounting Her");
            showSource(test, page.get(), work, progress, ownerSource, open, "first owner source",
                    v -> v.getContentDescription() != null && v.getContentDescription().toString().contains(SOURCE));
            onMain(test, () -> {
                View sourceSheet = window(ownerSource);
                View prompt = text(sourceSheet, SOURCE);
                require(prompt instanceof TextView words && words.isTextSelectable(), "The origin shows selectable owner text");
                require(text(sourceSheet, wholeRun) == null && click(text(sourceSheet, open)),
                        "Open the conversation from the actual message source modal");
            });
            await(test, () -> {
                if (!parentFocused(host.get())) return false;
                List<View> rows = matches(page.get().view(), v -> v instanceof TextView t && SOURCE.contentEquals(t.getText()));
                return rows.size() == 2 && (activated(rows.get(0), page.get().view()) || activated(rows.get(1), page.get().view()));
            }, "highlighting one exact owner message");
            onMain(test, () -> {
                List<View> copies = matches(page.get().view(), v -> v instanceof TextView t && SOURCE.contentEquals(t.getText()));
                require(copies.size() == 2 && activated(copies.get(0), page.get().view())
                                && !activated(copies.get(1), page.get().view()),
                        "Only the earlier source message is revealed; the later identical text is unrelated");
            });

            showSource(test, page.get(), work, progress, ownerSource, open, "owner source before selection change",
                    v -> v.getContentDescription() != null && v.getContentDescription().toString().contains(SOURCE));
            onMain(test, () -> {
                View old = text(window(ownerSource), open);
                require(old != null, "Mounted old source action");
                attached.set(target(NAMED));
                page.get().showSession(world, MACHINE, NAMED);
                page.get().onHerState(replacement);
                old.performClick();
            });
            await(test, () -> parentFocused(host.get()), "returning to the newly selected named conversation");
            onMain(test, () -> {
                View other = text(page.get().view(), OTHER);
                require(other != null && !activated(other, page.get().view()) && text(page.get().view(), SOURCE) == null,
                        "A retained source click neither jumps to an old row nor retargets a new native conversation");
                attached.set(target(""));
                page.get().showSession(world, MACHINE, "");
                page.get().onHerState(withRoutine);
            });

            showSource(test, page.get(), work, progress, routineSource, wholeRun, "routine source", v -> v.getContentDescription() != null
                    && v.getContentDescription().toString().contains(ROUTINE_TITLE));
            onMain(test, () -> {
                View sheet = window(routineSource);
                require(find(sheet, v -> v instanceof TextView t && t.getText().toString().contains(ROUTINE_TITLE)) != null,
                        "The retained scheduled-task name identifies the actual trigger");
                require(routineReads.get() == 0 && click(text(sheet, wholeRun)),
                        "No task read occurs before the explicit Open This Run action");
            });
            await(test, () -> text(window(runDetails), REPORT) != null, "reading the exact routine run");
            onMain(test, () -> require(routineReads.get() == 1, "Only the exact chosen run is fetched"));
        } finally {
            onMain(test, () -> {
                if (page.get() != null) page.get().close();
                if (auth.get() != null) auth.get().close();
                if (host.get() != null) host.get().dismiss();
            });
        }
    }

    private static JSONObject state(String named, boolean routine, boolean addLaterSameText) {
        JSONObject snapshot = fields("session", fields("session_id", named.isEmpty() ? MAIN : NAMED),
                "agents", new JSONArray(), "transcript", fields("items", new JSONArray()));
        HerAgentRecords.install(snapshot);
        event(snapshot, 1, "task_started", "task_id", "t1", "trigger", routine ? "mail" : null);
        JSONObject mail = routine ? fields("kind", "routine", "id", "mail-id", "status", "completed",
                "routine_id", ROUTINE, "from", fields("id", RUN, "name", ROUTINE_TITLE)) : null;
        event(snapshot, 2, "message_completed", "message_id", routine ? "routine-source" : "owner-source",
                "message", words("user", named.isEmpty() ? SOURCE : OTHER), "mail", mail);
        event(snapshot, 3, "message_completed", "message_id", "assistant-spawn", "message",
                fields("role", "assistant", "content", new JSONArray().put(fields("type", "tool_call", "id", "spawn-orig",
                        "name", "spawn_agent", "arguments", fields("name", "gather", "description", CHILD_LABEL, "task", "Gather these.")))));
        event(snapshot, 4, "agent_started", "agent_id", CHILD, "name", "gather", "description", CHILD_LABEL, "call_id", "spawn-orig");
        event(snapshot, 5, "tool_completed", "call_id", "spawn-orig", "result", fields("call_id", "spawn-orig",
                "tool_name", "spawn_agent", "is_error", false, "details", fields("agent_id", CHILD)));
        if (addLaterSameText) {
            event(snapshot, 6, "task_completed", "task_id", "t1");
            event(snapshot, 7, "task_started", "task_id", "t2");
            event(snapshot, 8, "message_completed", "message_id", "owner-later", "message", words("user", SOURCE));
        }
        return fields("machineId", MACHINE, "sessionId", named, "conversation", named, "online", true,
                "bot", fields("id", BOT, "default", true), "snapshot", HerAgentRecords.displaySnapshot(snapshot, true),
                "taskRecord", named.isEmpty() ? null : fields("sessionId", named, "machineId", MACHINE, "agent", "her",
                        "title", "Fixture named conversation", "status", "SESSION_STATUS_IDLE"));
    }

    private static void event(JSONObject snapshot, int seq, String type, Object... payload) {
        Object[] all = new Object[payload.length + 6];
        all[0] = "seq"; all[1] = seq; all[2] = "type"; all[3] = type; all[4] = "ts"; all[5] = AT + seq;
        System.arraycopy(payload, 0, all, 6, payload.length);
        HerService.reduce(snapshot, fields(all));
    }

    private static JSONObject words(String role, String text) {
        return fields("role", role, "ts", AT, "content", new JSONArray().put(fields("type", "text", "text", text)));
    }

    private static HerReplyDraft.Target target(String selected) {
        return new HerReplyDraft.Target(OWNER, DEVICE, MACHINE, selected, BOT, selected, selected.isEmpty() ? MAIN : NAMED);
    }

    private static JSONObject world() {
        return fields("status", fields("ownerId", OWNER, "deviceKeyId", DEVICE, "initialized", true, "relayConnected", true),
                "machines", new JSONArray().put(fields("machineId", MACHINE, "machineName", "Fixture computer", "online", true,
                        "her", fields("enabled", true, "running", true, "modelReady", true,
                                "methods", new JSONArray().put(HerService.WorkspaceRead.RUN.method)))),
                "sessions", new JSONArray().put(fields("sessionId", NAMED, "machineId", MACHINE,
                        "agent", "her", "title", "Fixture named conversation", "status", "SESSION_STATUS_IDLE")));
    }

    private static void showSource(Instrumentation test, HerPage page, String work, String progress,
                                    String source, String action, String phase, Predicate<View> rowLabel) {
        onMain(test, () -> require(click(find(page.view(),
                v -> v.getContentDescription() != null && work.contentEquals(v.getContentDescription()))), "Open active Her work"));
        await(test, () -> find(window(progress), rowLabel.and(View::isClickable)) != null, "mounting live Progress for " + phase);
        onMain(test, () -> require(click(find(window(progress), rowLabel.and(View::isClickable))), "Open the authenticated origin"));
        boolean[] titleMounted = {false};
        try {
            await(test, () -> {
                View sheet = window(source);
                titleMounted[0] |= sheet != null;
                return text(sheet, action) != null;
            }, "mounting source details for " + phase);
        } catch (AssertionError error) {
            throw new AssertionError(error.getMessage() + " (title mounted: " + titleMounted[0] + ")", error);
        }
    }

    private static boolean parentFocused(Dialog host) {
        return host != null && host.isShowing() && host.getWindow().getDecorView().hasWindowFocus();
    }

    private static View window(String title) {
        List<View> roots = WindowInspector.getGlobalWindowViews();
        for (int i = roots.size() - 1; i >= 0; i--) {
            View root = roots.get(i);
            if (root.isAttachedToWindow() && root.getWindowVisibility() == View.VISIBLE && text(root, title) != null) return root;
        }
        return null;
    }

    private static boolean activated(View view, View root) {
        for (View cursor = view; cursor != null && cursor != root;
             cursor = cursor.getParent() instanceof View parent ? parent : null) {
            if (cursor.isActivated()) return true;
        }
        return false;
    }

    private static boolean click(View view) { return view != null && view.isClickable() && view.performClick(); }

    private static View text(View root, String words) {
        return find(root, v -> v instanceof TextView t && words.contentEquals(t.getText()));
    }

    private static View find(View root, Predicate<View> match) {
        if (root == null || !root.isShown()) return null;
        if (match.test(root)) return root;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View result = find(group.getChildAt(i), match);
                if (result != null) return result;
            }
        }
        return null;
    }

    private static List<View> matches(View root, Predicate<View> pick) {
        List<View> result = new ArrayList<>();
        collect(root, pick, result);
        return result;
    }

    private static void collect(View view, Predicate<View> pick, List<View> result) {
        if (!view.isShown()) return;
        if (pick.test(view)) result.add(view);
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) collect(group.getChildAt(i), pick, result);
        }
    }

    private static void await(Instrumentation test, java.util.function.BooleanSupplier ready, String note) {
        long deadline = SystemClock.uptimeMillis() + 4_000;
        do {
            boolean[] success = {false};
            onMain(test, () -> success[0] = ready.getAsBoolean());
            if (success[0]) return;
            SystemClock.sleep(30);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Her Progress source: timed out " + note);
    }

    private static void require(boolean pass, String reason) {
        if (!pass) throw new AssertionError("Her Progress source: " + reason);
    }
}
