package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.text.Spanned;
import android.text.style.ClickableSpan;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.Button;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Predicate;

final class SessionBackgroundTasksInstrumentation {
    private static final String OWNER = "owner-fixture";
    private static final String DEVICE = "device-fixture";
    private static final String SESSION = "s_background_fixture";
    private static final String MACHINE = "m_background_fixture";
    private static final String TITLE = "Index fixture sources";
    private static final String FOREIGN_TITLE = "Other session task";
    private static final String RAW_COMMAND = "fixture-private-command-field";

    static void run(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        SessionBackgroundTasks controller = new SessionBackgroundTasks(activity, ui, ignored -> false,
                (target, provider, complete) -> { throw new AssertionError("Read-only task lookup contacted the stop RPC."); });
        JSONObject session = new JSONObject(Map.of("sessionId", SESSION, "machineId", MACHINE, "agent", "codex"));
        JSONObject wrongMachine = new JSONObject(session.toString()).put("machineId", "wrong");
        JSONObject her = new JSONObject(session.toString()).put("agent", "her");
        JSONObject foreign = task("other", "other", FOREIGN_TITLE, "RUNNING", "");
        JSONObject commandTitle = task("second", SESSION, RAW_COMMAND, "STOPPED", "");
        JSONObject running = task("main", SESSION, TITLE, "RUNNING",
                "\u001b[31mfirst fixture line\u001b[0m\r\n"
                + "\u001b]8;;https://fixture.invalid/hidden-target\u0007plain https://fixture.invalid/view\u001b]8;;\u0007");
        JSONObject working = projection(session, running, foreign, commandTitle);
        JSONObject completed = task("main", SESSION, TITLE, "COMPLETED",
                "earlier omitted line\n" + "older line\n".repeat(2800) + "fixture finished");
        JSONObject settled = projection(session, completed, commandTitle);
        String listTitle = ui.t("Background tasks", "后台任务");
        String detailsTitle = ui.t("Task details", "任务详情");

        try {
            SessionModelInstrumentation.onMain(test, () -> {
                controller.update(OWNER, "", session, working);
                require(!controller.available(), "Unbound workspace exposed background task data.");
                controller.update(OWNER, DEVICE, wrongMachine, working);
                require(!controller.available(), "A projection from another machine was shown.");
                controller.update(OWNER, DEVICE, her, working);
                require(!controller.available(), "Her projection was treated as a coding session.");
                controller.update(OWNER, DEVICE, session, projection(session, foreign));
                require(!controller.available(), "A task from another session made the panel available.");
                controller.update(OWNER, DEVICE, session, working);
                require(controller.available(), "The coding session's recorded tasks were not recognized.");
                controller.show();
            });
            visible(test, listTitle, value -> value.equals(TITLE));
            SessionModelInstrumentation.onMain(test, () -> require(findDialogText(listTitle,
                    value -> value.equals(FOREIGN_TITLE) || value.equals(RAW_COMMAND)) == null,
                    "The panel displayed another session's task or the raw command field."));
            SessionModelInstrumentation.click(test, listTitle, TITLE);
            CharSequence plain = visible(test, detailsTitle, value -> value.contains("first fixture line"));
            require(plain.toString().equals("first fixture line\nplain https://fixture.invalid/view")
                            && (!(plain instanceof Spanned spans)
                                || spans.getSpans(0, plain.length(), ClickableSpan.class).length == 0),
                    "Terminal controls or an active link escaped into the literal task output.");

            SessionModelInstrumentation.onMain(test, () -> controller.update(OWNER, DEVICE, session, settled));
            CharSequence output = visible(test, detailsTitle, value -> value.endsWith("fixture finished"));
            visible(test, detailsTitle, value -> value.equals(ui.t("Command · Completed", "命令 · 已完成")));
            visible(test, detailsTitle, value -> value.equals(ui.t("Earlier output is omitted.", "更早的输出已省略。")));
            require(output.length() <= 24_000 && !output.toString().contains("earlier omitted line"),
                    "Updated task output was not bounded to a recent excerpt.");

            backToList(test, ui, TITLE, "updated output");
            SessionModelInstrumentation.click(test, listTitle, TITLE);
            SessionModelInstrumentation.onMain(test, () -> {
                controller.update("another-owner", "another-device", session, settled);
                require(!controller.available(), "The same cached projection was accepted after workspace switch.");
                controller.show();
            });
            test.waitForIdleSync();
            SessionModelInstrumentation.onMain(test, () -> require(findDialogText(detailsTitle, value -> true) == null,
                    "A task detail remained visible in another workspace."));
        } finally {
            SessionModelInstrumentation.onMain(test, controller::dismiss);
        }
        stopOne(test, activity, ui);
    }

