package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.MATCH;
import static ai.hermesh.android.HermeshUi.WRAP;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Alternate connection options, displayed over the welcome screen. */
final class OnboardingOtherWays {
    private static final int INK = 0xff0e0e11, CARD = 0xff19191f, WHITE = 0xfffafafa;
    private static final int MUTED = 0xffb1b1bf, HAIRLINE = 0xff3d3d4a, TILE = 0xff292931;

    record Actions(Runnable install, Runnable workspaces, Runnable join, Runnable setupRelay, Runnable appearance) {}

    private OnboardingOtherWays() {}

    static Dialog show(Activity activity, HermeshUi ui, boolean signedOut, Actions actions) {
        if (activity.isFinishing() || activity.isDestroyed()) return null;
        Dialog sheet = new Dialog(activity);
        sheet.setOwnerActivity(activity);
        sheet.requestWindowFeature(Window.FEATURE_NO_TITLE);
        sheet.setCanceledOnTouchOutside(true);

        LinearLayout panel = ui.column();
        panel.setBackground(ui.shape(INK, 26, HAIRLINE));
        ui.pad(panel, 16, 8, 16, 18);
        LinearLayout header = ui.row();
        ui.pad(header, 8, 0, 0, 2);
        TextView title = ui.title(ui.t("More options", "更多选项"), 20);
        title.setTextColor(WHITE);
        ui.flex(header, title);
        TextView close = ui.action(ui.t("Close", "关闭"), WHITE, TILE, 0, sheet::dismiss);
        ui.add(header, close, WRAP, WRAP);
        ui.add(panel, header, MATCH, WRAP);
        ui.space(panel, 8);

        LinearLayout body = ui.column();
        LinearLayout connection = card(ui);
        if (signedOut) {
            add(ui, connection, sheet, "shield", ui.t("Switch Hermesh account", "切换 Hermesh 账号"),
                    ui.t("Sign in with another account", "使用其他账号登录"), actions.workspaces());
        } else {
            add(ui, connection, sheet, "computer", ui.t("Not installed on a computer yet", "还没在电脑上安装"),
                    ui.t("Get Mac, Windows, or Linux setup steps", "查看 Mac、Windows 或 Linux 的安装步骤"), actions.install());
        }
        add(ui, connection, sheet, "gear", ui.t("Use your own server…", "使用自己的服务器…"),
                signedOut ? ui.t("Add another account to set up a self-hosted relay", "添加其他账号后设置自托管中继")
                        : ui.t("Set up a self-hosted relay", "设置自托管中继"), actions.setupRelay());
        if (connection.getChildCount() != 0) ui.add(body, connection, MATCH, WRAP);

        LinearLayout device = card(ui);
        add(ui, device, sheet, "next", ui.t("Join an existing workspace", "加入现有工作台"), "", actions.join());
        if (!signedOut) {
            add(ui, device, sheet, "shield", ui.t("Workspaces on this device", "此设备上的工作台"), "", actions.workspaces());
        }
        add(ui, device, sheet, "gear", ui.t("Appearance", "外观"), "", actions.appearance());
        if (device.getChildCount() != 0) {
            if (connection.getChildCount() != 0) ui.space(body, 12);
            ui.add(body, device, MATCH, WRAP);
        }
        ScrollView scroll = ui.scroll(body);
        scroll.setFillViewport(false);
        ui.add(panel, scroll, MATCH, WRAP);
        sheet.setContentView(panel);

        Window window = sheet.getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        window.setDimAmount(0.52f);
        window.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        sheet.show();
        window.setLayout(MATCH, WRAP);
        return sheet;
    }

    private static LinearLayout card(HermeshUi ui) {
        LinearLayout card = ui.column();
        card.setBackground(ui.shape(CARD, 20, HAIRLINE));
        card.setClipToOutline(true);
        return card;
    }

    private static void add(HermeshUi ui, LinearLayout group, Dialog sheet, String icon,
                            String title, String subtitle, Runnable next) {
        if (next == null) return;
        if (group.getChildCount() != 0) {
            View line = new View(group.getContext());
            line.setBackgroundColor(HAIRLINE);
            LinearLayout.LayoutParams dimensions = new LinearLayout.LayoutParams(MATCH, 1);
            dimensions.setMarginStart(ui.dp(59));
            group.addView(line, dimensions);
        }
        LinearLayout row = ui.row();
        row.setMinimumHeight(ui.dp(60));
        ui.pad(row, 12, 8, 12, 8);
        row.setBackground(ui.ripple(Color.TRANSPARENT, 0, 0, 0x24ffffff));
        ui.add(row, ui.icon(icon, null, MUTED, TILE, null), 34, 34);
        ui.space(row, 12);
        LinearLayout copy = ui.column();
        copy.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        ui.add(copy, ui.text(title, 15, WHITE, true), MATCH, WRAP);
        if (!subtitle.isEmpty()) {
            ui.space(copy, 3);
            ui.add(copy, ui.text(subtitle, 13, MUTED, false), MATCH, WRAP);
        }
        ui.flex(row, copy);
        ui.add(row, ui.icon("next", null, MUTED, Color.TRANSPARENT, null), 24, 28);
        row.setContentDescription(subtitle.isEmpty() ? title : title + "\n" + subtitle);
        row.setFocusable(true);
        row.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(Button.class.getName());
            }
        });
        row.setOnClickListener(v -> {
            Activity owner = sheet.getOwnerActivity();
            if (!sheet.isShowing() || owner.isFinishing() || owner.isDestroyed()) return;
            sheet.dismiss();
            next.run();
        });
        ui.add(group, row, MATCH, WRAP);
    }
}
