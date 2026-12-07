package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.text.InputFilter;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;

import org.json.JSONObject;

import java.util.Arrays;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static ai.hermesh.android.HermeshUi.FAINT;
import static ai.hermesh.android.HermeshUi.INK;
import static ai.hermesh.android.HermeshUi.MATCH;
import static ai.hermesh.android.HermeshUi.MUTED;
import static ai.hermesh.android.HermeshUi.SURFACE;
import static ai.hermesh.android.HermeshUi.WRAP;

/** Reviews credential changes to one model provider on the selected Her computer. */
final class HerModelKeySetup {
    interface Request {
        void offer(String keyRef, HerService.SettingsResult result);
        // Copy the key synchronously if work will run after this method returns.
        void add(Offer offer, byte[] key, HerService.SettingsResult result);
        default void offer(String keyRef, Action action, HerService.SettingsResult result) {
            if (action == Action.ADD) offer(keyRef, result);
            else result.complete(null, "unimplemented");
        }
        default void update(Offer offer, byte[] key, HerService.SettingsResult result) {
            result.complete(null, "unimplemented");
        }
        boolean current();
    }

    enum Action {
        ADD("add"), REPLACE("replace"), REMOVE("remove");
        final String wire;

        Action(String wire) { this.wire = wire; }
    }

    record Offer(String keyRef, String token, String providerName, Action action) {
        Offer(String keyRef, String token, String providerName) { this(keyRef, token, providerName, Action.ADD); }
    }
    enum Result { CHANGED, REJECTED, UNVERIFIED, STALE, UNSUPPORTED }
    private record Flow(Action action, BooleanSupplier current, Consumer<Result> completed) {}

    private static final int MAX_KEY_BYTES = 4096;

    private final Activity activity;
    private final HermeshUi ui;
    private final String computer;
    private final Request request;
    private final Runnable changed;
    private Flow flow;
    private EditText input;
    private AlertDialog window;
    private boolean submitting;

    HerModelKeySetup(Activity activity, HermeshUi ui, String computer, Request request, Runnable changed) {
        this.activity = activity;
        this.ui = ui;
        this.computer = computer;
        this.request = request;
        this.changed = changed;
    }

    boolean active() { return flow != null; }
    boolean submitting() { return submitting; }
    boolean waitingForOffer() { return active() && window == null && !submitting; }
    Action action() { return active() ? flow.action() : null; }

    void open(String keyRef, String provider, Action action, BooleanSupplier current, Consumer<Result> completed) {
        if (active() || action == null || !validRef(keyRef) || !current.getAsBoolean() || !request.current()) return;
        Flow opened = new Flow(action, current, completed);
        flow = opened;
        changed.run();
        request.offer(keyRef, action, (reply, error) -> {
            if (!valid(opened)) return;
            Offer offer = readOffer(reply, keyRef, provider, action);
            if (error != null || offer == null) finish(opened, result(error, false));
            else if (action == Action.REMOVE) confirmRemoval(opened, offer);
            else showInput(opened, offer);
        });
    }

    void cancel() {
        if (!active()) return;
        flow = null;
        submitting = false;
        closeInput();
        changed.run();
    }

    private void closeInput() {
        EditText secret = input;
        input = null;
        if (secret != null) {
            secret.getText().clear();
            secret.clearFocus();
        }
        AlertDialog old = window;
        window = null;
        if (old != null) old.dismiss();
    }

    private boolean valid(Flow expected) {
        if (flow != expected) return false;
        if (expected.current().getAsBoolean() && request.current() && !activity.isFinishing() && !activity.isDestroyed()) {
            return true;
        }
        cancel();
        return false;
    }

    private void finish(Flow expected, Result result) {
        if (!valid(expected)) return;
        flow = null;
        submitting = false;
        closeInput();
        expected.completed().accept(result);
    }

