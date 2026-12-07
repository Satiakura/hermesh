package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.text.format.Formatter;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.stream.Collectors;

import static ai.hermesh.android.HermeshUi.*;

/** Her's state and model selection on one of the owner's machines. */
final class HerEnvironment {
    private final Activity activity;
    private final HermeshUi ui;
    private final HerService service;
    private final HerWorkspacePanel.DraftTarget draftTarget;
    private final HerWorkspacePanel.RoutineRevealTarget routineRevealTarget;
    private HerWorkspacePanel.DeliveryRevealTarget deliveryRevealTarget;
    private HerWorkspacePanel.ProgressSourceNavigation progressSourceNavigation;
    private final HerDeliveryPreview deliveryPreview;
    private final HerConnectors connectorCalls;
    private HerConnectors composerConnectorCalls;
    private final HerConnectorAuth connectorAuth;
    private final HerChatGptAuth chatGptAuth;
    private final HerSkillArchive.Picker skillArchivePicker;
    private final HerConversationClear.Target conversationClear;
    private AlertDialog dialog, choice;
    private AlertDialog clearConfirmation;
    private HerConversationClear.Connection clearAttempt;
    private HerConversationClear.Offer awaitingMain;
    private LinearLayout content;
    private JSONObject machine, session, bot, snapshot;
    private HerWorkspacePanel workspace;
    private ScheduledTaskScope scheduledTasks;
    private HerReplyDraft.Target conversationProgress;
    private HerConnectorPanel connectors;
    private BooleanSupplier composerConnectorCurrent;
    private int connectorRevision;
    private HerBrowserStatus browser;
    private HerWebSearch webSearch;
    private HerSkillsPanel skills;
    private HerSkillArchive skillArchive, pendingSkillPick;
    private HerModelProviders modelProviders;
    private boolean modelKeyForeground = true;
    private HerService.PermissionOffer renderedPermission;
    private String task = "", conversation = "", changeStatus = "", permissionStatus = "", notificationsStatus = "", renderedKey = "";
    private String clearStatus = "";
    private String reviewedPermission, permissionAwaitingSession = "";
    private List<Model> models = List.of();
    private Storage storage;
    private int generation, loading;
    private boolean online, modelsFailed, storageFailed, changing, savingPermission, savingNotifications, clearingMain;

    private record ScheduledTaskScope(String machine, String task, String bot, String conversation, String session) {
        static ScheduledTaskScope of(JSONObject machine, String task, JSONObject state) {
            return new ScheduledTaskScope(machine.optString("machineId"), task,
                    object(state, "bot").optString("id"), state.optString("conversation"),
                    object(object(state, "snapshot"), "session").optString("session_id"));
        }
    }

    HerEnvironment(Activity activity, HermeshUi ui, HerService service, HerWorkspacePanel.DraftTarget draftTarget,
                   HerDeliveryPreview deliveryPreview, HerConnectorAuth connectorAuth, HerChatGptAuth chatGptAuth,
                   HerWorkspacePanel.RoutineRevealTarget routineRevealTarget, HerSkillArchive.Picker skillArchivePicker) {
        this(activity, ui, service, draftTarget, deliveryPreview, connectorAuth, chatGptAuth, routineRevealTarget,
                skillArchivePicker, service::mainClearConnection);
    }

    HerEnvironment(Activity activity, HermeshUi ui, HerService service, HerWorkspacePanel.DraftTarget draftTarget,
                   HerDeliveryPreview deliveryPreview, HerConnectorAuth connectorAuth, HerChatGptAuth chatGptAuth,
                   HerWorkspacePanel.RoutineRevealTarget routineRevealTarget, HerSkillArchive.Picker skillArchivePicker,
                   HerConversationClear.Target conversationClear) {
        this.activity = activity;
        this.ui = ui;
        this.service = service;
        this.draftTarget = draftTarget;
        this.routineRevealTarget = routineRevealTarget;
        this.deliveryPreview = deliveryPreview;
        connectorCalls = new HerConnectors(service);
        composerConnectorCalls = connectorCalls;
        this.connectorAuth = connectorAuth;
        this.chatGptAuth = chatGptAuth;
        this.skillArchivePicker = skillArchivePicker;
        this.conversationClear = conversationClear;
    }

    void setDeliveryRevealTarget(HerWorkspacePanel.DeliveryRevealTarget target) { deliveryRevealTarget = target; }
    void setProgressSourceNavigation(HerWorkspacePanel.ProgressSourceNavigation navigation) {
        progressSourceNavigation = navigation;
    }

    void setComposerConnectorTransport(HerConnectors.Transport transport) {
        composerConnectorCalls = new HerConnectors(service, transport);
    }

    void showComposerConnectors(JSONObject machine, JSONObject state, BooleanSupplier current) {
        if (machine == null || !current.getAsBoolean() || activity.isFinishing() || activity.isDestroyed()) return;
        dismiss();
        composerConnectorCurrent = current;
        connectorRevision = state.optInt("connectorRevision");
        connectors = new HerConnectorPanel(activity, ui, composerConnectorCalls, machine.optString("machineId"),
                composerConnectorsOnline(machine, state), connectorAuth, current);
        connectors.showQuick();
    }

    private static boolean composerConnectorsOnline(JSONObject machine, JSONObject state) {
        return reachable(machine) && state.optBoolean("environmentOnline");
    }

    void show(JSONObject machine, String task, JSONObject state) {
        if (machine == null || dialog != null || activity.isFinishing() || activity.isDestroyed()) return;
        if (scheduledTasks != null || conversationProgress != null) dismiss();
        this.machine = machine;
        this.task = task;
        conversation = state.optString("conversation");
        snapshot = object(state, "snapshot");
        bot = object(state, "bot");
        session = object(snapshot, "session");
        online = state.optBoolean("online");
        connectorRevision = state.optInt("connectorRevision");
        models = List.of();
        storage = null;
        loading = 0;
        changeStatus = permissionStatus = notificationsStatus = clearStatus = "";
        permissionAwaitingSession = "";
        modelsFailed = storageFailed = changing = savingPermission = savingNotifications = false;
        content = ui.column();
        ui.pad(content, 24, 10, 24, 12);
        dialog = new AlertDialog.Builder(activity)
                .setTitle(t("Her environment", "Her 的运行环境"))
                .setView(ui.scroll(content))
                .setPositiveButton(t("Done", "完成"), null)
                .create();
        AlertDialog shown = dialog;
        shown.setOnDismissListener(ignored -> { if (dialog == shown) dismiss(); });
        dialog.show();
        load();
    }

