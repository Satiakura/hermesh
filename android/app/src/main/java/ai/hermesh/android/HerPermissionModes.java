package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.widget.LinearLayout;

import static ai.hermesh.android.HermeshUi.*;

/** Descriptions of the host's exact modes; reviewing them never changes permissions. */
final class HerPermissionModes {
    enum Mode {
        MANUAL("manual", "Ask every time", "每次都询问",
                "Her asks before tools that require approval. Existing grants can still apply.",
                "使用需要批准的工具前，Her 会先询问。现有授权仍可生效。"),
        ACCEPT_EDITS("accept-edits", "Allow edits without asking", "编辑时不询问",
                "Edits and simple file operations within the workspace can run without asking.",
                "工作区内的编辑和简单文件操作无需逐次询问。"),
        AUTO("auto", "Auto", "自动",
                "More actions can run without asking. The machine may still require approval for sensitive actions.",
                "更多操作无需逐次询问；敏感操作仍可能需要在该电脑上确认。"),
        FULL_ACCESS("bypass-permissions", "Full access", "完全访问",
                "Her can take most actions on this computer without asking, including outside the workspace. Work started by Her can inherit that access.",
                "Her 可以在这台电脑上执行大多数操作而无需询问，包括工作区之外的操作。Her 启动的任务可能继承这些权限。");

        final String wire, en, zh, explanation, explanationZh;
        Mode(String wire, String en, String zh, String explanation, String explanationZh) {
            this.wire = wire;
            this.en = en;
            this.zh = zh;
            this.explanation = explanation;
            this.explanationZh = explanationZh;
        }

        String label(HermeshUi ui) { return ui.t(en, zh); }
    }

    private HerPermissionModes() {}

    static Mode read(String wire) {
        for (Mode value : Mode.values()) if (value.wire.equals(wire)) return value;
        return null;
    }

    static String current(HermeshUi ui, String wire) {
        Mode found = read(wire);
        if (found != null) return ui.t("Before acting: ", "执行前：") + found.label(ui);
        return wire.isEmpty() ? ui.t("Her did not report a permission mode.", "Her 未报告权限模式。")
                : ui.t("Her reported an unrecognized permission mode.", "Her 报告了无法识别的权限模式。");
    }

    static AlertDialog review(Activity activity, HermeshUi ui, String assistant, String computer, String wire) {
        LinearLayout content = ui.column();
        ui.pad(content, 22, 8, 22, 12);
        ui.add(content, ui.text(ui.t(assistant + " on " + computer, "运行于「" + computer + "」的 " + assistant), 14, MUTED, false), MATCH, WRAP);
        ui.add(content, ui.text(current(ui, wire), 15, INK, true), MATCH, WRAP);
        Mode selected = read(wire);
        for (Mode mode : Mode.values()) {
            ui.space(content, 12);
            int color = mode == Mode.FULL_ACCESS ? RED : INK;
            String label = mode.label(ui) + (mode == selected ? ui.t(" · Current", " · 当前") : "");
            ui.add(content, ui.text(label, 15, color, true), MATCH, WRAP);
            ui.add(content, ui.text(ui.t(mode.explanation, mode.explanationZh), 14, MUTED, false), MATCH, WRAP);
        }
        return new AlertDialog.Builder(activity).setTitle(ui.t("Review permission modes", "查看权限模式"))
                .setView(ui.scroll(content)).setPositiveButton(ui.t("Done", "完成"), null).create();
    }
}
