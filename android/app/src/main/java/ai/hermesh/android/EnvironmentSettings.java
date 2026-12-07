package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.format.Formatter;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static ai.hermesh.android.HermeshUi.*;

/** Manage an existing environment and its registered folders. */
final class EnvironmentSettings {
    interface Rpc {
        void call(String method, JSONObject request, Result result);
    }

    interface Result {
        void complete(JSONObject response, String error);
    }

    interface ScreenLaunch {
        void open(String machineId, boolean interactive);
    }

    interface ScreenPolicyChange {
        void set(String machineId, boolean enabled, Result result);
    }

    interface NetworkOpen {
        Runnable show(JSONObject machine, BooleanSupplier parent);
    }

    static void show(Activity activity, JSONObject machine, JSONArray projects, Rpc rpc) {
        show(activity, machine, projects, rpc, null);
    }

    static void show(Activity activity, JSONObject machine, JSONArray projects, Rpc rpc, ScreenLaunch launchScreen) {
        show(activity, machine, projects, rpc, launchScreen, null);
    }

    static void show(Activity activity, JSONObject machine, JSONArray projects, Rpc rpc, ScreenLaunch launchScreen,
                     ScreenPolicyChange screenPolicyChange) {
        show(activity, machine, projects, rpc, launchScreen, screenPolicyChange, null);
    }

    static void show(Activity activity, JSONObject machine, JSONArray projects, Rpc rpc, ScreenLaunch launchScreen,
                     ScreenPolicyChange screenPolicyChange, ProviderMaintenancePage.Submit providerMaintenance) {
        show(activity, machine, projects, rpc, launchScreen, screenPolicyChange, providerMaintenance, null);
    }

    static void show(Activity activity, JSONObject machine, JSONArray projects, Rpc rpc, ScreenLaunch launchScreen,
                     ScreenPolicyChange screenPolicyChange, ProviderMaintenancePage.Submit providerMaintenance,
                     ProjectGrantDisclosure.Reader grantReader) {
        show(activity, machine, projects, rpc, launchScreen, screenPolicyChange, providerMaintenance, grantReader, null, null);
    }

    static void show(Activity activity, JSONObject machine, JSONArray projects, Rpc rpc, ScreenLaunch launchScreen,
                     ScreenPolicyChange screenPolicyChange, ProviderMaintenancePage.Submit providerMaintenance,
                     ProjectGrantDisclosure.Reader grantReader, ProviderMaintenancePage.HerHandoff herHandoff,
                     NetworkOpen network) {
        if (!machine.optString("machineId").isEmpty()) {
            new EnvironmentSettings(activity, machine, projects, rpc, launchScreen, screenPolicyChange,
                    providerMaintenance, grantReader, herHandoff, network).show();
        }
    }

    static Runnable showProjectPicker(Activity activity, JSONObject machine, JSONArray projects, Rpc rpc,
                                      ProjectGrantDisclosure.Reader grants, BooleanSupplier current,
                                      Consumer<JSONObject> added) {
        return showProjectPicker(activity, machine, projects, rpc, grants, current, added, () -> {});
    }

    static Runnable showProjectPicker(Activity activity, JSONObject machine, JSONArray projects, Rpc rpc,
                                      ProjectGrantDisclosure.Reader grants, BooleanSupplier current,
                                      Consumer<JSONObject> added, Runnable closed) {
        if (!StartSessionDialog.reachable(machine) || !current.getAsBoolean()) {
            closed.run();
            return () -> {};
        }
        EnvironmentSettings settings = new EnvironmentSettings(activity, machine, projects, rpc,
                null, null, null, grants, null, null);
        settings.projectPickerScope = current;
        settings.projectPicked = added;
        Browser browser = settings.new Browser();
        browser.show(closed);
        return browser::dismiss;
    }

    enum ScreenState { HIDDEN, OFFLINE, DISABLED, LOCKED, SCREEN_PERMISSION, CONSENT, BUSY, UNAVAILABLE, READY }

    private final Activity activity;
    private final HermeshUi ui;
    private final Rpc rpc;
    private final ScreenLaunch launchScreen;
    private final ScreenPolicyChange screenPolicyChange;
    private final ProviderMaintenancePage.Submit providerMaintenance;
    private final ProviderMaintenancePage.HerHandoff herHandoff;
    private final ProjectGrantDisclosure.Reader grantReader;
    private final NetworkOpen network;
    private final JSONObject initialMachine;
    private final String machineId, platform, version;
    private final boolean online, removable, storageSupported;
    private final List<JSONObject> projects = new ArrayList<>();
    private final LinearLayout content;
    private AlertDialog dialog;
    private Runnable closeNetwork;
    private BooleanSupplier projectPickerScope;
    private Consumer<JSONObject> projectPicked;
    private AlertDialog projectPickerChild;
    private JSONObject screenMachine;
    private String name;
    private boolean paused, busy, screenPolicyUnverified;

    private EnvironmentSettings(Activity activity, JSONObject machine, JSONArray projects, Rpc rpc,
                                ScreenLaunch launchScreen, ScreenPolicyChange screenPolicyChange,
                                ProviderMaintenancePage.Submit providerMaintenance,
                                ProjectGrantDisclosure.Reader grantReader, ProviderMaintenancePage.HerHandoff herHandoff,
                                NetworkOpen network) {
        this.activity = activity;
        this.rpc = rpc;
        this.launchScreen = launchScreen;
        this.screenPolicyChange = screenPolicyChange;
        this.providerMaintenance = providerMaintenance;
        this.herHandoff = herHandoff;
        this.grantReader = grantReader;
        this.network = network;
        this.initialMachine = machine;
        this.screenMachine = machine;
        this.ui = new HermeshUi(activity);
        machineId = machine.optString("machineId");
        name = machine.optString("machineName");
        if (name.isBlank()) name = machineId;
        online = machine.optBoolean("online");
        JSONObject status = machine.optJSONObject("status");
        removable = canRemoveMachine(machine);
        storageSupported = supports(status, "ListWorkspaces");
        platform = status == null ? "" : status.optString("platform");
        version = machine.optString("version", status == null ? "" : status.optString("version"));
        paused = status != null && status.optBoolean("paused");
        for (int i = 0; projects != null && i < projects.length(); i++) {
            JSONObject project = projects.optJSONObject(i);
            if (project != null && machineId.equals(project.optString("machineId"))) {
                this.projects.add(project);
            }
        }
        content = body();
    }

    private void show() {
        dialog = new AlertDialog.Builder(activity).setTitle(name)
                .setView(ui.scroll(content)).setPositiveButton(android.R.string.ok, null).create();
        dialog.setOnDismissListener(d -> {
            if (closeNetwork != null) closeNetwork.run();
            closeNetwork = null;
        });
        render("");
        dialog.show();
    }

