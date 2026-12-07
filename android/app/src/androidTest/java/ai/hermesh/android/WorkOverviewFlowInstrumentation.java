package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static ai.hermesh.android.SessionModelInstrumentation.click;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Real Live Overview, with synchronized example snapshots and a fake session navigator. */
final class WorkOverviewFlowInstrumentation {
    private static final String TITLE = "Workspace flow fixture";

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        LinearLayout content = ui.column();
        AtomicReference<AlertDialog> dialog = new AtomicReference<>();
        AtomicReference<JSONObject> opened = new AtomicReference<>();
        WorkOverview overview = new WorkOverview(activity, ui, () -> {}, () -> {}, opened::set);
        String sender = "Fixture sender", east = "East computer", west = "West computer";
        String selectedSender = ui.t("Sessions through ", "经过此节点的会话：") + sender;
        String selectedWest = ui.t("Sessions through ", "经过此节点的会话：") + west;
        String count = east + " · 2" + ui.t(" unsettled sessions", " 个未结束会话") + " · 1" + ui.t(" in progress", " 个进行中");
        JSONObject running = session("s-running", "east", "fixture-sender", "Running task", "RUNNING");
        JSONObject waiting = session("s-waiting", "east", "fixture-sender", "Waiting task", "WAITING_INPUT");
        JSONObject finished = session("s-finished", "east", "fixture-sender", "Finished task", "IDLE");
        JSONObject archived = session("s-hidden", "east", "fixture-sender", "Archived task", "ARCHIVED");
        JSONObject shut = session("s-revoked", "west", "revoked", "Previous grant task", "CRASHED");
        JSONObject owned = session("s-owner", "west", "owner", "Owner’s task", "RUNNING");
        JSONObject start = world("trusted-owner", "trusted-device",
                new JSONArray().put(running).put(waiting).put(finished).put(archived).put(shut).put(owned).put(running));
        try {
            onMain(test, () -> {
                dialog.set(new AlertDialog.Builder(activity).setTitle(TITLE).setView(ui.scroll(content))
                        .setPositiveButton(android.R.string.ok, null).show());
                overview.render(content, start);
            });
            see(test, ui.t("Activity links", "工作链路"));
            View senderButton = waitFor(test, sender);
            onMain(test, () -> check(senderButton.getContentDescription() != null
                    && senderButton.getContentDescription().toString().contains("2" + ui.t(" unsettled sessions", " 个未结束会话")),
                    "Sender count was inaccessible or duplicate rows inflated it"));
            check(findVisible(test, "Revoked fixture") == null, "Revoked sender became a selectable map node");
            click(test, TITLE, sender);
            see(test, selectedSender);
            see(test, count);
            see(test, "Waiting task");
            see(test, "Finished task");
            see(test, ui.t("Showing sessions already loaded on this device.", "仅显示此设备已加载的会话。"));
            check(findVisible(test, "Owner’s task") == null && findVisible(test, "Archived task") == null,
                    "Sender selection included a different sender or archived session");
            click(test, TITLE, "Waiting task");
            check(opened.get() == waiting, "The route did not open the exact current session row");

            click(test, TITLE, ui.t("Show all links", "显示全部链路"));
            check(findVisible(test, selectedSender) == null, "Show all did not clear the selected node");
            click(test, TITLE, west);
            see(test, selectedWest);
            see(test, "Owner’s task");
            check(findVisible(test, count) == null && findVisible(test, "Running task") == null,
                    "The machine drill-down leaked a different machine");
            click(test, TITLE, west);
            check(findVisible(test, selectedWest) == null, "Tapping the same node twice did not go back");

            click(test, TITLE, sender);
            View stale = waitFor(test, "Waiting task");
            JSONObject revised = world("trusted-owner", "trusted-device", new JSONArray()
                    .put(session("s-waiting-next", "east", "fixture-sender", "New waiting task", "WAITING_INPUT"))
                    .put(running).put(owned).put(running));
            onMain(test, () -> overview.render(content, revised));
            see(test, "New waiting task");
            check(findVisible(test, "Waiting task") == null, "A same-count world update left stale rows visible");
            onMain(test, stale::performClick);
            check(opened.get() == waiting, "An obsolete row triggered navigation after a world update");

            View previousWorkspace = waitFor(test, "New waiting task");
            onMain(test, () -> overview.render(content, world("trusted-owner", "another-device", new JSONArray().put(running))));
            see(test, sender);
            check(findVisible(test, selectedSender) == null, "Selection crossed trusted devices");
            onMain(test, previousWorkspace::performClick);
            check(opened.get() == waiting, "A row captured under a different trusted device still opened");

            JSONArray many = new JSONArray();
            for (int i = 1; i <= 8; i++) many.put(object("clientId", "extra-" + i, "label", "Extra sender " + i));
            JSONObject wider = world("trusted-other", "another-device", new JSONArray());
            try { wider.put("clients", many); } catch (org.json.JSONException impossible) { throw new AssertionError(impossible); }
            onMain(test, () -> overview.render(content, wider));
            click(test, TITLE, "3" + ui.t(" more senders", " 个其他来源"));
            click(test, ui.t("More links", "更多链路"), "Extra sender 8\n0" + ui.t(" unsettled sessions", " 个未结束会话"));
            see(test, ui.t("Sessions through ", "经过此节点的会话：") + "Extra sender 8");
            see(test, ui.t("No sessions yet.", "暂无会话。"));
        } finally {
            onMain(test, () -> {
                overview.close();
                if (dialog.get() != null) dialog.get().dismiss();
            });
        }
    }

    private static JSONObject world(String owner, String device, JSONArray sessions) {
        return object("status", object("ownerId", owner, "deviceKeyId", device, "relayConnected", true),
                "sessions", sessions, "hasEarlierSessions", true,
                "clients", new JSONArray()
                        .put(object("clientId", "fixture-sender", "label", "Fixture sender"))
                        .put(object("clientId", "revoked", "label", "Revoked fixture", "revoked", true)),
                "machines", new JSONArray()
                        .put(object("machineId", "east", "machineName", "East computer", "online", true))
                        .put(object("machineId", "west", "machineName", "West computer", "online", false)));
    }

    private static JSONObject session(String id, String machine, String client, String title, String state) {
        return object("sessionId", id, "machineId", machine, "createdBy", client, "title", title,
                "status", "SESSION_STATUS_" + state, "agent", "codex", "projectId", "fixture",
                "updatedAt", "2026-01-01T10:00:00Z");
    }

    private static JSONObject object(Object... entries) {
        Map<String, Object> values = new LinkedHashMap<>();
        for (int i = 0; i < entries.length; i += 2) values.put((String) entries[i], entries[i + 1]);
        return new JSONObject(values);
    }

    private static void see(Instrumentation test, String label) { waitFor(test, label); }

    private static View waitFor(Instrumentation test, String label) {
        long deadline = SystemClock.uptimeMillis() + 4_000;
        View node;
        while ((node = findVisible(test, label)) == null) {
            check(SystemClock.uptimeMillis() < deadline, "Could not see “" + label + "”");
            SystemClock.sleep(35);
        }
        return node;
    }

    private static View findVisible(Instrumentation test, String label) {
        AtomicReference<View> result = new AtomicReference<>();
        onMain(test, () -> result.set(WindowInspector.getGlobalWindowViews().stream()
                .filter(w -> w.hasWindowFocus() && find(w, TITLE) != null)
                .map(w -> find(w, label)).filter(v -> v != null).findFirst().orElse(null)));
        return result.get();
    }

    private static View find(View root, String label) {
        if (root.getVisibility() != View.VISIBLE) return null;
        if (root instanceof TextView view && label.contentEquals(view.getText())) return view;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = find(group.getChildAt(i), label);
                if (child != null) return child;
            }
        }
        return null;
    }

    private static void check(boolean condition, String problem) {
        if (!condition) throw new AssertionError("Workspace activity links: " + problem);
    }
}