    void update(JSONObject next, String task, JSONObject state) {
        chatGptAuth.invalidate();
        if (dialog == null) {
            if (composerConnectorCurrent != null) {
                if (next == null || !composerConnectorCurrent.getAsBoolean() || !connectors.showing()) dismiss();
                else updateConnectors(composerConnectorsOnline(next, state), state.optInt("connectorRevision"));
            } else if (conversationProgress != null && workspace != null) {
                if (!matchesProgress(next, task, state, conversationProgress)) dismiss();
                else workspace.update(next, object(state, "bot"), object(state, "snapshot"));
            } else if (scheduledTasks != null && workspace != null) {
                if (next == null || !scheduledTasks.equals(ScheduledTaskScope.of(next, task, state))) dismiss();
                else workspace.update(next, object(state, "bot"), object(state, "snapshot"));
            }
            return;
        }
        if (next == null || !id().equals(next.optString("machineId")) || !this.task.equals(task)) {
            dismiss();
            return;
        }
        boolean becameReachable = !reachable(machine) && reachable(next);
        boolean started = !object(machine, "her").optBoolean("running") && object(next, "her").optBoolean("running");
        machine = next;
        snapshot = object(state, "snapshot");
        bot = object(state, "bot");
        JSONObject nextSession = object(snapshot, "session");
        online = state.optBoolean("online");
        conversation = state.optString("conversation");
        if (awaitingMain != null && (!conversation.isEmpty() || !bot.optString("id").isEmpty()
                && !awaitingMain.bot().equals(bot.opt("id")))) {
            dismiss();
            return;
        }
        if (awaitingMain != null && online && HerConversationClear.freshMain(awaitingMain, bot, nextSession)) {
            Toast.makeText(activity, t("Main conversation cleared.", "主对话已清空。"), Toast.LENGTH_SHORT).show();
            dismiss();
            return;
        }
        if (awaitingMain == null && !session.optString("session_id").isEmpty() && !nextSession.optString("session_id").isEmpty()
                && !session.optString("session_id").equals(nextSession.optString("session_id"))) {
            dismiss();
            return;
        }
        session = nextSession;
        String permissionMode = session.optString("permission_mode");
        if (reviewedPermission != null && (!online || !reviewedPermission.equals(permissionMode)) && choice != null) {
            choice.dismiss();
        }
        reconcilePermissionStatus();
        if (clearAttempt != null && !clearingMain && (!clearScopeAvailable() || !clearAttempt.current())) {
            clearStatus = t("The main conversation changed. Open it and review again.", "主对话已变化，请打开后重新查看。");
            closeClearReview();
        }
        if (workspace != null) workspace.update(machine, bot, snapshot);
        updateConnectors(reachable(machine), state.optInt("connectorRevision"));
        if (browser != null) browser.update(browserAccess());
        if (webSearch != null) webSearch.update(webSearchAccess());
        if (skills != null) skills.update(skillAccess(object(machine, "her")));
        if (modelProviders != null) {
            JSONObject her = object(machine, "her");
            modelProviders.update(reachable(machine), supports(her, HerService.EnvironmentRead.MODELS.method),
                    supportsVisibility(her), supportsChatGptSignIn(her),
                    supportsProviderRefresh(her), supportsChatGptDisconnect(her));
            updateModelKeyState(her);
        }
        if (becameReachable || started) load();
        else if (!renderedKey.equals(summary()) || renderedPermission != permissionOffer()) render();
    }

    private void updateConnectors(boolean connected, int revision) {
        if (connectors != null && connectors.showing()) {
            connectors.update(connected);
            if (connected && connectorRevision != revision) connectors.refresh();
        }
        connectorRevision = revision;
    }

    private String summary() {
        JSONObject her = object(machine, "her");
        return machine.optString("machineName") + "|" + reachable(machine) + "|" + online + "|"
                + her.toString() + "|" + session.optString("session_id") + "|" + session.optString("model")
                + "|" + session.optString("thinking") + "|" + session.optString("permission_mode")
                + "|" + bot.optString("id") + "|" + bot.optBoolean("muted") + "|" + HerDeliverySeen.count(bot)
                + "|" + (notificationOffer() != null)
                + "|" + (clearConnection() != null) + "|" + clearStatus;
    }

    private void load() {
        int request = ++generation;
        loading = 0;
        modelsFailed = storageFailed = false;
        if (reachable(machine)) {
            boolean readModels = supports(object(machine, "her"), HerService.EnvironmentRead.MODELS.method);
            boolean readStorage = supports(object(machine, "her"), HerService.EnvironmentRead.STORAGE.method);
            loading = (readModels ? 1 : 0) + (readStorage ? 1 : 0);
            if (readModels) service.readEnvironment(id(), HerService.EnvironmentRead.MODELS, (reply, error) -> {
                if (dialog == null || request != generation) return;
                loading--;
                modelsFailed = error != null || reply == null || reply.optJSONArray("models") == null;
                if (!modelsFailed) models = readModels(reply);
                render();
            });
            if (readStorage) service.readEnvironment(id(), HerService.EnvironmentRead.STORAGE, (reply, error) -> {
                if (dialog == null || request != generation) return;
                loading--;
                if (error == null && reply != null) storage = readStorage(reply);
                storageFailed = error != null || storage == null;
                render();
            });
        }
        render();
    }

