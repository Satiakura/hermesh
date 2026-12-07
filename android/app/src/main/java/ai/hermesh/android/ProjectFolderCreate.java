package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.text.InputType;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static ai.hermesh.android.HermeshUi.*;

/** Create one new directory inside a folder returned by the selected machine. */
final class ProjectFolderCreate {
    static boolean eligible(String machine, String parent) {
        return machine.matches("m_[a-z2-7]{24}") && (parent.startsWith("/") || parent.startsWith("\\\\")
                || parent.matches("^[A-Za-z]:[\\\\/].*"));
    }

    static boolean validName(String name, boolean windows) {
        if (name.isBlank() || name.startsWith(".") || name.contains("/") || name.contains("\\")
                || name.getBytes(StandardCharsets.UTF_8).length > 255
                || name.codePoints().anyMatch(c -> Character.isISOControl(c) || (c >= 0xd800 && c <= 0xdfff))) return false;
        if (!windows) return true;
        if (name.endsWith(".") || name.endsWith(" ") || name.matches(".*[<>:\"|?*].*")) return false;
        String stem = name.split("\\.", 2)[0].stripTrailing().toUpperCase(Locale.ROOT);
        return !stem.matches("(CON|PRN|AUX|NUL|COM[1-9¹²³]|LPT[1-9¹²³]|CONIN\\$|CONOUT\\$)");
    }

    static String childPath(String parent, String name, boolean windows) {
        if (parent.endsWith("/") || (windows && parent.endsWith("\\"))) return parent + name;
        return parent + (windows && parent.indexOf('\\') >= 0 ? '\\' : '/') + name;
    }

    static AlertDialog show(Activity activity, String machine, String machineName, String parent, boolean windows,
                            EnvironmentSettings.Rpc rpc, BooleanSupplier current, Consumer<String> created) {
        if (!eligible(machine, parent) || !current.getAsBoolean()) return null;
        HermeshUi ui = new HermeshUi(activity);
        LinearLayout body = ui.column();
        ui.pad(body, 20, 10, 20, 14);
        ui.add(body, ui.text(ui.t("Machine: ", "机器：") + machineName + "\n" + machine, 14, INK, false), MATCH, WRAP);
        ui.add(body, ui.text(ui.t("Create inside: ", "创建位置：") + parent, 14, INK, false), MATCH, WRAP);
        EditText input = ui.input(ui.t("Folder name", "目录名称"), false);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        ui.add(body, input, MATCH, WRAP);
        RadioGroup options = new RadioGroup(activity);
        RadioButton empty = new RadioButton(activity);
        empty.setId(View.generateViewId());
        empty.setText(ui.t("Empty folder", "空目录"));
        options.addView(empty);
        RadioButton git = new RadioButton(activity);
        git.setId(View.generateViewId());
        git.setText(ui.t("Git repository", "Git 仓库"));
        options.addView(git);
        options.check(empty.getId());
        ui.add(body, options, MATCH, WRAP);
        ui.add(body, ui.text(ui.t("A Git repository starts with an empty first commit and can give each session its own worktree.",
                "Git 仓库会建立一次空的初始提交，让每个会话可以使用独立工作树。"), 13, MUTED, false), MATCH, WRAP);
        TextView progress = ui.text(ui.t("Creating…", "正在创建…"), 13, MUTED, false);
        progress.setVisibility(View.GONE);
        ui.add(body, progress, MATCH, WRAP);
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(ui.t("New folder", "新建目录"))
                .setView(ui.scroll(body)).setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(ui.t("Create", "创建"), null).show();
        View create = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        View cancel = dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
        Runnable ready = () -> {
            input.setEnabled(true);
            empty.setEnabled(true);
            git.setEnabled(true);
            create.setEnabled(true);
            cancel.setEnabled(true);
            progress.setVisibility(View.GONE);
            dialog.setCancelable(true);
        };
        create.setOnClickListener(v -> {
            if (!create.isEnabled() || !current.getAsBoolean()) return;
            String name = input.getText().toString().strip();
            if (!validName(name, windows)) {
                input.setError(ui.t("Enter one valid folder name without a path.", "请输入有效的单个目录名，不要输入路径。"));
                return;
            }
            boolean gitInit = git.isChecked();
            input.setError(null);
            input.setEnabled(false);
            empty.setEnabled(false);
            git.setEnabled(false);
            create.setEnabled(false);
            cancel.setEnabled(false);
            progress.setVisibility(View.VISIBLE);
            dialog.setCancelable(false);
            rpc.call("ListMachineFolders", fields("machineId", machine, "path", parent), (listing, error) -> {
                if (!dialog.isShowing()) return;
                if (!current.getAsBoolean()) {
                    dialog.dismiss();
                    return;
                }
                if (error != null || listing == null || !parent.equals(listing.optString("fullPath"))) {
                    ready.run();
                    input.setError(error != null ? error : ui.t("This parent folder changed. Go back and reopen it.",
                            "上级目录已变化。请返回并重新打开它。"));
                    return;
                }
                rpc.call("CreateMachineFolder", fields("machineId", machine, "parent", parent, "name", name, "gitInit", gitInit),
                        (reply, failure) -> {
                            if (!dialog.isShowing()) return;
                            if (!current.getAsBoolean()) {
                                dialog.dismiss();
                                return;
                            }
                            if (failure != null) {
                                ready.run();
                                input.setError(failure);
                                return;
                            }
                            dialog.dismiss();
                            created.accept(childPath(parent, name, windows));
                        });
            });
        });
        return dialog;
    }

    private static JSONObject fields(Object... pairs) {
        JSONObject result = new JSONObject();
        try {
            for (int i = 0; i < pairs.length; i += 2) result.put((String) pairs[i], pairs[i + 1]);
        } catch (JSONException impossible) {
            throw new AssertionError(impossible);
        }
        return result;
    }
}
