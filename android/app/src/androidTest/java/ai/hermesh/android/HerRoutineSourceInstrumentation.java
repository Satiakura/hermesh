package ai.hermesh.android;

import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

final class HerRoutineSourceInstrumentation {
    private static final String MACHINE = "source-machine", BOT = "source-bot", ROUTINE = "old-task";
    private static final String RUN = "exact-old-run", NAME = "Archive report", REPORT = "The exact retained report.";

    static void verify(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        HerService service = new HerService(ignored -> {});
        HerChatGptAuth auth = new HerChatGptAuth(activity, ui, target -> false, () -> {});
        HerDeliveryPreview preview = new HerDeliveryPreview(activity, ui, service, () -> "fixture-owner");
        HerEnvironment environment = new HerEnvironment(activity, ui, service,
                (m, b, cue) -> { throw new AssertionError("Viewing a run does not draft"); },
                preview, null, auth, (m, b, routine, run) -> null, intent -> {});
        JSONObject machine = HerService.fields("machineId", MACHINE, "online", true);
        JSONObject before = state("native-before");
        JSONObject accepted = HerService.projectRoutineSourceRun(HerService.fields("routine_name", NAME,
                "routine_deleted", true, "transcript", new JSONArray().put("private steps"),
                "run", HerService.fields("id", RUN, "outcome", "reported", "report", REPORT)), RUN);
        require(!accepted.has("transcript"), "The routine source response does not retain the private log");
        HerPage.RoutineAnchor linked = HerPage.routineAnchor(before, MACHINE, BOT, ROUTINE, RUN);
        require(linked != null && linked.row().equals("delivery") && linked.source().name().equals(NAME)
                        && HerPage.routineAnchor(before, MACHINE, BOT, ROUTINE, "mismatched-run") == null
                        && HerPage.routineAnchor(before, MACHINE, BOT, ROUTINE, "duplicated-run") == null
                        && HerPage.routineAnchor(before, MACHINE, BOT, ROUTINE, "failed-run") == null,
                "Only one uniquely paired and acknowledged message supplies a source");
        String details = ui.t("Run details", "运行详情");
        String retry = ui.t("Retry", "重试");
        String chipLabel = NAME + "  ›";
        Source source = new Source();
        AtomicReference<Dialog> chat = new AtomicReference<>();
        try {
            test.runOnMainSync(() -> {
                Dialog parent = new Dialog(activity);
                chat.set(parent);
                LinearLayout transcript = ui.column();
                ui.add(transcript, HerPage.routineSourceChip(ui, linked.source(),
                        () -> require(environment.showScheduledRun(machine, "", before, linked.source().routine(),
                                linked.source().run(), linked.source().name(), source),
                                "A source opens an exact run without a live routine row")),
                        HermeshUi.WRAP, HermeshUi.WRAP);
                parent.setContentView(transcript);
                parent.show();
                click(chipLabel);
                require(find(details) != null && source.reads == 1, "Opening requests only the captured run");
                source.pending.complete(reply("wrong-run", "A different report."), null);
                require(find("A different report.") == null, "An unrelated run is never displayed");
                click(retry);
                require(source.reads == 2, "Retry uses the same bound source");
                source.pending.complete(accepted, null);
                require(find(REPORT) != null && find(ui.t("Scheduled task: " + NAME + " (Deleted)",
                        "定时任务：" + NAME + "（已删除）")) != null, "Show the host's retained report and deletion state");
                click(ui.t("Back", "返回"));
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(find(details) == null && find(chipLabel) != null,
                        "Back returns to the originating conversation without opening the task list");
                click(chipLabel);
                environment.update(machine, "", state("native-after"));
                source.pending.complete(accepted, null);
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(find(details) == null && find(REPORT) == null,
                        "Changing the native conversation prevents a late report from appearing");
                source.current = false;
                require(!environment.showScheduledRun(machine, "", before, ROUTINE, RUN, NAME, source)
                                && source.reads == 3,
                        "An expired source cannot reopen or fetch the run");
            });
        } finally {
            test.runOnMainSync(() -> {
                environment.dismiss();
                if (chat.get() != null) chat.get().dismiss();
                preview.close();
                auth.close();
                service.close();
            });
        }
    }

    private static JSONObject state(String session) {
        JSONArray items = new JSONArray()
                .put(mail("mismatched-run")).put(call("mismatched")).put(result("mismatched", "other", false))
                .put(HerService.fields("type", "task_end"))
                .put(mail("duplicated-run")).put(call("duplicated"))
                .put(result("duplicated", "duplicated", false)).put(result("duplicated", "duplicated", false))
                .put(HerService.fields("type", "task_end"))
                .put(mail("failed-run")).put(call("failed")).put(result("failed", "failed", true))
                .put(HerService.fields("type", "task_end"))
                .put(mail(RUN)).put(call("delivery")).put(result("delivery", "delivery", false));
        return HerService.fields("machineId", MACHINE, "sessionId", "", "conversation", "", "online", true,
                "bot", HerService.fields("id", BOT, "default", true, "routines", new JSONArray()),
                "snapshot", HerService.fields("session", HerService.fields("session_id", session),
                        "transcript", HerService.fields("items", items)));
    }

    private static JSONObject mail(String run) {
        return HerService.fields("type", "message", "message_id", "mail-" + run,
                "mail", HerService.fields("kind", "routine", "routine_id", ROUTINE,
                        "from", HerService.fields("id", run, "name", NAME)),
                "message", HerService.fields("role", "user"));
    }

    private static JSONObject call(String id) {
        return HerService.fields("type", "message", "message_id", "assistant-" + id,
                "message", HerService.fields("role", "assistant", "content", new JSONArray().put(
                        HerService.fields("type", "tool_call", "name", "send_to_user", "id", id,
                                "arguments", HerService.fields("text", REPORT)))));
    }

    private static JSONObject result(String outer, String inner, boolean failed) {
        return HerService.fields("type", "tool_result", "call_id", outer, "result",
                HerService.fields("call_id", inner, "tool_name", "send_to_user", "is_error", failed));
    }

    private static JSONObject reply(String run, String report) {
        return HerService.fields("routineName", NAME, "routineDeleted", true,
                "run", HerService.fields("id", run, "outcome", "reported", "report", report));
    }

    private static final class Source implements HerWorkspacePanel.RoutineSourceRead {
        boolean current = true;
        int reads;
        HerService.SettingsResult pending;
        @Override public boolean current() { return current; }
        @Override public void read(HerService.SettingsResult complete) {
            reads++;
            pending = complete;
        }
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
        if (view instanceof TextView label && text.contentEquals(label.getText())) return view;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View found = find(group.getChildAt(i), text);
            if (found != null) return found;
        }
        return null;
    }

    private static void click(String label) {
        View found = find(label);
        while (found != null && !found.isClickable()) found = found.getParent() instanceof View parent ? parent : null;
        require(found != null && found.performClick(), "Action missing: " + label);
    }

    private static void require(boolean pass, String message) {
        if (!pass) throw new AssertionError(message);
    }
}