    private void render() {
        if (dialog == null) return;
        renderedKey = summary();
        content.removeAllViews();
        JSONObject her = object(machine, "her");
        heading(machine.optString("machineName", id()));
        line(!reachable(machine) ? t("Machine offline", "机器离线")
                : online ? t("Connected to Her", "已连接 Her")
                : her.optBoolean("running") ? t("Her is running", "Her 正在运行")
                : t("Her is not responding", "Her 暂未响应"));
        String version = her.optString("version");
        if (!version.isEmpty()) line(t("Her version: ", "Her 版本：") + version);
        int unread = her.optInt("unread");
        if (unread > 0) line(t("Unread: ", "未读：") + unread);
        if (!bot.optString("id").isEmpty()) {
            HerService.NotificationOffer notifications = notificationOffer();
            String status = bot.optBoolean("muted") ? t("Notifications: Muted", "通知：已静音")
                    : t("Notifications: On", "通知：已开启");
            if (savingNotifications) line(t("Saving the notification setting…", "正在保存通知设置…"));
            else if (notifications != null) action(status, () -> confirmNotifications(notifications));
            else line(status);
            if (!notificationsStatus.isEmpty()) line(notificationsStatus);
            action(t("Workspace details", "工作区详情"), () -> openWorkspace(false));
            action(t("Files Her sent", "Her 发送的文件"), () -> openWorkspace(true));
            long newFiles = HerDeliverySeen.count(bot);
            if (newFiles > 0) line(t(newFiles + " new", newFiles + " 个新文件"));
        }
        if (supports(her, "mcp/list")) {
            action(t("Connectors", "连接器"), () -> {
                connectors = new HerConnectorPanel(activity, ui, connectorCalls, id(), reachable(machine), connectorAuth);
                connectors.show();
            });
        }
        action(t("Skills", "技能"), () -> {
            HerService.ModelProviderScope scope = service.modelProviderScope(id());
            String computer = machine.optString("machineName", id());
            HerSkillsPanel panel = new HerSkillsPanel(activity, ui, computer, skillAccess(her),
                    (ref, result) -> service.readSkills(scope, ref, result),
                    (ref, expected, enabled, result) -> service.setSkillEnabled(scope, ref, expected, enabled, result),
                    (ref, result) -> service.readSkillFiles(scope, ref, result),
                    (ref, file, result) -> service.readSkillFile(scope, ref, file, result),
                    (ref, result) -> service.removeSkill(scope, ref, result));
            skills = panel;
            skillArchive = new HerSkillArchive(activity, ui, computer, HerSkillArchive.directory(activity),
                    intent -> pickSkillArchive(panel, intent), (stage, extension, result) ->
                            service.prepareSkillArchive(scope, stage, extension, result),
                    (token, decision, result) -> service.commitSkillArchive(scope, token, decision, result),
                    panel::archiveChanged, panel::refreshInstallation);
            panel.setArchive(skillArchive);
            panel.show();
        });
        action(t("Web Search", "网页搜索"), () -> {
            if (webSearch != null && webSearch.showing()) return;
            HerService.ModelProviderScope scope = service.modelProviderScope(id());
            webSearch = new HerWebSearch(activity, ui, machine.optString("machineName", id()), webSearchAccess(),
                    (operation, params, result) -> service.webSearchSettings(scope, operation, params, result),
                    new HerWebSearch.Keys() {
                        @Override public void offer(String source, String action, HerService.SettingsResult result) {
                            service.webSearchKeyOffer(scope, source, action, result);
                        }

                        @Override public void update(HerWebSearch.KeyOffer offer, byte[] key, HerService.SettingsResult result) {
                            service.webSearchKeyUpdate(scope, offer, key, result);
                        }
                    });
            webSearch.show();
        });
        action(t("Browser", "浏览器"), () -> {
            String selected = id();
            HerService.ModelProviderScope scope = service.modelProviderScope(selected);
            String computer = machine.optString("machineName", selected);
            HerBrowserSites sites = scope == null ? null : new HerBrowserSites(activity, ui, computer, scope,
                    new HerBrowserSites.Calls() {
                        @Override public void list(HerService.SettingsResult result) {
                            service.listBrowserSitePermissions(scope, result);
                        }

                        @Override public void revoke(String origin, String level, String version,
                                                     HerService.SettingsResult result) {
                            service.revokeBrowserSitePermission(scope, origin, level, version, result);
                        }
                    });
            browser = new HerBrowserStatus(activity, ui, computer,
                    browserAccess(), result -> service.readBrowserStatus(scope, result),
                    (operation, expected, value, result) -> service.updateBrowser(scope, operation, expected, value, result),
                    result -> service.installBrowser(scope, result), sites);
            browser.show();
        });

        heading(t("Conversation permissions", "对话权限"));
        String mode = session.optString("permission_mode");
        if (online) {
            line(HerPermissionModes.current(ui, mode));
            if (!session.optString("session_id").isEmpty()) {
                action(t("Review permission modes", "查看权限模式"), this::reviewPermissions);
            }
        } else line(t("Open a live conversation to check its permission mode.", "打开实时对话后可查看权限模式。"));
        HerService.PermissionOffer offer = renderedPermission = permissionOffer();
        if (offer != null && !savingPermission) {
            action(t("Ask every time", "每次都询问"), () -> confirmPermission(offer));
        }
        if (savingPermission) line(t("Saving permission mode…", "正在保存权限模式…"));
        if (!permissionStatus.isEmpty()) line(permissionStatus);

        heading(t("Model", "模型"));
        String ref = session.optString("model");
        Model model = models.stream().filter(m -> m.id.equals(ref)).findFirst().orElse(null);
        if (!ref.isEmpty()) line(model == null ? modelName(ref) : model.label);
        else if (her.optBoolean("running") && !her.optBoolean("modelReady")) {
            line(t("No usable model is configured on this machine.", "此机器尚未配置可用模型。"));
        } else if (!online) line(t("Model settings require an open conversation.", "打开对话后可调整模型设置。"));
        if (model != null && !model.levels.isEmpty()) {
            line(t("Thinking: ", "思考强度：") + thinkingName(session.optString("thinking", "default")));
        }
        long modelCount = models.stream().filter(Model::selectable).count();
        if (modelCount > 0) line(t("Available in the model menu: ", "模型菜单中的可用模型：") + modelCount);
        boolean editable = online && reachable(machine) && !ref.isEmpty() && !changing
                && supports(her, "session/op");
        if (editable && models.stream().anyMatch(m -> m.selectable && !m.id.equals(ref))) {
            action(t("Change model", "更换模型"), () -> pickModel(ref));
        }
        if (editable && model != null && model.selectable && !model.levels.isEmpty()) {
            action(t("Change thinking", "调整思考强度"), () -> pickThinking(model));
        }
        if (changing) line(t("Saving model settings…", "正在保存模型设置…"));
        if (!changeStatus.isEmpty()) line(changeStatus);
        if (modelsFailed) line(t("Could not read the available models.", "无法读取可用模型。"));
        action(t("Model providers", "模型服务"), this::showModelProviders);

        heading(t("Storage", "存储空间"));
        if (storage != null) {
            line(t("Total: ", "总计：") + size(storage.total));
            for (Part part : storage.parts) line(kind(part.kind) + " · " + size(part.bytes));
            if (!storage.home.isEmpty()) line(t("On this machine: ", "在此机器上：") + storage.home);
        } else if (!supports(her, HerService.EnvironmentRead.STORAGE.method)) {
            line(t("This version of Her does not report storage usage.", "此版本的 Her 不提供存储使用情况。"));
        } else if (storageFailed) {
            line(t("Could not read storage usage.", "无法读取存储使用情况。"));
        } else if (!reachable(machine)) {
            line(t("Connect to the machine to read storage usage.", "连接机器后可查看存储使用情况。"));
        }
        if (loading > 0) line(t("Reading environment details…", "正在读取环境详情…"));
        if (loading == 0 && reachable(machine) && (modelsFailed || storageFailed)) {
            action(t("Retry", "重试"), this::load);
        }
        if (clearConnection() != null) {
            ui.space(content, 12);
            TextView reset = ui.action(t("Clear conversation", "清空对话"), false, this::reviewClearConversation);
            reset.setTextColor(ui.color(RED));
            ui.add(content, reset, MATCH, WRAP);
        }
        if (!clearStatus.isEmpty()) line(clearStatus);
    }

