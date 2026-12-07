package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

final class MachinePairingGuideCases {
    private static final String OWNER = "o_abcdefghijklmnopqrstuvwx";
    private static final String OTHER_OWNER = "o_bcdefghijklmnopqrstuvwxy";
    private static final String DEVICE = "abcdefghijklmnopqrstuvwxyz234567abcdefghijklmnopqrst";
    private static final String RELAY = "http://[2001:db8::1]:8080/team'$(marker)/group";
    private static final String ADDRESS = RELAY + "/" + OWNER;
    private static final String OFFICIAL_RELAY = "https://connect.hermesh.io";
    private static final String OFFICIAL_ADDRESS = OFFICIAL_RELAY + "/" + OWNER;
    private static final String UNPINNED_SHELL = "curl -fsSL https://github.com/hermeshai/hermesh/releases/latest/download/install.sh | sh";
    private static final String UNPINNED_PS = "irm https://github.com/hermeshai/hermesh/releases/latest/download/install.ps1 | iex";

    static void verifyAddresses() throws Exception {
        JSONObject selfHosted = status(RELAY, ADDRESS, false);
        String address = MachinePairingGuide.workspaceAddress(selfHosted);
        require(ADDRESS.equals(address), "The exact workspace address must be kept, including IPv6 and the relay path");
        String shell = MachinePairingGuide.installCommand(MachinePairingGuide.Platform.LINUX, address);
        String windows = MachinePairingGuide.installCommand(MachinePairingGuide.Platform.WINDOWS, address);
        require(shell.equals("curl -fsSL https://github.com/hermeshai/hermesh/releases/latest/download/install.sh"
                        + " | sh -s -- 'http://[2001:db8::1]:8080/team'\\''$(marker)/group/" + OWNER + "'"),
                "The POSIX command must pass the whole address as one literal argument");
        require(windows.equals("& ([scriptblock]::Create((irm https://github.com/hermeshai/hermesh/releases/latest/download/install.ps1)))"
                        + " 'http://[2001:db8::1]:8080/team''$(marker)/group/" + OWNER + "'"),
                "The PowerShell command must pass the whole address as one literal argument");
        require(("https://relay.example.invalid/" + OWNER).equals(MachinePairingGuide.workspaceAddress(
                        status("https://relay.example.invalid", "relay.example.invalid/" + OWNER, true))),
                "Official connection addresses omit the HTTPS scheme");
        String unicodeRelay = "https://relay.example.invalid/that’s-yours";
        require(MachinePairingGuide.workspaceAddress(status(unicodeRelay, unicodeRelay + "/" + OWNER, true))
                        .contains("that%E2%80%99s-yours"), "Unicode shell quotes in a relay path must be URI encoded");
        require(MachinePairingGuide.workspaceAddress(status(RELAY, RELAY + "/" + OTHER_OWNER, false)).isEmpty()
                        && MachinePairingGuide.workspaceAddress(status(RELAY, "https://other.invalid/" + OWNER, false)).isEmpty()
                        && MachinePairingGuide.workspaceAddress(status(RELAY, ADDRESS + "?unsafe=1", false)).isEmpty()
                        && MachinePairingGuide.workspaceAddress(status(RELAY, ADDRESS, false).put("removed", true)).isEmpty()
                        && MachinePairingGuide.workspaceAddress(status(RELAY, ADDRESS, false).put("signedOut", true)).isEmpty(),
                "No command may use another profile, a substituted relay, or a URL other than the workspace address");
    }

