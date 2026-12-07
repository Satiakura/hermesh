package ai.hermesh.android;

import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.content.SharedPreferences;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

import static ai.hermesh.android.HermeshUi.*;

final class HerTextRecoveryInstrumentation {
    static void verify(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        HerReplyDraft.Target target = new HerReplyDraft.Target("owner", "device", "machine", "", "her", "", "current-main");
        HerService.TextRefusal attempt = new HerService.TextRefusal(target, "hw_recovery", "Original message 原文");
        JSONObject receipt = HerService.fields("id", attempt.id(), "machine", target.machine(), "bot", target.bot(),
                "session", target.session(), "refused", true);
        JSONObject wrong = new JSONObject(receipt.toString()).put("session", "cleared-main");
        JSONObject contradictory = new JSONObject(receipt.toString()).put("delivered", true);
        JSONObject queued = HerService.fields("id", attempt.id(), "machineId", target.machine(), "botId", target.bot(),
                "conversation", target.session(), "text", attempt.text());
        JSONObject waiting = new JSONObject(receipt.toString());
        waiting.remove("refused");
        waiting.put("waiting", queued);
        require(HerService.textReceipt(attempt, receipt) == HerService.TextReceipt.REFUSED
                && HerService.textReceipt(attempt, wrong) == HerService.TextReceipt.UNCONFIRMED
                && HerService.textReceipt(attempt, null) == HerService.TextReceipt.UNCONFIRMED
                && HerService.textReceipt(attempt, contradictory) == HerService.TextReceipt.UNCONFIRMED
                && HerService.textReceipt(attempt, waiting) == HerService.TextReceipt.WAITING
                && target.session().equals(HerService.waitingConversation(queued, "", target.session()))
                && HerService.waitingConversation(queued, "", "new-main").isEmpty(),
                "Recovered actions require a matching refusal; queued and unconfirmed are separate states");
        require(HerPage.transcriptRows(HerService.fields("waiting", new JSONArray()
                        .put(HerService.fields("id", attempt.id(), "text", attempt.text(), "sendUnknown", true))))
                        .get(0).note().equals("unknownDelivery"), "An ambiguous send is not shown as refused");

        SharedPreferences local = activity.getSharedPreferences("her-text-recovery-fixture", Activity.MODE_PRIVATE);
        local.edit().clear().commit();
        HerSharingConsent consent = new HerSharingConsent(activity, ui, local);
        AtomicReference<Dialog> dialog = new AtomicReference<>();
        AtomicReference<EditText> composer = new AtomicReference<>();
        AtomicReference<HerService.TextRefusal> current = new AtomicReference<>(attempt);
        AtomicReference<JSONObject> submitted = new AtomicReference<>();
        AtomicReference<LinearLayout> controls = new AtomicReference<>();
        String retry = ui.t("Try again", "再试一次"), edit = ui.t("Edit", "编辑");
        try {
            test.runOnMainSync(() -> {
                Dialog chat = new Dialog(activity);
                dialog.set(chat);
                LinearLayout content = ui.column();
                composer.set(ui.input("Draft fixture", true));
                composer.get().setText("New draft");
                ui.add(content, ui.text(attempt.text(), 14, INK, false), MATCH, WRAP);
                LinearLayout actions = HerTextRecovery.actions(ui, attempt, selected -> consent.request("fixture/model",
                        () -> current.get() == selected, () -> submitted.set(
                                HerService.scopedTextRequest(selected, "same-conversation-connection", "en"))), selected -> {
                    if (current.compareAndSet(selected, null)) HerTextRecovery.restore(composer.get(), selected.text());
                });
                controls.set(actions);
                ui.add(content, actions, MATCH, WRAP);
                ui.add(content, composer.get(), MATCH, WRAP);
                chat.setContentView(content);
                chat.show();
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> click(controls.get(), retry));
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(submitted.get() == null, "Retry waits for first-use AI sharing consent");
                clickWindow(ui.t("Don’t allow", "不允许"));
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(submitted.get() == null, "Declining consent sends nothing");
                click(controls.get(), retry);
            });
            test.waitForIdleSync();
            // AlertDialog dispatches its button listener through a queued main-loop message.
            test.runOnMainSync(() -> clickWindow(ui.t("Allow AI sharing", "允许向 AI 分享数据")));
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                JSONObject call = submitted.get();
                require(call != null && attempt.id().equals(call.opt("id")) && attempt.text().equals(call.opt("text"))
                        && target.session().equals(call.opt("session")) && target.owner().equals(call.opt("owner"))
                        && target.device().equals(call.opt("device")) && target.bot().equals(call.opt("bot"))
                        && target.machine().equals(call.opt("machine")) && target.conversation().equals(call.opt("conversation"))
                        && "same-conversation-connection".equals(call.opt("connection")),
                        "Retry reuses the exact ID, original text and route");
                require("New draft".contentEquals(composer.get().getText()), "Retry does not touch later typing");
                click(controls.get(), edit);
                require((attempt.text() + "\nNew draft").contentEquals(composer.get().getText())
                        && composer.get().getSelectionStart() == composer.get().length(),
                        "Edit restores the original before current typing and puts the cursor in the composer");
                submitted.set(null);
                click(controls.get(), retry);
                click(controls.get(), edit);
                require(submitted.get() == null && (attempt.text() + "\nNew draft").contentEquals(composer.get().getText()),
                        "Actions on a stale refusal cannot send or restore it twice");
            });
        } finally {
            test.runOnMainSync(() -> {
                consent.dismiss();
                if (dialog.get() != null) dialog.get().dismiss();
            });
            local.edit().clear().commit();
        }
    }

    private static void clickWindow(String label) {
        for (View window : WindowInspector.getGlobalWindowViews()) {
            View found = find(window, label);
            if (found != null && found.isShown() && found.performClick()) return;
        }
        throw new AssertionError("No visible action: " + label);
    }

    private static void click(View root, String label) {
        View found = find(root, label);
        require(found != null && found.isShown() && found.performClick(), "No visible action: " + label);
    }

    private static View find(View view, String label) {
        if (view instanceof TextView text && label.contentEquals(text.getText())) return view;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View found = find(group.getChildAt(i), label);
            if (found != null) return found;
        }
        return null;
    }

    private static void require(boolean ok, String description) {
        if (!ok) throw new AssertionError(description);
    }
}
