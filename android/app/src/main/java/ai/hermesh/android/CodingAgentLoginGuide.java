package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.Typeface;
import android.os.Build;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static ai.hermesh.android.HermeshUi.*;

/** Keeps the login instructions and status check above the current new session form. */
final class CodingAgentLoginGuide {
    enum Result { READY, SIGNED_OUT, UNAVAILABLE }

    interface Recheck {
        void run(BooleanSupplier current, Consumer<Result> finished);
    }

    private final Activity activity;
    private final HermeshUi ui;
    private AlertDialog dialog;
    private BooleanSupplier scope;
    private AtomicBoolean pending;

    CodingAgentLoginGuide(Activity activity) {
        this.activity = activity;
        ui = new HermeshUi(activity);
    }

    void show(String computer, String agent, String driver, BooleanSupplier current, Recheck recheck) {
        if (activity.isFinishing() || activity.isDestroyed() || !current.getAsBoolean()) return;
        dismiss();
        scope = current;
        LinearLayout body = ui.column();
        ui.pad(body, 24, 8, 24, 14);
        ui.add(body, ui.pill(t("SIGN-IN REQUIRED", "需要登录"), AMBER, AMBER_LIGHT), WRAP, WRAP);
        ui.space(body, 12);
        ui.add(body, ui.title(computer, 18), MATCH, WRAP);
        ui.space(body, 6);
        String command = command(driver);
        ui.add(body, ui.text(command.isEmpty()
                ? t("Follow this agent’s sign-in instructions on this computer.",
                    "请在这台电脑上按照该智能体的说明完成登录。")
                : t("Run this command in Terminal on this computer.",
                    "请在这台电脑的终端中运行以下命令。"), 14, MUTED, false), MATCH, WRAP);
        if (!command.isEmpty()) {
            ui.space(body, 10);
            TextView terminal = ui.text(command, 15, INK, false);
            terminal.setTypeface(Typeface.MONOSPACE);
            ui.pad(terminal, 12, 10, 12, 10);
            terminal.setBackground(ui.shape(LIGHT, 12, 0));
            ui.add(body, terminal, MATCH, WRAP);
            ui.space(body, 8);
            ui.add(body, ui.action(t("Copy command", "复制命令"), false, () -> {
                if (scope == current && active()) copy(command);
            }), MATCH, WRAP);
            ui.space(body, 12);
            ui.add(body, ui.text(t("If the terminal shows a sign-in link, open it in your phone’s browser and follow the instructions.",
                    "如果终端显示登录链接，请在手机浏览器中打开并按提示操作。"), 14, MUTED, false), MATCH, WRAP);
        }
        ui.space(body, 12);
        TextView status = ui.text("", 14, AMBER, true);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setVisibility(View.GONE);
        ui.add(body, status, MATCH, WRAP);
        AlertDialog sheet = new AlertDialog.Builder(activity)
                .setTitle(t("Sign in to " + agent, "登录 " + agent))
                .setView(ui.scroll(body))
                .setNegativeButton(t("Done", "完成"), null)
                .setPositiveButton(t("Check again", "重新检查"), null)
                .create();
        dialog = sheet;
        sheet.setOnDismissListener(view -> { if (dialog == sheet) dismiss(); });
        sheet.show();
        sheet.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> check(sheet, status, recheck));
    }

    void update() {
        if (dialog != null && !active()) dismiss();
    }

    void dismiss() {
        if (pending != null) pending.set(false);
        pending = null;
        scope = null;
        AlertDialog old = dialog;
        dialog = null;
        if (old != null) old.dismiss();
    }

    private boolean active() {
        return dialog != null && dialog.isShowing() && !activity.isFinishing() && !activity.isDestroyed()
                && scope.getAsBoolean();
    }

    private void check(AlertDialog sheet, TextView status, Recheck recheck) {
        if (dialog != sheet || pending != null) return;
        if (!active()) {
            dismiss();
            return;
        }
        AtomicBoolean running = new AtomicBoolean(true);
        pending = running;
        sheet.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
        status.setText(t("Checking this computer…", "正在检查这台电脑…"));
        status.setVisibility(View.VISIBLE);
        recheck.run(running::get, result -> activity.runOnUiThread(() -> {
            if (pending != running || !running.get()) return;
            running.set(false);
            pending = null;
            if (!active() || result == Result.READY) {
                dismiss();
                return;
            }
            sheet.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(true);
            status.setText(result == Result.SIGNED_OUT
                    ? t("Still signed out. Finish signing in on this computer, then check again.",
                        "仍未登录。请先在这台电脑上完成登录，再重新检查。")
                    : t("Could not verify sign-in on this computer. Try again when it is connected.",
                        "无法核实这台电脑的登录状态。请确认连接后重试。"));
        }));
    }

    private void copy(String command) {
        ClipboardManager clipboard = activity.getSystemService(ClipboardManager.class);
        if (clipboard == null) return;
        clipboard.setPrimaryClip(ClipData.newPlainText(t("Login command", "登录命令"), command));
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(activity, t("Copied", "已复制"), Toast.LENGTH_SHORT).show();
    }

    private static String command(String driver) {
        return switch (driver) {
            case "claude" -> "claude";
            case "codex" -> "codex login";
            case "antigravity" -> "hermesh agent login antigravity";
            case "copilot" -> "copilot";
            case "opencode" -> "opencode auth login";
            case "qoder" -> "qodercli";
            case "qoder-cn" -> "qoderclicn";
            case "qwen" -> "qwen";
            case "kimi" -> "kimi";
            case "codebuddy" -> "codebuddy";
            case "grok" -> "grok";
            case "auggie" -> "auggie login";
            default -> "";
        };
    }

    private String t(String en, String zh) { return ui.t(en, zh); }
}
