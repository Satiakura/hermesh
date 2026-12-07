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

import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

import static ai.hermesh.android.HermeshUi.MATCH;
import static ai.hermesh.android.HermeshUi.WRAP;

/** The owner first authorizes a probe of a specific URL, then separately confirms saving it. */
final class HerConnectorAdd {
    private final Activity activity;
    private final HermeshUi ui;
    private final HerConnectors calls;
    private AlertDialog dialog;
    private EditText password;
    private Flow flow;

    HerConnectorAdd(Activity activity, HermeshUi ui, HerConnectors calls) {
        this.activity = activity;
        this.ui = ui;
        this.calls = calls;
    }

    void show(String machine, Set<String> existing, BooleanSupplier open, BiConsumer<String, JSONObject> saved) {
        dismiss();
        flow = new Flow(machine, Set.copyOf(existing), open, saved);
        address(flow);
    }

    private void address(Flow request) {
        EditText input = ui.input(t("HTTPS address", "HTTPS 地址"), false);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(1_024)});
        ui.limit(input, 1);
        LinearLayout body = ui.column();
        ui.pad(body, 24, 8, 24, 12);
        ui.add(body, ui.text(t("Enter the HTTPS address of an MCP service you trust.",
                "请输入你信任的 MCP 服务 HTTPS 地址。"), 14, HermeshUi.MUTED, false), MATCH, WRAP);
        ui.space(body, 8);
        ui.add(body, input, MATCH, WRAP);
        AlertDialog sheet = replace(request, prompt(t("Add a custom connector", "添加自定义连接器"))
                .setView(body).setPositiveButton(t("Review address", "审核地址"), null));
        if (sheet == null) return;
        sheet.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
            if (!current(request)) return;
            HerConnectors.AddTarget target = HerConnectors.addTarget(input.getText().toString(), request.existing);
            if (target == null) {
                input.setError(t("Enter an HTTPS address without credentials, a query, or a fragment.",
                        "请输入不含凭据、查询参数或片段的 HTTPS 地址。"));
            } else {
                confirmAddress(request, target);
            }
        });
    }

    private void confirmAddress(Flow request, HerConnectors.AddTarget target) {
        replace(request, prompt(t("Check this address?", "检查此地址？"))
                .setMessage(target.address() + "\n\n" + t(
                        "The selected computer will check this address and may discover its sign-in provider. "
                                + "It will not sign in, call tools, or save the connector yet.",
                        "所选电脑将检查此地址，可能会查询它的登录服务。此时不会登录、调用工具或保存连接器。"))
                .setPositiveButton(t("Check address", "检查地址"), (window, button) -> check(request, target)));
    }

    private void check(Flow request, HerConnectors.AddTarget target) {
        if (!current(request)) return;
        replace(request, prompt(t("Checking connector…", "正在检查连接器…")).setMessage(target.address()));
        calls.checkAddress(request.machine, target, result -> {
            if (!current(request)) return;
            if (result.signIn() == HerConnectors.SignIn.TOKEN) {
                token(request, result);
                return;
            }
            if (!result.savable()) {
                replace(request, prompt(t("Connector not added", "未添加连接器")).setMessage(target.address() + "\n\n"
                        + t("Her could not verify a supported MCP connection at this address.",
                            "Her 无法验证此地址是否支持 MCP 连接。")));
                return;
            }
            String detail = result.signIn() == HerConnectors.SignIn.OAUTH
                    ? t("This service needs sign-in. After saving it, open the connector to sign in separately.",
                        "此服务需要登录。保存后，请打开连接器单独登录。")
                    : t("The service does not need sign-in.", "此服务不需要登录。");
            AlertDialog.Builder review = prompt(t("Add this connector?", "添加此连接器？")).setMessage(
                    target.name() + "\n" + target.address() + "\n\n" + detail + "\n\n"
                            + t("Her will be able to use the service’s advertised tools under your current approval settings.",
                                "Her 将按当前审批设置使用此服务提供的工具。"))
                    .setPositiveButton(t("Add connector", "添加连接器"), (window, button) -> save(request, result));
            if (result.acceptsToken()) {
                review.setNeutralButton(t("Use a token instead", "改用令牌"), (window, button) -> token(request, result));
            }
            replace(request, review);
        });
    }

    private void token(Flow request, HerConnectors.Checked result) {
        if (!current(request) || !result.acceptsToken()) return;
        EditText input = ui.input(t("Access token", "访问令牌"), false);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        input.setImportantForContentCapture(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO);
        input.setSaveFromParentEnabled(false);
        input.setSaveEnabled(false);
        // Validate the complete entry rather than sending a truncated token.
        input.setFilters(new InputFilter[0]);
        LinearLayout body = ui.column();
        ui.pad(body, 24, 8, 24, 12);
        ui.add(body, ui.text(result.target().address(), 15, HermeshUi.INK, true), MATCH, WRAP);
        ui.space(body, 8);
        ui.add(body, ui.text(t("The computer running Her will keep this token and use it as a bearer token for this address. "
                + "The token is not saved on this phone.",
                "运行 Her 的电脑将保留此令牌，并用它向上述地址认证。本手机不会保存此令牌。"),
                14, HermeshUi.MUTED, false), MATCH, WRAP);
        ui.space(body, 8);
        ui.add(body, input, MATCH, WRAP);
        AlertDialog sheet = replace(request, prompt(t("Add connector with a token", "使用令牌添加连接器"))
                .setView(ui.scroll(body)).setPositiveButton(t("Add with token", "使用令牌添加"), null), true);
        if (sheet == null) return;
        password = input;
        sheet.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
            if (!current(request) || password != input) return;
            byte[] secret = HerConnectorToken.read(input.getText());
            if (secret == null) {
                input.setError(t("Enter a valid bearer token.", "请输入有效的访问令牌。"));
                return;
            }
            try {
                replace(request, new AlertDialog.Builder(activity).setTitle(t("Checking and saving connector…", "正在检查并保存连接器…"))
                        .setMessage(result.target().address()).setNegativeButton(t("Close", "关闭"), null));
                calls.addWithToken(request.machine, result, secret, () -> current(request),
                        (list, error) -> finishSave(request, result, list, error));
            } finally {
                HerConnectorToken.clear(secret);
            }
        });
    }

    private void save(Flow request, HerConnectors.Checked result) {
        if (!current(request)) return;
        replace(request, new AlertDialog.Builder(activity).setTitle(t("Saving connector…", "正在保存连接器…"))
                .setMessage(result.target().address()).setNegativeButton(t("Close", "关闭"), null));
        calls.add(request.machine, result, () -> current(request),
                (list, error) -> finishSave(request, result, list, error));
    }

    private void finishSave(Flow request, HerConnectors.Checked result, JSONObject list, String error) {
        if (!current(request)) return;
        if (error == null) {
            dismiss();
            request.saved.accept(result.target().name(), list);
            return;
        }
        replace(request, new AlertDialog.Builder(activity).setTitle(t("Check the connector list", "请查看连接器列表"))
                .setMessage(t("Android could not confirm the updated configuration. Close this dialog and refresh before trying again.",
                        "Android 无法确认更新后的配置。请关闭此对话框并刷新列表，再考虑重试。"))
                .setPositiveButton(t("Refresh connectors", "刷新连接器"), (window, button) -> {
                    if (current(request)) request.saved.accept("", list);
                }).setNegativeButton(t("Close", "关闭"), null));
    }

    void dismiss() {
        flow = null;
        clearPassword();
        AlertDialog old = dialog;
        dialog = null;
        if (old != null) old.dismiss();
    }

    private AlertDialog.Builder prompt(String title) {
        return new AlertDialog.Builder(activity).setTitle(title).setNegativeButton(android.R.string.cancel, null);
    }

    private AlertDialog replace(Flow request, AlertDialog.Builder build) {
        return replace(request, build, false);
    }

    private AlertDialog replace(Flow request, AlertDialog.Builder build, boolean secret) {
        if (!current(request)) return null;
        clearPassword();
        AlertDialog previous = dialog;
        AlertDialog next = build.create();
        if (secret && next.getWindow() != null) next.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog = next;
        next.setOnDismissListener(window -> {
            if (dialog == next) dismiss();
        });
        if (previous != null) previous.dismiss();
        next.show();
        return next;
    }

    private void clearPassword() {
        if (password != null) password.getText().clear();
        password = null;
    }

    private boolean current(Flow request) {
        return flow == request && request.open.getAsBoolean() && !activity.isFinishing() && !activity.isDestroyed();
    }

    private String t(String en, String zh) { return ui.t(en, zh); }

    private record Flow(String machine, Set<String> existing, BooleanSupplier open, BiConsumer<String, JSONObject> saved) { }
}
