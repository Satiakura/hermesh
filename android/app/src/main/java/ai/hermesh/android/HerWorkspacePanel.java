package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Color;
import android.os.SystemClock;
import android.text.InputFilter;
import android.text.format.Formatter;
import android.view.Gravity;
import android.widget.Chronometer;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.DateFormat;
import java.text.NumberFormat;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import ai.hermesh.android.HerService.RoutineAction;

import static ai.hermesh.android.HermeshUi.*;
import static ai.hermesh.android.HerService.WorkspaceRead.*;

/** Scheduled tasks, progress, memory and delivered files scoped to one trusted Her assistant. */
final class HerWorkspacePanel {
    interface DraftTarget {
        void prepare(String machineId, String botId, String cue);
    }

    interface AgentHistory {
        void read(String machine, String bot, String session, String agent, String before, HerService.SettingsResult result);
    }

    interface AgentConnection {
        boolean connected(String machine, String bot, String session);
    }

    interface ProgressSourceNavigation {
        HerReplyDraft.Target current();
        void reveal(HerReplyDraft.Target target, String agent, HerProgressOrigin.Origin source);
        Runnable routine(HerReplyDraft.Target target, String agent, HerProgressOrigin.Origin source);
    }

    interface AgentStop {
        AgentStopRequest prepare(String machine, String bot, String session, String agent, String task);
    }
    record AgentStopRequest(BooleanSupplier current, Consumer<Consumer<Boolean>> submit) {}

    interface RoutineStopTarget {
        HerService.RoutineStopRequest prepare(String machine, String bot, String routine);
    }

    interface RoutineActionTarget {
        HerService.RoutineRequest prepare(String machine, String bot, String routine, RoutineAction action);
    }

    interface RoutineReader {
        void read(String machine, String bot, HerService.WorkspaceRead read, String routine, String cursor,
                  HerService.SettingsResult complete);
    }

    interface RoutineConnection {
        BooleanSupplier current(String machine, String bot);
    }

    /** A read bound to one displayed and authenticated scheduled-task message. */
    interface RoutineSourceRead {
        boolean current();
        void read(HerService.SettingsResult complete);
    }

    interface RoutineRevealTarget {
        RoutineReveal prepare(String machine, String bot, String routine, String run);
    }

    interface RoutineReveal { boolean show(); }

    interface DeliveryRevealTarget {
        boolean show(String machine, String bot, HerDeliveryPreview.Ref file);
    }

    interface DeliveryPages {
        void read(HerDeliveryFilter filter, long before, boolean saved, HerService.SettingsResult result);
    }

    interface MemoryClearTarget {
        HerService.MemoryClearConnection connect(String machine, String bot);
    }

    interface RoutineRemoveTarget {
        HerRoutineRemove.Connection connect(String machine, String bot, String routine);
    }

    private enum Page { MENU, ROUTINES, ROUTINE, RUN, MEMORY, FILES, FILE, PROGRESS, AGENT_PROGRESS }
    private Page directProgressRoot;
    private record StopAttempt(String routine, String started) {}
    private record RemovalAttempt(String routine, String revision, HerRoutineRemove.Connection connection) {}
    private record RoutineAttempt(String routine, String state, String started, RoutineAction action) {
        boolean matches(JSONObject row) {
            return HerService.canPerformRoutineAction(row, action) && state.equals(row.opt("state"))
                    && started.equals(HerService.routineStart(row));
        }
    }
    private static final int MAX_AGENT_STEPS = 240;

    private final Activity activity;
    private final HermeshUi ui;
    private final HerService service;
    private final DraftTarget draftTarget;
    private final HerDeliveryPreview deliveryPreview;
    private DeliveryRevealTarget deliveryRevealTarget;
    private final HerDeliverySeen deliverySeen = new HerDeliverySeen();
    private DeliveryPages deliveryPages;
    private HerDeliverySeen.Connection deliverySeenConnection;
    private final AgentHistory agentHistory;
    private final AgentConnection agentConnection;
    private final RoutineStopTarget routineStopTarget;
    private final RoutineReader routineReader;
    private final RoutineConnection routineConnection;
    private final RoutineRevealTarget routineRevealTarget;
    private final RoutineActionTarget routineActionTarget;
    private final MemoryClearTarget memoryClearTarget;
    private final RoutineRemoveTarget routineRemoveTarget;
    private final HerSharingConsent routineSharing;
    private final String machineId, botId;
    private final LinearLayout body;
    private final ScrollView scroll;
    private final AlertDialog dialog;
    private AlertDialog authoringConfirmation;
    private AlertDialog fileChoice;
    private AlertDialog memoryPreview;
    private AlertDialog memoryClearConfirmation;
    private AlertDialog routineRemoveConfirmation;
    private HerService.MemoryClearConnection memoryAction;
    private JSONObject machine, bot, snapshot, selectedRoutine, selectedFile, detail, run;
    private BooleanSupplier runConnection;
    private RoutineSourceRead runSource;
    private String sourceRoutineName = "";
    private boolean sourceRoutineDeleted;
    private boolean verifiedRun, revealFailed;
    private Page page = Page.MENU;
    private JSONArray runs, files;
    private long nextFile;
    private int selectedFileVersion;
    private String nextRun = "", detailError = "", listError = "", liveMarks = "";
    private String pendingPause = "", pausedByRequest = "", pauseStatus = "";
    private StopAttempt stopAttempt;
    private boolean stopping, waitingForStopStatus;
    private String stopStatus = "";
    private RoutineAttempt routineAttempt;
    private boolean routineSending, waitingForRoutineStatus, routineChecking;
    private String routineActionStatus = "";
    private final Set<String> removedRoutines = new HashSet<>();
    private RemovalAttempt removalAttempt;
    private boolean removingRoutine;
    private String routineRemoveStatus = "";
    private boolean kept;
    private boolean filesStale;
    private boolean memoryPreviewReady;
    private boolean memoryClearReady, memoryCommitting;
    private String memoryFeedback = "";
    private HerDeliveryFilter deliveryFilter = HerDeliveryFilter.ALL;
    private List<HerDeliveryFilter.Facet> deliverySources = List.of();
    private String deliverySourceLabel = "";
    private int sourceGeneration;
    private int loading, generation;
    private String progressAgentId = "", progressSessionId = "", progressLiveCursor = "", progressCursor = "", progressError = "";
    private JSONArray progressEarlier = new JSONArray();
    private boolean progressReading, progressHistoryLimit;
    private int progressReadGeneration;
    private ProgressSourceNavigation progressNavigation;
    private HerReplyDraft.Target progressTarget;
    private Map<String, HerProgressOrigin.Origin> progressOrigins = Map.of();
    private AlertDialog progressSourceDialog;
    private record ProgressSourceOffer(String agent, int page, HerProgressOrigin.Origin source) {}
    private ProgressSourceOffer progressSourceOffer;
    private AgentStop agentStop;
    private AlertDialog agentStopConfirmation;
    private String agentStopReviewedTask = "", agentStopTask = "", agentStopStatus = "";

    HerWorkspacePanel(Activity activity, HermeshUi ui, HerService service, JSONObject machine,
                      JSONObject bot, JSONObject snapshot, DraftTarget draftTarget, HerDeliveryPreview deliveryPreview) {
        this(activity, ui, service, machine, bot, snapshot, draftTarget, deliveryPreview, (m, b, r, run) -> null);
    }

    HerWorkspacePanel(Activity activity, HermeshUi ui, HerService service, JSONObject machine,
                      JSONObject bot, JSONObject snapshot, DraftTarget draftTarget, HerDeliveryPreview deliveryPreview,
                      RoutineRevealTarget routineRevealTarget) {
        this(activity, ui, service, machine, bot, snapshot, draftTarget, deliveryPreview,
                service::readEarlierAgentSteps, service::agentHistoryConnected, service::prepareRoutineStop,
                service::readWorkspace, routineRevealTarget);
    }

    HerWorkspacePanel(Activity activity, HermeshUi ui, HerService service, JSONObject machine, JSONObject bot,
                      JSONObject snapshot, DraftTarget draftTarget, HerDeliveryPreview deliveryPreview,
                      AgentHistory agentHistory, AgentConnection agentConnection) {
        this(activity, ui, service, machine, bot, snapshot, draftTarget, deliveryPreview, agentHistory,
                agentConnection, service::prepareRoutineStop);
    }

    HerWorkspacePanel(Activity activity, HermeshUi ui, HerService service, JSONObject machine, JSONObject bot,
                      JSONObject snapshot, DraftTarget draftTarget, HerDeliveryPreview deliveryPreview,
                      AgentHistory agentHistory, AgentConnection agentConnection, RoutineStopTarget routineStopTarget) {
        this(activity, ui, service, machine, bot, snapshot, draftTarget, deliveryPreview, agentHistory, agentConnection,
                routineStopTarget, service::readWorkspace, (m, b, r, run) -> null);
    }

    HerWorkspacePanel(Activity activity, HermeshUi ui, HerService service, JSONObject machine, JSONObject bot,
                      JSONObject snapshot, DraftTarget draftTarget, HerDeliveryPreview deliveryPreview,
                      AgentHistory agentHistory, AgentConnection agentConnection, RoutineStopTarget routineStopTarget,
                      RoutineReader routineReader, RoutineRevealTarget routineRevealTarget) {
        this(activity, ui, service, machine, bot, snapshot, draftTarget, deliveryPreview, agentHistory,
                agentConnection, routineStopTarget, routineReader, routineRevealTarget, service::prepareRoutineAction,
                new HerSharingConsent(activity, ui));
    }

    HerWorkspacePanel(Activity activity, HermeshUi ui, HerService service, JSONObject machine, JSONObject bot,
                      JSONObject snapshot, DraftTarget draftTarget, HerDeliveryPreview deliveryPreview,
                      AgentHistory agentHistory, AgentConnection agentConnection, RoutineStopTarget routineStopTarget,
                      RoutineReader routineReader, RoutineRevealTarget routineRevealTarget,
                      RoutineActionTarget routineActionTarget, HerSharingConsent routineSharing) {
        this(activity, ui, service, machine, bot, snapshot, draftTarget, deliveryPreview, agentHistory, agentConnection,
                routineStopTarget, routineReader, routineRevealTarget, routineActionTarget, routineSharing,
                service::routineRunConnection);
    }

    HerWorkspacePanel(Activity activity, HermeshUi ui, HerService service, JSONObject machine, JSONObject bot,
                      JSONObject snapshot, DraftTarget draftTarget, HerDeliveryPreview deliveryPreview,
                      AgentHistory agentHistory, AgentConnection agentConnection, RoutineStopTarget routineStopTarget,
                      RoutineReader routineReader, RoutineRevealTarget routineRevealTarget,
                      RoutineActionTarget routineActionTarget, HerSharingConsent routineSharing,
                      RoutineConnection routineConnection) {
        this(activity, ui, service, machine, bot, snapshot, draftTarget, deliveryPreview, agentHistory,
                agentConnection, routineStopTarget, routineReader, routineRevealTarget, routineActionTarget,
                routineSharing, routineConnection, service::memoryClearConnection);
    }

    HerWorkspacePanel(Activity activity, HermeshUi ui, HerService service, JSONObject machine, JSONObject bot,
                      JSONObject snapshot, DraftTarget draftTarget, HerDeliveryPreview deliveryPreview,
                      AgentHistory agentHistory, AgentConnection agentConnection, RoutineStopTarget routineStopTarget,
                      RoutineReader routineReader, RoutineRevealTarget routineRevealTarget,
                      RoutineActionTarget routineActionTarget, HerSharingConsent routineSharing,
                      RoutineConnection routineConnection, MemoryClearTarget memoryClearTarget) {
        this(activity, ui, service, machine, bot, snapshot, draftTarget, deliveryPreview, agentHistory, agentConnection,
                routineStopTarget, routineReader, routineRevealTarget, routineActionTarget, routineSharing,
                routineConnection, memoryClearTarget, service::routineRemovalConnection);
    }

