package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/** Shows how to prepare a computer that can approve the Android device. */
public final class InstallGuideActivity extends Activity {
    static final int RESULT_SCAN = RESULT_FIRST_USER;
    static final int RESULT_PASTE = RESULT_FIRST_USER + 1;
    static final int RESULT_LINUX_SIGN_IN = RESULT_FIRST_USER + 2;
    private static final String DOWNLOAD = "https://hermesh.io/download";
    private HermeshUi ui;

    @Override protected void onCreate(Bundle state) {
        Appearance.apply(this, Appearance.saved(this));
        super.onCreate(state);
        ui = new HermeshUi(this);
        LinearLayout root = OnboardingPage.mount(this, ui,
                ui.t("Install Hermesh on your computer", "先在电脑上安装 Hermesh"));
        LinearLayout content = ui.column();
        ui.pad(content, 18, 6, 18, 22);
        ui.add(content, ui.text(ui.t(
                "Your agents run on your computer. Hermesh on Android lets you reach them while you’re away.",
                "智能体在电脑上运行，离开电脑时也可以通过 Android 上的 Hermesh 联系它们。"), 15, MUTED, false), MATCH, WRAP);
        ui.space(content, 16);

        LinearLayout steps = ui.card(SURFACE, FAINT, 16);
        LinearLayout first = step(steps, 1, ui.t("Open the download page on your computer", "在电脑上打开下载页"));
        ui.space(first, 6);
        TextView address = ui.text(DOWNLOAD, 14, BLUE_INK, false);
        address.setTextIsSelectable(true);
        ui.add(first, address, MATCH, WRAP);
        ui.space(steps, 10);
        LinearLayout actions = ui.row();
        ui.flex(actions, ui.action(ui.t("Copy link", "复制链接"), false, this::copyDownload));
        ui.space(actions, 8);
        ui.flex(actions, ui.action(ui.t("Share link", "分享链接"), false, this::shareDownload));
        ui.add(steps, actions, MATCH, WRAP);
        ui.space(steps, 16);
        step(steps, 2, ui.t("Install and open Hermesh, then follow its setup.",
                "安装并打开 Hermesh，按照提示完成设置。"));
        ui.space(steps, 14);
        step(steps, 3, ui.t("Choose Add a Device to display an invitation QR code.",
                "选择「添加设备」，显示邀请二维码。"));
        ui.add(content, steps, MATCH, WRAP);

        ui.space(content, 16);
        ui.add(content, ui.action(ui.t("Scan QR code", "扫描二维码"), true, () -> finishWith(RESULT_SCAN)), MATCH, WRAP);
        ui.space(content, 8);
        ui.add(content, ui.action(ui.t("Paste an invitation", "粘贴邀请链接"), false,
                () -> finishWith(RESULT_PASTE)), MATCH, WRAP);
        ui.space(content, 8);
        ui.add(content, ui.action(ui.t("Only a Linux server?", "只有 Linux 服务器？"), false,
                () -> finishWith(RESULT_LINUX_SIGN_IN)), MATCH, WRAP);
        ui.flex(root, ui.scroll(content));
    }

    private LinearLayout step(LinearLayout list, int number, String label) {
        LinearLayout row = ui.row();
        row.setGravity(Gravity.TOP);
        ui.add(row, ui.pill(Integer.toString(number), BLUE_INK, BLUE_LIGHT), 38, WRAP);
        ui.space(row, 12);
        LinearLayout wording = ui.column();
        ui.pad(wording, 0, 3, 0, 0);
        ui.add(wording, ui.text(label, 15, INK, true), MATCH, WRAP);
        ui.flex(row, wording);
        ui.add(list, row, MATCH, WRAP);
        return wording;
    }

    private void copyDownload() {
        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
        if (clipboard == null) return;
        clipboard.setPrimaryClip(ClipData.newPlainText("Hermesh", DOWNLOAD));
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, ui.t("Copied", "已复制"), Toast.LENGTH_SHORT).show();
    }

    private void shareDownload() {
        Intent share = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, DOWNLOAD);
        startActivity(Intent.createChooser(share, ui.t("Share link", "分享链接")));
    }

    private void finishWith(int result) {
        setResult(result);
        finish();
    }
}
