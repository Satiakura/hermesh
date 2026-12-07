package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.widget.TextView;
import java.util.Map;
import java.util.function.Consumer;

import static ai.hermesh.android.HermeshUi.*;

/** The discard affordance for a message still waiting on this device. */
final class HerWaitingDiscard {
    private final Activity activity;
    private final HermeshUi ui;
    private final Consumer<HerService.WaitingDiscard> submit;
    private Map<String, HerService.WaitingDiscard> available = Map.of();
    private AlertDialog dialog;
    private HerService.WaitingDiscard selected;

    HerWaitingDiscard(Activity activity, HermeshUi ui, Consumer<HerService.WaitingDiscard> submit) {
        this.activity = activity;
        this.ui = ui;
        this.submit = submit;
    }

    void update(Map<String, HerService.WaitingDiscard> offers) {
        available = offers;
        if (selected != null && !selected.equals(offers.get(selected.id()))) dismiss();
    }

    TextView button(HerService.WaitingDiscard offer) {
        return ui.action(ui.t("Discard", "丢弃"), RED, RED_LIGHT, 0, () -> confirm(offer));
    }

    private void confirm(HerService.WaitingDiscard offer) {
        if (dialog != null || !offer.equals(available.get(offer.id()))) return;
        AlertDialog asked = new AlertDialog.Builder(activity)
                .setTitle(ui.t("Discard this message?", "丢弃这条消息？"))
                .setMessage(ui.t("This removes the copy waiting on this device. It cannot recall a message the computer accepted. Later messages may still be delivered.",
                        "此操作只移除这台设备上等待送达的消息，无法撤回电脑已接收的消息。后面的消息仍可能送达。"))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(ui.t("Discard", "丢弃"), (d, which) -> {
                    if (dialog != d || selected != offer || !offer.equals(available.get(offer.id()))) return;
                    dismiss();
                    submit.accept(offer);
                }).create();
        selected = offer;
        dialog = asked;
        asked.setOnDismissListener(ignored -> { if (dialog == asked) dismiss(); });
        asked.show();
        asked.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(ui.color(RED));
    }

    private void dismiss() {
        AlertDialog asked = dialog;
        dialog = null;
        selected = null;
        if (asked != null && asked.isShowing()) asked.dismiss();
    }
}