    private void confirmRemoval(Flow expected, Offer offer) {
        String provider = offer.providerName();
        AlertDialog prompt = new AlertDialog.Builder(activity).setTitle(t("Remove API Key?", "移除 API 密钥？"))
                .setMessage(t("Remove the saved API key for " + provider + " from " + computer
                        + "? Models from this service will become unavailable, and conversations using them may stop.",
                        "要从 " + computer + " 移除 " + provider + " 已保存的 API 密钥吗？此服务的模型将不可用，使用这些模型的对话可能会停止。"))
                .setNegativeButton(android.R.string.cancel, null).setPositiveButton(t("Remove", "移除"), null).create();
        window = prompt;
        prompt.setOnDismissListener(ignored -> { if (window == prompt) cancel(); });
        prompt.show();
        prompt.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(ui.color(HermeshUi.RED));
        prompt.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            if (window == prompt) submit(expected, offer, null);
        });
    }

    private void showInput(Flow expected, Offer offer) {
        boolean replace = offer.action() == Action.REPLACE;
        EditText secret = new EditText(activity) {
            @Override public boolean onTextContextMenuItem(int id) {
                return (id == android.R.id.paste || id == android.R.id.pasteAsPlainText || id == android.R.id.selectAll)
                        && super.onTextContextMenuItem(id);
            }
        };
        input = secret;
        secret.setHint(t("API Key", "API 密钥"));
        secret.setContentDescription(t(offer.providerName() + " API key", offer.providerName() + " API 密钥"));
        secret.setTextSize(15);
        secret.setTextColor(ui.color(INK));
        secret.setHintTextColor(ui.color(MUTED));
        secret.setSingleLine(true);
        secret.setBackground(ui.shape(SURFACE, 12, FAINT));
        ui.pad(secret, 14, 12, 14, 12);
        secret.setMinimumHeight(ui.dp(52));
        secret.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        secret.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        secret.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        secret.setImportantForContentCapture(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO);
        secret.setSaveFromParentEnabled(false);
        secret.setSaveEnabled(false);
        secret.setFilters(new InputFilter[]{new InputFilter.LengthFilter(MAX_KEY_BYTES + 16)});

        LinearLayout form = ui.column();
        ui.pad(form, 24, 8, 24, 12);
        ui.add(form, ui.title(offer.providerName(), 17), MATCH, WRAP);
        ui.space(form, 6);
        ui.add(form, ui.text(t("Test this key with the provider and keep it in the credential store on " + computer
                        + ". It will never appear in your conversation.", "密钥将交给该服务验证并保存在 "
                        + computer + " 的凭据存储中，不会显示在对话里。"),
                14, MUTED, false), MATCH, WRAP);
        if (replace) ui.add(form, ui.text(t("The current key stays in place unless the new key is verified.",
                        "只有新密钥验证通过，才会更换当前密钥。"), 14, MUTED, false), MATCH, WRAP);
        ui.space(form, 10);
        ui.add(form, secret, MATCH, WRAP);
        AlertDialog prompt = new AlertDialog.Builder(activity)
                .setTitle(replace ? t("Replace API Key", "更换 API 密钥") : t("Enter an API Key", "输入 API 密钥"))
                .setView(form).setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(replace ? t("Replace", "更换") : t("Save", "保存"), null).create();
        window = prompt;
        prompt.setOnDismissListener(ignored -> { if (window == prompt) cancel(); });
        if (prompt.getWindow() != null) prompt.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        prompt.show();
        Runnable submit = () -> {
            if (window != prompt || !valid(expected) || submitting) return;
            byte[] key = readKey(secret.getText());
            if (key == null) {
                secret.setError(t("Enter a valid API key.", "请输入有效的 API 密钥。"));
                return;
            }
            submit(expected, offer, key);
        };
        prompt.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> submit.run());
        secret.setOnEditorActionListener((view, id, event) -> {
            if (id != EditorInfo.IME_ACTION_DONE) return false;
            submit.run();
            return true;
        });
    }

    private void submit(Flow expected, Offer offer, byte[] key) {
        try {
            if (!valid(expected) || submitting) return;
            submitting = true;
            closeInput();
            changed.run();
            if (!valid(expected)) return;
            HerService.SettingsResult result = (reply, error) -> finish(expected,
                    error == null && validReceipt(reply, offer) ? Result.CHANGED : result(error, true));
            if (offer.action() == Action.ADD) request.add(offer, key, result);
            else request.update(offer, key, result);
        } finally {
            if (key != null) Arrays.fill(key, (byte) 0);
        }
    }

    static boolean validRef(String ref) { return ref != null && ref.matches("[a-f0-9]{64}"); }

    private static Offer readOffer(JSONObject reply, String ref, String provider, Action action) {
        if (reply == null || !ref.equals(reply.opt("keyRef")) || !provider.equals(reply.opt("providerName"))
                || !(reply.opt("token") instanceof String token) || !validRef(token)) return null;
        if (action == Action.ADD ? reply.has("action") : !action.wire.equals(reply.opt("action"))) return null;
        return new Offer(ref, token, provider, action);
    }

    private static boolean validReceipt(JSONObject reply, Offer offer) {
        if (reply == null || !offer.keyRef().equals(reply.opt("keyRef"))) return false;
        if (offer.action() == Action.ADD) {
            if (reply.has("action") || !Boolean.TRUE.equals(reply.opt("added"))) return false;
        } else {
            if (!offer.action().wire.equals(reply.opt("action")) || !Boolean.TRUE.equals(reply.opt("updated"))) return false;
            if (offer.action() == Action.REMOVE) return !reply.has("verified") && !reply.has("modelCount");
        }
        Object count = reply.opt("modelCount");
        return Boolean.TRUE.equals(reply.opt("verified")) && count instanceof Integer && (int) count > 0;
    }

    private static Result result(String error, boolean write) {
        if (error == null) return Result.UNVERIFIED;
        return switch (error) {
            case "permission_denied", "invalid_argument" -> write ? Result.REJECTED : Result.STALE;
            case "failed_precondition", "aborted" -> Result.STALE;
            case "unimplemented" -> Result.UNSUPPORTED;
            default -> Result.UNVERIFIED;
        };
    }

    private static byte[] readKey(CharSequence value) {
        int start = 0, end = value.length();
        while (start < end && trimSpace(value.charAt(start))) ++start;
        while (end > start && trimSpace(value.charAt(end - 1))) --end;
        int length = end - start;
        if (length == 0 || length > MAX_KEY_BYTES) return null;
        for (int i = start; i < end; i++) if (value.charAt(i) < '!' || value.charAt(i) > '~') return null;
        byte[] key = new byte[length];
        for (int i = 0; i < length; i++) key[i] = (byte) value.charAt(start + i);
        return key;
    }

    private static boolean trimSpace(char value) {
        return value == ' ' || value == '\t' || value == '\r' || value == '\n';
    }

    private String t(String en, String zh) { return ui.t(en, zh); }
}