    HerWorkspacePanel(Activity activity, HermeshUi ui, HerService service, JSONObject machine, JSONObject bot,
                      JSONObject snapshot, DraftTarget draftTarget, HerDeliveryPreview deliveryPreview,
                      AgentHistory agentHistory, AgentConnection agentConnection, RoutineStopTarget routineStopTarget,
                      RoutineReader routineReader, RoutineRevealTarget routineRevealTarget,
                      RoutineActionTarget routineActionTarget, HerSharingConsent routineSharing,
                      RoutineConnection routineConnection, MemoryClearTarget memoryClearTarget, RoutineRemoveTarget routineRemoveTarget) {
        this.activity = activity;
        this.ui = ui;
        this.service = service;
        this.draftTarget = draftTarget;
        this.deliveryPreview = deliveryPreview;
        this.agentHistory = agentHistory;
        this.agentConnection = agentConnection;
        this.agentStop = service::prepareAgentStop;
        this.routineStopTarget = routineStopTarget;
        this.routineReader = routineReader;
        this.routineConnection = routineConnection;
        this.routineRevealTarget = routineRevealTarget;
        this.routineActionTarget = routineActionTarget;
        this.routineSharing = routineSharing;
        this.memoryClearTarget = memoryClearTarget;
        this.routineRemoveTarget = routineRemoveTarget;
        this.machine = machine;
        this.bot = bot;
        this.snapshot = object(snapshot);
        machineId = machine.optString("machineId");
        botId = bot.optString("id");
        setDeliveryAccess((filter, before, saved, result) -> {
            if (saved) service.readKeptDeliveries(machineId, botId, result);
            else service.readDeliveries(machineId, botId, filter, before, result);
        }, service.deliverySeenConnection(machineId, botId));
        body = ui.column();
        ui.pad(body, 22, 8, 22, 16);
        scroll = ui.scroll(body);
        dialog = new AlertDialog.Builder(activity).setTitle(t("Workspace details", "工作区详情"))
                .setView(scroll).setPositiveButton(t("Done", "完成"), (d, which) -> leaveFiles()).create();
        dialog.setOnCancelListener(d -> leaveFiles());
        dialog.setOnDismissListener(d -> {
            dismissProgressSource();
            clearProgressRecord();
            routineSharing.dismiss();
            if (authoringConfirmation != null) authoringConfirmation.dismiss();
            if (fileChoice != null) fileChoice.dismiss();
            if (memoryPreview != null) memoryPreview.dismiss();
            closeMemoryReview();
            closeRoutineRemoval();
            deliveryPreview.dismiss();
        });
    }

    void show() {
        render();
        dialog.show();
    }

    void setDeliveryRevealTarget(DeliveryRevealTarget target) { deliveryRevealTarget = target; }
    void setAgentStop(AgentStop target) { agentStop = target; }

    void setProgressSourceNavigation(ProgressSourceNavigation navigation) {
        progressNavigation = navigation;
        if (navigation == null) return;
        HerReplyDraft.Target target = navigation.current();
        if (target != null && machineId.equals(target.machine()) && botId.equals(target.bot())
                && sessionId(snapshot).equals(target.session())) progressTarget = target;
    }

    void dismissProgressSource() {
        AlertDialog sheet = progressSourceDialog;
        progressSourceDialog = null;
        progressSourceOffer = null;
        if (sheet != null) sheet.dismiss();
    }

    void setDeliveryAccess(DeliveryPages pages, HerDeliverySeen.Connection connection) {
        deliveryPages = pages;
        deliverySeenConnection = connection;
    }

    void showSentFiles() {
        show();
        openFiles();
    }

    boolean showConversationProgress(String agent) {
        if (sessionId(snapshot).isEmpty() || !agent.isEmpty() && progressAgent(snapshot, agent) == null) return false;
        directProgressRoot = agent.isEmpty() ? Page.PROGRESS : Page.AGENT_PROGRESS;
        dialog.setTitle(t("Progress", "进度"));
        dialog.show();
        if (agent.isEmpty()) openProgress();
        else openProgressRecord(agent);
        return true;
    }

    void showScheduledTasks(String id, String name) {
        dialog.show();
        if (id.isEmpty() || !supports(ROUTINE)) {
            openRoutines();
            return;
        }
        JSONObject routine = HerService.scheduledRoutine(bot, id);
        if (routine == null) routine = HerService.fields("id", id, "name", name);
        openRoutine(routine);
    }

    boolean showScheduledRun(String routine, String id, String name, RoutineSourceRead source) {
        if (!validRunId(routine) || !validRunId(id) || source == null || !source.current()) return false;
        selectedRoutine = HerService.scheduledRoutine(bot, routine);
        if (selectedRoutine == null) selectedRoutine = HerService.fields("id", routine, "name", name);
        runSource = source;
        dialog.show();
        openRun(HerService.fields("id", id, "outcome", "unknown"));
        return true;
    }

    private static boolean validRunId(String id) {
        return id != null && !id.isBlank() && id.length() <= 256 && id.equals(id.trim())
                && id.chars().noneMatch(Character::isISOControl);
    }

    void dismiss() { dialog.dismiss(); }

    void update(JSONObject machine, JSONObject bot, JSONObject snapshot) {
        if (!dialog.isShowing()) return;
        if (!machineId.equals(machine.optString("machineId")) || !botId.equals(bot.optString("id"))
                || runSource != null && !runSource.current()) {
            dismiss();
            return;
        }
        boolean wasReachable = reachable(), wasSupported = supports(DELIVERIES), sourcesSupported = supports(DELIVERY_SOURCES);
        long previousUnread = HerDeliverySeen.count(this.bot);
        String previousLatest = this.bot.optString("deliveries_latest");
        String previousSession = sessionId(this.snapshot);
        this.machine = machine;
        this.bot = bot;
        this.snapshot = object(snapshot);
        Map<String, HerProgressOrigin.Origin> updatedOrigins = readProgressOrigins();
        boolean originsChanged = !updatedOrigins.equals(progressOrigins);
        progressOrigins = updatedOrigins;
        if (progressSourceOffer != null && !sourceCurrent(progressSourceOffer)) dismissProgressSource();
        if ((page == Page.FILES || page == Page.FILE) && (wasReachable != reachable()
                || wasSupported != supports(DELIVERIES) || sourcesSupported != supports(DELIVERY_SOURCES)
                || !previousLatest.equals(bot.optString("deliveries_latest")))) {
            if (page == Page.FILES) {
                refreshFiles();
                loadDeliverySources();
            } else {
                filesStale = true;
                render();
            }
        } else if (page == Page.FILE && !previousSession.equals(sessionId(this.snapshot))) {
            render();
        } else if (page == Page.MENU && previousUnread != HerDeliverySeen.count(bot)) {
            render();
        }
        if (page == Page.ROUTINE) {
            JSONObject latest = liveRoutine(selectedRoutine.optString("id"));
            if (latest != null) selectedRoutine = latest;
            if (removalAttempt != null && !currentRoutineRemoval(removalAttempt)) {
                routineRemoveStatus = removingRoutine ? unconfirmedRoutineRemoval() : t(
                        "The task changed. Review it before deleting.", "任务已变化，请重新查看后再删除。");
                closeRoutineRemoval();
            }
        }
        if (page == Page.MEMORY) {
            boolean preview = canPreviewMemory(), clear = canClearMemory();
            boolean lost = memoryAction != null && (!clear || !memoryAction.current());
            if (lost) {
                if (memoryCommitting) memoryFeedback = unconfirmedMemory();
                closeMemoryReview();
            }
            if (!preview && memoryPreview != null) memoryPreview.dismiss();
            if (lost || memoryPreviewReady != preview || memoryClearReady != clear) render();
        }
        if (!pausedByRequest.isEmpty() && !HerService.canPauseRoutine(bot, pausedByRequest)) {
            pausedByRequest = "";
        }
        reconcileStop();
        if (routineAttempt != null) reconcileRoutineAction(HerService.scheduledRoutine(bot, routineAttempt.routine));
        if (page == Page.RUN && !canAskAboutRun() && authoringConfirmation != null) authoringConfirmation.dismiss();
        if (page == Page.AGENT_PROGRESS) {
            JSONObject current = activeProgressAgent();
            if (current == null) {
                if (directProgressRoot == Page.AGENT_PROGRESS) dismiss();
                else openProgress();
                return;
            }
            if (agentStopConfirmation != null && !agentStopReviewedTask.equals(currentAgentStopTask())) {
                agentStopConfirmation.dismiss();
            }
            String cursor = transcript(current).optString("before");
            if (!progressLiveCursor.equals(cursor)) resetProgressHistory(cursor);
            else if (progressReading && !progressConnected()) {
                progressReadGeneration++;
                progressReading = false;
            }
        }
        if (page == Page.ROUTINES || page == Page.ROUTINE || page == Page.RUN
                || page == Page.PROGRESS || page == Page.AGENT_PROGRESS) {
            String marks = liveMarks();
            if (originsChanged || !marks.equals(liveMarks)) render();
        }
    }

    private void menu() {
        leaveFiles();
        go(Page.MENU);
        render();
    }

    private void go(Page next) {
        dismissProgressSource();
        if (page == Page.AGENT_PROGRESS && next != Page.AGENT_PROGRESS) clearProgressRecord();
        if (page == Page.MEMORY && next != Page.MEMORY) closeMemoryReview();
        if (page == Page.ROUTINE) closeRoutineRemoval();
        page = next;
        generation++;
        progressOrigins = readProgressOrigins();
        loading = 0;
        listError = detailError = "";
        pauseStatus = "";
        routineRemoveStatus = "";
        scroll.scrollTo(0, 0);
    }

    private String liveMarks() {
        return switch (page) {
            case ROUTINES -> bot.optString("routines_error") + bot.optString("routines") + reachable();
            case ROUTINE -> bot.optString("routines_error") + bot.optString("routines") + reachable()
                    + (offerStop(selectedRoutine.optString("id")) != null) + stopStatus + routineActionStatus
                    + (offerRoutineAction(selectedRoutine.optString("id"), RoutineAction.RUN_NOW) != null)
                    + (offerRoutineAction(selectedRoutine.optString("id"), RoutineAction.RESUME) != null)
                    + (offerRoutineRemoval(selectedRoutine.optString("id")) != null) + routineRemoveStatus;
            case RUN -> (routineReveal() != null) + "/" + canAskAboutRun() + "/" + canShowRunSteps()
                    + "/" + (offerStop(selectedRoutine.optString("id")) != null)
                    + "/" + (offerRoutineAction(selectedRoutine.optString("id"), RoutineAction.RUN_NOW) != null)
                    + "/" + stopStatus + "/" + routineActionStatus;
            case PROGRESS -> progressMark(snapshot);
            case AGENT_PROGRESS -> progressRecordMark(activeProgressAgent());
            default -> "";
        };
    }

    private void render() {
        liveMarks = liveMarks();
        body.removeAllViews();
        if (page == Page.MENU) {
            heading(bot.optString("name", "Her"));
            line(machine.optString("machineName", machineId), MUTED);
            action(t("Scheduled tasks", "定时任务"), this::openRoutines);
            action(t("Memory", "记忆"), this::openMemory);
            action(t("Files Her sent", "Her 发送的文件"), this::openFiles);
            long newFiles = HerDeliverySeen.count(bot);
            if (newFiles > 0) line(t(newFiles + " new", newFiles + " 个新文件"), BLUE_INK);
            action(t("Progress", "进度"), this::openProgress);
            return;
        }
        Runnable back = page == directProgressRoot ? this::dismiss : switch (page) {
            case ROUTINE -> this::openRoutines;
            case RUN -> () -> {
                if (runSource != null) {
                    dismiss();
                } else if (removedRoutines.contains(selectedRoutine.optString("id"))) {
                    go(Page.ROUTINE);
                    render();
                } else openRoutine(selectedRoutine);
            };
            case AGENT_PROGRESS -> this::openProgress;
            case FILE -> () -> {
                if (filesStale) {
                    refreshFiles();
                    loadDeliverySources();
                } else {
                    go(Page.FILES);
                    render();
                }
            };
            default -> this::menu;
        };
        action(t("Back", "返回"), back);
        switch (page) {
            case ROUTINES -> renderRoutines();
            case ROUTINE -> renderRoutine();
            case RUN -> renderRun();
            case MEMORY -> renderMemory();
            case FILES -> renderFiles();
            case FILE -> renderFile();
            case PROGRESS -> renderProgress();
            case AGENT_PROGRESS -> renderProgressRecord();
            case MENU -> { }
        }
        if (loading > 0) line(t("Reading from Her…", "正在读取 Her 的数据…"), MUTED);
    }

    private void openRoutines() {
        go(Page.ROUTINES);
        render();
    }

