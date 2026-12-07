package ai.hermesh.android;

import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.graphics.Rect;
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
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Renders the actual Her transcript and exercises native card navigation without a live workspace. */
final class HerStructuredCardsInstrumentation {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa", OTHER_OWNER = "o_dddddddddddddddddddddddd";
    private static final String DEVICE = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String OTHER_DEVICE = "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee";
    private static final String MACHINE = "m_cccccccccccccccccccccccc", BOT = "fixture-bot";
    private static final String NAMED = "s_01arz3ndektsv4rrffq69g5fay";
    private static final String MAIN_NATIVE = "structured-main", NAMED_NATIVE = "structured-named";
    private static final String ROUTINE = "r_7k3m2p", DECOY = "r_7k3m2q";
    private static final String REPORTED = "Nightly fixture report", CURRENT = "Current nightly fixture", OTHER = "Another nightly fixture";
    private static final String FALSE_NAME = "Unverified fixture action";

    static void run(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        List<HerReplyDraft.Target> opened = new ArrayList<>();
        AtomicReference<HerPage> page = new AtomicReference<>();
        AtomicReference<Dialog> window = new AtomicReference<>();
        AtomicReference<HerChatGptAuth> authorization = new AtomicReference<>();
        JSONObject first = world(OWNER, DEVICE), other = world(OTHER_OWNER, OTHER_DEVICE);
        try {
            onMain(test, () -> {
                HerChatGptAuth auth = new HerChatGptAuth(activity, ui, ignored -> false, () -> {},
                        (method, params, timeout) -> { throw new AssertionError("Unexpected native authorization"); },
                        url -> { throw new AssertionError("Unexpected browser"); }, notice -> {});
                authorization.set(auth);
                HerPage shown = new HerPage(activity, () -> { throw new AssertionError("Unexpected machine settings"); },
                        null, auth, intent -> { throw new AssertionError("Unexpected skill picker"); },
                        intent -> { throw new AssertionError("Unexpected attachment picker"); },
                        (owner, device, session, machine) -> { throw new AssertionError("Unexpected coding session"); },
                        (machine, task) -> {});
                shown.setWorkOverview(opened::add);
                page.set(shown);
                Dialog dialog = new Dialog(activity);
                window.set(dialog);
                dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
                dialog.setContentView(shown.view());
                dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
                dialog.show();
                dialog.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
                shown.showSession(first, MACHINE, "");
            });
            verifyWork(test, page.get(), ui, first, other, opened);
            verifyRoutines(test, page.get(), ui, other);
        } finally {
            onMain(test, () -> {
                if (page.get() != null) page.get().close();
                if (authorization.get() != null) authorization.get().close();
                if (window.get() != null) window.get().dismiss();
            });
        }
    }