    private void render(String error) {
        content.removeAllViews();
        dialog.setTitle(name);
        line(content, online ? ui.t("Online", "在线") : ui.t("Offline", "离线"), online ? GREEN : MUTED);
        line(content, machineId, MUTED);
        if (!platform.isEmpty()) line(content, platform, MUTED);
        if (!version.isEmpty()) line(content, version, MUTED);
        if (paused) line(content, ui.t("Not accepting new tasks", "暂不接收新任务"), AMBER);
        if (!online) line(content, ui.t("Connect this machine to edit its projects or worktree settings.",
                "机器连接后才能编辑项目或工作树设置。"), MUTED);
        if (!error.isBlank()) line(content, error, RED);
        if (busy) line(content, ui.t("Working…", "正在处理…"), MUTED);
        if (online && !busy) {
            action(content, ui.t("Rename machine", "重命名机器"), this::rename);
            action(content, paused ? ui.t("Accept new tasks", "恢复接收新任务")
                    : ui.t("Stop accepting new tasks", "停止接收新任务"), this::togglePaused);
            if (storageSupported) {
                action(content, ui.t("Worktree storage", "工作树存储"), () -> new Storage().show());
            } else {
                line(content, ui.t("Update Hermesh on this machine to view worktree storage.",
                        "更新这台机器上的 Hermesh 后即可查看工作树存储。"), MUTED);
            }
        }
        if (!busy) action(content, ui.t("Coding agents", "编码智能体"),
                () -> MachineAgents.show(activity, initialMachine, rpc));
        if (!busy && network != null) {
            action(content, ui.t("Network", "网络"), () -> {
                if (closeNetwork != null) closeNetwork.run();
                closeNetwork = network.show(initialMachine, dialog::isShowing);
            });
        }
        if (!busy && providerMaintenance != null && ProviderMaintenancePage.isRemote(initialMachine)) {
            action(content, ui.t("Install or sign in to coding agents", "安装或登录编码智能体"),
                    () -> ProviderMaintenancePage.show(activity, initialMachine, rpc, providerMaintenance, herHandoff,
                            dialog::dismiss));
        }
        renderScreen();
        ui.space(content, 16);
        ui.add(content, ui.title(ui.t("Projects", "项目"), 17), MATCH, WRAP);
        if (projects.isEmpty()) line(content, ui.t("No projects yet.", "暂无项目。"), MUTED);
        projects.sort((a, b) -> a.optString("projectId").compareTo(b.optString("projectId")));
        for (JSONObject project : projects) {
            ui.space(content, 8);
            String id = project.optString("projectId");
            ui.add(content, ui.text(id, 15, INK, true), MATCH, WRAP);
            line(content, project.optString("path"), MUTED);
            line(content, project.optString("description"), MUTED);
            String workspace = project.optString("workspace");
            if ("WORKSPACE_WORKTREE".equals(workspace)) {
                line(content, ui.t("Separate worktree", "独立工作树"), MUTED);
                line(content, project.optString("defaultBaseRef"), MUTED);
            } else if ("WORKSPACE_IN_PLACE".equals(workspace)) {
                line(content, ui.t("In place", "直接使用原目录"), MUTED);
            }
            if (online && !busy && !id.isEmpty() && !"scratch".equals(id)) {
                if (canEditProject(project)) {
                    action(content, ui.t("Edit project", "编辑项目") + " · " + id, () -> editProject(project));
                } else if (hasLegacyScope(project)) {
                    line(content, ui.t("This project uses older agent restrictions. Update its machine before editing.",
                            "此项目使用旧版智能体限制。请先更新其所在的机器。"), MUTED);
                }
                action(content, ui.t("Remove ", "移除 ") + id, () -> remove(project));
            }
        }
        if (online && !busy) action(content, ui.t("Add project", "添加项目"), () -> new Browser().show());
        if (removable && !busy) {
            ui.space(content, 16);
            action(content, ui.t("Remove machine", "移除机器"), this::confirmRemoveMachine);
        }
    }

    private void renderScreen() {
        if (launchScreen == null && screenPolicyChange == null) return;
        ScreenState state = screenState(screenMachine);
        if (state == ScreenState.HIDDEN && !screenPolicyUnverified) return;
        ui.space(content, 14);
        ui.add(content, ui.title(ui.t("Remote Desktop", "远程桌面"), 17), MATCH, WRAP);
        if (screenPolicyUnverified) {
            line(content, ui.t("The current remote desktop setting has not been verified.",
                    "暂未确认电脑上的远程桌面设置。"), AMBER);
            if (!busy) action(content, ui.t("Refresh remote desktop status", "刷新远程桌面状态"), () -> {
                if (begin()) refreshScreenPolicy(null);
            });
            return;
        }
        Boolean enabled = screenPolicyChange == null ? null : screenPolicyEnabled(screenMachine);
        if (enabled != null) {
            line(content, enabled ? ui.t("Remote desktop is on", "远程桌面已开启")
                    : ui.t("Remote desktop is off", "远程桌面已关闭"), MUTED);
            if (!busy && screenMachine.optBoolean("online")) {
                action(content, enabled ? ui.t("Turn off remote desktop", "关闭远程桌面")
                        : ui.t("Turn on remote desktop", "开启远程桌面"), () -> confirmScreenPolicy(!enabled));
            }
        }
        if (launchScreen == null) return;
        if (state == ScreenState.READY) {
            line(content, ui.t("Your device will ask you to verify. Viewing does not send keyboard, mouse, or clipboard input.",
                    "设备会要求你验证身份。只读查看不会发送键盘、鼠标或剪贴板输入。"), MUTED);
            if (!busy) {
                action(content, ui.t("View remote screen", "查看远程屏幕"), () -> validateScreen(false));
                if (canControlScreen(screenMachine)) {
                    line(content, ui.t("Control sends keyboard and mouse input to this machine.",
                            "远程控制可向这台机器发送键盘和鼠标输入。"), MUTED);
                    action(content, ui.t("Control remote desktop", "控制远程桌面"), () -> validateScreen(true));
                }
            }
        } else if (state != ScreenState.DISABLED || enabled == null) {
            line(content, screenExplanation(state), MUTED);
        }
    }

    private void confirmScreenPolicy(boolean enabled) {
        if (busy || screenPolicyUnverified || !screenSheetOpen()) return;
        new AlertDialog.Builder(activity)
                .setTitle(enabled ? ui.t("Turn on Remote Desktop for “" + name + "”?", "为「" + name + "」开启远程桌面？")
                        : ui.t("Turn off Remote Desktop for “" + name + "”?", "为「" + name + "」关闭远程桌面？"))
                .setMessage(enabled
                        ? ui.t("Trusted devices can view this machine’s screen and control it if the host permits. This does not grant system permissions or start a session.",
                                "受信任的设备可以查看这台电脑，并在主机允许时操作它。开启后不会授予系统权限，也不会启动会话。")
                        : ui.t("This ends any active remote desktop session and blocks new ones until Remote Desktop is turned back on.",
                                "这会结束当前的远程桌面会话。重新开启前，无法开始新的远程桌面会话。"))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(enabled ? ui.t("Turn on", "开启") : ui.t("Turn off", "关闭"),
                        (d, which) -> changeScreenPolicy(enabled))
                .show();
    }

