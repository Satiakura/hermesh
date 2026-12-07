package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import static ai.hermesh.android.HerService.fields;

/** Drives the real scheduled run sheet with the daemon's transcript shape. */
final class HerRoutineStepsInstrumentation {
    private static final String MACHINE = "steps-machine", BOT = "steps-bot", TASK = "steps-task";
    private static final String NAME = "Morning run steps", RUN = "selected-run", OTHER = "different-run";
    private static final String PRIVATE = "synthetic-private-value";

    static void verify(Instrumentation test, Activity activity) throws Exception {
        JSONObject task = fields("id", TASK, "name", NAME);
        JSONObject bot = fields("id", BOT, "routines", new JSONArray().put(task));
        JSONObject machine = fields("machineId", MACHINE, "online", true);
        JSONObject snapshot = new JSONObject();
        JSONObject selected = fields("id", RUN, "outcome", "reported");
        JSONObject transcript = fields("run", selected, "transcript", transcript());
        JSONObject correct = HerRoutineRunDetails.project(transcript, RUN);
        require(!correct.has("transcript") && !correct.toString().contains(PRIVATE),
                "Only summaries enter UI state");
        JSONObject wrong = HerRoutineRunDetails.project(fields("run", fields("id", OTHER, "outcome", "reported"),
                "transcript", transcript()), OTHER);
        try {
            HerRoutineRunDetails.project(transcript, OTHER);
            throw new AssertionError("A response for another run must be rejected before projection");
        } catch (JSONException expected) {
            // Only an exact run can enter the screen projection.
        }
        JSONArray oversized = new JSONArray();
        for (int i = 0; i < HerRoutineRunDetails.MAX_STEPS + 10; i++) {
            oversized.put(fields("type", "task_end", "outcome", "interrupted"));
        }
        JSONObject limited = HerRoutineRunDetails.project(fields("run", selected, "transcript", oversized), RUN)
                .getJSONObject("run");
        require(limited.getBoolean("stepsLimited")
                        && limited.getJSONArray("steps").length() == HerRoutineRunDetails.MAX_STEPS,
                "Large historical runs respect the step display bound");

        HermeshUi ui = new HermeshUi(activity);
        HerService service = new HerService(ignored -> {});
        HerDeliveryPreview preview = new HerDeliveryPreview(activity, ui, service, () -> "");
        AtomicReference<HerWorkspacePanel> panel = new AtomicReference<>();
        AtomicReference<HerService.SettingsResult> request = new AtomicReference<>();
        AtomicInteger link = new AtomicInteger(1);
        String heading = ui.t("Steps", "步骤");
        try {
            test.runOnMainSync(() -> {
                HerWorkspacePanel sheet = new HerWorkspacePanel(activity, ui, service, machine, bot, snapshot,
                        (m, b, cue) -> { throw new AssertionError("Historical steps cannot send"); },
                        preview, service::readEarlierAgentSteps, service::agentHistoryConnected,
                        service::prepareRoutineStop, (m, b, type, routine, cursor, done) -> {
                            require(MACHINE.equals(m) && BOT.equals(b) && TASK.equals(routine),
                                    "Use the selected machine, assistant and routine");
                            switch (type) {
                                case ROUTINE -> done.complete(fields("routine", task), null);
                                case RUNS -> done.complete(fields("runs", new JSONArray().put(selected)), null);
                                case RUN -> {
                                    require(RUN.equals(cursor), "Request the selected historical run");
                                    request.set(done);
                                }
                                default -> throw new AssertionError("Unexpected read");
                            }
                        }, (m, b, r, run) -> null, service::prepareRoutineAction, new HerSharingConsent(activity, ui),
                        (m, b) -> {
                            int captured = link.get();
                            return () -> captured == link.get();
                        });
                panel.set(sheet);
                sheet.show();
                click(ui.t("Scheduled tasks", "定时任务"));
                click(NAME);
                click(ui.t("Reported", "已报告"));
                request.get().complete(wrong, null);
                require(find(heading) == null, "An unrelated run never displays steps");
                click(ui.t("Retry", "重试"));
                request.get().complete(correct, null);
                List<String> screen = visibleText();
                List<String> expected = List.of(heading, ui.t("Private reasoning", "私密思考"),
                        ui.t("Reasoning", "思考"), ui.t("Her wrote a note", "Her 写了一条备注"),
                        ui.t("Read · Completed", "读取 · 已完成"), ui.t("Search · Failed", "搜索 · 失败"),
                        ui.t("Edit · No recorded result", "编辑 · 没有结果记录"),
                        ui.t("The run failed here", "运行在此处失败"));
                int previous = -1;
                for (String row : expected) {
                    int next = screen.indexOf(row);
                    require(next > previous, "Historical step appears in transcript order: " + row);
                    previous = next;
                }
                require(screen.stream().noneMatch(text -> text.contains(PRIVATE))
                                && screen.stream().filter(expected.get(3)::equals).count() == 1,
                        "Never show secure content, user briefs, result text, or the repeated final report");
                link.incrementAndGet();
                sheet.update(machine, bot, snapshot);
                require(find(heading) == null, "Changing the native link hides the old projection");
            });
        } finally {
            test.runOnMainSync(() -> {
                if (panel.get() != null) panel.get().dismiss();
                preview.close();
                service.close();
            });
        }
    }