    static void verify(Instrumentation test, Activity activity) throws Exception {
        verifyAddresses();
        HermeshUi ui = new HermeshUi(activity);
        JSONObject selfHosted = status(RELAY, ADDRESS, false);
        JSONObject hosted = status(RELAY, ADDRESS, true);
        JSONObject official = status(OFFICIAL_RELAY, OFFICIAL_ADDRESS, true);
        JSONObject withoutAddress = status(OFFICIAL_RELAY, "", true);
        require(new PairingApprovalScan.Scope(OWNER, DEVICE, OFFICIAL_RELAY)
                        .equals(MachinePairingGuide.officialHostedScope(official)),
                "Hosted installer and scanner must identify the same exact owner, device, and relay");
        require(MachinePairingGuide.officialHostedScope(status(OFFICIAL_RELAY, OFFICIAL_ADDRESS, false)) == null
                        && MachinePairingGuide.officialHostedScope(status(
                                "https://connect.hermesh.io.example.invalid", "", true)) == null
                        && MachinePairingGuide.officialHostedScope(status(OFFICIAL_RELAY + "/other", "", true)) == null
                        && MachinePairingGuide.officialHostedScope(status("http://connect.hermesh.io", "", true)) == null
                        && MachinePairingGuide.officialHostedScope(status(OFFICIAL_RELAY + ":444", "", true)) == null
                        && MachinePairingGuide.officialHostedScope(status(OFFICIAL_RELAY, "", true)
                                .put("deviceKeyId", "not-a-device")) == null
                        && MachinePairingGuide.officialHostedScope(status(OFFICIAL_RELAY, "", true)
                                .put("relayConnected", false)) == null
                        && MachinePairingGuide.officialHostedScope(status(OFFICIAL_RELAY, "", true)
                                .put("machineOnly", true)) == null,
                "A similar host, different relay path, invalid device or unavailable workspace must not use official QR onboarding");
        JSONObject invalid = status(RELAY, RELAY + "/" + OTHER_OWNER, false);
        JSONObject signedOut = status(RELAY, ADDRESS, false).put("signedOut", true);
        AtomicInteger reviewed = new AtomicInteger();
        AtomicInteger codes = new AtomicInteger();
        AtomicInteger scans = new AtomicInteger();
        String scan = ui.t("Scan the code", "扫描二维码");
        String confirmPinned = ui.t("Use the workspace connection address instead", "改用工作台连接地址");
        String useQr = ui.t("Use a pairing QR code instead", "改用配对二维码");
        onMain(test, () -> {
            require(MachinePairingGuide.show(activity, signedOut, reviewed::incrementAndGet, codes::incrementAndGet) == null,
                    "A signed-out workspace cannot expose pairing guidance");
            AlertDialog sheet = MachinePairingGuide.show(activity, selfHosted, reviewed::incrementAndGet, codes::incrementAndGet);
            try {
                require(find(sheet, "https://hermesh.io/download") != null && find(sheet, ADDRESS) != null,
                        "The desktop app path shows the official download and this workspace's address");
                click(sheet, "Windows");
                click(sheet, ui.t("Terminal command", "终端命令"));
                require(find(sheet, MachinePairingGuide.installCommand(MachinePairingGuide.Platform.WINDOWS, ADDRESS)) != null
                                && find(sheet, ui.t("Copy install command", "复制安装命令")) != null,
                        "Windows shows the pinned PowerShell install step");
                click(sheet, "Linux");
                require(find(sheet, MachinePairingGuide.installCommand(MachinePairingGuide.Platform.LINUX, ADDRESS)) != null
                                && find(sheet, ui.t("Install the app", "安装桌面应用")) == null,
                        "Linux goes directly to the shell install step");
                require(reviewed.get() == 0 && codes.get() == 0, "Changing guide options cannot start a pairing action");
                click(sheet, ui.t("Enter a pairing code", "输入配对码"));
                require(!sheet.isShowing() && codes.get() == 1 && reviewed.get() == 0,
                        "Manual pairing closes the sheet and opens only the code entry");
            } finally {
                sheet.dismiss();
            }

            AlertDialog hostedSheet = MachinePairingGuide.show(activity, hosted, reviewed::incrementAndGet,
                    codes::incrementAndGet, scans::incrementAndGet);
            try {
                require(find(hostedSheet, ui.t("2. Open Hermesh and sign in with the same account.",
                        "2. 打开 Hermesh，登录同一个账号。")) != null, "A hosted app pairs through the same account");
                click(hostedSheet, "Linux");
                require(find(hostedSheet, ui.t(
                        "2. When the terminal shows a verification code, open pairing requests here and compare the codes before approving.",
                        "2. 终端显示验证码后，在这里查看配对请求。核对两处验证码一致后再批准。")) != null
                                && find(hostedSheet, scan) == null && find(hostedSheet, UNPINNED_SHELL) == null,
                        "A different hosted relay stays on its verified pinned path and explains the verification comparison");
                click(hostedSheet, ui.t("Review pairing requests", "查看配对请求"));
                require(!hostedSheet.isShowing() && codes.get() == 1 && reviewed.get() == 1,
                        "Review opens the existing inbox without submitting an approval");
            } finally {
                hostedSheet.dismiss();
            }

            AlertDialog officialSheet = MachinePairingGuide.show(activity, official, reviewed::incrementAndGet,
                    codes::incrementAndGet, scans::incrementAndGet);
            try {
                click(officialSheet, "Windows");
                click(officialSheet, ui.t("Terminal command", "终端命令"));
                require(find(officialSheet, UNPINNED_PS) != null && find(officialSheet, scan) != null
                                && find(officialSheet, MachinePairingGuide.installCommand(
                                        MachinePairingGuide.Platform.WINDOWS, OFFICIAL_ADDRESS)) == null,
                        "Official hosted Windows uses the fixed installation command with no workspace address");
                click(officialSheet, confirmPinned);
                require(find(officialSheet, MachinePairingGuide.installCommand(
                                MachinePairingGuide.Platform.WINDOWS, OFFICIAL_ADDRESS)) != null
                                && find(officialSheet, scan) == null,
                        "The explicit fallback pins the exact active workspace and no longer offers the scanner");
                click(officialSheet, useQr);
                click(officialSheet, "Linux");
                require(find(officialSheet, UNPINNED_SHELL) != null && find(officialSheet, scan) != null
                                && reviewed.get() == 1 && codes.get() == 1 && scans.get() == 0,
                        "Just opening and switching guide options cannot initiate setup, a scan or an approval");
                click(officialSheet, scan);
                require(!officialSheet.isShowing() && scans.get() == 1 && reviewed.get() == 1 && codes.get() == 1,
                        "Scan opens only the existing approval scanner and closes the guide");
            } finally {
                officialSheet.dismiss();
            }

            AlertDialog noAddress = MachinePairingGuide.show(activity, withoutAddress, reviewed::incrementAndGet,
                    codes::incrementAndGet, scans::incrementAndGet);
            try {
                click(noAddress, "Linux");
                require(find(noAddress, UNPINNED_SHELL) != null && find(noAddress, scan) != null
                                && find(noAddress, confirmPinned) == null,
                        "Official QR onboarding still works when no pinned workspace address can be verified");
                click(noAddress, ui.t("Enter a pairing code", "输入配对码"));
                require(!noAddress.isShowing() && codes.get() == 2 && scans.get() == 1,
                        "The hosted QR path has an independent manual fallback");
            } finally {
                noAddress.dismiss();
            }

            AlertDialog blocked = MachinePairingGuide.show(activity, invalid, reviewed::incrementAndGet, codes::incrementAndGet);
            try {
                click(blocked, "Linux");
                require(find(blocked, ui.t("Copy install command", "复制安装命令")) == null
                                && find(blocked, ui.t("Enter a pairing code", "输入配对码")) != null,
                        "An invalid address cannot generate a command, but existing manual pairing stays available");
            } finally {
                blocked.dismiss();
            }
        });
    }

    private static JSONObject status(String relay, String address, boolean hosted) throws Exception {
        return new JSONObject().put("initialized", true).put("ownerId", OWNER).put("deviceKeyId", DEVICE)
                .put("connectAddress", address).put("relayUrl", relay).put("relayConnected", true).put("hosted", hosted);
    }

    private static void click(AlertDialog dialog, String label) {
        View view = find(dialog, label);
        require(view != null && view.performClick(), "Missing action: " + label);
    }

    private static View find(AlertDialog dialog, String label) {
        return find(dialog.getWindow().getDecorView(), label);
    }

    private static View find(View current, String label) {
        if (current instanceof TextView text && label.contentEquals(text.getText())) return current;
        if (current instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View view = find(group.getChildAt(i), label);
                if (view != null) return view;
            }
        }
        return null;
    }

    private static void onMain(Instrumentation test, Runnable check) {
        AtomicReference<Throwable> error = new AtomicReference<>();
        test.runOnMainSync(() -> {
            try {
                check.run();
            } catch (Throwable failure) {
                error.set(failure);
            }
        });
        if (error.get() != null) throw new AssertionError("Machine pairing guide smoke failed", error.get());
    }

    private static void require(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
}
