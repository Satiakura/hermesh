package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.ImageButton;

import org.json.JSONObject;

import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Explicit alternatives to the ordinary Send action. */
final class SessionSendMenu {
    enum Action { QUEUE, INTERRUPT }
    record Target(String owner, String device, String machine, String session, String run) {
        boolean matchesReceipt(JSONObject receipt) {
            return receipt != null && machine.equals(receipt.optString("machineId"))
                    && session.equals(receipt.optString("sessionId")) && run.equals(receipt.optString("runId"));
        }
    }
    record Choice(Target target, Action action) {}
    record Draft(String text, String quotes, List<String> attachments) {}

    interface Check {
        void verify(Target target, BiConsumer<JSONObject, String> completion);
    }

    private final Activity activity;
    private final HermeshUi ui;
    private AlertDialog menu;
    private Choice showing;
    private int generation;

    SessionSendMenu(Activity activity, HermeshUi ui) {
        this.activity = activity;
        this.ui = ui;
    }

    void bind(View send, Supplier<Choice> current, Supplier<Draft> draft, Check check, Consumer<Choice> submit,
              Consumer<String> error) {
        send.setOnLongClickListener(view -> {
            Choice choice = current.get();
            if (!view.isEnabled() || choice == null || activity.isFinishing() || activity.isDestroyed()) return false;
            dismiss();
            int token = generation;
            showing = choice;
            String action = choice.action() == Action.QUEUE ? ui.t("Queue for next turn", "排入下一轮")
                    : ui.t("Interrupt and send now", "中断并立即发送");
            AlertDialog shown = new AlertDialog.Builder(activity)
                    .setTitle(ui.t("Send options", "发送选项"))
                    .setItems(new String[]{action}, (dialog, which) -> {
                        if (menu != dialog || !choice.equals(current.get())) return;
                        menu = null;
                        if (choice.action() == Action.QUEUE) {
                            dismiss();
                            submit.accept(choice);
                            return;
                        }
                        Draft captured = draft.get();
                        check.verify(choice.target(), (reply, failure) -> {
                            if (token != generation || menu != null || !stillCurrent(choice, captured, current, draft)) return;
                            if (!choice.target().matchesReceipt(reply) || failure != null) {
                                dismiss();
                                error.accept(ui.t("Could not verify that this turn can be interrupted.",
                                        "无法确认本轮是否可以中断。"));
                                return;
                            }
                            confirm(choice, captured, current, draft, submit);
                        });
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .create();
            menu = shown;
            shown.setOnDismissListener(ignored -> { if (menu == shown) dismiss(); });
            shown.show();
            return true;
        });
        send.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(ImageButton.class.getName());
                if (host.isEnabled() && current.get() != null) {
                    info.removeAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_LONG_CLICK);
                    info.addAction(new AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_LONG_CLICK,
                            ui.t("Send options", "发送选项")));
                }
            }
        });
    }

    private boolean stillCurrent(Choice choice, Draft captured, Supplier<Choice> current, Supplier<Draft> draft) {
        return captured != null && choice.equals(current.get()) && captured.equals(draft.get());
    }

    private void confirm(Choice choice, Draft captured, Supplier<Choice> current, Supplier<Draft> draft,
                         Consumer<Choice> submit) {
        AlertDialog confirmation = new AlertDialog.Builder(activity)
                .setTitle(ui.t("Interrupt the current turn?", "中断当前轮次？"))
                .setMessage(ui.t("The current turn will stop. Your message will be first in the queue for the next turn.",
                        "当前轮次会停止。你的消息将排到队首，等待下一轮。"))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(ui.t("Interrupt and send", "中断并发送"), (dialog, which) -> {
                    if (menu != dialog) return;
                    boolean valid = stillCurrent(choice, captured, current, draft);
                    dismiss();
                    if (valid) submit.accept(choice);
                })
                .create();
        menu = confirmation;
        confirmation.setOnDismissListener(ignored -> { if (menu == confirmation) dismiss(); });
        confirmation.show();
    }

    void update(Choice current) {
        if (showing != null && !showing.equals(current)) dismiss();
    }

    void dismiss() {
        ++generation;
        AlertDialog shown = menu;
        menu = null;
        showing = null;
        if (shown != null) shown.dismiss();
    }

    static Choice choice(String owner, String device, String machine, String session, JSONObject summary,
                         String draft, boolean ready, boolean online, Boolean midTurnSteer, boolean reachable) {
        if (!ready || !online || midTurnSteer == null || (!midTurnSteer && !reachable)
                || owner.isEmpty() || device.isEmpty() || machine.isEmpty() || session.isEmpty()
                || summary == null || !machine.equals(summary.optString("machineId"))
                || !session.equals(summary.optString("sessionId")) || summary.optBoolean("offlineQueued")
                || !"SESSION_STATUS_RUNNING".equals(summary.optString("status"))
                || summary.optBoolean("queueHeld") || !summary.optString("pendingRequestId").isEmpty() || shellDraft(draft)
                || "her".equalsIgnoreCase(summary.optString("agent"))) return null;
        JSONObject selection = summary.optJSONObject("modelSelection");
        if (selection != null && "her".equalsIgnoreCase(selection.optString("instanceId"))) return null;
        String run = summary.optString("activeRunId");
        return run.isEmpty() ? null : new Choice(new Target(owner, device, machine, session, run),
                midTurnSteer ? Action.QUEUE : Action.INTERRUPT);
    }

    static boolean shellDraft(String text) { return text.trim().startsWith("!"); }
}
