package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.graphics.Typeface;
import android.os.Build;
import android.os.PersistableBundle;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.net.URI;

/** Instructions for adding the user's own execution computer to the active workspace. */
final class MachinePairingGuide {
    private static final String DOWNLOAD = "https://hermesh.io/download";
    private static final String RELEASE = "https://github.com/hermeshai/hermesh/releases/latest/download/";
    private static final String SHELL = "curl -fsSL " + RELEASE + "install.sh | sh";
    private static final String POWERSHELL_DOWNLOAD = "irm " + RELEASE + "install.ps1";

    enum Platform { MAC, WINDOWS, LINUX }

    private final Activity activity;
    private final HermeshUi ui;
    private final LinearLayout content;
    private final String address;
    private final boolean hosted;
    private final boolean hostedQr;
    private final Runnable reviewPending;
    private final Runnable enterCode;
    private final Runnable scanCode;
    private AlertDialog dialog;
    private Platform platform = Platform.MAC;
    private boolean app = true;
    private boolean pinned;

    static AlertDialog show(Activity activity, JSONObject status, Runnable reviewPending, Runnable enterCode) {
        return show(activity, status, reviewPending, enterCode, null);
    }

    static AlertDialog show(Activity activity, JSONObject status, Runnable reviewPending, Runnable enterCode,
                            Runnable scanCode) {
        if (!active(status) || activity.isFinishing() || activity.isDestroyed()) return null;
        return new MachinePairingGuide(activity, status, reviewPending, enterCode, scanCode).show();
    }

    private MachinePairingGuide(Activity activity, JSONObject status, Runnable reviewPending, Runnable enterCode,
                               Runnable scanCode) {
        this.activity = activity;
        this.ui = new HermeshUi(activity);
        this.content = ui.column();
        this.address = workspaceAddress(status);
        this.hosted = status.optBoolean("hosted");
        this.hostedQr = scanCode != null && officialHostedScope(status) != null;
        this.reviewPending = reviewPending;
        this.enterCode = enterCode;
        this.scanCode = scanCode;
        ui.pad(content, 22, 6, 22, 16);
    }

    private AlertDialog show() {
        dialog = new AlertDialog.Builder(activity)
                .setTitle(ui.t("Add a machine", "添加机器"))
                .setView(ui.scroll(content))
                .setPositiveButton(ui.t("Done", "完成"), null)
                .create();
        render();
        dialog.show();
        return dialog;
    }

    private void render() {
        content.removeAllViews();
        text(ui.t("Choose the system on the computer you want to add to this workspace.",
                "选择要加入此工作台的电脑系统。"), MUTED);
        ui.space(content, 10);
        LinearLayout systems = ui.row();
        for (Platform option : Platform.values()) {
            if (systems.getChildCount() > 0) ui.space(systems, 6);
            choice(systems, switch (option) {
                case MAC -> "Mac";
                case WINDOWS -> "Windows";
                case LINUX -> "Linux";
            }, platform == option, () -> {
                platform = option;
                pinned = false;
                render();
            });
        }
        ui.add(content, systems, MATCH, WRAP);
        boolean useApp = platform != Platform.LINUX && app;
        if (platform != Platform.LINUX) {
            ui.space(content, 8);
            LinearLayout methods = ui.row();
            choice(methods, ui.t("Install the app", "安装桌面应用"), useApp, () -> {
                app = true;
                pinned = false;
                render();
            });
            ui.space(methods, 6);
            choice(methods, ui.t("Terminal command", "终端命令"), !useApp, () -> {
                app = false;
                pinned = false;
                render();
            });
            ui.add(content, methods, MATCH, WRAP);
        }
        ui.space(content, 16);
        if (useApp) appSteps();
        else if (hostedQr && !pinned) qrTerminalSteps();
        else {
            terminalSteps();
            if (hostedQr) switchTerminal(ui.t("Use a pairing QR code instead", "改用配对二维码"), false);
        }
        ui.space(content, 12);
        action(ui.t("Review pairing requests", "查看配对请求"), () -> next(reviewPending));
        ui.space(content, 8);
        action(ui.t("Enter a pairing code", "输入配对码"), () -> next(enterCode));
    }

    private void appSteps() {
        text(ui.t("1. Open the download page on that computer and install Hermesh.",
                "1. 在那台电脑上打开下载页并安装 Hermesh。"), INK);
        copyable(DOWNLOAD, ui.t("Copy download link", "复制下载链接"), false);
        ui.space(content, 10);
        if (hosted) {
            text(ui.t("2. Open Hermesh and sign in with the same account.",
                    "2. 打开 Hermesh，登录同一个账号。"), INK);
        } else if (!address.isEmpty()) {
            text(ui.t("2. Open Hermesh, choose to join an existing workspace, and paste this address.",
                    "2. 打开 Hermesh，选择加入现有工作台，然后粘贴此地址。"), INK);
            copyable(address, ui.t("Copy connection address", "复制连接地址"), true);
        } else {
            unavailable();
        }
        text(ui.t("3. Leave Trusted device off if the computer should only run agents. Review the request on this phone.",
                "3. 如果只让这台电脑运行智能体，请保持「可信设备」关闭。然后在此手机上查看配对请求。"), INK);
    }

    private void terminalSteps() {
        if (address.isEmpty()) {
            unavailable();
            return;
        }
        terminalIntro();
        copyable(installCommand(platform, address), ui.t("Copy install command", "复制安装命令"), true);
        ui.space(content, 10);
        text(hosted
                ? ui.t("2. When the terminal shows a verification code, open pairing requests here and compare the codes before approving.",
                        "2. 终端显示验证码后，在这里查看配对请求。核对两处验证码一致后再批准。")
                : ui.t("2. Enter the pairing code shown in the terminal. If the terminal shows a verification code instead, compare it in pairing requests before approving.",
                        "2. 输入终端显示的配对码。如果终端显示的是验证码，请在配对请求中核对一致后再批准。"), INK);
    }