    private void openWorkspace(boolean files) {
        workspace = workspacePanel(machine, bot, snapshot);
        if (task.isEmpty() && conversation.isEmpty()) workspace.setDeliveryRevealTarget(deliveryRevealTarget);
        if (files) workspace.showSentFiles();
        else workspace.show();
    }

    void showConversationProgress(JSONObject machine, String task, JSONObject state, HerReplyDraft.Target target, String agent) {
        if (dialog != null || activity.isFinishing() || activity.isDestroyed() || !matchesProgress(machine, task, state, target)) return;
        if (workspace != null) dismiss();
        workspace = workspacePanel(machine, object(state, "bot"), object(state, "snapshot"));
        if (workspace.showConversationProgress(agent)) conversationProgress = target;
        else workspace = null;
    }

    private static boolean matchesProgress(JSONObject machine, String task, JSONObject state, HerReplyDraft.Target target) {
        if (machine == null || target == null || !target.valid() || !reachable(machine) || !state.optBoolean("online")
                || !target.machine().equals(state.opt("machineId")) || !target.task().equals(state.opt("sessionId"))) return false;
        ScheduledTaskScope shown = ScheduledTaskScope.of(machine, task, state);
        return target.machine().equals(shown.machine()) && target.task().equals(shown.task()) && target.bot().equals(shown.bot())
                && target.conversation().equals(shown.conversation()) && target.session().equals(shown.session());
    }

    void dismissConversationProgress() {
        if (workspace != null) workspace.dismissProgressSource();
        if (conversationProgress != null) dismiss();
    }

    void showScheduledTasks(JSONObject machine, String task, JSONObject state, String routine, String name) {
        if (machine == null || dialog != null || activity.isFinishing() || activity.isDestroyed()) return;
        ScheduledTaskScope scope = ScheduledTaskScope.of(machine, task, state);
        if (scope.machine().isEmpty() || scope.bot().isEmpty() || scope.session().isEmpty()) return;
        if (workspace != null) dismiss();
        scheduledTasks = scope;
        workspace = workspacePanel(machine, object(state, "bot"), object(state, "snapshot"));
        if (task.isEmpty() && state.optString("conversation").isEmpty()) workspace.setDeliveryRevealTarget(deliveryRevealTarget);
        workspace.showScheduledTasks(routine, name);
    }

    boolean showScheduledRun(JSONObject machine, String task, JSONObject state, String routine, String run,
                             String name, HerWorkspacePanel.RoutineSourceRead source) {
        if (machine == null || dialog != null || activity.isFinishing() || activity.isDestroyed()
                || source == null || !source.current()) return false;
        ScheduledTaskScope scope = ScheduledTaskScope.of(machine, task, state);
        if (scope.machine().isEmpty() || scope.bot().isEmpty() || scope.session().isEmpty()
                || !scope.machine().equals(state.opt("machineId")) || !task.equals(state.opt("sessionId"))
                || !state.optBoolean("online")) return false;
        if (workspace != null) dismiss();
        scheduledTasks = scope;
        workspace = workspacePanel(machine, object(state, "bot"), object(state, "snapshot"));
        if (workspace.showScheduledRun(routine, run, name, source)) return true;
        scheduledTasks = null;
        workspace = null;
        return false;
    }

    private HerWorkspacePanel workspacePanel(JSONObject machine, JSONObject bot, JSONObject snapshot) {
        HerWorkspacePanel panel = new HerWorkspacePanel(activity, ui, service, machine, bot, snapshot, draftTarget,
                deliveryPreview, routineRevealTarget);
        panel.setProgressSourceNavigation(progressSourceNavigation);
        return panel;
    }

