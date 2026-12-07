package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.widget.LinearLayout;
import android.widget.Toast;

import org.json.JSONObject;

import java.net.URI;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import static ai.hermesh.android.HermeshUi.*;

/** Shows connection information; pairing and signing remain in the existing request review. */
final class AgentPairingGuide {
    // The public hosted connector documented in README and used in the iPhone guide.
    private static final String OFFICIAL_CENTER = "https://hermesh.io";
    static final String OFFICIAL_RELAY = "https://connect.hermesh.io";
    private static final String OFFICIAL_MCP = "https://mcp.hermesh.io/mcp";

    static AlertDialog show(Activity activity, Supplier<JSONObject> currentStatus) {
        return show(activity, currentStatus, value -> {
            ClipboardManager clipboard = activity.getSystemService(ClipboardManager.class);
            if (clipboard != null) clipboard.setPrimaryClip(ClipData.newPlainText("Hermesh", value));
        });
    }

    static AlertDialog show(Activity activity, Supplier<JSONObject> currentStatus, Consumer<String> copy) {
        JSONObject status = currentStatus.get();
        if (!trusted(status)) return null;
        HermeshUi ui = new HermeshUi(activity);
        LinearLayout layout = ui.column();
        ui.pad(layout, 20, 9, 20, 13);
        heading(ui, layout, ui.t("CLI · Recommended", "CLI · 推荐"));
        line(ui, layout, ui.t("The agent keeps its own key. The relay cannot act as the agent.",
                "密钥由智能体自己保管，中继无法代替它操作。"));
        String address = cliAddress(status);
        if (address.isEmpty()) {
            line(ui, layout, ui.t("No verified connection address is available for this workspace.",
                    "当前工作台没有可核对的连接地址。"));
        } else {
            line(ui, layout, ui.t("1. Use this connection address to sign in with the Hermesh CLI on the device running the agent.",
                    "1. 在运行智能体的设备上，用此连接地址登录 Hermesh CLI。"));
            line(ui, layout, address);
            copyAction(activity, ui, layout, ui.t("Copy connection address", "复制连接地址"), address,
                    status, currentStatus, AgentPairingGuide::cliAddress, copy);
            line(ui, layout, ui.t("2. Ask the agent to show its verification code. Refresh Agent grants, open its request, and compare the codes before choosing access.",
                    "2. 请智能体显示验证码。刷新“智能体授权”并打开请求，核对验证码后再选择访问范围。"));
        }

        heading(ui, layout, ui.t("MCP", "MCP"));
        line(ui, layout, ui.t("The MCP server holds the agent’s key and can act within the access you approve.",
                "MCP 服务器保管智能体的密钥，可以在你批准的范围内代它操作。"));
        String endpoint = mcpEndpoint(status);
        if (!status.optBoolean("mcpAllowed")) {
            line(ui, layout, ui.t("MCP connections are off. You can review that separate setting under Agent grants.",
                    "MCP 连接已关闭。可在“智能体授权”中查看这项单独的设置。"));
        } else if (!status.optBoolean("relayConnected")) {
            line(ui, layout, ui.t("Reconnect to your workspace before setting up an MCP connection.",
                    "请先重新连接工作台，再配置 MCP 连接。"));
        } else if (endpoint.isEmpty()) {
            line(ui, layout, ui.t("Ask your workspace administrator for this workspace’s MCP setup instructions.",
                    "请向工作台管理员获取本工作台的 MCP 配置说明。"));
        } else {
            line(ui, layout, ui.t("Add this connector in the chat app and follow its sign-in flow. Then refresh Agent grants and review the request.",
                    "在聊天应用中添加此连接器并完成登录，再刷新“智能体授权”并审查请求。"));
            line(ui, layout, endpoint);
            copyAction(activity, ui, layout, ui.t("Copy MCP connector address", "复制 MCP 连接器地址"), endpoint,
                    status, currentStatus, AgentPairingGuide::mcpEndpoint, copy);
        }
        return new AlertDialog.Builder(activity).setTitle(ui.t("Connect an agent", "连接智能体"))
                .setView(ui.scroll(layout)).setPositiveButton(android.R.string.ok, null).show();
    }

    static String cliAddress(JSONObject status) {
        if (!trusted(status)) return "";
        String address = status.optString("connectAddress");
        if (address.isEmpty() || address.chars().anyMatch(ch -> ch < 0x21 || ch > 0x7e)) return "";
        try {
            PairingAddress parsed = PairingAddress.parse(address);
            return parsed.inviteKey.isEmpty() && parsed.owner.equals(status.optString("ownerId"))
                    && PairingAddress.sameRelay(parsed.relay, status.optString("relayUrl")) ? address : "";
        } catch (IllegalArgumentException invalid) {
            return "";
        }
    }

    static String mcpEndpoint(JSONObject status) {
        if (cliAddress(status).isEmpty() || !status.optBoolean("hosted") || !status.optBoolean("relayConnected")
                || !status.optBoolean("mcpAllowed")) return "";
        String relay = status.optString("relayUrl");
        if (!PairingAddress.sameRelay(relay, OFFICIAL_CENTER) && !PairingAddress.sameRelay(relay, OFFICIAL_RELAY)) {
            return "";
        }
        String console = status.optString("consoleUrl");
        return OFFICIAL_CENTER.equals(HostedSignIn.centerFromConsole(console))
                && !URI.create(console).getRawAuthority().endsWith(":") ? OFFICIAL_MCP : "";
    }

    private static boolean trusted(JSONObject status) {
        return status != null && status.optBoolean("initialized") && !status.optBoolean("signedOut")
                && !status.optBoolean("removed") && !status.optBoolean("machineOnly")
                && status.optString("ownerId").matches("o_[a-z2-7]{24}")
                && !status.optString("deviceKeyId").isEmpty();
    }

    private static void copyAction(Activity activity, HermeshUi ui, LinearLayout layout, String label, String value,
                                   JSONObject initialStatus, Supplier<JSONObject> currentStatus,
                                   Function<JSONObject, String> address, Consumer<String> copy) {
        String owner = initialStatus.optString("ownerId");
        String device = initialStatus.optString("deviceKeyId");
        ui.add(layout, ui.action(label, false, () -> {
            JSONObject now = currentStatus.get();
            if (trusted(now) && owner.equals(now.optString("ownerId")) && device.equals(now.optString("deviceKeyId"))
                    && value.equals(address.apply(now))) copy.accept(value);
            else Toast.makeText(activity, ui.t("Workspace settings changed. Reopen the guide.",
                    "工作台设置已变化，请重新打开指引。"), Toast.LENGTH_SHORT).show();
        }), MATCH, WRAP);
    }

    private static void heading(HermeshUi ui, LinearLayout layout, String label) {
        ui.space(layout, 10);
        ui.add(layout, ui.title(label, 16), MATCH, WRAP);
    }

    private static void line(HermeshUi ui, LinearLayout layout, String message) {
        ui.space(layout, 6);
        ui.add(layout, ui.text(message, 14, MUTED, false), MATCH, WRAP);
    }
}