    private void changeScreenPolicy(boolean enabled) {
        if (screenPolicyChange == null || screenPolicyUnverified || !screenSheetOpen() || !begin()) return;
        call("ListMachines", new JSONObject(), (result, error) -> {
            if (!screenSheetOpen()) return;
            if (error != null && !error.isBlank()) {
                finishScreenPolicy(error);
                return;
            }
            screenMachine = find(result, "machines", "machineId", machineId);
            Boolean reported = screenPolicyEnabled(screenMachine);
            if (reported == null || !screenMachine.optBoolean("online")) {
                finishScreenPolicy(ui.t("This machine is offline or no longer reports a remote desktop setting.",
                        "这台机器离线，或已不再报告远程桌面设置。"));
            } else if (reported == enabled) {
                finishScreenPolicy("");
            } else {
                screenPolicyChange.set(machineId, enabled, (response, failure) -> activity.runOnUiThread(() -> {
                    if (!screenSheetOpen()) return;
                    if (failure != null && !failure.isBlank()) {
                        finishScreenPolicy(failure);
                        return;
                    }
                    screenPolicyUnverified = true;
                    render("");
                    refreshScreenPolicy(enabled);
                }));
            }
        });
    }

    private void refreshScreenPolicy(Boolean expected) {
        call("ListMachines", new JSONObject(), (result, error) -> {
            if (!screenSheetOpen()) return;
            if (error != null && !error.isBlank()) {
                finishScreenPolicy(error);
                return;
            }
            JSONObject current = find(result, "machines", "machineId", machineId);
            Boolean reported = screenPolicyEnabled(current);
            if (reported != null && current.optBoolean("online") && (expected == null || expected.equals(reported))) {
                screenMachine = current;
                screenPolicyUnverified = false;
            }
            finishScreenPolicy("");
        });
    }

    private boolean screenSheetOpen() {
        return dialog.isShowing() && !activity.isFinishing() && !activity.isDestroyed();
    }

    private void finishScreenPolicy(String error) {
        finish();
        render(error);
    }

    private void validateScreen(boolean interactive) {
        if (launchScreen == null || screenPolicyUnverified || screenState(screenMachine) != ScreenState.READY
                || (interactive && !canControlScreen(screenMachine)) || !begin()) return;
        call("ListMachines", new JSONObject(), (result, error) -> {
            if (!finish() || activity.isFinishing() || activity.isDestroyed()) return;
            if (error != null && !error.isBlank()) {
                render(error);
                return;
            }
            JSONObject current = find(result, "machines", "machineId", machineId);
            screenMachine = current;
            if (current == null) {
                render(ui.t("This machine is no longer listed in your trusted workspace.",
                        "这台机器已不在当前受信工作台的列表中。"));
                return;
            }
            ScreenState state = screenState(current);
            if (state != ScreenState.READY) {
                render(state == ScreenState.HIDDEN
                        ? screenExplanation(current.optBoolean("online") ? state : ScreenState.OFFLINE) : "");
                return;
            }
            if (interactive && !canControlScreen(current)) {
                render(ui.t("This machine no longer allows remote control. You can still view its screen.",
                        "这台机器已不允许远程控制。你仍可以查看它的屏幕。"));
                return;
            }
            dialog.dismiss();
            launchScreen.open(machineId, interactive);
        });
    }

    static ScreenState screenState(JSONObject machine) {
        if (machine == null || machine.optBoolean("local")
                || !machine.optString("machineId").matches("m_[a-z2-7]{24}")) return ScreenState.HIDDEN;
        JSONObject screen = screenStatus(machine);
        if (screen == null || (!screen.optBoolean("available") && !screen.optBoolean("off")
                && screen.optString("way").isEmpty())) return ScreenState.HIDDEN;
        if (!machine.optBoolean("online")) return ScreenState.OFFLINE;
        if (screen.optBoolean("off")) return ScreenState.DISABLED;
        return switch (screen.optString("error")) {
            case "locked" -> ScreenState.LOCKED;
            case "screen_recording" -> ScreenState.SCREEN_PERMISSION;
            case "consent" -> ScreenState.CONSENT;
            case "" -> !screen.optString("viewer").isEmpty() ? ScreenState.BUSY
                    : screen.optBoolean("available") ? ScreenState.READY : ScreenState.UNAVAILABLE;
            default -> ScreenState.UNAVAILABLE;
        };
    }

    static boolean canControlScreen(JSONObject machine) {
        return screenState(machine) == ScreenState.READY && Boolean.TRUE.equals(screenStatus(machine).opt("canControl"));
    }

    static Boolean screenPolicyEnabled(JSONObject machine) {
        if (screenState(machine) == ScreenState.HIDDEN) return null;
        JSONObject screen = screenStatus(machine);
        if (screen.has("off") && !(screen.opt("off") instanceof Boolean)) return null;
        return !screen.optBoolean("off");
    }

    private static JSONObject screenStatus(JSONObject machine) {
        JSONObject status = machine.optJSONObject("status");
        return status == null ? null : status.optJSONObject("screen");
    }

    private String screenExplanation(ScreenState state) {
        return switch (state) {
            case OFFLINE -> ui.t("Connect this machine before viewing its screen.", "机器上线后才能查看其屏幕。");
            case DISABLED -> ui.t("Remote Desktop is turned off on this machine.", "这台机器已关闭远程桌面。");
            case LOCKED -> ui.t("Unlock the desktop on the machine before viewing its screen.", "请先在机器上解锁桌面，再查看屏幕。");
            case SCREEN_PERMISSION -> ui.t("Grant Screen Recording permission on the machine first.", "请先在机器上授予屏幕录制权限。");
            case CONSENT -> ui.t("Allow screen sharing on the machine first.", "请先在机器上允许屏幕共享。");
            case BUSY -> ui.t("Another trusted device is already viewing this screen.", "另一台受信设备正在查看此屏幕。");
            default -> ui.t("This machine is not ready to share its screen.", "这台机器目前无法共享屏幕。");
        };
    }

    private void rename() {
        prompt(ui.t("Rename machine", "重命名机器"), name, ui.t("Name", "名称"), (input, prompt) -> {
            String next = input.getText().toString().replaceAll("[\\p{Z}\\s\\p{Cc}]+", " ").strip();
            if (next.isEmpty() || next.contains("/") || next.getBytes(StandardCharsets.UTF_8).length > 64) {
                input.setError(ui.t("Enter a name up to 64 UTF-8 bytes, without /.",
                        "名称不能包含 /，且 UTF-8 编码不得超过 64 字节。"));
                return;
            }
            prompt.dismiss();
            if (!next.equals(name)) save("RenameMachine", request("machineName", next), () -> name = next);
        });
    }

    private void togglePaused() {
        boolean target = !paused;
        if (!target) {
            save("SetMachinePaused", request("paused", false), () -> paused = false);
            return;
        }
        new AlertDialog.Builder(activity).setTitle(ui.t("Stop accepting new tasks?", "停止接收新任务？"))
                .setMessage(ui.t("You can resume accepting tasks at any time.", "可以随时恢复接收新任务。"))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(ui.t("Stop accepting", "停止接收"),
                        (d, which) -> save("SetMachinePaused", request("paused", true), () -> paused = true))
                .show();
    }

