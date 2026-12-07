package ai.hermesh.android;

import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.HermeshUi.MATCH;
import static ai.hermesh.android.HermeshUi.WRAP;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Mounts the coding timeline, virtualized tool rows, and its actual history scroller. */
final class CodingToolGroupsInstrumentation {
    private static final String SESSION = "s_01arz3ndektsv4rrffq69g5fav";
    private static final String RUN = "run_01arz3ndektsv4rrffq69g5fav";
    private static final String REQUEST = "req_01arz3ndektsv4rrffq69g5fav";
    private static final int COUNT = 18, SELECTED = COUNT - 2;
    private static final String FIRST = "tool-step-0", SELECTED_ID = "tool-step-" + SELECTED;
    private static final String COMMAND = "same fixture command";
    private static final String FAILURE = "fixture failed command", APPROVAL = "Approval fixture: command";
    private static final String PROTECTED = "request-associated tool";
    private static final String OLDER = "Older page fixture";

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        String collapsed = ui.t("Collapsed", "已收起"), expanded = ui.t("Expanded", "已展开");
        String output = ui.t("View full output", "查看完整输出");
        String summary = ui.t("Ran 2 commands · Read 16 files", "运行了 2 条命令 · 读取了 16 个文件");
        String prependedSummary = ui.t("Read 17 files · Ran 2 commands", "读取了 17 个文件 · 运行了 2 条命令");
        Dialog[] sheet = {null};
        LinearLayout[] transcript = {null};
        CodingTimeline[] timeline = {null};
        SessionLatest[] pane = {null};
        List<Long> reads = new ArrayList<>();
        List<ConversationMedia.ToolBlob> opened = new ArrayList<>();
        JSONArray items = initial();
        JSONObject outcomes = fields("approval-row", fields("result", "planApproved", "title", APPROVAL));
        try {
            onMain(test, () -> {
                TranscriptViews rows = new TranscriptViews(ui);
                rows.setToolBlobs(opened::add);
                transcript[0] = ui.column();
                timeline[0] = new CodingTimeline(ui, transcript[0], rows);
                pane[0] = new SessionLatest(activity, ui, transcript[0], reads::add);
                pane[0].earlierPage(100, true);
                LinearLayout body = ui.column();
                ui.add(body, ui.text("Coding tool timeline fixture", 15, HermeshUi.INK, true), MATCH, WRAP);
                ui.add(body, pane[0], MATCH, 330);
                sheet[0] = new Dialog(activity);
                sheet[0].requestWindowFeature(Window.FEATURE_NO_TITLE);
                sheet[0].setContentView(body);
                sheet[0].show();
                sheet[0].getWindow().setLayout(MATCH, WRAP);
                render(timeline[0], pane[0], items, outcomes, false);
            });
            await(test, () -> pane[0].isLaidOut() && tagged(transcript[0], "tool-steps-summary") != null, "initial grouped row");
            onMain(test, () -> {
                View label = tagged(transcript[0], "tool-steps-summary");
                require(label instanceof TextView words && summary.contentEquals(words.getText())
                                && collapsed.contentEquals(label.getStateDescription()) && tagged(transcript[0], "tool-steps") == null
                                && opened.isEmpty() && reads.isEmpty(), "A new group is folded and does not load content");
                require(text(transcript[0], APPROVAL) != null && contains(transcript[0], FAILURE) != null
                                && contains(transcript[0], PROTECTED) != null,
                        "Approval records, request-associated calls and failed commands are individually visible");
                click(label, "expand the grouped tools");
            });
            await(test, () -> {
                ListView list = steps(transcript[0]);
                return list != null && list.getLastVisiblePosition() == COUNT - 1;
            }, "bounded tool list at its newest step");
            int[] initialFirst = {0};
            onMain(test, () -> {
                ListView list = steps(transcript[0]);
                initialFirst[0] = list.getFirstVisiblePosition();
                require(initialFirst[0] > 0 && list.getCount() == COUNT && list.getChildCount() < COUNT
                                && expanded.contentEquals(tagged(transcript[0], "tool-steps-summary").getStateDescription())
                                && contains(list, FAILURE) == null && contains(list, PROTECTED) == null && text(list, APPROVAL) == null,
                        "Only the ordered ordinary actions are in the bounded lazy list");
                SessionLatest panel = pane[0];
                int before = panel.scroll().getScrollY();
                dragWithinGroup(panel, list, ui);
                require(panel.scroll().getScrollY() == before && reads.isEmpty(),
                        "Reading older tool steps does not load outer conversation history");
            });
            await(test, () -> {
                ListView list = steps(transcript[0]);
                return list != null && list.getFirstVisiblePosition() < initialFirst[0]
                        && tagged(transcript[0], "steps-to-end") != null;
            }, "scroll to earlier steps within the running group");
            onMain(test, () -> click(tagged(transcript[0], "steps-to-end"), "return within the running group"));
            await(test, () -> {
                ListView list = steps(transcript[0]);
                return list != null && list.getLastVisiblePosition() == COUNT - 1 && childAt(list, SELECTED) != null;
            }, "return to the newest steps");
            onMain(test, () -> {
                ListView list = steps(transcript[0]);
                View last = childAt(list, SELECTED);
                require(contains(last, COMMAND) != null && opened.isEmpty() && text(last, output) == null,
                        "The exact last command is mounted, with its details still folded");
                click(contains(last, COMMAND), "open the exact last original command detail");
            });
            await(test, () -> {
                View last = childAt(steps(transcript[0]), SELECTED);
                return text(last, output) != null;
            }, "last command output action");
            onMain(test, () -> {
                View last = childAt(steps(transcript[0]), SELECTED);
                require(text(last, "Last command preview") != null && opened.isEmpty(),
                        "Opening a tool shows the selected preview and does not fetch the full output");
                click(text(last, output), "request full output for that tool");
                require(opened.equals(List.of(new ConversationMedia.ToolBlob(SESSION, SELECTED_ID,
                                "turnitem:" + SESSION + ":" + SELECTED_ID + ":out", 72, ConversationMedia.ToolField.OUTPUT)))
                                && !FIRST.equals(opened.get(0).itemId()),
                        "Two identically named actions cannot select the wrong tool item");
                click(tagged(transcript[0], "tool-steps-summary"), "collapse the tool group again");
                require(tagged(transcript[0], "tool-steps") == null && opened.size() == 1, "Collapsing hides the step list");
            });
            await(test, () -> !transcript[0].isLayoutRequested(), "layout after folding");
            onMain(test, () -> {
                SessionLatest panel = pane[0];
                panel.scroll().scrollTo(0, ui.dp(95));
                int before = panel.scroll().getScrollY();
                drag(panel, panel.getWidth() / 3, ui.dp(22), ui.dp(110));
                require(reads.equals(List.of(100L)), "A real top gesture fetches the exact older conversation cursor once"
                        + " (scroll " + before + " → " + panel.scroll().getScrollY() + ", reads " + reads + ")");
                click(tagged(transcript[0], "tool-steps-summary"), "reopen the group before the older page arrives");
            });
            await(test, () -> steps(transcript[0]) != null && !steps(transcript[0]).isLayoutRequested()
                            && steps(transcript[0]).getLastVisiblePosition() == COUNT - 1 && steps(transcript[0]).canScrollList(-1),
                    "the reopened group");
            onMain(test, () -> {
                SessionLatest panel = pane[0];
                panel.scroll().scrollTo(0, panel.topOf(group(transcript[0])) + ui.dp(2));
                require(steps(transcript[0]).performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, null),
                        "The reopened list can move up through its own accessibility action");
            });
            await(test, () -> tagged(transcript[0], "steps-to-end") != null, "a paused inner reading position before prepend");
            View[] originalGroup = {null};
            int[] oldRelative = {0}, oldStepPosition = {0}, oldStepTop = {0};
            onMain(test, () -> {
                SessionLatest panel = pane[0];
                View group = group(transcript[0]);
                originalGroup[0] = group;
                panel.scroll().scrollTo(0, panel.topOf(group) + ui.dp(2));
                oldRelative[0] = panel.topOf(group) - panel.scroll().getScrollY();
                ListView list = steps(transcript[0]);
                oldStepPosition[0] = list.getFirstVisiblePosition();
                oldStepTop[0] = list.getChildAt(0).getTop();
                JSONArray older = new JSONArray().put(item("earlier-page-40", 40, "ASSISTANT_MESSAGE", "text", OLDER))
                        .put(item("earlier-adjacent-tool", 99, "TOOL_CALL", "toolName", "Read", "status", "completed",
                                "output", "Earlier adjacent tool"));
                for (int i = 0; i < items.length(); i++) older.put(items.opt(i));
                panel.earlierPage(40, true);
                render(timeline[0], panel, older, outcomes, true);
            });
            String[] lastViewport = {""};
            try {
                await(test, () -> {
                    ListView list = steps(transcript[0]);
                    if (list == null || list.getChildAt(0) == null) return false;
                    lastViewport[0] = list.getFirstVisiblePosition() + " at " + list.getChildAt(0).getTop();
                    return !transcript[0].isLayoutRequested() && text(transcript[0], OLDER) != null
                            && list.getFirstVisiblePosition() == oldStepPosition[0] + 1
                            && list.getChildAt(0).getTop() == oldStepTop[0];
                }, "older page and the original visible tool");
            } catch (AssertionError failure) {
                throw new AssertionError(failure.getMessage() + " (expected " + (oldStepPosition[0] + 1) + " at "
                        + oldStepTop[0] + ", was " + lastViewport[0] + ")", failure);
            }
            onMain(test, () -> {
                SessionLatest panel = pane[0];
                View group = group(transcript[0]), summaryView = tagged(group, "tool-steps-summary");
                ListView list = steps(group);
                require(group == originalGroup[0] && summaryView instanceof TextView words
                                && prependedSummary.contentEquals(words.getText()) && expanded.contentEquals(words.getStateDescription())
                                && list != null && list.getCount() == COUNT + 1,
                        "The older adjacent tool joins the same expanded group");
                require(panel.topOf(group) - panel.scroll().getScrollY() == oldRelative[0]
                                && list.getFirstVisiblePosition() == oldStepPosition[0] + 1
                                && list.getChildAt(0) != null && list.getChildAt(0).getTop() == oldStepTop[0]
                                && reads.equals(List.of(100L)) && opened.size() == 1,
                        "Prepend keeps the outer group and the exact visible tool at their old viewport offsets"
                                + " (outer " + oldRelative[0] + " → " + (panel.topOf(group) - panel.scroll().getScrollY())
                                + ", step " + oldStepPosition[0] + " → " + list.getFirstVisiblePosition() + ", reads " + reads + ")");
            });
        } finally {
            onMain(test, () -> { if (sheet[0] != null) sheet[0].dismiss(); });
        }
    }

    private static void render(CodingTimeline timeline, SessionLatest pane, JSONArray items, JSONObject outcomes, boolean prepend) {
        CodingTimeline.Running running = CodingTimeline.Running.read(SESSION,
                fields("sessionId", SESSION, "activeRunId", RUN, "status", "SESSION_STATUS_RUNNING"), fields(), true);
        timeline.render(SESSION, items, outcomes, true, prepend, false, pane, ignored -> null, running);
    }

    private static JSONArray initial() {
        JSONArray items = new JSONArray();
        for (int i = 0; i < COUNT; i++) {
            String id = "tool-step-" + i;
            if (i == 0 || i == SELECTED) {
                items.put(item(id, 100 + i, "COMMAND_EXECUTION", "toolName", COMMAND, "status", "completed",
                        "output", i == 0 ? "First command preview" : "Last command preview", "outputSize", "72",
                        "outputTruncated", true, "outputBlobSha256", "turnitem:" + SESSION + ":" + id + ":out"));
            } else items.put(item(id, 100 + i, "TOOL_CALL", "toolName", "Read",
                    "status", i == COUNT - 1 ? "running" : "completed",
                    "output", "Output for tool " + i));
        }
        items.put(item("approval-row", 118, "RUNTIME_REQUEST", "requestId", REQUEST, "text", APPROVAL));
        items.put(item("protected-tool", 119, "TOOL_CALL", "requestId", REQUEST, "toolName", PROTECTED,
                "status", "completed", "output", "Protected output"));
        items.put(item("failed-tool", 120, "COMMAND_EXECUTION", "toolName", FAILURE, "status", "failed", "exitCode", 2,
                "output", "Fixture command failed"));
        for (int i = 0; i < 14; i++) {
            items.put(item("following-" + i, 121 + i, "ASSISTANT_MESSAGE", "text", "Later conversation message " + i));
        }
        return items;
    }

    private static JSONObject item(String id, int seq, String kind, Object... extras) {
        Object[] all = new Object[extras.length + 10];
        all[0] = "sessionId"; all[1] = SESSION; all[2] = "runId"; all[3] = RUN; all[4] = "itemId"; all[5] = id;
        all[6] = "seq"; all[7] = Integer.toString(seq); all[8] = "kind"; all[9] = "TURN_ITEM_KIND_" + kind;
        System.arraycopy(extras, 0, all, 10, extras.length);
        return fields(all);
    }

    private static View group(View root) { return find(root, view -> view instanceof CodingToolGroupView); }
    private static ListView steps(View root) { return (ListView) tagged(root, "tool-steps"); }
    private static View tagged(View root, String key) { return find(root, view -> key.equals(view.getTag())); }
    private static View childAt(ListView list, int position) {
        if (list == null || position < list.getFirstVisiblePosition() || position > list.getLastVisiblePosition()) return null;
        return list.getChildAt(position - list.getFirstVisiblePosition());
    }

    private static void click(View view, String label) {
        require(view != null && view.isEnabled() && view.performClick(), "Could not " + label);
    }

    private static View text(View root, String label) {
        return find(root, v -> v instanceof TextView t && label.contentEquals(t.getText()));
    }

    private static View contains(View root, String phrase) {
        return find(root, v -> v instanceof TextView t && t.getText().toString().contains(phrase));
    }

    private static View find(View root, Predicate<View> match) {
        if (root == null || !root.isShown()) return null;
        if (match.test(root)) return root;
        if (root instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View found = find(group.getChildAt(i), match);
            if (found != null) return found;
        }
        return null;
    }

    private static void drag(View target, int x, int y, int dy) {
        long down = SystemClock.uptimeMillis();
        motion(target, down, 0, MotionEvent.ACTION_DOWN, x, y);
        motion(target, down, 20, MotionEvent.ACTION_MOVE, x, y + dy / 2);
        motion(target, down, 40, MotionEvent.ACTION_MOVE, x, y + dy);
        motion(target, down, 45, MotionEvent.ACTION_CANCEL, x, y + dy);
    }

    private static void dragWithinGroup(SessionLatest panel, ListView list, HermeshUi ui) {
        int[] listAt = new int[2], panelAt = new int[2];
        list.getLocationInWindow(listAt);
        panel.getLocationInWindow(panelAt);
        drag(panel, listAt[0] - panelAt[0] + list.getWidth() / 2, listAt[1] - panelAt[1] + ui.dp(12), ui.dp(135));
    }

    private static void motion(View target, long start, int delay, int kind, int x, int y) {
        MotionEvent event = MotionEvent.obtain(start, start + delay, kind, x, y, 0);
        try { target.dispatchTouchEvent(event); } finally { event.recycle(); }
    }

    private static void await(Instrumentation test, BooleanSupplier ready, String phase) {
        long deadline = SystemClock.uptimeMillis() + 4_000;
        boolean[] readyNow = {false};
        do {
            onMain(test, () -> readyNow[0] = ready.getAsBoolean());
            if (readyNow[0]) return;
            SystemClock.sleep(30);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Coding tool groups: timed out mounting " + phase);
    }

    private static void require(boolean success, String message) {
        if (!success) throw new AssertionError("Coding tool groups: " + message);
    }
}