    private static void verifyWork(Instrumentation test, HerPage page, HermeshUi ui, JSONObject first, JSONObject other,
                                   List<HerReplyDraft.Target> opened) {
        String action = ui.t("Open Overview", "打开概览");
        JSONObject work = fields("work", fields("days", 3, "sessions", 7, "done", 5, "turns", 12, "failed_turns", 1,
                "input_tokens", 800, "output_tokens", 100, "buckets", new JSONArray(List.of(0, 3, 7)),
                "by_agent", new JSONArray().put(fields("agent", "codex", "sessions", 5, "turns", 7)),
                "by_client", new JSONArray().put(fields("client", "owner", "name", "", "sessions", 4, "turns", 7))));
        JSONObject direct = chat("", MAIN_NATIVE, call("direct", "work_summary", fields("days", 3)),
                result("direct", "direct", "work_summary", false, work));
        JSONObject wrappedCall = call("wrapped", "call_tool", fields("name", "work_summary", "arguments", fields("days", 3)));
        JSONObject wrappedResult = result("wrapped", "wrapped", "call_tool", false, work);
        JSONObject rejected = chat("", MAIN_NATIVE,
                call("failed", "work_summary", fields("days", 3)), result("failed", "failed", "work_summary", true, work),
                call("wrong", "work_summary", fields("days", 3)), result("wrong", "other-call", "work_summary", false, work),
                call("duplicate", "work_summary", fields("days", 3)), result("duplicate", "duplicate", "work_summary", false, work),
                result("duplicate", "duplicate", "work_summary", false, work),
                call("bad-count", "work_summary", fields("days", 3)), result("bad-count", "bad-count", "work_summary", false,
                        fields("work", fields("days", 3, "sessions", -5))));
        AtomicReference<View> previous = new AtomicReference<>();
        onMain(test, () -> {
            page.onHerState(rejected);
            check(findAction(page.view(), action) == null && findText(page.view(), "7") == null,
                    "Failed, mismatched, duplicate, or invalid work cannot become a card");
            page.onHerState(direct);
        });
        test.waitForIdleSync();
        onMain(test, () -> {
            View selected = visible(findAction(page.view(), action), "work summary");
            check(findText(selected, "7") != null && findText(selected, ui.t("sessions in 3 days", "个会话 · 近 3 天")) != null
                            && findText(selected, ui.t("Done 5 · 12 turns · 900 tokens", "已完成 5 · 12 轮 · 900 个标记")) != null
                            && findText(selected, "Codex 5") != null && findText(selected, ui.t("You 4", "你 4")) != null
                            && selected.getContentDescription().toString().contains(ui.t("Activity in 2/3 days, peak 7 sessions",
                                    "2/3 天有活动，峰值为 7 个会话")),
                    "The card displays typed work counts and exposes an accessible summary of the bounded chart");
            check(selected.performClick() && opened.equals(List.of(target(OWNER, DEVICE, "", MAIN_NATIVE))),
                    "An explicit work card tap opens Overview for the exact Her source");
            previous.set(selected);
            page.showSession(first, MACHINE, NAMED);
            page.onHerState(direct);
            check(findAction(page.view(), action) == null, "A late main frame cannot render a work card in the named selection");
            page.onHerState(chat(NAMED, NAMED_NATIVE, wrappedCall, wrappedResult));
        });
        test.waitForIdleSync();
        onMain(test, () -> {
            View selected = visible(findAction(page.view(), action), "wrapped work summary");
            previous.get().performClick();
            check(opened.size() == 1 && selected.performClick() && opened.size() == 2
                            && opened.get(1).equals(target(OWNER, DEVICE, NAMED, NAMED_NATIVE)),
                    "Wrapped success opens Overview, but a card from the prior conversation cannot act");
            previous.set(selected);
            page.showSession(other, MACHINE, NAMED);
            page.onHerState(chat(NAMED, NAMED_NATIVE, wrappedCall, wrappedResult));
        });
        test.waitForIdleSync();
        onMain(test, () -> {
            View selected = visible(findAction(page.view(), action), "new workspace work summary");
            previous.get().performClick();
            check(opened.size() == 2 && selected.performClick() && opened.size() == 3
                            && opened.get(2).equals(target(OTHER_OWNER, OTHER_DEVICE, NAMED, NAMED_NATIVE)),
                    "A new workspace holding the same Her conversation and card does not reopen the old source");
        });
    }

