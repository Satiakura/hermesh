package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.widget.LinearLayout;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static ai.hermesh.android.HermeshUi.*;

/** Read-only connection health from the current owner replica. */
final class NetworkDiagnostics {
    interface Result {
        void complete(JSONObject snapshot, String error);
    }

    static void show(Activity activity, Consumer<Result> load, Runnable reconnect) {
        new NetworkDiagnostics(activity, load, reconnect).show();
    }

    private final Activity activity;
    private final Consumer<Result> load;
    private final Runnable reconnect;
    private final HermeshUi ui;
    private final LinearLayout body;
    private AlertDialog dialog;
    private int generation;

    private NetworkDiagnostics(Activity activity, Consumer<Result> load, Runnable reconnect) {
        this.activity = activity;
        this.load = load;
        this.reconnect = reconnect;
        ui = new HermeshUi(activity);
        body = ui.column();
        ui.pad(body, 20, 8, 20, 12);
    }

    private void show() {
        dialog = new AlertDialog.Builder(activity)
                .setTitle(ui.t("Network diagnostics", "网络诊断"))
                .setView(ui.scroll(body))
                .setNeutralButton(ui.t("Refresh", "刷新"), null)
                .setNegativeButton(ui.t("Reconnect", "重新连接"), null)
                .setPositiveButton(android.R.string.ok, null)
                .create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> refresh(false));
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v -> {
            reconnect.run();
            refresh(true);
        });
        refresh(false);
    }

    private void refresh(boolean requested) {
        int current = ++generation;
        load.accept((snapshot, error) -> activity.runOnUiThread(() -> {
            if (!dialog.isShowing() || current != generation) return;
            render(snapshot, error, requested);
        }));
    }

    private void render(JSONObject snapshot, String error, boolean requested) {
        body.removeAllViews();
        if (requested) {
            label(ui.t("Reconnection requested. Refresh to check the new status.",
                    "已请求重新连接。可刷新查看最新状态。"), MUTED, false);
            ui.space(body, 10);
        }
        section(ui.t("Connection path", "连接路径"));
        row(ui.t("This phone", "本机"), localNetwork(), "");
        JSONObject status = object(snapshot, "status");
        JSONObject relay = object(status, "relayHealth");
        String relayHost = Uri.parse(status.optString("relayUrl")).getHost();
        String relayPhase = phase(relay.optString("phase", status.optBoolean("relayConnected") ? "connected" : ""));
        long retries = relay.optLong("retryCount");
        String attempts = retries > 0 ? (ui.t("Failed attempts: ", "失败次数：") + retries) : "";
        row(ui.t("Relay", "中继"),
                join(relayHost, relayPhase, latency(relay), attempts), relay.optString("lastError"));
        if (error != null && !error.isBlank()) label(shortError(error), RED, false);

        section(ui.t("Machines", "机器"));
        JSONArray machines = snapshot == null ? null : snapshot.optJSONArray("machines");
        if (machines == null || machines.length() == 0) {
            label(ui.t("No machine information yet.", "暂无机器信息。"), MUTED, false);
            return;
        }
        for (int i = 0; i < machines.length(); i++) {
            JSONObject machine = machines.optJSONObject(i);
            if (machine == null) continue;
            JSONObject tunnel = object(machine, "tunnel");
            String tunnelPhase = phase(tunnel.optString("phase", machine.optBoolean("online") ? "online" : "offline"));
            String problem = tunnel.optString("lastError");
            if (problem.isEmpty()) problem = machine.optString("unreachable");
            row(machineName(machine), join(tunnelPhase, path(tunnel.optString("path")), latency(tunnel)), problem);
        }

        boolean hasHerSection = false;
        for (int i = 0; i < machines.length(); i++) {
            JSONObject machine = machines.optJSONObject(i);
            if (machine == null) continue;
            JSONObject her = machine.optJSONObject("her");
            if (her == null || !her.optBoolean("enabled")) continue;
            if (!hasHerSection) {
                section("Her");
                hasHerSection = true;
            }
            String state;
            if (!machine.optBoolean("online")) {
                state = ui.t("Machine offline", "机器离线");
            } else if (!her.optBoolean("running")) {
                state = ui.t("Not running", "未运行");
            } else if (!her.optBoolean("modelReady")) {
                state = ui.t("Running, model unavailable", "正在运行，模型不可用");
            } else {
                state = ui.t("Running, model ready", "正在运行，模型已就绪");
            }
            String path = path(object(machine, "tunnel").optString("path"));
            row(machineName(machine), join(state, path), her.optString("error"));
        }
    }

    private String localNetwork() {
        ConnectivityManager manager = activity.getSystemService(ConnectivityManager.class);
        if (manager == null) return phase("");
        Network network = manager.getActiveNetwork();
        NetworkCapabilities caps = network == null ? null : manager.getNetworkCapabilities(network);
        if (caps == null) return phase("offline");
        List<String> labels = new ArrayList<>();
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) labels.add(ui.t("Wi-Fi", "无线网络"));
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) labels.add(ui.t("Cellular", "移动网络"));
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) labels.add(ui.t("Ethernet", "有线网络"));
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) labels.add("VPN");
        if (labels.isEmpty()) labels.add(ui.t("Network available", "网络可用"));
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
            labels.add(ui.t("Internet access unverified", "互联网连通性未验证"));
        }
        return String.join(" · ", labels);
    }

    private String phase(String value) {
        return switch (value) {
            case "local" -> ui.t("Local", "本地");
            case "ready", "connected" -> ui.t("Connected", "已连接");
            case "online" -> ui.t("Online", "在线");
            case "dialing", "connecting" -> ui.t("Connecting", "正在连接");
            case "reconnecting", "retrying" -> ui.t("Reconnecting", "正在重新连接");
            case "offline" -> ui.t("Offline", "离线");
            case "unreachable" -> ui.t("Unreachable", "无法连接");
            case "idle" -> ui.t("Idle", "空闲");
            default -> ui.t("Unknown", "未知");
        };
    }

    private String path(String value) {
        return switch (value) {
            case "quic_lan" -> "QUIC LAN";
            case "quic_ipv6" -> "QUIC IPv6";
            case "direct_lan" -> ui.t("Direct LAN", "局域网直连");
            case "direct_ipv6" -> ui.t("Direct IPv6", "IPv6 直连");
            case "relay" -> ui.t("Relayed", "经中继");
            case "local" -> ui.t("Local", "本地");
            default -> "";
        };
    }

    private void section(String title) {
        ui.space(body, 12);
        ui.add(body, ui.title(title, 16), MATCH, WRAP);
        ui.space(body, 4);
    }

    private void row(String title, String detail, String error) {
        ui.space(body, 8);
        label(title, INK, true);
        if (!detail.isEmpty()) label(detail, MUTED, false);
        if (!error.isBlank() && !"offline".equals(error)) label(shortError(error), RED, false);
    }

    private void label(String value, int color, boolean bold) {
        ui.add(body, ui.text(value, bold ? 14 : 13, color, bold), MATCH, WRAP);
    }

    private static String shortError(String value) {
        String compact = value.replace('\n', ' ').replace('\r', ' ').strip();
        return compact.length() <= 240 ? compact : compact.substring(0, 239) + "…";
    }

    private static JSONObject object(JSONObject parent, String key) {
        JSONObject child = parent == null ? null : parent.optJSONObject(key);
        return child == null ? new JSONObject() : child;
    }

    private static String machineName(JSONObject machine) {
        return machine.optString("machineName", machine.optString("machineId"));
    }

    private static String latency(JSONObject health) {
        long rtt = health.optLong("rttMs");
        return rtt > 0 ? rtt + " ms" : "";
    }

    private static String join(String... values) {
        List<String> parts = new ArrayList<>();
        for (String value : values) if (value != null && !value.isBlank()) parts.add(value);
        return String.join(" · ", parts);
    }
}