    private boolean clearScopeAvailable() {
        return dialog != null && task.isEmpty() && conversation.isEmpty() && online && reachable(machine)
                && !bot.optString("id").isEmpty() && !session.optString("session_id").isEmpty()
                && HerConversationClear.advertised(object(machine, "her"));
    }

    private HerConversationClear.Connection clearConnection() {
        if (clearAttempt != null || awaitingMain != null || !clearScopeAvailable()) return null;
        HerConversationClear.Connection connection = conversationClear.connect(id(), bot.optString("id"));
        return connection != null && connection.current() ? connection : null;
    }

    private void reviewClearConversation() {
        if (choice != null || dialog == null || !dialog.isShowing()) return;
        HerConversationClear.Connection connection = clearConnection();
        if (connection == null) return;
        String expectedBot = bot.optString("id"), oldSession = session.optString("session_id");
        AlertDialog settings = dialog;
        clearAttempt = connection;
        BooleanSupplier current = () -> dialog == settings && dialog.isShowing() && connection == clearAttempt
                && clearScopeAvailable() && connection.current() && expectedBot.equals(bot.opt("id"))
                && oldSession.equals(session.opt("session_id"));
        clearStatus = t("Checking the current main conversation…", "正在检查当前主对话…");
        render();
        connection.prepare((reply, error) -> {
            if (!current.getAsBoolean()) return;
            HerConversationClear.Offer offer = error == null ? HerConversationClear.offer(reply, expectedBot, oldSession) : null;
            if (offer == null) {
                closeClearReview();
                clearStatus = t("Could not review the current main conversation. Wait until Her is idle and try again.",
                        "无法审核当前主对话。请等 Her 空闲后重试。");
                render();
                return;
            }
            clearStatus = "";
            String assistant = HerWorkspacePanel.safeRoutineName(bot.optString("name", expectedBot));
            String computer = HerWorkspacePanel.safeRoutineName(machine.optString("machineName", id()));
            AlertDialog confirmation = HerConversationClear.review(activity, ui, offer,
                    assistant.isEmpty() ? expectedBot : assistant, computer.isEmpty() ? id() : computer,
                    current, () -> {
                        clearingMain = true;
                        clearStatus = t("Clearing the reviewed main conversation…", "正在清空已审核的主对话…");
                        render();
                        connection.commit(offer.token(), (receipt, failure) -> {
                            if (dialog != settings || !dialog.isShowing() || connection != clearAttempt || !task.isEmpty()
                                    || !conversation.isEmpty() || !bot.optString("id").isEmpty() && !expectedBot.equals(bot.opt("id"))
                                    || !session.optString("session_id").isEmpty() && !oldSession.equals(session.opt("session_id"))) return;
                            boolean verified = failure == null && HerConversationClear.verifiedClear(receipt, offer);
                            closeClearReview();
                            awaitingMain = verified ? offer : null;
                            clearStatus = verified ? t("Waiting for the new main conversation to open…", "正在等待新的主对话打开…")
                                    : clearUnconfirmed();
                            render();
                        });
                    });
            clearConfirmation = confirmation;
            if (confirmation != null) confirmation.setOnDismissListener(ignored -> {
                if (clearConfirmation != confirmation) return;
                clearConfirmation = null;
                if (!clearingMain) {
                    closeClearReview();
                    render();
                }
            });
            render();
        });
    }

    private void closeClearReview() {
        clearAttempt = null;
        clearingMain = false;
        AlertDialog review = clearConfirmation;
        clearConfirmation = null;
        if (review != null) review.dismiss();
    }

    private String clearUnconfirmed() {
        return t("Could not verify the fresh main conversation. Review the current conversation before trying again.",
                "无法确认新的主对话。请先查看当前对话再试。");
    }

    private HerService.PermissionOffer permissionOffer() {
        return online && reachable(machine) && supports(object(machine, "her"), "session/op")
                ? service.permissionOffer(id(), session.optString("session_id")) : null;
    }

    private HerService.NotificationOffer notificationOffer() {
        return dialog != null && reachable(machine) && supports(object(machine, "her"), HerService.NOTIFICATIONS_METHOD)
                ? service.notificationOffer(id(), bot.optString("id")) : null;
    }

    private void confirmNotifications(HerService.NotificationOffer offer) {
        if (choice != null || savingNotifications || !offer.equals(notificationOffer())) return;
        AlertDialog settings = dialog;
        choice = HerNotificationSettings.confirmation(activity, ui, bot.optString("name", "Her"),
                machine.optString("machineName", id()), offer.muted(),
                () -> dialog == settings && offer.equals(notificationOffer()),
                () -> applyNotifications(offer, settings));
        AlertDialog confirmation = choice;
        confirmation.setOnDismissListener(d -> { if (choice == confirmation) choice = null; });
        confirmation.show();
    }

    private void applyNotifications(HerService.NotificationOffer offer, AlertDialog settings) {
        savingNotifications = true;
        notificationsStatus = "";
        if (!service.setNotifications(offer, (receipt, error) -> {
            if (dialog != settings) return;
            savingNotifications = false;
            if (error != null) notificationError();
            render();
        })) {
            savingNotifications = false;
            notificationError();
        }
        render();
    }

    private void notificationError() {
        notificationsStatus = t("The machine did not confirm the change. Check its connection and try again.",
                "机器未确认更改。请检查连接后重试。");
    }

    private void confirmPermission(HerService.PermissionOffer offer) {
        if (dialog == null || choice != null || permissionOffer() != offer || savingPermission) return;
        choice = new AlertDialog.Builder(activity)
                .setTitle(t("Ask every time in this conversation?", "在此对话中每次都询问？"))
                .setMessage(t("Her will ask before future tool uses that require approval. This does not revoke existing grants or stop work already approved.",
                        "今后 Her 使用需要批准的工具前会先询问。此操作不会撤销现有授权或停止已经批准的工作。"))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Apply", "应用"), (d, which) -> applyPermission(offer)).create();
        AlertDialog confirmation = choice;
        confirmation.setOnDismissListener(d -> { if (choice == confirmation) choice = null; });
        confirmation.show();
    }

