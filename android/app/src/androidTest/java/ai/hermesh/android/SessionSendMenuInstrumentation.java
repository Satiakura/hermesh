package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

/** Drives native Send and confirmation without submitting to a live session. */
final class SessionSendMenuInstrumentation {
    static void run(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        JSONObject running = new JSONObject(Map.of("machineId", "m_queue", "sessionId", "s_queue",
                "agent", "codex", "activeRunId", "run-first", "status", "SESSION_STATUS_RUNNING"));
        String prompt = "Follow up when the current turn ends";
        SessionSendMenu.Choice queued = choice(running, prompt, true, true, true, true);
        SessionSendMenu.Choice interrupt = choice(running, prompt, true, true, false, true);
        require(queued != null && queued.action() == SessionSendMenu.Action.QUEUE
                && queued.target().run().equals("run-first"), "A steering provider did not get Queue.");
        require(interrupt != null && interrupt.action() == SessionSendMenu.Action.INTERRUPT,
                "A verified nonsteering provider did not get Interrupt.");
        require(choice(running, prompt, true, true, null, true) == null
                && choice(running, prompt, true, true, false, false) == null,
                "An unknown provider or unreachable machine showed Interrupt.");
        require(choice(running, prompt, true, false, true, true) == null
                && choice(running, "", false, true, true, true) == null, "Offline or empty draft had Send options.");
        require(choice(running, " \t!example", true, true, false, true) == null, "Shell draft had Send options.");
        require(choice(new JSONObject(running.toString()).put("pendingRequestId", "req"), prompt, true, true, false, true)
                == null, "A pending request had Send options.");
        require(choice(new JSONObject(running.toString()).put("agent", "her"), prompt, true, true, true, true)
                == null, "A Her conversation had coding Send options.");

        JSONObject next = new JSONObject(running.toString()).put("activeRunId", "run-second");
        JSONObject verified = new JSONObject(Map.of("machineId", "m_queue", "sessionId", "s_queue", "runId", "run-first"));
        JSONObject mismatched = new JSONObject(verified.toString()).put("runId", "run-second");
        JSONObject receipt = new JSONObject(Map.of("target", verified, "session", running,
                "run", new JSONObject(Map.of("sessionId", "s_queue", "runId", "new-run"))));
        require(HermeshClient.verifiedInterruptSend(interrupt.target(), receipt), "Exact host receipt was rejected.");
        require(!HermeshClient.verifiedInterruptSend(interrupt.target(), new JSONObject(receipt.toString()).put("target", mismatched))
                && !HermeshClient.verifiedInterruptSend(interrupt.target(), new JSONObject(receipt.toString()).put("queuedOffline", true)),
                "An offline or mismatched receipt could erase a draft.");

        AtomicReference<SessionSendMenu.Choice> current = new AtomicReference<>(queued);
        SessionSendMenu.Draft captured = new SessionSendMenu.Draft(prompt, "[]", List.of("file-id"));
        AtomicReference<SessionSendMenu.Draft> draft = new AtomicReference<>(captured);
        AtomicReference<BiConsumer<JSONObject, String>> liveCheck = new AtomicReference<>();
        AtomicReference<View> sendRef = new AtomicReference<>();
        List<SessionSendMenu.Choice> calls = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        int[] primary = {0};
        String title = ui.t("Send options", "发送选项");
        String queueLabel = ui.t("Queue for next turn", "排入下一轮");
        String interruptLabel = ui.t("Interrupt and send now", "中断并立即发送");
        String confirmation = ui.t("Interrupt the current turn?", "中断当前轮次？");
        String confirm = ui.t("Interrupt and send", "中断并发送");
        String cancel = activity.getString(android.R.string.cancel);
        SessionSendMenu menu = new SessionSendMenu(activity, ui);
        Runnable open = () -> require(sendRef.get().performLongClick(), "Could not open Send options.");
        Runnable chooseInterrupt = () -> {
            SessionModelInstrumentation.onMain(test, open);
            SessionModelInstrumentation.click(test, title, interruptLabel);
            require(liveCheck.get() != null && calls.size() == 1, "Interrupt selection did not wait for the live check.");
        };
        try {
            SessionModelInstrumentation.onMain(test, () -> {
                View send = ui.icon("send", ui.t("Send", "发送"), HermeshUi.SURFACE, HermeshUi.BLUE, () -> primary[0]++);
                sendRef.set(send);
                menu.bind(send, current::get, draft::get, (target, completion) -> {
                    require(interrupt.target().equals(target), "Live check targeted another turn.");
                    require(liveCheck.compareAndSet(null, completion), "A live check was submitted twice.");
                }, calls::add, errors::add);
                require(send.performClick() && primary[0] == 1 && calls.isEmpty(), "Primary Send did not stay independent.");
                AccessibilityNodeInfo node = send.createAccessibilityNodeInfo();
                require(node.getActionList().stream().anyMatch(action -> action.getId() == AccessibilityNodeInfo.ACTION_LONG_CLICK
                        && title.equals(action.getLabel())), "TalkBack cannot identify Send options.");
            });
            SessionModelInstrumentation.onMain(test, open);
            SessionModelInstrumentation.click(test, title, cancel);
            require(calls.isEmpty(), "Cancel sent the draft.");
            SessionModelInstrumentation.onMain(test, open);
            current.set(choice(next, prompt, true, true, true, true));
            SessionModelInstrumentation.click(test, title, queueLabel);
            require(calls.isEmpty(), "A stale Queue sent into a different turn.");
            current.set(queued);
            SessionModelInstrumentation.onMain(test, open);
            SessionModelInstrumentation.click(test, title, queueLabel);
            require(calls.equals(List.of(queued)), "Queue did not target the original coding session.");

            current.set(interrupt);
            chooseInterrupt.run();
            reply(test, liveCheck, mismatched);
            require(errors.size() == 1 && calls.size() == 1, "Wrong run receipt was treated as authorized.");
            chooseInterrupt.run();
            reply(test, liveCheck, verified);
            SessionModelInstrumentation.click(test, confirmation, cancel);
            require(calls.size() == 1, "Cancel stopped a turn.");
            chooseInterrupt.run();
            reply(test, liveCheck, verified);
            current.set(choice(next, prompt, true, true, false, true));
            SessionModelInstrumentation.click(test, confirmation, confirm);
            require(calls.size() == 1, "A confirmation for the old run stopped its successor.");
            current.set(interrupt);
            chooseInterrupt.run();
            reply(test, liveCheck, verified);
            draft.set(new SessionSendMenu.Draft(prompt, "[]", List.of("replacement-file")));
            SessionModelInstrumentation.click(test, confirmation, confirm);
            require(calls.size() == 1, "An attachment changed after confirmation was shown.");
            draft.set(captured);

            chooseInterrupt.run();
            SessionModelInstrumentation.onMain(test, menu::dismiss); // Navigation or background.
            reply(test, liveCheck, verified);
            require(calls.size() == 1, "A late live check submitted an interrupt after dismissal.");
            chooseInterrupt.run();
            reply(test, liveCheck, verified);
            SessionModelInstrumentation.click(test, confirmation, confirm);
            require(calls.equals(List.of(queued, interrupt)) && primary[0] == 1,
                    "The confirmed interrupt did not submit exactly once to the checked turn.");
        } finally {
            SessionModelInstrumentation.onMain(test, menu::dismiss);
        }
    }

    private static void reply(Instrumentation test, AtomicReference<BiConsumer<JSONObject, String>> pending, JSONObject result) {
        SessionModelInstrumentation.onMain(test, () -> pending.getAndSet(null).accept(result, null));
    }

    private static SessionSendMenu.Choice choice(JSONObject session, String draft, boolean ready, boolean online,
                                                  Boolean steer, boolean reachable) {
        return SessionSendMenu.choice("owner", "device", "m_queue", "s_queue", session, draft, ready, online, steer, reachable);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
