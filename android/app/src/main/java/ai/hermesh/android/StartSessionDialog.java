package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** New coding or Her sessions on a paired execution machine. */
final class StartSessionDialog implements AutoCloseable {
    static final String START = "startSession";
    static final String HER_CHOICES = "new-session";
    private static final String SESSION = "/hermesh.session.v1.SessionService/";
    private static final String LOCAL = "/hermesh.local.v1.LocalService/";
    private static final String SCRATCH = "scratch";
    private static final String IN_PLACE = "WORKSPACE_IN_PLACE";
    private static final String WORKTREE = "WORKSPACE_WORKTREE";

    enum Permission {
        SUPERVISED, AUTO_EDITS, AUTO, FULL_ACCESS;

        String wire() { return "RUNTIME_MODE_" + name(); }

        static Permission read(String value) {
            for (Permission mode : values()) if (mode.wire().equals(value)) return mode;
            return SUPERVISED;
        }

        boolean allowed(JSONObject provider, String ceiling) {
            if (this == SUPERVISED) return true;
            if (provider == null || ordinal() > read(ceiling).ordinal()) return false;
            JSONObject capabilities = provider.optJSONObject("capabilities");
            JSONArray modes = capabilities == null ? null : capabilities.optJSONArray("supportedRuntimeModes");
            for (int i = 0; modes != null && i < modes.length(); i++) {
                if (wire().equals(modes.opt(i))) return true;
            }
            return false;
        }
    }

    interface ErrorListener {
        void show(String operation, String message);
    }

    interface Rpc {
        JSONObject call(String method, JSONObject request, int timeout) throws Exception;
    }

    interface ProjectAdder {
        Runnable open(String owner, String device, JSONObject machine, JSONArray projects,
                      BooleanSupplier current, Consumer<JSONObject> added);
    }

    interface AgentChecker {
        void check(String owner, String device, String machine, BooleanSupplier current, EnvironmentSettings.Result result);
    }

    private final Activity activity;
    private final HermeshUi ui;
    private final ErrorListener errors;
    private final Consumer<JSONObject> completion;
    private final StartProviderCache providerCache;
    private final SessionStartRecovery recovery;
    private final StartSessionDefaults defaults;
    private final SharedPreferences herChoices;
    private final Rpc connection;
    private final CodingAgentLoginGuide agentLoginGuide;
    private final ExecutorService worker = Executors.newFixedThreadPool(2);
    private final Handler main = new Handler(Looper.getMainLooper());
    private CodingDrafts codingDrafts;
    private ProjectAdder projectAdder;
    private AgentChecker agentChecker;
    private JSONObject latestWorld;
    private Form form;
    private Supplier<JSONObject> herWorld;
    private HerSharingConsent herSharing;
    private HerStartForm herForm;
    private String herOwner = "", herDevice = "";
    private volatile Object herSubmission;
    private volatile AlertDialog recoveryDialog;
    private String recoveryOwner = "", recoveryDevice = "";
    private volatile boolean closed;

    StartSessionDialog(Activity activity, ErrorListener errors, Consumer<JSONObject> completion) {
        this(activity, errors, completion, new StartProviderCache(activity), new SessionStartRecovery(activity),
                new StartSessionDefaults(activity), StartSessionDialog::nativeRpc);
    }

    StartSessionDialog(Activity activity, ErrorListener errors, Consumer<JSONObject> completion,
            StartProviderCache providerCache, SessionStartRecovery recovery, StartSessionDefaults defaults, Rpc connection) {
        this.activity = activity;
        this.ui = new HermeshUi(activity);
        this.errors = errors;
        this.completion = completion;
        this.providerCache = providerCache;
        this.recovery = recovery;
        this.defaults = defaults;
        herChoices = activity.getSharedPreferences(HER_CHOICES, Activity.MODE_PRIVATE);
        this.connection = connection;
        agentLoginGuide = new CodingAgentLoginGuide(activity);
    }

    void setCodingDrafts(CodingDrafts drafts) {
        codingDrafts = drafts;
    }

    void setProjectAdder(ProjectAdder adder) {
        projectAdder = adder;
    }

    void setAgentChecker(AgentChecker checker) { agentChecker = checker; }

    void setHerStart(Supplier<JSONObject> world, HerSharingConsent sharing) {
        herWorld = world;
        herSharing = sharing;
    }

    void updateWorld(JSONObject world) {
        latestWorld = world;
        agentLoginGuide.update();
        if (form != null && form.active()) {
            form.renderPermissions();
            if (!form.signedOut.isEmpty()) form.renderAgentLogin();
        }
        if (herForm != null) {
            if (!sameProfile(world, herOwner, herDevice)) dismissHer();
            else {
                List<JSONObject> available = HerStartTargets.machines(world);
                String selected = herForm.selectedMachine();
                if (available.stream().noneMatch(row -> selected.equals(row.optString("machineId")))) dismissHer();
                else herForm.refresh(available);
            }
        }
        if (recoveryDialog != null && !sameProfile(world, recoveryOwner, recoveryDevice)) dismissRecovery();
    }

    void show(JSONObject world) {
        show(world, null, "");
    }

    void showHer(JSONObject world, String machine) {
        if (!machine.isEmpty() && HerStartTargets.machines(world).stream()
                .anyMatch(row -> machine.equals(row.optString("machineId")))) {
            show(world, true, machine);
        } else errors.show(START, t("Her is unavailable on the selected computer.", "所选电脑上的 Her 当前不可用。"));
    }

    private void show(JSONObject world, Boolean preferHer, String preferredMachine) {
        if (closed || form != null || herForm != null || recoveryDialog != null
                || activity.isFinishing() || activity.isDestroyed()) return;
        JSONObject status = world.optJSONObject("status");
        String owner = status == null ? "" : status.optString("ownerId");
        String device = status == null ? "" : status.optString("deviceKeyId");
        if (owner.isEmpty() || device.isEmpty() || status.optBoolean("signedOut") || status.optBoolean("removed")) {
            errors.show(START, t("Connect this device to a workspace before starting a session.",
                    "请先将此设备连接到工作台，再新建会话。"));
            return;
        }
        latestWorld = world;
        List<JSONObject> machines = rows(world, "machines");
        try {
            SessionStartRecovery.Pending pending = recovery.load(owner, device);
            if (pending != null) {
                showRecovery(pending, machines, "");
                return;
            }
        } catch (IOException failure) {
            errors.show(START, error(failure));
            return;
        }
        List<JSONObject> projects = rows(world, "projects");
        Map<String, List<JSONObject>> targets = new HashMap<>();
        machines.removeIf(machine -> {
            List<JSONObject> available = projectsFor(machine, projects);
            if (!reachable(machine)) {
                if (!offlineTarget(machine)) return true;
                available.removeIf(project -> readyProviders(providerCache.load(owner, device,
                        machine.optString("machineId"), project.optString("projectId", SCRATCH)), project).isEmpty());
            }
            if (available.isEmpty()) return true;
            targets.put(machine.optString("machineId"), available);
            return false;
        });
        machines.sort(Comparator.comparing((JSONObject machine) -> !reachable(machine))
                .thenComparing(machine -> label(machine, "machineName", "machineId"), String.CASE_INSENSITIVE_ORDER));
        List<JSONObject> herMachines = herWorld == null ? List.of() : HerStartTargets.machines(world);
        String scope = owner + "|" + device;
        boolean chooseHer = preferHer != null ? preferHer
                : herChoices.getBoolean(scope, false);
        if (!herMachines.isEmpty() && (chooseHer || machines.isEmpty())) {
            showHer(owner, device, herMachines, preferredMachine, !machines.isEmpty());
            return;
        }
        if (machines.isEmpty()) {
            errors.show(START, t("Bring an execution machine online to load its coding agents before starting a session.",
                    "请先让一台执行机器上线并加载它的编码代理，再新建会话。"));
            return;
        }
        Form coding = new Form(machines, targets, owner, device);
        form = coding;
        coding.chooseHer = herMachines.isEmpty() ? null : () -> {
            if (!coding.active() || coding.submitting || coding.attachments.isReading()
                    || !sameProfile(herWorld.get(), owner, device)) return;
            rememberRole(scope, true);
            dismissCoding();
            show(herWorld.get(), true, "");
        };
        coding.open();
    }

    void attachmentPicked(Intent data) {
        if (herForm != null) herForm.attachmentPicked(data);
        else if (form != null) form.attachments.receive(data);
    }

    void dismissAttachmentPreview() {
        if (form != null) form.attachments.dismissPreview();
        if (herForm != null) herForm.dismissAttachmentPreview();
    }

    void dismissAgentLoginGuide() { agentLoginGuide.dismiss(); }

    void dismiss() {
        dismissCoding();
        dismissHer();
        dismissRecovery();
    }

    private void dismissRecovery() {
        AlertDialog previous = recoveryDialog;
        recoveryDialog = null;
        if (previous != null) previous.dismiss();
    }

    private void dismissCoding() {
        Form previous = form;
        form = null;
        if (previous == null) return;
        agentLoginGuide.dismiss();
        previous.cancelled = true;
        if (previous.dialog != null) previous.dialog.dismiss();
    }

    private void dismissHer() {
        HerStartForm previous = herForm;
        herForm = null;
        herSubmission = null;
        if (previous == null) return;
        herSharing.dismiss();
        previous.dismiss();
    }

    private void rememberRole(String scope, boolean her) {
        herChoices.edit().putBoolean(scope, her).apply();
    }

    private static boolean sameProfile(JSONObject world, String owner, String device) {
        JSONObject status = world == null ? null : world.optJSONObject("status");
        return status != null && !owner.isEmpty() && !device.isEmpty() && owner.equals(status.optString("ownerId"))
                && device.equals(status.optString("deviceKeyId")) && !status.optBoolean("signedOut")
                && !status.optBoolean("removed");
    }