    private void remove(JSONObject project) {
        String id = project.optString("projectId");
        new AlertDialog.Builder(activity)
                .setTitle(ui.t("Remove project " + id + "?", "移除项目 " + id + "？"))
                .setMessage(ui.t("The folder and its files stay on the machine. Agents cannot start new sessions in it as a project.",
                        "目录和文件仍保留在机器上，智能体将不能再以该项目启动新会话。"))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(ui.t("Remove project", "移除项目"),
                        (d, which) -> save("RemoveProject", request("projectId", id), () -> projects.remove(project)))
                .show();
    }

    private void confirmRemoveMachine() {
        new AlertDialog.Builder(activity)
                .setTitle(ui.t("Remove machine “" + name + "”?", "移除机器「" + name + "」？"))
                .setMessage(ui.t("This removes " + machineId + " from this Hermesh account. Its sessions and Her will no longer be accessible here; files on the machine stay.",
                        "这会从当前 Hermesh 账号移除 " + machineId + "。此处将无法再访问它的会话和 Her，机器上的文件会保留。"))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(ui.t("Remove machine", "移除机器"), (d, which) -> {
                    if (!begin()) return;
                    call("ListMachines", new JSONObject(), (result, error) -> {
                        if (!finish()) return;
                        JSONObject machine = find(result, "machines", "machineId", machineId);
                        if (error != null || !canRemoveMachine(machine)) {
                            render(error != null ? error : ui.t("This machine is no longer listed or belongs to a trusted device.",
                                    "这台机器已不在列表中，或属于受信任的设备。"));
                            return;
                        }
                        save("RemoveMachine", request("eraseHer", false), dialog::dismiss);
                    });
                }).show();
    }

    private void editProject(JSONObject selected) {
        if (!begin()) return;
        // Use the same registered project's path for discovery and the write.
        call("ListMachineFolders", request("path", selected.optString("path")), (result, error) -> {
            if (!finish()) return;
            String path = selected.optString("path");
            if (error != null || result == null || !path.equals(result.optString("fullPath"))) {
                render(error != null ? error : ui.t("The registered folder could not be verified.",
                        "无法确认已注册的目录。"));
                return;
            }
            render("");
            projectEditor(selected, result);
        });
    }

