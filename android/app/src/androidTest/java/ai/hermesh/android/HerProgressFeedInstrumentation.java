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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static ai.hermesh.android.SessionModelInstrumentation.onMain;

final class HerProgressFeedInstrumentation {
    private static final String REVIEW = "Review documentation", FAILED = "Summarize feedback";
    private static final String NEW = "Draft release notes", OLD = "Compile summaries";
    private static final String DONE = "Organize meeting notes", FALLBACK = "Sort bookmarks";
    private static final String UNVERIFIED = "Sketch a proposal";
    private static final long TIME = 1_730_000_000_000L;

    static void run(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        HerService service = new HerService(ignored -> { });
        HerDeliveryPreview preview = new HerDeliveryPreview(activity, ui, service, () -> "");
        JSONObject machine = HerService.fields("machineId", "m_abcdefghijklmnopqrstuvwx", "online", true);
        JSONObject bot = HerService.fields("id", "her-progress-fixture");
        JSONObject waiting = agent("review", REVIEW, "running", TIME + 900, "The delegated review result.");
        waiting.put("active_task", HerService.fields(
                "task_id", "t1", "approvals", new JSONArray().put(HerService.fields(
                        "call_id", "approval-fixture", "args", "private tool input"))));
        JSONObject wire = snapshot("original-her",
                agent("new", NEW, "running", TIME + 700, "Drafting."),
                agent("done", DONE, "completed", TIME + 400, "The notes were organized."),
                agent("failure", FAILED, "failed", TIME + 800, "Earlier note."),
                waiting,
                agent("old", OLD, "running", TIME + 600, "Compiling."),
                agent("unsorted", FALLBACK, "running", "later than everything", "Looking."),
                agent("untrusted", UNVERIFIED, "running", TIME * 10, "Still working."),
                agent("dup", "Ambiguous copy A", "running", TIME + 950, "Never link."),
                agent("dup", "Ambiguous copy B", "completed", TIME + 920, "Never link."));
        HerAgentRecords.install(wire);
        JSONObject first = HerAgentRecords.displaySnapshot(wire);
        HerService.reduce(wire, HerService.fields("seq", 60, "type", "agent_event", "agent_id", "review",
                "event", HerService.fields("seq", 21, "type", "approval_resolved", "call_id", "approval-fixture")));
        JSONObject resumed = HerAgentRecords.displaySnapshot(wire);
        JSONObject other = snapshot("different-her", agent("review", REVIEW, "completed", TIME,
                "Only the replacement conversation has this report."));
        HerAgentRecords.install(other);
        JSONObject replacement = HerAgentRecords.displaySnapshot(other);
        AtomicReference<HerWorkspacePanel> panel = new AtomicReference<>();
        String title = ui.t("Workspace details", "工作区详情");
        String progress = ui.t("Progress", "进度"), attention = ui.t("Needs you", "需要你处理");
        String now = ui.t("Now", "正在进行"), earlier = ui.t("Earlier", "较早工作");
        try {
            onMain(test, () -> {
                HerWorkspacePanel sheet = new HerWorkspacePanel(activity, ui, service, machine, bot, first,
                        (m, b, cue) -> { throw new AssertionError("Progress must not send a message"); }, preview,
                        (m, b, session, a, cursor, cb) -> { throw new AssertionError("Progress must not fetch records just to render"); },
                        (m, b, session) -> false);
                panel.set(sheet);
                sheet.show();
            });
            awaitTitle(test, title);
            onMain(test, () -> {
                View window = root(title);
                find(window, progress).performClick();
                verifyOrder(window, attention, REVIEW, FAILED, now, NEW, OLD, UNVERIFIED, FALLBACK, earlier, DONE);
                require(find(window, attention).isAccessibilityHeading(), "Needs-you group is an accessibility heading");
                require(find(window, "Ambiguous copy A") == null && find(window, "Ambiguous copy B") == null
                                && find(window, "private tool input") == null,
                        "Ambiguous IDs and hidden tool data do not enter the feed");
                require(!row(first, "unsorted").has("updated_ms") && !row(first, "untrusted").has("updated_ms"),
                        "Missing or untrusted timestamps never become visible recency");
                panel.get().update(machine, bot, resumed);
                verifyOrder(window, attention, FAILED, now, REVIEW, NEW, OLD, UNVERIFIED, FALLBACK, earlier, DONE);
                require((REVIEW + ", " + ui.t("In progress", "进行中")).contentEquals(
                                find(window, REVIEW).getContentDescription()),
                        "The live review row carries its changed state");
                View stale = find(window, REVIEW);
                panel.get().update(machine, bot, replacement);
                require(stale.performClick() && find(window, earlier) != null && find(window, now) == null
                                && find(window, attention) == null,
                        "The old card cannot open the same ID in a different conversation");
                require(find(window, REVIEW).performClick() && find(window, earlier) == null
                                && find(window, "Only the replacement conversation has this report.") != null,
                        "The current card opens the exact displayed delegated record");
            });
        } finally {
            onMain(test, () -> {
                if (panel.get() != null) panel.get().dismiss();
                preview.close();
                service.close();
            });
        }
    }

    private static JSONObject agent(String id, String title, String status, Object updated, String words) {
        JSONObject message = HerService.fields("type", "message", "message_id", "text-" + id,
                "message", HerService.fields("role", "assistant", "content",
                        new JSONArray().put(HerService.fields("type", "text", "text", words))));
        return HerService.fields("agent_id", id, "description", title, "status", status, "since", updated,
                "transcript", HerService.fields("items", new JSONArray().put(message)));
    }

    private static JSONObject snapshot(String session, JSONObject... agents) {
        return HerService.fields("session", HerService.fields("session_id", session), "agents", new JSONArray(List.of(agents)));
    }

    private static JSONObject row(JSONObject snapshot, String id) {
        JSONArray agents = snapshot.optJSONArray("agents");
        for (int i = 0; i < agents.length(); i++) {
            JSONObject row = agents.optJSONObject(i);
            if (id.equals(row.opt("agent_id"))) return row;
        }
        throw new AssertionError("Missing projected agent " + id);
    }

    private static void awaitTitle(Instrumentation test, String title) {
        long deadline = SystemClock.uptimeMillis() + 4_000;
        do {
            boolean[] ready = {false};
            onMain(test, () -> ready[0] = root(title) != null);
            if (ready[0]) return;
            SystemClock.sleep(30);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Her progress fixture did not open the workspace details");
    }

    private static View root(String title) {
        return WindowInspector.getGlobalWindowViews().stream()
                .filter(window -> window.hasWindowFocus() && find(window, title) != null).findFirst().orElse(null);
    }

    private static View find(View view, String wanted) {
        if (view instanceof TextView t && wanted.contentEquals(t.getText())) return t;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = find(group.getChildAt(i), wanted);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void verifyOrder(View root, String... labels) {
        List<String> text = new ArrayList<>();
        collect(root, text);
        int seen = -1;
        for (String label : labels) {
            int at = text.indexOf(label);
            require(at > seen && at >= 0, "Wrong progress order: " + label + " in " + text);
            seen = at;
        }
    }

    private static void collect(View view, List<String> text) {
        if (view instanceof TextView t) text.add(t.getText().toString());
        if (view instanceof ViewGroup group)
            for (int i = 0; i < group.getChildCount(); i++) collect(group.getChildAt(i), text);
    }

    private static void require(boolean result, String message) {
        if (!result) throw new AssertionError("Her progress feed: " + message);
    }
}