    private void applyPermission(HerService.PermissionOffer offer) {
        if (dialog == null || savingPermission) return;
        AlertDialog original = dialog;
        permissionStatus = "";
        permissionAwaitingSession = "";
        JSONObject her = object(machine, "her");
        boolean reviewed = supports(her, HerService.PERMISSION_MODE_READ) && supports(her, HerService.PERMISSION_MODE_ASK);
        savingPermission = permissionOffer() == offer && service.askEveryTime(offer, reviewed, (reply, failure) -> {
            if (dialog != original) return;
            savingPermission = false;
            if (failure == null) {
                permissionAwaitingSession = offer.session();
                permissionStatus = t("Waiting for this conversation to report its permission mode…", "正在等待此对话报告权限模式…");
                reconcilePermissionStatus();
            } else permissionStatus = t("Could not change the permission mode.", "无法更改权限模式。");
            render();
        });
        if (!savingPermission) {
            permissionStatus = t("The live conversation changed. Review its permissions again.",
                    "实时对话已变化，请重新查看其权限。");
        }
        render();
    }

    private void reconcilePermissionStatus() {
        if (!permissionAwaitingSession.isEmpty() && online && permissionAwaitingSession.equals(session.opt("session_id"))
                && "manual".equals(session.opt("permission_mode"))) {
            permissionAwaitingSession = "";
            permissionStatus = t("Permission mode saved.", "权限模式已保存。");
        }
    }

    private void reviewPermissions() {
        if (dialog == null || choice != null || !online || session.optString("session_id").isEmpty()) return;
        reviewedPermission = session.optString("permission_mode");
        String assistant = HerWorkspacePanel.safeRoutineName(bot.optString("name", "Her"));
        String computer = HerWorkspacePanel.safeRoutineName(machine.optString("machineName", id()));
        AlertDialog review = HerPermissionModes.review(activity, ui, assistant.isEmpty() ? "Her" : assistant,
                computer.isEmpty() ? id() : computer, reviewedPermission);
        choice = review;
        review.setOnDismissListener(ignored -> {
            if (choice == review) {
                choice = null;
                reviewedPermission = null;
            }
        });
        review.show();
    }

    private void pickModel(String current) {
        List<Model> options = models.stream().filter(m -> m.selectable && !m.id.equals(current))
                .collect(Collectors.toList());
        pick(t("Change model", "更换模型"), options.stream().map(Model::label).toArray(String[]::new), index -> {
            Model model = options.get(index);
            confirm(model.id, null, model.label);
        });
    }

    private void pickThinking(Model model) {
        String current = session.optString("thinking", "default");
        List<String> options = model.levels.stream().filter(level -> !current.equals(level))
                .collect(Collectors.toList());
        pick(t("Change thinking", "调整思考强度"), options.stream().map(this::thinkingName).toArray(String[]::new),
                index -> {
                    String level = options.get(index);
                    confirm(model.id, level, model.label + " · " + thinkingName(level));
                });
    }

    private void pick(String title, String[] labels, IntConsumer selected) {
        if (labels.length == 0 || choice != null) return;
        choice = new AlertDialog.Builder(activity).setTitle(title).setItems(labels, (d, which) -> {
            choice = null;
            selected.accept(which);
        }).setNegativeButton(android.R.string.cancel, null).create();
        AlertDialog picker = choice;
        picker.setOnDismissListener(d -> { if (choice == picker) choice = null; });
        picker.show();
    }

    private void confirm(String model, String thinking, String label) {
        if (dialog == null || choice != null) return;
        String expected = session.optString("session_id");
        changeStatus = "";
        choice = new AlertDialog.Builder(activity).setTitle(t("Apply to this conversation?", "应用于此对话？"))
                .setMessage(label + (thinking == null
                        ? t("\n\nHer will use this model for future replies in this conversation.",
                            "\n\nHer 将用此模型继续回复此对话。") : ""))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Apply", "应用"), (d, which) -> apply(expected, model, thinking)).create();
        AlertDialog confirmation = choice;
        confirmation.setOnDismissListener(d -> { if (choice == confirmation) choice = null; });
        confirmation.show();
    }

    private void apply(String expected, String model, String thinking) {
        if (dialog == null || changing) return;
        Model allowed = models.stream().filter(m -> m.selectable && m.id.equals(model)).findFirst().orElse(null);
        if (allowed == null || thinking != null && (!model.equals(session.optString("model"))
                || !allowed.levels.contains(thinking))) return;
        AlertDialog original = dialog;
        changing = service.setConversationModel(id(), expected, model, thinking, (reply, error) -> {
            if (dialog != original) return;
            changing = false;
            changeStatus = error == null ? t("Model settings saved.", "模型设置已保存。")
                    : t("Could not apply these model settings.", "无法应用这些模型设置。");
            render();
        });
        if (!changing) changeStatus = t("Open a live conversation before changing its model.", "请先打开实时对话，再调整模型。");
        render();
    }

    void dismiss() {
        AlertDialog previous = dialog;
        dialog = null;
        scheduledTasks = null;
        conversationProgress = null;
        composerConnectorCurrent = null;
        closeClearReview();
        awaitingMain = null;
        if (choice != null) choice.dismiss();
        choice = null;
        reviewedPermission = null;
        if (workspace != null) workspace.dismiss();
        workspace = null;
        if (connectors != null) connectors.dismiss();
        connectors = null;
        if (browser != null) browser.dismiss();
        browser = null;
        if (webSearch != null) webSearch.dismiss();
        webSearch = null;
        if (skills != null) skills.dismiss();
        skills = null;
        skillArchive = null;
        if (modelProviders != null) {
            service.invalidateModelKeyOperations();
            modelProviders.dismiss();
        }
        modelProviders = null;
        if (previous != null && previous.isShowing()) previous.dismiss();
        generation++;
    }