    private void projectEditor(JSONObject project, JSONObject folder) {
        String id = project.optString("projectId"), path = project.optString("path");
        String originalMode = project.optString("workspace");
        String originalBase = project.optString("defaultBaseRef");
        String originalDescription = project.optString("description");
        boolean repo = folder.optBoolean("repo");
        LinearLayout form = body();
        line(form, id, INK);
        line(form, path, MUTED);
        EditText description = ui.input(ui.t("Description (optional)", "项目说明（可选）"), true);
        description.setText(originalDescription);
        ui.add(form, description, MATCH, WRAP);

        RadioGroup mode = new RadioGroup(activity);
        RadioButton worktree = option(ui.t("Separate worktree", "独立工作树"));
        RadioButton inPlace = option(ui.t("In place: agents edit this folder directly", "直接使用：智能体直接修改此目录"));
        mode.addView(worktree);
        mode.addView(inPlace);
        worktree.setEnabled(repo);
        mode.check(repo && "WORKSPACE_WORKTREE".equals(originalMode) ? worktree.getId() : inPlace.getId());
        ui.add(form, mode, MATCH, WRAP);
        Spinner branches = new Spinner(activity);
        List<String> refs = new ArrayList<>();
        refs.add("HEAD");
        if (repo) {
            line(form, ui.t("Base branch for new worktrees", "新工作树的基础分支"), MUTED);
            if (!originalBase.isEmpty() && !refs.contains(originalBase)) refs.add(originalBase);
            JSONArray known = folder.optJSONArray("branches");
            for (int i = 0; known != null && i < known.length(); i++) {
                String ref = known.optString(i);
                if (!ref.isBlank() && !refs.contains(ref)) refs.add(ref);
            }
            List<String> labels = new ArrayList<>(refs);
            labels.set(0, ui.t("Current branch", "当前分支"));
            ArrayAdapter<String> adapter = new ArrayAdapter<>(activity, android.R.layout.simple_spinner_item, labels);
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            branches.setAdapter(adapter);
            branches.setSelection(Math.max(0, refs.indexOf(originalBase)));
            branches.setEnabled(worktree.isChecked());
            mode.setOnCheckedChangeListener((group, checked) -> branches.setEnabled(checked == worktree.getId()));
            ui.add(form, branches, MATCH, WRAP);
        } else {
            line(form, ui.t("This folder is not a Git repository; separate worktrees are unavailable.",
                    "此目录不是 Git 仓库，无法使用独立工作树。"), MUTED);
        }
        AlertDialog editor = new AlertDialog.Builder(activity).setTitle(ui.t("Edit project", "编辑项目"))
                .setView(ui.scroll(form)).setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(ui.t("Save", "保存"), null).create();
        editor.show();
        editor.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String text = description.getText().toString().strip();
            if (text.codePointCount(0, text.length()) > 200) {
                description.setError(ui.t("Use at most 200 characters.", "不得超过 200 个字符。"));
                return;
            }
            String nextMode = worktree.isChecked() ? "WORKSPACE_WORKTREE" : "WORKSPACE_IN_PLACE";
            String base = worktree.isChecked() ? refs.get(Math.max(0, branches.getSelectedItemPosition())) : "";
            if (nextMode.equals(originalMode) && (base.equals(originalBase)
                    || ("HEAD".equals(base) && originalBase.isEmpty())) && text.equals(originalDescription)) {
                editor.dismiss();
                return;
            }
            JSONObject next = request("projectId", id, "path", path, "workspace", nextMode,
                    "defaultBaseRef", base, "description", text);
            Runnable apply = () -> {
                editor.dismiss();
                updateProject(project, next, repo);
            };
            if (!nextMode.equals(originalMode) && inPlace.isChecked()) {
                new AlertDialog.Builder(activity).setTitle(ui.t("Use the original folder?", "直接使用原目录？"))
                        .setMessage(ui.t("Agents in new sessions will change the original folder directly: " + path,
                                "新会话中的智能体将直接修改原目录：" + path))
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(ui.t("Save", "保存"), (d, which) -> apply.run()).show();
            } else {
                apply.run();
            }
        });
    }

    private void updateProject(JSONObject previous, JSONObject next, boolean repo) {
        if (!begin()) return;
        String id = previous.optString("projectId");
        call("ListProjects", request(), (result, error) -> {
            if (!finish()) return;
            JSONObject current = find(result, "projects", "projectId", id);
            if (error != null || !sameProject(previous, current)) {
                if (current != null && machineId.equals(current.optString("machineId"))) {
                    projects.remove(previous);
                    projects.add(current);
                }
                render(error != null ? error : ui.t("The project could not be verified or its settings changed. Review it before trying again.",
                        "无法确认此项目，或其设置已改变。请检查后再试。"));
                return;
            }
            save("AddProject", next, () -> {
                projects.remove(previous);
                try {
                    projects.add(new JSONObject(next.toString()).put("repo", repo));
                } catch (JSONException impossible) {
                    throw new AssertionError(impossible);
                }
            });
        });
    }

    static boolean sameProject(JSONObject a, JSONObject b) {
        if (b == null || !canEditProject(a) || !canEditProject(b)) return false;
        for (String field : new String[]{"machineId", "projectId", "path", "workspace", "defaultBaseRef", "description"}) {
            if (!a.optString(field).equals(b.optString(field))) return false;
        }
        return true;
    }

    static boolean canEditProject(JSONObject project) {
        String mode = project.optString("workspace");
        return !project.optString("projectId").isBlank() && !"scratch".equals(project.optString("projectId"))
                && !project.optString("path").isBlank()
                && ("WORKSPACE_IN_PLACE".equals(mode) || "WORKSPACE_WORKTREE".equals(mode))
                && !hasLegacyScope(project);
    }

    private static boolean hasLegacyScope(JSONObject project) {
        JSONArray agents = project.optJSONArray("agents");
        return agents != null && agents.length() != 0;
    }

    static boolean canRemoveMachine(JSONObject machine) {
        return machine != null && !machine.optString("machineId").isBlank()
                && !machine.optBoolean("local") && machine.optString("deviceKeyId").isEmpty();
    }

    static boolean supports(JSONObject status, String method) {
        JSONArray methods = status == null ? null : status.optJSONArray("methods");
        if (methods == null || methods.length() == 0) return true;
        for (int i = 0; i < methods.length(); i++) {
            if (method.equals(methods.optString(i))) return true;
        }
        return false;
    }

    private static JSONObject find(JSONObject result, String rows, String field, String id) {
        JSONArray array = result == null ? null : result.optJSONArray(rows);
        for (int i = 0; array != null && i < array.length(); i++) {
            JSONObject row = array.optJSONObject(i);
            if (row != null && id.equals(row.optString(field))) return row;
        }
        return null;
    }

    private RadioButton option(String label) {
        RadioButton button = new RadioButton(activity);
        button.setId(View.generateViewId());
        button.setText(label);
        return button;
    }

    private boolean begin() {
        if (busy || !dialog.isShowing()) return false;
        busy = true;
        render("");
        return true;
    }

    private boolean finish() {
        busy = false;
        return dialog.isShowing();
    }

    private void save(String method, JSONObject request, Runnable applied) {
        if (!begin()) return;
        call(method, request, (value, error) -> {
            if (!finish()) return;
            if (error == null || error.isBlank()) applied.run();
            if (dialog.isShowing()) render(error == null ? "" : error);
        });
    }

    private final class Storage {
        private final LinearLayout rows = body();
        private final boolean releaseSupported = WorktreeRelease.supported(initialMachine.optJSONObject("status"));
        private AlertDialog window;
        private JSONObject last;
        private WorktreeRelease.Target lastReleased;
        private String releaseNotice = "";
        private boolean releaseConfirmed;
        private boolean loading;

        void show() {
            window = new AlertDialog.Builder(activity).setTitle(ui.t("Worktree storage", "工作树存储"))
                    .setView(ui.scroll(rows)).setPositiveButton(android.R.string.ok, null).create();
            window.show();
            refresh();
        }

        private void refresh() {
            if (loading || !window.isShowing()) return;
            loading = true;
            render(null);
            call("ListWorkspaces", request("cached", false), (value, error) -> {
                if (!window.isShowing()) return;
                loading = false;
                if (value != null && error == null) {
                    last = value;
                    if (lastReleased != null && WorktreeRelease.find(value, lastReleased.sessionId()) == null) {
                        lastReleased = null;
                    }
                }
                render(value == null && error == null
                        ? ui.t("Could not read worktree storage.", "无法读取工作树存储。") : error);
            });
        }

        private void render(String error) {
            rows.removeAllViews();
            line(rows, name, INK);
            if (loading) line(rows, ui.t("Reading worktree storage…", "正在读取工作树存储…"), MUTED);
            if (error != null) line(rows, error, RED);
            line(rows, releaseNotice, releaseConfirmed ? GREEN : AMBER);
            if (!loading) action(rows, ui.t("Refresh storage", "刷新存储"), () -> {
                releaseNotice = "";
                refresh();
            });
            if (last == null) return;
            long total = last.optLong("diskTotalBytes");
            if (total > 0) line(rows, ui.t("Disk available: ", "磁盘可用：")
                    + bytes(last.optLong("diskFreeBytes")) + " / " + bytes(total), MUTED);
            boolean automatic = last.optBoolean("autoRelease");
            line(rows, automatic ? ui.t("Automatic cleanup is on", "自动清理已开启")
                    : ui.t("Automatic cleanup is off", "自动清理已关闭"), INK);
            line(rows, ui.t("The machine can release clean worktrees idle for seven days. Git branches are kept.",
                    "机器可释放闲置七天且无本地改动的工作树，Git 分支会保留。"), MUTED);
            if (!releaseSupported) line(rows, ui.t("Update Hermesh on this machine to release worktrees here.",
                    "更新这台机器上的 Hermesh 后，即可在这里释放工作树。"), MUTED);
            if (!loading && error == null) {
                action(rows, automatic ? ui.t("Turn off automatic cleanup", "关闭自动清理")
                        : ui.t("Turn on automatic cleanup", "开启自动清理"), () -> confirmPolicy(!automatic));
            }
            JSONArray worktrees = last.optJSONArray("workspaces");
            if (worktrees == null || worktrees.length() == 0) {
                line(rows, ui.t("No session worktrees take up space here.", "这里没有占用空间的会话工作树。"), MUTED);
                return;
            }
            int shown = Math.min(100, worktrees.length());
            for (int i = 0; i < shown; i++) {
                JSONObject worktree = worktrees.optJSONObject(i);
                if (worktree == null) continue;
                ui.space(rows, 10);
                String title = worktree.optString("title");
                line(rows, title.isBlank() ? worktree.optString("sessionId") : title, INK);
                String size = worktree.optString("sizeError");
                line(rows, worktree.optString("projectId"), MUTED);
                line(rows, size.isEmpty() ? bytes(worktree.optLong("sizeBytes")) : size, MUTED);
                line(rows, worktree.optString("path"), MUTED);
                line(rows, blockText(worktree.optString("block")), AMBER);
                WorktreeRelease.Target target = WorktreeRelease.target(worktree);
                if (releaseSupported && !loading && error == null && target != null && !awaitingRemoval(target)
                        && WorktreeRelease.find(last, target.sessionId()) == worktree) {
                    action(rows, ui.t("Release clean worktree", "释放干净的工作树"), () -> confirmRelease(target));
                }
            }
            if (shown < worktrees.length()) {
                line(rows, ui.t("Showing the 100 largest worktrees.", "仅显示占用空间最大的 100 个工作树。"), MUTED);
            }
        }

        private String blockText(String block) {
            return switch (block) {
                case "WORKSPACE_BLOCK_BUSY" -> ui.t("Session is active", "会话正在运行");
                case "WORKSPACE_BLOCK_CHANGES" -> ui.t("Has local changes", "存在本地改动");
                case "WORKSPACE_BLOCK_LOCAL_FILES" -> ui.t("Has local files that must be kept", "存在须保留的本地文件");
                case "WORKSPACE_BLOCK_UNVERIFIED" -> ui.t("Worktree could not be verified", "无法确认此工作树");
                default -> "";
            };
        }

        private void confirmRelease(WorktreeRelease.Target target) {
            if (!storageOpen() || loading) return;
            String detail = name + " (" + machineId + ")\n" + target.label() + "\n"
                    + target.projectId() + "\n" + target.path() + "\n\n"
                    + ui.t("Remove this working copy. The Git branch and any conversation stay. A later message can recreate a session’s worktree. Generated files may need rebuilding.",
                            "移除此工作副本。Git 分支和已有会话会保留，之后发送消息可重新创建会话的工作树。生成文件可能需要重新构建。");
            new AlertDialog.Builder(activity).setTitle(ui.t("Release this clean worktree?", "释放这个干净的工作树？"))
                    .setMessage(detail).setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(ui.t("Release", "释放"), (d, which) -> release(target)).show();
        }

        private boolean storageOpen() {
            return window.isShowing() && dialog.isShowing() && !activity.isFinishing() && !activity.isDestroyed();
        }

        private boolean awaitingRemoval(WorktreeRelease.Target target) {
            return lastReleased != null && lastReleased.sessionId().equals(target.sessionId());
        }

        private void release(WorktreeRelease.Target target) {
            if (!releaseSupported || !storageOpen() || loading || awaitingRemoval(target)) return;
            loading = true;
            releaseNotice = "";
            releaseConfirmed = false;
            render(null);
            call("ListWorkspaces", request("cached", false), (fresh, failure) -> {
                if (!storageOpen()) return;
                if (fresh != null && failure == null) last = fresh;
                JSONObject worktree = WorktreeRelease.find(fresh, target.sessionId());
                if (failure != null || !target.equals(WorktreeRelease.target(worktree))) {
                    loading = false;
                    render(failure != null ? failure : ui.t("This worktree changed or is no longer eligible. Nothing was released.",
                            "此工作树状态已变化或不再符合条件，没有执行释放。"));
                    return;
                }
                call("ReleaseWorkspaces", request("sessionIds", new JSONArray().put(target.sessionId()), "force", false),
                        (response, error) -> finishRelease(target, response, error));
            });
        }

        private void finishRelease(WorktreeRelease.Target target, JSONObject response, String error) {
            if (!storageOpen()) return;
            loading = false;
            WorktreeRelease.Outcome result = error == null ? WorktreeRelease.outcome(response, target.sessionId()) : null;
            releaseConfirmed = result != null && result.released();
            if (releaseConfirmed) {
                lastReleased = target;
                releaseNotice = ui.t("Worktree released: ", "已释放工作树：") + target.label();
            } else if (result != null) {
                String reason = result.error().isBlank() ? blockText(result.block()) : result.error();
                releaseNotice = ui.t("The machine kept this worktree.", "主机保留了此工作树。")
                        + (reason.isBlank() ? "" : " " + reason);
            } else {
                releaseNotice = ui.t("Could not confirm the release. Check the updated storage list before trying again.",
                        "无法确认是否释放。请查看更新后的存储列表，再决定是否重试。");
                if (error != null) releaseNotice += " " + error;
            }
            refresh();
        }

        private void confirmPolicy(boolean enabled) {
            String title = enabled ? ui.t("Turn on automatic cleanup?", "开启自动清理？")
                    : ui.t("Turn off automatic cleanup?", "关闭自动清理？");
            String detail = enabled
                    ? ui.t("On " + name + ", Hermesh may remove verified working copies after seven idle days. The branch and conversation stay, and the next message recreates the worktree.",
                            "在「" + name + "」上，Hermesh 可能移除闲置七天且通过校验的工作副本。分支和会话会保留，发送下一条消息时会重新创建工作树。")
                    : ui.t("Hermesh will stop automatically releasing inactive worktrees on " + name + ".",
                            "Hermesh 将不再自动释放「" + name + "」上闲置的工作树。");
            new AlertDialog.Builder(activity).setTitle(title).setMessage(detail)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(enabled ? ui.t("Turn on", "开启") : ui.t("Turn off", "关闭"),
                            (d, which) -> changePolicy(enabled)).show();
        }

        private void changePolicy(boolean enabled) {
            if (loading || !window.isShowing() || !dialog.isShowing()) return;
            loading = true;
            releaseNotice = "";
            render(null);
            call("SetWorkspacePolicy", request("autoRelease", enabled), (value, error) -> {
                if (!window.isShowing()) return;
                loading = false;
                if (error == null) refresh();
                else render(error);
            });
        }

        private String bytes(long count) {
            return Formatter.formatShortFileSize(activity, Math.max(0, count));
        }
    }

    private void confirmProject(JSONObject listing) {
        String path = listing.optString("fullPath");
        if (!projectPickerLive() || path.isEmpty()
                || projects.stream().anyMatch(p -> path.equals(p.optString("path")))) return;
        boolean repo = listing.optBoolean("repo");
        String id = projectId(listing.optString("path", path), existingIds());
        LinearLayout form = body();
        line(form, id, INK);
        line(form, path, MUTED);
        LinearLayout disclosure = ui.column();
        ui.add(form, disclosure, MATCH, WRAP);
        RadioGroup mode = new RadioGroup(activity);
        RadioButton inPlace = new RadioButton(activity);
        Spinner branches = new Spinner(activity);
        List<String> refs = new ArrayList<>();
        refs.add("");
        if (repo) {
            RadioButton worktree = new RadioButton(activity);
            worktree.setId(View.generateViewId());
            worktree.setText(ui.t("Separate worktree", "每个会话使用独立工作树"));
            mode.addView(worktree);
            inPlace.setId(View.generateViewId());
            inPlace.setText(ui.t("In place: agents edit this folder directly", "直接使用：智能体直接修改此目录"));
            mode.addView(inPlace);
            mode.check(worktree.getId());
            ui.add(form, mode, MATCH, WRAP);
            line(form, ui.t("Base branch for new worktrees", "新工作树的基础分支"), MUTED);
            List<String> labels = new ArrayList<>();
            labels.add(ui.t("Current branch", "当前分支"));
            JSONArray choices = listing.optJSONArray("branches");
            for (int i = 0; choices != null && i < choices.length(); i++) {
                String ref = choices.optString(i);
                if (!ref.isEmpty()) {
                    refs.add(ref);
                    labels.add(ref);
                }
            }
            ArrayAdapter<String> adapter = new ArrayAdapter<>(activity, android.R.layout.simple_spinner_item, labels);
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            branches.setAdapter(adapter);
            ui.add(form, branches, MATCH, WRAP);
            mode.setOnCheckedChangeListener((group, checked) -> branches.setEnabled(!inPlace.isChecked()));
        } else {
            line(form, ui.t("This is not a Git repository. Agents will edit this folder directly.",
                    "此目录不是 Git 仓库，智能体将直接修改其中的文件。"), MUTED);
        }
        TextView feedback = ui.text("", 13, RED, false);
        if (projectPicked != null) {
            line(form, ui.t("Machine: ", "机器：") + name, INK);
            ui.add(form, feedback, MATCH, WRAP);
        }
        AlertDialog confirmation = new AlertDialog.Builder(activity).setTitle(ui.t("Add project", "添加项目"))
                .setView(ui.scroll(form)).setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(ui.t("Add project", "添加项目"), null).create();
        if (projectPicked != null) projectPickerChild = confirmation;
        confirmation.show();
        confirmation.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            boolean local = !repo || inPlace.isChecked();
            String workspace = local ? "WORKSPACE_IN_PLACE" : "WORKSPACE_WORKTREE";
            JSONObject project = request("projectId", id, "path", path, "workspace", workspace,
                    "defaultBaseRef", local ? "" : refs.get(Math.max(0, branches.getSelectedItemPosition())));
            if (projectPicked == null) {
                confirmation.dismiss();
                save("AddProject", project, () -> projects.add(project));
            } else if (projectPickerLive() && dialog.isShowing() && confirmation.isShowing()) {
                verifyAndAddProject(project, confirmation, feedback);
            }
        });
        Result disclosed = (response, error) -> activity.runOnUiThread(() -> {
            if (activity.isFinishing() || activity.isDestroyed() || !projectPickerLive()
                    || !dialog.isShowing() || !confirmation.isShowing()) return;
            ProjectGrantDisclosure.Reach reach = error == null ? ProjectGrantDisclosure.parse(response) : null;
            disclosure.removeAllViews();
            for (String message : ProjectGrantDisclosure.messages(ui, reach, id)) line(disclosure, message, AMBER);
            confirmation.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(true);
        });
        if (grantReader == null) {
            disclosed.complete(null, null);
        } else {
            line(disclosure, ui.t("Checking existing agent grants…", "正在核验现有智能体授权…"), MUTED);
            confirmation.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
            grantReader.read(machineId, id, disclosed);
        }
    }

    private boolean projectPickerLive() {
        return projectPickerScope == null || projectPickerScope.getAsBoolean();
    }

    private void verifyAndAddProject(JSONObject project, AlertDialog confirmation, TextView feedback) {
        var add = confirmation.getButton(AlertDialog.BUTTON_POSITIVE);
        add.setEnabled(false);
        feedback.setText(ui.t("Checking the machine’s projects…", "正在核验机器上的项目…"));
        BooleanSupplier current = () -> projectPickerLive() && dialog.isShowing() && confirmation.isShowing();
        call("ListProjects", request(), (before, readError) -> {
            if (!current.getAsBoolean()) return;
            List<JSONObject> rows = verifiedProjectRows(before, readError);
            if (rows == null || rows.stream().anyMatch(row -> project.optString("projectId").equals(row.optString("projectId"))
                    || project.optString("path").equals(row.optString("path")))) {
                feedback.setText(ui.t("Could not confirm that this folder and project name are available.",
                        "无法确认此目录和项目名称未被使用。"));
                add.setEnabled(true);
                return;
            }
            feedback.setText(ui.t("Adding project and verifying the result…", "正在添加项目并核验结果…"));
            call("AddProject", project, (receipt, error) -> {
                if (!current.getAsBoolean()) return;
                if (receipt == null || receipt.length() != 0 || (error != null && !error.isBlank())) {
                    feedback.setText(ui.t("Could not confirm the project was added. Check the computer before retrying.",
                            "无法确认项目已添加。请先检查这台电脑，再重试。"));
                    return;
                }
                readAddedProject(project, confirmation, feedback, current, 4);
            });
        });
    }

    private void readAddedProject(JSONObject requested, AlertDialog confirmation, TextView feedback,
                                  BooleanSupplier current, int attempts) {
        if (!current.getAsBoolean()) return;
        call("ListProjects", request(), (after, error) -> {
            if (!current.getAsBoolean()) return;
            List<JSONObject> rows = verifiedProjectRows(after, error);
            JSONObject found = rows == null ? null : rows.stream()
                    .filter(row -> requested.optString("projectId").equals(row.optString("projectId")))
                    .findFirst().orElse(null);
            String base = requested.optString("defaultBaseRef");
            String workspace = requested.optString("workspace");
            if (base.isEmpty() && "WORKSPACE_WORKTREE".equals(workspace)) base = "HEAD";
            if (found != null && requested.optString("path").equals(found.optString("path"))
                    && workspace.equals(found.optString("workspace"))
                    && base.equals(found.optString("defaultBaseRef"))) {
                confirmation.dismiss();
                dialog.dismiss();
                projectPicked.accept(found);
            } else if (found == null && rows != null && attempts > 1) {
                // The owner’s projects replica may take a moment to report the confirmed change.
                new Handler(Looper.getMainLooper()).postDelayed(() ->
                        readAddedProject(requested, confirmation, feedback, current, attempts - 1), 300);
            } else {
                feedback.setText(ui.t("Could not verify the added project. Check the computer before retrying.",
                        "无法核验已添加的项目。请先检查这台电脑，再重试。"));
            }
        });
    }

    private List<JSONObject> verifiedProjectRows(JSONObject response, String error) {
        if (response == null || (error != null && !error.isBlank())) return null;
        JSONArray unreachable = response.optJSONArray("unreachable");
        if ((response.has("unreachable") && unreachable == null) || (unreachable != null && unreachable.length() > 0)) return null;
        JSONArray listed = response.optJSONArray("projects");
        if (response.has("projects") && listed == null) return null;
        List<JSONObject> rows = new ArrayList<>();
        for (int i = 0; listed != null && i < listed.length(); i++) {
            JSONObject row = listed.optJSONObject(i);
            if (row == null || !machineId.equals(row.optString("machineId")) || row.optString("projectId").isEmpty()
                    || rows.stream().anyMatch(prior -> row.optString("projectId").equals(prior.optString("projectId")))) return null;
            rows.add(row);
        }
        return rows;
    }

    private List<String> existingIds() {
        List<String> ids = new ArrayList<>();
        for (JSONObject project : projects) ids.add(project.optString("projectId"));
        return ids;
    }

    static String projectId(String path, List<String> taken) {
        String base = folderName(path).toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9._-]", "-").replaceFirst("^[._-]+", "");
        if (base.isEmpty()) base = "project";
        if (base.length() > 60) base = base.substring(0, 60);
        String candidate = base;
        for (int index = 2; taken.contains(candidate) || "scratch".equals(candidate); index++) {
            String suffix = "-" + index;
            candidate = base.substring(0, Math.min(base.length(), 64 - suffix.length())) + suffix;
        }
        return candidate;
    }

    private final class Browser {
        private final LinearLayout listing = body();
        private final ScrollView scroll = ui.scroll(listing);
        private AlertDialog window;
        private int generation;
        private String currentPath = "~";
        private String fullPath = "";

        void show() { show(() -> {}); }

        void show(Runnable closed) {
            window = new AlertDialog.Builder(activity).setTitle(ui.t("Browse folders", "浏览目录"))
                    .setView(scroll).setNegativeButton(android.R.string.cancel, null).create();
            if (projectPicked != null) dialog = window;
            window.setOnDismissListener(unused -> closed.run());
            window.show();
            open("~");
        }

        void dismiss() {
            if (projectPickerChild != null) projectPickerChild.dismiss();
            if (window != null) window.dismiss();
        }

        private void open(String path) {
            open(path, false);
        }

        private void open(String path, boolean created) {
            if (!window.isShowing() || !projectPickerLive() || path.isEmpty()) return;
            int current = ++generation;
            scroll.scrollTo(0, 0);
            listing.removeAllViews();
            navigation();
            line(listing, ui.t("Reading folders…", "正在读取目录…"), MUTED);
            call("ListMachineFolders", request("path", path), (response, error) -> {
                if (!window.isShowing() || !projectPickerLive() || current != generation) return;
                listing.removeAllViews();
                if (response == null || (error != null && !error.isBlank())
                        || (created && !path.equals(response.optString("fullPath")))) {
                    navigation();
                    line(listing, error != null ? error : created
                            ? ui.t("The new folder could not be verified. Reopen the parent folder to check it.",
                                    "无法确认新目录。请重新打开上级目录进行检查。")
                            : ui.t("Could not read folders.", "无法读取目录。"), RED);
                    return;
                }
                currentPath = response.optString("path", path);
                fullPath = response.optString("fullPath");
                navigation();
                line(listing, fullPath.isEmpty() ? currentPath : fullPath, INK);
                if (ProjectFolderCreate.eligible(machineId, fullPath)
                        && supports(initialMachine.optJSONObject("status"), "ApplySettings")) {
                    String parent = fullPath;
                    boolean windows = platform.startsWith("windows") || parent.startsWith("\\\\")
                            || parent.matches("^[A-Za-z]:[\\\\/].*");
                    action(listing, ui.t("New folder…", "新建目录…"), () -> track(ProjectFolderCreate.show(activity, machineId, name,
                            parent, windows, rpc, () -> window.isShowing() && dialog.isShowing()
                                    && projectPickerLive() && current == generation,
                            child -> open(child, true))));
                }
                if (!fullPath.isEmpty() && !containerRoot(currentPath) && !containerRoot(fullPath)) {
                    JSONObject used = projects.stream().filter(p -> fullPath.equals(p.optString("path")))
                            .findFirst().orElse(null);
                    if (used == null) {
                        action(listing, ui.t("Choose this folder", "选择此目录"), () -> {
                            if (projectPicked == null) window.dismiss();
                            confirmProject(response);
                        });
                    } else {
                        line(listing, ui.t("Already registered as ", "已注册为 ") + used.optString("projectId"), MUTED);
                    }
                }
                JSONArray entries = response.optJSONArray("folders");
                if (entries == null || entries.length() == 0) {
                    line(listing, ui.t("No subfolders.", "没有子目录。"), MUTED);
                    return;
                }
                for (int i = 0; i < entries.length(); i++) {
                    JSONObject entry = entries.optJSONObject(i);
                    if (entry == null || entry.optString("path").isEmpty()) continue;
                    action(listing, entry.optString("name") + " ›", () -> openEntry(entry));
                }
            });
        }

        private void navigation() {
            String parent = parentFolder(currentPath, fullPath);
            if (!parent.isEmpty()) action(listing, ui.t("Parent folder", "上一级目录"), () -> open(parent));
            action(listing, ui.t("Type a path…", "输入路径…"), () ->
                    track(prompt(ui.t("Folder path on this machine", "这台机器上的目录路径"), "",
                            platform.startsWith("windows") ? "C:\\code\\project" : "~/code/project", (input, d) -> {
                                String entered = input.getText().toString().strip();
                                if (entered.isEmpty()) {
                                    input.setError(ui.t("Enter a folder path.", "请输入目录路径。"));
                                } else {
                                    d.dismiss();
                                    open(entered);
                                }
                            })));
        }

        private void openEntry(JSONObject entry) {
            String path = entry.optString("path");
            if (!entry.optBoolean("protected")) {
                open(path);
                return;
            }
            track(new AlertDialog.Builder(activity).setTitle(ui.t("Open protected folder?", "打开受保护的目录？"))
                    .setMessage(ui.t("Someone at the Mac may need to allow Hermesh to read this folder.",
                            "可能需要在 Mac 上允许 Hermesh 读取此目录。"))
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(ui.t("Open folder", "打开目录"), (d, which) -> open(path)).show());
        }

        private void track(AlertDialog child) {
            if (projectPicked != null) projectPickerChild = child;
        }
    }

    static boolean containerRoot(String path) {
        return "~".equals(path) || "/".equals(path) || path.matches("(?i)[a-z]:[\\\\/]*")
                || path.matches("\\\\\\\\[^\\\\]+\\\\[^\\\\]+\\\\?");
    }

    static String parentFolder(String path, String fullPath) {
        if ("~".equals(path)) path = fullPath;
        if (path.isEmpty() || containerRoot(path)) return "";
        int separator = path.contains("/") ? path.lastIndexOf('/') : path.lastIndexOf('\\');
        if (separator < 0) return "";
        if (separator == 0 || (separator == 2 && path.charAt(1) == ':')) separator++;
        return path.substring(0, separator);
    }

    private static String folderName(String path) {
        int separator = path.contains("/") ? path.lastIndexOf('/') : path.lastIndexOf('\\');
        return path.substring(separator + 1);
    }

    private interface InputResult {
        void accept(EditText input, AlertDialog dialog);
    }

    private AlertDialog prompt(String title, String text, String hint, InputResult accepted) {
        EditText input = ui.input(hint, false);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setText(text);
        input.setSelection(input.length());
        LinearLayout form = body();
        ui.add(form, input, MATCH, WRAP);
        AlertDialog window = new AlertDialog.Builder(activity).setTitle(title).setView(form)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(ui.t("Continue", "继续"), null).create();
        window.show();
        window.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> accepted.accept(input, window));
        return window;
    }

    private LinearLayout body() {
        LinearLayout column = ui.column();
        ui.pad(column, 20, 8, 20, 12);
        return column;
    }

    private void action(LinearLayout body, String text, Runnable click) {
        ui.space(body, 8);
        ui.add(body, ui.action(text, false, click), MATCH, WRAP);
    }

    private void line(LinearLayout body, String text, int color) {
        if (text.isEmpty()) return;
        ui.space(body, 4);
        ui.add(body, ui.text(text, 13, color, false), MATCH, WRAP);
    }

    private JSONObject request(Object... pairs) {
        try {
            JSONObject json = new JSONObject().put("machineId", machineId);
            for (int i = 0; i < pairs.length; i += 2) json.put((String) pairs[i], pairs[i + 1]);
            return json;
        } catch (JSONException error) {
            throw new AssertionError(error);
        }
    }

    private void call(String method, JSONObject request, Result result) {
        rpc.call(method, request, (response, error) ->
                activity.runOnUiThread(() -> result.complete(response, error)));
    }
}
