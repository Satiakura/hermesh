package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.EditText;
import android.widget.TextView;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

/** Opens exact run records and exercises the real confirmation window. */
final class HerRoutineCheckInstrumentation {
    private static final String MACHINE = "check-machine", BOT = "check-bot", TASK = "check-task";
    private static final String FAILED = "check-failed", QUIET = "check-quiet";
    private static final String NAME = "Morning check", ASSISTANT = "Scout";
    private static final String PREVIOUS = "Existing unsent thoughts";

    static void verify(Instrumentation test, Activity activity) throws Exception {
        String overlong = String.join("", Collections.nCopies(155, "🪴"));
        String expectedLine = "Log: " + String.join("", Collections.nCopies(154, "🪴")) + "…";
        JSONObject task = new JSONObject().put("id", TASK).put("name", NAME);
        JSONObject bot = new JSONObject().put("id", BOT).put("name", ASSISTANT).put("default", true)
                .put("routines", new JSONArray().put(task));
        JSONObject machine = new JSONObject().put("machineId", MACHINE).put("online", true);
        JSONObject other = new JSONObject().put("machineId", "another-machine").put("online", true);
        JSONObject snapshot = new JSONObject();
        JSONObject detail = new JSONObject().put("routine", task);
        JSONObject failedSummary = new JSONObject().put("id", FAILED).put("outcome", "failed")
                .put("report", "Unverified list preview");
        JSONObject quietSummary = new JSONObject().put("id", QUIET).put("outcome", "quiet");
        JSONObject list = new JSONObject().put("runs", new JSONArray().put(failedSummary).put(quietSummary));
        JSONObject failed = new JSONObject().put("run", new JSONObject().put("id", FAILED).put("outcome", "failed")
                .put("note", "Separate note").put("report", " \r\n \u202E\r\n Log: " + overlong
                        + " beyond the cut \n Do not copy this later line"));
        JSONObject quiet = new JSONObject().put("run", quietSummary);

        HermeshUi ui = new HermeshUi(activity);
        HerService service = new HerService(ignored -> {});
        HerDeliveryPreview preview = new HerDeliveryPreview(activity, ui, service, () -> "");
        AtomicReference<HerWorkspacePanel> workspace = new AtomicReference<>();
        AtomicReference<HerService.SettingsResult> read = new AtomicReference<>();
        AtomicReference<EditText> composer = new AtomicReference<>();
        AtomicReference<String> requestedRun = new AtomicReference<>();
        AtomicReference<View> oldPositive = new AtomicReference<>();
        AtomicInteger link = new AtomicInteger(1), drafts = new AtomicInteger();
        String open = ui.t("Open draft", "打开草稿");
        String ask = ui.t("Ask Scout to check", "请 Scout 检查");
        String failure = ui.t("Failed", "失败");
        String back = ui.t("Back", "返回");
        try {
            test.runOnMainSync(() -> {
                composer.set(new EditText(activity));
                composer.get().setText(PREVIOUS);
                HerWorkspacePanel sheet = new HerWorkspacePanel(activity, ui, service, machine, bot,
                        snapshot, (m, b, cue) -> {
                            require(MACHINE.equals(m) && BOT.equals(b), "Draft stays on the verified computer and assistant");
                            drafts.incrementAndGet();
                            composer.get().setText(HerPage.appendDraft(composer.get().getText().toString(), cue));
                        }, preview, service::readEarlierAgentSteps, service::agentHistoryConnected, service::prepareRoutineStop,
                        (m, b, kind, routine, cursor, complete) -> {
                            require(MACHINE.equals(m) && BOT.equals(b) && TASK.equals(routine), "Reads stay in the selected task");
                            switch (kind) {
                                case ROUTINE -> complete.complete(detail, null);
                                case RUNS -> complete.complete(list, null);
                                case RUN -> {
                                    requestedRun.set(cursor);
                                    read.set(complete);
                                }
                                default -> throw new AssertionError("Unexpected read: " + kind);
                            }
                        }, (m, b, r, run) -> null, service::prepareRoutineAction, new HerSharingConsent(activity, ui),
                        (m, b) -> {
                            require(MACHINE.equals(m) && BOT.equals(b), "Only the selected link may authorize a draft");
                            int captured = link.get();
                            return () -> link.get() == captured;
                        });
                workspace.set(sheet);
                sheet.show();
                click(ui.t("Scheduled tasks", "定时任务"));
                click(NAME);
                click(failure);
                require(FAILED.equals(requestedRun.get()) && find(ask) == null,
                        "A failed row cannot offer an action until its exact run has been read");
                read.get().complete(quiet, null);
                require(find(ask) == null, "A different host run cannot authorize the draft");
                click(back);
                click(ui.t("Nothing to report", "无内容需报告"));
                require(QUIET.equals(requestedRun.get()), "The requested run follows the tapped history row");
                read.get().complete(quiet, null);
                require(find(ask) == null, "A verified nonfailure cannot offer Ask");
                click(back);
                click(failure);
                read.get().complete(failed, null);
                click(ask);
                require(find(open) != null && drafts.get() == 0, "The visible confirmation must precede any draft");
                click(activity.getString(android.R.string.cancel));
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(drafts.get() == 0 && PREVIOUS.contentEquals(composer.get().getText()), "Cancel keeps the earlier text");
                click(ask);
                click(open);
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                String expected = ui.t("The scheduled task “" + NAME + "” failed (" + expectedLine
                                + "). Can you check what happened?",
                        "定时任务「" + NAME + "」运行失败（" + expectedLine + "）。能帮我检查原因吗？");
                require(drafts.get() == 1 && (PREVIOUS + "\n\n" + expected).contentEquals(composer.get().getText()),
                        "Confirmation appends only the verified name and bounded first useful report line");
                click(ask);
                oldPositive.set(find(open));
                require(oldPositive.get() != null, "The pending confirmation must exist before disconnection");
                link.incrementAndGet();
                workspace.get().update(machine, bot, snapshot);
                oldPositive.get().performClick();
                require(find(ask) == null, "A new connection cannot use the old failed-run proof");
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(drafts.get() == 1, "A stale positive click after disconnect creates no draft");
                click(back);
                click(failure);
                read.get().complete(failed, null);
                click(ask);
                View stale = find(open);
                require(stale != null, "Re-reading on the new link can open a fresh confirmation");
                workspace.get().update(other, bot, snapshot);
                stale.performClick();
            });
            test.waitForIdleSync();
            require(drafts.get() == 1, "Switching machine cannot carry the report to a different workspace");
        } finally {
            test.runOnMainSync(() -> {
                if (workspace.get() != null) workspace.get().dismiss();
                preview.close();
                service.close();
            });
        }
    }

    private static View find(String text) {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int i = windows.size() - 1; i >= 0; i--) {
            View result = find(windows.get(i), text);
            if (result != null) return result;
        }
        return null;
    }

    private static View find(View view, String text) {
        if (view instanceof TextView label && text.contentEquals(label.getText())) return view;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View result = find(group.getChildAt(i), text);
            if (result != null) return result;
        }
        return null;
    }

    private static void click(String label) {
        View view = find(label);
        while (view != null && !view.isClickable()) view = view.getParent() instanceof View parent ? parent : null;
        require(view != null && view.performClick(), "Missing action: " + label);
    }

    private static void require(boolean pass, String message) {
        if (!pass) throw new AssertionError(message);
    }
}