    private static void verifyRoutines(Instrumentation test, HerPage page, HermeshUi ui, JSONObject other) {
        String workspace = ui.t("Workspace details", "工作区详情");
        String routineHistory = ui.t("Run history", "运行记录");
        String routineList = ui.t("Scheduled tasks", "定时任务");
        JSONObject rejected = chat("", MAIN_NATIVE,
                call("failed-routine", "manage_routine", fields("action", "pause", "id", ROUTINE)),
                result("failed-routine", "failed-routine", "manage_routine", true, change("pause", ROUTINE, FALSE_NAME)),
                call("wrong-routine", "manage_routine", fields("action", "pause", "id", ROUTINE)),
                result("wrong-routine", "wrong-routine", "manage_routine", false, change("pause", DECOY, FALSE_NAME)),
                call("wrong-action", "manage_routine", fields("action", "resume", "id", ROUTINE)),
                result("wrong-action", "wrong-action", "manage_routine", false, change("delete", ROUTINE, FALSE_NAME)),
                call("get-only", "manage_routine", fields("action", "get", "id", ROUTINE)),
                result("get-only", "get-only", "manage_routine", false, fields("name", FALSE_NAME)));
        JSONObject paused = chat("", MAIN_NATIVE, call("paused", "manage_routine", fields("action", "pause", "id", ROUTINE)),
                result("paused", "paused", "manage_routine", false, change("pause", ROUTINE, REPORTED)));
        JSONObject removed = chat("", MAIN_NATIVE, call("removed", "manage_routine", fields("action", "delete", "id", ROUTINE)),
                result("removed", "removed", "manage_routine", false, change("delete", ROUTINE, REPORTED)));
        removed.optJSONObject("bot").optJSONArray("routines").remove(0);
        AtomicReference<View> oldRoutine = new AtomicReference<>();
        onMain(test, () -> {
            page.showSession(other, MACHINE, "");
            page.onHerState(rejected);
            check(findText(page.view(), FALSE_NAME, true) == null,
                    "Failed, read-only, wrong routine ID, or wrong action is not represented as a change");
            page.onHerState(paused);
        });
        test.waitForIdleSync();
        onMain(test, () -> {
            View row = visible(findText(page.view(), ui.t("Paused the scheduled task “" + REPORTED + "”",
                    "暂停了定时任务“" + REPORTED + "”")), "routine pause");
            View action = clickableAncestor(row, page.view());
            check(action != null && action.performClick(), "The true pause receipt offers a real routine navigation");
            oldRoutine.set(action);
        });
        inspectAndCloseWorkspace(test, workspace, "routine details", details -> {
            check(findText(details, CURRENT) != null && findText(details, routineHistory) != null
                            && findText(details, OTHER) == null,
                    "The pause card opens the matching current routine, not another routine or the list");
        });
        onMain(test, () -> {
            page.showSession(other, MACHINE, NAMED);
            page.onHerState(paused); // ignored: it belongs to the main chat
            oldRoutine.get().performClick();
        });
        test.waitForIdleSync();
        onMain(test, () -> {
            check(workspaceWindow(workspace) == null && findText(page.view(), REPORTED, true) == null,
                    "A recycled routine row cannot reopen details after the Her conversation changes");
            page.showSession(other, MACHINE, "");
            page.onHerState(removed);
        });
        test.waitForIdleSync();
        onMain(test, () -> {
            View row = visible(findText(page.view(), ui.t("Deleted the scheduled task “" + REPORTED + "”",
                    "删除了定时任务“" + REPORTED + "”")), "routine deletion");
            View action = clickableAncestor(row, page.view());
            check(action != null && action.performClick(), "The true delete receipt offers list navigation only");
        });
        inspectAndCloseWorkspace(test, workspace, "scheduled tasks list", details -> {
            check(findText(details, routineList) != null && findText(details, OTHER) != null && findText(details, CURRENT) == null
                            && findText(details, routineHistory) == null,
                    "A removed routine opens Scheduled tasks and cannot look like existing routine details");
        });
    }

    private static JSONObject world(String owner, String device) {
        JSONObject her = fields("enabled", true, "running", true, "modelReady", true,
                "methods", new JSONArray().put("bots/routine").put("bots/routine_runs"));
        JSONObject host = fields("machineId", MACHINE, "name", "Her fixture computer", "online", true, "her", her);
        JSONObject named = fields("sessionId", NAMED, "machineId", MACHINE, "title", "Structured fixture conversation",
                "status", "SESSION_STATUS_IDLE", "agent", "her", "modelSelection", fields("instanceId", "her"));
        return fields("status", fields("initialized", true, "relayConnected", true, "ownerId", owner, "deviceKeyId", device),
                "machines", new JSONArray().put(host), "sessions", new JSONArray().put(named));
    }