    private void showHer(String owner, String device, List<JSONObject> machines, String preferredMachine,
                         boolean canChooseCoding) {
        herOwner = owner;
        herDevice = device;
        String scope = owner + "|" + device;
        String preferred = !preferredMachine.isEmpty() ? preferredMachine
                : herChoices.getString(scope + "|her-machine", "");
        herForm = new HerStartForm(activity, ui, owner, machines, preferred, new HerStartForm.Callbacks() {
            private int modelRead;

            @Override public boolean current(String machine) {
                return herForm != null && herTarget(owner, device, machine) != null;
            }

            @Override public void readModels(String machine, Consumer<JSONObject> callback) {
                HerStartForm opened = herForm;
                JSONObject target = herTarget(owner, device, machine);
                if (target == null) return;
                int read = ++modelRead;
                boolean online = reachable(target);
                worker.execute(() -> {
                    JSONObject reply = null;
                    try {
                        verifyProfile(owner, device);
                        reply = online ? herModels(owner, device, machine) : providerCache.loadHer(owner, device, machine);
                        verifyProfile(owner, device);
                    } catch (Exception | LinkageError failure) {
                        reply = null;
                    }
                    JSONObject result = reply;
                    main.post(() -> {
                        if (herForm != opened || read != modelRead || !current(machine)) return;
                        if (online && result != null) providerCache.saveHer(owner, device, machine, result);
                        callback.accept(result);
                    });
                });
            }

            @Override public void submit(HerStartForm opened, String machine, String model,
                                         String exactDraft, SessionAttachments files) {
                JSONObject target = herTarget(owner, device, machine);
                if (herForm != opened || herSubmission != null || !opened.active(machine, model, exactDraft)
                        || target == null || files.isReading() || !files.isCompatible()) return;
                boolean online = reachable(target);
                List<String> fileIds;
                try (SessionAttachments.Batch batch = files.snapshot()) {
                    if (exactDraft.trim().isEmpty() && batch.isEmpty()) return;
                    fileIds = batch.draftIds();
                }
                BooleanSupplier current = () -> {
                    JSONObject selected = herTarget(owner, device, machine);
                    if (herForm != opened || !opened.active(machine, model, exactDraft)
                            || selected == null || online != reachable(selected) || files.isReading()
                            || !files.isCompatible()) return false;
                    try (SessionAttachments.Batch batch = files.snapshot()) {
                        return fileIds.equals(batch.draftIds());
                    }
                };
                herSharing.request(model, current, () -> {
                    if (current.getAsBoolean()) {
                        startHer(opened, owner, device, machine, model, exactDraft, files.snapshot(), online);
                    }
                });
            }

            @Override public void coding(HerStartForm opened) {
                if (herForm != opened || !sameProfile(herWorld.get(), owner, device)) return;
                rememberRole(scope, false);
                dismissHer();
                show(herWorld.get(), false, "");
            }

            @Override public void dismissed(HerStartForm opened) {
                if (herForm == opened) dismissHer();
            }
        });
        herForm.bindDraft(codingDrafts);
        herForm.bindDefaultModels(machine -> herChoices.getString(scope + "|her-model|" + machine, ""));
        herForm.show(canChooseCoding);
    }

    private JSONObject herTarget(String owner, String device, String id) {
        JSONObject world = herWorld.get();
        return closed || !sameProfile(world, owner, device) ? null
                : find(HerStartTargets.machines(world), "machineId", id);
    }

    private JSONObject herModels(String owner, String device, String machine) throws Exception {
        return scopedRpc("ListProviders", owner, device, fields("machineId", machine, "projectId", SCRATCH), 20_000);
    }

    private void startHer(HerStartForm opened, String owner, String device, String machine, String model,
                          String exactDraft, SessionAttachments.Batch batch, boolean online) {
        Object submission = new Object();
        herSubmission = submission;
        opened.submitting(true, online ? t("Starting a conversation with Her…", "正在创建 Her 对话…")
                : t("Queuing a conversation with Her…", "正在排队创建 Her 对话…"));
        worker.execute(() -> {
            SessionStartRecovery.Pending pending = null;
            try (batch) {
                verifyHerSubmission(submission, owner, device);
                JSONObject models = online ? herModels(owner, device, machine) : providerCache.loadHer(owner, device, machine);
                JSONObject provider = HerStartTargets.provider(models);
                verifyHerSubmission(submission, owner, device);
                if (online) providerCache.saveHer(owner, device, machine, models);
                JSONObject selection = HerStartTargets.selection(provider, model);
                if ((online && provider == null) || selection == null) throw new IllegalStateException(
                        t("The selected Her model is no longer available.", "所选 Her 模型已不可用。"));
                if (batch.hasFiles() && !HerStartTargets.supportsFiles(provider)) throw new IllegalStateException(
                        t("This computer can no longer receive files in a new Her conversation.",
                                "这台电脑已无法在新建 Her 对话时接收文件。"));
                JSONObject request = HerStartTargets.request(machine, selection, exactDraft, locale(),
                        UUID.randomUUID().toString());
                if (request == null) throw new IllegalArgumentException(t("Could not prepare the Her conversation.",
                        "无法准备 Her 对话。"));
                if (!batch.isEmpty()) {
                    JSONArray attachments = batch.upload(machine, body -> {
                        verifyHerSubmission(submission, owner, device);
                        return scopedRpc("UploadBlob", owner, device, body, 60_000);
                    });
                    put(request, "attachments", attachments);
                }
                verifyHerSubmission(submission, owner, device);
                pending = recovery.record(owner, device, request, exactDraft, batch.draftIds());
                verifyHerSubmission(submission, owner, device);
                JSONObject reply = submit(pending);
                verifyHerSubmission(submission, owner, device);
                SessionStartRecovery.Pending accepted = pending;
                boolean cleared = batch.clearSent();
                main.post(() -> {
                    if (herForm != opened || herSubmission != submission
                            || !sameProfile(herWorld.get(), owner, device)) return;
                    rememberAccepted(accepted, null);
                    clearSentPrompt(codingDrafts, owner, HerStartForm.TEXT_DRAFT, exactDraft);
                    dismissHer();
                    clearRecovery(accepted);
                    completion.accept(reply);
                    reportAttachmentCleanup(cleared);
                });
            } catch (Exception | LinkageError failure) {
                SessionStartRecovery.Pending unconfirmed = pending;
                main.post(() -> {
                    if (herForm != opened || herSubmission != submission
                            || !sameProfile(herWorld.get(), owner, device)) return;
                    herSubmission = null;
                    if (unconfirmed == null) opened.submitting(false, error(failure));
                    else {
                        dismissHer();
                        showRecovery(unconfirmed, rows(herWorld.get(), "machines"), error(failure));
                    }
                });
            }
        });
    }

    private void verifyHerSubmission(Object submission, String owner, String device) throws Exception {
        if (herSubmission == submission && !closed) {
            verifyProfile(owner, device);
            if (herSubmission == submission && !closed) return;
        }
        throw new IllegalStateException(t("Session creation was cancelled.", "已取消新建会话。"));
    }