    private void pickSkillArchive(HerSkillsPanel panel, Intent intent) {
        if (dialog == null || panel != skills || skillArchive == null || pendingSkillPick != null) throw new IllegalStateException();
        pendingSkillPick = skillArchive;
        try {
            skillArchivePicker.launch(intent);
        } catch (RuntimeException failure) {
            pendingSkillPick = null;
            throw failure;
        }
    }

    void onSkillArchiveResult(Uri uri) {
        HerSkillArchive pending = pendingSkillPick;
        pendingSkillPick = null;
        if (pending != null && pending == skillArchive && dialog != null) pending.selected(uri);
    }

    boolean skillArchivePickerPending() {
        return dialog != null && pendingSkillPick != null && pendingSkillPick == skillArchive && pendingSkillPick.pickerPending();
    }

    void onSkillArchiveBackground() {
        if (skillArchive != null) skillArchive.background();
    }

    void onModelKeyForeground() {
        modelKeyForeground = true;
        if (modelProviders != null) updateModelKeyState(object(machine, "her"));
    }

    void onModelKeyBackground() {
        modelKeyForeground = false;
        service.invalidateModelKeyOperations();
        if (modelProviders != null) modelProviders.onModelKeyBackground();
    }

    void showModelSetup(JSONObject machine, String task, JSONObject state) {
        show(machine, task, state);
        if (machine != null && dialog != null && id().equals(machine.optString("machineId")) && this.task.equals(task)) {
            showModelProviders();
        }
    }

    private void showModelProviders() {
        if (dialog == null || modelProviders != null && modelProviders.showing()) return;
        AlertDialog origin = dialog;
        String selected = id();
        String computer = machine.optString("machineName", selected);
        JSONObject her = object(machine, "her");
        HerService.ModelProviderScope scope = service.modelProviderScope(selected);
        HerChatGptAuth.Target auth = scope == null ? null
                : new HerChatGptAuth.Target(scope.owner(), scope.device(), selected, task);
        modelProviders = new HerModelProviders(activity, ui, computer, reachable(machine),
                supports(her, HerService.EnvironmentRead.MODELS.method), supportsVisibility(her),
                result -> service.readModelProviders(scope, result),
                (refId, expected, shown, result) -> service.setModelVisibility(scope, refId, expected, shown, result),
                () -> { if (dialog != null && id().equals(selected)) load(); });
        modelProviders.setProviderRefresh(supportsProviderRefresh(her),
                (ref, result) -> service.refreshModelProvider(scope, ref, result));
        modelProviders.setModelKeySetup(modelKeyForeground && supportsModelKeys(her),
                scope == null ? null : new HerModelKeySetup.Request() {
                    @Override public boolean current() {
                        return modelKeyForeground && dialog == origin && reachable(machine)
                                && supportsModelKeys(object(machine, "her"))
                                && scope.equals(service.modelProviderScope(selected));
                    }

                    @Override public void offer(String keyRef, HerService.SettingsResult result) {
                        offer(keyRef, HerModelKeySetup.Action.ADD, result);
                    }

                    @Override public void offer(String keyRef, HerModelKeySetup.Action action,
                                                HerService.SettingsResult result) {
                        if (current() && (action == HerModelKeySetup.Action.ADD
                                || supportsModelKeyEditing(object(machine, "her")))) {
                            service.offerModelKey(scope, keyRef, action, result);
                        } else result.complete(null, "failed_precondition");
                    }

                    @Override public void add(HerModelKeySetup.Offer offer, byte[] key, HerService.SettingsResult result) {
                        update(offer, key, result);
                    }

                    @Override public void update(HerModelKeySetup.Offer offer, byte[] key, HerService.SettingsResult result) {
                        if (current() && (offer.action() == HerModelKeySetup.Action.ADD
                                || supportsModelKeyEditing(object(machine, "her")))) {
                            service.writeModelKey(scope, offer, key, result);
                        } else {
                            if (key != null) HerConnectorToken.clear(key);
                            result.complete(null, "failed_precondition");
                        }
                    }
                });
        updateModelKeyState(her);
        modelProviders.setChatGptDisconnect(scope != null && supportsChatGptDisconnect(her),
                (ref, result) -> service.disconnectChatGpt(scope, ref, result));
        modelProviders.setChatGptSignIn(auth != null && supportsChatGptSignIn(her),
                auth == null ? null : eligible -> chatGptAuth.confirm(auth, computer, eligible, () -> {
                    if (dialog == null || !id().equals(selected)) return;
                    if (modelProviders != null) modelProviders.refreshChatGpt();
                    load();
                }));
        modelProviders.show();
    }

    private void updateModelKeyState(JSONObject her) {
        modelProviders.updateModelKeyState(modelKeyForeground && supportsModelKeys(her),
                modelKeyForeground && supportsModelKeyEditing(her), online && her.optBoolean("modelReady"));
    }

    private void heading(String text) {
        ui.space(content, 10);
        ui.add(content, ui.title(text, 17), MATCH, WRAP);
        ui.space(content, 5);
    }

    private void line(String text) {
        TextView row = ui.text(text, 14, MUTED, false);
        ui.add(content, row, MATCH, WRAP);
        ui.space(content, 5);
    }

    private void action(String name, Runnable run) {
        View button = ui.action(name, false, run);
        ui.add(content, button, MATCH, WRAP);
        ui.space(content, 5);
    }

    private String kind(String kind) {
        return switch (kind) {
            case "conversations" -> t("Conversations", "对话");
            case "sent" -> t("Files sent to you", "发送给你的文件");
            case "files" -> t("Files", "文件");
            case "browser" -> t("Browser", "浏览器");
            case "cache" -> t("Cache", "缓存");
            case "trash" -> t("Deleted conversations", "已删除的对话");
            case "memory" -> t("Memory", "记忆");
            default -> t("Settings and other", "设置及其他");
        };
    }