    private void qrTerminalSteps() {
        terminalIntro();
        copyable(platform == Platform.WINDOWS ? POWERSHELL_DOWNLOAD + " | iex" : SHELL,
                ui.t("Copy install command", "复制安装命令"), false);
        ui.space(content, 10);
        text(ui.t("2. Scan the pairing QR code shown on that computer. Review the request here before approving.",
                "2. 扫描那台电脑显示的配对二维码。核对请求后再批准。"), INK);
        action(ui.t("Scan the code", "扫描二维码"), () -> next(scanCode));
        if (!address.isEmpty()) {
            switchTerminal(ui.t("Use the workspace connection address instead", "改用工作台连接地址"), true);
        }
    }

    private void terminalIntro() {
        text(platform == Platform.WINDOWS
                ? ui.t("1. Run this in PowerShell on that computer, as the user who will run the coding agents.",
                        "1. 在那台电脑上，用运行编码智能体的账号打开 PowerShell，并执行以下命令。")
                : ui.t("1. Run this in a terminal on that computer, as the user who will run the coding agents.",
                        "1. 在那台电脑上，用运行编码智能体的账号打开终端，并执行以下命令。"), INK);
    }

    private void switchTerminal(String label, boolean useAddress) {
        ui.space(content, 8);
        action(label, () -> {
            pinned = useAddress;
            render();
        });
    }

    private void unavailable() {
        text(ui.t("The connection address is unavailable. Reconnect this workspace, or enter a pairing code you already have.",
                "暂时无法获取连接地址。请重新连接工作台，或输入你已有的配对码。"), MUTED);
    }

    private void text(String value, int color) {
        ui.add(content, ui.text(value, 14, color, false), MATCH, WRAP);
    }

    private void action(String label, Runnable action) {
        ui.add(content, ui.action(label, false, action), MATCH, WRAP);
    }

    private void choice(LinearLayout row, String label, boolean selected, Runnable action) {
        TextView button = ui.action(label, selected, action);
        button.setSelected(selected);
        ui.flex(row, button);
    }

    private void copyable(String value, String label, boolean sensitive) {
        TextView display = ui.text(value, 13, INK, false);
        display.setTypeface(Typeface.MONOSPACE);
        display.setTextIsSelectable(true);
        display.setTextDirection(android.view.View.TEXT_DIRECTION_LTR);
        ui.pad(display, 10, 9, 10, 9);
        display.setBackground(ui.shape(LIGHT, 10, 0));
        ui.space(content, 5);
        ui.add(content, display, MATCH, WRAP);
        ui.space(content, 4);
        action(label, () -> copy(value, sensitive));
    }

    private void copy(String value, boolean sensitive) {
        ClipboardManager clipboard = activity.getSystemService(ClipboardManager.class);
        if (clipboard == null) return;
        ClipData data = ClipData.newPlainText("Hermesh", value);
        if (sensitive) {
            ClipDescription description = data.getDescription();
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
            description.setExtras(extras);
        }
        clipboard.setPrimaryClip(data);
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(activity, ui.t("Copied", "已复制"), Toast.LENGTH_SHORT).show();
    }

    private void next(Runnable action) {
        if (!dialog.isShowing() || activity.isFinishing() || activity.isDestroyed()) return;
        dialog.dismiss();
        action.run();
    }

    private static boolean active(JSONObject status) {
        return status != null && status.optBoolean("initialized") && !status.optBoolean("signedOut")
                && !status.optBoolean("removed") && status.optString("ownerId").matches("o_[a-z2-7]{24}");
    }

    static PairingApprovalScan.Scope officialHostedScope(JSONObject status) {
        if (!active(status) || !status.optBoolean("hosted") || !status.optBoolean("relayConnected")
                || status.optBoolean("machineOnly")) return null;
        PairingApprovalScan.Scope scope = PairingApprovalScan.Scope.from(status);
        if (scope == null || !scope.device().matches("[a-z2-7]{52}")) return null;
        try {
            URI relay = URI.create(scope.relay());
            if (!"https".equalsIgnoreCase(relay.getScheme()) || relay.getRawAuthority() == null
                    || relay.getRawAuthority().endsWith(":")) return null;
            return PairingAddress.sameRelay(scope.relay(), AgentPairingGuide.OFFICIAL_RELAY)
                    || PairingAddress.sameRelay(scope.relay(), HostedSignIn.OFFICIAL_CENTER) ? scope : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    static String workspaceAddress(JSONObject status) {
        if (!active(status)) return "";
        try {
            PairingAddress address = PairingAddress.parse(status.optString("connectAddress"));
            URI relay = URI.create(address.relay);
            if (!address.inviteKey.isEmpty() || !status.optString("ownerId").equals(address.owner)
                    || !relay.equals(URI.create(PairingAddress.server(status.optString("relayUrl"))))) return "";
            return URI.create(address.relay + "/" + address.owner).toASCIIString();
        } catch (IllegalArgumentException invalid) {
            return "";
        }
    }

    static String installCommand(Platform platform, String address) {
        if (address.isEmpty()) return "";
        // POSIX shell and PowerShell escape literal apostrophes differently.
        return platform == Platform.WINDOWS ? "& ([scriptblock]::Create((" + POWERSHELL_DOWNLOAD + "))) '"
                + address.replace("'", "''") + "'" : SHELL + " -s -- '" + address.replace("'", "'\\''") + "'";
    }
}