    private void renderRoutines() {
        heading(t("Scheduled tasks", "定时任务"));
        if (!supports(ROUTINE)) {
            updateNeeded();
            return;
        }
        String unavailable = bot.optString("routines_error");
        if (!unavailable.isBlank()) {
            line(unavailable, RED);
            return;
        }
        action(t("New scheduled task", "新建定时任务"), () -> confirmDraft(
                t("Draft a scheduled task?", "起草定时任务？"),
                t("Set up a scheduled task for me: ", "请帮我设置定时任务：")));
        JSONArray rows = bot.optJSONArray("routines");
        if (rows == null || rows.length() == 0) {
            line(t("No scheduled tasks yet.", "暂无定时任务。"), MUTED);
            return;
        }
        boolean found = false;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null || row.optString("id").isBlank() || removedRoutines.contains(row.optString("id"))) continue;
            found = true;
            action(row.optString("name", row.optString("id")), () -> openRoutine(row));
            line(routineState(row) + separator(row.optString("when")), MUTED);
        }
        if (!found) line(t("No scheduled tasks yet.", "暂无定时任务。"), MUTED);
    }

    private void openRoutine(JSONObject routine) {
        go(Page.ROUTINE);
        selectedRoutine = routine;
        detail = null;
        runs = new JSONArray();
        nextRun = "";
        if (!reachable()) {
            render();
            return;
        }
        int ticket = generation;
        loading = 1;
        if (supports(RUNS)) loading++;
        String id = routine.optString("id");
        routineReader.read(machineId, botId, ROUTINE, id, "", (reply, error) -> {
            if (!accept(ticket)) return;
            loading--;
            detail = object(reply, "routine");
            detailError = error == null ? "" : error;
            render();
        });
        if (supports(RUNS)) loadRuns(id, "", ticket);
        render();
    }

    private void loadRuns(String routine, String before, int ticket) {
        routineReader.read(machineId, botId, RUNS, routine, before, (reply, error) -> {
            if (!accept(ticket)) return;
            loading--;
            listError = error == null ? "" : error;
            JSONArray received = reply == null ? null : reply.optJSONArray("runs");
            if (received != null) {
                merge(runs, received, "id");
                nextRun = received.length() == HerService.WORKSPACE_PAGE
                        ? object(received.optJSONObject(received.length() - 1)).optString("id") : "";
                if (nextRun.equals(before)) nextRun = "";
            }
            render();
        });
    }

    private void renderRoutine() {
        heading(selectedRoutine.optString("name"));
        String id = selectedRoutine.optString("id");
        if (removedRoutines.contains(id)) {
            line(t("Scheduled task deleted. Previous runs are kept.", "定时任务已删除，已有运行记录会保留。"), MUTED);
        } else {
            renderRoutineSchedule(id);
        }
        renderRunHistory();
    }

    private void renderRoutineSchedule(String id) {
        line(routineState(selectedRoutine), MUTED);
        line(selectedRoutine.optString("when"), MUTED);
        date(t("Next run: ", "下次运行："), selectedRoutine.optString("next_run"));
        if (!reachable() && detail == null) offline();
        line(detailError, RED);
        if (detail != null) {
            line(detail.optString("prompt"), INK);
            date(t("Created: ", "创建时间："), detail.optString("created_at"));
        }
        if (liveRoutine(id) != null && removalAttempt == null) {
            action(t("Change in chat", "在对话中修改"), () -> {
                JSONObject current = liveRoutine(id);
                if (current == null) return;
                String name = safeRoutineName(current.optString("name", id));
                confirmDraft(t("Draft a change to this task?", "起草对此定时任务的修改？"),
                        t("Change the scheduled task “" + name + "” to: ", "请修改定时任务「" + name + "」："));
            });
        }
        if (offerStop(id) != null) action(t("Stop current run", "停止当前运行"), () -> confirmStop(id));
        if (offerRoutineAction(id, RoutineAction.RUN_NOW) != null) {
            action(t("Run now", "立即运行"), () -> confirmRoutineAction(id, RoutineAction.RUN_NOW));
        }
        if (offerRoutineAction(id, RoutineAction.RESUME) != null) {
            action(t("Resume schedule", "恢复计划"), () -> confirmRoutineAction(id, RoutineAction.RESUME));
        }
        renderRoutineActionStatus(id);
        if (canPause(id)) action(t("Pause task", "暂停任务"), () -> confirmPause(id));
        if (pendingPause.equals(id)) line(t("Pausing task…", "正在暂停任务…"), MUTED);
        line(pauseStatus, MUTED);
        if (offerRoutineRemoval(id) != null) {
            ui.space(body, 8);
            TextView remove = ui.action(t("Delete scheduled task", "删除定时任务"), false, () -> reviewRoutineRemoval(id));
            remove.setTextColor(ui.color(RED));
            ui.add(body, remove, MATCH, WRAP);
        } else if (HerRoutineRemove.advertised(machine) && HerRoutineRemove.eligible(liveRoutine(id)) && removalAttempt == null) {
            BooleanSupplier chatConnected = routineConnection.current(machineId, botId);
            if (chatConnected == null || !chatConnected.getAsBoolean()) {
                line(t("Open a live conversation with this assistant to delete the task.", "请先打开与这位助手的实时对话，再删除任务。"), MUTED);
            }
        }
        line(routineRemoveStatus, MUTED);
    }

    private void renderRunHistory() {
        String id = selectedRoutine.optString("id");
        heading(t("Run history", "运行记录"));
        line(listError, RED);
        if (!supports(RUNS)) {
            updateNeeded();
            return;
        }
        for (int i = 0; i < runs.length(); i++) {
            JSONObject row = runs.optJSONObject(i);
            if (row == null || row.optString("id").isBlank()) continue;
            String label = outcome(row) + separator(when(runTime(row)));
            if (supports(RUN)) action(label, () -> openRun(row));
            else line(label, MUTED);
        }
        if (runs.length() == 0 && loading == 0 && listError.isEmpty() && reachable() && !removedRoutines.contains(id)) {
            line(t("No runs recorded yet.", "尚无运行记录。"), MUTED);
        }
        if (!nextRun.isEmpty() && loading == 0 && reachable()) {
            action(t("Earlier runs", "更早的运行记录"), () -> {
                loading++;
                loadRuns(selectedRoutine.optString("id"), nextRun, generation);
                render();
            });
        }
    }

    private void openRun(JSONObject selected) {
        go(Page.RUN);
        run = selected;
        RoutineSourceRead source = runSource;
        runConnection = source == null ? routineConnection.current(machineId, botId) : source::current;
        verifiedRun = revealFailed = false;
        sourceRoutineName = "";
        sourceRoutineDeleted = false;
        if (source != null && (!reachable() || !supports(RUN))) {
            detailError = "unavailable";
        } else if (reachable()) {
            int ticket = generation;
            loading = 1;
            HerService.SettingsResult loaded = (reply, error) -> {
                if (!accept(ticket)) return;
                if (source != null && !source.current()) {
                    dismiss();
                    return;
                }
                loading = 0;
                JSONObject current = object(reply, "run");
                if (error == null && selected.optString("id").equals(current.opt("id"))) {
                    run = current;
                    verifiedRun = true;
                    if (source != null) {
                        sourceRoutineName = safeRoutineName(object(reply).optString("routineName"));
                        sourceRoutineDeleted = Boolean.TRUE.equals(object(reply).opt("routineDeleted"));
                    }
                }
                detailError = verifiedRun ? "" : "unavailable";
                render();
            };
            if (source == null) {
                routineReader.read(machineId, botId, RUN, selectedRoutine.optString("id"), selected.optString("id"), loaded);
            } else if (source.current()) {
                source.read(loaded);
            } else {
                dismiss();
                return;
            }
        }
        render();
    }

    private void renderRun() {
        heading(t("Run details", "运行详情"));
        if (runSource != null) {
            String name = sourceRoutineName.isBlank() ? safeRoutineName(selectedRoutine.optString("name")) : sourceRoutineName;
            if (!name.isBlank()) line(t("Scheduled task: " + name, "定时任务：" + name)
                    + (sourceRoutineDeleted ? t(" (Deleted)", "（已删除）") : ""), MUTED);
        }
        line("unknown".equals(run.optString("outcome")) ? t("Status unavailable", "状态不可用") : outcome(run), MUTED);
        date(t("Scheduled: ", "计划运行："), run.optString("scheduled"));
        date(t("Started: ", "开始："), run.optString("started"));
        date(t("Finished: ", "结束："), run.optString("ended"));
        date(t("Delivered: ", "送达："), run.optString("delivered"));
        if (deliveredResult()) {
            RoutineReveal reveal = routineReveal();
            if (reveal != null) {
                int ticket = generation;
                action(t("Show in chat", "在对话中查看"), () -> {
                    if (!accept(ticket) || revealFailed) return;
                    if (!reveal.show()) {
                        revealFailed = true;
                        render();
                    }
                });
            } else {
                line(t("This result is not among the loaded messages in this machine’s main conversation. Open it and load earlier messages if needed.",
                        "这条结果不在此电脑的主对话已加载的消息中。请打开主对话，必要时加载更早的消息。"), MUTED);
            }
        }
        long late = HerRoutineRunDetails.lateSeconds(run);
        if (late > 0) line(t("Started late by: ", "延迟开始：") + android.text.format.DateUtils.formatElapsedTime(late), MUTED);
        Long duration = HerRoutineRunDetails.durationSeconds(run, Instant.now());
        if (duration != null) line(t("Duration: ", "用时：") + android.text.format.DateUtils.formatElapsedTime(duration), MUTED);
        long tokens = run.optLong("tokens");
        if (tokens > 0) {
            String count = java.text.NumberFormat.getIntegerInstance().format(tokens);
            line(t("Usage: " + count + " tokens", "用量：" + count + " 个词元"), MUTED);
        }
        line(run.optString("note"), MUTED);
        line(run.optString("report"), INK);
        if (canAskAboutRun()) {
            String routine = selectedRoutine.optString("id");
            if (offerStop(routine) != null) {
                runAction(t("Stop", "停止"), () -> confirmStop(routine));
            } else if (offerRoutineAction(routine, RoutineAction.RUN_NOW) != null) {
                runAction(t("Run Again", "重新运行"), () -> confirmRoutineAction(routine, RoutineAction.RUN_NOW));
            }
            if (!sourceRoutineDeleted && HerService.scheduledRoutine(bot, routine) != null) {
                renderRoutineActionStatus(routine);
            }
            String name = safeRoutineName(bot.optString("name", "Her"));
            if (name.isBlank()) name = "Her";
            String label = t("Ask " + name + " to check", "请 " + name + " 检查");
            int ticket = generation;
            JSONObject selected = run;
            action(label, () -> {
                BooleanSupplier sameRun = () -> accept(ticket) && run == selected && canAskAboutRun();
                if (sameRun.getAsBoolean()) confirmDraft(label, checkRunCue(), sameRun);
            });
        }
        if (canShowRunSteps()) renderRunSteps();
        if (!detailError.isEmpty()) {
            line(t("Couldn't read this run on the current Her connection.", "无法通过当前 Her 连接读取此次运行。"), RED);
            if (reachable() && (runSource == null || supports(RUN) && runSource.current())) {
                action(t("Retry", "重试"), () -> openRun(run));
            }
        }
    }

    private void runAction(String label, Runnable click) {
        int ticket = generation;
        JSONObject selected = run;
        TextView control = ui.action(label, false, null);
        control.setOnClickListener(view -> {
            if (accept(ticket) && run == selected && view.isAttachedToWindow() && view.isShown()) click.run();
        });
        ui.space(body, 8);
        ui.add(body, control, MATCH, WRAP);
    }

    private void renderRoutineActionStatus(String id) {
        if (stopAttempt != null && id.equals(stopAttempt.routine)) {
            if (stopping) line(t("Requesting stop…", "正在请求停止…"), MUTED);
            line(stopStatus, MUTED);
        }
        if (routineAttempt != null && id.equals(routineAttempt.routine)) {
            if (routineSending) line(t("Sending request…", "正在发送请求…"), MUTED);
            line(routineActionStatus, MUTED);
            if (waitingForRoutineStatus && !routineChecking && reachable()) {
                action(t("Check task status", "查看任务状态"), this::checkRoutineActionStatus);
            }
        }
    }

    private boolean canShowRunSteps() {
        return verifiedRun && runConnection != null && runConnection.getAsBoolean();
    }

    private void renderRunSteps() {
        JSONArray steps = run.optJSONArray("steps");
        boolean limited = Boolean.TRUE.equals(run.opt("stepsLimited"));
        int count = steps == null ? 0 : Math.min(steps.length(), HerRoutineRunDetails.MAX_STEPS);
        if (count == 0 && !limited) return;
        heading(t("Steps", "步骤"));
        line(t("Step details may contain private information and are hidden.", "步骤详情可能包含私人信息，已隐藏。"), MUTED);
        for (int i = 0; i < count; i++) {
            JSONObject step = steps.optJSONObject(i);
            if (step == null) continue;
            String label = switch (step.optString("kind")) {
                case "thought" -> t("Reasoning", "思考");
                case "privateThought" -> t("Private reasoning", "私密思考");
                case "message" -> t("Her wrote a note", "Her 写了一条备注");
                case "failed" -> t("The run failed here", "运行在此处失败");
                case "interrupted" -> t("The run was interrupted", "运行已中断");
                case "tool" -> runToolStep(step);
                default -> "";
            };
            line(label, MUTED);
        }
        if (limited) line(t("Some steps are outside this view’s display limit.", "部分步骤超出当前页面的显示上限。"), MUTED);
    }

    private String runToolStep(JSONObject step) {
        String tool = switch (step.optString("tool")) {
            case "read" -> t("Read", "读取");
            case "edit" -> t("Edit", "编辑");
            case "search" -> t("Search", "搜索");
            case "command" -> t("Command", "命令");
            case "message" -> t("Send message", "发送消息");
            default -> t("Tool call", "工具调用");
        };
        return tool + " · " + switch (step.optString("status")) {
            case "completed" -> t("Completed", "已完成");
            case "failed" -> t("Failed", "失败");
            default -> t("No recorded result", "没有结果记录");
        };
    }

    private boolean canAskAboutRun() {
        return page == Page.RUN && verifiedRun && "failed".equals(run.opt("outcome"))
                && reachable() && supports(RUN) && runConnection != null && runConnection.getAsBoolean();
    }

    private String checkRunCue() {
        String name = sourceRoutineName.isBlank() ? safeRoutineName(selectedRoutine.optString("name")) : sourceRoutineName;
        String task = name.isEmpty() ? t("This scheduled task", "这项定时任务")
                : t("The scheduled task “" + name + "”", "定时任务「" + name + "」");
        String excerpt = "";
        for (String candidate : run.optString("report").split("\\R")) {
            excerpt = candidate.replaceAll("[\\p{Cc}\\p{Cf}]+", " ").strip();
            if (!excerpt.isEmpty()) break;
        }
        if (excerpt.codePointCount(0, excerpt.length()) > 160) {
            excerpt = excerpt.substring(0, excerpt.offsetByCodePoints(0, 159)) + "…";
        }
        return excerpt.isEmpty() ? task + t(" failed. Can you check what happened?", "运行失败。能帮我检查原因吗？")
                : task + t(" failed (" + excerpt + "). Can you check what happened?",
                        "运行失败（" + excerpt + "）。能帮我检查原因吗？");
    }

    private boolean deliveredResult() {
        if (!verifiedRun || !(run.opt("delivered") instanceof String sent) || sent.length() > 64) return false;
        try {
            Instant.parse(sent);
            return true;
        } catch (DateTimeParseException invalid) {
            return false;
        }
    }

    private RoutineReveal routineReveal() {
        if (revealFailed || !deliveredResult()) return null;
        return routineRevealTarget.prepare(machineId, botId, selectedRoutine.optString("id"), run.optString("id"));
    }

    private void openMemory() {
        go(Page.MEMORY);
        memoryFeedback = "";
        readMemory(null);
    }

    private void readMemory(HerService.MemoryClearConnection verifyClear) {
        detail = null;
        detailError = "";
        if (reachable() && supports(MEMORY)) {
            int ticket = generation;
            loading = 1;
            routineReader.read(machineId, botId, MEMORY, "", "", (reply, error) -> {
                if (!accept(ticket)) return;
                loading = 0;
                if (error == null && HerMemoryClear.knownMemory(reply)) detail = reply;
                else detailError = t("Could not read memory from this machine.", "无法从这台电脑读取记忆。");
                if (verifyClear != null) memoryFeedback = verifyClear.current() && HerMemoryClear.empty(detail)
                        ? t("Memory cleared.", "记忆已清除。") : unconfirmedMemory();
                render();
            });
        } else if (verifyClear != null) {
            memoryFeedback = unconfirmedMemory();
        }
        render();
    }

    private void renderMemory() {
        memoryPreviewReady = canPreviewMemory();
        memoryClearReady = canClearMemory();
        heading(t("Memory", "记忆"));
        if (!supports(MEMORY)) updateNeeded();
        else {
            action(t("Suggest a memory change", "在对话中修改记忆"), () -> confirmDraft(
                    t("Draft a memory change?", "起草记忆修改？"),
                    t("Please update what you remember: ", "请更新你记住的内容：")));
            if (!reachable() && detail == null) offline();
        }
        line(detailError, RED);
        line(memoryFeedback, MUTED);
        if (detail == null) {
            if (loading == 0 && reachable() && supports(MEMORY)) action(t("Reload memory", "重新读取记忆"), () -> readMemory(null));
            return;
        }
        String text = detail.optString("text");
        JSONArray pages = detail.optJSONArray("pages");
        if (text.isBlank() && (pages == null || pages.length() == 0)) {
            line(t("Nothing remembered yet.", "还没有保存的记忆。"), MUTED);
        } else {
            line(text, INK);
        }
        if (pages != null && pages.length() > 0) {
            heading(t("Saved pages", "已保存的页面"));
            if (!memoryPreviewReady) {
                line(t("Open a live conversation to preview saved pages.", "打开实时对话后可预览已保存的页面。"), MUTED);
            }
            for (int i = 0; i < pages.length(); i++) {
                JSONObject saved = object(pages.optJSONObject(i));
                String name = saved.optString("name");
                String modified = when(saved.optString("modified_at"));
                if (memoryPreviewReady && HerMemoryPages.canPreview(name)) {
                    action(name, () -> openMemoryPreview(name));
                    line(modified, MUTED);
                } else line(name + separator(modified), MUTED);
            }
        }
        if (!HerMemoryClear.empty(detail) && HerMemoryClear.advertised(machine)) {
            ui.space(body, 8);
            TextView clear = ui.action(t("Clear Memory", "清除记忆"), false, this::reviewMemoryClear);
            clear.setTextColor(ui.color(RED));
            clear.setEnabled(memoryClearReady && memoryAction == null && loading == 0);
            ui.add(body, clear, MATCH, WRAP);
        }
    }

    private boolean canClearMemory() {
        return reachable() && supports(MEMORY) && HerMemoryClear.advertised(machine)
                && memoryClearTarget.connect(machineId, botId) != null;
    }

    private void reviewMemoryClear() {
        if (page != Page.MEMORY || !dialog.isShowing() || !canClearMemory() || detail == null
                || HerMemoryClear.empty(detail) || memoryAction != null || loading > 0) return;
        HerService.MemoryClearConnection connection = memoryClearTarget.connect(machineId, botId);
        if (connection == null || !connection.current()) return;
        int ticket = generation;
        JSONObject visible = detail;
        int previousScroll = scroll.getScrollY();
        BooleanSupplier current = () -> accept(ticket) && page == Page.MEMORY && canClearMemory()
                && memoryAction == connection && connection.current() && detail == visible;
        memoryAction = connection;
        memoryFeedback = t("Checking the current memory…", "正在检查当前记忆…");
        render();
        connection.prepare((reply, failure) -> {
            if (!current.getAsBoolean()) return;
            HerMemoryClear.Offer offer = failure == null ? HerMemoryClear.offer(reply, botId) : null;
            if (offer == null || offer.count() == 0) {
                closeMemoryReview();
                memoryFeedback = offer == null ? t("Could not review the current memory. Reload it before trying again.",
                        "无法审核当前记忆。请重新读取后再试。") : "";
                readMemory(null);
                return;
            }
            memoryFeedback = "";
            String assistant = safeRoutineName(bot.optString("name", botId));
            String computer = safeRoutineName(machine.optString("machineName", machineId));
            AlertDialog review = HerMemoryClear.review(activity, ui, offer, assistant.isEmpty() ? botId : assistant,
                    computer.isEmpty() ? machineId : computer, current, () -> {
                        memoryCommitting = true;
                        memoryFeedback = t("Clearing memory…", "正在清除记忆…");
                        render();
                        connection.commit(offer.token(), (receipt, error) -> {
                            if (!current.getAsBoolean()) return;
                            boolean confirmed = error == null && offer.confirmed(receipt);
                            closeMemoryReview();
                            memoryFeedback = confirmed ? t("Verifying the latest memory…", "正在核实最新记忆…") : unconfirmedMemory();
                            readMemory(confirmed ? connection : null);
                        });
                    });
            memoryClearConfirmation = review;
            if (review != null) review.setOnDismissListener(dismissed -> {
                if (memoryClearConfirmation != review) return;
                memoryClearConfirmation = null;
                if (!memoryCommitting) {
                    closeMemoryReview();
                    render();
                }
            });
            render();
            scroll.post(() -> { if (accept(ticket)) scroll.scrollTo(0, previousScroll); });
        });
    }

    private void closeMemoryReview() {
        memoryAction = null;
        memoryCommitting = false;
        AlertDialog review = memoryClearConfirmation;
        memoryClearConfirmation = null;
        if (review != null) review.dismiss();
    }

    private String unconfirmedMemory() {
        return t("Could not verify that memory was cleared. Review the latest memory before trying again.",
                "无法确认记忆已清除。请查看最新记忆后再试。");
    }

    private boolean canPreviewMemory() {
        return reachable() && supports(MEMORY) && service.hasMemoryPageConnection(machineId, botId);
    }

    private void openMemoryPreview(String name) {
        if (page != Page.MEMORY || !canPreviewMemory() || (memoryPreview != null && memoryPreview.isShowing())) return;
        memoryPreview = HerMemoryPages.show(activity, ui, name, result -> service.readMemoryPage(machineId, botId, name, result));
    }

    private void confirmDraft(String title, String cue) {
        confirmDraft(title, cue, () -> true);
    }

    private void confirmDraft(String title, String cue, BooleanSupplier valid) {
        confirmAuthoring(title, t("Her will open a draft for you to finish. It won’t send anything from this screen.",
                "Her 会打开一条待你补充的草稿。此页面不会发送任何内容。"),
                t("Open draft", "打开草稿"), () -> {
                    if (valid.getAsBoolean()) draftTarget.prepare(machineId, botId, cue);
                });
    }

    private HerRoutineRemove.Connection offerRoutineRemoval(String id) {
        if (page != Page.ROUTINE || !id.equals(selectedRoutine.optString("id")) || !reachable()
                || removalAttempt != null || stopping || waitingForStopStatus || routineSending || waitingForRoutineStatus
                || !pendingPause.isEmpty() || removedRoutines.contains(id) || !HerRoutineRemove.advertised(machine)
                || !HerRoutineRemove.eligible(HerService.scheduledRoutine(bot, id))) return null;
        HerRoutineRemove.Connection connection = routineRemoveTarget.connect(machineId, botId, id);
        return connection != null && connection.current() ? connection : null;
    }

    private void reviewRoutineRemoval(String id) {
        if (!dialog.isShowing() || authoringConfirmation != null) return;
        HerRoutineRemove.Connection connection = offerRoutineRemoval(id);
        JSONObject task = HerService.scheduledRoutine(bot, id);
        if (connection == null || task == null) return;
        RemovalAttempt attempt = new RemovalAttempt(id, task.toString(), connection);
        removalAttempt = attempt;
        routineRemoveStatus = t("Checking this scheduled task…", "正在检查此定时任务…");
        render();
        connection.prepare((reply, error) -> {
            if (!currentRoutineRemoval(attempt)) return;
            HerRoutineRemove.Offer offer = error == null ? HerRoutineRemove.offer(reply, id) : null;
            if (offer == null || !offer.matches(HerService.scheduledRoutine(bot, id))) {
                closeRoutineRemoval();
                routineRemoveStatus = t("Could not review this idle task. Check its current status before deleting.",
                        "无法审核此空闲任务。请先查看任务的当前状态。");
                render();
                return;
            }
            routineRemoveStatus = "";
            String assistant = safeRoutineName(bot.optString("name", botId));
            String computer = safeRoutineName(machine.optString("machineName", machineId));
            AlertDialog review = HerRoutineRemove.review(activity, ui, offer, assistant.isEmpty() ? botId : assistant,
                    computer.isEmpty() ? machineId : computer, () -> currentRoutineRemoval(attempt), () -> {
                        removingRoutine = true;
                        routineRemoveStatus = t("Deleting this scheduled task…", "正在删除此定时任务…");
                        render();
                        connection.commit(offer.token(), (receipt, failure) -> {
                            if (!currentRoutineRemoval(attempt)) return;
                            closeRoutineRemoval();
                            if (failure == null && offer.confirmed(receipt)) {
                                removedRoutines.add(id);
                                // Do not let an older task lookup overwrite the verified removal.
                                generation++;
                                loading = 0;
                                nextRun = "";
                                listError = routineRemoveStatus = "";
                            } else routineRemoveStatus = unconfirmedRoutineRemoval();
                            render();
                        });
                    });
            routineRemoveConfirmation = review;
            if (review != null) review.setOnDismissListener(dismissed -> {
                if (routineRemoveConfirmation != review) return;
                routineRemoveConfirmation = null;
                if (!removingRoutine) {
                    closeRoutineRemoval();
                    render();
                }
            });
            render();
        });
    }

    private boolean currentRoutineRemoval(RemovalAttempt attempt) {
        if (removalAttempt != attempt || !dialog.isShowing() || page != Page.ROUTINE
                || !attempt.routine.equals(selectedRoutine.opt("id")) || !reachable()
                || !HerRoutineRemove.advertised(machine) || !attempt.connection.current()) return false;
        if (removingRoutine) return true;
        JSONObject live = HerService.scheduledRoutine(bot, attempt.routine);
        return HerRoutineRemove.eligible(live) && attempt.revision.equals(live.toString());
    }

    private void closeRoutineRemoval() {
        removalAttempt = null;
        removingRoutine = false;
        AlertDialog review = routineRemoveConfirmation;
        routineRemoveConfirmation = null;
        if (review != null) review.dismiss();
    }

    private String unconfirmedRoutineRemoval() {
        return t("Could not confirm deletion. Check the task’s latest status before trying again.",
                "无法确认任务是否已删除。请查看任务的最新状态后再试。");
    }

    private boolean routineActionPage(String id, RoutineAction action) {
        return (page == Page.ROUTINE
                || page == Page.RUN && action != RoutineAction.RESUME && !sourceRoutineDeleted && canAskAboutRun())
                && selectedRoutine != null && id.equals(selectedRoutine.optString("id"));
    }

    private HerService.RoutineStopRequest offerStop(String id) {
        if (!routineActionPage(id, RoutineAction.STOP) || !reachable()
                || stopping || routineSending || removalAttempt != null || removedRoutines.contains(id)
                || waitingForStopStatus && stopAttempt != null && stopAttempt.routine.equals(id)) return null;
        JSONArray methods = object(machine, "her").optJSONArray("methods");
        if (methods == null || methods.length() == 0
                || !HerEnvironment.supports(object(machine, "her"), HerService.STOP_ROUTINE)) return null;
        JSONObject routine = HerService.scheduledRoutine(bot, id);
        if (routine == null || !Boolean.TRUE.equals(routine.opt("running"))) return null;
        return routineStopTarget.prepare(machineId, botId, id);
    }

    private void confirmStop(String id) {
        HerService.RoutineStopRequest offered = offerStop(id);
        if (offered == null) return;
        JSONObject routine = HerService.scheduledRoutine(bot, id);
        StopAttempt attempt = new StopAttempt(id, HerService.routineStart(routine));
        String name = safeRoutineName(routine.optString("name", id));
        confirmAuthoring(t("Stop the current run?", "停止当前运行？"), name + "\n\n" + t(
                "The computer will stop whichever run of this task is still active when it handles the request. The schedule stays unchanged.",
                "电脑会在收到请求后停止此任务届时仍在进行的运行。定时计划保持不变。"),
                t("Stop current run", "停止当前运行"), () -> {
                    if (stopAttempt == attempt || offerStop(id) == null
                            || !attempt.started.equals(HerService.routineStart(HerService.scheduledRoutine(bot, id)))) return;
                    stopAttempt = attempt;
                    stopping = true;
                    waitingForStopStatus = false;
                    stopStatus = "";
                    if (!offered.submit((receipt, error) -> {
                        if (!dialog.isShowing() || stopAttempt != attempt) return;
                        stopping = false;
                        waitingForStopStatus = true;
                        stopStatus = error == null && HerService.routineStopConfirmed(receipt, id)
                                ? t("Stop requested. Waiting for the task to update.", "已请求停止，正在等待任务状态更新。")
                                : t("Could not confirm the stop. Check the latest task status before trying again.",
                                        "无法确认是否已停止，请先查看最新任务状态再重试。");
                        reconcileStop();
                        if (routineActionPage(id, RoutineAction.STOP)) render();
                    })) {
                        stopping = false;
                        waitingForStopStatus = false;
                        stopStatus = t("The current run changed. Check the task status before trying again.",
                                "当前运行已变化，请先查看任务状态再重试。");
                    }
                    render();
                });
    }

    private void reconcileStop() {
        if (stopAttempt == null || !waitingForStopStatus || !reachable()) return;
        JSONObject latest = HerService.scheduledRoutine(bot, stopAttempt.routine);
        if (latest == null) return;
        if (latest.has("running") && !(latest.opt("running") instanceof Boolean)) return;
        if (!Boolean.TRUE.equals(latest.opt("running"))) {
            waitingForStopStatus = false;
            stopStatus = t("The task is no longer running.", "此任务当前没有运行。");
        } else {
            String started = HerService.routineStart(latest);
            if (!stopAttempt.started.isEmpty() && !started.isEmpty() && !stopAttempt.started.equals(started)) {
                waitingForStopStatus = false;
                stopStatus = "";
            }
        }
    }

    private HerService.RoutineRequest offerRoutineAction(String id, RoutineAction action) {
        if (!routineActionPage(id, action) || !reachable()
                || stopping || routineSending || removalAttempt != null || removedRoutines.contains(id) || !pendingPause.isEmpty()
                || (waitingForRoutineStatus && routineAttempt != null && routineAttempt.routine.equals(id))) return null;
        JSONObject her = object(machine, "her");
        JSONArray methods = her.optJSONArray("methods");
        JSONObject routine = HerService.scheduledRoutine(bot, id);
        if (methods == null || methods.length() == 0 || !HerEnvironment.supports(her, action.method)
                || !HerService.canPerformRoutineAction(routine, action)) return null;
        return routineActionTarget.prepare(machineId, botId, id, action);
    }

    private void confirmRoutineAction(String id, RoutineAction action) {
        HerService.RoutineRequest offer = offerRoutineAction(id, action);
        if (offer == null) return;
        JSONObject task = HerService.scheduledRoutine(bot, id);
        RoutineAttempt attempt = new RoutineAttempt(id, task.optString("state"), HerService.routineStart(task), action);
        String name = safeRoutineName(task.optString("name", id));
        boolean runNow = action == RoutineAction.RUN_NOW;
        JSONObject originatingRun = page == Page.RUN ? run : null;
        int ticket = generation;
        confirmAuthoring(originatingRun != null ? t("Run this scheduled task again?", "重新运行此定时任务？")
                        : runNow ? t("Run this scheduled task now?", "立即运行此定时任务？")
                        : t("Resume this schedule?", "恢复此定时计划？"),
                name + "\n\n" + (runNow ? t(
                        "Her will do the saved task now with its configured access, just as when it is due. The schedule stays unchanged.",
                        "Her 会按已配置的权限立即执行此任务，就像定时到期时一样。定时计划保持不变。") : t(
                        "This restores future scheduled runs. It does not ask Her to run the task now.",
                        "恢复后任务会按原计划在以后运行；这次操作不会要求 Her 立即运行。")),
                originatingRun != null ? t("Run Again", "重新运行")
                        : runNow ? t("Run now", "立即运行") : t("Resume schedule", "恢复计划"), () -> {
                    if (!routineConfirmationCurrent(ticket, attempt)) return;
                    routineSharing.request("", () -> routineConfirmationCurrent(ticket, attempt),
                            () -> submitRoutineAction(attempt, offer, ticket, originatingRun));
                });
    }

    private boolean routineConfirmationCurrent(int ticket, RoutineAttempt attempt) {
        return accept(ticket) && routineAttempt != attempt && offerRoutineAction(attempt.routine, attempt.action) != null
                && attempt.matches(HerService.scheduledRoutine(bot, attempt.routine));
    }

    private void submitRoutineAction(RoutineAttempt attempt, HerService.RoutineRequest offer, int ticket,
                                     JSONObject originatingRun) {
        routineAttempt = attempt;
        routineSending = true;
        waitingForRoutineStatus = routineChecking = false;
        routineActionStatus = "";
        if (!offer.submit((receipt, error) -> {
            if (!dialog.isShowing() || routineAttempt != attempt) return;
            routineSending = false;
            waitingForRoutineStatus = true;
            boolean acknowledged = error == null && HerService.routineActionConfirmed(receipt, attempt.routine, attempt.action);
            routineActionStatus = acknowledged ? (attempt.action == RoutineAction.RUN_NOW
                    ? t("Run requested. Waiting for the task to update.", "已请求运行，正在等待任务状态更新。")
                    : t("Resume requested. Waiting for the schedule to update.", "已请求恢复，正在等待计划状态更新。"))
                    : t("Could not confirm the change. Check the task’s status before trying again.",
                            "无法确认是否成功，请先查看任务状态再重试。");
            JSONObject latest = HerService.scheduledRoutine(bot, attempt.routine);
            reconcileRoutineAction(latest);
            if (acknowledged && originatingRun != null && latest != null && accept(ticket) && run == originatingRun
                    && routineActionPage(attempt.routine, attempt.action) && !removedRoutines.contains(attempt.routine)) {
                runSource = null;
                openRoutine(latest);
            } else if (routineActionPage(attempt.routine, attempt.action)) render();
        })) {
            routineSending = false;
            routineActionStatus = t("The task changed. Review its status and confirm again.",
                    "任务状态已变化，请查看后重新确认。");
        }
        render();
    }

    private void reconcileRoutineAction(JSONObject latest) {
        if (routineAttempt == null || !waitingForRoutineStatus || latest == null || !reachable()) return;
        if (routineAttempt.action == RoutineAction.RESUME) {
            if (!"active".equals(latest.opt("state"))) return;
            routineActionStatus = t("The schedule is active.", "定时计划已启用。");
        } else if (Boolean.TRUE.equals(latest.opt("running"))) {
            routineActionStatus = t("The task is now running.", "任务正在运行。");
        } else {
            String started = HerService.routineStart(latest);
            if (started.isEmpty() || started.length() > 64 || started.equals(routineAttempt.started)) return;
            try {
                Instant.parse(started);
            } catch (DateTimeParseException malformed) {
                return;
            }
            routineActionStatus = t("A newer run appears in the task status.", "任务状态已记录一次新的运行。");
        }
        waitingForRoutineStatus = false;
    }

    private void checkRoutineActionStatus() {
        if (routineAttempt == null || !waitingForRoutineStatus || routineChecking || !reachable()) return;
        RoutineAttempt attempt = routineAttempt;
        int ticket = generation;
        routineChecking = true;
        render();
        routineReader.read(machineId, botId, ROUTINE, attempt.routine, "", (response, error) -> {
            if (routineAttempt != attempt) return;
            routineChecking = false;
            if (!accept(ticket)) return;
            if (!waitingForRoutineStatus) {
                render();
                return;
            }
            JSONObject latest = object(object(response, "routine"), "summary");
            if (error != null || !attempt.routine.equals(latest.opt("id"))) {
                routineActionStatus = t("Could not read the task’s current status.", "无法读取当前任务状态。");
            } else {
                selectedRoutine = latest;
                reconcileRoutineAction(latest);
                if (waitingForRoutineStatus && attempt.matches(latest)) {
                    waitingForRoutineStatus = false;
                    routineActionStatus = t("The requested change is not in the task’s latest status.",
                            "任务的最新状态尚未显示这项变化。");
                }
            }
            render();
        });
    }

    private void confirmPause(String routineId) {
        if (!canPause(routineId)) return;
        confirmAuthoring(t("Pause this scheduled task?", "暂停此定时任务？"),
                t("This prevents future scheduled runs. A run already under way may finish.",
                        "暂停后不会再有新的定时运行。已经开始的运行可能会继续完成。"),
                t("Pause task", "暂停任务"), () -> {
                    if (!canPause(routineId)) return;
                    int ticket = generation;
                    pendingPause = routineId;
                    pauseStatus = "";
                    render();
                    service.pauseRoutine(machineId, botId, routineId, (response, failure) -> {
                        pendingPause = "";
                        if (failure == null && HerService.canPauseRoutine(bot, routineId)) {
                            pausedByRequest = routineId;
                        }
                        if (!accept(ticket)) return;
                        pauseStatus = failure == null ? t("Pause requested.", "已请求暂停。")
                                : t("Could not pause this task.", "无法暂停此任务。");
                        render();
                    });
                });
    }

    private boolean canPause(String routineId) {
        return !routineSending && removalAttempt == null && !removedRoutines.contains(routineId)
                && pendingPause.isEmpty() && !pausedByRequest.equals(routineId) && reachable()
                && HerEnvironment.supports(object(machine, "her"), HerService.PAUSE_ROUTINE)
                && HerService.canPauseRoutine(bot, routineId);
    }

    private JSONObject liveRoutine(String id) {
        JSONArray rows = bot.optJSONArray("routines");
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row != null && id.equals(row.optString("id"))) return row;
        }
        return null;
    }

    private void confirmAuthoring(String title, String message, String label, Runnable allowed) {
        if (authoringConfirmation != null || !dialog.isShowing()) return;
        int ticket = generation;
        AlertDialog asked = new AlertDialog.Builder(activity).setTitle(title).setMessage(message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(label, (d, which) -> {
                    if (accept(ticket) && authoringConfirmation == d && authoringConfirmation.isShowing()) allowed.run();
                }).create();
        authoringConfirmation = asked;
        asked.setOnDismissListener(d -> { if (authoringConfirmation == asked) authoringConfirmation = null; });
        asked.show();
    }

    static String safeRoutineName(String name) {
        String display = name.replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]+", " ")
                .replace('“', ' ').replace('”', ' ').replace('「', ' ').replace('」', ' ').strip();
        int end = display.offsetByCodePoints(0, Math.min(160, display.codePointCount(0, display.length())));
        return display.substring(0, end);
    }

    private void openFiles() {
        deliverySeen.begin();
        deliveryFilter = HerDeliveryFilter.ALL;
        deliverySourceLabel = "";
        deliverySources = List.of();
        refreshFiles();
        loadDeliverySources();
    }

    private void refreshFiles() {
        go(Page.FILES);
        files = new JSONArray();
        nextFile = 0;
        kept = false;
        filesStale = false;
        if (supports(DELIVERIES) && reachable()) loadFiles(0);
        else loadKeptFiles(generation);
        render();
    }

    private void loadFiles(long before) {
        int ticket = generation;
        HerDeliveryFilter filter = deliveryFilter;
        loading++;
        deliveryPages.read(filter, before, false, (reply, error) -> {
            if (!accept(ticket) || !filter.equals(deliveryFilter)) return;
            loading--;
            JSONArray page = reply == null ? null : reply.optJSONArray("files");
            if (error == null && page != null) {
                listError = "";
                deliverySeen.observed(reply);
                merge(files, filter.rows(page, false), "path");
                nextFile = filter.next(before, reply);
            } else {
                listError = t("Could not read the sent files.", "无法读取已发送的文件。");
                if (before == 0) loadKeptFiles(ticket);
            }
            render();
        });
    }

    private void loadKeptFiles(int ticket) {
        loading++;
        deliveryPages.read(deliveryFilter, 0, true, (reply, error) -> {
            if (!accept(ticket)) return;
            loading--;
            if (reply != null && reply.optJSONArray("files") != null) {
                kept = true;
                deliverySeen.observed(reply);
                files = deliveryFilter.rows(reply.optJSONArray("files"), true);
            }
            render();
        });
    }

    private void leaveFiles() {
        if (page != Page.FILES && page != Page.FILE) return;
        long ceiling = deliverySeen.finish();
        if (ceiling <= 0 || !reachable() || !supports(DELIVERIES)
                || !HerEnvironment.supports(object(machine, "her"), HerDeliverySeen.METHOD)
                || !deliverySeenConnection.current()) return;
        deliverySeenConnection.mark(ceiling, (reply, error) -> {
            if (error == null && deliverySeenConnection.current() && HerDeliverySeen.confirmed(reply, botId, ceiling)) {
                deliverySeen.observed(reply);
                if (dialog.isShowing() && (page == Page.FILES || page == Page.FILE)) render();
            }
        });
    }

    private void loadDeliverySources() {
        int request = ++sourceGeneration;
        if (!reachable() || !supports(DELIVERY_SOURCES)) return;
        service.readWorkspace(machineId, botId, DELIVERY_SOURCES, "", "", (reply, error) -> {
            if (!dialog.isShowing() || request != sourceGeneration) return;
            if (error == null) deliverySources = HerDeliveryFilter.facets(reply);
            if (page == Page.FILES) render();
        });
    }

    private void applyDeliveryFilter(HerDeliveryFilter next) {
        if (page != Page.FILES || !dialog.isShowing() || next.equals(deliveryFilter)) return;
        deliveryFilter = next;
        refreshFiles();
    }

    static AlertDialog deliverySearchDialog(Activity activity, HermeshUi ui, String query, Consumer<String> search) {
        LinearLayout box = ui.column();
        ui.pad(box, 22, 4, 22, 8);
        EditText input = ui.input(ui.t("Search names or what Her said", "搜索文件名或 Her 的说明"), false);
        input.setFilters(new InputFilter[] { new InputFilter.LengthFilter(HerDeliveryFilter.QUERY_LIMIT) });
        input.setSingleLine(true);
        input.setText(query);
        input.setSelection(input.length());
        ui.add(box, input, MATCH, WRAP);
        return new AlertDialog.Builder(activity).setTitle(ui.t("Search files", "搜索文件")).setView(box)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(ui.t("Search", "搜索"), (ignored, which) -> search.accept(input.getText().toString())).create();
    }

    private void showFileChoice(AlertDialog shown) {
        showFileChoice(shown, Page.FILES);
    }

    private void showFileChoice(AlertDialog shown, Page expectedPage) {
        if (fileChoice != null || page != expectedPage || !dialog.isShowing()) return;
        fileChoice = shown;
        shown.setOnDismissListener(ignored -> { if (fileChoice == shown) fileChoice = null; });
        shown.show();
    }

    private String deliveryType(HerDeliveryFilter.Type type) {
        return switch (type) {
            case ALL -> t("All files", "全部文件");
            case DOCUMENTS -> t("Documents", "文档");
            case MEDIA -> t("Media", "媒体");
        };
    }

    private void pickDeliveryType() {
        HerDeliveryFilter.Type[] types = HerDeliveryFilter.Type.values();
        String[] labels = {deliveryType(types[0]), deliveryType(types[1]), deliveryType(types[2])};
        showFileChoice(new AlertDialog.Builder(activity).setTitle(t("File type", "文件类型"))
                .setSingleChoiceItems(labels, deliveryFilter.type().ordinal(), (d, index) -> {
                    d.dismiss();
                    applyDeliveryFilter(new HerDeliveryFilter(deliveryFilter.query(), types[index], deliveryFilter.source()));
                }).setNegativeButton(android.R.string.cancel, null).create());
    }

    private void pickDeliverySource() {
        List<HerDeliveryFilter.Source> sources = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        List<String> captions = new ArrayList<>();
        sources.add(null);
        labels.add(t("All sources", "全部来源"));
        captions.add("");
        for (HerDeliveryFilter.Facet item : deliverySources) {
            int count = item.count(deliveryFilter.type());
            if (count == 0 && !item.source().equals(deliveryFilter.source())) continue;
            sources.add(item.source());
            String name = switch (item.source().kind()) {
                case CONVERSATION -> t("Conversation", "对话");
                case ROUTINE -> t("Scheduled task: ", "定时任务：") + item.label();
                case SESSION -> t("Coding session: ", "编码会话：") + item.label();
            };
            if (item.deleted()) name += t(" · Deleted", " · 已删除");
            captions.add(name);
            labels.add(name + " (" + count + ")");
        }
        if (deliveryFilter.source() != null && !sources.contains(deliveryFilter.source())) {
            sources.add(deliveryFilter.source());
            labels.add(deliverySourceLabel);
            captions.add(deliverySourceLabel);
        }
        showFileChoice(new AlertDialog.Builder(activity).setTitle(t("Filter by source", "按来源筛选"))
                .setSingleChoiceItems(labels.toArray(new String[0]), sources.indexOf(deliveryFilter.source()), (d, index) -> {
                    d.dismiss();
                    HerDeliveryFilter.Source source = sources.get(index);
                    deliverySourceLabel = captions.get(index);
                    applyDeliveryFilter(new HerDeliveryFilter(deliveryFilter.query(), deliveryFilter.type(), source));
                }).setNegativeButton(android.R.string.cancel, null).create());
    }

    private void renderFiles() {
        heading(t("Files Her sent", "Her 发送的文件"));
        if (kept) line(t("Saved list · only the most recent files are available", "已保存的列表 · 只能查看最近记录"), MUTED);
        else if (!supports(DELIVERIES)) updateNeeded();
        else if (!reachable()) offline();
        action(t("Search files", "搜索文件"), () -> showFileChoice(deliverySearchDialog(activity, ui,
                deliveryFilter.query(), query -> applyDeliveryFilter(
                        new HerDeliveryFilter(query, deliveryFilter.type(), deliveryFilter.source())))));
        if (!deliveryFilter.query().isEmpty()) line(t("Search: ", "搜索：") + deliveryFilter.query(), MUTED);
        action(t("File type", "文件类型") + " · " + deliveryType(deliveryFilter.type()), this::pickDeliveryType);
        if (!deliverySources.isEmpty() || deliveryFilter.source() != null) {
            action(t("Filter by source", "按来源筛选"), this::pickDeliverySource);
            if (deliveryFilter.source() != null) line(deliverySourceLabel, MUTED);
        }
        if (deliveryFilter.active()) {
            action(t("Clear filters", "清除筛选"), () -> {
                deliverySourceLabel = "";
                applyDeliveryFilter(HerDeliveryFilter.ALL);
            });
        }
        line(listError, RED);
        if (files.length() == 0 && loading == 0 && (kept || listError.isEmpty() && reachable() && supports(DELIVERIES))) {
            line(deliveryFilter.active() ? (kept ? t("No matching files in the saved list.", "已保存的列表中没有匹配的文件。")
                    : t("No matching files.", "没有匹配的文件。")) : t("No files sent yet.", "尚未发送文件。"), MUTED);
        }
        for (int i = 0; i < files.length(); i++) {
            JSONObject row = files.optJSONObject(i);
            if (row == null || row.optString("name").isBlank()) continue;
            boolean fresh = dialog.isShowing() && deliverySeen.displayed(row);
            action(row.optString("name"), () -> {
                go(Page.FILE);
                selectedFile = row;
                selectedFileVersion = 0;
                render();
            });
            if (fresh) line(t("New", "新文件"), BLUE_INK);
        }
        if (nextFile > 0 && !kept && loading == 0 && reachable()) {
            action(t("Earlier files", "更早的文件"), () -> {
                loadFiles(nextFile);
                render();
            });
        }
    }

    private void renderFile() {
        heading(selectedFile.optString("name"));
        if (deliverySeen.unread(selectedFile)) line(t("New", "新文件"), BLUE_INK);
        JSONArray versions = selectedFile.optJSONArray("versions");
        int ticket = generation;
        if (versions != null && versions.length() > 1) {
            action(versionLabel(versions.length(), selectedFileVersion),
                    () -> chooseFileVersion(versions, ticket));
        }
        JSONObject version = versions == null ? null : versions.optJSONObject(selectedFileVersion);
        if (version != null) {
            date(t("Sent: ", "发送时间："), version.optString("sent_at"));
            line(Formatter.formatShortFileSize(activity, Math.max(0, version.optLong("size"))), MUTED);
            line(object(version, "source").optString("name"), MUTED);
            line(version.optString("text"), INK);
        }
        HerDeliveryPreview.Ref ref = version == null ? null : HerDeliveryPreview.fromVersion(botId, selectedFile, version);
        if (ref == null) {
            line(t("No verified sent copy is available.", "没有可验证的发送副本。"), MUTED);
            return;
        }
        if (!reachable()) {
            line(t("Connect to Her to open this sent version.", "连接 Her 后可打开已发送版本。"), MUTED);
        } else {
            action(t("Open sent version", "打开已发送版本"), () -> {
                if (accept(ticket) && reachable()) deliveryPreview.open(machineId, botId, ref, false);
            });
            if (HerDeliveryPreview.canShare(ref)) {
                action(t("Share this version", "分享此版本"), () -> {
                    if (accept(ticket) && reachable()) deliveryPreview.share(machineId, botId, ref,
                            () -> accept(ticket) && reachable());
                });
            }
        }
        if (deliveryRevealTarget != null) {
            TextView reveal = deliveryRevealAction(ui, machineId, botId, sessionId(snapshot), ref,
                    () -> accept(ticket) && HerDeliveryNavigation.sourceIn(ref, botId, sessionId(snapshot)),
                    (machine, bot, file) -> {
                        if (!deliveryRevealTarget.show(machine, bot, file)) return false;
                        leaveFiles();
                        return true;
                    }, () -> Toast.makeText(activity,
                            t("The original message isn’t available in this conversation.", "当前对话中找不到原消息。"),
                            Toast.LENGTH_SHORT).show());
            if (reveal != null) {
                ui.space(body, 8);
                ui.add(body, reveal, MATCH, WRAP);
            }
        }
    }

    private String versionLabel(int count, int index) {
        int version = count - index;
        String label = t("Version " + version, "版本 " + version);
        return index == 0 ? label + t(" · Latest", " · 最新") : label;
    }

    private void chooseFileVersion(JSONArray versions, int ticket) {
        if (!accept(ticket)) return;
        String[] labels = new String[versions.length()];
        for (int i = 0; i < labels.length; i++) labels[i] = versionLabel(labels.length, i);
        showFileChoice(new AlertDialog.Builder(activity).setTitle(t("Select version", "选择版本"))
                .setSingleChoiceItems(labels, selectedFileVersion, (choice, index) -> {
                    boolean selected = choice == fileChoice && accept(ticket);
                    choice.dismiss();
                    if (selected && index != selectedFileVersion) {
                        selectedFileVersion = index;
                        go(Page.FILE);
                        render();
                    }
                }).setNegativeButton(android.R.string.cancel, null).create(), Page.FILE);
    }

    static TextView deliveryRevealAction(HermeshUi ui, String machine, String bot, String session, HerDeliveryPreview.Ref file,
                                         BooleanSupplier current, DeliveryRevealTarget target, Runnable unavailable) {
        if (!HerDeliveryNavigation.sourceIn(file, bot, session)) return null;
        return ui.action(ui.t("Show in conversation", "在对话中查看"), false, () -> {
            if (current.getAsBoolean() && !target.show(machine, bot, file)) unavailable.run();
        });
    }

    private void openProgress() {
        go(Page.PROGRESS);
        render();
    }

    private void renderProgress() {
        heading(t("Progress", "进度"));
        JSONArray agents = snapshot.optJSONArray("agents");
        List<ProgressPost> posts = new ArrayList<>();
        for (int i = 0; agents != null && i < agents.length(); i++) {
            JSONObject agent = agents.optJSONObject(i);
            if (agent != null && progressAgent(snapshot, agent.optString("agent_id")) == agent) {
                posts.add(new ProgressPost(agent, progressPart(agent), i));
            }
        }
        if (posts.isEmpty()) {
            line(snapshot.has("session") ? t("No work sent out in this conversation yet.", "此对话尚未分派工作。")
                    : t("Open the conversation to see its progress.", "打开对话后即可查看进度。"), MUTED);
            return;
        }
        posts.sort(Comparator.comparing(ProgressPost::part)
                .thenComparing(Comparator.comparingLong(ProgressPost::updated).reversed())
                .thenComparing(Comparator.comparingInt(ProgressPost::position).reversed()));
        ProgressPart section = null;
        String session = sessionId(snapshot);
        int ticket = generation;
        for (ProgressPost post : posts) {
            if (post.part != section) {
                section = post.part;
                progressHeading(switch (section) {
                    case ATTENTION -> t("Needs you", "需要你处理");
                    case ACTIVE -> t("Now", "正在进行");
                    case EARLIER -> t("Earlier", "较早工作");
                });
            }
            JSONObject agent = post.agent;
            String id = agent.optString("agent_id"), label = progressLabel(agent), status = progressStatus(agent);
            if (!session.isEmpty()) {
                TextView open = ui.action(label, false, () -> {
                    if (accept(ticket) && page == Page.PROGRESS && session.equals(sessionId(snapshot))) openProgressRecord(id);
                });
                if (!status.isEmpty()) open.setContentDescription(label + ", " + status);
                ui.space(body, 8);
                ui.add(body, open, MATCH, WRAP);
            } else heading(label);
            line(status, section == ProgressPart.ATTENTION
                    ? ("failed".equals(agent.optString("status")) ? RED : AMBER) : MUTED);
            String summary = agent.optString("summary");
            if (summary.isBlank() && "failed".equals(agent.optString("status"))) summary = agent.optString("error");
            line(summary, INK);
            if (post.updated() > 0) {
                String updated = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                        .format(new Date(post.updated()));
                line(t("Updated ", "更新于 ") + updated, MUTED);
            }
            progressSourceRow(id);
        }
    }

    private enum ProgressPart { ATTENTION, ACTIVE, EARLIER }
    private record ProgressPost(JSONObject agent, ProgressPart part, int position) {
        long updated() { return agent.optLong("updated_ms"); }
    }

    private static ProgressPart progressPart(JSONObject agent) {
        return switch (agent.optString("status")) {
            case "failed" -> ProgressPart.ATTENTION;
            case "running" -> agent.optBoolean("waiting") ? ProgressPart.ATTENTION : ProgressPart.ACTIVE;
            default -> ProgressPart.EARLIER;
        };
    }

    private void progressHeading(String label) {
        ui.space(body, 18);
        TextView heading = ui.title(label, 15);
        heading.setAccessibilityHeading(true);
        ui.add(body, heading, MATCH, WRAP);
    }

    private String progressLabel(JSONObject agent) {
        String label = agent.optString("description");
        if (label.isBlank()) label = agent.optString("name");
        if (label.isBlank()) label = agent.optString("agent_id");
        return label.isBlank() ? t("Delegated task", "委派任务") : label;
    }

    private String progressStatus(JSONObject agent) {
        return switch (agent.optString("status")) {
            case "running" -> agent.optBoolean("waiting")
                    ? t("Waiting for a response in the conversation", "正在等待会话中的答复")
                    : t("In progress", "进行中");
            case "completed" -> t("Done", "已完成");
            case "failed" -> t("Failed", "失败");
            case "interrupted", "closed" -> t("Stopped", "已停止");
            default -> "";
        };
    }

    private void openProgressRecord(String id) {
        String session = sessionId(snapshot);
        JSONObject agent = progressAgent(snapshot, id);
        if (session.isEmpty() || agent == null) return;
        go(Page.AGENT_PROGRESS);
        progressAgentId = id;
        progressSessionId = session;
        resetProgressHistory(transcript(agent).optString("before"));
        render();
    }

    private void clearProgressRecord() {
        if (agentStopConfirmation != null) agentStopConfirmation.dismiss();
        agentStopConfirmation = null;
        agentStopReviewedTask = agentStopTask = agentStopStatus = "";
        progressAgentId = progressSessionId = "";
        resetProgressHistory("");
    }

    private void resetProgressHistory(String cursor) {
        progressReadGeneration++;
        progressLiveCursor = cursor;
        progressCursor = HerAgentRecords.cursorIndex(progressAgentId, cursor) > 0 ? cursor : "";
        progressError = "";
        progressEarlier = new JSONArray();
        progressReading = progressHistoryLimit = false;
    }

    private JSONObject activeProgressAgent() {
        return progressSessionId.equals(sessionId(snapshot)) ? progressAgent(snapshot, progressAgentId) : null;
    }

    private boolean progressConnected() {
        return reachable() && agentConnection.connected(machineId, botId, progressSessionId);
    }

    private String progressRecordMark(JSONObject agent) {
        if (agent == null) return "";
        return progressConnected() + "\n" + progressStatus(agent) + "\n" + progressLabel(agent) + "\n"
                + agent.optString("summary") + "\n" + agent.optString("error") + "\n"
                + agent.optString("elapsed_ms") + "\n" + agent.optString("since_ms") + "\n"
                + agent.optString("tokens") + "\n" + agent.optString("steps") + "\n"
                + agent.optBoolean("usage_partial") + "\n" + transcript(agent).toString().hashCode()
                + "\n" + currentAgentStopTask() + "\n" + agentStopStatus;
    }

    private boolean progressSourceScopeCurrent() {
        return progressTarget != null && progressTarget.session().equals(sessionId(snapshot))
                && progressTarget.equals(progressNavigation.current());
    }

    private Map<String, HerProgressOrigin.Origin> readProgressOrigins() {
        return (page == Page.PROGRESS || page == Page.AGENT_PROGRESS) && progressSourceScopeCurrent()
                ? HerProgressOrigin.resolveAll(snapshot, progressTarget.session()) : Map.of();
    }

    private boolean sourceCurrent(ProgressSourceOffer offer) {
        return offer.source() != null && accept(offer.page()) && progressSourceScopeCurrent()
                && (page == Page.PROGRESS || page == Page.AGENT_PROGRESS && offer.agent().equals(progressAgentId))
                && offer.source().equals(HerProgressOrigin.resolve(snapshot, progressTarget.session(), offer.agent()));
    }

    private void progressSourceRow(String agent) {
        if (progressTarget == null) return;
        ProgressSourceOffer offer = new ProgressSourceOffer(agent, generation, progressOrigins.get(agent));
        ui.add(body, HerProgressSource.row(ui, offer.source(), () -> sourceCurrent(offer),
                ignored -> showProgressSource(offer)), MATCH, WRAP);
    }

    private void showProgressSource(ProgressSourceOffer offer) {
        if (progressSourceDialog != null && progressSourceDialog.isShowing() || !sourceCurrent(offer)) return;
        HerProgressOrigin.Origin source = offer.source();
        Runnable run = source.kind() == HerProgressOrigin.Kind.ROUTINE
                ? progressNavigation.routine(progressTarget, offer.agent(), source) : null;
        List<HerProgressSource.Related> related = new ArrayList<>();
        JSONArray agents = snapshot.optJSONArray("agents");
        for (int i = 0; agents != null && i < agents.length(); i++) {
            JSONObject sibling = agents.optJSONObject(i);
            if (sibling == null) continue;
            String id = sibling.optString("agent_id");
            if (source.equals(progressOrigins.get(id))) related.add(new HerProgressSource.Related(id, progressLabel(sibling),
                    progressStatus(sibling), offer.agent().equals(id)));
        }
        AlertDialog sheet = HerProgressSource.show(activity, ui, source, () -> sourceCurrent(offer),
                origin -> progressNavigation.reveal(progressTarget, offer.agent(), origin),
                run == null ? null : origin -> run.run(), related, selected -> {
                    if (sourceCurrent(offer) && source.equals(HerProgressOrigin.resolve(snapshot, progressTarget.session(),
                            selected.agentId()))) openProgressRecord(selected.agentId());
                });
        if (sheet == null) return;
        progressSourceOffer = offer;
        progressSourceDialog = sheet;
        sheet.setOnDismissListener(ignored -> {
            if (progressSourceDialog == sheet) {
                progressSourceDialog = null;
                progressSourceOffer = null;
            }
        });
    }

    private void renderProgressRecord() {
        JSONObject agent = activeProgressAgent();
        if (agent == null) return;
        renderProgressHeader(agent);
        progressSourceRow(progressAgentId);
        renderAgentStop();
        renderProgressUsage(agent);
        if (progressHistoryLimit || transcript(agent).optBoolean("truncated")) {
            line(t("Some steps are outside this view’s display limit.", "部分步骤超出当前页面的显示上限。"), MUTED);
        }
        if (!progressCursor.isEmpty() && !progressHistoryLimit) {
            if (progressReading) progressHistoryControl(ui.text(t("Reading earlier steps…",
                    "正在读取更早步骤…"), 13, MUTED, false));
            else if (progressConnected()) progressHistoryControl(ui.action(t("Earlier steps", "更早步骤"),
                    BLUE_INK, SURFACE, 0, this::readEarlierProgress));
            else progressHistoryControl(ui.text(t("Connect to Her to read earlier steps.",
                    "连接 Her 后可读取更早步骤。"), 13, MUTED, false));
        }
        line(progressError, AMBER);
        List<JSONObject> steps = progressSteps(progressEarlier, transcript(agent).optJSONArray("items"));
        if (steps.isEmpty()) line(t("No steps are available in this record yet.", "此记录暂时没有可读步骤。"), MUTED);
        for (JSONObject step : steps) {
            if ("message".equals(step.optString("type"))) {
                progressMessage(step.optString("text"), "user".equals(step.optString("role")));
            } else {
                line(switch (step.optString("outcome")) {
                    case "completed" -> t("This step finished.", "此步骤已完成。");
                    case "failed" -> t("This step failed.", "此步骤失败。");
                    case "interrupted" -> t("This step was stopped.", "此步骤已停止。");
                    default -> "";
                }, MUTED);
            }
        }
        String summary = agent.optString("summary");
        if (!summary.isBlank()) {
            heading(t("Report to Her", "提交给 Her 的报告"));
            line(summary, INK);
        }
        if ("failed".equals(agent.optString("status")) && agent.opt("error") instanceof String error) line(error, RED);
    }

    private String currentAgentStopTask() {
        JSONArray methods = object(machine, "her").optJSONArray("methods");
        if (methods == null || methods.length() == 0 || !progressConnected()
                || !HerEnvironment.supports(object(machine, "her"), "session/agent_stop_exact")) return "";
        return HerAgentRecords.runningTask(snapshot, progressAgentId);
    }

    private void renderAgentStop() {
        String task = currentAgentStopTask();
        if (task.isEmpty()) return;
        if (task.equals(agentStopTask)) {
            line(agentStopStatus, MUTED);
        } else {
            action(t("Stop task", "停止任务"), () -> confirmAgentStop(task));
        }
    }

    private void confirmAgentStop(String task) {
        if ((agentStopConfirmation != null && agentStopConfirmation.isShowing()) || page != Page.AGENT_PROGRESS
                || !task.equals(currentAgentStopTask()) || task.equals(agentStopTask)) return;
        int ticket = generation;
        String agent = progressAgentId;
        AgentStopRequest request = agentStop.prepare(machineId, botId, progressSessionId, agent, task);
        if (request == null || !request.current().getAsBoolean()) return;
        AlertDialog confirmation = new AlertDialog.Builder(activity).setTitle(t("Stop this task?", "停止此任务？"))
                .setMessage(t("Only the current task of this sub-agent will be stopped.",
                        "只会停止此子代理当前正在执行的任务。"))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Stop task", "停止任务"), (d, which) -> {
                    if (d != agentStopConfirmation || !agentStopConfirmation.isShowing() || !accept(ticket)
                            || page != Page.AGENT_PROGRESS || !agent.equals(progressAgentId)
                            || !task.equals(currentAgentStopTask()) || task.equals(agentStopTask)
                            || !request.current().getAsBoolean()) return;
                    agentStopTask = task;
                    agentStopStatus = t("Requesting stop…", "正在请求停止…");
                    render();
                    request.submit().accept(ok -> {
                        if (!accept(ticket) || !agent.equals(progressAgentId) || !task.equals(currentAgentStopTask())) return;
                        agentStopStatus = ok ? t("Stop requested", "已请求停止")
                                : t("Could not confirm the stop. Check the task’s current status.",
                                "无法确认停止请求。请查看任务当前状态。");
                        render();
                    });
                }).create();
        agentStopConfirmation = confirmation;
        agentStopReviewedTask = task;
        confirmation.setOnDismissListener(d -> {
            if (agentStopConfirmation == confirmation) {
                agentStopConfirmation = null;
                agentStopReviewedTask = "";
            }
        });
        confirmation.show();
    }

    private void renderProgressUsage(JSONObject agent) {
        if ("running".equals(agent.optString("status"))) {
            long since = agent.optLong("since_ms", -1);
            long elapsed = System.currentTimeMillis() - since;
            if (since > 0 && elapsed >= 0 && elapsed <= 365L * 24 * 60 * 60 * 1000) {
                Chronometer timer = new Chronometer(activity);
                timer.setTextSize(14);
                timer.setTextColor(ui.color(MUTED));
                timer.setFormat(t("Running for: %s", "已运行：%s"));
                timer.setBase(SystemClock.elapsedRealtime() - elapsed);
                ui.space(body, 5);
                ui.add(body, timer, MATCH, WRAP);
                timer.start();
            }
        } else {
            long elapsed = agent.optLong("elapsed_ms", -1);
            if (elapsed >= 0) line(t("Time spent: ", "用时：")
                    + android.text.format.DateUtils.formatElapsedTime(elapsed / 1000), MUTED);
        }
        boolean partial = agent.optBoolean("usage_partial");
        NumberFormat number = NumberFormat.getIntegerInstance();
        long tokens = agent.optLong("tokens", -1), steps = agent.optLong("steps", -1);
        if (tokens >= 0) line((partial ? t("Recorded tokens: ", "已记录词元：") : t("Tokens: ", "词元："))
                + number.format(tokens), MUTED);
        if (steps >= 0) line((partial ? t("Recorded steps: ", "已记录步骤：") : t("Steps: ", "步骤："))
                + number.format(steps), MUTED);
    }

    private void renderProgressHeader(JSONObject agent) {
        ui.space(body, 14);
        ui.add(body, ui.text(t("Delegated task", "委派任务"), 12, MUTED, true), MATCH, WRAP);
        ui.space(body, 4);
        ui.add(body, ui.title(progressLabel(agent), 19), MATCH, WRAP);
        String status = progressStatus(agent);
        if (status.isBlank()) return;
        int color = switch (agent.optString("status")) {
            case "running" -> agent.optBoolean("waiting") ? AMBER : BLUE_INK;
            case "completed" -> GREEN;
            case "failed" -> RED;
            default -> MUTED;
        };
        int tint = switch (color) {
            case AMBER -> AMBER_LIGHT;
            case BLUE_INK -> BLUE_LIGHT;
            case GREEN -> GREEN_LIGHT;
            case RED -> RED_LIGHT;
            default -> LIGHT;
        };
        ui.space(body, 7);
        ui.add(body, ui.pill(status, color, tint), WRAP, WRAP);
    }

    private void progressHistoryControl(TextView control) {
        ui.space(body, 8);
        control.setGravity(Gravity.CENTER);
        control.setMinHeight(ui.dp(48));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(WRAP, WRAP);
        params.gravity = Gravity.CENTER_HORIZONTAL;
        body.addView(control, params);
    }

    private void progressMessage(String text, boolean fromHer) {
        ui.space(body, 12);
        LinearLayout message = ui.column();
        if (fromHer) message.setGravity(Gravity.END);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, WRAP);
        if (fromHer) params.setMarginStart(ui.dp(36));
        body.addView(message, params);
        String speaker = fromHer ? t("Her’s instructions", "Her 的委派内容") : t("Assistant reply", "子代理的回复");
        ui.add(message, ui.text(speaker, 12, MUTED, true), WRAP, WRAP);
        ui.space(message, 5);
        String value = text.length() > 32_000 ? text.substring(0, 32_000) + "…" : text;
        TextView words = ui.text(value, 15, fromHer ? Color.WHITE : INK, false);
        words.setTextIsSelectable(true);
        if (fromHer) {
            words.setBackground(ui.shape(BLUE, 18, 0));
            ui.pad(words, 14, 9, 14, 9);
        }
        ui.add(message, words, fromHer ? WRAP : MATCH, WRAP);
    }

    private void readEarlierProgress() {
        JSONObject selected = activeProgressAgent();
        if (page != Page.AGENT_PROGRESS || selected == null || progressReading || progressHistoryLimit || !progressConnected()) return;
        String requested = progressCursor;
        String agent = progressAgentId, session = progressSessionId;
        long index = HerAgentRecords.cursorIndex(agent, requested);
        if (index <= 0) return;
        progressReading = true;
        progressError = "";
        int ticket = generation;
        int readTicket = ++progressReadGeneration;
        render();
        agentHistory.read(machineId, botId, session, agent, requested, (response, error) ->
                activity.runOnUiThread(() -> {
                    if (!accept(ticket) || page != Page.AGENT_PROGRESS || progressReadGeneration != readTicket
                            || !agent.equals(progressAgentId) || !session.equals(progressSessionId)
                            || !requested.equals(progressCursor) || activeProgressAgent() == null) return;
                    progressReading = false;
                    if (!progressConnected()) {
                        render();
                        return;
                    }
                    if ("scope_changed".equals(error)) {
                        resetProgressHistory(transcript(activeProgressAgent()).optString("before"));
                        progressError = t("Her reconnected. Read earlier steps again from this record.",
                                "Her 已重新连接。请从当前记录重新读取更早步骤。");
                        render();
                        return;
                    }
                    JSONArray items = response == null ? null : response.optJSONArray("items");
                    Object wireBefore = response == null ? null : response.opt("before");
                    String before = wireBefore instanceof String cursor ? cursor : "";
                    long nextIndex = HerAgentRecords.cursorIndex(agent, before);
                    if (error != null || items == null || (wireBefore != null && wireBefore != JSONObject.NULL
                            && !(wireBefore instanceof String)) || (!before.isEmpty() && (nextIndex <= 0 || nextIndex >= index))) {
                        progressError = t("Could not read earlier steps. Try again when Her is connected.",
                                "无法读取更早步骤。请连接 Her 后重试。");
                        render();
                        return;
                    }
                    List<JSONObject> combined = progressSteps(items, progressEarlier);
                    progressEarlier = new JSONArray(combined);
                    progressCursor = before;
                    JSONArray live = transcript(activeProgressAgent()).optJSONArray("items");
                    progressHistoryLimit = combined.size() + (live == null ? 0 : live.length())
                            >= MAX_AGENT_STEPS && !before.isEmpty();
                    render();
                }));
    }

    private static JSONObject progressAgent(JSONObject snapshot, String id) {
        if (!HerAgentRecords.validAgent(id)) return null;
        JSONArray agents = snapshot.optJSONArray("agents");
        JSONObject matched = null;
        for (int i = 0; agents != null && i < agents.length(); i++) {
            JSONObject row = agents.optJSONObject(i);
            if (row == null || !id.equals(row.optString("agent_id"))) continue;
            if (matched != null) return null;
            matched = row;
        }
        return matched;
    }

    private static String sessionId(JSONObject snapshot) { return object(snapshot, "session").optString("session_id"); }
    private static JSONObject transcript(JSONObject agent) { return object(agent, "transcript"); }

    private static List<JSONObject> progressSteps(JSONArray first, JSONArray second) {
        List<JSONObject> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (JSONArray items : new JSONArray[]{first, second}) {
            for (int i = Math.max(0, items == null ? 0 : items.length() - MAX_AGENT_STEPS);
                 items != null && i < items.length(); i++) {
                JSONObject step = items.optJSONObject(i);
                if (step == null) continue;
                if (!(step.opt("id") instanceof String key) || key.isBlank()) continue;
                boolean usable = switch (step.optString("type")) {
                    case "message" -> ("user".equals(step.optString("role")) || "assistant".equals(step.optString("role")))
                            && step.opt("text") instanceof String text && !text.isBlank();
                    case "task_end" -> switch (step.optString("outcome")) {
                        case "completed", "failed", "interrupted" -> true;
                        default -> false;
                    };
                    default -> false;
                };
                if (usable && seen.add(key)) result.add(step);
            }
        }
        return result.subList(Math.max(0, result.size() - MAX_AGENT_STEPS), result.size());
    }

    private static String progressMark(JSONObject snapshot) {
        StringBuilder mark = new StringBuilder().append(sessionId(snapshot));
        JSONArray agents = snapshot.optJSONArray("agents");
        for (int i = 0; agents != null && i < agents.length(); i++) {
            JSONObject agent = object(agents.optJSONObject(i));
            mark.append('\n').append(agent.optString("agent_id"))
                    .append('\n').append(agent.optString("name"))
                    .append('\n').append(agent.optString("description"))
                    .append('\n').append(agent.optString("status"))
                    .append('\n').append(agent.optBoolean("waiting"))
                    .append('\n').append(agent.optLong("updated_ms"))
                    .append('\n').append(agent.optString("summary"))
                    .append('\n').append(agent.optString("error"));
        }
        return mark.toString();
    }

    private String routineState(JSONObject row) {
        if (row.optBoolean("running")) return t("Running", "运行中");
        return switch (row.optString("state")) {
            case "active" -> t("Active", "已启用");
            case "paused" -> t("Paused", "已暂停");
            case "finished" -> t("Finished", "已结束");
            default -> "";
        };
    }

    private String outcome(JSONObject row) {
        return switch (row.optString("outcome")) {
            case "reported" -> t("Reported", "已报告");
            case "quiet" -> t("Nothing to report", "无内容需报告");
            case "failed" -> t("Failed", "失败");
            case "interrupted" -> t("Interrupted", "已中断");
            case "skipped" -> t("Skipped", "已跳过");
            default -> t("Running", "运行中");
        };
    }

    private static String runTime(JSONObject row) { return row.optString("started", row.optString("scheduled")); }

    private static String separator(String text) { return text.isBlank() ? "" : " · " + text; }

    static void merge(JSONArray into, JSONArray from, String key) {
        for (int i = 0; i < from.length(); i++) {
            JSONObject candidate = from.optJSONObject(i);
            if (candidate == null) continue;
            String id = candidate.optString(key);
            if (id.isBlank()) continue;
            boolean found = false;
            for (int j = 0; j < into.length() && !found; j++) found = id.equals(object(into.optJSONObject(j)).optString(key));
            if (!found) into.put(candidate);
        }
    }

    private void date(String label, String timestamp) {
        if (!timestamp.isEmpty()) line(label + when(timestamp), MUTED);
    }

    private static String when(String timestamp) {
        if (timestamp.isBlank()) return "";
        try {
            return DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                    .format(Date.from(Instant.parse(timestamp)));
        } catch (DateTimeParseException error) {
            return timestamp;
        }
    }

    private boolean accept(int ticket) { return generation == ticket && dialog.isShowing(); }
    private boolean supports(HerService.WorkspaceRead read) {
        return HerEnvironment.supports(object(machine, "her"), read.method);
    }
    private boolean reachable() { return machine.optBoolean("online") || machine.optBoolean("local"); }
    private void offline() { line(t("Connect to this machine to read the details.", "连接这台机器后即可读取详情。"), MUTED); }
    private void updateNeeded() { line(t("Update Her on this machine to read these details.", "请先更新这台机器上的 Her。"), MUTED); }
    private String t(String en, String zh) { return ui.t(en, zh); }

    private void heading(String text) {
        if (text.isBlank()) return;
        ui.space(body, 10);
        ui.add(body, ui.title(text, 17), MATCH, WRAP);
    }

    private void line(String text, int color) {
        if (text.isBlank()) return;
        String value = text.length() > 32_000 ? text.substring(0, 32_000) + "…" : text;
        ui.space(body, 4);
        TextView line = ui.text(value, 14, color, false);
        if (color == INK) line.setTextIsSelectable(true);
        ui.add(body, line, MATCH, WRAP);
    }

    private void action(String label, Runnable run) {
        ui.space(body, 8);
        ui.add(body, ui.action(label, false, run), MATCH, WRAP);
    }

    private static JSONObject object(JSONObject source) { return source == null ? new JSONObject() : source; }

    private static JSONObject object(JSONObject source, String key) {
        return object(source == null ? null : source.optJSONObject(key));
    }
}