    private static void stopOne(Instrumentation test, Activity activity, HermeshUi ui) throws Exception {
        String list = ui.t("Background tasks", "后台任务"), detail = ui.t("Task details", "任务详情");
        String stop = ui.t("Stop task", "停止任务");
        String confirm = ui.t("Stop this background task?", "停止这个后台任务？");
        String started = "2026-12-04T11:00:00Z", providerID = "provider-fixture";
        JSONObject session = new JSONObject(Map.of("sessionId", SESSION, "machineId", MACHINE,
                "agent", "codex", "status", "SESSION_STATUS_IDLE"));
        JSONObject daemon = task("main", SESSION, TITLE, "RUNNING", "fixture remains open")
                .put("runId", "run-source").put("itemId", "item-source").put("startedAt", started)
                .put("stopScope", "BACKGROUND_TASK_STOP_SCOPE_SINGLE");
        JSONObject sibling = new JSONObject(daemon.toString()).put("taskId", "second")
                .put("title", "Independent sibling fixture").put("stopScope", "BACKGROUND_TASK_STOP_SCOPE_SESSION");
        JSONObject replacement = new JSONObject(daemon.toString()).put("startedAt", "2026-12-04T11:01:00Z");
        JSONObject finished = new JSONObject(daemon.toString()).put("status", "BACKGROUND_TASK_STATUS_STOPPED");
        JSONObject exactEcho = new JSONObject(Map.of("machineId", MACHINE, "sessionId", SESSION,
                "taskId", "main", "runId", "run-source", "itemId", "item-source", "startedAt", started,
                "providerSessionId", providerID));
        AtomicBoolean foreground = new AtomicBoolean(true);
        AtomicReference<BiConsumer<JSONObject, String>> checking = new AtomicReference<>();
        AtomicReference<BiConsumer<JSONObject, String>> stopping = new AtomicReference<>();
        SessionBackgroundTasks controller = new SessionBackgroundTasks(activity, ui, ignored -> foreground.get(),
                (target, provider, complete) -> {
                    require(OWNER.equals(target.owner()) && DEVICE.equals(target.device()) && MACHINE.equals(target.machine())
                            && SESSION.equals(target.session()) && "main".equals(target.task()) && "run-source".equals(target.run())
                            && "item-source".equals(target.item()), "Stop RPC targeted a different background task.");
                    if (provider.isEmpty()) {
                        require(checking.compareAndSet(null, complete), "Repeated the read-only stop check.");
                    } else {
                        require(started.equals(target.startedAt()) && providerID.equals(provider)
                                && stopping.compareAndSet(null, complete), "Did not stop the exact checked task once.");
                    }
                });
        try {
            SessionModelInstrumentation.onMain(test, () -> {
                controller.update(OWNER, DEVICE, session, projection(session, daemon, sibling));
                controller.show();
            });
            SessionModelInstrumentation.click(test, list, "Independent sibling fixture");
            SessionModelInstrumentation.onMain(test, () -> {
                require(checking.get() == null && findDialogText(detail, stop::equals) == null,
                        "Session-scoped task exposed individual Stop.");
            });
            backToList(test, ui, "Independent sibling fixture", "session-scoped sibling");
            SessionModelInstrumentation.click(test, list, TITLE);
            SessionModelInstrumentation.onMain(test, () -> {
                require(checking.get() != null && findDialogText(detail, stop::equals) == null,
                        "Stop appeared before a live checked target.");
                checking.getAndSet(null).accept(exactEcho, null);
            });
            SessionModelInstrumentation.click(test, detail, stop);
            require(stopping.get() == null, "Opening confirmation already stopped the task.");
            SessionModelInstrumentation.click(test, confirm, activity.getString(android.R.string.cancel));
            require(stopping.get() == null, "Cancelling confirmation stopped the task.");

            SessionModelInstrumentation.click(test, detail, stop);
            SessionModelInstrumentation.onMain(test, () -> {
                controller.update(OWNER, DEVICE, session, projection(session, replacement, sibling));
                require(stopping.get() == null && checking.get() != null, "A replacement task bypassed fresh check.");
                checking.getAndSet(null).accept(exactEcho, null);
            });
            test.waitForIdleSync();
            SessionModelInstrumentation.onMain(test, () -> {
                require(findDialogText(confirm, ignored -> true) == null && findDialogText(detail, stop::equals) == null,
                        "A stale confirmation or wrong start time exposed Stop.");
                foreground.set(false);
                controller.refreshActions();
                controller.update(OWNER, DEVICE, session, projection(session, daemon, sibling));
                require(checking.get() == null, "A background Activity started a check.");
                foreground.set(true);
                controller.refreshActions();
                checking.getAndSet(null).accept(exactEcho, null);
            });
            SessionModelInstrumentation.click(test, detail, stop);
            SessionModelInstrumentation.click(test, confirm, stop);
            SessionModelInstrumentation.onMain(test, () -> {
                require(stopping.get() != null, "Explicit confirmation did not contact the host.");
                stopping.getAndSet(null).accept(new JSONObject(Map.of("target", exactEcho, "stopRequested", true)), null);
            });
            visible(test, detail, value -> value.equals(ui.t("Stop requested. Waiting for the machine to report the result.",
                    "停止请求已发送，正在等待机器报告结果。")));
            visible(test, detail, value -> value.equals(ui.t("Command · Running", "命令 · 运行中")));
            SessionModelInstrumentation.onMain(test, () ->
                    controller.update(OWNER, DEVICE, session, projection(session, finished, sibling)));
            visible(test, detail, value -> value.equals(ui.t("Command · Stopped", "命令 · 已停止")));
            backToList(test, ui, TITLE, "stopped task");
            SessionModelInstrumentation.click(test, list, "Independent sibling fixture");
            visible(test, detail, value -> value.equals(ui.t("Command · Running", "命令 · 运行中")));
        } finally {
            SessionModelInstrumentation.onMain(test, controller::dismiss);
        }
    }

