package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import org.json.JSONObject;

/** Gives the other device setup instructions and follows the existing trusted-device approval inbox. */
final class TrustedDeviceSetup {
    private static final Pattern INVISIBLE = Pattern.compile("[\\p{Cc}\\p{Cf}]");
    private static final String DEVICE = "PAIRING_KIND_DEVICE";
    private final Activity activity;
    private final HermeshUi ui;
    private final Predicate<PairingApprovalScan.Scope> current;
    private final BiConsumer<JSONObject, PairingApprovalScan.Scope> review;
    private final Consumer<String> copy;
    private final Consumer<Intent> share;
    private final Runnable createInvite;
    private AlertDialog dialog;
    private LinearLayout body;
    private PairingApprovalScan.Scope scope;
    private JSONObject status;
    private List<JSONObject> requests = List.of();
    private Presentation shown;

    private record Pending(String code, String subject, String label) {}
    private record Presentation(boolean hosted, boolean connected, String address, List<Pending> requests) {}

    TrustedDeviceSetup(Activity activity, HermeshUi ui, Predicate<PairingApprovalScan.Scope> current,
                       BiConsumer<JSONObject, PairingApprovalScan.Scope> review, Consumer<String> copy,
                       Consumer<Intent> share, Runnable createInvite) {
        this.activity = activity;
        this.ui = ui;
        this.current = current;
        this.review = review;
        this.copy = copy;
        this.share = share;
        this.createInvite = createInvite;
    }

    AlertDialog show(JSONObject profile, List<JSONObject> requests) {
        PairingApprovalScan.Scope next = PairingApprovalScan.Scope.from(profile);
        if (next == null || !current.test(next)) return null;
        dismiss();
        scope = next;
        body = ui.column();
        ui.pad(body, 20, 10, 20, 14);
        AlertDialog sheet = new AlertDialog.Builder(activity).setTitle(t("Add a trusted device", "添加可信设备"))
                .setView(ui.scroll(body)).setPositiveButton(t("Done", "完成"), null).create();
        dialog = sheet;
        sheet.setOnDismissListener(ignored -> { if (dialog == sheet) reset(); });
        update(profile, requests);
        sheet.show();
        return sheet;
    }

    void update(JSONObject profile, List<JSONObject> rows) {
        if (dialog == null) return;
        if (!scope.matches(profile)) {
            dismiss();
            return;
        }
        status = profile;
        requests = List.copyOf(rows);
        List<Pending> visible = new ArrayList<>();
        boolean connected = profile.optBoolean("relayConnected");
        if (connected) {
            for (JSONObject row : requests) {
                if (pendingDevice(row)) visible.add(new Pending(row.optString("code"), row.optString("subjectId"),
                        row.optString("label")));
            }
        }
        Presentation next = new Presentation(profile.optBoolean("hosted"), connected, address(profile), visible);
        if (!next.equals(shown)) {
            shown = next;
            render(next);
        }
    }

    void dismiss() {
        AlertDialog previous = dialog;
        reset();
        if (previous != null) previous.dismiss();
    }

    private void reset() {
        dialog = null;
        body = null;
        scope = null;
        status = null;
        requests = List.of();
        shown = null;
    }

    private void render(Presentation next) {
        body.removeAllViews();
        heading(t("1. On the other device", "1. 在另一台设备上"));
        if (next.hosted()) {
            text(t("Install Hermesh and sign in with the same account.",
                    "安装 Hermesh，然后登录同一个账号。"), INK);
        } else {
            String address = next.address();
            text(t("Install Hermesh, choose your own server, then enter this connection address.",
                    "安装 Hermesh，选择使用自己的服务器，然后输入此连接地址。"), INK);
            if (!address.isEmpty()) {
                ui.space(body, 7);
                TextView value = ui.text(address, 14, INK, false);
                value.setTextIsSelectable(true);
                ui.add(body, value, MATCH, WRAP);
                LinearLayout actions = ui.row();
                ui.flex(actions, ui.action(t("Copy address", "复制地址"), false, () -> {
                    if (canAct() && address.equals(address(status))) copy.accept(address);
                }));
                ui.space(actions, 6);
                ui.flex(actions, ui.action(t("Send address…", "发送地址…"), false, () -> {
                    if (canAct() && address.equals(address(status))) {
                        Intent text = new Intent(Intent.ACTION_SEND).setType("text/plain")
                                .putExtra(Intent.EXTRA_TEXT, address);
                        share.accept(Intent.createChooser(text, t("Send connection address", "发送连接地址")));
                    }
                }));
                ui.space(body, 7);
                ui.add(body, actions, MATCH, WRAP);
            } else {
                text(t("This workspace’s connection address is not available.",
                        "此工作台的连接地址暂不可用。"), MUTED);
            }
        }
        ui.space(body, 14);
        heading(t("2. Approve it here", "2. 在此设备上批准"));
        for (Pending row : next.requests()) {
            String label = INVISIBLE.matcher(row.label()).replaceAll(" ").trim();
            if (label.length() > 80) label = label.substring(0, 79) + "…";
            if (label.isEmpty()) label = t("Unnamed device", "未命名设备");
            ui.space(body, 7);
            ui.add(body, ui.action(t("Review ", "核对：") + label, false,
                    () -> review(row.code(), row.subject())), MATCH, WRAP);
        }
        if (next.requests().isEmpty()) text(next.connected()
                ? t("Waiting for its request…", "正在等待另一台设备发来请求…")
                : t("Reconnect to receive pairing requests.", "重新连接后即可接收配对请求。"), MUTED);
        text(t("Compare the verification code when shown. If approval gives you two digits, enter them on the other device.",
                "如显示验证码，请核对两台设备上的验证码。如果批准后显示两位数字，请在另一台设备上输入。"), MUTED);
        if (next.connected()) {
            ui.space(body, 10);
            ui.add(body, ui.action(t("Show one-time invitation QR", "显示一次性邀请二维码"), false, () -> {
                if (!canAct() || !status.optBoolean("relayConnected")) return;
                dismiss();
                createInvite.run();
            }), MATCH, WRAP);
        }
    }

    private void review(String code, String subject) {
        if (!canAct() || !status.optBoolean("relayConnected")) return;
        List<JSONObject> matches = requests.stream().filter(row -> pendingDevice(row)
                && code.equals(row.optString("code")) && subject.equals(row.optString("subjectId")))
                .collect(java.util.stream.Collectors.toList());
        if (matches.size() != 1) return;
        PairingApprovalScan.Scope selected = scope;
        dismiss();
        review.accept(matches.get(0), selected);
    }

    private boolean canAct() { return dialog != null && scope.matches(status) && current.test(scope); }

    private static boolean pendingDevice(JSONObject row) {
        String code = row.optString("code");
        if (!DEVICE.equals(row.optString("kind")) || row.optString("subjectId").isEmpty()
                || code.isEmpty() || !code.equals(PairingApprovalScan.code(code))) return false;
        try {
            return Instant.parse(row.optString("expiresAt")).isAfter(Instant.now());
        } catch (DateTimeParseException invalid) {
            return false;
        }
    }

    private static String address(JSONObject profile) {
        return profile.optBoolean("hosted") ? "" : MachinePairingGuide.workspaceAddress(profile);
    }

    private void heading(String value) { ui.add(body, ui.title(value, 17), MATCH, WRAP); }

    private void text(String value, int color) {
        ui.space(body, 7);
        ui.add(body, ui.text(value, 14, color, false), MATCH, WRAP);
    }

    private String t(String en, String zh) { return ui.t(en, zh); }
}
