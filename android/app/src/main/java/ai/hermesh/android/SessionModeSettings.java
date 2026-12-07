package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Map;
import java.util.UUID;

/** Existing coding session's Code/Plan setting and optional permission tightening. */
final class SessionModeSettings {
    private static final String CODE = "INTERACTION_MODE_CODE";
    private static final String PLAN = "INTERACTION_MODE_PLAN";
    private static final String SUPERVISED = "RUNTIME_MODE_SUPERVISED";
    private final Activity activity;
    private final HermeshUi ui;
    private final SessionModelSettings.Rpc rpc;
    private final SessionModelSettings.Applied applied;
    private AlertDialog active;

    SessionModeSettings(Activity activity, HermeshUi ui, SessionModelSettings.Rpc rpc, SessionModelSettings.Applied applied) {
        this.activity = activity;
        this.ui = ui;
        this.rpc = rpc;
        this.applied = applied;
    }

    static boolean eligible(JSONObject session) {
        return SessionModelSettings.eligible(session);
    }

    void show(String owner, String device, JSONObject session) {
        if (owner.isEmpty() || device.isEmpty() || !eligible(session)
                || activity.isFinishing() || activity.isDestroyed()) return;
        dismiss();
        new Form(owner, device, session).open();
    }

    void dismiss() {
        AlertDialog previous = active;
        active = null;
        if (previous != null) previous.dismiss();
    }

    private final class Form {
        private final String owner, device;
        private final JSONObject session;
        private final RadioGroup choices = new RadioGroup(activity);
        private final RadioButton code = radio(t("Code", "编码"));
        private final RadioButton plan = radio(t("Plan", "规划"));
        private final CheckBox tighten = new CheckBox(activity);
        private final TextView status = ui.text("", 13, HermeshUi.MUTED, false);
        private AlertDialog dialog;
        private Button save;
        private JSONObject pending;
        private boolean saving;

        Form(String owner, String device, JSONObject session) {
            this.owner = owner;
            this.device = device;
            this.session = session;
        }

        void open() {
            LinearLayout body = ui.column();
            ui.pad(body, 24, 8, 24, 16);
            ui.add(body, ui.text(t("Plan pauses changes until you approve the plan. The mode applies to new turns; work already running or accepted keeps its mode.",
                    "规划模式会暂停改动，直到你批准方案。模式设置适用于新的轮次，已经开始或接收的任务保留原模式。"),
                    14, HermeshUi.MUTED, false), HermeshUi.MATCH, HermeshUi.WRAP);
            choices.setOrientation(RadioGroup.VERTICAL);
            choices.addView(code);
            choices.addView(plan);
            choices.check(PLAN.equals(session.optString("interactionMode")) ? plan.getId() : code.getId());
            ui.add(body, choices, HermeshUi.MATCH, HermeshUi.WRAP);
            ui.space(body, 10);
            String current = session.optString("effectiveRuntimeMode", session.optString("runtimeMode"));
            String permission = t("Current permissions: ", "当前权限：") + permissionLabel(current);
            ui.add(body, ui.text(permission, 14, HermeshUi.INK, true), HermeshUi.MATCH, HermeshUi.WRAP);
            if (canTighten(session)) {
                tighten.setMinHeight(ui.dp(48));
                tighten.setText(t("Ask before acting", "操作前先询问"));
                ui.add(body, tighten, HermeshUi.MATCH, HermeshUi.WRAP);
                ui.add(body, ui.text(t("Switch to supervised permissions. Saved approval rules still apply, and work already under way will not be stopped.",
                        "切换为监督权限。已保存的允许规则仍然有效，也不会中断已经开始的操作。"),
                        13, HermeshUi.MUTED, false), HermeshUi.MATCH, HermeshUi.WRAP);
            }
            ui.space(body, 12);
            ui.add(body, status, HermeshUi.MATCH, HermeshUi.WRAP);
            dialog = new AlertDialog.Builder(activity)
                    .setTitle(t("Session mode", "会话模式"))
                    .setView(ui.scroll(body))
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(t("Save", "保存"), null).create();
            active = dialog;
            dialog.setOnDismissListener(d -> {
                if (active == dialog) active = null;
            });
            dialog.show();
            dialog.setCanceledOnTouchOutside(false);
            save = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            save.setOnClickListener(v -> save());
            choices.setOnCheckedChangeListener((group, id) -> render());
            tighten.setOnCheckedChangeListener((button, checked) -> render());
            if (hasQueuedTurns(session)) {
                status.setText(t("Wait for queued messages to finish, or remove them in Queued messages before changing modes.",
                        "请等待排队消息完成，或先在「排队消息」中移除它们，再更改会话模式。"));
            }
            render();
        }

