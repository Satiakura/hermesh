package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

import static ai.hermesh.android.HermeshUi.INK;
import static ai.hermesh.android.HermeshUi.MATCH;
import static ai.hermesh.android.HermeshUi.WRAP;

/** Preview a named saved page only as plain selectable text, keeping no local copy. */
final class HerMemoryPages {
    private static final int LIMIT = 128 * 1024;

    interface Reader { void read(HerService.SettingsResult result); }

    static AlertDialog show(Activity activity, HermeshUi ui, String name, Reader reader) {
        LinearLayout body = ui.column();
        ui.pad(body, 24, 10, 24, 16);
        TextView content = ui.text(ui.t("Reading saved page…", "正在读取已保存的页面…"), 15, INK, false);
        ui.add(body, content, MATCH, WRAP);
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(name).setView(ui.scroll(body))
                .setPositiveButton(ui.t("Done", "完成"), null).create();
        dialog.setOnDismissListener(d -> content.setText(""));
        dialog.show();
        reader.read((reply, error) -> {
            if (!dialog.isShowing()) return;
            String text = error == null ? previewText(name, reply) : null;
            if (text != null) {
                content.setText(text.isEmpty() ? ui.t("This page is empty.", "此页面为空。") : text);
                content.setTextIsSelectable(!text.isEmpty());
                return;
            }
            content.setText(switch (error == null ? "" : error) {
                case "unimplemented" -> ui.t("Update Hermesh on this computer to open memory pages.",
                        "请更新这台电脑上的 Hermesh 以打开记忆页面。");
                case "resource_exhausted" -> ui.t("This page is too large to preview.", "此页面太大，无法预览。");
                default -> ui.t("Could not open this saved memory page.", "无法打开此已保存的记忆页面。");
            });
        });
        return dialog;
    }

    static String previewText(String name, JSONObject response) {
        if (!canPreview(name) || response == null || !name.equals(response.optString("name"))
                || !(response.opt("text") instanceof String text) || text.indexOf('\0') >= 0
                || text.length() > LIMIT || text.getBytes(StandardCharsets.UTF_8).length > LIMIT) return null;
        return text;
    }

    static boolean canPreview(String name) {
        if (name.isEmpty() || name.startsWith(".") || !name.equals(name.strip())
                || name.getBytes(StandardCharsets.UTF_8).length > 255
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf(':') >= 0
                || name.equalsIgnoreCase("MEMORY.md") || name.codePoints().anyMatch(c ->
                Character.isISOControl(c) || Character.getType(c) == Character.FORMAT)) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".md") || lower.endsWith(".markdown") || lower.endsWith(".txt");
    }

    private HerMemoryPages() {}
}
