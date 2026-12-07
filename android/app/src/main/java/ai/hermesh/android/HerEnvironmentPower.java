package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/** Starts or stops Her on the selected trusted workspace computer. */
final class HerEnvironmentPower {
    interface Result { void complete(String error); }
    interface Rpc { void change(String owner, String machine, boolean enabled, Result completion); }

    private final Activity activity;
    private final DeviceSigner signer;
    private final Rpc rpc;
    private List<Target> computers = List.of();
    private String owner = "";
    private String device = "";
    private AlertDialog dialog;
    private DeviceSigner.HerPowerApproval pending;

    HerEnvironmentPower(Activity activity, DeviceSigner signer, Rpc rpc) {
        this.activity = activity;
        this.signer = signer;
        this.rpc = rpc;
    }

    void update(JSONObject world) {
        JSONObject status = world.optJSONObject("status");
        String next = status == null || !status.optBoolean("initialized") || status.optBoolean("signedOut")
                || status.optBoolean("removed") || status.optBoolean("machineOnly") ? "" : status.optString("ownerId");
        String key = next.matches("o_[a-z2-7]{24}") ? status.optString("deviceKeyId") : "";
        if (!next.equals(owner) || !key.equals(device)) dismiss();
        owner = next;
        device = key;
        computers = key.isEmpty() ? List.of() : targets(world.optJSONArray("machines"));
    }

    void show(JSONObject world) {
        update(world);
        if (pending != null || activity.isFinishing() || activity.isDestroyed()) return;
        closeDialog();
        AlertDialog.Builder panel = new AlertDialog.Builder(activity)
                .setTitle(t("Manage Her environments", "管理 Her 环境"))
                .setNegativeButton(t("Close", "关闭"), null);
        if (device.isEmpty()) {
            panel.setMessage(t("A trusted device must turn Her on or off.", "只有可信设备可以启用或停用 Her。"));
        } else if (computers.isEmpty()) {
            panel.setMessage(t("Connect a computer to your workspace first.", "请先将一台电脑连接到工作区。"));
        } else {
            List<Target> rows = computers;
            String[] choices = rows.stream().map(target -> target.name + " · " + target.label()).toArray(String[]::new);
            panel.setItems(choices, (window, index) -> confirm(rows.get(index).id));
        }
        dialog = panel.show();
    }

    private void confirm(String id) {
        Target target = target(id);
        if (target == null || !target.available()) {
            toast(target == null ? t("This computer is no longer available.", "这台电脑已不可用。") : target.label());
            return;
        }
        closeDialog();
        boolean enabled = !target.enabled;
        String requestedOwner = owner;
        String requestedDevice = device;
        dialog = new AlertDialog.Builder(activity)
                .setTitle(enabled ? t("Turn on Her?", "启用 Her？") : t("Turn off Her?", "停用 Her？"))
                .setMessage(String.format(Locale.getDefault(), enabled
                        ? t("Start Her on %s. This does not grant Her access to your workspace computers.",
                            "在 %s 上启动 Her。此操作不会授予 Her 访问工作区电脑的权限。")
                        : t("Stop Her on %s. Her conversations, files and settings stay on this computer. "
                                + "Any permission Her had to access workspace computers will be revoked. "
                                + "Turning Her back on from Android does not restore that access.",
                            "在 %s 上停止 Her。Her 的对话、文件和设置会保留在这台电脑上。"
                                + "Her 已获得的工作区电脑访问权限将被撤销；在 Android 上重新启用 Her 不会恢复这些权限。"),
                        target.name))
                .setNegativeButton(t("Cancel", "取消"), null)
                .setPositiveButton(enabled ? t("Turn on", "启用") : t("Turn off", "停用"),
                        (window, button) -> change(requestedOwner, requestedDevice, id, enabled))
                .show();
    }

    private void change(String requestedOwner, String requestedDevice, String id, boolean enabled) {
        Target current = target(id);
        if (pending != null || !owner.equals(requestedOwner) || !device.equals(requestedDevice)
                || current == null || !current.available() || current.enabled == enabled) {
            toast(t("The computer or its Her status changed. Reopen the list to check.",
                    "电脑或 Her 的状态已变化。请重新打开列表查看。"));
            return;
        }
        DeviceSigner.HerPowerApproval approval = signer.expectHerPower(owner, id, current.name, enabled);
        pending = approval;
        rpc.change(owner, id, enabled, error -> {
            signer.clearHerPower(approval);
            if (pending != approval) return;
            pending = null;
            if (error != null) {
                toast(t("Couldn't change Her: ", "无法修改 Her 状态：") + error);
            } else {
                toast(enabled ? t("Her was enabled. Check the environment for startup status.", "Her 已启用。可在环境中查看启动状态。")
                        : t("Her was turned off. Its data was kept.", "Her 已停用，数据已保留。"));
            }
        });
    }

    void dismiss() {
        closeDialog();
        signer.clearHerPower(pending);
        pending = null;
    }

    private void closeDialog() {
        if (dialog != null) dialog.dismiss();
        dialog = null;
    }

    private Target target(String id) {
        for (Target target : computers) if (target.id.equals(id)) return target;
        return null;
    }

    private void toast(String text) {
        if (!activity.isFinishing() && !activity.isDestroyed()) Toast.makeText(activity, text, Toast.LENGTH_LONG).show();
    }

    static List<Target> targets(JSONArray machines) {
        List<Target> list = new ArrayList<>();
        if (machines == null) return list;
        for (int i = 0; i < machines.length(); i++) {
            JSONObject machine = machines.optJSONObject(i);
            if (machine == null) continue;
            String id = machine.optString("machineId");
            if (!id.matches("m_[a-z2-7]{24}")) continue;
            JSONObject status = machine.optJSONObject("status");
            JSONObject live = status == null ? null : status.optJSONObject("her");
            JSONObject her = live == null ? machine.optJSONObject("her") : live;
            boolean enabled = her != null && her.optBoolean("enabled");
            State state = !machine.optBoolean("online") && !machine.optBoolean("local") ? State.OFFLINE
                    : status == null ? State.CHECKING
                    : live == null ? State.UPDATE_NEEDED
                    : enabled ? live.optBoolean("running") ? State.RUNNING : State.ENABLED
                    : !live.optString("unsupported").isEmpty() ? State.UNSUPPORTED : State.OFF;
            list.add(new Target(id, machine.optString("machineName", id), enabled, state));
        }
        list.sort(Comparator.comparing((Target target) -> !target.available())
                .thenComparing(Target::name, String.CASE_INSENSITIVE_ORDER));
        return list;
    }

    enum State { OFF, ENABLED, RUNNING, OFFLINE, CHECKING, UPDATE_NEEDED, UNSUPPORTED }

    record Target(String id, String name, boolean enabled, State state) {
        boolean available() { return state == State.OFF || state == State.ENABLED || state == State.RUNNING; }

        String label() {
            return switch (state) {
                case OFF -> t("Off", "已停用");
                case ENABLED -> t("On", "已启用");
                case RUNNING -> t("Running", "运行中");
                case OFFLINE -> t("Offline", "离线");
                case CHECKING -> t("Checking status", "正在检查状态");
                case UPDATE_NEEDED -> t("Update Hermesh on this computer", "请更新这台电脑上的 Hermesh");
                case UNSUPPORTED -> t("Her cannot run on this computer", "Her 无法在这台电脑上运行");
            };
        }
    }

    private static String t(String english, String chinese) {
        return Locale.getDefault().getLanguage().equals("zh") ? chinese : english;
    }
}