        private RadioButton radio(String text) {
            RadioButton control = new RadioButton(activity);
            control.setId(View.generateViewId());
            control.setMinHeight(ui.dp(48));
            control.setText(text);
            return control;
        }

        private String interaction() { return choices.getCheckedRadioButtonId() == plan.getId() ? PLAN : CODE; }

        private void render() {
            boolean editable = !saving && !hasQueuedTurns(session);
            save.setEnabled(editable && (changesMode(session, interaction()) || tighten.isChecked()));
            plan.setEnabled(editable);
            code.setEnabled(editable);
            tighten.setEnabled(editable);
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(!saving);
            dialog.setCancelable(!saving);
            status.setVisibility(status.length() == 0 ? View.GONE : View.VISIBLE);
        }

        private void save() {
            if (active != dialog || saving) return;
            JSONObject request = changeRequest(session, interaction(), tighten.isChecked(), UUID.randomUUID().toString());
            if (request == null) return;
            if (pending != null && pending.optString("interactionMode").equals(request.optString("interactionMode"))
                    && pending.optString("runtimeMode").equals(request.optString("runtimeMode"))) request = pending;
            pending = request;
            JSONObject sent = request;
            saving = true;
            status.setText(t("Waiting for the execution machine to confirm…", "正在等待执行机器确认…"));
            render();
            rpc.call(owner, device, "UpdateSessionMode", sent, (reply, error) -> {
                if (active != dialog || !dialog.isShowing() || activity.isFinishing() || activity.isDestroyed()) return;
                if (error != null || !confirmed(session, sent, reply)) {
                    saving = false;
                    status.setText(error != null ? error : t("The execution machine did not confirm the change.",
                            "执行机器未确认此更改。"));
                    render();
                    return;
                }
                dismiss();
                applied.accept(session.optString("sessionId"), reply);
            });
        }
    }

    private String permissionLabel(String mode) {
        return switch (mode) {
            case SUPERVISED -> t("Supervised", "监督");
            case "RUNTIME_MODE_AUTO_EDITS" -> t("Auto-accept edits", "自动接受编辑");
            case "RUNTIME_MODE_AUTO" -> t("Smart Auto", "智能自动");
            case "RUNTIME_MODE_FULL_ACCESS" -> t("Full access", "完全访问");
            default -> t("Not reported", "未报告");
        };
    }

    private static boolean canTighten(JSONObject session) {
        return !SUPERVISED.equals(session.optString("runtimeMode"));
    }

    private static boolean hasQueuedTurns(JSONObject session) {
        return session.optLong("queuedRunCount") > 0;
    }

    private static boolean changesMode(JSONObject session, String selected) {
        String current = PLAN.equals(session.optString("interactionMode")) ? PLAN : CODE;
        return (CODE.equals(selected) || PLAN.equals(selected)) && !current.equals(selected);
    }

    static JSONObject changeRequest(JSONObject session, String interaction, boolean tighten, String command) {
        if (!eligible(session) || hasQueuedTurns(session) || command.isEmpty()
                || (!changesMode(session, interaction) && !(tighten && canTighten(session)))) return null;
        JSONObject request = new JSONObject(Map.of("machineId", session.optString("machineId"),
                "sessionId", session.optString("sessionId"), "commandId", command));
        try {
            if (changesMode(session, interaction)) request.put("interactionMode", interaction);
            if (tighten && canTighten(session)) request.put("runtimeMode", SUPERVISED);
        } catch (JSONException impossible) {
            throw new IllegalArgumentException(impossible);
        }
        return request;
    }

    static boolean confirmed(JSONObject original, JSONObject request, JSONObject reply) {
        JSONObject current = reply == null ? null : reply.optJSONObject("session");
        if (!eligible(current) || hasQueuedTurns(current) || !SessionModelSettings.matchesTarget(original, current)
                || "queued_offline".equals(reply.optString("transitionApplied"))) return false;
        return (!request.has("interactionMode") || request.optString("interactionMode").equals(current.optString("interactionMode")))
                && (!request.has("runtimeMode") || (SUPERVISED.equals(current.optString("runtimeMode"))
                    && SUPERVISED.equals(current.optString("effectiveRuntimeMode"))));
    }

    private String t(String en, String zh) { return ui.t(en, zh); }
}
