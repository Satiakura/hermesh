package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.GREEN;
import static ai.hermesh.android.HermeshUi.GREEN_LIGHT;
import static ai.hermesh.android.HermeshUi.INK;
import static ai.hermesh.android.HermeshUi.LIGHT;
import static ai.hermesh.android.HermeshUi.MATCH;
import static ai.hermesh.android.HermeshUi.MUTED;
import static ai.hermesh.android.HermeshUi.WRAP;

import android.app.Activity;
import android.app.AlertDialog;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Wait for the exact approved computer in the selected workspace's live machine list. */
final class MachineJoining {
    private final Activity activity;
    private final HermeshUi ui;
    private final Supplier<JSONObject> world;
    private final Predicate<PairingApprovalScan.Scope> canOpen;
    private final Consumer<JSONObject> openMachine;
    private MachinePairingReview.Approved approval;
    private AlertDialog dialog;
    private LinearLayout body;
    private Boolean joined;

    MachineJoining(Activity activity, HermeshUi ui, Supplier<JSONObject> world,
                   Predicate<PairingApprovalScan.Scope> canOpen, Consumer<JSONObject> openMachine) {
        this.activity = activity;
        this.ui = ui;
        this.world = world;
        this.canOpen = canOpen;
        this.openMachine = openMachine;
    }

    void show(MachinePairingReview.Approved result) {
        if (activity.isFinishing() || activity.isDestroyed() || !inWorkspace(result, world.get())) return;
        dismiss();
        approval = result;
        body = ui.column();
        body.setGravity(Gravity.CENTER_HORIZONTAL);
        ui.pad(body, 24, 18, 24, 10);
        AlertDialog shown = new AlertDialog.Builder(activity)
                .setTitle(ui.t("Computer pairing", "电脑配对")).setView(ui.scroll(body))
                .setPositiveButton(ui.t("Done", "完成"), null).create();
        dialog = shown;
        shown.setOnDismissListener(ignored -> { if (dialog == shown) dismiss(); });
        update();
        shown.show();
    }

    void update() {
        if (approval == null) return;
        JSONObject snapshot = world.get();
        if (!inWorkspace(approval, snapshot)) {
            dismiss();
            return;
        }
        boolean online = onlineMachine(approval, snapshot) != null;
        if (joined == null || joined != online) {
            joined = online;
            render(approval, online);
        }
    }

    void dismiss() {
        AlertDialog old = dialog;
        dialog = null;
        body = null;
        approval = null;
        joined = null;
        if (old != null) old.dismiss();
    }

    private void render(MachinePairingReview.Approved result, boolean online) {
        body.removeAllViews();
        String name = result.name();
        if (online) {
            ui.add(body, ui.pill(ui.t("✓ Joined", "✓ 已加入"), GREEN, GREEN_LIGHT), WRAP, WRAP);
            ui.space(body, 14);
            line(ui.title(ui.t("“" + name + "” joined", "“" + name + "”已加入"), 20));
            line(ui.text(ui.t("Add projects on this computer’s page.", "可在这台电脑的页面中添加项目。"), 14, MUTED, false));
            ui.space(body, 20);
            ui.add(body, ui.action(ui.t("Open " + name, "打开 " + name), true, () -> {
                if (approval != result) return;
                JSONObject machine = onlineMachine(result, world.get());
                if (machine == null) {
                    update();
                    return;
                }
                dismiss();
                openMachine.accept(machine);
            }), MATCH, WRAP);
        } else {
            if (!result.digits().isEmpty()) {
                line(ui.title(ui.t("Type these digits on “" + name + "”", "在“" + name + "”上输入这两位数字"), 20));
                ui.space(body, 14);
                TextView digits = ui.pill(result.digits(), INK, LIGHT);
                digits.setTextSize(30);
                digits.setLetterSpacing(0.18f);
                ui.add(body, digits, WRAP, WRAP);
                ui.space(body, 12);
                line(ui.text(ui.t("They prove the approval came from your own device.", "用于确认这次批准来自你的设备。"),
                        14, MUTED, false));
                ui.space(body, 16);
            }
            LinearLayout waiting = ui.row();
            waiting.setGravity(Gravity.CENTER);
            ui.add(waiting, new ProgressBar(activity, null, android.R.attr.progressBarStyleSmall), 18, 18);
            ui.space(waiting, 8);
            TextView label = ui.text(ui.t("Waiting for “" + name + "” to connect…", "正在等待“" + name + "”连接…"),
                    14, MUTED, false);
            LinearLayout.LayoutParams text = new LinearLayout.LayoutParams(WRAP, WRAP);
            text.weight = 1;
            waiting.addView(label, text);
            ui.add(body, waiting, WRAP, WRAP);
        }
    }

    private void line(TextView label) {
        label.setGravity(Gravity.CENTER);
        ui.add(body, label, MATCH, WRAP);
    }

    private static boolean inWorkspace(MachinePairingReview.Approved result, JSONObject snapshot) {
        JSONObject status = snapshot.optJSONObject("status");
        return status != null && result.scope().matches(status);
    }

    private JSONObject onlineMachine(MachinePairingReview.Approved result, JSONObject snapshot) {
        if (!inWorkspace(result, snapshot) || !canOpen.test(result.scope())
                || !snapshot.optJSONObject("status").optBoolean("relayConnected")) return null;
        JSONArray machines = snapshot.optJSONArray("machines");
        for (int i = 0; machines != null && i < machines.length(); i++) {
            JSONObject row = machines.optJSONObject(i);
            if (row != null && result.machine().equals(row.optString("machineId")) && row.optBoolean("online")) return row;
        }
        return null;
    }
}