    private void showRecovery(SessionStartRecovery.Pending pending, List<JSONObject> machines, String issue) {
        JSONObject target = machines.stream().filter(m -> pending.machineId().equals(m.optString("machineId")))
                .findFirst().orElse(null);
        String machine = target == null ? pending.machineId() : label(target, "machineName", "machineId");
        boolean her = isHerStart(pending);
        String project = her ? "Her" : SCRATCH.equals(pending.projectId())
                ? t("Temporary workspace", "临时工作区") : pending.projectId();
        Permission originalPermission;
        try {
            originalPermission = Permission.read(pending.request().optString("runtimeMode"));
        } catch (JSONException invalid) {
            errors.show(START, error(invalid));
            return;
        }
        String permission = !her && originalPermission != Permission.SUPERVISED
                ? "\n" + t("Permissions: ", "权限：") + permissionLabel(originalPermission) : "";
        String baseMessage = machine + " · " + project + permission + "\n\n" + t(
                "The previous start did not return a confirmed session. You can retry the exact request, including its original attachments. The original may already be queued or started.",
                "上次未收到会话创建确认。你可以重试原请求（含原附件）。原请求可能已经排队或开始。");
        AlertDialog sheet = new AlertDialog.Builder(activity)
                .setTitle(t("Unconfirmed session start", "会话创建结果待确认"))
                .setMessage(recoveryMessage(baseMessage, issue))
                .setNegativeButton(android.R.string.cancel, null)
                .setNeutralButton(t("Forget retry", "放弃重试"), null)
                .setPositiveButton(t("Retry same start", "重试原请求"), null)
                .create();
        recoveryDialog = sheet;
        recoveryOwner = pending.owner();
        recoveryDevice = pending.device();
        AlertDialog[] confirmation = {null};
        sheet.setOnDismissListener(d -> {
            if (confirmation[0] != null) confirmation[0].dismiss();
            if (recoveryDialog == sheet) recoveryDialog = null;
        });
        sheet.show();
        sheet.setCanceledOnTouchOutside(false);
        boolean online = target != null && reachable(target);
        boolean canRetry = target != null && (online || offlineTarget(target))
                && (!her || herWorld != null && herTarget(pending.owner(), pending.device(), pending.machineId()) != null);
        Button retry = sheet.getButton(AlertDialog.BUTTON_POSITIVE);
        Button forget = sheet.getButton(AlertDialog.BUTTON_NEUTRAL);
        Button cancel = sheet.getButton(AlertDialog.BUTTON_NEGATIVE);
        retry.setEnabled(canRetry);
        if (!canRetry) sheet.setMessage(recoveryMessage(baseMessage, recoveryMessage(issue, t(
                "The original machine is not available for retry in this workspace.",
                "当前工作台无法在原机器上重试。"))));
        forget.setOnClickListener(v -> confirmation[0] = new AlertDialog.Builder(activity)
                .setTitle(t("Forget this retry?", "放弃此次重试？"))
                .setMessage(t("This removes only the saved retry from this phone. It does not cancel a request that already reached the workspace.",
                        "这只会删除本机保存的重试记录，已到达工作台的请求不会被取消。"))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Forget retry", "放弃重试"), (d, which) -> {
                    if (recoveryDialog != sheet) return;
                    if (clearRecovery(pending)) sheet.dismiss();
                }).show());
        retry.setOnClickListener(v -> {
            retry.setEnabled(false);
            forget.setEnabled(false);
            cancel.setEnabled(false);
            sheet.setCancelable(false);
            sheet.setMessage(recoveryMessage(baseMessage, t("Checking the original request…", "正在确认原请求…")));
            worker.execute(() -> {
                try {
                    if (closed || recoveryDialog != sheet) return;
                    verifyProfile(pending.owner(), pending.device());
                    if (her && online && hasFileRefs(pending.request())) {
                        JSONObject provider = HerStartTargets.provider(herModels(
                                pending.owner(), pending.device(), pending.machineId()));
                        if (!HerStartTargets.supportsFiles(provider)) throw new IllegalStateException(
                                t("This computer can no longer receive files in a new Her conversation.",
                                        "这台电脑已无法在新建 Her 对话时接收文件。"));
                    }
                    if (closed || recoveryDialog != sheet) return;
                    JSONObject reply = submit(pending);
                    verifyProfile(pending.owner(), pending.device());
                    boolean clearedAttachments = clearRecoveredAttachments(pending);
                    main.post(() -> {
                        if (closed || recoveryDialog != sheet || !sheet.isShowing()) return;
                        rememberAccepted(pending, null);
                        clearSentPrompt(codingDrafts, pending.owner(), her ? HerStartForm.TEXT_DRAFT : "",
                                pending.draftText());
                        sheet.dismiss();
                        clearRecovery(pending);
                        completion.accept(reply);
                        reportAttachmentCleanup(clearedAttachments);
                    });
                } catch (Exception | LinkageError failure) {
                    main.post(() -> {
                        if (closed || recoveryDialog != sheet || !sheet.isShowing()) return;
                        sheet.setMessage(recoveryMessage(baseMessage, error(failure)));
                        sheet.setCancelable(true);
                        retry.setEnabled(true);
                        forget.setEnabled(true);
                        cancel.setEnabled(true);
                    });
                }
            });
        });
    }

    private static String recoveryMessage(String first, String second) {
        return first.isEmpty() ? second : second.isEmpty() ? first : first + "\n\n" + second;
    }

    private boolean clearRecovery(SessionStartRecovery.Pending pending) {
        try {
            recovery.clear(pending.owner(), pending.device(), pending.commandId());
            return true;
        } catch (IOException failure) {
            errors.show(START, t("Could not remove the saved retry from this phone.", "无法删除本机保存的重试记录。"));
            return false;
        }
    }

    private boolean clearRecoveredAttachments(SessionStartRecovery.Pending pending) {
        List<String> sentIds = pending.attachmentDraftIds();
        if (sentIds.isEmpty()) return true;
        CodingDrafts.AttachmentDraft target = CodingDrafts.AttachmentDraft.open(activity.getNoBackupFilesDir(),
                pending.owner(), isHerStart(pending) ? HerStartForm.attachmentKey(pending.machineId())
                        : draftKey(pending.machineId(), pending.projectId()));
        List<SessionAttachments.Entry> sent = target.read();
        sent.removeIf(entry -> !sentIds.contains(entry.file.getName()));
        return target.remove(sent);
    }

    private static void clearSentPrompt(CodingDrafts drafts, String owner, String exactDraftText) {
        clearSentPrompt(drafts, owner, "", exactDraftText);
    }

    private static void clearSentPrompt(CodingDrafts drafts, String owner, String key, String exactDraftText) {
        if (drafts != null && exactDraftText != null) {
            drafts.clearSent(owner, key, exactDraftText);
            drafts.flush();
        }
    }

    private void reportAttachmentCleanup(boolean cleared) {
        if (!cleared) errors.show(START, t("The workspace accepted the session, but its sent attachments could not be removed from the draft.",
                "工作台已接受会话，但无法从草稿中移除已发送的附件。"));
    }

    private JSONObject submit(SessionStartRecovery.Pending pending) throws Exception {
        JSONObject reply = scopedRpc("StartSession", pending.owner(), pending.device(), pending.request(), 60_000);
        JSONObject session = reply.optJSONObject("session");
        boolean valid = isHerStart(pending) ? HerStartTargets.receipt(reply, pending.machineId())
                : validReceipt(reply, pending.machineId(), pending.projectId()) && !HerStartTargets.her(session);
        if (!valid) {
            throw new JSONException(t("The machine did not return a session for the original target.",
                    "机器没有返回属于原目标的会话。"));
        }
        return reply;
    }

    private static boolean isHerStart(SessionStartRecovery.Pending pending) {
        try {
            JSONObject selection = pending.request().optJSONObject("modelSelection");
            return selection != null && "her".equals(selection.optString("instanceId"));
        } catch (JSONException invalid) {
            return false;
        }
    }

    private static boolean hasFileRefs(JSONObject request) {
        return rows(request, "attachments").stream().anyMatch(ref -> !ref.optString("mimeType").startsWith("image/"));
    }

    private void rememberAccepted(SessionStartRecovery.Pending pending, JSONObject acceptedModel) {
        JSONObject selection;
        try {
            selection = pending.request().optJSONObject("modelSelection");
        } catch (JSONException invalid) {
            return;
        }
        if (selection == null) return;
        String provider = selection.optString("instanceId");
        String model = selection.optString("model");
        if ("her".equals(provider)) {
            String scope = pending.owner() + "|" + pending.device();
            herChoices.edit()
                    .putString(scope + "|her-machine", pending.machineId())
                    .putString(scope + "|her-model|" + pending.machineId(), model).apply();
            return;
        }
        if (!model.isEmpty() && acceptedModel == null) {
            JSONObject cached = providerCache.load(pending.owner(), pending.device(), pending.machineId(), pending.projectId());
            if (cached != null) {
                for (JSONObject entry : rows(cached, "providers")) {
                    if (provider.equals(entry.optString("instanceId"))) {
                        acceptedModel = modelEntry(rows(entry, "models"), model);
                        break;
                    }
                }
            }
        }
        Reasoning reasoning = model.isEmpty() ? null : reasoning(acceptedModel, "");
        JSONObject options = selection.optJSONObject("options");
        JSONObject value = reasoning == null || options == null ? null : options.optJSONObject(reasoning.id());
        String effort = value == null ? "" : value.optString("stringValue");
        boolean acceptedEffort = reasoning != null && reasoning.has(effort);
        defaults.remember(pending.owner(), pending.device(), new StartSessionDefaults.Choice(
                pending.machineId(), pending.projectId(), provider, model,
                acceptedEffort ? reasoning.id() : "", acceptedEffort ? effort : ""));
        defaults.clearPendingCheckout(pending.owner(), pending.device(), pending.machineId(), pending.projectId());
    }

    private void verifyProfile(String owner, String device) throws Exception {
        JSONObject status = rpc(LOCAL, "GetStatus", new JSONObject(), 10_000);
        if (owner.isEmpty() || device.isEmpty() || !owner.equals(status.optString("ownerId"))
                || !device.equals(status.optString("deviceKeyId"))
                || status.optBoolean("signedOut") || status.optBoolean("removed")) {
            throw new IllegalStateException(t("The workspace changed. Reopen the form to continue.",
                    "工作台已更改，请重新打开表单后继续。"));
        }
    }

    private record AgentChoice(String id, String model, String option, String effort) {}

    private String permissionLabel(Permission mode) {
        return switch (mode) {
            case SUPERVISED -> t("Ask before acting", "操作前先询问");
            case AUTO_EDITS -> t("Allow edits inside the workspace", "允许在工作区内编辑");
            case AUTO -> t("Smart Auto", "智能自动");
            case FULL_ACCESS -> t("Full Access", "完全访问");
        };
    }

    private String permissionHint(Permission mode) {
        return switch (mode) {
            case SUPERVISED -> t("Asks before file changes, commands, and outside tools.",
                    "更改文件、运行命令或调用外部工具前先询问。");
            case AUTO_EDITS -> t("Asks before running commands or editing sensitive files.",
                    "运行命令或编辑敏感文件前先询问。");
            case AUTO -> t("Can edit files and run routine builds and tests; asks before risky actions.",
                    "可编辑文件并运行常规构建和测试；执行有风险的操作前先询问。");
            case FULL_ACCESS -> t("Can change files and run commands without asking, within the computer’s limits.",
                    "在电脑允许的范围内，可以直接改动文件和运行命令，无需逐次询问。");
        };
    }
    private record AgentOption(JSONObject ready, CodingAgentLoginTargets.Target signIn) {}

    private final class Form {
        private final List<JSONObject> machines;
        private final Map<String, List<JSONObject>> targets;
        private final String owner;
        private final String device;
        private final List<StartSessionDefaults.Choice> priorChoices;
        private final CodingDrafts drafts = codingDrafts;
        private final LinearLayout content = ui.column();
        private final TextView message = ui.text("", 13, HermeshUi.MUTED, false);
        private final TextView targetNotice = ui.text("", 13, HermeshUi.MUTED, false);
        private final EditText prompt = ui.input(t("Describe the task for your agent…",
                "描述要交给代理的任务…"), true);
        private final LinearLayout attachmentRows = ui.column();
        private final SessionAttachments attachments = new SessionAttachments(activity, this::render, value -> {
            message.setText(value);
            render();
        });
        private final TextView attach = ui.action(t("Attach files…", "添加附件…"), false,
                () -> attachments.pick(SessionAttachments.START_REQUEST));
        private final TextView chooseMachine = control(t("Machine", "机器"), this::pickMachine);
        private final TextView chooseProject = control(t("Project", "项目"), this::pickProject);
        private final TextView chooseProvider = control(t("Agent", "代理"), this::pickProvider);
        private final TextView chooseModel = control(t("Model", "模型"), this::pickModel);
        private final LinearLayout reasoningGroup = group();
        private final TextView chooseEffort = control(reasoningGroup, t("Reasoning effort", "推理强度"), this::pickEffort);
        private final TextView chooseWorkspace = control(t("Workspace", "工作区"), this::pickWorkspace);
        private final LinearLayout branchGroup = group();
        private final TextView branchTitle = ui.text("", 13, HermeshUi.MUTED, true);
        private final TextView chooseBranch = ui.action("", false, this::pickBranch);
        private final TextView branchNote = ui.text("", 13, HermeshUi.MUTED, false);
        private final LinearLayout remoteGroup = group();
        private final TextView chooseRemote = control(remoteGroup, t("Start from remote", "从远程分支开始"), this::pickRemote);
        private final LinearLayout branchStatusGroup = group();
        private final TextView branchStatus = ui.action("", false, this::loadBranches);
        private final TextView chooseMode = control(t("Mode", "模式"), this::pickMode);
        private final TextView chooseRuntime = control(t("Permissions", "权限"), this::pickRuntime);
        private final TextView retryCatalog = ui.action(t("Reload agents", "重新加载代理"), false,
                () -> loadCatalog(true));
        private final TextView signInAgent = ui.action("", false, this::openFirstAgentLogin);
        private AlertDialog dialog;
        private AlertDialog picker;
        private Runnable chooseHer;
        private View herRole;
        private Runnable closeProjectAdder;
        private Object projectAdd;
        private Button start;
        private JSONObject machine;
        private JSONObject project;
        private JSONObject provider;
        private List<JSONObject> catalog = List.of();
        private List<CodingAgentLoginTargets.Target> signedOut = List.of();
        private String model = "", effort = "", workspace = "", base = "", branch = "", fetchBase = "";
        private String ceiling = "";
        private Permission permission = Permission.SUPERVISED;
        private String projectAttachmentIssue = "", workspaceNotice = "";
        private Branches branches;
        private boolean loadingBranches, branchesFailed, plan, loading, submitting, cachedCatalog;
        private boolean targetFallback, reloadPermissions;
        private volatile boolean cancelled;
        private int catalogVersion, branchVersion;

        Form(List<JSONObject> machines, Map<String, List<JSONObject>> targets, String owner, String device) {
            this.machines = machines;
            this.targets = targets;
            this.owner = owner;
            this.device = device;
            priorChoices = defaults.load(owner, device);
            String previousMachine = priorChoices.isEmpty() ? "" : priorChoices.get(0).machine();
            machine = find(machines, "machineId", previousMachine);
            boolean missingMachine = machine == null && !previousMachine.isEmpty();
            if (machine == null) machine = machines.get(0);
            project = preferredProject(missingMachine);
            restoreWorkspace();
        }

        void open() {
            ui.pad(content, 24, 4, 24, 16);
            if (chooseHer != null) {
                View roles = new NewSessionRolePicker(ui, false, true, null, chooseHer).view();
                herRole = roles.findViewWithTag("presence-her");
                content.addView(roles, 0, new LinearLayout.LayoutParams(HermeshUi.MATCH, HermeshUi.WRAP));
            }
            ui.space(branchGroup, 8);
            ui.add(branchGroup, branchTitle, HermeshUi.MATCH, HermeshUi.WRAP);
            ui.add(branchGroup, chooseBranch, HermeshUi.MATCH, HermeshUi.WRAP);
            ui.add(branchGroup, branchNote, HermeshUi.MATCH, HermeshUi.WRAP);
            ui.add(branchStatusGroup, branchStatus, HermeshUi.MATCH, HermeshUi.WRAP);
            ui.add(content, message, HermeshUi.MATCH, HermeshUi.WRAP);
            ui.add(content, targetNotice, HermeshUi.MATCH, HermeshUi.WRAP);
            ui.add(content, signInAgent, HermeshUi.MATCH, HermeshUi.WRAP);
            ui.add(content, retryCatalog, HermeshUi.MATCH, HermeshUi.WRAP);
            ui.space(content, 8);
            content.setFocusableInTouchMode(true);
            prompt.setMinLines(3);
            bindTargetDraft();
            if (drafts != null && !owner.isEmpty()) {
                prompt.setText(drafts.get(owner, ""));
                prompt.addTextChangedListener(new TextWatcher() {
                    @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                    @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                    @Override public void afterTextChanged(Editable text) { drafts.put(owner, "", text.toString()); }
                });
            }
            ui.add(content, prompt, HermeshUi.MATCH, HermeshUi.WRAP);
            ui.add(content, attachmentRows, HermeshUi.MATCH, HermeshUi.WRAP);
            ui.add(content, attach, HermeshUi.MATCH, HermeshUi.WRAP);
            dialog = new AlertDialog.Builder(activity)
                    .setTitle(chooseHer == null ? t("New coding session", "新建编码会话") : t("New Session", "新建会话"))
                    .setView(ui.scroll(content))
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(t("Start", "开始"), null)
                    .create();
            dialog.setOnDismissListener(d -> {
                cancelled = true;
                agentLoginGuide.dismiss();
                attachments.close();
                if (picker != null) picker.dismiss();
                projectAdd = null;
                if (closeProjectAdder != null) closeProjectAdder.run();
                if (form == this) form = null;
            });
            dialog.show();
            content.requestFocus();
            start = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            start.setOnClickListener(v -> begin());
            loadCatalog(false);
            loadBranches();
        }

        private LinearLayout group() {
            LinearLayout group = ui.column();
            ui.add(content, group, HermeshUi.MATCH, HermeshUi.WRAP);
            return group;
        }

        private TextView control(String title, Runnable open) {
            return control(content, title, open);
        }

        private TextView control(LinearLayout container, String title, Runnable open) {
            TextView label = ui.text(title, 13, HermeshUi.MUTED, true);
            ui.space(container, 8);
            ui.add(container, label, HermeshUi.MATCH, HermeshUi.WRAP);
            TextView action = ui.action("", false, open);
            ui.add(container, action, HermeshUi.MATCH, HermeshUi.WRAP);
            return action;
        }

        private void pickMachine() {
            pick(t("Execution machine", "执行机器"), machines, machine,
                    StartSessionDialog.this::machineLabel, m -> {
                        if (m != machine) {
                            machine = m;
                            selectProject(preferredProject(false));
                        }
                    });
        }

        private List<JSONObject> projectsForMachine() {
            return targets.get(machine.optString("machineId"));
        }

        private JSONObject preferredProject(boolean missingMachine) {
            List<JSONObject> projects = projectsForMachine();
            String machineId = machine.optString("machineId");
            StartSessionDefaults.Choice recent = priorChoices.stream()
                    .filter(choice -> machineId.equals(choice.machine())).findFirst().orElse(null);
            JSONObject project = missingMachine || recent == null ? null
                    : find(projects, "projectId", SCRATCH.equals(recent.project()) ? "" : recent.project());
            targetFallback = missingMachine || (recent != null && project == null);
            if (project != null) return project;
            JSONObject scratch = targetFallback ? find(projects, "projectId", "") : null;
            return scratch != null ? scratch : projects.get(0);
        }

        private void pickProject() {
            List<JSONObject> choices = projectsForMachine();
            JSONObject selected = project.optString("projectId").isEmpty() ? choices.get(choices.size() - 1) : project;
            pick(t("Project", "项目"), choices, selected, this::projectLabel, next -> {
                if (!next.optString("projectId").equals(project.optString("projectId"))) {
                    targetFallback = false;
                    selectProject(next);
                }
            }, canAddProject() ? this::addProject : null);
        }

        private boolean canAddProject() {
            return projectAdder != null && reachable(machine);
        }

        private void addProject() {
            if (!active() || submitting || attachments.isReading() || !canAddProject()) return;
            JSONObject source = machine;
            JSONObject originalProject = project;
            String machineId = source.optString("machineId");
            List<JSONObject> choices = projectsForMachine();
            JSONArray existing = new JSONArray();
            for (JSONObject choice : choices) {
                if (!choice.optString("projectId").isEmpty()) existing.put(choice);
            }
            Object attempt = new Object();
            projectAdd = attempt;
            BooleanSupplier current = () -> active() && source == machine && project == originalProject
                    && !submitting && projectAdd == attempt;
            if (closeProjectAdder != null) closeProjectAdder.run();
            closeProjectAdder = projectAdder.open(owner, device, source, existing, current, added -> {
                if (!current.getAsBoolean() || added == null || !machineId.equals(added.optString("machineId"))) return;
                String id = added.optString("projectId");
                if (id.isEmpty() || SCRATCH.equals(id) || find(choices, "projectId", id) != null) return;
                projectAdd = null;
                closeProjectAdder = null;
                choices.add(choices.size() - 1, added);
                String destination = draftKey(machineId, id);
                boolean hadAttachments = attachments.hasItems();
                CodingDrafts.Replacement move = hadAttachments
                        ? attachments.followReplacement(owner, draftKey(machineId, originalProject.optString("projectId")), destination)
                        : attachments.hasDraft(owner, destination) ? CodingDrafts.Replacement.CONFLICT : CodingDrafts.Replacement.UNCHANGED;
                if (move != (hadAttachments ? CodingDrafts.Replacement.MOVED : CodingDrafts.Replacement.UNCHANGED)) {
                    projectAttachmentIssue = t("Project added. Your draft stayed here because its attachments could not be moved.",
                            "项目已添加。附件未能移动，草稿仍保留在这里。");
                    render();
                    return;
                }
                targetFallback = false;
                Reasoning reasoning = currentReasoning();
                AgentChoice agent = provider == null ? null : new AgentChoice(provider.optString("instanceId"),
                        model, reasoning == null ? "" : reasoning.id(), effort);
                selectProject(added, agent);
            });
        }

        private String projectLabel(JSONObject p) {
            String id = p.optString("projectId");
            return id.isEmpty() ? t("Temporary workspace", "临时工作区") : id;
        }

        private void selectProject(JSONObject p) {
            selectProject(p, null);
        }

        private void selectProject(JSONObject p, AgentChoice priorAgent) {
            project = p;
            projectAttachmentIssue = "";
            bindTargetDraft();
            restoreWorkspace();
            loadCatalog(false, priorAgent);
            loadBranches();
        }

        private StartSessionDefaults.WorkspaceTarget workspaceTarget() {
            String id = project.optString("projectId"), path = project.optString("path");
            if (id.isEmpty() || path.isEmpty() || !project.optBoolean("repo")) return null;
            return new StartSessionDefaults.WorkspaceTarget(owner, device, machine.optString("machineId"), id, path);
        }

        private void restoreWorkspace() {
            StartSessionDefaults.WorkspaceTarget target = workspaceTarget();
            StartSessionDefaults.WorkspaceChoice choice = defaults.workspace(target);
            workspace = choice.mode();
            base = choice.base();
            fetchBase = choice.fetchBase();
            branch = defaults.pendingCheckout(target);
            workspaceNotice = "";
        }

        private void rememberWorkspace() {
            if (sameProfile(latestWorld, owner, device)) {
                defaults.rememberWorkspace(workspaceTarget(), new StartSessionDefaults.WorkspaceChoice(workspace, base, fetchBase));
            }
        }

        private void bindTargetDraft() {
            attachments.bindDraft(owner, draftKey(machine.optString("machineId"), project.optString("projectId")));
        }

        private void pickProvider() {
            if (!active() || loading || submitting || attachments.isReading()) return;
            int version = catalogVersion;
            List<AgentOption> choices = new ArrayList<>();
            for (JSONObject ready : catalog) choices.add(new AgentOption(ready, null));
            for (CodingAgentLoginTargets.Target pending : availableLoginTargets()) choices.add(new AgentOption(null, pending));
            pickSearch(t("Coding agent", "编码代理"), SessionPickerSearch.Kind.MODEL,
                    SessionPickerSearch.rows(choices,
                            choice -> choice.signIn() == null ? label(choice.ready(), "displayName", "instanceId")
                                    : loginLabel(choice.signIn()),
                            choice -> choice.signIn() == null ? SessionPickerSearch.agentKeys(choice.ready())
                                    : List.of(choice.signIn().instanceId(), choice.signIn().driverId())),
                    new AgentOption(provider, null), choice -> {
                        if (version != catalogVersion) return;
                        if (choice.signIn() != null) {
                            openAgentLogin(choice.signIn());
                            return;
                        }
                        if (!catalog.contains(choice.ready())) return;
                        if (provider != choice.ready()) {
                            provider = choice.ready();
                            model = effort = "";
                            permission = Permission.SUPERVISED;
                        }
                        render();
                    });
        }

        private JSONObject liveLoginMachine() {
            return agentChecker == null ? null : liveStartMachine();
        }

        private JSONObject liveStartMachine() {
            if (!sameProfile(latestWorld, owner, device)) return null;
            List<JSONObject> matches = rows(latestWorld, "machines").stream().filter(m ->
                    machine.optString("machineId").equals(m.optString("machineId"))).collect(Collectors.toList());
            JSONObject live = matches.size() == 1 ? matches.get(0) : null;
            if (live == null || !reachable(live)
                    || !live.optBoolean("local") && !latestWorld.optJSONObject("status").optBoolean("relayConnected")) return null;
            return live;
        }

        private JSONObject liveLoginProject() {
            String machineId = machine.optString("machineId");
            String projectId = project.optString("projectId");
            if (projectId.isEmpty()) return project;
            List<JSONObject> matches = rows(latestWorld, "projects").stream().filter(p ->
                    projectId.equals(p.optString("projectId")) && machineId.equals(p.optString("machineId")))
                    .collect(Collectors.toList());
            return matches.size() == 1 ? matches.get(0) : null;
        }

        private List<CodingAgentLoginTargets.Target> availableLoginTargets() {
            if (signedOut.isEmpty() || liveLoginMachine() == null) return List.of();
            JSONObject liveProject = liveLoginProject();
            return signedOut.stream().filter(target -> target.allowedOn(liveProject)).collect(Collectors.toList());
        }

        private String loginLabel(CodingAgentLoginTargets.Target target) {
            return t("Sign in to " + target.displayName(), "登录 " + target.displayName());
        }

        private void openFirstAgentLogin() {
            List<CodingAgentLoginTargets.Target> choices = availableLoginTargets();
            if (!choices.isEmpty()) openAgentLogin(choices.get(0));
        }

        private void openAgentLogin(CodingAgentLoginTargets.Target target) {
            int version = catalogVersion;
            JSONObject live = liveLoginMachine();
            BooleanSupplier current = () -> active() && !loading && !submitting && !attachments.isReading()
                    && catalogVersion == version && availableLoginTargets().contains(target);
            if (live == null || !current.getAsBoolean()) return;
            agentLoginGuide.show(label(live, "machineName", "machineId"), target.displayName(), target.driverId(),
                    current, (lease, result) -> agentChecker.check(owner, device, target.machineId(), lease, (receipt, error) -> {
                        if (!lease.getAsBoolean() || !current.getAsBoolean()) return;
                        if (error != null || receipt == null || receipt.length() != 0) {
                            result.accept(CodingAgentLoginGuide.Result.UNAVAILABLE);
                            return;
                        }
                        refreshAgentLogin(target, current, lease, result);
                    }));
        }

        private void refreshAgentLogin(CodingAgentLoginTargets.Target target, BooleanSupplier current,
                                       BooleanSupplier lease, Consumer<CodingAgentLoginGuide.Result> result) {
            String machineId = target.machineId(), projectId = target.projectId();
            JSONObject request = fields("machineId", machineId, "projectId", projectId, "refresh", true);
            worker.execute(() -> {
                JSONObject verified;
                try {
                    if (!lease.getAsBoolean()) return;
                    verifyOwner();
                    if (!lease.getAsBoolean()) return;
                    verified = scopedRpc("ListProviders", owner, device, request, 35_000);
                    verifyOwner();
                } catch (Exception | LinkageError failure) {
                    verified = null;
                }
                JSONObject reply = verified;
                main.post(() -> {
                    if (!lease.getAsBoolean() || !current.getAsBoolean()) return;
                    JSONObject selectedProject = liveLoginProject();
                    CodingAgentLoginTargets.State state = CodingAgentLoginTargets.current(
                            reply, liveLoginMachine(), selectedProject, target);
                    switch (state) {
                        case READY -> {
                            providerCache.save(owner, device, machineId, projectId, reply);
                            result.accept(CodingAgentLoginGuide.Result.READY);
                            model = effort = "";
                            permission = Permission.SUPERVISED;
                            applyCatalog(++catalogVersion, selectedProject, reply, false, "",
                                    new AgentChoice(target.instanceId(), "", "", ""));
                        }
                        case SIGNED_OUT -> result.accept(CodingAgentLoginGuide.Result.SIGNED_OUT);
                        case UNAVAILABLE -> result.accept(CodingAgentLoginGuide.Result.UNAVAILABLE);
                    }
                });
            });
        }

        private void pickModel() {
            if (!active() || loading || submitting || attachments.isReading()) return;
            int version = catalogVersion;
            SessionModelPicker.Choice current = provider == null ? null
                    : new SessionModelPicker.Choice(provider.optString("instanceId"), model);
            picker = SessionModelPicker.show(activity, ui, catalog, current, agent -> modelLabel(agent, ""), choice -> {
                if (!active() || loading || submitting || attachments.isReading() || version != catalogVersion) return;
                JSONObject target = find(catalog, "instanceId", choice.agent());
                String value = choice.slug();
                if (target == null || StartSessionDialog.modelEntry(SessionModelPicker.models(target), value) == null
                        || (provider == target && model.equals(value) && !value.isEmpty())) return;
                Reasoning previous = currentReasoning();
                if (provider != target) permission = Permission.SUPERVISED;
                provider = target;
                model = value;
                Reasoning next = reasoning(modelEntry(), "");
                effort = value.isEmpty() || previous == null || next == null || !next.has(previous.value())
                        ? "" : previous.value();
                render();
            });
        }

        private List<JSONObject> models() {
            return SessionModelPicker.models(provider);
        }

        private String modelLabel(String slug) {
            return modelLabel(provider, slug);
        }

        private String modelLabel(JSONObject agent, String slug) {
            String resolved = slug.isEmpty() ? agentDefault(machine, agent, "model") : slug;
            JSONObject entry = StartSessionDialog.modelEntry(SessionModelPicker.models(agent), resolved);
            String name = entry == null ? resolved : label(entry, "name", "slug");
            if (slug.isEmpty()) {
                return t("Agent default", "代理默认模型") + (name.isEmpty() ? "" : " · " + name);
            }
            return name;
        }

        private String defaultSetting(String field) {
            return agentDefault(machine, provider, field);
        }

        private JSONObject modelEntry() {
            return StartSessionDialog.modelEntry(models(), model.isEmpty() ? defaultSetting("model") : model);
        }

        private Reasoning currentReasoning() {
            String preferred = effort.isEmpty() && model.isEmpty() ? defaultSetting("effort") : effort;
            return reasoning(modelEntry(), preferred);
        }

        private void pickEffort() {
            Reasoning option = currentReasoning();
            if (option == null) return;
            List<String> choices = new ArrayList<>();
            boolean agentDefault = model.isEmpty();
            if (agentDefault) choices.add("");
            for (JSONObject choice : option.choices()) choices.add(choice.optString("id"));
            pick(t("Reasoning effort", "推理强度"), choices, agentDefault ? effort : option.value(),
                    choice -> choice.isEmpty() ? t("Agent default", "代理默认设置") : option.label(choice), selected -> {
                        effort = selected;
                        render();
                    });
        }

        private void pickWorkspace() {
            pick(t("Workspace", "工作区"), List.of("", WORKTREE, IN_PLACE),
                    workspace, this::workspaceLabel, value -> {
                        workspace = value;
                        workspaceNotice = "";
                        reconcileBranches();
                        rememberWorkspace();
                        render();
                    });
        }

        private String workspaceLabel(String mode) {
            if (WORKTREE.equals(mode)) return t("Separate Git worktree", "独立 Git 工作树");
            if (IN_PLACE.equals(mode)) return t("Use project folder directly", "直接在项目目录工作");
            if (project.optString("projectId").isEmpty()) return t("Temporary workspace", "临时工作区");
            if (!project.optBoolean("repo")) return t("Project folder", "项目目录");
            return t("Project default", "项目默认设置");
        }

        private boolean worktree() {
            return WORKTREE.equals(workspaceMode(project, workspace));
        }

        private String worktreeBase() {
            return branches != null && branches.canUseBase(base, base.equals(fetchBase)) ? base : defaultBase(project, branches);
        }

        private boolean canFetch() {
            return branches != null && branches.choices(true).contains(worktreeBase());
        }

        private boolean fetchFromRemote() {
            return canFetch() && fetchBase.equals(worktreeBase()) && (base.isEmpty() || base.equals(fetchBase));
        }

        private void pickBranch() {
            Branches source = branches;
            if (source == null) return;
            boolean tree = worktree();
            String resolved = tree ? defaultBase(project, source) : source.current();
            pickSearch(tree ? t("Start branch", "起始分支") : t("Branch", "分支"), SessionPickerSearch.Kind.BRANCH,
                    branchSearchRows(ui, source, tree, resolved), tree ? base : branch, value -> {
                        if (source != branches || tree != worktree()
                                || !value.isEmpty() && !(tree ? source.choices(true).contains(value)
                                : source.canCheckout(value))) return;
                        workspaceNotice = "";
                        if (tree) {
                            base = value;
                            if (!fetchBase.equals(worktreeBase())) fetchBase = "";
                            rememberWorkspace();
                        } else {
                            branch = value;
                            defaults.setPendingCheckout(workspaceTarget(), branch);
                        }
                        render();
                    });
        }

        private String remoteLabel(boolean fetch) {
            return fetch ? t("Fetch the latest commits from origin", "先从 origin 获取最新提交")
                    : t("Use the branch on this machine", "使用此机器上的分支");
        }

        private void pickRemote() {
            if (!worktree() || !canFetch()) return;
            Branches source = branches;
            pick(t("Start from remote", "从远程分支开始"), List.of(false, true), fetchFromRemote(),
                    this::remoteLabel, value -> {
                        if (source != branches || !worktree() || !canFetch()) return;
                        workspaceNotice = "";
                        fetchBase = value ? worktreeBase() : "";
                        rememberWorkspace();
                        render();
                    });
        }

        private void reconcileBranches() {
            if (branches == null) return;
            boolean missingBase = !base.isEmpty() && !branches.canUseBase(base, base.equals(fetchBase));
            boolean changedOrigin = !missingBase && !fetchBase.isEmpty() && !worktreeBase().isEmpty()
                    && !fetchBase.equals(worktreeBase());
            if (worktree() && missingBase) {
                workspaceNotice = t("The saved base is no longer available. Using the project default.",
                        "已保存的基点不可用，改用项目默认基点。");
            } else if (worktree() && changedOrigin) {
                workspaceNotice = t("The base changed. Fetching from origin is off for the new branch.",
                        "基点已更改，新分支不会自动从 origin 获取。");
            }
            if (missingBase && branches.complete()) {
                base = fetchBase = "";
                rememberWorkspace();
            } else if (changedOrigin) {
                fetchBase = "";
                rememberWorkspace();
            }
            if (!branch.isEmpty() && !branches.canCheckout(branch)) {
                if (!worktree()) workspaceNotice = t("The saved branch is no longer available. Keeping the current checkout.",
                        "已保存的分支不可用，将保留当前签出的分支。");
                if (branches.complete() || branches.inWorktrees().contains(branch)) {
                    branch = "";
                    defaults.setPendingCheckout(workspaceTarget(), "");
                }
            }
        }

        private void loadBranches() {
            int version = ++branchVersion;
            branches = null;
            branchesFailed = false;
            JSONObject target = project;
            String path = target.optString("path");
            loadingBranches = (reachable(machine) || provider != null) && !cachedCatalog
                    && target.optBoolean("repo") && !path.isEmpty();
            render();
            if (!loadingBranches) return;
            JSONObject request = fields("machineId", machine.optString("machineId"), "path", path);
            worker.execute(() -> {
                Branches found;
                try {
                    verifyOwner();
                    found = Branches.read(rpc(LOCAL, "ListMachineFolders", request, 15_000));
                    verifyOwner();
                } catch (Exception | LinkageError failure) {
                    found = null;
                }
                Branches reply = found;
                main.post(() -> {
                    if (!active() || version != branchVersion || !sameProfile(latestWorld, owner, device)) return;
                    branches = reply;
                    branchesFailed = reply == null;
                    loadingBranches = false;
                    reconcileBranches();
                    render();
                });
            });
        }

        private void pickMode() {
            pick(t("Interaction mode", "交互模式"), List.of(false, true), plan,
                    this::modeLabel, value -> {
                        plan = value;
                        render();
                    });
        }

        private String modeLabel(boolean plan) {
            return plan ? t("Plan", "计划") : t("Code", "编码");
        }

        private void pickRuntime() {
            JSONObject agent = provider;
            int version = catalogVersion;
            LinearLayout options = ui.column();
            ui.pad(options, 24, 8, 24, 12);
            picker = new AlertDialog.Builder(activity).setTitle(t("Permission mode", "权限模式"))
                    .setView(ui.scroll(options)).setNegativeButton(android.R.string.cancel, null).create();
            AlertDialog sheet = picker;
            for (Permission mode : Permission.values()) {
                boolean available = permissionAllowed(mode);
                TextView row = ui.action(permissionLabel(mode), permission == mode, () -> {
                    sheet.dismiss();
                    if (!currentPermissionSelection(agent, version, mode) || permission == mode) return;
                    if (mode != Permission.FULL_ACCESS) {
                        permission = mode;
                        renderPermissions();
                        return;
                    }
                    picker = new AlertDialog.Builder(activity).setTitle(permissionLabel(mode))
                            .setMessage(permissionHint(mode) + "\n\n" + t("Use this permission for the new session?",
                                    "为这次新建会话使用这项权限？"))
                            .setNegativeButton(android.R.string.cancel, null)
                            .setPositiveButton(t("Use Full Access", "使用完全访问"), (d, which) -> {
                                if (!currentPermissionSelection(agent, version, mode)) return;
                                permission = mode;
                                renderPermissions();
                            }).show();
                });
                row.setEnabled(available);
                if (!available) row.setAlpha(0.5f);
                ui.add(options, row, HermeshUi.MATCH, HermeshUi.WRAP);
                ui.add(options, ui.text(available ? permissionHint(mode) : t(
                        "The current computer or agent does not allow this mode.", "当前电脑或代理不允许使用此模式。"),
                        13, HermeshUi.MUTED, false), HermeshUi.MATCH, HermeshUi.WRAP);
                ui.space(options, 8);
            }
            sheet.show();
        }

        private boolean currentPermissionSelection(JSONObject agent, int version, Permission mode) {
            return active() && !submitting && !attachments.isReading() && agent == provider
                    && version == catalogVersion && permissionAllowed(mode);
        }

        private boolean permissionAllowed(Permission mode) {
            return mode == Permission.SUPERVISED || !cachedCatalog && liveStartMachine() != null
                    && liveLoginProject() != null && mode.allowed(provider, ceiling);
        }

        private void renderPermissions() {
            if (!permissionAllowed(permission)) permission = Permission.SUPERVISED;
            option(chooseRuntime, permissionLabel(permission), provider != null);
        }

        private void loadCatalog(boolean refresh) {
            loadCatalog(refresh, null);
        }

        private void loadCatalog(boolean refresh, AgentChoice priorAgent) {
            int version = ++catalogVersion;
            agentLoginGuide.dismiss();
            loading = true;
            catalog = List.of();
            signedOut = List.of();
            provider = null;
            cachedCatalog = false;
            model = effort = "";
            permission = Permission.SUPERVISED;
            reloadPermissions = false;
            message.setText(t("Reading the machine’s agent catalog…", "正在读取机器的代理列表…"));
            render();

            JSONObject target = project;
            String machineId = machine.optString("machineId");
            String projectId = target.optString("projectId", SCRATCH);
            boolean online = reachable(machine);
            JSONObject request = fields("machineId", machineId,
                    "projectId", projectId, "refresh", refresh);
            worker.execute(() -> {
                boolean checkingRemote = false;
                try {
                    verifyOwner();
                    if (!online && !refresh) {
                        JSONObject cached = providerCache.load(owner, device, machineId, projectId);
                        main.post(() -> applyCatalog(version, target, cached, true, "", priorAgent));
                        return;
                    }
                    checkingRemote = true;
                    JSONObject reply = scopedRpc("ListProviders", owner, device, request, 20_000);
                    checkingRemote = false;
                    verifyOwner();
                    main.post(() -> {
                        if (!active() || version != catalogVersion) return;
                        providerCache.save(owner, device, machineId, projectId, reply);
                        applyCatalog(version, target, reply, false, "", priorAgent);
                    });
                } catch (Exception | LinkageError failure) {
                    JSONObject cached = checkingRemote && offlineFailure(failure)
                            ? providerCache.load(owner, device, machineId, projectId) : null;
                    main.post(() -> applyCatalog(version, target, cached, cached != null, error(failure), priorAgent));
                }
            });
        }

        private void applyCatalog(int version, JSONObject target, JSONObject reply, boolean cached, String issue,
                                  AgentChoice priorAgent) {
            if (!active() || version != catalogVersion) return;
            catalog = readyProviders(reply, target);
            JSONObject live = liveLoginMachine();
            signedOut = cached || !issue.isEmpty() || live == null
                    ? List.of() : CodingAgentLoginTargets.signedOut(reply, live, liveLoginProject());
            ceiling = reply == null ? "" : reply.optString("maxRuntimeMode");
            loading = false;
            provider = catalog.isEmpty() ? null : catalog.get(0);
            restoreModelChoices(target);
            JSONObject unchangedAgent = priorAgent == null ? null : find(catalog, "instanceId", priorAgent.id());
            if (unchangedAgent != null) {
                provider = unchangedAgent;
                model = StartSessionDialog.modelEntry(models(), priorAgent.model()) == null ? "" : priorAgent.model();
                Reasoning reasoning = currentReasoning();
                effort = reasoning != null && reasoning.id().equals(priorAgent.option())
                        && reasoning.has(priorAgent.effort()) ? priorAgent.effort() : "";
            }
            cachedCatalog = cached && provider != null;
            if (cachedCatalog) {
                ++branchVersion;
                branches = null;
                loadingBranches = branchesFailed = false;
                message.setText(t(
                        "Using the last verified agent catalog. This session will use supervised permissions and can wait for the machine to reconnect.",
                        "正在使用上次验证的代理列表。会话会使用监督权限，并可等待机器重新连接。"));
            } else if (!issue.isEmpty()) {
                message.setText(issue);
            } else {
                message.setText(provider != null ? "" : cached
                        ? t("Connect the machine to verify a coding agent for this target.",
                            "请连接机器，为该目标验证可用的编码代理。")
                        : !signedOut.isEmpty() ? t("Sign in to a coding agent to start a session.",
                                "请先登录编码代理，再新建会话。")
                        : t("No coding agent is enabled, installed and signed in for this target.",
                            "此目标没有已启用、已安装且已登录的编码代理。"));
                if (provider != null && !loadingBranches && branches == null && !branchesFailed) loadBranches();
            }
            render();
        }

        private void restoreModelChoices(JSONObject target) {
            String machineId = machine.optString("machineId");
            String projectId = target.optString("projectId", SCRATCH);
            StartSessionDefaults.Choice choice = priorChoices.stream()
                    .filter(previous -> previous.matches(machineId, projectId)).findFirst().orElse(null);
            if (choice == null) return;
            JSONObject prior = find(catalog, "instanceId", choice.provider());
            if (prior == null) return;
            provider = prior;
            if (choice.model().isEmpty() || StartSessionDialog.modelEntry(models(), choice.model()) == null) return;
            model = choice.model();
            Reasoning option = currentReasoning();
            if (option != null && option.id().equals(choice.effortId()) && option.has(choice.effort())) {
                effort = choice.effort();
            }
        }

        private void render() {
            if (herRole != null) herRole.setEnabled(!submitting && !attachments.isReading());
            option(chooseMachine, provider != null && !cachedCatalog ? label(machine, "machineName", "machineId")
                    : machineLabel(machine), machines.size() > 1);
            option(chooseProject, projectLabel(project), projectsForMachine().size() > 1 || canAddProject());
            renderAgentLogin();
            option(chooseModel, provider == null ? "—" : modelLabel(model),
                    catalog.stream().anyMatch(agent -> !SessionModelPicker.models(agent).isEmpty()));
            Reasoning reasoning = currentReasoning();
            reasoningGroup.setVisibility(reasoning == null ? View.GONE : View.VISIBLE);
            if (reasoning != null) option(chooseEffort, reasoning.label(reasoning.value()),
                    reasoning.choices().size() > 1 || (model.isEmpty() && !effort.isEmpty()));
            option(chooseWorkspace, workspaceLabel(workspace), project.optBoolean("repo"));
            renderBranches();
            option(chooseMode, modeLabel(plan), true);
            renderPermissions();
            message.setVisibility(message.length() == 0 ? View.GONE : View.VISIBLE);
            targetNotice.setText(!projectAttachmentIssue.isEmpty() ? projectAttachmentIssue : !workspaceNotice.isEmpty()
                    ? workspaceNotice : cachedWorkspaceStrategy() != null ? t(
                            "The saved branch will be shown for review before queueing.",
                            "排队前会显示已保存的分支供你核对。")
                    : branchesFailed && carriesWorkspaceRef() ? t(
                            "The saved branch could not be verified. It will not be sent to the computer.",
                            "无法核对已保存的分支，不会将其发送给电脑。")
                    : targetFallback ? t(
                    "The last machine or project is unavailable. Check the selected destination before starting.",
                    "上次使用的机器或项目不可用。开始前请检查当前选中的目标。") : "");
            targetNotice.setVisibility(targetNotice.length() == 0 ? View.GONE : View.VISIBLE);
            retryCatalog.setVisibility(!loading && (catalog.isEmpty() || cachedCatalog || reloadPermissions)
                    ? View.VISIBLE : View.GONE);
            retryCatalog.setEnabled(!submitting && !attachments.isReading());
            prompt.setEnabled(!submitting);
            JSONObject capabilities = provider == null ? null : provider.optJSONObject("capabilities");
            attachments.configure(capabilities);
            boolean files = capabilities != null && capabilities.optBoolean("supportsFiles");
            boolean images = capabilities != null && capabilities.optBoolean("supportsImages");
            attach.setText(files ? t("Attach files…", "添加附件…") : t("Attach images…", "添加图片…"));
            attach.setVisibility(files || images ? View.VISIBLE : View.GONE);
            attach.setEnabled(!submitting && attachments.canPick());
            attachments.render(attachmentRows, !submitting && !attachments.isReading());
            start.setText(cachedCatalog ? t("Queue session", "排队创建") : t("Start", "开始"));
            start.setEnabled(!loading && !submitting && provider != null && !attachments.isReading()
                    && attachments.isCompatible() && !(loadingBranches && carriesWorkspaceRef()));
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(!submitting);
            dialog.setCancelable(!submitting);
            dialog.setCanceledOnTouchOutside(false);
        }

        private void renderAgentLogin() {
            List<CodingAgentLoginTargets.Target> choices = loading ? List.of() : availableLoginTargets();
            boolean canSignIn = !choices.isEmpty();
            option(chooseProvider, provider == null ? "—" : label(provider, "displayName", "instanceId"),
                    catalog.size() + choices.size() > 1);
            signInAgent.setVisibility(canSignIn && catalog.isEmpty() ? View.VISIBLE : View.GONE);
            if (canSignIn) option(signInAgent, loginLabel(choices.get(0)), true);
        }

        private void renderBranches() {
            branchGroup.setVisibility(branches == null ? View.GONE : View.VISIBLE);
            branchStatusGroup.setVisibility(loadingBranches || branchesFailed ? View.VISIBLE : View.GONE);
            option(branchStatus, loadingBranches ? t("Reading Git branches…", "正在读取 Git 分支…")
                    : t("Reload Git branches", "重新加载 Git 分支"), branchesFailed);
            boolean tree = worktree();
            remoteGroup.setVisibility(branches != null && tree ? View.VISIBLE : View.GONE);
            if (branches == null) return;
            branchTitle.setText(tree ? t("Start branch", "起始分支") : t("Branch", "分支"));
            String selected = tree ? worktreeBase() : (branches.canCheckout(branch) ? branch : branches.current());
            option(chooseBranch, selected.isEmpty()
                    ? (tree ? t("Default base", "默认基点") : t("Current branch", "当前分支")) : selected,
                    !branches.choices(tree).isEmpty());
            option(chooseRemote, canFetch() ? remoteLabel(fetchFromRemote())
                    : t("Choose a branch to fetch from origin", "请选择要从 origin 获取的分支"), canFetch());
            boolean switching = !tree && branches.canCheckout(branch) && !branch.equals(branches.current());
            branchNote.setVisibility(switching ? View.VISIBLE : View.GONE);
            if (switching) branchNote.setText(t(
                    "This switches the project folder to the selected branch. Uncommitted changes may block it.",
                    "项目目录会切换到所选分支。未提交的更改可能阻止切换。"));
        }

        private void option(TextView view, String text, boolean changeable) {
            view.setText(text);
            view.setEnabled(changeable && !submitting && !attachments.isReading());
        }

        private <T> void pick(String title, List<T> values, T current,
                Function<T, String> name, Consumer<T> selected) {
            pick(title, values, current, name, selected, null);
        }

        private <T> void pick(String title, List<T> values, T current,
                Function<T, String> name, Consumer<T> selected, Runnable add) {
            List<String> labels = new ArrayList<>();
            for (T value : values) labels.add(name.apply(value));
            if (add != null) labels.add(t("Add project…", "添加项目…"));
            picker = new AlertDialog.Builder(activity)
                    .setTitle(title)
                    .setSingleChoiceItems(labels.toArray(new String[0]), values.indexOf(current), (d, position) -> {
                        d.dismiss();
                        if (!active() || submitting || attachments.isReading()) return;
                        if (add != null && position == values.size()) add.run();
                        else selected.accept(values.get(position));
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
        }

        private <T> void pickSearch(String title, SessionPickerSearch.Kind kind, List<SessionPickerSearch.Row<T>> rows,
                                    T current, Consumer<T> selected) {
            picker = SessionPickerSearch.show(activity, ui, title, kind, rows, current, value -> {
                if (active() && !submitting && !attachments.isReading()) selected.accept(value);
            });
        }

        private boolean carriesWorkspaceRef() {
            return worktree() ? !base.isEmpty() || !fetchBase.isEmpty() : !branch.isEmpty();
        }

        private JSONObject cachedWorkspaceStrategy() {
            if (!cachedCatalog || branches != null || workspaceTarget() == null) return null;
            if (!worktree()) return branch.isEmpty() ? null : fields("mode", IN_PLACE, "branch", branch);
            String ref = base;
            if (ref.isEmpty()) {
                String configured = project.optString("defaultBaseRef");
                if (!configured.isEmpty() && !"HEAD".equals(configured) && !configured.equals(fetchBase)) return null;
                ref = fetchBase;
            }
            if (ref.isEmpty()) return null;
            JSONObject result = fields("mode", WORKTREE, "baseRef", ref);
            if (ref.equals(fetchBase)) put(result, "fromRemote", true);
            return result;
        }

        private void reviewCachedWorkspace(JSONObject strategy) {
            StartSessionDefaults.WorkspaceTarget target = workspaceTarget();
            String ref = strategy.optString("baseRef", strategy.optString("branch"));
            String effect = IN_PLACE.equals(strategy.optString("mode"))
                    ? t("The computer will try to switch the original project folder to this branch when it reconnects.",
                            "电脑重新连接时，会尝试将原项目目录切换到这个分支。")
                    : strategy.optBoolean("fromRemote")
                            ? t("The computer will try to fetch this branch from origin before creating the worktree.",
                                    "电脑会尝试从 origin 获取这个分支，再创建工作树。")
                            : t("The computer will try to create a worktree from this local branch.",
                                    "电脑会尝试从这个本地分支创建工作树。");
            picker = new AlertDialog.Builder(activity)
                    .setTitle(t("Saved branch · offline", "已保存的分支 · 离线"))
                    .setMessage(ref + "\n\n" + t("The saved branch cannot be verified while the computer is offline.",
                            "电脑离线时无法核对已保存的分支。") + "\n" + effect)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setNeutralButton(t("Queue without branch override", "不指定分支并排队"),
                            (d, button) -> continueCachedWorkspace(target, strategy, true))
                    .setPositiveButton(t("Queue with saved branch", "使用已保存的分支排队"),
                            (d, button) -> continueCachedWorkspace(target, strategy, false)).show();
        }

        private void continueCachedWorkspace(StartSessionDefaults.WorkspaceTarget target, JSONObject choice,
                                             boolean withoutBranch) {
            JSONObject now = cachedWorkspaceStrategy();
            if (active() && sameProfile(latestWorld, owner, device) && target.equals(workspaceTarget())
                    && now != null && choice.toString().equals(now.toString())) begin(choice, withoutBranch);
        }

        private void begin() { begin(null, false); }

        private void begin(JSONObject reviewedWorkspace, boolean withoutBranch) {
            if (!active() || !sameProfile(latestWorld, owner, device) || provider == null || loading || submitting || attachments.isReading()
                    || !attachments.isCompatible() || loadingBranches && carriesWorkspaceRef()) return;
            String savedDraft = prompt.getText().toString();
            String text = savedDraft.trim();
            if (text.isEmpty() && !attachments.hasItems()) {
                prompt.setError(t("Enter a task for your agent.", "请输入要交给代理的任务。"));
                prompt.requestFocus();
                return;
            }
            JSONObject savedWorkspace = cachedWorkspaceStrategy();
            if (savedWorkspace != null && reviewedWorkspace == null) {
                reviewCachedWorkspace(savedWorkspace);
                return;
            }
            Permission requested = permission;
            if (!permissionAllowed(requested)) {
                permission = Permission.SUPERVISED;
                reloadPermissions = true;
                message.setText(permissionChanged());
                render();
                return;
            }
            SessionAttachments.Batch batch = attachments.snapshot();
            JSONObject target = project;
            String projectId = target.optString("projectId", SCRATCH);
            String machineId = machine.optString("machineId");
            JSONObject chosenModel = modelEntry();
            JSONObject selection = modelSelection(provider.optString("instanceId"), !model.isEmpty(), chosenModel, effort);
            JSONObject strategy;
            if (reviewedWorkspace == null) {
                strategy = workspaceRequest(target, workspace, branches, base, branch, fetchFromRemote());
            } else if (withoutBranch) {
                strategy = workspace.isEmpty() ? null : fields("mode", workspace);
            } else {
                strategy = reviewedWorkspace;
            }
            JSONObject request = startRequest(machineId, projectId, selection, strategy, plan, requested, text, locale());
            put(request, "commandId", UUID.randomUUID().toString());
            submitting = true;
            message.setText(cachedCatalog ? t("Submitting the session to the workspace queue…", "正在将会话提交到工作台队列…")
                    : t("Starting on the execution machine…", "正在执行机器上创建会话…"));
            render();
            worker.execute(() -> {
                SessionStartRecovery.Pending pending = null;
                boolean verifiedPermission = requested == Permission.SUPERVISED;
                try (batch) {
                    if (cancelled || closed) return;
                    if (!verifiedPermission) {
                        verifyOwner();
                        JSONObject fresh = scopedRpc("ListProviders", owner, device,
                                fields("machineId", machineId, "projectId", projectId), 20_000);
                        JSONObject matching = find(readyProviders(fresh, target), "instanceId",
                                selection.optString("instanceId"));
                        if (!requested.allowed(matching, fresh.optString("maxRuntimeMode"))) {
                            throw new IllegalStateException(permissionChanged());
                        }
                        verifiedPermission = true;
                    }
                    if (!batch.isEmpty()) {
                        JSONArray refs = batch.upload(machineId, body -> {
                            verifyOwner();
                            return scopedRpc("UploadBlob", owner, device, body, 60_000);
                        });
                        put(request, "attachments", refs);
                    }
                    verifyOwner();
                    pending = recovery.record(owner, device, request, savedDraft, batch.draftIds());
                    verifyOwner();
                    JSONObject reply = submit(pending);
                    SessionStartRecovery.Pending submitted = pending;
                    boolean cleared = batch.clearSent();
                    main.post(() -> {
                        if (!active()) return;
                        rememberAccepted(submitted, chosenModel);
                        clearSentPrompt(drafts, owner, savedDraft);
                        dialog.dismiss();
                        clearRecovery(submitted);
                        completion.accept(reply);
                        reportAttachmentCleanup(cleared);
                    });
                } catch (Exception | LinkageError failure) {
                    SessionStartRecovery.Pending unconfirmed = pending;
                    boolean keepPermission = verifiedPermission;
                    main.post(() -> {
                        if (!active()) return;
                        if (unconfirmed != null) {
                            dialog.dismiss();
                            showRecovery(unconfirmed, machines, error(failure));
                            return;
                        }
                        submitting = false;
                        if (!keepPermission) {
                            permission = Permission.SUPERVISED;
                            ceiling = "";
                            reloadPermissions = true;
                        }
                        message.setText(keepPermission ? error(failure) : permissionChanged());
                        render();
                    });
                }
            });
        }

        private String permissionChanged() {
            return t("The selected permission could not be confirmed. Reload agents to check again. Your draft is still here.",
                    "无法确认所选权限。可重新加载代理后再核对，草稿仍保留在此处。");
        }

        private void verifyOwner() throws Exception {
            if (cancelled || closed) throw new IllegalStateException(t("Session creation was cancelled.", "已取消新建会话。"));
            verifyProfile(owner, device);
            if (cancelled || closed) throw new IllegalStateException(t("Session creation was cancelled.", "已取消新建会话。"));
        }

        private boolean active() {
            return form == this && !cancelled && !closed && dialog.isShowing()
                    && !activity.isFinishing() && !activity.isDestroyed();
        }
    }

    static String draftKey(String machine, String project) {
        return "new-session:" + machine.length() + ":" + machine + (project.isEmpty() ? SCRATCH : project);
    }

    static boolean reachable(JSONObject machine) {
        JSONObject status = machine.optJSONObject("status");
        return !machine.optString("machineId").isEmpty()
                && (machine.optBoolean("online") || machine.optBoolean("local"))
                && machine.optString("unreachable").isEmpty() && (status == null || !status.optBoolean("paused"));
    }

    static boolean offlineTarget(JSONObject machine) {
        JSONObject status = machine.optJSONObject("status");
        return !reachable(machine) && !machine.optString("machineId").isEmpty()
                && !machine.optBoolean("local") && (status == null || !status.optBoolean("paused"))
                && (!machine.optBoolean("online") || "offline".equals(machine.optString("unreachable")));
    }

    static boolean validReceipt(JSONObject reply, String machine, String project) {
        JSONObject session = reply.optJSONObject("session");
        return session != null && !session.optString("sessionId").isEmpty()
                && machine.equals(session.optString("machineId")) && project.equals(session.optString("projectId"));
    }

    private static JSONObject find(List<JSONObject> rows, String field, String value) {
        for (JSONObject row : rows) if (value.equals(row.optString(field))) return row;
        return null;
    }

    private static boolean offlineFailure(Throwable failure) {
        return failure instanceof NativeCore.RpcException rpcFailure
                && ("unavailable".equals(rpcFailure.code) || "deadline_exceeded".equals(rpcFailure.code));
    }

    private String machineLabel(JSONObject machine) {
        return label(machine, "machineName", "machineId") + (offlineTarget(machine) ? t(" · Offline", " · 离线") : "");
    }

    private static List<JSONObject> projectsFor(JSONObject machine, List<JSONObject> projects) {
        List<JSONObject> choices = new ArrayList<>();
        String id = machine.optString("machineId");
        for (JSONObject p : projects) {
            String projectId = p.optString("projectId");
            if (id.equals(p.optString("machineId")) && !projectId.isEmpty() && !SCRATCH.equals(projectId)) choices.add(p);
        }
        choices.sort(Comparator.comparing(p -> p.optString("projectId"), String.CASE_INSENSITIVE_ORDER));
        choices.add(new JSONObject());
        return choices;
    }

    static List<JSONObject> readyProviders(JSONObject reply, JSONObject project) {
        if (reply == null) return List.of();
        List<JSONObject> ready = rows(reply, "providers");
        ready.removeIf(p -> !usable(p, project));
        ready.sort(Comparator.comparingInt(StartSessionDialog::providerOrder));
        return ready;
    }

    static boolean usable(JSONObject provider, JSONObject project) {
        String id = provider.optString("instanceId");
        if (id.isEmpty() || "her".equals(id) || "her".equals(provider.optString("driver"))
                || !provider.optBoolean("enabled") || !provider.optBoolean("installed")
                || !provider.optBoolean("authenticated")) return false;
        JSONArray allowed = project.optJSONArray("agents");
        if (allowed == null || allowed.length() == 0) return true;
        for (int i = 0; i < allowed.length(); i++) {
            String value = allowed.optString(i);
            if (!value.isEmpty() && (value.equals(id) || value.equals(provider.optString("driver"))
                    || value.equals(provider.optString("acpFlavor")))) return true;
        }
        return false;
    }

    static JSONObject startRequest(String machine, String project, JSONObject selection,
            JSONObject workspace, boolean plan, Permission permission, String prompt, String locale) {
        JSONObject request = fields("machineId", machine, "projectId", project, "modelSelection", selection,
                "initialPrompt", prompt, "locale", locale, "runtimeMode", permission.wire(),
                "interactionMode", plan ? "INTERACTION_MODE_PLAN" : "INTERACTION_MODE_CODE");
        if (SCRATCH.equals(project)) put(request, "workspace", fields("mode", IN_PLACE));
        else if (workspace != null) put(request, "workspace", workspace);
        return request;
    }

    static String agentDefault(JSONObject machine, JSONObject provider, String field) {
        JSONObject status = machine.optJSONObject("status");
        if (provider == null || status == null) return "";
        String instance = provider.optString("instanceId");
        for (JSONObject agent : rows(status, "agents")) {
            if (!instance.equals(agent.optString("name"))) continue;
            JSONObject defaults = agent.optJSONObject("defaults");
            String configured = defaults == null ? "" : defaults.optString(field);
            if (!configured.isEmpty()) return configured;
            JSONObject own = agent.optJSONObject("own");
            return own == null ? "" : own.optString(field);
        }
        return "";
    }

    static JSONObject modelEntry(List<JSONObject> models, String slug) {
        for (JSONObject entry : models) {
            if (slug.isEmpty() ? entry.optBoolean("isDefault") : slug.equals(entry.optString("slug"))) return entry;
        }
        return slug.isEmpty() && !models.isEmpty() ? models.get(0) : null;
    }

    record Reasoning(String id, List<JSONObject> choices, String value) {
        boolean has(String effort) {
            return !effort.isEmpty() && choices.stream().anyMatch(c -> effort.equals(c.optString("id")));
        }

        String label(String value) {
            for (JSONObject choice : choices) {
                if (value.equals(choice.optString("id"))) return StartSessionDialog.label(choice, "label", "id");
            }
            return value;
        }
    }

    static Reasoning reasoning(JSONObject model, String preferred) {
        if (model == null) return null;
        for (JSONObject descriptor : rows(model, "optionDescriptors")) {
            String id = descriptor.optString("id");
            if (id.isEmpty() || !"reasoning".equals(descriptor.optString("role"))
                    || !"OPTION_DESCRIPTOR_TYPE_SELECT".equals(descriptor.optString("type"))) continue;
            List<JSONObject> choices = rows(descriptor, "choices");
            choices.removeIf(choice -> choice.optString("id").isEmpty());
            if (choices.isEmpty()) continue;
            Reasoning option = new Reasoning(id, choices, preferred);
            if (option.has(preferred)) return option;
            JSONObject current = descriptor.optJSONObject("currentValue");
            String value = current == null ? "" : current.optString("stringValue");
            if (!option.has(value)) {
                value = choices.stream().filter(choice -> choice.optBoolean("isDefault"))
                        .findFirst().orElse(choices.get(0)).optString("id");
            }
            return new Reasoning(id, choices, value);
        }
        return null;
    }

    static JSONObject modelSelection(String provider, boolean explicit, JSONObject model, String effort) {
        JSONObject result = fields("instanceId", provider);
        Reasoning option = reasoning(model, effort);
        boolean setEffort = option != null && option.has(effort);
        if (model == null || (!explicit && !setEffort)) return result;
        put(result, "model", model.optString("slug"));
        JSONObject options = new JSONObject();
        for (JSONObject descriptor : rows(model, "optionDescriptors")) {
            String id = descriptor.optString("id");
            JSONObject current = descriptor.optJSONObject("currentValue");
            if (id.isEmpty() || current == null) continue;
            Object text = current.opt("stringValue");
            Object bool = current.opt("boolValue");
            if (text instanceof String) put(options, id, fields("stringValue", text));
            else if (bool instanceof Boolean) put(options, id, fields("boolValue", bool));
        }
        if (option != null) put(options, option.id(), fields("stringValue", option.value()));
        if (options.length() != 0) put(result, "options", options);
        return result;
    }

    record Branches(String current, String defaultBranch, List<String> all, List<String> inWorktrees) {
        static Branches read(JSONObject reply) {
            return !reply.optBoolean("repo") ? null : new Branches(
                    reply.optString("branch"), reply.optString("defaultBranch"),
                    strings(reply, "branches"), strings(reply, "worktreeBranches"));
        }

        List<String> choices(boolean worktree) {
            LinkedHashSet<String> names = new LinkedHashSet<>();
            names.add(current);
            names.add(defaultBranch);
            names.addAll(all);
            names.removeIf(name -> name.isEmpty() || name.startsWith("-") || name.startsWith("hermesh/")
                    || (!worktree && !name.equals(current) && inWorktrees.contains(name)));
            return new ArrayList<>(names);
        }

        boolean canCheckout(String name) {
            return choices(false).contains(name) && (current.equals(name) || all.contains(name));
        }

        boolean canUseBase(String name, boolean fetch) {
            return choices(true).contains(name)
                    && (current.equals(name) || all.contains(name) || fetch && defaultBranch.equals(name));
        }

        boolean complete() { return all.size() < 200; } // The machine caps the branch list at 200.
    }

    static List<SessionPickerSearch.Row<String>> branchSearchRows(HermeshUi ui, Branches branches, boolean worktree,
                                                                 String resolved) {
        List<SessionPickerSearch.Row<String>> rows = new ArrayList<>();
        String fallback = worktree ? ui.t("Default base", "默认基点") : ui.t("Current branch", "当前分支");
        rows.add(new SessionPickerSearch.Row<>("", fallback + (resolved.isEmpty() ? "" : " · " + resolved),
                List.of(), true));
        for (String branch : branches.choices(true)) {
            boolean enabled = worktree || branches.canCheckout(branch);
            String tag = !enabled && branches.inWorktrees().contains(branch)
                    ? ui.t(" · Checked out in another worktree", " · 已在另一工作树签出")
                    : !enabled ? ui.t(" · Not a local branch", " · 不在本地")
                    : branch.equals(branches.current()) ? ui.t(" · Current", " · 当前")
                    : branch.equals(branches.defaultBranch()) ? ui.t(" · Default", " · 默认") : "";
            rows.add(new SessionPickerSearch.Row<>(branch, branch + tag, List.of(branch), enabled));
        }
        return rows;
    }

    static String workspaceMode(JSONObject project, String mode) {
        if (!project.optBoolean("repo")) return IN_PLACE;
        if (WORKTREE.equals(mode) || IN_PLACE.equals(mode)) return mode;
        return IN_PLACE.equals(project.optString("workspace")) ? IN_PLACE : WORKTREE;
    }

    static String defaultBase(JSONObject project, Branches branches) {
        String configured = project.optString("defaultBaseRef");
        if (branches == null || (!configured.isEmpty() && !"HEAD".equals(configured))) return configured;
        if ("HEAD".equals(configured)) return branches.current();
        return branches.defaultBranch().isEmpty() ? branches.current() : branches.defaultBranch();
    }

    static JSONObject workspaceRequest(JSONObject project, String mode, Branches branches,
            String base, String branch, boolean fromRemote) {
        if (!project.optBoolean("repo")) return null;
        String effective = workspaceMode(project, mode);
        if (WORKTREE.equals(effective)) {
            boolean selected = branches != null && branches.canUseBase(base, fromRemote);
            String ref = selected ? base : defaultBase(project, branches);
            boolean fetch = fromRemote && (base.isEmpty() || selected) && branches != null && branches.choices(true).contains(ref);
            if (!WORKTREE.equals(mode) && !selected && !fetch) return null;
            JSONObject strategy = fields("mode", WORKTREE);
            // An existing project default stays on the machine unless we actually change the base or fetch it.
            if (selected || fetch || (project.optString("defaultBaseRef").isEmpty() && !ref.isEmpty())) {
                put(strategy, "baseRef", ref);
            }
            if (fetch) put(strategy, "fromRemote", true);
            return strategy;
        }
        boolean switching = branches != null && !branch.equals(branches.current()) && branches.canCheckout(branch);
        if (!IN_PLACE.equals(mode) && !switching) return null;
        return switching ? fields("mode", IN_PLACE, "branch", branch) : fields("mode", IN_PLACE);
    }

    private static int providerOrder(JSONObject provider) {
        return switch (provider.optString("instanceId")) {
            case "claude" -> 0;
            case "codex" -> 1;
            case "gemini" -> 2;
            default -> 3;
        };
    }

    static List<JSONObject> rows(JSONObject object, String key) {
        List<JSONObject> rows = new ArrayList<>();
        JSONArray array = object.optJSONArray(key);
        if (array != null) {
            for (int i = 0; i < array.length(); i++) {
                JSONObject row = array.optJSONObject(i);
                if (row != null) rows.add(row);
            }
        }
        return rows;
    }

    private static List<String> strings(JSONObject object, String key) {
        JSONArray array = object.optJSONArray(key);
        List<String> result = new ArrayList<>();
        if (array != null) {
            for (int i = 0; i < array.length(); i++) {
                String text = array.optString(i);
                if (!text.isEmpty()) result.add(text);
            }
        }
        return result;
    }

    static String label(JSONObject record, String display, String id) {
        String value = record.optString(display);
        return value.isEmpty() ? record.optString(id) : value;
    }

    private JSONObject rpc(String method, JSONObject request, int timeout) throws Exception {
        return rpc(SESSION, method, request, timeout);
    }

    private JSONObject scopedRpc(String method, String owner, String device, JSONObject request, int timeout)
            throws Exception {
        return rpc(method + "Scoped", fields("ownerId", owner, "deviceKeyId", device, "request", request), timeout);
    }

    private JSONObject rpc(String service, String method, JSONObject request, int timeout) throws Exception {
        return connection.call(service + method, request, timeout);
    }

    private static JSONObject nativeRpc(String method, JSONObject request, int timeout) throws Exception {
        byte[] data = NativeCore.unary(method, request.toString().getBytes(StandardCharsets.UTF_8), timeout);
        return new JSONObject(new String(data, StandardCharsets.UTF_8));
    }

    private static JSONObject fields(Object... values) {
        JSONObject object = new JSONObject();
        for (int i = 0; i < values.length; i += 2) put(object, (String) values[i], values[i + 1]);
        return object;
    }

    private static void put(JSONObject object, String key, Object value) {
        try {
            object.put(key, value);
        } catch (JSONException e) {
            throw new IllegalArgumentException("Could not encode " + key, e);
        }
    }

    private String locale() {
        Locale locale = activity.getResources().getConfiguration().getLocales().get(0);
        return locale.toLanguageTag();
    }

    private String error(Throwable failure) {
        String value = failure.getMessage();
        return value == null || value.trim().isEmpty()
                ? t("The request did not complete. Try again.", "请求未完成，请重试。") : value;
    }

    private String t(String en, String zh) {
        return ui.t(en, zh);
    }

    @Override public void close() {
        closed = true;
        dismiss();
        worker.shutdown(); // queued starts still release their attachment batches
    }
}