    private static JSONObject task(String id, String session, String title, String status, String log) {
        return new JSONObject(Map.of("taskId", id, "sessionId", session, "kind", "BACKGROUND_TASK_KIND_COMMAND",
                "title", title, "command", RAW_COMMAND, "status", "BACKGROUND_TASK_STATUS_" + status,
                "outputTail", log));
    }

    private static JSONObject projection(JSONObject session, JSONObject... tasks) {
        JSONArray rows = new JSONArray();
        for (JSONObject task : tasks) rows.put(task);
        return new JSONObject(Map.of("session", session, "backgroundTasks", rows));
    }

    static void backToList(Instrumentation test, HermeshUi ui, String task, String stage) {
        String details = ui.t("Task details", "任务详情"), list = ui.t("Background tasks", "后台任务");
        String label = ui.t("Back to tasks", "返回任务列表");
        AtomicReference<View> activated = new AtomicReference<>();
        AtomicReference<String> diagnostic = new AtomicReference<>("no mounted detail for " + task);
        long deadline = SystemClock.uptimeMillis() + 4_000;
        do {
            SessionModelInstrumentation.onMain(test, () -> {
                List<View> windows = WindowInspector.getGlobalWindowViews();
                for (int i = windows.size() - 1; i >= 0; i--) {
                    View window = windows.get(i);
                    if (!window.isAttachedToWindow() || !window.isShown()
                            || find(window, details::equals) == null || find(window, task::equals) == null) continue;
                    View nativeBack = window.findViewById(android.R.id.button2);
                    diagnostic.set("matched detail; focus=" + window.hasWindowFocus() + "; Back="
                            + (nativeBack instanceof Button button ? button.getText() + ", shown=" + button.isShown()
                                    + ", enabled=" + button.isEnabled() : nativeBack));
                    if (nativeBack instanceof Button button && label.contentEquals(button.getText())
                            && button.isShown() && button.isEnabled() && button.isClickable() && button.performClick()) {
                        activated.set(window);
                        return;
                    }
                }
            });
            if (activated.get() != null) break;
            SystemClock.sleep(30);
        } while (SystemClock.uptimeMillis() < deadline);
        require(activated.get() != null, "Back to tasks in " + stage + ": " + diagnostic.get());
        test.waitForIdleSync();
        SessionModelInstrumentation.onMain(test, () -> {
            View window = activated.get(), back = window.findViewById(android.R.id.button2);
            require(window.isAttachedToWindow() && find(window, list::equals) != null
                    && find(window, details::equals) == null && back != null && !back.isShown(),
                    "Back to tasks in " + stage + " did not return the same dialog to the task list.");
        });
    }

    private static CharSequence visible(Instrumentation test, String title, Predicate<String> expected) {
        long deadline = SystemClock.uptimeMillis() + 4_000;
        AtomicReference<CharSequence> match = new AtomicReference<>();
        do {
            SessionModelInstrumentation.onMain(test, () -> match.set(findDialogText(title, expected)));
            if (match.get() != null) return match.get();
            SystemClock.sleep(40);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Expected output was not visible in “" + title + "”.");
    }

    private static CharSequence findDialogText(String title, Predicate<String> expected) {
        for (View window : WindowInspector.getGlobalWindowViews()) {
            if (!window.hasWindowFocus() || find(window, title::equals) == null) continue;
            CharSequence value = find(window, expected);
            if (value != null) return value;
        }
        return null;
    }

    private static CharSequence find(View view, Predicate<String> expected) {
        if (view.getVisibility() != View.VISIBLE) return null;
        if (view instanceof TextView text && expected.test(text.getText().toString())) return text.getText();
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                CharSequence child = find(group.getChildAt(i), expected);
                if (child != null) return child;
            }
        }
        return null;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
