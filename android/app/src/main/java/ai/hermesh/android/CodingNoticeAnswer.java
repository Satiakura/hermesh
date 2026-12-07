package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import static ai.hermesh.android.HermeshUi.*;

/** A notification points to a question; only a fresh execution-machine reply can offer answers. */
final class CodingNoticeAnswer {
    record Target(String owner, String device, String machine, String session, String request, long expiresAt) {
        boolean valid() {
            return owner.matches("o_[a-z2-7]{24}") && device.matches("[a-z2-7]{52}")
                    && SessionInfoPage.Ref.parse(machine + "/" + session) != null
                    && request.matches("[A-Za-z0-9_-]{1,128}") && unexpired();
        }

        boolean unexpired() { return Instant.now().getEpochSecond() < expiresAt; }

        boolean matches(HerCodingQuickAnswer.Offer offer) {
            return offer != null && machine.equals(offer.machine()) && session.equals(offer.session())
                    && request.equals(offer.request());
        }
    }

    interface Calls {
        void review(Target target, BooleanSupplier lease, BiConsumer<JSONObject, String> result);
        void answer(Target target, HerCodingQuickAnswer.Offer offer, String label,
                    BooleanSupplier lease, BiConsumer<JSONObject, String> result);
    }

    private final Activity activity;
    private final HermeshUi ui;
    private final Calls calls;
    private Sheet shown;

    CodingNoticeAnswer(Activity activity, HermeshUi ui, Calls calls) {
        this.activity = activity;
        this.ui = ui;
        this.calls = calls;
    }

    boolean open(Target target, Supplier<JSONObject> machine, BooleanSupplier current, Runnable openSession) {
        dismiss();
        if (!target.valid() || !current.getAsBoolean() || activity.isFinishing() || activity.isDestroyed()) return false;
        shown = new Sheet(target, machine, current, openSession);
        shown.show();
        return true;
    }

    void refresh() {
        if (shown != null && !shown.current()) dismiss();
    }

    void dismiss() {
        if (shown != null) shown.close();
    }

    private final class Sheet {
        final Target target;
        final Supplier<JSONObject> machine;
        final BooleanSupplier workspace;
        final AtomicBoolean foreground = new AtomicBoolean(true);
        final LinearLayout content = ui.column();
        final AlertDialog dialog;
        HerCodingQuickAnswer.Offer offer;
        String selected;
        boolean submitting, finished;

        Sheet(Target target, Supplier<JSONObject> machine, BooleanSupplier workspace, Runnable openSession) {
            this.target = target;
            this.machine = machine;
            this.workspace = workspace;
            ui.pad(content, 24, 10, 24, 16);
            dialog = new AlertDialog.Builder(activity).setTitle(ui.t("Review coding question", "查看编码提问"))
                    .setView(ui.scroll(content)).setNegativeButton(android.R.string.cancel, null)
                    .setNeutralButton(ui.t("Open session", "打开会话"), (d, which) -> {
                        if (shown == this && workspace.getAsBoolean()) openSession.run();
                    })
                    .setPositiveButton(ui.t("Send answer", "发送答案"), null).create();
            dialog.setOnDismissListener(ignored -> {
                foreground.set(false);
                if (shown == this) shown = null;
            });
        }

        boolean live() { return foreground.get() && target.unexpired(); }

        boolean current() { return shown == this && dialog.isShowing() && live() && workspace.getAsBoolean(); }

        void close() {
            foreground.set(false);
            if (shown == this) shown = null;
            dialog.dismiss();
        }

        void show() {
            dialog.show();
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(ignored -> send());
            status(ui.t("Checking the current question…", "正在核对当前提问…"));
            calls.review(target, this::live, (receipt, error) -> {
                if (!current()) { close(); return; }
                JSONObject session = error == null && receipt != null ? receipt.optJSONObject("session") : null;
                HerCodingQuickAnswer.Offer fresh = HerCodingQuickAnswer.from(machine.get(), session);
                if (!target.matches(fresh)) {
                    status(ui.t("This question is no longer available here. Open the session to continue.",
                            "无法在这里回答这条提问。请打开会话继续。"));
                    return;
                }
                offer = fresh;
                content.removeAllViews();
                if (!fresh.question().isEmpty()) line(fresh.question());
                RadioGroup choices = new RadioGroup(activity);
                for (String label : fresh.labels()) {
                    RadioButton option = new RadioButton(activity);
                    option.setId(View.generateViewId());
                    option.setText(label);
                    choices.addView(option);
                    option.setOnClickListener(ignored -> {
                        if (!current() || offer != fresh || submitting || finished) return;
                        selected = label;
                        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(true);
                    });
                }
                ui.add(content, choices, MATCH, WRAP);
            });
        }

        private void send() {
            if (!current() || submitting || finished || !target.matches(offer)
                    || selected == null || !offer.labels().contains(selected)) return;
            HerCodingQuickAnswer.Offer reviewed = offer;
            String choice = selected;
            submitting = true;
            status(ui.t("Sending answer…", "正在发送答案…"));
            calls.answer(target, reviewed, choice, this::live, (receipt, error) -> {
                if (!current()) { close(); return; }
                submitting = false;
                finished = true;
                status(error == null && confirmed(receipt, reviewed, choice)
                        ? ui.t("Answer sent.", "答案已发送。")
                        : ui.t("Could not confirm the answer. Open the session to check before retrying.",
                                "无法确认答案是否已送达。请先打开会话核对。"));
            });
        }

        private void status(String text) {
            content.removeAllViews();
            line(text);
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
        }

        private void line(String text) {
            ui.add(content, ui.text(text, 15, INK, false), MATCH, WRAP);
        }
    }

    private static boolean confirmed(JSONObject reply, HerCodingQuickAnswer.Offer offer, String label) {
        if (reply == null || reply.optBoolean("queuedOffline")) return false;
        JSONObject session = reply.optJSONObject("session");
        JSONObject request = reply.optJSONObject("request");
        if (session == null || request == null || session.optBoolean("offlineQueued")
                || !offer.machine().equals(session.opt("machineId")) || !offer.session().equals(session.opt("sessionId"))
                || !offer.session().equals(request.opt("sessionId")) || !offer.run().equals(request.opt("runId"))
                || !offer.request().equals(request.opt("requestId"))
                || !"RUNTIME_REQUEST_KIND_USER_INPUT".equals(request.opt("kind"))
                || !"RUNTIME_REQUEST_STATUS_RESOLVED".equals(request.opt("status"))
                || !"QUESTION_RESOLUTION_ANSWERED".equals(request.opt("questionResolution"))) return false;
        JSONObject answers = request.optJSONObject("resolvedAnswers");
        JSONObject answer = answers == null || answers.length() != 1 ? null : answers.optJSONObject(offer.item());
        JSONArray options = answer == null ? null : answer.optJSONArray("selectedOptions");
        return options != null && options.length() == 1 && label.equals(options.opt(0));
    }
}