    private static JSONObject chat(String task, String session, JSONObject... items) {
        return fields("machineId", MACHINE, "sessionId", task, "conversation", task.isEmpty() ? "" : session,
                "online", true, "bot", fields("id", BOT, "default", true, "routines", new JSONArray()
                        .put(fields("id", ROUTINE, "name", CURRENT, "state", "paused", "when", "Every morning"))
                        .put(fields("id", DECOY, "name", OTHER, "state", "scheduled", "when", "Every day"))),
                "snapshot", fields("session", fields("session_id", session), "transcript", fields("items", new JSONArray(List.of(items)))));
    }

    private static HerReplyDraft.Target target(String owner, String device, String task, String session) {
        return new HerReplyDraft.Target(owner, device, MACHINE, task, BOT, task.isEmpty() ? "" : session, session);
    }

    private static JSONObject call(String id, String tool, JSONObject params) {
        return fields("type", "message", "message_id", "assistant-" + id,
                "message", fields("role", "assistant", "content", new JSONArray().put(
                        fields("type", "tool_call", "id", id, "name", tool, "arguments", params))));
    }

    private static JSONObject result(String outer, String inner, String tool, boolean error, JSONObject details) {
        return fields("type", "tool_result", "call_id", outer, "result",
                fields("call_id", inner, "tool_name", tool, "is_error", error, "details", details));
    }

    private static JSONObject change(String action, String id, String name) {
        return fields("action", action, "routine_id", id, "name", name, "when", "Every morning", "next_run", JSONObject.NULL);
    }

    private static View workspaceWindow(String title) {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int index = windows.size() - 1; index >= 0; index--) {
            View root = windows.get(index);
            if (root.isAttachedToWindow() && root.isShown() && findText(root, title) != null) return root;
        }
        return null;
    }

    private static void inspectAndCloseWorkspace(Instrumentation test, String title, String purpose, Consumer<View> inspect) {
        awaitOnMain(test, "Expected to see " + purpose, () -> {
            View details = workspaceWindow(title);
            View done = details == null ? null : details.findViewById(android.R.id.button1);
            if (done == null || !done.isEnabled() || !done.isShown() || !done.getGlobalVisibleRect(new Rect())) return false;
            inspect.accept(details);
            check(done.performClick(), "Could not close " + purpose);
            return true;
        });
        test.waitForIdleSync();
        awaitOnMain(test, "Expected dismissal of " + purpose, () -> workspaceWindow(title) == null);
    }

    private static void awaitOnMain(Instrumentation test, String message, BooleanSupplier ready) {
        long deadline = SystemClock.uptimeMillis() + 4_000;
        do {
            boolean[] seen = {false};
            onMain(test, () -> seen[0] = ready.getAsBoolean());
            if (seen[0]) return;
            SystemClock.sleep(40);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Her structured cards: " + message);
    }

    private static View clickableAncestor(View view, View root) {
        for (View current = view; current != root;) {
            if (current.isClickable() && current.isEnabled()) return current;
            if (!(current.getParent() instanceof View parent)) return null;
            current = parent;
        }
        return null;
    }

    private static TextView findText(View root, String label) { return findText(root, label, false); }

    private static TextView findText(View root, String label, boolean substring) {
        if (root.getVisibility() != View.VISIBLE) return null;
        if (root instanceof TextView text && (substring ? text.getText().toString().contains(label)
                : label.contentEquals(text.getText()))) return text;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                TextView found = findText(group.getChildAt(i), label, substring);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static View findAction(View root, String label) {
        if (root.getVisibility() != View.VISIBLE) return null;
        CharSequence description = root.getContentDescription();
        if (root.isClickable() && description != null && description.toString().endsWith(label)) return root;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = findAction(group.getChildAt(i), label);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static View visible(View view, String name) {
        check(view != null && view.isShown() && view.getGlobalVisibleRect(new Rect()), "Expected to see " + name);
        return view;
    }

    private static void check(boolean valid, String problem) {
        if (!valid) throw new AssertionError("Her structured cards: " + problem);
    }
}