    private String thinkingName(String level) {
        return switch (level) {
            case "default" -> t("Default", "默认");
            case "off" -> t("Off", "关闭");
            case "on" -> t("On", "开启");
            case "minimal" -> t("Minimal", "最少");
            case "low" -> t("Low", "低");
            case "medium" -> t("Medium", "中");
            case "high" -> t("High", "高");
            default -> level;
        };
    }

    private String size(long value) { return Formatter.formatShortFileSize(activity, value); }
    private String id() { return machine.optString("machineId"); }
    private String t(String en, String zh) { return ui.t(en, zh); }
    private static boolean reachable(JSONObject value) { return value.optBoolean("online") || value.optBoolean("local"); }

    static boolean supports(JSONObject her, String method) {
        JSONArray methods = her.optJSONArray("methods");
        if (methods == null || methods.length() == 0) return true;
        for (int i = 0; i < methods.length(); i++) if (method.equals(methods.optString(i))) return true;
        return false;
    }

    private HerSkillsPanel.Access skillAccess(JSONObject her) {
        JSONArray methods = her.optJSONArray("methods");
        boolean advertised = methods != null && methods.length() > 0;
        boolean writable = online && reachable(machine) && advertised;
        return new HerSkillsPanel.Access(reachable(machine), supports(her, "skills/list"), supports(her, "skills/read"),
                writable && supports(her, "skills/set_enabled"), advertised && supports(her, "skills/files"),
                writable && supports(her, "skills/remove"),
                writable && supports(her, "skills/prepare_install_archive") && supports(her, "skills/commit_install_archive"));
    }

    private HerWebSearch.Access webSearchAccess() {
        JSONObject her = object(machine, "her");
        JSONArray methods = her.optJSONArray("methods");
        boolean keys = methods != null && methods.length() > 0
                && supports(her, "web_search/key_offer") && supports(her, "web_search/update_key");
        return new HerWebSearch.Access(reachable(machine), supports(her, "web_search/status"),
                supports(her, "config/write"), supports(her, "web_search/test"), keys);
    }

    private HerBrowserStatus.Access browserAccess() {
        JSONObject her = object(machine, "her");
        JSONArray methods = her.optJSONArray("methods");
        boolean known = methods != null && methods.length() > 0;
        return new HerBrowserStatus.Access(reachable(machine), supports(her, "browser/status"),
                known && supports(her, "config/read") && supports(her, "config/write"),
                known && supports(her, "browser/install"));
    }

    private static boolean supportsVisibility(JSONObject her) {
        JSONArray methods = her.optJSONArray("methods");
        return methods != null && methods.length() > 0 && supports(her, "models/show");
    }

    private static boolean supportsProviderRefresh(JSONObject her) {
        JSONArray methods = her.optJSONArray("methods");
        return methods != null && methods.length() > 0 && supports(her, "models/refresh");
    }

    private static boolean supportsModelKeys(JSONObject her) {
        JSONArray methods = her.optJSONArray("methods");
        return her.optBoolean("running") && methods != null && methods.length() > 0
                && supports(her, "auth/keyOffer") && supports(her, "auth/addKey");
    }

    private static boolean supportsModelKeyEditing(JSONObject her) {
        return supportsModelKeys(her) && supports(her, "auth/updateKey");
    }

    private static boolean supportsChatGptSignIn(JSONObject her) {
        JSONArray methods = her.optJSONArray("methods");
        return methods != null && methods.length() > 0 && supports(her, "chatgpt/status")
                && supports(her, "chatgpt/login") && supports(her, "chatgpt/complete") && supports(her, "chatgpt/cancel");
    }

    private static boolean supportsChatGptDisconnect(JSONObject her) {
        JSONArray methods = her.optJSONArray("methods");
        return methods != null && methods.length() > 0 && supports(her, "chatgpt/status") && supports(her, "chatgpt/disconnect_exact");
    }

    static List<Model> readModels(JSONObject raw) {
        Map<String, String> providers = new LinkedHashMap<>();
        JSONArray rows = raw.optJSONArray("providers");
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row != null) {
                String id = row.optString("id");
                String translated = object(row, "names").optString(Locale.getDefault().getLanguage());
                providers.put(id, translated.isEmpty() ? row.optString("name", id) : translated);
            }
        }
        Map<String, Model> result = new LinkedHashMap<>();
        rows = raw.optJSONArray("models");
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            String id = row.optString("id");
            if (id.isEmpty()) continue;
            String label = row.optString("name", modelName(id));
            String provider = providers.get(row.optString("provider"));
            if (provider != null && !provider.isEmpty()) label += " · " + provider;
            JSONArray offered = row.optJSONArray("thinking_levels");
            List<String> levels = new ArrayList<>();
            for (int j = 0; offered != null && j < offered.length(); j++) {
                String value = offered.optString(j);
                if (!value.isEmpty() && !value.equals("default") && !levels.contains(value)) levels.add(value);
            }
            if (!levels.isEmpty()) levels.add(0, "default");
            result.putIfAbsent(id, new Model(id, label, row.optBoolean("shown") && row.optBoolean("available"),
                    List.copyOf(levels)));
        }
        return List.copyOf(result.values());
    }

    static Storage readStorage(JSONObject raw) {
        long total = raw.optLong("total", -1);
        if (total < 0) return null;
        List<Part> parts = new ArrayList<>();
        JSONArray rows = raw.optJSONArray("parts");
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row != null && row.optLong("bytes", -1) >= 0) {
                parts.add(new Part(row.optString("kind"), row.optLong("bytes")));
            }
        }
        parts.sort(Comparator.comparingLong(Part::bytes).reversed());
        return new Storage(raw.optString("home"), total, List.copyOf(parts));
    }

    private static JSONObject object(JSONObject parent, String key) {
        JSONObject child = parent.optJSONObject(key);
        return child == null ? new JSONObject() : child;
    }

    private static String modelName(String ref) { return ref.substring(ref.indexOf('/') + 1); }

    record Model(String id, String label, boolean selectable, List<String> levels) {}
    record Storage(String home, long total, List<Part> parts) {}
    record Part(String kind, long bytes) {}
}