    private static JSONArray transcript() {
        return new JSONArray()
                .put(message("user", fields("type", "text", "text", PRIVATE + "-brief")))
                .put(message("assistant",
                        fields("type", "thinking", "redacted", true, "signature", PRIVATE + "-signature"),
                        fields("type", "thinking", "text", PRIVATE + "-thought"),
                        fields("type", "text", "text", PRIVATE + "-intermediate"),
                        fields("type", "tool_call", "id", "read-1", "name", "read",
                                "arguments", fields("path", PRIVATE + "-path")),
                        fields("type", "tool_call", "id", "search-1", "name", "call_tool",
                                "arguments", fields("name", "web_search", "query", PRIVATE + "-query")),
                        fields("type", "tool_call", "id", "edit-1", "name", "edit",
                                "arguments", fields("text", PRIVATE + "-edit"))))
                .put(result("read-1", "read-1", "read", false))
                .put(result("search-1", "search-1", "call_tool", true))
                .put(result("edit-1", "not-edit-1", "edit", false))
                .put(fields("type", "task_end", "outcome", "failed", "error", fields("message", PRIVATE + "-error")))
                .put(message("assistant", fields("type", "text", "text", PRIVATE + "-final-report")))
                .put(fields("type", "task_end", "outcome", "completed"));
    }

    private static JSONObject message(String role, JSONObject... parts) {
        JSONArray content = new JSONArray();
        for (JSONObject part : parts) content.put(part);
        return fields("type", "message", "message", fields("role", role, "content", content));
    }

    private static JSONObject result(String id, String inner, String name, boolean error) {
        return fields("type", "tool_result", "call_id", id, "result", fields("call_id", inner,
                "tool_name", name, "is_error", error, "content",
                new JSONArray().put(fields("type", "text", "text", PRIVATE + "-result"))));
    }

    private static void click(String label) {
        View view = find(label);
        while (view != null && !view.isClickable()) view = view.getParent() instanceof View parent ? parent : null;
        require(view != null && view.performClick(), "Missing action: " + label);
    }

    private static View find(String label) {
        List<View> roots = WindowInspector.getGlobalWindowViews();
        for (int i = roots.size() - 1; i >= 0; i--) {
            List<TextView> text = new ArrayList<>();
            collect(roots.get(i), text);
            for (TextView view : text) if (label.contentEquals(view.getText())) return view;
        }
        return null;
    }

    private static List<String> visibleText() {
        List<TextView> views = new ArrayList<>();
        for (View root : WindowInspector.getGlobalWindowViews()) collect(root, views);
        List<String> text = new ArrayList<>();
        for (TextView view : views) text.add(view.getText().toString());
        return text;
    }

    private static void collect(View view, List<TextView> result) {
        if (view instanceof TextView label) result.add(label);
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            collect(group.getChildAt(i), result);
        }
    }

    private static void require(boolean pass, String reason) {
        if (!pass) throw new AssertionError(reason);
    }
}
