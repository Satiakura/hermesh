package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static ai.hermesh.android.HermeshUi.*;

/** The trusted owner's conversation with Her on an enabled execution machine. */
final class HerPage implements AutoCloseable, HerService.Listener {
    interface CodingSessionOpen {
        void open(String owner, String device, String session, String machine);
    }

    interface CodingAnswer {
        void submit(HerReplyDraft.Target source, HerCodingQuickAnswer.Offer offer, String label, Consumer<Boolean> completion);
    }

    private final Activity activity;
    private final HermeshUi ui;
    private final HerService service;
    private final HerSharingConsent sharing;
    private final HerConversationActions conversationActions;
    private HerFamilyArchive familyArchive;
    private final HerEnvironment environmentDetails;
    private final HerDeliveryPreview deliveryPreview;
    private final HerDeliveryThumbnails deliveryThumbnails;
    private HerDeliveryGallery deliveryGallery;
    private BiFunction<String, String, HerService.DeliveryScope> galleryScope;
    private final HerOwnPhotoThumbnails ownPhotoThumbnails;
    private HerOwnPhotos ownPhotoGallery;
    private BiPredicate<HerReplyDraft.Target, JSONObject> ownPhotoAuthority;
    private static final Object LIVE_OWN_PHOTOS = new Object();
    private Object currentOwnPhotoProof, renderedOwnPhotoProof;
    private final HerChatGptAuth chatGptAuth;
    private final HerWaitingDiscard waitingDiscard;
    private final HerOtherWaiting otherWaiting;
    private final HerQuoteNavigation quoteNavigation;
    private final HerOwnerText ownerText;
    private final MarkdownMessage messageMarkdown;
    private final HerWorkingLine workingLine;
    private Supplier<HerService.QuoteScope> quoteScopeSource;
    private Supplier<HerReplyDraft.Target> workingProgressSource;
    interface ProgressRoutineRead {
        HerWorkspacePanel.RoutineSourceRead bind(HerReplyDraft.Target target, String agent, HerProgressOrigin.Origin source);
    }
    private ProgressRoutineRead progressRoutineRead;
    private int progressRevealVersion;
    private final HerDeliveryNavigation deliveryNavigation;
    private final HerComposerAttachments attachments;
    private Supplier<HerService.AttachmentScope> attachmentScopeSource;
    private final HerManualLogin manualLogin;
    private final HerLiveBrowser liveBrowser;
    private final CodingSessionOpen codingSessionOpen;
    private final BiConsumer<String, String> openSelection;
    private final LinearLayout root, transcript, reply, quoteBar, approvalBar, unreadEnvironment, queuedMessage;
    private final ScrollView scroll;
    private final SessionLatest historyView;
    private final TextView environment, conversation, newConversation, environmentSettings, status, modelSetup, earlier, send, discardQueued;
    private final EditText composer;
    private final TextView approvalLabel, approvalReview;
    private final TextView manageConversation;
    private final Map<String, String> drafts = new HashMap<>();
    private final Map<String, List<HerReplyDraft.Selection>> quoteDrafts = new HashMap<>();
    private final Map<String, HerReplyDraft.Attempt> quoteAttempts = new HashMap<>();
    private final Set<String> sendingQuotes = new HashSet<>();
    private final Set<HerReplyDraft.Target> sendingAttachments = new HashSet<>();
    private final Map<String, JSONObject> created = new LinkedHashMap<>();
    private final Map<JSONArray, List<HerOwnPhotos.Photo>> ownPhotoBlocks = new WeakHashMap<>();
    private final Set<String> chosenQuestions = new HashSet<>();
    private final Map<HerCodingQuickAnswer.Offer, AnswerAttempt> quickAnswers = new HashMap<>();
    private CodingAnswer answerCodingQuestion;
    private Consumer<HerReplyDraft.Target> workOverview;
    private Consumer<String> startConversation;
    private List<JSONObject> machines = List.of();
    private List<JSONObject> sessions = List.of();
    private List<Line> rendered = List.of(), currentLines = List.of();
    private Map<String, List<HerOwnPhotos.Photo>> currentOwnPhotos = Map.of();
    private Map<String, HerService.WaitingDiscard> renderedDiscards = Map.of();
    private Map<String, HerService.TextRefusal> renderedRefusals = Map.of();
    private Map<String, CodingCard> renderedCodingCards = Map.of();
    private Map<String, String> renderedWorkSenders = Map.of();
    private Map<String, ManualAction> renderedManualActions = Map.of();
    private HerReplyDraft.Target renderedQuoteTarget;
    private String renderedQuestion = "";
    private boolean renderedRoutineSourcesInteractive;
    private JSONObject state = new JSONObject();
    private JSONObject workspace = new JSONObject();
    private JSONObject selectedArchive;
    private String machineId = "", sessionId = "", error = "", creationDraft = "", creatingOn = "";
    private String owner = "", device = "", keptVersion = "";
    private boolean shown, scrollToTail, deliveryForeground = true;
    interface QueuedReader { void read(HerConversationActions.Scope scope, Consumer<JSONObject> completion); }
    interface QueuedAttachmentReader { JSONObject read(HerConversationActions.Scope scope, int index) throws Exception; }
    private static final Pattern QUEUED_SESSION_ID = Pattern.compile("s_(?:[a-z2-7]{8}_)?[0-7][0-9a-hjkmnp-tv-z]{25}");
    private record QueuedAttachment(String name, String mime, long size) {
        boolean previewable() { return !mime.isEmpty() && size > 0 && size <= ConversationMedia.MAX_BYTES; }
        boolean photo() { return previewable() && mime.startsWith("image/"); }
        JSONObject ref() {
            return HerService.fields("name", name, "mimeType", mime, "sizeBytes", Long.toString(size));
        }
    }
    private record QueuedPreview(String text, List<QueuedAttachment> attachments) {}
    private static final class QueuedConversation {
        final HerConversationActions.Scope scope;
        QueuedPreview preview;
        boolean reading, terminal, discarding;
        int attempts, readNumber;

        QueuedConversation(HerConversationActions.Scope scope) { this.scope = scope; }
    }
    private final Handler queuedHandler = new Handler(Looper.getMainLooper());
    private final Runnable queuedRetry = this::readQueued;
    private final Set<HerConversationActions.Scope> discardedQueued = new HashSet<>();
    private QueuedReader queuedReader, queuedDiscard;
    private QueuedAttachmentReader queuedAttachmentReader;
    private ConversationMedia queuedAttachmentPreview;
    private QueuedConversation queued, renderedQueue;
    private QueuedPreview renderedQueuedMessage;
    private AlertDialog queuedDiscardDialog;
    private record Earlier(HerReplyDraft.Target target, String before) {}
    interface HistoryRead { boolean load(HerReplyDraft.Target target, String before, Consumer<Boolean> completion); }
    private Earlier offeredEarlier;
    private long earlierGeneration;
    private HistoryRead historyRead;
    private AlertDialog dialog;
    private AlertDialog machinePicker;
    private AlertDialog quoteDialog;
    private AlertDialog approvalDialog;
    private HerService.ApprovalOffer dialogOffer;
    private QuotePresentation quotePresentation;
    private UnreadEnvironment renderedUnreadEnvironment;

    HerPage(Activity activity, Runnable manageEnvironments, HerConnectorAuth connectorAuth,
            HerChatGptAuth chatGptAuth, HerSkillArchive.Picker skillArchivePicker,
            HerComposerAttachments.Picker composerPicker, CodingSessionOpen codingSessionOpen) {
        this(activity, manageEnvironments, connectorAuth, chatGptAuth, skillArchivePicker, composerPicker,
                codingSessionOpen, null);
    }

    HerPage(Activity activity, Runnable manageEnvironments, HerConnectorAuth connectorAuth,
            HerChatGptAuth chatGptAuth, HerSkillArchive.Picker skillArchivePicker,
            HerComposerAttachments.Picker composerPicker, CodingSessionOpen codingSessionOpen,
            BiConsumer<String, String> openSelection) {
        this.activity = activity;
        this.chatGptAuth = chatGptAuth;
        this.codingSessionOpen = codingSessionOpen;
        ui = new HermeshUi(activity);
        ownerText = new HerOwnerText(activity, ui);
        messageMarkdown = MarkdownMessage.passive(ui);
        service = new HerService(this);
        queuedReader = service::readQueuedConversation;
        queuedDiscard = service::discardQueuedConversation;
        queuedAttachmentReader = service::readQueuedAttachment;
        quoteScopeSource = service::quoteScope;
        attachmentScopeSource = service::attachmentScope;
        workingProgressSource = service::workingProgressTarget;
        progressRoutineRead = (target, agent, source) -> {
            HerService.QuoteScope attached = service.quoteScope();
            return attached != null && attached.target().equals(target) ? service.progressRoutineRunSource(attached, agent, source) : null;
        };
        historyRead = service::loadEarlier;
        manualLogin = new HerManualLogin(activity, ui, service::manualLoginConnection, this::currentManualLogin, this::render);
        liveBrowser = new HerLiveBrowser(activity, ui);
        this.openSelection = openSelection == null ? (machine, task) -> {
            if (machine.isEmpty()) service.stop();
            else if (task.isEmpty()) service.open(machine);
            else service.openSession(machine, task);
        } : openSelection;
        waitingDiscard = new HerWaitingDiscard(activity, ui, this::submitDiscard);
        otherWaiting = new HerOtherWaiting(activity, ui, service::discardOtherWaiting, service::refreshKept);
        conversationActions = new HerConversationActions(activity, ui, this::conversationScope, service::conversationCommand);
        sharing = new HerSharingConsent(activity, ui);
        deliveryPreview = new HerDeliveryPreview(activity, ui, service, () -> owner);
        deliveryThumbnails = new HerDeliveryThumbnails(ui);
        deliveryGallery = new HerDeliveryGallery(activity, ui, service, deliveryPreview);
        galleryScope = service::deliveryScope;
        ownPhotoThumbnails = new HerOwnPhotoThumbnails(ui);
        ownPhotoGallery = new HerOwnPhotos(activity, ui);
        ownPhotoAuthority = service::authenticatedOwnPhotos;
        environmentDetails = new HerEnvironment(activity, ui, service, this::draftFromWorkspace, deliveryPreview,
                connectorAuth, chatGptAuth, this::prepareRoutineReveal, skillArchivePicker);
        environmentDetails.setProgressSourceNavigation(new HerWorkspacePanel.ProgressSourceNavigation() {
            @Override public HerReplyDraft.Target current() { return progressOriginTarget(); }
            @Override public void reveal(HerReplyDraft.Target target, String agent, HerProgressOrigin.Origin source) {
                revealProgressOrigin(target, agent, source);
            }
            @Override public Runnable routine(HerReplyDraft.Target target, String agent, HerProgressOrigin.Origin source) {
                return prepareProgressRoutine(target, agent, source);
            }
        });
        root = ui.column();
        ui.pad(root, 18, 4, 18, 10);

        LinearLayout selections = ui.row();
        environment = addPicker(selections, t("Environment", "环境"), this::chooseMachine);
        ui.space(selections, 8);
        conversation = addPicker(selections, t("Conversation", "对话"), this::chooseConversation);
        ui.add(root, selections, MATCH, WRAP);
        ui.space(root, 6);
        LinearLayout actions = ui.row();
        newConversation = ui.action(t("New conversation", "新建对话"), false, this::newConversation);
        ui.flex(actions, newConversation);
        ui.space(actions, 8);
        environmentSettings = ui.action(t("Environment settings", "环境设置"), false,
                () -> environmentDetails.show(currentMachine(), sessionId, environmentState()));
        ui.flex(actions, environmentSettings);
        ui.add(root, actions, MATCH, WRAP);
        ui.space(root, 6);
        ui.add(root, ui.action(t("Manage Her environments", "管理 Her 环境"), false, manageEnvironments), MATCH, WRAP);
        manageConversation = ui.action(t("Conversation actions", "对话操作"), false,
                () -> conversationActions.manage(currentRecord(), reachableCurrentMachine()));
        manageConversation.setVisibility(View.GONE);
        ui.add(root, manageConversation, MATCH, WRAP);
        ui.add(root, otherWaiting.entry(), MATCH, WRAP);
        status = ui.text("", 13, MUTED, false);
        ui.pad(status, 4, 3, 4, 8);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.add(root, status, MATCH, WRAP);
        discardQueued = ui.action(t("Discard queued conversation", "丢弃排队中的对话"), false, this::reviewQueuedDiscard);
        discardQueued.setVisibility(View.GONE);
        ui.add(root, discardQueued, MATCH, WRAP);
        modelSetup = ui.action(t("Set up a model", "配置 Her 模型"), true,
                () -> environmentDetails.showModelSetup(currentMachine(), sessionId, environmentState()));
        modelSetup.setVisibility(View.GONE);
        ui.add(root, modelSetup, MATCH, WRAP);

        LinearLayout history = ui.column();
        earlier = ui.action(t("Load earlier messages", "加载更早消息"), false, service::loadEarlier);
        ui.add(history, earlier, MATCH, WRAP);
        queuedMessage = ui.card(BLUE_LIGHT, FAINT, 13);
        queuedMessage.setVisibility(View.GONE);
        ui.add(history, queuedMessage, MATCH, WRAP);
        transcript = ui.column();
        ui.add(history, transcript, MATCH, WRAP);
        workingLine = new HerWorkingLine(activity, ui);
        ui.add(history, workingLine.view(), WRAP, WRAP);
        historyView = new SessionLatest(activity, ui, history, this::readEarlierInView);
        scroll = historyView.scroll();
        quoteNavigation = new HerQuoteNavigation(ui, scroll, this::quoteTarget, () -> state.optBoolean("hasEarlier"),
                message -> Toast.makeText(activity, message, Toast.LENGTH_SHORT).show());
        deliveryNavigation = new HerDeliveryNavigation(this::deliveryTranscript, service::loadEarlier,
                environmentDetails::dismiss, this::revealDeliveredRow, () -> {
                    render();
                    Toast.makeText(activity, t("Could not locate the original message. Try loading earlier messages.",
                            "未找到原消息。请尝试加载更早消息。"), Toast.LENGTH_SHORT).show();
                });
        environmentDetails.setDeliveryRevealTarget(deliveryNavigation::show);
        ui.flex(root, historyView);
        unreadEnvironment = ui.row();
        ui.pad(unreadEnvironment, 0, 4, 0, 0);
        unreadEnvironment.setVisibility(View.GONE);
        ui.add(root, unreadEnvironment, MATCH, WRAP);
        quoteBar = ui.column();
        quoteBar.setVisibility(View.GONE);
        ui.add(root, quoteBar, MATCH, WRAP);
        attachments = new HerComposerAttachments(activity, ui, composerPicker, this::render, message -> {
            error = message;
            render();
        });
        ui.add(root, attachments.bar(), MATCH, WRAP);
        reply = ui.row();
        ui.pad(reply, 0, 8, 0, 0);
        ui.add(reply, attachments.addButton(), WRAP, WRAP);
        ui.space(reply, 6);
        composer = ui.input(t("Message Her…", "给 Her 发消息…"), true);
        composer.setMaxLines(4);
        attachments.bindPaste(composer);
        attachments.setConnectorOption(this::composerConnectorOption);
        ui.flex(reply, composer);
        ui.space(reply, 8);
        send = ui.action(t("Send", "发送"), true, this::send);
        ui.add(reply, send, WRAP, WRAP);
        ui.add(root, reply, MATCH, WRAP);

        approvalBar = ui.card(SURFACE, FAINT, 13);
        approvalLabel = ui.text("", 14, INK, true);
        approvalLabel.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.add(approvalBar, approvalLabel, MATCH, WRAP);
        ui.space(approvalBar, 4);
        approvalReview = ui.action(t("Review request", "审核请求"), false, this::reviewApproval);
        ui.add(approvalBar, approvalReview, MATCH, WRAP);
        approvalBar.setVisibility(View.GONE);
        ui.add(root, approvalBar, MATCH, WRAP);
    }

    LinearLayout view() { return root; }

    String selectedMachineId() { return shown && currentMachine() != null ? machineId : ""; }

    String selectedConversationId() { return sessionId; }

    void setCodingQuickAnswer(CodingAnswer submitter) { answerCodingQuestion = submitter; }
    void setWorkOverview(Consumer<HerReplyDraft.Target> opener) { workOverview = opener; }
    void setConversationStarter(Consumer<String> starter) { startConversation = starter; }
    void setFamilyArchive(HerFamilyArchive archive) {
        familyArchive = archive;
        conversationActions.setFamilyArchive(archive, () -> shown && deliveryForeground);
    }

    void onFamilyArchiveResult(JSONObject result) {
        HerConversationActions.Scope scope = conversationScope();
        if (!shown || !deliveryForeground || !scope.valid() || scope.session().isEmpty()) return;
        for (String key : List.of("sessions", "failed")) {
            JSONArray rows = result.optJSONArray(key);
            for (int i = 0; rows != null && i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (exactSession(row, scope.machine(), scope.session())) {
                    service.refreshFamilyArchiveRecord(scope);
                    return;
                }
            }
        }
    }
    void setQueuedReader(QueuedReader reader) { queuedReader = reader; }
    void setQueuedDiscard(QueuedReader discard) { queuedDiscard = discard; }
    void setQueuedAttachmentReader(QueuedAttachmentReader reader) { queuedAttachmentReader = reader; }
    void setQueuedAttachmentPreview(ConversationMedia media) {
        if (queuedAttachmentPreview == media) return;
        dismissQueuedAttachment();
        queuedAttachmentPreview = media;
        renderedQueuedMessage = null;
        renderQueuedMessage(currentQueued(queued) ? queued : null);
    }
    void setManualLoginTransport(HerManualLogin.Transport transport) { manualLogin.setTransport(transport); }
    void setHistoryRead(HistoryRead reader) { historyRead = reader; }
    void setQuoteScope(Supplier<HerService.QuoteScope> source) { quoteScopeSource = source; }
    void setWorkingProgressTarget(Supplier<HerReplyDraft.Target> source) { workingProgressSource = source; }
    void setProgressRoutineRead(ProgressRoutineRead read) { progressRoutineRead = read; }
    void setComposerConnectorTransport(HerConnectors.Transport transport) {
        environmentDetails.setComposerConnectorTransport(transport);
    }
    void setComposerAttachmentScope(Supplier<HerService.AttachmentScope> source) { attachmentScopeSource = source; }

    void setDeliveryGallery(HerDeliveryGallery gallery, BiFunction<String, String, HerService.DeliveryScope> scope) {
        deliveryGallery.close();
        deliveryGallery = gallery;
        galleryScope = scope;
    }

    void setOwnPhotoAuthority(BiPredicate<HerReplyDraft.Target, JSONObject> authority) {
        ownPhotoAuthority = authority;
    }

    void setOwnPhotoGallery(HerOwnPhotos gallery) {
        ownPhotoGallery.close();
        ownPhotoGallery = gallery;
    }

    void setKeptMainReader(HerService.KeptMainReader reader) { service.setKeptMainReader(reader); }

    boolean matchesAuthTarget(HerChatGptAuth.Target target) {
        return !owner.isEmpty() && !device.isEmpty() && !machineId.isEmpty()
                && owner.equals(target.owner()) && device.equals(target.device())
                && machineId.equals(target.machine()) && sessionId.equals(target.herSelection())
                && currentMachine() != null;
    }

    void show(JSONObject world) {
        boolean resume = !shown;
        shown = true;
        readWorld(world);
        if (resume) {
            scrollToTail = true;
            chooseDefaultMachine();
            openCurrent();
        } else {
            refreshWorldSelection();
        }
        render();
    }

    void showSession(JSONObject world, String machine, String session) {
        boolean resume = !shown;
        shown = true;
        readWorld(world);
        if (discardedQueued.contains(new HerConversationActions.Scope(owner, device, machine, session))) session = "";
        if (machine(machine) == null) {
            chooseDefaultMachine();
            if (resume) openCurrent();
            error = t("Her is unavailable on the machine for this conversation.",
                    "这段对话所在机器上的 Her 当前不可用。");
        } else if (resume || !machine.equals(machineId) || !session.equals(sessionId)) {
            saveDraft();
            machineId = machine;
            sessionId = session;
            selectedArchive = null;
            openCurrent();
        }
        render();
    }

    void rememberQueuedSession(JSONObject world, JSONObject session) {
        if (!queuedRow(session)) return;
        readWorld(world);
        String machine = session.optString("machineId");
        String id = session.optString("sessionId");
        if (machine(machine) != null && trustedQueuedProfile()
                && !discardedQueued.contains(new HerConversationActions.Scope(owner, device, machine, id))
                && sessions.stream().noneMatch(row -> exactSession(row, machine, id))) created.put(id, session);
    }

    void updateWorld(JSONObject world) {
        String previousOwner = owner, previousDevice = device, previousMachine = machineId;
        JSONObject previous = currentMachine();
        readWorld(world);
        chatGptAuth.invalidate();
        if (!shown) return;
        refreshWorldSelection();
        JSONObject selected = currentMachine();
        if (previous != null && selected != null && owner.equals(previousOwner) && device.equals(previousDevice)
                && machineId.equals(previousMachine) && !object(previous, "her").optBoolean("modelReady")
                && object(selected, "her").optBoolean("modelReady")) service.onModelReady(machineId);
        String next = world.optString("herKeptVersion");
        if (!next.isEmpty() && !next.equals(keptVersion)) {
            keptVersion = next;
            service.refreshKept();
        }
        render();
    }

    void hide() {
        if (!shown) return;
        saveDraft();
        shown = false;
        if (familyArchive != null) familyArchive.dismissReview();
        suspendQueued();
        ++progressRevealVersion;
        sharing.dismiss();
        dismissApproval();
        liveBrowser.dismiss();
        workingLine.clear();
        waitingDiscard.update(Map.of());
        otherWaiting.update(null);
        deliveryNavigation.cancel();
        attachments.dismissOptions();
        attachments.update(null, false);
        quickAnswers.clear();
        manualLogin.reset();
        conversationActions.dismiss();
        dismissMachinePicker();
        if (dialog != null) dialog.dismiss();
        dismissQuoteDialog();
        environmentDetails.dismiss();
        dismissPhotoViewers();
        deliveryPreview.dismiss();
        service.stop();
    }

    @Override public void close() {
        hide();
        attachments.close();
        deliveryThumbnails.close();
        deliveryGallery.close();
        ownPhotoThumbnails.close();
        ownPhotoGallery.close();
        deliveryPreview.close();
        service.close();
    }

    void deliveryDestination(Uri destination) { deliveryPreview.destination(destination); }
    void onDeliveryForeground() {
        deliveryForeground = true;
        environmentDetails.onModelKeyForeground();
        readQueued();
        if (shown) render();
    }

    void onDeliveryShareBackground() {
        deliveryForeground = false;
        liveBrowser.dismiss();
        environmentDetails.onModelKeyBackground();
        suspendQueued();
        ++progressRevealVersion;
        workingLine.clear();
        attachments.dismissOptions();
        environmentDetails.dismissConversationProgress();
        ownerText.dismiss();
        dismissPhotoViewers();
        deliveryPreview.cancelShare();
    }

    boolean skillArchivePickerPending() { return environmentDetails.skillArchivePickerPending(); }

    boolean composerAttachmentPickerPending() { return attachments.pickerPending(); }

    void onComposerAttachmentsResult(Intent data) {
        HerService.AttachmentScope scope = attachmentScope();
        boolean accepted = writableAttachments(scope);
        attachments.update(scope == null ? null : scope.target(), accepted, scope != null && !scope.online());
        attachments.receive(accepted ? data : null);
    }

    void onSkillArchiveResult(Uri uri) { environmentDetails.onSkillArchiveResult(uri); }

    void onSkillArchiveBackground() { environmentDetails.onSkillArchiveBackground(); }

    void resetDeliveryPreview() {
        dismissPhotoViewers();
        ownPhotoBlocks.clear();
        deliveryPreview.reset();
    }

    private void dismissPhotoViewers() {
        deliveryThumbnails.invalidate();
        deliveryGallery.dismiss();
        ownPhotoThumbnails.invalidate();
        ownPhotoGallery.dismiss();
        currentOwnPhotoProof = null;
        service.clearKeptMainForDisplay();
    }

    @Override public void onHerState(JSONObject next) {
        if (shown && queued == null && machineId.equals(next.optString("machineId"))
                && sessionId.equals(next.optString("sessionId"))) {
            state = next;
            render();
        }
    }

    @Override public void onHerError(String operation, String message) {
        if ("createConversation".equals(operation)) creatingOn = "";
        if (!shown) return;
        error = message;
        render();
    }

    @Override public void onHerCreated(JSONObject response) {
        JSONObject entry = response.optJSONObject("session");
        String origin = creatingOn;
        creatingOn = "";
        if (entry == null || entry.optString("sessionId").isEmpty()) return;
        String id = entry.optString("sessionId");
        created.put(id, entry);
        creationDraft = "";
        if (!shown || !origin.equals(machineId)) return;
        if (sessions.stream().noneMatch(row -> id.equals(row.optString("sessionId")))) sessions.add(0, entry);
        select(machineId, id);
    }

    private void readWorld(JSONObject world) {
        workspace = world;
        JSONObject status = world.optJSONObject("status");
        if (status != null) {
            String next = status.optBoolean("signedOut") || status.optBoolean("removed")
                    ? "" : status.optString("ownerId");
            String nextDevice = next.isEmpty() || status.optBoolean("machineOnly") || !status.optBoolean("initialized")
                    ? "" : status.optString("deviceKeyId");
            if (!owner.equals(next) || !device.equals(nextDevice)) {
                ++progressRevealVersion;
                owner = next;
                device = nextDevice;
                queuedHandler.removeCallbacks(queuedRetry);
                queued = null;
                discardedQueued.clear();
                dismissQueuedDiscard();
                dismissQueuedAttachment();
                dismissMachinePicker();
                manualLogin.reset();
                sharing.dismiss();
                dismissApproval();
                liveBrowser.dismiss();
                workingLine.clear();
                dismissQuoteDialog();
                waitingDiscard.update(Map.of());
                otherWaiting.update(null);
                deliveryNavigation.cancel();
                attachments.dismissOptions();
                attachments.update(null, false);
                conversationActions.dismiss();
                environmentDetails.dismiss();
                resetDeliveryPreview();
                service.reset();
                state = new JSONObject();
                selectedArchive = null;
                machineId = sessionId = error = creationDraft = creatingOn = keptVersion = "";
                drafts.clear();
                quoteDrafts.clear();
                quoteAttempts.clear();
                sendingQuotes.clear();
                sendingAttachments.clear();
                created.clear();
                chosenQuestions.clear();
                quickAnswers.clear();
                composer.setText("");
            }
            if (service.setConnectorWorkspace(next, device)) environmentDetails.dismiss();
        }
        machines = objects(world.optJSONArray("machines"));
        machines.removeIf(m -> {
            JSONObject her = object(m, "her");
            return !her.optBoolean("enabled") || m.optString("machineId").isEmpty()
                    || !her.optString("unsupported").isEmpty();
        });
        machines.sort(Comparator.comparing(this::machineName, String.CASE_INSENSITIVE_ORDER));
        sessions = objects(world.optJSONArray("sessions"));
        sessions.removeIf(s -> !herRow(s) || discardedQueued.contains(new HerConversationActions.Scope(
                owner, device, s.optString("machineId"), s.optString("sessionId"))));
        for (JSONObject session : sessions) created.remove(session.optString("sessionId"));
        sessions.addAll(created.values());
        sessions.sort(Comparator.comparing((JSONObject s) -> s.optString("updatedAt")).reversed());
        JSONObject record = state.optJSONObject("taskRecord");
        String id = record == null ? sessionId : record.optString("sessionId");
        if (!id.isEmpty()) {
            for (JSONObject row : sessions) {
                if (id.equals(row.optString("sessionId")) && machineId.equals(row.optString("machineId"))) {
                    service.observeConversation(row);
                    break;
                }
            }
        }
    }

    private void refreshWorldSelection() {
        if (currentMachine() != null) {
            if (queued == null && queuedSessionForCurrent()) openCurrent();
            return;
        }
        if (machineId.isEmpty() && machines.isEmpty()) return;
        saveDraft();
        machineId = sessionId = "";
        selectedArchive = null;
        chooseDefaultMachine();
        openCurrent();
    }

    private void chooseDefaultMachine() {
        if (currentMachine() != null) return;
        machineId = sessionId = "";
        if (machines.isEmpty()) return;
        for (JSONObject item : machines) {
            if (reachable(item) && object(item, "her").optBoolean("running")) {
                machineId = item.optString("machineId");
                return;
            }
        }
        machineId = machines.get(0).optString("machineId");
    }

    private void select(String machine, String session) { select(machine, session, null); }

    private void select(String machine, String session, JSONObject archive) {
        if (machineId.equals(machine) && sessionId.equals(session)) return;
        saveDraft();
        machineId = machine;
        sessionId = session;
        selectedArchive = archive;
        openCurrent();
        render();
    }

    private void openCurrent() {
        ++progressRevealVersion;
        if (familyArchive != null) familyArchive.dismissReview();
        dismissMachinePicker();
        chatGptAuth.invalidate();
        manualLogin.reset();
        sharing.dismiss();
        dismissQuoteDialog();
        dismissApproval();
        liveBrowser.dismiss();
        workingLine.clear();
        waitingDiscard.update(Map.of());
        otherWaiting.update(null);
        deliveryNavigation.cancel();
        attachments.dismissOptions();
        attachments.update(null, false);
        conversationActions.dismiss();
        environmentDetails.dismiss();
        dismissPhotoViewers();
        ownPhotoBlocks.clear();
        deliveryPreview.selectionChanged(machineId, sessionId);
        state = new JSONObject();
        quickAnswers.clear();
        error = "";
        scrollToTail = true;
        composer.setText(drafts.getOrDefault(draftKey(), ""));
        queuedHandler.removeCallbacks(queuedRetry);
        dismissQueuedDiscard();
        dismissQueuedAttachment();
        HerConversationActions.Scope current = new HerConversationActions.Scope(owner, device, machineId, sessionId);
        if (trustedQueuedProfile() && (queuedSessionForCurrent() || queued != null && current.equals(queued.scope))) {
            queued = new QueuedConversation(current);
            service.stop();
            readQueued();
        } else {
            queued = null;
            openSelection.accept(machineId, sessionId);
        }
    }

    private boolean trustedQueuedProfile() {
        JSONObject status = workspace.optJSONObject("status");
        return status != null && status.optBoolean("initialized") && !status.optBoolean("signedOut")
                && !status.optBoolean("removed") && !status.optBoolean("machineOnly")
                && !owner.isEmpty() && !device.isEmpty()
                && owner.equals(status.optString("ownerId")) && device.equals(status.optString("deviceKeyId"));
    }

    private boolean queuedSessionForCurrent() {
        return sessions.stream().anyMatch(row -> exactSession(row, machineId, sessionId) && queuedRow(row));
    }

    private static boolean exactSession(JSONObject row, String machine, String id) {
        return row != null && id.equals(row.opt("sessionId")) && machine.equals(row.opt("machineId"));
    }

    private static boolean herRow(JSONObject row) {
        return row != null && ("her".equals(row.optString("agent"))
                || "her".equals(object(row, "modelSelection").optString("instanceId")));
    }

    private static boolean queuedRow(JSONObject row) {
        return scopedHerRow(row) && Boolean.TRUE.equals(row.opt("offlineQueued")) &&
                ("SESSION_STATUS_QUEUED".equals(row.opt("status")) || "SESSION_STATUS_CRASHED".equals(row.opt("status")));
    }

    private static boolean scopedHerRow(JSONObject row) {
        return HerStartTargets.her(row) && "scratch".equals(row.opt("projectId")) &&
                row.opt("sessionId") instanceof String id && QUEUED_SESSION_ID.matcher(id).matches();
    }

    private boolean currentQueued(QueuedConversation selection) {
        return selection != null && queued == selection && shown && deliveryForeground && trustedQueuedProfile()
                && selection.scope.owner().equals(owner) && selection.scope.device().equals(device)
                && selection.scope.machine().equals(machineId) && selection.scope.session().equals(sessionId)
                && currentMachine() != null;
    }

    private void suspendQueued() {
        queuedHandler.removeCallbacks(queuedRetry);
        dismissQueuedDiscard();
        dismissQueuedAttachment();
        if (queued != null) queued = new QueuedConversation(queued.scope);
        renderQueuedMessage(null);
    }

    private void readQueued() { readQueued(false); }

    private void readQueued(boolean force) {
        QueuedConversation selection = queued;
        if (!currentQueued(selection) || selection.reading || selection.discarding || selection.terminal && !force) return;
        queuedHandler.removeCallbacks(queuedRetry);
        selection.reading = true;
        int read = ++selection.readNumber;
        queuedReader.read(selection.scope, response -> {
            if (!currentQueued(selection) || !selection.reading || selection.readNumber != read) return;
            selection.reading = false;
            if (selection.discarding) return;
            JSONObject row = response == null ? null : response.optJSONObject("session");
            if (exactSession(row, machineId, sessionId) && queuedRow(row)) {
                QueuedPreview preview = queuedPreview(response.optJSONObject("pending"));
                if (preview != null && !preview.equals(selection.preview)) {
                    dismissQueuedAttachment();
                    selection.preview = preview;
                }
                selection.terminal = "SESSION_STATUS_CRASHED".equals(row.optString("status"));
            } else if (scopedHerRow(row) && machineId.equals(row.opt("machineId")) &&
                    !sessionId.equals(row.opt("sessionId"))
                    && (!row.has("offlineQueued") || Boolean.FALSE.equals(row.opt("offlineQueued")))
                    && !HerConversationActions.archived(row)) {
                String canonical = row.optString("sessionId");
                created.remove(sessionId);
                sessions.removeIf(old -> exactSession(old, machineId, sessionId));
                if (sessions.stream().noneMatch(old -> exactSession(old, machineId, canonical))) {
                    created.put(canonical, row);
                    sessions.add(0, row);
                }
                select(machineId, canonical);
                return;
            }
            if (!selection.terminal) {
                queuedHandler.postDelayed(queuedRetry, 1_000L << Math.min(selection.attempts, 3));
            }
            selection.attempts = Math.min(selection.attempts + 1, 4);
            render();
        });
    }

    private void reviewQueuedDiscard() {
        QueuedConversation selection = queued;
        if (!currentQueued(selection) || selection.preview == null || selection.discarding) return;
        dismissQueuedDiscard();
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(t("Discard this conversation?", "丢弃这段对话？"))
                .setMessage(t("Remove the saved first message and attachments from this phone and stop it from trying again. This does not recall work the computer already accepted.",
                        "从此手机移除保存的首条消息及附件，并停止重试。电脑已接收的任务无法撤回。"))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Discard", "丢弃"), (d, which) -> {
                    if (queuedDiscardDialog == d) discardQueued(selection);
                })
                .create();
        queuedDiscardDialog = dialog;
        dialog.setOnDismissListener(d -> { if (queuedDiscardDialog == dialog) queuedDiscardDialog = null; });
        dialog.show();
    }

    private void dismissQueuedDiscard() {
        AlertDialog dialog = queuedDiscardDialog;
        queuedDiscardDialog = null;
        if (dialog != null) dialog.dismiss();
    }

    private void discardQueued(QueuedConversation selection) {
        if (!currentQueued(selection) || selection.preview == null || selection.discarding) return;
        selection.discarding = true;
        dismissQueuedAttachment();
        queuedHandler.removeCallbacks(queuedRetry);
        render();
        queuedDiscard.read(selection.scope, response -> {
            if (!currentQueued(selection) || !selection.discarding) return;
            selection.discarding = false;
            if (response != null && Boolean.TRUE.equals(response.opt("discarded"))
                    && selection.scope.session().equals(response.optString("sessionId"))) {
                discardedQueued.add(selection.scope);
                created.remove(sessionId);
                sessions.removeIf(row -> exactSession(row, machineId, sessionId));
                select(machineId, "");
                return;
            }
            Toast.makeText(activity, t("Could not confirm that this conversation was discarded.",
                    "无法确认这段对话已丢弃。"), Toast.LENGTH_SHORT).show();
            render();
            readQueued(true);
        });
    }

    private static QueuedPreview queuedPreview(JSONObject value) {
        if (value == null) return null;
        Object rawText = value.opt("text");
        JSONArray refs = value.optJSONArray("attachments");
        if (!(rawText instanceof String text) || text.length() > (128 << 10)
                || text.getBytes(StandardCharsets.UTF_8).length > (128 << 10)
                || refs == null || refs.length() > 10) return null;
        List<QueuedAttachment> attachments = new ArrayList<>();
        for (int i = 0; i < refs.length(); i++) {
            JSONObject ref = refs.optJSONObject(i);
            String name = ref != null && ref.opt("name") instanceof String raw ? raw : "";
            if (name.trim().isEmpty() || name.length() > 180 || name.codePoints().anyMatch(Character::isISOControl)) return null;
            String mime = ref.opt("mimeType") instanceof String raw && raw.length() <= 192 ? raw : "";
            Object bytes = ref.opt("size");
            long size = bytes instanceof Integer || bytes instanceof Long ? ((Number) bytes).longValue() : 0;
            // Keep the original ordinal even if one attachment cannot be previewed.
            attachments.add(new QueuedAttachment(name, mime, size));
        }
        if (text.isEmpty() && attachments.isEmpty()) return null;
        return new QueuedPreview(text, List.copyOf(attachments));
    }

    private void renderQueuedMessage(QueuedConversation current) {
        QueuedPreview preview = current == null ? null : current.preview;
        if (preview == null) dismissQueuedAttachment();
        if (renderedQueue == current && Objects.equals(renderedQueuedMessage, preview)) return;
        renderedQueue = current;
        renderedQueuedMessage = preview;
        queuedMessage.removeAllViews();
        queuedMessage.setVisibility(preview == null ? View.GONE : View.VISIBLE);
        if (queuedMessage.getVisibility() != View.VISIBLE) return;
        ui.add(queuedMessage, ui.text(t("Queued on this phone", "已在此手机上排队"), 12, BLUE_INK, true), MATCH, WRAP);
        if (!preview.text().isEmpty()) {
            ui.space(queuedMessage, 5);
            String excerpt = HerOwnerText.excerpt(preview.text());
            TextView words = ui.text(excerpt == null ? preview.text() : excerpt, 15, INK, false);
            words.setTextIsSelectable(true);
            ui.add(queuedMessage, words, MATCH, WRAP);
            if (excerpt != null) {
                ui.add(queuedMessage, ownerText.action(preview.text(), () -> currentQueued(current) && current.preview == preview,
                        null, null, null, null), MATCH, WRAP);
            }
        }
        int count = preview.attachments().size();
        if (count != 0) {
            ui.space(queuedMessage, 5);
            ui.add(queuedMessage, ui.text(count == 1 ? t("1 attachment", "1 个附件")
                    : t(count + " attachments", count + " 个附件"), 13, MUTED, false), MATCH, WRAP);
        }
        for (int i = 0; i < count; i++) {
            QueuedAttachment attachment = preview.attachments().get(i);
            ui.space(queuedMessage, 4);
            ConversationMedia media = queuedAttachmentPreview;
            if (media == null || !attachment.previewable()) {
                ui.add(queuedMessage, ui.text(attachment.name(), 13, MUTED, false), MATCH, WRAP);
                continue;
            }
            int index = i;
            TextView action = ui.action(attachment.name(), BLUE_INK, SURFACE, FAINT, null);
            action.setTag("her-queued-attachment:" + index);
            action.setContentDescription(t("Preview attachment ", "预览附件 ") + attachment.name());
            ui.limit(action, 2);
            BooleanSupplier live = () -> queuedAttachmentPreview == media && currentQueued(current)
                    && current.preview == preview && !current.discarding && action.isAttachedToWindow() && action.isShown();
            action.setOnClickListener(v -> {
                if (!live.getAsBoolean()) return;
                QueuedAttachmentReader reader = queuedAttachmentReader;
                if (attachment.photo()) {
                    List<JSONObject> photos = new ArrayList<>();
                    List<Integer> indices = new ArrayList<>();
                    for (int ordinal = 0; ordinal < count; ordinal++) {
                        QueuedAttachment item = preview.attachments().get(ordinal);
                        if (!item.photo()) continue;
                        photos.add(item.ref());
                        indices.add(ordinal);
                    }
                    media.openQueuedImages(photos, indices.indexOf(index), live,
                            selected -> reader.read(current.scope, indices.get(selected)));
                } else {
                    media.openQueued(attachment.ref(), live, () -> reader.read(current.scope, index));
                }
            });
            ui.add(queuedMessage, action, MATCH, WRAP);
        }
    }

    private void dismissQueuedAttachment() {
        if (queuedAttachmentPreview != null) queuedAttachmentPreview.dismissQueued();
    }

    private void chooseMachine() {
        EnvironmentSelection from = environmentSelection();
        if (from == null || machines.size() < 2) return;
        List<String> available = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        int checked = -1;
        for (JSONObject item : machines) {
            String id = item.optString("machineId");
            if (id.equals(from.machine)) checked = available.size();
            available.add(id);
            long unread = unreadCount(item);
            String detail = reachable(item) ? t("Online", "在线") : t("Offline", "离线");
            if (unread > 0) detail += " · " + t(unread + " unread", unread + " 条未读");
            labels.add(machineName(item) + " · " + detail);
        }
        dismissMachinePicker();
        AlertDialog picker = new AlertDialog.Builder(activity).setTitle(t("Her environments", "Her 环境"))
                .setSingleChoiceItems(labels.toArray(new String[0]), checked, (d, index) -> {
                    if (machinePicker != d || !machinePicker.isShowing()) return;
                    d.dismiss();
                    openEnvironment(from, available.get(index));
                })
                .setNegativeButton(android.R.string.cancel, null).create();
        machinePicker = picker;
        picker.setOnDismissListener(d -> { if (machinePicker == d) machinePicker = null; });
        picker.show();
    }

    private void dismissMachinePicker() {
        AlertDialog picker = machinePicker;
        machinePicker = null;
        if (picker != null) picker.dismiss();
    }

    private record EnvironmentSelection(String owner, String device, String machine, String session) {}
    private record UnreadEnvironment(EnvironmentSelection from, String machine, String name, long unread) {}
    private record ComposerConnectorSelection(EnvironmentSelection route, String bot, String conversation, String nativeSession) {}

    private ComposerConnectorSelection composerConnectorSelection() {
        EnvironmentSelection route = environmentSelection();
        String bot = object(state, "bot").optString("id");
        String conversation = state.optString("conversation");
        if (route == null || bot.isEmpty() || !route.session().isEmpty() && conversation.isEmpty()
                || archivedConversation() || currentApproval() != null) return null;
        JSONObject her = object(currentMachine(), "her");
        if (reachableCurrentMachine() && her.optBoolean("running") && !her.optBoolean("modelReady")) return null;
        return new ComposerConnectorSelection(route, bot, conversation, nativeSession(state));
    }

    private Runnable composerConnectorOption() {
        ComposerConnectorSelection selected = composerConnectorSelection();
        if (selected == null || !deliveryForeground) return null;
        return () -> {
            if (!deliveryForeground || !selected.equals(composerConnectorSelection())
                    || !root.isAttachedToWindow() || !root.isShown()) return;
            InputMethodManager keyboard = activity.getSystemService(InputMethodManager.class);
            if (keyboard != null) keyboard.hideSoftInputFromWindow(composer.getWindowToken(), 0);
            composer.clearFocus();
            environmentDetails.showComposerConnectors(currentMachine(), state, () -> selected.equals(composerConnectorSelection()));
        };
    }

    private EnvironmentSelection environmentSelection() {
        JSONObject status = object(workspace, "status");
        if (!shown || owner.isEmpty() || device.isEmpty() || !owner.equals(status.optString("ownerId"))
                || !device.equals(status.optString("deviceKeyId")) || currentMachine() == null
                || !creatingOn.isEmpty() || state.optBoolean("changingConversation")) return null;
        return new EnvironmentSelection(owner, device, machineId, sessionId);
    }

    private void openEnvironment(EnvironmentSelection from, String machine) {
        if (!from.equals(environmentSelection()) || from.machine.equals(machine)
                || activity.isFinishing() || activity.isDestroyed() || !root.isShown()
                || !root.isAttachedToWindow()) return;
        if (machines.stream().filter(m -> machine.equals(m.optString("machineId"))).count() == 1) select(machine, "");
    }

    private static long unreadCount(JSONObject machine) {
        JSONObject her = object(machine, "her");
        Object count = her.opt("unread");
        if (!Boolean.TRUE.equals(her.opt("enabled")) || !(count instanceof Integer || count instanceof Long)) return 0;
        long total = ((Number) count).longValue();
        return total > 0 && total <= 0xffff_ffffL ? total : 0;
    }

    private UnreadEnvironment unreadEnvironment() {
        EnvironmentSelection from = environmentSelection();
        if (from == null || !from.session.isEmpty() || archivedConversation() || currentApproval() != null) return null;
        UnreadEnvironment next = null;
        for (JSONObject item : machines) {
            String id = item.optString("machineId");
            if (from.machine.equals(id)) continue;
            long unread = unreadCount(item);
            if (unread > (next == null ? 0 : next.unread)) next = new UnreadEnvironment(from, id, machineName(item), unread);
        }
        return next;
    }

    private void renderUnreadEnvironment() {
        UnreadEnvironment offer = unreadEnvironment();
        if (Objects.equals(offer, renderedUnreadEnvironment)) return;
        renderedUnreadEnvironment = offer;
        unreadEnvironment.removeAllViews();
        unreadEnvironment.setVisibility(offer == null ? View.GONE : View.VISIBLE);
        if (offer == null) return;
        String label = t(offer.unread + " unread on " + offer.name, offer.name + " 上有 " + offer.unread + " 条未读");
        TextView shortcut = ui.action(label, BLUE_INK, LIGHT, 0, null);
        shortcut.setOnClickListener(v -> {
            if (v.isAttachedToWindow() && v.isShown() && offer.equals(unreadEnvironment())) {
                openEnvironment(offer.from, offer.machine);
            }
        });
        ui.limit(shortcut, 1);
        ui.add(unreadEnvironment, shortcut, WRAP, WRAP);
    }

    private void chooseConversation() {
        if (machineId.isEmpty()) return;
        String machine = machineId;
        JSONObject confirmed = currentRecord();
        String confirmedId = confirmed == null ? "" : confirmed.optString("sessionId");
        List<JSONObject> rows = new ArrayList<>();
        for (JSONObject session : sessions) {
            if (machine.equals(session.optString("machineId")) && !session.optString("sessionId").isEmpty()
                    && !confirmedId.equals(session.optString("sessionId"))
                    && !HerConversationActions.archived(session)) {
                rows.add(session);
            }
        }
        if (confirmed != null && !HerConversationActions.archived(confirmed)) rows.add(0, confirmed);
        List<String> labels = new ArrayList<>();
        labels.add(t("Main conversation", "主对话"));
        for (JSONObject row : rows) labels.add(sessionName(row));
        labels.add(t("Archived conversations", "已归档对话"));
        showPicker(t("Her conversations", "Her 对话"), labels.toArray(new String[0]), index -> {
            if (index == labels.size() - 1) {
                conversationActions.archivedList(row -> select(machine, row.optString("sessionId"), row));
            } else select(machine, index == 0 ? "" : rows.get(index - 1).optString("sessionId"));
        });
    }

    private void showPicker(String title, String[] choices, IntConsumer selected) {
        dialog = new AlertDialog.Builder(activity).setTitle(title)
                .setItems(choices, (d, choice) -> selected.accept(choice))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void newConversation() {
        if (!canCreate()) return;
        if (startConversation != null) {
            startConversation.accept(machineId);
            return;
        }
        EditText first = ui.input(t("First message to Her…", "发给 Her 的第一条消息…"), true);
        first.setText(creationDraft);
        LinearLayout form = ui.column();
        ui.pad(form, 24, 8, 24, 0);
        ui.add(form, first, MATCH, WRAP);
        AlertDialog create = new AlertDialog.Builder(activity).setTitle(t("New conversation", "新建对话"))
                .setView(form).setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Start conversation", "开始对话"), null).create();
        dialog = create;
        create.show();
        create.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String text = first.getText().toString().trim();
            if (text.isEmpty()) {
                first.setError(t("Enter a first message.", "请输入第一条消息。"));
                return;
            }
            if (!canCreate()) return;
            creationDraft = text;
            SharingTarget target = sharingTarget();
            // Her inherits the machine's main conversation model when the server creates a new one.
            sharing.request("", () -> sharingCurrent(target) && canCreate() && create.isShowing()
                    && text.equals(first.getText().toString().trim()), () -> {
                        creatingOn = machineId;
                        error = "";
                        create.dismiss();
                        service.createConversation(text);
                        render();
                    });
        });
    }

    private void send() {
        String written = composer.getText().toString();
        String text = written.trim();
        if (attachments.busy()) return;
        SharingTarget target = sharingTarget();
        String key = draftKey();
        List<HerReplyDraft.Selection> quotes = quoteDrafts.getOrDefault(key, List.of());
        HerComposerAttachments.Batch batch = attachments.batch();
        if (batch != null) {
            HerService.AttachmentScope scope = attachmentScope();
            if (!writableAttachments(scope) || !attachmentReady(scope, batch.target(), quotes)
                    || sendingAttachments.contains(batch.target())) return;
            sharing.request(target.model, () -> sharingCurrent(target) && scope.equals(attachmentScope()) && writableAttachments(scope)
                    && quotes.equals(quoteDrafts.getOrDefault(key, List.of())) && written.equals(composer.getText().toString())
                    && attachments.current(batch) && !attachments.busy() && !sendingAttachments.contains(batch.target()),
                    () -> sendAttached(scope, key, batch, quotes, written));
            return;
        }
        if (!canSend()) return;
        if (!quotes.isEmpty()) {
            HerService.QuoteScope scope = quoteScope();
            if (scope == null || !scope.target().equals(quotes.get(0).target()) || sendingQuotes.contains(key)
                    || !HerReplyDraft.canSend(written, quotes)) return;
            sharing.request(target.model, () -> sharingCurrent(target) && scope.equals(quoteScope())
                    && quotes.equals(quoteDrafts.get(key)) && written.equals(composer.getText().toString())
                    && !sendingQuotes.contains(key) && attachments.batch() == null && !attachments.busy(),
                    () -> sendQuotedDraft(scope, key, quotes, written));
            return;
        }
        if (text.isEmpty()) return;
        HerService.QuoteScope exact = quoteScope();
        sharing.request(target.model, () -> sharingCurrent(target) && canSend()
                && Objects.equals(exact, quoteScope())
                && !quoteDrafts.containsKey(key) && attachments.batch() == null && !attachments.busy()
                && text.equals(composer.getText().toString().trim()), () -> sendDraft(exact, text));
    }

    private void sendAttached(HerService.AttachmentScope scope, String key, HerComposerAttachments.Batch batch,
                              List<HerReplyDraft.Selection> quotes, String written) {
        if (!attachments.current(batch) || !sendingAttachments.add(batch.target())) return;
        String text = HerReplyDraft.clean(written);
        String id = batch.messageId(text, quotes);
        attachments.sending(batch);
        error = "";
        HerService.SettingsResult complete = (receipt, failure) -> {
            sendingAttachments.remove(batch.target());
            boolean accepted = failure == null
                    && HerService.attachedReceipt(batch.target(), quotes, text, id, batch.items().size(), receipt);
            attachments.sendFinished(batch, accepted);
            HerService.AttachmentScope current = attachmentScope();
            if (!shown || !key.equals(draftKey()) || !matchesAttachmentScope(scope, owner, device, machineId, sessionId, state)
                    || current != null && !batch.target().equals(current.target())) return;
            if (accepted) {
                if (quotes.equals(quoteDrafts.getOrDefault(key, List.of()))) {
                    quoteDrafts.remove(key);
                    quoteAttempts.remove(key);
                }
                if (written.equals(composer.getText().toString())) {
                    composer.setText("");
                    drafts.remove(key);
                }
                scrollToTail = true;
            } else {
                error = scope.online()
                        ? t("Could not confirm this message. Your attachments are still in the draft.",
                            "无法确认消息是否已发送。附件仍保留在草稿中。")
                        : t("Could not queue this message. Your attachments are still in the draft.",
                            "未能将消息加入待发队列。附件仍保留在草稿中。");
            }
            render();
        };
        if (!service.sendAttached(scope, quotes, text, id, batch.wire(), complete)) complete.complete(null, "unavailable");
        render();
    }

    private void sendDraft(HerService.QuoteScope scope, String text) {
        error = "";
        scrollToTail = true;
        String id = service.sendText(scope, text);
        if (!id.isEmpty()) {
            composer.setText("");
            drafts.remove(draftKey());
        }
        render();
    }

    private void retryText(HerService.TextRefusal text) {
        HerService.QuoteScope scope = quoteScope();
        if (text != service.textRefusal(text.id(), scope)) return;
        SharingTarget sharingTarget = sharingTarget();
        sharing.request(sharingTarget.model, () -> sharingCurrent(sharingTarget) && scope.equals(quoteScope())
                && text == service.textRefusal(text.id(), scope), () -> {
                    if (service.retryText(scope, text)) {
                        error = "";
                        render();
                    }
                });
    }

    private void editText(HerService.TextRefusal text) {
        if (!service.editText(quoteScope(), text)) return;
        HerTextRecovery.restore(composer, text.text());
        saveDraft();
        error = "";
        render();
    }

    private HerService.QuoteScope quoteScope() {
        if (!shown || !canSend() || !reachableCurrentMachine() || !state.optBoolean("online")) return null;
        HerService.QuoteScope scope = quoteScopeSource.get();
        return scope != null && scope.target().equals(quoteTarget()) ? scope : null;
    }

    private HerReplyDraft.Target progressOriginTarget() {
        if (!shown || !deliveryForeground || !creatingOn.isEmpty() || !state.optBoolean("online")
                || state.optBoolean("loading") || !state.optString("error").isEmpty()
                || !conversationWritable() || !reachableCurrentMachine()) return null;
        HerReplyDraft.Target expected = quoteTarget();
        return expected != null && expected.equals(workingProgressSource.get()) ? expected : null;
    }

    private HerReplyDraft.Target workingProgressTarget() {
        if (currentApproval() != null) return null;
        JSONArray pending = object(object(state, "snapshot"), "active_task").optJSONArray("approvals");
        return pending == null || pending.length() == 0 ? progressOriginTarget() : null;
    }

    private boolean renderWorkingLine() {
        int priorVisibility = workingLine.view().getVisibility(), y = scroll.getScrollY();
        boolean tail = scrollToTail || historyView.nearEnd();
        HerReplyDraft.Target target = workingProgressTarget();
        JSONObject snapshot = object(state, "snapshot");
        boolean typing = target != null && !object(snapshot, "active_task").optString("task_id").isEmpty();
        if (target == null) workingLine.clear();
        else workingLine.update(target, typing, HerWorkingLine.agents(snapshot),
                () -> target.equals(workingProgressTarget()),
                agent -> openWorkingProgress(target, agent), () -> openWorkingProgress(target, ""));
        if (priorVisibility != workingLine.view().getVisibility()) historyView.restoreAfterChange(y, tail, null, 0);
        return typing;
    }

    private void openWorkingProgress(HerReplyDraft.Target target, String agent) {
        if (!target.equals(workingProgressTarget())) return;
        List<HerWorkingLine.Agent> active = HerWorkingLine.agents(object(state, "snapshot"));
        if (agent.isEmpty() ? active.size() < 2 : active.stream().noneMatch(row -> row.id().equals(agent))) return;
        environmentDetails.showConversationProgress(currentMachine(), sessionId, state, target, agent);
    }

    private boolean currentProgressOrigin(HerReplyDraft.Target target, String agent, HerProgressOrigin.Origin source) {
        return target.equals(progressOriginTarget()) && source.equals(
                HerProgressOrigin.resolve(object(state, "snapshot"), target.session(), agent));
    }

    private void revealProgressOrigin(HerReplyDraft.Target target, String agent, HerProgressOrigin.Origin source) {
        if (!currentProgressOrigin(target, agent, source)) return;
        environmentDetails.dismiss();
        render();
        int ticket = ++progressRevealVersion;
        scroll.post(() -> {
            if (ticket != progressRevealVersion || !scroll.isAttachedToWindow()) return;
            scroll.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
                @Override public boolean onPreDraw() {
                    scroll.getViewTreeObserver().removeOnPreDrawListener(this);
                    if (ticket != progressRevealVersion || !scroll.isAttachedToWindow() || !target.equals(renderedQuoteTarget)
                            || !currentProgressOrigin(target, agent, source)) return true;
                    View row = progressOriginRow(source);
                    if (row != null && row.isAttachedToWindow()) revealMessageRow(ui, scroll, row,
                            t("Message that started this work", "触发此工作的消息"));
                    return true;
                }
            });
            scroll.invalidate();
        });
    }

    private View progressOriginRow(HerProgressOrigin.Origin source) {
        int found = -1;
        for (int i = 0; i < rendered.size(); i++) {
            Line row = rendered.get(i);
            boolean matches = source.kind() == HerProgressOrigin.Kind.OWNER
                    ? "owner".equals(row.role()) && source.messageId().equals(row.id())
                    : row.routineSource() != null && row.routineSource().identifies(source.routine(), source.run());
            if (matches) {
                if (found != -1) return null;
                found = i;
            }
        }
        return found < 0 ? null : transcript.getChildAt(found);
    }

    private Runnable prepareProgressRoutine(HerReplyDraft.Target target, String agent, HerProgressOrigin.Origin source) {
        if (source.kind() != HerProgressOrigin.Kind.ROUTINE || source.routine().isEmpty() || source.run().isEmpty()
                || !target.task().isEmpty() || !target.conversation().isEmpty() || !Boolean.TRUE.equals(object(state, "bot").opt("default"))
                || !currentProgressOrigin(target, agent, source)) return null;
        HerWorkspacePanel.RoutineSourceRead attached = progressRoutineRead.bind(target, agent, source);
        if (attached == null) return null;
        HerWorkspacePanel.RoutineSourceRead verified = new HerWorkspacePanel.RoutineSourceRead() {
            @Override public boolean current() { return currentProgressOrigin(target, agent, source) && attached.current(); }
            @Override public void read(HerService.SettingsResult complete) {
                if (current()) attached.read(complete);
                else complete.complete(null, "unavailable");
            }
        };
        return () -> {
            if (!verified.current()) return;
            environmentDetails.dismiss();
            environmentDetails.showScheduledRun(currentMachine(), sessionId, environmentState(),
                    source.routine(), source.run(), source.text(), verified);
        };
    }

    private HerReplyDraft.Target quoteTarget() {
        if (!shown || currentMachine() == null) return null;
        HerReplyDraft.Target expected = new HerReplyDraft.Target(owner, device, machineId, sessionId,
                object(state, "bot").optString("id"), state.optString("conversation"), nativeSession(state));
        return expected.valid() ? expected : null;
    }

    private HerService.AttachmentScope attachmentScope() {
        if (!shown || currentMachine() == null || archivedConversation()) return null;
        HerService.AttachmentScope scope = attachmentScopeSource.get();
        return matchesAttachmentScope(scope, owner, device, machineId, sessionId, state) ? scope : null;
    }

    static boolean matchesAttachmentScope(HerService.AttachmentScope scope, String owner, String device, String machine,
                                          String task, JSONObject state) {
        if (scope == null) return false;
        HerReplyDraft.Target target = scope.target();
        String knownBot = object(state, "bot").optString("id"), knownNative = nativeSession(state);
        String knownRoute = state.optString("conversation");
        return target.valid() && owner.equals(target.owner()) && device.equals(target.device()) && machine.equals(target.machine())
                && task.equals(target.task()) && (knownBot.isEmpty() || knownBot.equals(target.bot()))
                && (knownNative.isEmpty() || knownNative.equals(target.session()))
                && (knownRoute.isEmpty() || knownRoute.equals(target.conversation()));
    }

    static boolean attachmentReady(HerService.AttachmentScope scope, HerReplyDraft.Target target,
                                   List<HerReplyDraft.Selection> quotes) {
        return scope != null && target.equals(scope.target())
                && (quotes.isEmpty() || scope.online() && quotes.stream().allMatch(pick -> target.equals(pick.target())));
    }

    private boolean writableAttachments(HerService.AttachmentScope scope) {
        if (scope == null) return false;
        if (scope.online()) return canSend();
        JSONObject machine = currentMachine();
        if (machine == null || state.optBoolean("changingConversation") || currentApproval() != null
                || reachable(machine) && !object(machine, "her").optBoolean("modelReady")) return false;
        if (sessionId.isEmpty()) return true;
        JSONObject record = currentRecord();
        if (record != null) return HerConversationActions.writable(record);
        for (JSONObject row : sessions) {
            if (sessionId.equals(row.optString("sessionId")) && machineId.equals(row.optString("machineId"))) {
                return HerConversationActions.writable(row);
            }
        }
        return false;
    }

    private void chooseQuote(Line line, String excerpt, boolean mark) {
        String key = draftKey();
        HerService.QuoteScope expected = quoteScope();
        if (line.quoteSource == null || expected == null || sendingQuotes.contains(key) || !rendered.contains(line)
                || dialog != null && dialog.isShowing() || quoteDialog != null && quoteDialog.isShowing()) return;
        HerReplyDraft.Selection selected = HerReplyDraft.selection(expected.target(), line.quoteSource, excerpt);
        if (selected == null) return;
        BooleanSupplier current = () -> key.equals(draftKey()) && expected.equals(quoteScope())
                && !sendingQuotes.contains(key) && rendered.contains(line);
        if (mark) quoteDialog = HerReplyDraft.markDialog(activity, ui, selected, current, pick -> keepQuote(key, pick));
        else if (current.getAsBoolean()) {
            keepQuote(key, selected);
            composer.requestFocus();
        }
    }

    private void keepQuote(String key, HerReplyDraft.Selection selected) {
        List<HerReplyDraft.Selection> previous = quoteDrafts.getOrDefault(key, List.of());
        List<HerReplyDraft.Selection> next = HerReplyDraft.adding(previous, selected);
        if (next == null) {
            error = !previous.isEmpty() && !selected.target().equals(previous.get(0).target())
                    ? t("Remove quotes from the previous conversation before adding new ones.", "请移除旧对话的引用后再添加新引用。")
                    : t("A message can contain up to 20 quotes.", "一条消息最多可包含 20 个引用。");
        } else {
            quoteDrafts.put(key, next);
            error = "";
        }
        render();
    }

    private void dismissQuoteDialog() {
        ownerText.dismiss();
        if (quoteDialog != null) quoteDialog.dismiss();
        quoteDialog = null;
    }

    private void sendQuotedDraft(HerService.QuoteScope scope, String key, List<HerReplyDraft.Selection> quotes, String written) {
        HerReplyDraft.Attempt sent = HerReplyDraft.Attempt.forSend(quoteAttempts.get(key), quotes, written);
        quoteAttempts.put(key, sent);
        sendingQuotes.add(key);
        error = "";
        if (!service.sendQuoted(scope, sent, (receipt, failure) -> finishQuotedDraft(key, sent, failure == null))) {
            finishQuotedDraft(key, sent, false);
        }
        render();
    }

    private void finishQuotedDraft(String key, HerReplyDraft.Attempt sent, boolean confirmed) {
        if (quoteAttempts.get(key) != sent) return;
        sendingQuotes.remove(key);
        boolean here = key.equals(draftKey());
        if (confirmed) {
            quoteAttempts.remove(key);
            if (sent.quotes().equals(quoteDrafts.get(key))) {
                String current = here ? composer.getText().toString() : drafts.get(key);
                if (sent.written().equals(current)) {
                    quoteDrafts.remove(key);
                    drafts.remove(key);
                    if (here) composer.setText("");
                }
            }
            if (here) scrollToTail = true;
        } else if (here && shown) {
            error = t("Could not confirm this reply. Your draft is still here.", "无法确认回复是否已发送。草稿仍保留在这里。");
        }
        if (here && shown) render();
    }

    private record QuotePresentation(List<HerReplyDraft.Selection> quotes, boolean ready, boolean sending) {}

    private boolean renderQuote() {
        String key = draftKey();
        List<HerReplyDraft.Selection> quotes = quoteDrafts.getOrDefault(key, List.of());
        HerService.QuoteScope scope = quotes.isEmpty() ? null : quoteScope();
        boolean ready = scope != null && quotes.get(0).target().equals(scope.target());
        boolean pending = sendingQuotes.contains(key);
        QuotePresentation next = new QuotePresentation(quotes, ready, pending);
        if (!next.equals(quotePresentation)) {
            quotePresentation = next;
            quoteBar.removeAllViews();
            quoteBar.setVisibility(quotes.isEmpty() ? View.GONE : View.VISIBLE);
            if (!quotes.isEmpty()) {
                LinearLayout chips = ui.column();
                BooleanSupplier current = () -> key.equals(draftKey()) && quotes.equals(quoteDrafts.get(key))
                        && !sendingQuotes.contains(key);
                for (HerReplyDraft.Selection pick : quotes) {
                    Runnable edit = ready && !pending && pick.quote().mark() ? () -> {
                        if (quoteDialog != null && quoteDialog.isShowing()) return;
                        quoteDialog = HerReplyDraft.markDialog(activity, ui, pick,
                                () -> current.getAsBoolean() && scope.equals(quoteScope()), updated -> keepQuote(key, updated));
                    } : null;
                    ui.add(chips, HerReplyDraft.chip(ui, pick.quote(), !pending, edit, () -> {
                        if (!current.getAsBoolean()) return;
                        List<HerReplyDraft.Selection> remaining = new ArrayList<>(quotes);
                        remaining.remove(pick);
                        if (remaining.isEmpty()) quoteDrafts.remove(key);
                        else quoteDrafts.put(key, List.copyOf(remaining));
                        quoteAttempts.remove(key);
                        render();
                    }), MATCH, WRAP);
                }
                if (quotes.size() == 1) ui.add(quoteBar, chips, MATCH, WRAP);
                else ui.add(quoteBar, ui.scroll(chips), MATCH, 126);
                if (pending || !ready) ui.add(quoteBar, ui.text(pending
                        ? t("Sending reply…", "正在发送回复…")
                        : t("This quote can only be sent in its connected conversation.", "此引用只能在其原对话连接后发送。"),
                        13, MUTED, false), MATCH, WRAP);
            }
        }
        return quotes.isEmpty() || ready && !pending;
    }

    private void render() {
        JSONObject machine = currentMachine();
        JSONObject her = machine == null ? new JSONObject() : object(machine, "her");
        QueuedConversation queuedView = currentQueued(queued) ? queued : null;
        environment.setText(machine == null ? "—" : machineName(machine));
        conversation.setText(sessionId.isEmpty() ? t("Main conversation", "主对话") : currentSessionName());
        enable(environment, machines.size() > 1 && environmentSelection() != null);
        enable(conversation, creatingOn.isEmpty() && machine != null);
        manageConversation.setVisibility(currentRecord() == null ? View.GONE : View.VISIBLE);
        enable(manageConversation, reachableCurrentMachine() && !state.optBoolean("changingConversation"));
        enable(newConversation, canCreate());
        enable(environmentSettings, queued == null && creatingOn.isEmpty() && machine != null);
        environmentDetails.update(machine, sessionId, environmentState());
        boolean needsSetup = queued == null && machine != null && reachable(machine) && her.optBoolean("running")
                && !her.optBoolean("modelReady") && !archivedConversation()
                && HerEnvironment.supports(her, HerService.EnvironmentRead.MODELS.method);
        modelSetup.setVisibility(needsSetup ? View.VISIBLE : View.GONE);
        renderApproval();
        boolean typing = renderWorkingLine();
        renderUnreadEnvironment();
        boolean writable = canSend();
        HerService.AttachmentScope attachmentScope = attachmentScope();
        boolean attachmentWritable = writableAttachments(attachmentScope);
        boolean offlineAttachments = attachmentScope != null && !attachmentScope.online();
        attachments.update(attachmentScope == null ? null : attachmentScope.target(), attachmentWritable, offlineAttachments);
        attachments.refreshOptions();
        HerComposerAttachments.Batch attachmentBatch = attachments.batch();
        boolean quoteReady = renderQuote();
        boolean ready = attachmentBatch == null ? writable : attachmentWritable && !sendingAttachments.contains(attachmentBatch.target())
                && attachmentReady(attachmentScope, attachmentBatch.target(), quoteDrafts.getOrDefault(draftKey(), List.of()));
        send.setText(attachmentBatch != null && offlineAttachments ? t("Queue", "加入待发") : t("Send", "发送"));
        enable(send, quoteReady && ready && !attachments.busy());
        composer.setEnabled(writable || attachmentWritable && attachmentBatch != null);
        discardQueued.setVisibility(queuedView != null && queuedView.preview != null ? View.VISIBLE : View.GONE);
        enable(discardQueued, queuedView != null && !queuedView.discarding);
        status.setTextColor(ui.color(error.isEmpty() && (queuedView == null || !queuedView.terminal) ? MUTED : RED));
        if (machine == null) status.setText(t("Her is not enabled on a machine", "尚未在任何机器上启用 Her"));
        else if (queuedView != null && queuedView.discarding) status.setText(t("Discarding queued conversation…", "正在丢弃排队中的对话…"));
        else if (queuedView != null && queuedView.terminal) status.setText(t("The first message could not be sent.", "首条消息未能发送。"));
        else if (queued != null && reachable(machine)) status.setText(t("Waiting for this queued conversation to start.", "正在等待排队中的对话开始。"));
        else if (queued != null) status.setText(t("Waiting for " + machineName(machine) + " to come back online.",
                "正在等待 " + machineName(machine) + " 恢复连接。"));
        else if (!error.isEmpty()) status.setText(error);
        else if (!creatingOn.isEmpty()) status.setText(t("Starting conversation…", "正在创建对话…"));
        else if (state.optBoolean("changingConversation")) status.setText(t("Saving conversation…", "正在保存对话…"));
        else if (archivedConversation()) status.setText(t("Archived conversation · Read only", "已归档对话 · 只读"));
        else if (!reachable(machine)) status.setText(t("Machine offline · Showing saved messages", "机器离线 · 显示已保存消息"));
        else if (!her.optString("error").isEmpty() && !her.optBoolean("running")) status.setText(her.optString("error"));
        else if (!her.optBoolean("running")) status.setText(t("Her is starting on this machine…", "Her 正在此机器上启动…"));
        else if (!her.optBoolean("modelReady")) status.setText(needsSetup
                ? t("Her needs a model before you can chat.", "为 Her 配置模型后，即可开始对话。")
                : t("Set up a model for Her on the execution machine.", "请在执行机器上为 Her 配置模型。"));
        else if (state.optBoolean("loading") || state.length() == 0) status.setText(t("Loading conversation…", "正在加载对话…"));
        else if (!state.optString("error").isEmpty()) status.setText(state.optString("error"));
        else if (!state.optBoolean("online")) status.setText(t("Connecting to Her…", "正在连接 Her…"));
        else if (typing) status.setText(t("Her is working…", "Her 正在处理…"));
        else status.setText(t("Connected to Her", "已连接 Her"));

        boolean paging = state.optBoolean("paging");
        earlier.setVisibility(state.optBoolean("hasEarlier") || paging ? View.VISIBLE : View.GONE);
        earlier.setText(paging ? t("Loading earlier messages…", "正在加载更早消息…")
                : t("Load earlier messages", "加载更早消息"));
        enable(earlier, !paging);
        HerReplyDraft.Target quoteTarget = quoteTarget();
        Earlier offer = earlierOffer(quoteTarget);
        if (!Objects.equals(offeredEarlier, offer)) {
            offeredEarlier = offer;
            earlierGeneration++;
            historyView.checkShortPageAgain();
        }
        historyView.earlierPage(earlierGeneration, offer != null && !paging && !deliveryNavigation.searchingFor(quoteTarget));
        renderQueuedMessage(queuedView);
        historyView.showLatest(queued == null && !archivedConversation());
        HerReplyDraft.Target pictureTarget = currentPhotoTarget(quoteTarget);
        boolean livePhotos = hasOwnPhotoTranscript(pictureTarget);
        HerService.KeptMainDisplay keptPhotos = service.keptMainForDisplay(
                deliveryForeground && !livePhotos && !state.optBoolean("online") ? pictureTarget : null,
                state.optJSONObject("snapshot"), this::render);
        Object ownPhotoProof = livePhotos ? LIVE_OWN_PHOTOS : keptPhotos;
        List<Line> lines = transcriptRows(state, quoteTarget == null ? List.of() : objects(workspace.optJSONArray("sessions")),
                livePhotos ? (id, blocks) -> ownPhotos(blocks)
                        : keptPhotos == null ? null : (id, original) -> matchedKeptPhotos(original, keptPhotos.content(id)),
                livePhotos);
        if (lines.isEmpty() && machine != null && !state.optBoolean("loading") && state.optBoolean("online")) {
            lines.add(new Line("empty", "", t("No messages yet", "暂无消息")));
        }
        Line question = openQuestion(state, lines);
        String answerable = !conversationWritable() || question == null ||
                chosenQuestions.contains(questionKey(question)) ? "" : question.id;
        String logicalConversation = attachmentScope == null ? state.optString("conversation") : attachmentScope.target().conversation();
        String mainSession = sessionId.isEmpty()
                ? attachmentScope == null ? nativeSession(state) : attachmentScope.target().session() : "";
        Map<String, HerService.WaitingDiscard> discards = shown ? discardOffers(lines, owner, device, machineId,
                logicalConversation, mainSession, service::waitingDiscard) : Map.of();
        waitingDiscard.update(discards);
        otherWaiting.update(shown && sessionId.isEmpty() ? service.otherWaiting() : null);
        HerService.QuoteScope retryScope = quoteScope();
        Map<String, HerService.TextRefusal> refusals = new HashMap<>();
        Map<String, CodingCard> codingCards = new HashMap<>();
        Map<String, String> workSenders = new HashMap<>();
        Map<String, List<HerOwnPhotos.Photo>> ownPhotoRows = new HashMap<>();
        Set<HerCodingQuickAnswer.Offer> offers = new HashSet<>();
        for (Line line : lines) {
            if (!line.ownPhotos.isEmpty()) ownPhotoRows.put(line.id, line.ownPhotos);
            if (line.workSummary != null) {
                for (HerWorkSummary.Group sender : line.workSummary.senders()) {
                    workSenders.computeIfAbsent(sender.id(), this::workSenderName);
                }
            }
            if (line.codingSession != null) {
                CodingCard card = codingCard(line.codingSession, quoteTarget);
                codingCards.put(line.id, card);
                if (card.offer != null) offers.add(card.offer);
            }
            if (!"failed".equals(line.note)) continue;
            HerService.TextRefusal refusal = service.textRefusal(line.id, retryScope);
            if (refusal != null) refusals.put(line.id, refusal);
        }
        quickAnswers.keySet().retainAll(offers);
        deliveryNavigation.targetChanged(quoteTarget);
        currentLines = lines;
        ownerText.refresh();
        currentOwnPhotos = ownPhotoRows;
        if (currentOwnPhotoProof != ownPhotoProof) {
            currentOwnPhotoProof = ownPhotoProof;
            ownPhotoThumbnails.invalidate();
        }
        deliveryGallery.refresh();
        deliveryThumbnails.refresh();
        ownPhotoGallery.refresh();
        ownPhotoThumbnails.refresh();
        Map<String, ManualAction> manualActions = new HashMap<>();
        Instant nextLoginExpiry = null;
        for (Line line : lines) {
            HerManualLogin.Candidate candidate = line.manualLoginCard;
            if (candidate == null) continue;
            if (manualLogin.handled(quoteTarget, candidate)) manualActions.put(line.id, ManualAction.HANDLED);
            else if (manualLoginReady(quoteTarget, candidate)) {
                manualActions.put(line.id, ManualAction.REVIEW);
                if (nextLoginExpiry == null || candidate.expires().isBefore(nextLoginExpiry)) nextLoginExpiry = candidate.expires();
            }
        }
        manualLogin.refresh(quoteTarget, nextLoginExpiry);
        boolean routineSourcesInteractive = routineSourceScope() != null && lines.stream().anyMatch(line -> line.routineSource != null);
        boolean sameActions = answerable.equals(renderedQuestion) && discards.equals(renderedDiscards) && refusals.equals(renderedRefusals)
                && codingCards.equals(renderedCodingCards) && workSenders.equals(renderedWorkSenders)
                && manualActions.equals(renderedManualActions)
                && routineSourcesInteractive == renderedRoutineSourcesInteractive
                && ownPhotoProof == renderedOwnPhotoProof
                && Objects.equals(quoteTarget, renderedQuoteTarget);
        if (sameActions && lines.equals(rendered)) return;
        // During file lookup keep the visible list stable while only older rows are being added.
        if (sameActions && deliveryNavigation.searchingFor(quoteTarget) && !rendered.isEmpty()
                && lines.size() > rendered.size()
                && lines.subList(lines.size() - rendered.size(), lines.size()).equals(rendered)) return;
        boolean tail = scrollToTail || historyView.nearEnd();
        int y = scroll.getScrollY();
        boolean prepend = !scrollToTail && Objects.equals(quoteTarget, renderedQuoteTarget)
                && !lines.isEmpty() && !rendered.isEmpty() && lines.size() > rendered.size()
                && !lines.get(0).equals(rendered.get(0)) && lines.contains(rendered.get(0));
        int anchorIndex = -1, anchorTop = 0;
        if (prepend && !tail) {
            for (int i = 0; i < transcript.getChildCount() && i < rendered.size(); i++) {
                View child = transcript.getChildAt(i);
                int top = historyView.topOf(child);
                if (top + child.getHeight() <= y) continue;
                anchorIndex = lines.indexOf(rendered.get(i));
                if (anchorIndex >= 0) {
                    anchorTop = top;
                    break;
                }
            }
        }
        scrollToTail = false;
        rendered = List.copyOf(lines);
        renderedQuestion = answerable;
        renderedDiscards = discards;
        renderedRefusals = refusals;
        renderedCodingCards = codingCards;
        renderedWorkSenders = workSenders;
        renderedManualActions = manualActions;
        renderedOwnPhotoProof = ownPhotoProof;
        renderedRoutineSourcesInteractive = routineSourcesInteractive;
        renderedQuoteTarget = quoteTarget;
        quoteNavigation.clear();
        transcript.removeAllViews();
        for (Line line : lines) {
            CodingCard card = codingCards.get(line.id);
            if (card != null) addCodingCard(line, card, quoteTarget);
            else if (line.workSummary != null || line.routineChange != null) addStructuredCard(line, quoteTarget, workSenders);
            else addLine(line, !answerable.isEmpty() && answerable.equals(line.id), discards.get(line.id),
                    refusals.get(line.id), quoteTarget, manualActions.get(line.id));
        }
        historyView.restoreAfterChange(y, tail, anchorIndex >= 0 ? transcript.getChildAt(anchorIndex) : null, anchorTop);
    }

    private Earlier earlierOffer(HerReplyDraft.Target target) {
        if (target == null || archivedConversation() || !state.optBoolean("online") || !state.optBoolean("hasEarlier")
                || state.optBoolean("changingConversation") || !reachableCurrentMachine()) return null;
        String before = object(object(state, "snapshot"), "transcript").optString("before");
        return before.isEmpty() ? null : new Earlier(target, before);
    }

    private boolean readEarlierInView(long generation) {
        Earlier expected = offeredEarlier;
        return generation == earlierGeneration && expected != null && expected.equals(earlierOffer(quoteTarget()))
                && !state.optBoolean("paging") && !deliveryNavigation.searchingFor(expected.target)
                && scroll.hasWindowFocus() && historyRead.load(expected.target, expected.before, ignored -> {});
    }
    private enum AnswerState { SENDING, SENT, UNCONFIRMED }
    private enum ManualAction { REVIEW, HANDLED }

    private record AnswerAttempt(AnswerState state) {}

    private record CodingCard(String title, String agent, String machine, String status, String question,
                              HerCodingQuickAnswer.Offer offer, AnswerState answerState) {}

    static JSONObject codingSession(JSONObject world, String owner, String device, String session, String machine) {
        JSONObject status = object(world, "status");
        if (owner.isEmpty() || device.isEmpty() || session.isEmpty() || machine.isEmpty()
                || !status.optBoolean("initialized") || status.optBoolean("signedOut")
                || status.optBoolean("removed") || status.optBoolean("machineOnly")
                || !owner.equals(status.optString("ownerId")) || !device.equals(status.optString("deviceKeyId"))) return null;
        JSONObject match = null;
        for (JSONObject row : objects(world.optJSONArray("sessions"))) {
            if (!session.equals(row.optString("sessionId")) || !machine.equals(row.optString("machineId"))) continue;
            if (match != null || "her".equalsIgnoreCase(row.optString("agent"))
                    || "her".equals(object(row, "modelSelection").optString("instanceId"))) return null;
            match = row;
        }
        return match;
    }

    private CodingCard codingCard(HerCodingSessions.Card receipt, HerReplyDraft.Target source) {
        JSONObject session = source == null ? null
                : codingSession(workspace, source.owner(), source.device(), receipt.sessionId(), receipt.machineId());
        if (session == null) return new CodingCard(receipt.title(), receipt.agent(), receipt.machineName(), null,
                "", null, null);
        String title = session.optString("title").trim();
        String computer = receipt.machineName();
        JSONObject machine = null;
        for (JSONObject row : objects(workspace.optJSONArray("machines"))) {
            if (receipt.machineId().equals(row.optString("machineId"))) {
                computer = machineName(row);
                machine = row;
                break;
            }
        }
        String state = session.optString("status");
        if (!state.isEmpty() && !state.startsWith("SESSION_STATUS_")) state = "SESSION_STATUS_" + state;
        HerCodingQuickAnswer.Offer offer = answerCodingQuestion == null || !object(workspace, "status").optBoolean("relayConnected")
                ? null : HerCodingQuickAnswer.from(machine, session);
        String question = "";
        if ("SESSION_STATUS_WAITING_INPUT".equals(state)) {
            JSONArray items = object(object(session, "progress"), "pendingQuestion").optJSONArray("items");
            JSONObject first = items == null ? null : items.optJSONObject(0);
            if (first != null) question = first.optString("text", "").strip();
            if (question.isEmpty() && first != null) question = first.optString("header", "").strip();
        }
        AnswerAttempt submitted = quickAnswers.get(offer);
        return new CodingCard(title.isEmpty() ? t("Untitled session", "未命名会话") : title,
                session.optString("agent"), computer, state, offer == null ? question : offer.question(),
                offer, submitted == null ? null : submitted.state);
    }

    private void addCodingCard(Line row, CodingCard card, HerReplyDraft.Target source) {
        LinearLayout item = ui.column();
        HerCodingSessions.Card receipt = row.codingSession;
        Runnable open = card.status == null ? null : () -> {
            if (!currentTranscriptCard(item, row, source) || codingSession(workspace, source.owner(), source.device(),
                    receipt.sessionId(), receipt.machineId()) == null) return;
            codingSessionOpen.open(source.owner(), source.device(), receipt.sessionId(), receipt.machineId());
        };
        ui.add(item, HerCodingSessionCard.create(ui, activity, card.title, card.agent, card.machine, card.status, open), MATCH, WRAP);
        if (open != null && "SESSION_STATUS_WAITING_INPUT".equals(card.status)) {
            if (!card.question.isEmpty() && card.answerState != AnswerState.SENT) {
                TextView question = ui.text(card.question, 14, INK, false);
                ui.pad(question, 12, 5, 12, 0);
                ui.limit(question, 2);
                ui.add(item, question, MATCH, WRAP);
            }
            if (card.offer != null && card.answerState == null) {
                for (String label : card.offer.labels()) {
                    ui.add(item, ui.action(label, false, () -> answerCodingCard(item, row, source, card.offer, label)), MATCH, WRAP);
                }
            } else if (card.answerState == AnswerState.SENT || card.answerState == AnswerState.SENDING) {
                TextView note = ui.text(card.answerState == AnswerState.SENT ? t("Answer sent", "已发送回答")
                        : t("Sending answer…", "正在发送回答…"), 13, MUTED, false);
                ui.pad(note, 12, 5, 12, 5);
                ui.add(item, note, MATCH, WRAP);
            } else {
                if (card.answerState == AnswerState.UNCONFIRMED) {
                    TextView note = ui.text(t("Could not confirm the answer", "无法确认回答是否送达"), 13, MUTED, false);
                    ui.pad(note, 12, 5, 12, 0);
                    ui.add(item, note, MATCH, WRAP);
                }
                ui.add(item, ui.action(t("Open to answer", "打开并回答"), false, open), MATCH, WRAP);
            }
        }
        LinearLayout.LayoutParams margins = new LinearLayout.LayoutParams(MATCH, WRAP);
        margins.setMargins(0, ui.dp(5), ui.dp(30), ui.dp(5));
        transcript.addView(item, margins);
    }

    private boolean currentTranscriptCard(View view, Line row, HerReplyDraft.Target source) {
        return source != null && view.isAttachedToWindow() && view.isShown()
                && source.equals(quoteTarget()) && currentLines.contains(row);
    }

    private boolean currentManualLogin(HerReplyDraft.Target source, HerManualLogin.Candidate candidate) {
        return manualLoginReady(source, candidate)
                && currentLines.stream().anyMatch(line -> candidate.equals(line.manualLoginCard));
    }

    private boolean manualLoginReady(HerReplyDraft.Target source, HerManualLogin.Candidate candidate) {
        JSONObject machine = currentMachine();
        return source != null && source.equals(quoteTarget()) && candidate.live()
                && !archivedConversation() && state.optBoolean("online") && !state.optBoolean("changingConversation")
                && object(workspace, "status").optBoolean("relayConnected") && machine != null && reachable(machine)
                && HerManualLogin.advertised(object(machine, "her"));
    }

    private void answerCodingCard(View view, Line row, HerReplyDraft.Target source,
                                  HerCodingQuickAnswer.Offer offer, String label) {
        if (!currentTranscriptCard(view, row, source) || quickAnswers.containsKey(offer)
                || !offer.equals(codingCard(row.codingSession, source).offer) || !offer.labels().contains(label)) return;
        CodingAnswer submitter = answerCodingQuestion;
        if (submitter == null) return;
        AnswerAttempt submitted = new AnswerAttempt(AnswerState.SENDING);
        quickAnswers.put(offer, submitted);
        render();
        submitter.submit(source, offer, label, confirmed -> {
            if (!source.equals(quoteTarget()) || quickAnswers.get(offer) != submitted) return;
            quickAnswers.put(offer, new AnswerAttempt(confirmed ? AnswerState.SENT : AnswerState.UNCONFIRMED));
            render();
        });
    }

    private void addStructuredCard(Line line, HerReplyDraft.Target source, Map<String, String> workSenders) {
        LinearLayout row = ui.column();
        View card;
        if (line.workSummary != null) {
            Runnable open = workOverview == null || source == null ? null : () -> {
                if (currentTranscriptCard(row, line, source) && workOverview != null) workOverview.accept(source);
            };
            card = HerWorkSummaryCard.create(ui, activity, line.workSummary, workSenders::get, open);
        } else {
            HerRoutineChangeCard.Change change = line.routineChange;
            Runnable open = source == null ? null : () -> {
                if (!currentTranscriptCard(row, line, source) || !change.machine().equals(source.machine())
                        || !change.bot().equals(source.bot()) || !change.session().equals(source.session())) return;
                environmentDetails.showScheduledTasks(currentMachine(), sessionId, environmentState(),
                        change.deleted() ? "" : change.routineId(), change.name());
            };
            card = HerRoutineChangeCard.create(ui, change, open);
        }
        ui.add(row, card, MATCH, WRAP);
        LinearLayout.LayoutParams margins = new LinearLayout.LayoutParams(MATCH, WRAP);
        margins.setMargins(0, ui.dp(5), line.workSummary == null ? 0 : ui.dp(30), ui.dp(5));
        transcript.addView(row, margins);
    }

    private String workSenderName(String id) {
        if ("owner".equals(id)) return t("You", "你");
        for (JSONObject client : objects(workspace.optJSONArray("clients"))) {
            if (id.equals(client.optString("clientId"))) {
                return client.optString("herMachineId").isEmpty() ? client.optString("label") : "Her";
            }
        }
        return "";
    }

    private HerService.ApprovalOffer currentApproval() {
        JSONObject machine = currentMachine();
        if (!shown || owner.isEmpty() || !conversationWritable() || machine == null || !reachable(machine) || !state.optBoolean("online")
                || !object(machine, "her").optBoolean("running")) return null;
        HerService.ApprovalOffer offer = service.liveApproval();
        return offer != null && machineId.equals(offer.machine()) && nativeSession(state).equals(offer.session())
                ? offer : null;
    }

    private void renderApproval() {
        HerService.ApprovalOffer offer = currentApproval();
        if (dialogOffer != null && dialogOffer != offer) dismissApproval();
        liveBrowser.update();
        boolean showing = offer != null;
        approvalBar.setVisibility(showing ? View.VISIBLE : View.GONE);
        reply.setVisibility(showing || queued != null || archivedConversation() ? View.GONE : View.VISIBLE);
        if (!showing) return;
        boolean waiting = service.answering(offer);
        approvalLabel.setText(waiting ? t("Sending decision…", "正在发送决定…")
                : t("Her needs your approval", "Her 需要你的批准"));
        enable(approvalReview, !waiting);
    }

    private void reviewApproval() {
        HerService.ApprovalOffer offer = currentApproval();
        if (offer == null || service.answering(offer)) return;
        HerApproval approval = offer.request();
        dismissApproval();
        dialogOffer = offer;
        LinearLayout content = ui.column();
        ui.pad(content, 24, 10, 24, 10);
        if (!approval.agent().isEmpty()) approvalText(content, t("Sub-agent", "子助手"),
                approval.agentName().isEmpty() ? approval.agent() : approval.agentName());
        if (!approval.tool().isEmpty()) approvalText(content, t("Tool", "工具"), approval.tool());
        if (!approval.scope().isEmpty()) approvalText(content, t("Site or app", "网站或应用"), approval.scope());
        if (!approval.summary().isEmpty()) approvalText(content, t("From Her", "Her 的说明"), approval.summary());
        if (!approval.reason().isEmpty()) approvalText(content, t("Reason", "原因"), approval.reason());
        HerReplyDraft.Target source = liveBrowserSource(offer);
        if (source != null) {
            ui.add(content, ui.text(t("Complete the requested step in the remote browser, then tap Done.",
                    "在远程页面完成此步骤，再点「完成」。"), 13, MUTED, false), MATCH, WRAP);
            ui.space(content, 8);
            ui.add(content, ui.action(t("Open Remote Page", "打开远程页面"), false,
                    () -> openLiveBrowser(offer, source)), MATCH, WRAP);
        } else if (approval.canAllow()) {
            ui.add(content, ui.text(t("Exact request", "请求详情"), 13, MUTED, true), MATCH, WRAP);
            TextView details = ui.text(approval.details(), 13, INK, false);
            details.setTypeface(Typeface.MONOSPACE);
            details.setTextIsSelectable(true);
            ui.add(content, details, MATCH, WRAP);
            ui.space(content, 10);
            ui.add(content, ui.text(t("Allowing applies only to this request.", "批准仅对本请求有效。"), 13, MUTED, false),
                    MATCH, WRAP);
        } else {
            ui.add(content, ui.text(t("This request cannot be safely reviewed here. Deny it or review it on another device.",
                    "无法在此完整审核此请求。请拒绝，或在其他设备上审核。"), 13, MUTED, false), MATCH, WRAP);
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setTitle(t("Review Her’s request", "审核 Her 的请求")).setView(ui.scroll(content))
                .setNegativeButton(android.R.string.cancel, null)
                .setNeutralButton(t("Deny", "拒绝"), (d, which) -> answerApproval(offer, HerApproval.Decision.DENY));
        if (approval.canAllow()) {
            builder.setPositiveButton(t("Allow once", "仅允许一次"),
                    (d, which) -> answerApproval(offer, HerApproval.Decision.ALLOW_ONCE));
        }
        AlertDialog sheet = builder.create();
        approvalDialog = sheet;
        sheet.setOnDismissListener(d -> {
            if (approvalDialog == sheet) {
                approvalDialog = null;
                dialogOffer = null;
            }
        });
        sheet.show();
    }

    private HerReplyDraft.Target liveBrowserSource(HerService.ApprovalOffer offer) {
        if (offer == null || offer != currentApproval() || service.answering(offer)
                || offer.request().browserTab() == null || !deliveryForeground || !trustedQueuedProfile()
                || !object(workspace, "status").optBoolean("relayConnected")) return null;
        JSONObject her = object(currentMachine(), "her");
        JSONArray advertised = her.optJSONArray("methods");
        if (advertised == null || advertised.length() == 0
                || !HerEnvironment.supports(her, "browser/live_start_approved")) return null;
        HerReplyDraft.Target source = quoteTarget();
        return source != null && source.session().equals(offer.session()) ? source : null;
    }

    private void openLiveBrowser(HerService.ApprovalOffer offer, HerReplyDraft.Target source) {
        if (dialogOffer != offer || !source.equals(liveBrowserSource(offer))) return;
        dismissApproval();
        HerApproval request = offer.request();
        HerLiveBrowser.Target target = new HerLiveBrowser.Target(offer.session(), request.browserTab(),
                t("Remote Browser", "远程浏览器"));
        JSONObject scope = HerService.fields("owner", source.owner(), "device", source.device(), "machine", source.machine(),
                "bot", source.bot(), "session", offer.session(), "connection", offer.connection(), "approval", request.call(),
                "agent", request.agent(), "tab", request.browserTab());
        liveBrowser.show(target, new HerLiveBrowserTransport(scope, target,
                        frame -> liveBrowser.frame(target, frame), () -> liveBrowser.ended(target)),
                () -> source.equals(liveBrowserSource(offer)), () -> {
                    if (source.equals(liveBrowserSource(offer))) {
                        reportApprovalSubmission(service.completeBrowserApproval(offer, this::approvalResult));
                    }
                });
    }

    private void approvalText(LinearLayout content, String label, String text) {
        ui.add(content, ui.text(label, 12, MUTED, true), MATCH, WRAP);
        TextView value = ui.text(text, 14, INK, false);
        value.setTextIsSelectable(true);
        ui.add(content, value, MATCH, WRAP);
        ui.space(content, 8);
    }

    private void answerApproval(HerService.ApprovalOffer offer, HerApproval.Decision decision) {
        reportApprovalSubmission(offer == currentApproval() && service.respondApproval(offer, decision, this::approvalResult));
    }

    private void approvalResult(JSONObject response, String failure) {
        if (!shown) return;
        if (failure != null) error = failure;
        render();
    }

    private void reportApprovalSubmission(boolean sent) {
        error = sent ? "" : t("The request changed or Her disconnected. No decision was sent.",
                "请求已更改或 Her 已断开连接，未发送决定。");
        render();
    }

    private void dismissApproval() {
        AlertDialog sheet = approvalDialog;
        approvalDialog = null;
        dialogOffer = null;
        if (sheet != null) sheet.dismiss();
    }

    static Map<String, HerService.WaitingDiscard> discardOffers(List<Line> lines, String owner, String device,
            String machine, String conversation, Function<String, HerService.WaitingDiscard> offerFor) {
        return discardOffers(lines, owner, device, machine, conversation, "", offerFor);
    }

    private static Map<String, HerService.WaitingDiscard> discardOffers(List<Line> lines, String owner, String device,
            String machine, String conversation, String mainSession, Function<String, HerService.WaitingDiscard> offerFor) {
        Map<String, HerService.WaitingDiscard> offers = new HashMap<>();
        for (Line line : lines) {
            if (!"waiting".equals(line.note)) continue;
            HerService.WaitingDiscard offer = offerFor.apply(line.id);
            if (offer != null && line.id.equals(offer.id()) && owner.equals(offer.owner()) && device.equals(offer.device())
                    && machine.equals(offer.machine()) && (conversation.equals(offer.conversation())
                    || conversation.isEmpty() && !mainSession.isEmpty() && mainSession.equals(offer.conversation()))) {
                offers.put(line.id, offer);
            }
        }
        return offers;
    }

    private void submitDiscard(HerService.WaitingDiscard offer) {
        if (!shown) return;
        error = "";
        if (!service.discardWaiting(offer, (reply, failure) -> {
            if (!shown || failure == null) return;
            error = switch (failure) {
                case "aborted" -> t("The outbox is busy. Check whether this message is still waiting.",
                        "待发消息正在处理。请查看这条消息是否仍在等待。");
                case "not_found" -> t("This message is no longer waiting on this device.",
                        "这条消息已不在本机的待发列表中。");
                default -> t("Could not confirm that this message was discarded. Check the latest conversation.",
                        "无法确认这条消息已丢弃。请查看更新后的对话。");
            };
            render();
        })) service.refreshKept();
    }

    private void addLine(Line line, boolean answerable, HerService.WaitingDiscard discard, HerService.TextRefusal refusal,
                         HerReplyDraft.Target source, ManualAction manualAction) {
        boolean owner = "owner".equals(line.role);
        boolean fromHer = "her".equals(line.role);
        LinearLayout bubble = ui.card(owner ? BLUE_LIGHT : SURFACE, FAINT, 13);
        if (line.routineSource != null || line.quoteSource != null || !line.files.isEmpty()) {
            StateListDrawable highlight = new StateListDrawable();
            highlight.addState(new int[]{android.R.attr.state_activated}, ui.shape(BLUE_LIGHT, 13, BLUE_INK));
            highlight.addState(new int[0], bubble.getBackground());
            bubble.setBackground(highlight);
        }
        String label = owner ? t("You", "你") : fromHer ? "Her" : "";
        String note = manualAction == ManualAction.HANDLED ? formatNote("card-declined")
                : manualAction == ManualAction.REVIEW ? (line.manualLoginCard.verifyOnly()
                ? t("Verification request", "验证请求") : t("Sign-in request", "登录请求")) : formatNote(line.note);
        if (!line.note.isEmpty()) label = label.isEmpty() ? note : label + " · " + note;
        if (!label.isEmpty()) {
            ui.add(bubble, ui.text(label, 12, owner ? BLUE_INK : MUTED, true), MATCH, WRAP);
            ui.space(bubble, 6);
        }
        for (int i = 0; i < Math.min(2, line.sentQuote.size()); i++) {
            ui.add(bubble, quoteNavigation.panel(line, line.sentQuote.get(i)), MATCH, WRAP);
            ui.space(bubble, 5);
        }
        if (line.sentQuote.size() > 2) {
            LinearLayout more = ui.column();
            more.setVisibility(View.GONE);
            for (HerReplyDraft.Quote quote : line.sentQuote.subList(2, line.sentQuote.size())) {
                ui.add(more, quoteNavigation.panel(line, quote), MATCH, WRAP);
                ui.space(more, 5);
            }
            TextView toggle = ui.action(t("More quotes: ", "更多引用：") + (line.sentQuote.size() - 2), false, null);
            toggle.setOnClickListener(view -> {
                boolean expand = more.getVisibility() == View.GONE;
                more.setVisibility(expand ? View.VISIBLE : View.GONE);
                toggle.setText(expand ? t("Show fewer quotes", "收起引用")
                        : t("More quotes: ", "更多引用：") + (line.sentQuote.size() - 2));
            });
            ui.add(bubble, toggle, MATCH, WRAP);
            ui.add(bubble, more, MATCH, WRAP);
        }
        TextView words = null;
        if (!line.text.isEmpty()) {
            String excerpt = owner ? HerOwnerText.excerpt(line.text) : null;
            LinearLayout markdown = fromHer && line.quoteSource != null ? ui.column() : null;
            boolean formatted = markdown != null && messageMarkdown.renderFormatted(markdown, line.text);
            if (formatted) {
                ui.add(bubble, markdown, MATCH, WRAP);
            } else {
                TextView renderedWords = ui.text(excerpt == null ? line.text : excerpt, 15, INK, false);
                words = renderedWords;
                words.setTextIsSelectable(true);
                if (line.quoteSource != null) HerReplyDraft.installSelection(words, ui, line.quoteSource,
                        () -> renderedWords.isAttachedToWindow() && !sendingQuotes.contains(draftKey()) && rendered.contains(line) ? quoteScope() : null,
                        picked -> chooseQuote(line, picked, false), picked -> chooseQuote(line, picked, true));
                ui.add(bubble, words, MATCH, WRAP);
            }
            if (excerpt != null || formatted) {
                String fromOwner = this.owner, fromDevice = device, fromMachine = machineId, fromTask = sessionId;
                BooleanSupplier current = () -> shown && deliveryForeground && !fromOwner.isEmpty() && !fromDevice.isEmpty()
                        && fromOwner.equals(this.owner) && fromDevice.equals(device) && fromMachine.equals(machineId)
                        && fromTask.equals(sessionId) && Objects.equals(source, quoteTarget()) && currentLines.contains(line);
                ui.space(bubble, 6);
                String select = formatted ? t("Select original text", "选择原文") : t("Show All", "显示全部");
                ui.add(bubble, ownerText.action(select, line.text, current, line.quoteSource,
                        () -> !sendingQuotes.contains(draftKey()) && rendered.contains(line) ? quoteScope() : null,
                        picked -> chooseQuote(line, picked, false), picked -> chooseQuote(line, picked, true)), MATCH, WRAP);
            }
        }
        if (line.attachments > 0) {
            ui.space(bubble, 4);
            String count = line.attachments == 1 ? t("1 attachment", "1 个附件")
                    : t(line.attachments + " attachments", line.attachments + " 个附件");
            ui.add(bubble, ui.text(count, 13, MUTED, false), MATCH, WRAP);
        }
        if (source != null && !line.ownPhotos.isEmpty()) addOwnPhotos(bubble, source, line);
        if (!line.files.isEmpty()) {
            String machine = machineId, bot = object(state, "bot").optString("id");
            List<HerDeliveryPreview.Ref> pictures = deliveryPictures(line);
            int picture = 0;
            for (int file = 0; file < line.files.size(); file++) {
                HerDeliveryPreview.Ref delivered = line.files.get(file);
                ui.space(bubble, 6);
                if (picture < pictures.size() && line.deliveryImages.indices().get(picture) == file) {
                    int selected = picture++;
                    View tile = deliveryThumbnails.tile(activity, () -> thumbnailScope(source), delivered,
                            () -> currentDeliveryLine(source, line),
                            () -> {
                                if (!currentTranscriptCard(bubble, line, source)) return;
                                HerService.DeliveryScope scope = selectedDeliveryScope(source);
                                if (scope == null) {
                                    Toast.makeText(activity, t("Connect to Her to open this picture.",
                                            "连接 Her 后可打开这张图片。"), Toast.LENGTH_SHORT).show();
                                    return;
                                }
                                if (!deliveryGallery.show(scope, pictures, selected, () ->
                                        currentDeliveryLine(source, line) && scope.equals(selectedDeliveryScope(source)))) {
                                    Toast.makeText(activity, t("The picture viewer is busy. Try again.",
                                            "图片查看器正忙，请重试。"), Toast.LENGTH_SHORT).show();
                                }
                            });
                    tile.setOnLongClickListener(v -> {
                        if (!currentTranscriptCard(bubble, line, source) || selectedDeliveryScope(source) == null) {
                            return false;
                        }
                        deliveryPreview.open(machine, bot, delivered, true);
                        return true;
                    });
                    ui.add(bubble, tile, MATCH, 144);
                } else {
                    ui.add(bubble, ui.action(delivered.file().name(), false, () -> {
                        if (shown) deliveryPreview.open(machine, bot, delivered, true);
                    }), MATCH, WRAP);
                }
            }
        }
        addRoutineSource(bubble, line);
        if (manualAction == ManualAction.REVIEW) {
            HerManualLogin.Candidate candidate = line.manualLoginCard;
            ui.space(bubble, 6);
            ui.add(bubble, ui.action(candidate.verifyOnly()
                    ? t("Review verification request", "查看验证请求")
                    : t("Review sign-in request", "查看登录请求"), false, () -> {
                if (currentTranscriptCard(bubble, line, source) && currentManualLogin(source, candidate)) {
                    manualLogin.open(source, candidate, machineName(currentMachine()));
                }
            }), MATCH, WRAP);
        }
        if (answerable) {
            ui.space(bubble, 8);
            ui.add(bubble, ui.action(t("Choose a reply", "选择回复"), false, () -> chooseQuestionReply(line)), MATCH, WRAP);
        }
        if (refusal != null) {
            ui.space(bubble, 6);
            ui.add(bubble, HerTextRecovery.actions(ui, refusal, this::retryText, this::editText), MATCH, WRAP);
        }
        if (discard != null) {
            ui.space(bubble, 6);
            LinearLayout.LayoutParams action = new LinearLayout.LayoutParams(WRAP, WRAP);
            action.gravity = Gravity.END;
            bubble.addView(waitingDiscard.button(discard), action);
        }
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, WRAP);
        params.gravity = owner ? Gravity.END : Gravity.START;
        params.setMargins(owner ? ui.dp(30) : 0, ui.dp(5), owner ? 0 : ui.dp(30), ui.dp(5));
        quoteNavigation.register(line, bubble, words);
        View row = !line.text.isEmpty() && line.quoteSource != null
                ? new HerSwipeReply(ui, bubble, () -> deliveryForeground
                        && currentTranscriptCard(bubble, line, source) && !sendingQuotes.contains(draftKey())
                        && (dialog == null || !dialog.isShowing()) && (quoteDialog == null || !quoteDialog.isShowing())
                        ? quoteScope() : null, () -> chooseQuote(line, "", false))
                : bubble;
        transcript.addView(row, params);
    }

    private boolean hasOwnPhotoTranscript(HerReplyDraft.Target source) {
        return source != null && ownPhotoAuthority.test(source, state.optJSONObject("snapshot"));
    }

    private HerReplyDraft.Target currentPhotoTarget(HerReplyDraft.Target source) {
        if (source == null || !source.task().isEmpty()) return source;
        String currentMain = object(state, "bot").optString("session_id");
        return currentMain.isEmpty() || currentMain.equals(source.session()) ? source : null;
    }

    private List<HerOwnPhotos.Photo> ownPhotos(JSONArray blocks) {
        // Completed message content is not mutated as later events arrive; reuse its validation.
        return blocks == null ? List.of() : ownPhotoBlocks.computeIfAbsent(blocks, HerOwnPhotos::project);
    }

    private List<HerOwnPhotos.Photo> matchedKeptPhotos(JSONArray original, JSONArray saved) {
        // Sequence numbers can repeat across daemon restarts. Match the ordered photo content
        // in the rendered row before displaying pixels from the authenticated cache read.
        List<HerOwnPhotos.Photo> verified = ownPhotos(saved);
        return !verified.isEmpty() && verified.equals(ownPhotos(original)) ? verified : List.of();
    }

    private void addOwnPhotos(LinearLayout bubble, HerReplyDraft.Target source, Line line) {
        HerOwnPhotos.Scope scope = new HerOwnPhotos.Scope(source.owner(), source.device(), source.machine(),
                source.bot(), source.session(), line.id);
        if (!scope.valid()) return;
        Object proof = currentOwnPhotoProof;
        BooleanSupplier current = () -> deliveryForeground && source.equals(quoteTarget())
                && proof != null && proof == currentOwnPhotoProof && line.ownPhotos.equals(currentOwnPhotos.get(line.id));
        List<View> tiles = new ArrayList<>();
        for (int i = 0; i < line.ownPhotos.size(); i++) {
            int selected = i;
            tiles.add(ownPhotoThumbnails.tile(activity, scope, line.ownPhotos.get(i), i, current, () -> {
                if (current.getAsBoolean() && currentTranscriptCard(bubble, line, source)) {
                    ownPhotoGallery.show(scope, line.ownPhotos, selected, current);
                }
            }));
        }
        ui.space(bubble, 4);
        ui.add(bubble, ownPhotoThumbnails.wrap(activity, tiles), MATCH, WRAP);
    }

    private boolean currentDeliveryLine(HerReplyDraft.Target source, Line line) {
        return source != null && source.equals(quoteTarget()) && currentLines.contains(line);
    }

    private HerService.DeliveryScope selectedDeliveryScope(HerReplyDraft.Target source) {
        if (!deliveryForeground || source == null || !source.equals(quoteTarget()) || !reachableCurrentMachine()
                || !state.optBoolean("online")) return null;
        HerService.DeliveryScope scope = galleryScope.apply(source.machine(), source.bot());
        return scope != null && source.machine().equals(scope.machine()) && source.bot().equals(scope.bot())
                && source.task().equals(scope.task()) && source.session().equals(scope.session()) ? scope : null;
    }

    private HerDeliveryThumbnails.Scope thumbnailScope(HerReplyDraft.Target source) {
        String connection = service.deliveryConnection(selectedDeliveryScope(source));
        return connection.isEmpty() ? null : new HerDeliveryThumbnails.Scope(
                source.owner(), source.device(), source.machine(), source.bot(), source.session(), connection);
    }

    private void addRoutineSource(LinearLayout bubble, Line line) {
        RoutineSource source = line.routineSource;
        if (source == null || !sessionId.isEmpty() || !Boolean.TRUE.equals(object(state, "bot").opt("default"))) return;
        ui.space(bubble, 4);
        TextView chip = routineSourceChip(ui, source, () -> {
            if (bubble.isAttachedToWindow() && rendered.contains(line)) openRoutineSource(line.id, source);
        });
        chip.setEnabled(routineSourceScope() != null);
        ui.add(bubble, chip, WRAP, WRAP);
    }

    static TextView routineSourceChip(HermeshUi ui, RoutineSource source, Runnable open) {
        String name = source.name.isBlank() ? ui.t("Scheduled task", "定时任务") : source.name;
        TextView chip = ui.action(name + "  ›", MUTED, SURFACE, 0, open);
        chip.setTextSize(13);
        chip.setMaxLines(1);
        chip.setEllipsize(android.text.TextUtils.TruncateAt.END);
        chip.setContentDescription(source.name.isBlank() ? ui.t("From a scheduled task", "来自定时任务")
                : ui.t("From the scheduled task “" + name + "”", "来自定时任务「" + name + "」"));
        return chip;
    }

    private void openRoutineSource(String row, RoutineSource source) {
        HerService.QuoteScope selected = routineSourceScope();
        if (selected == null) return;
        HerReplyDraft.Target target = selected.target();
        RoutineAnchor anchor = new RoutineAnchor(target.machine(), target.bot(), target.session(), source, row);
        HerWorkspacePanel.RoutineSourceRead attached = service.routineRunSource(selected, anchor);
        if (attached == null) return;
        environmentDetails.showScheduledRun(currentMachine(), sessionId, environmentState(),
                source.routine, source.run, source.name, new HerWorkspacePanel.RoutineSourceRead() {
                    @Override public boolean current() { return selected.equals(routineSourceScope()) && attached.current(); }
                    @Override public void read(HerService.SettingsResult complete) { attached.read(complete); }
                });
    }

    private HerService.QuoteScope routineSourceScope() {
        if (!shown || !sessionId.isEmpty() || !reachableCurrentMachine() || !state.optBoolean("online")
                || !Boolean.TRUE.equals(object(state, "bot").opt("default"))) return null;
        HerService.QuoteScope live = service.quoteScope();
        return live != null && live.target().conversation().isEmpty() && live.target().equals(quoteTarget()) ? live : null;
    }

    private HerWorkspacePanel.RoutineReveal prepareRoutineReveal(String machine, String bot, String routine, String run) {
        if (!shown || owner.isEmpty() || device.isEmpty() || !machineId.equals(machine)
                || !sessionId.isEmpty() || currentMachine() == null) return null;
        RoutineAnchor anchor = routineAnchor(state, machine, bot, routine, run);
        if (anchor == null) return null;
        String expectedOwner = owner, expectedDevice = device;
        return () -> {
            View result = routineView(expectedOwner, expectedDevice, anchor);
            if (result == null) return false;
            environmentDetails.dismiss();
            revealRoutineRow(ui, scroll, result);
            return true;
        };
    }

    private View routineView(String expectedOwner, String expectedDevice, RoutineAnchor anchor) {
        if (!shown || !expectedOwner.equals(owner) || !expectedDevice.equals(device)
                || !machineId.equals(anchor.machine) || !sessionId.isEmpty() || !scroll.isAttachedToWindow()
                || !anchor.equals(routineAnchor(state, anchor.machine, anchor.bot, anchor.source.routine, anchor.source.run))) {
            return null;
        }
        for (int i = 0; i < rendered.size(); i++) {
            Line row = rendered.get(i);
            if (anchor.row.equals(row.id) && anchor.source.equals(row.routineSource)) return transcript.getChildAt(i);
        }
        return null;
    }

    private HerDeliveryNavigation.Transcript deliveryTranscript() {
        HerReplyDraft.Target target = quoteTarget();
        if (target == null || !target.task().isEmpty() || !target.conversation().isEmpty()
                || !scroll.isAttachedToWindow()) return null;
        String before = object(object(state, "snapshot"), "transcript").optString("before");
        return new HerDeliveryNavigation.Transcript(target, currentLines, before);
    }

    private void revealDeliveredRow(HerDeliveryNavigation.Anchor anchor) {
        render();
        // Run after both the prepend scroll restoration and layout of the newly loaded rows.
        scroll.post(() -> {
            if (!scroll.isAttachedToWindow() || !deliveryNavigation.latest(anchor)) return;
            scroll.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
                @Override public boolean onPreDraw() {
                    scroll.getViewTreeObserver().removeOnPreDrawListener(this);
                    HerDeliveryNavigation.Transcript chat = deliveryTranscript();
                    if (!deliveryNavigation.latest(anchor) || chat == null || !anchor.target().equals(chat.target())) return true;
                    int index = HerDeliveryNavigation.row(chat.rows(), anchor.file());
                    View row = index < 0 ? null : transcript.getChildAt(index);
                    if (row != null && row.isAttachedToWindow()) {
                        revealMessageRow(ui, scroll, row, t("Original file message", "文件的原消息"));
                    }
                    return true;
                }
            });
            scroll.invalidate();
        });
    }

    static void revealRoutineRow(HermeshUi ui, ScrollView container, View row) {
        revealMessageRow(ui, container, row, ui.t("Scheduled task result", "定时任务结果"));
    }

    static void revealMessageRow(HermeshUi ui, ScrollView container, View row, String description) {
        Rect bounds = new Rect();
        row.getDrawingRect(bounds);
        container.offsetDescendantRectToMyCoords(row, bounds);
        container.scrollTo(0, Math.max(0, bounds.top - ui.dp(12)));
        row.setActivated(true);
        row.announceForAccessibility(description);
        row.postDelayed(() -> row.setActivated(false), 1800);
    }

    private void chooseQuestionReply(Line question) {
        String key = questionKey(question);
        showPicker(t("Choose a reply", "选择回复"), question.choices.toArray(new String[0]), index -> {
            String label = question.choices.get(index);
            dialog = new AlertDialog.Builder(activity)
                    .setTitle(t("Send this reply to Her?", "将此回复发送给 Her？"))
                    .setMessage(label)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(t("Send reply", "发送回复"), (d, which) -> {
                        if (!shown) return;
                        if (!questionCurrent(question, key)) {
                            error = t("The question changed or Her disconnected. The reply was not sent.",
                                    "提问已更新或 Her 已断开连接，回复未发送。");
                            render();
                            return;
                        }
                        SharingTarget target = sharingTarget();
                        sharing.request(target.model, () -> sharingCurrent(target) && questionCurrent(question, key),
                                () -> sendReply(key, label));
                    })
                    .show();
        });
    }

    private boolean questionCurrent(Line question, String key) {
        return conversationWritable() && !chosenQuestions.contains(key) && key.equals(questionKey(question))
                && question.equals(openQuestion(state, transcriptRows(state)));
    }

    private void sendReply(String key, String label) {
        chosenQuestions.add(key);
        error = "";
        String id = service.sendQuestionChoice(nativeSession(state), label);
        if (id.isEmpty()) {
            chosenQuestions.remove(key);
            error = t("Her disconnected before the reply was sent.", "回复发出前，Her 已断开连接。");
        }
        render();
    }

    private SharingTarget sharingTarget() {
        JSONObject session = object(object(state, "snapshot"), "session");
        return new SharingTarget(owner, machineId, sessionId, session.optString("session_id"),
                session.optString("model"));
    }

    private boolean sharingCurrent(SharingTarget expected) {
        return shown && expected.equals(sharingTarget());
    }

    private record SharingTarget(String owner, String machine, String task, String conversation, String model) {}

    private String questionKey(Line line) {
        return machineId + "/" + nativeSession(state) + "/" + line.id;
    }

    private static String nativeSession(JSONObject state) {
        return object(object(state, "snapshot"), "session").optString("session_id");
    }

    static Line openQuestion(JSONObject state, List<Line> lines) {
        if (!state.optBoolean("online") || nativeSession(state).isEmpty()) return null;
        for (int i = lines.size() - 1; i >= 0; i--) {
            Line line = lines.get(i);
            if ("owner".equals(line.role) || "approval".equals(line.note)) return null;
            if ("question".equals(line.note)) return line.choices.isEmpty() ? null : line;
        }
        return null;
    }

    private String formatNote(String note) {
        return switch (note) {
            case "sending" -> t("Sending…", "正在发送…");
            case "queued" -> t("Queued on the machine", "已在机器上排队");
            case "waiting" -> t("Waiting to deliver", "等待送达");
            case "failed" -> t("Send failed", "发送失败");
            case "unknownDelivery" -> t("Delivery not confirmed", "尚未确认送达");
            case "approval" -> t("Approval requested", "正在等待审批");
            case "card" -> t("Interactive card · Open on a supported device",
                    "交互卡片 · 请在支持此功能的设备上打开");
            case "card-working" -> t("Interactive card · Being handled", "交互卡片 · 正在处理");
            case "card-done" -> t("Interactive card · Completed", "交互卡片 · 已完成");
            case "card-declined" -> t("Interactive card · Declined", "交互卡片 · 已拒绝");
            case "card-failed" -> t("Interactive card · Failed", "交互卡片 · 处理失败");
            case "card-expired" -> t("Interactive card · Expired", "交互卡片 · 已过期");
            case "card-replaced" -> t("Interactive card · Replaced", "交互卡片 · 已被替换");
            case "attachment" -> t("Attachment · Verified copy unavailable", "附件 · 没有可验证副本");
            case "delivery" -> t("Sent file", "已发送文件");
            case "question" -> t("Question from Her", "Her 的提问");
            case "taskFailed" -> t("Her’s task failed", "Her 的任务失败");
            default -> "";
        };
    }

    record RoutineSource(String routine, String run, String name) {
        boolean identifies(String routine, String run) { return this.routine.equals(routine) && this.run.equals(run); }
    }

    record RoutineAnchor(String machine, String bot, String nativeSession, RoutineSource source, String row) {}

    static RoutineAnchor routineAnchor(JSONObject state, String machine, String botId, String routine, String run) {
        JSONObject bot = object(state, "bot");
        String session = nativeSession(state);
        if (!identifier(machine) || !identifier(botId) || !identifier(session)
                || !identifier(routine) || !identifier(run) || !machine.equals(state.opt("machineId"))
                || !"".equals(state.opt("sessionId")) || !"".equals(state.opt("conversation"))
                || !botId.equals(bot.opt("id")) || !Boolean.TRUE.equals(bot.opt("default"))) return null;
        for (Line line : transcriptRows(state)) {
            if (line.routineSource != null && line.routineSource.identifies(routine, run) && identifier(line.id)) {
                return new RoutineAnchor(machine, botId, session, line.routineSource, line.id);
            }
        }
        return null;
    }

    private static boolean identifier(String value) {
        return value != null && !value.isEmpty() && value.length() <= 256 && value.equals(value.trim())
                && value.chars().noneMatch(Character::isISOControl);
    }

    private static RoutineSource routineSource(JSONObject mail) {
        JSONObject from = object(mail, "from");
        if (!"routine".equals(mail.opt("kind")) || !(mail.opt("routine_id") instanceof String routine)
                || !(from.opt("id") instanceof String run)
                || !identifier(routine) || !identifier(run)) return null;
        String name = from.opt("name") instanceof String text && text.length() <= 1024
                ? HerWorkspacePanel.safeRoutineName(text) : "";
        return new RoutineSource(routine, run, name);
    }

    /** Pair one unique, successful send receipt with its exact assistant call and routine mail. */
    static Map<String, RoutineSource> routineSources(JSONArray items) {
        Map<String, RoutineSource> pending = new HashMap<>(), delivered = new HashMap<>();
        Set<String> calls = new HashSet<>(), replies = new HashSet<>(), ambiguous = new HashSet<>();
        RoutineSource source = null;
        boolean conflictingMail = false;
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject row = items.optJSONObject(i);
            if (row == null) continue;
            switch (row.optString("type")) {
                case "task_end" -> { source = null; conflictingMail = false; }
                case "message" -> {
                    JSONObject message = object(row, "message");
                    if ("user".equals(message.opt("role"))) {
                        if (row.isNull("mail")) {
                            source = null;
                            conflictingMail = false;
                        } else {
                            JSONObject mail = object(row, "mail");
                            RoutineSource next = routineSource(mail);
                            if ("routine".equals(mail.opt("kind"))) {
                                if (next == null || source != null && !source.identifies(next.routine, next.run)) {
                                    conflictingMail = true;
                                }
                                source = next;
                            } else if (source != null || mail.optString("kind").isEmpty()) {
                                conflictingMail = true;
                            }
                        }
                    } else if ("assistant".equals(message.opt("role"))) {
                        for (JSONObject call : objects(message.optJSONArray("content"))) {
                            if (!"tool_call".equals(call.opt("type")) || !(call.opt("id") instanceof String id)
                                    || !identifier(id)) continue;
                            if (!calls.add(id)) ambiguous.add(id);
                            if (source != null && !conflictingMail && "send_to_user".equals(call.opt("name"))
                                    && call.isNull("arguments_error")) pending.put(id, source);
                        }
                    }
                }
                case "tool_result" -> {
                    if (!(row.opt("call_id") instanceof String id) || !identifier(id)) continue;
                    if (!replies.add(id)) ambiguous.add(id);
                    JSONObject result = object(row, "result");
                    Object claimed = result.opt("call_id");
                    if (!id.equals(claimed) && claimed instanceof String other && identifier(other)) ambiguous.add(other);
                    RoutineSource candidate = pending.remove(id);
                    if (candidate != null && id.equals(claimed) && "send_to_user".equals(result.opt("tool_name"))
                            && Boolean.FALSE.equals(result.opt("is_error"))) delivered.put(id, candidate);
                }
                default -> { }
            }
        }
        ambiguous.forEach(delivered::remove);
        return delivered;
    }

    private record DeliveryImages(String message, List<Integer> indices) {}

    static List<HerDeliveryPreview.Ref> deliveryPictures(Line line) {
        if (line.deliveryImages == null) return List.of();
        List<HerDeliveryPreview.Ref> pictures = new ArrayList<>();
        for (int index : line.deliveryImages.indices()) pictures.add(line.files.get(index));
        return List.copyOf(pictures);
    }

    private static boolean deliveryPicture(JSONObject file, HerDeliveryPreview.Ref ref) {
        // Current Her labels a file after sniffing its header. Older records may only identify a media type.
        if (file.has("image")) return Boolean.TRUE.equals(file.opt("image"));
        return ref.file().mime().matches("image/(png|jpeg|gif|webp|bmp|avif|heic|heif)")
                && ref.file().name().matches("(?i).+\\.(png|jpe?g|gif|webp|bmp|avif|hei[cf])");
    }

    static record Line(String id, String role, String text, String note, List<String> choices,
                       List<HerDeliveryPreview.Ref> files, RoutineSource routineSource,
                       HerReplyDraft.Message quoteSource, List<HerReplyDraft.Quote> sentQuote, int attachments,
                       HerCodingSessions.Card codingSession, HerWorkSummary.Summary workSummary,
                       HerRoutineChangeCard.Change routineChange, HerManualLogin.Candidate manualLoginCard,
                       DeliveryImages deliveryImages, List<HerOwnPhotos.Photo> ownPhotos) {
        Line(String id, String role, String text, String note, List<String> choices, List<HerDeliveryPreview.Ref> files,
             RoutineSource routineSource, HerReplyDraft.Message quoteSource, List<HerReplyDraft.Quote> sentQuote,
             int attachments, HerCodingSessions.Card codingSession, HerWorkSummary.Summary workSummary,
             HerRoutineChangeCard.Change routineChange) {
            this(id, role, text, note, choices, files, routineSource, quoteSource, sentQuote, attachments,
                    codingSession, workSummary, routineChange, null, null, List.of());
        }

        Line(String id, String role, String text, String note, List<String> choices, List<HerDeliveryPreview.Ref> files,
             RoutineSource routineSource, HerReplyDraft.Message quoteSource, List<HerReplyDraft.Quote> sentQuote,
             int attachments) {
            this(id, role, text, note, choices, files, routineSource, quoteSource, sentQuote, attachments, null, null, null);
        }

        Line(String id, String role, String text, String note, List<String> choices, List<HerDeliveryPreview.Ref> files,
             RoutineSource routineSource, HerReplyDraft.Message quoteSource, List<HerReplyDraft.Quote> sentQuote) {
            this(id, role, text, note, choices, files, routineSource, quoteSource, sentQuote, 0);
        }

        Line(String id, String role, String text, String note, List<String> choices, List<HerDeliveryPreview.Ref> files) {
            this(id, role, text, note, choices, files, null, null, List.of());
        }
        Line(String id, String role, String text, String note, List<String> choices) {
            this(id, role, text, note, choices, List.of());
        }
        Line(String id, String role, String text, String note) { this(id, role, text, note, List.of()); }
        Line(String id, String role, String text) { this(id, role, text, ""); }

        static Line sent(String id, String text, String note, HerReplyDraft.Message source, List<HerReplyDraft.Quote> quotes) {
            return sent(id, text, note, source, quotes, List.of());
        }

        static Line sent(String id, String text, String note, HerReplyDraft.Message source, List<HerReplyDraft.Quote> quotes,
                         List<HerOwnPhotos.Photo> photos) {
            return new Line(id, "owner", text, note, List.of(), List.of(), null, source, quotes, 0,
                    null, null, null, null, null, photos);
        }
    }

    static List<Line> transcriptRows(JSONObject state) {
        return transcriptRows(state, List.of(), null, false);
    }

    private static List<Line> transcriptRows(JSONObject state, List<JSONObject> codingSessions,
                                             BiFunction<String, JSONArray, List<HerOwnPhotos.Photo>> photoProjection,
                                             boolean queuedPhotos) {
        JSONObject snapshot = object(state, "snapshot");
        JSONObject task = object(snapshot, "active_task");
        JSONArray transcript = object(snapshot, "transcript").optJSONArray("items");
        List<JSONObject> items = objects(transcript);
        HerCodingSessions.Projection codingCards = HerCodingSessions.projectPlacements(transcript, codingSessions);
        Map<String, HerWorkSummary.Summary> workCards = HerWorkSummary.project(transcript);
        Map<String, HerManualLogin.Candidate> manualCards = HerManualLogin.candidates(transcript, object(snapshot, "cardStates"));
        Map<String, JSONObject> results = new HashMap<>();
        Map<String, Integer> callRows = new HashMap<>(), resultRows = new HashMap<>();
        Map<String, Integer> photoMessages = new HashMap<>(), queuedPhotoMessages = new HashMap<>();
        Map<String, String> endedCards = new HashMap<>();
        Set<String> pending = new HashSet<>();
        Set<String> shownIds = new HashSet<>();
        List<Line> lines = new ArrayList<>();
        String bot = object(state, "bot").optString("id"), session = nativeSession(state);
        Map<String, HerRoutineChangeCard.Change> routineCards = HerRoutineChangeCard.project(
                transcript, state.optString("machineId"), bot, session);
        Map<String, RoutineSource> routineSources = routineSources(transcript);
        for (int position = 0; position < items.size(); position++) {
            JSONObject entry = items.get(position);
            if ("tool_result".equals(entry.optString("type"))) {
                String call = entry.optString("call_id");
                results.put(call, object(entry, "result"));
                resultRows.merge(call, position, (first, duplicate) -> -1);
            } else if ("message".equals(entry.optString("type"))) {
                if (photoProjection != null && validPhotoMessage(entry.opt("message_id"))) {
                    photoMessages.merge(entry.optString("message_id"), 1, Integer::sum);
                }
                JSONObject message = object(entry, "message");
                if ("assistant".equals(message.optString("role"))) {
                    for (JSONObject block : objects(message.optJSONArray("content"))) {
                        if ("tool_call".equals(block.optString("type"))) {
                            callRows.merge(block.optString("id"), position, (first, duplicate) -> -1);
                        }
                    }
                }
            }
            if ("card_resolved".equals(entry.optString("type"))) endedCards.put(entry.optString("card_id"), entry.optString("outcome"));
        }
        for (JSONObject tool : objects(task.optJSONArray("tools"))) pending.add(tool.optString("call_id"));
        for (JSONObject entry : items) {
            String id = entry.optString("message_id");
            JSONObject message = object(entry, "message");
            switch (entry.optString("type")) {
                case "message" -> {
                    switch (message.optString("role")) {
                        case "user" -> {
                            JSONObject envelope = object(entry, "mail");
                            String mail = envelope.optString("kind");
                            String content = mail.isEmpty() ? ownQuoteText(message) : plainText(message);
                            List<HerReplyDraft.Quote> quotes = mail.isEmpty() ? HerReplyDraft.sentQuotes(message) : List.of();
                            List<HerOwnPhotos.Photo> photos = photoProjection != null && entry.isNull("mail")
                                    && photoMessages.getOrDefault(id, 0) == 1
                                    ? photoProjection.apply(id, message.optJSONArray("content")) : List.of();
                            if ((!content.isEmpty() || !quotes.isEmpty() || !photos.isEmpty())
                                    && (mail.isEmpty() || "to_user".equals(mail))) {
                                if (mail.isEmpty()) lines.add(Line.sent(id, content, "",
                                        entry.isNull("mail") ? HerReplyDraft.own(id, content) : null, quotes, photos));
                                else lines.add(new Line(id, "her", content));
                                shownIds.add(id);
                            } else if (mail.isEmpty() && message.optJSONArray("content") != null) {
                                lines.add(new Line(id, "owner", "", "attachment"));
                                shownIds.add(id);
                            }
                        }
                        case "assistant" -> {
                            for (JSONObject item : objects(message.optJSONArray("content"))) {
                                if (!"tool_call".equals(item.optString("type"))) continue;
                                String call = item.optString("id");
                                HerCodingSessions.Card coding = codingCards.atCall().get(call);
                                if (coding != null && shownIds.add(coding.key())) {
                                    lines.add(codingLine(coding));
                                }
                                HerWorkSummary.Summary work = workCards.get(call);
                                if (work != null && shownIds.add("work:" + call)) {
                                    lines.add(new Line("work:" + call, "her", "", "", List.of(), List.of(), null,
                                            null, List.of(), 0, null, work, null));
                                }
                                HerRoutineChangeCard.Change routine = routineCards.get(call);
                                if (routine != null && shownIds.add(routine.key())) {
                                    lines.add(new Line(routine.key(), "her", "", "", List.of(), List.of(), null,
                                            null, List.of(), 0, null, null, routine));
                                }
                                if (!"send_to_user".equals(item.optString("name"))) continue;
                                if (call.isEmpty() || !shownIds.add(call)) continue;
                                JSONObject result = results.get(call);
                                if (result == null ? !pending.contains(call) : result.optBoolean("is_error")) continue;
                                JSONObject args = object(item, "arguments");
                                String text = args.optString("text");
                                String type = args.optString("type");
                                String note = switch (type) {
                                    case "card", "attachment", "question" -> type;
                                    default -> args.has("files") ? "attachment" : args.has("options") ? "question" : "";
                                };
                                if (result == null && ("attachment".equals(note) || "card".equals(note))) continue;
                                List<String> choices = new ArrayList<>();
                                List<HerDeliveryPreview.Ref> delivered = new ArrayList<>();
                                DeliveryImages pictures = null;
                                if ("question".equals(note)) {
                                    for (JSONObject choice : objects(args.optJSONArray("options"))) {
                                        Object value = choice.opt("label");
                                        if (!(value instanceof String)) continue;
                                        String label = ((String) value).trim();
                                        if (!label.isEmpty()) text += "\n• " + label;
                                        if (result != null && HerService.validQuestionChoice(label) && !choices.contains(label)) {
                                            choices.add(label);
                                        }
                                    }
                                } else if ("card".equals(note)) {
                                    JSONObject card = object(object(result, "details"), "card");
                                    note = cardNote(card, endedCards, object(snapshot, "cardStates"));
                                } else if ("attachment".equals(note)) {
                                    int callRow = callRows.getOrDefault(call, -1);
                                    boolean exactResult = !id.isBlank() && entry.isNull("mail") && callRow >= 0
                                            && resultRows.getOrDefault(call, -1) > callRow
                                            && call.equals(result.opt("call_id"))
                                            && "send_to_user".equals(result.opt("tool_name"))
                                            && Boolean.FALSE.equals(result.opt("is_error"));
                                    List<Integer> pictureIndices = new ArrayList<>();
                                    Set<HerDeliveryPreview.Ref> uniquePictures = new HashSet<>();
                                    for (JSONObject file : objects(object(result, "details").optJSONArray("files"))) {
                                        HerDeliveryPreview.Ref ref = HerDeliveryPreview.fromMessage(bot, session, call, file);
                                        if (ref == null) continue;
                                        if (exactResult && pictureIndices.size() < SessionImageLightbox.MAX_IMAGES
                                                && deliveryPicture(file, ref) && HerDeliveryGallery.image(ref)
                                                && uniquePictures.add(ref)) pictureIndices.add(delivered.size());
                                        delivered.add(ref);
                                    }
                                    if (!pictureIndices.isEmpty()) pictures = new DeliveryImages(id, List.copyOf(pictureIndices));
                                    if (!delivered.isEmpty()) note = "delivery";
                                }
                                if (!text.isEmpty() || !note.isEmpty()) {
                                    RoutineSource deliveredBy = routineSources.get(call);
                                    HerReplyDraft.Message quote = note.isEmpty() ? HerReplyDraft.delivered(call, args, result, item) : null;
                                    lines.add(new Line(call, "her", text, note, List.copyOf(choices),
                                            List.copyOf(delivered), deliveredBy, quote, List.of(), 0,
                                            null, null, null, manualCards.get(call), pictures, List.of()));
                                    for (HerCodingSessions.Card related : codingCards.afterReply().getOrDefault(call, List.of())) {
                                        if (shownIds.add(related.key())) lines.add(codingLine(related));
                                    }
                                }
                            }
                        }
                        default -> { }
                    }
                }
                case "task_end" -> {
                    if ("failed".equals(entry.optString("outcome"))) lines.add(new Line(
                            "failure:" + entry.optString("ts"), "", object(entry, "error").optString("message"), "taskFailed"));
                }
                default -> { }
            }
        }
        if (!objects(task.optJSONArray("approvals")).isEmpty() || HerApproval.pending(snapshot) != null) {
            lines.add(new Line("approval", "", "", "approval"));
        }
        List<JSONObject> queuedRows = objects(snapshot.optJSONArray("queued"));
        if (queuedPhotos) {
            for (JSONObject queued : queuedRows) {
                if (validPhotoMessage(queued.opt("id"))) queuedPhotoMessages.merge(queued.optString("id"), 1, Integer::sum);
            }
        }
        for (JSONObject queued : queuedRows) {
            String id = queued.optString("id");
            JSONObject message = object(queued, "message");
            String text = plainText(message);
            List<HerReplyDraft.Quote> quotes = HerReplyDraft.sentQuotes(message);
            Object mode = queued.opt("mode");
            List<HerOwnPhotos.Photo> photos = queuedPhotos && !photoMessages.containsKey(id)
                    && queuedPhotoMessages.getOrDefault(id, 0) == 1
                    && ("steer".equals(mode) || "follow_up".equals(mode)) && queued.isNull("mail") && message.isNull("role")
                    ? photoProjection.apply(id, message.optJSONArray("content")) : List.of();
            if ((!text.isEmpty() || !quotes.isEmpty() || !photos.isEmpty()) && shownIds.add(id)) {
                lines.add(Line.sent(id, text, "queued", null, quotes, photos));
            }
        }
        for (JSONObject item : objects(state.optJSONArray("waiting"))) {
            String id = item.optString("id"), text = item.optString("text");
            List<HerReplyDraft.Quote> quotes = HerReplyDraft.waitingQuotes(item);
            int attachments = Math.min(8, Math.max(0, item.optInt("attachmentCount")));
            if (text.isEmpty() && quotes.isEmpty() && attachments == 0 || !shownIds.add(id)) continue;
            String note = item.optBoolean("sendFailed") ? "failed" : item.optBoolean("sendUnknown") ? "unknownDelivery"
                    : item.optBoolean("sending") ? "sending"
                    : item.optBoolean("delivered") ? "" : "waiting";
            lines.add(new Line(id, "owner", text, note, List.of(), List.of(), null, null, quotes, attachments));
        }
        return lines;
    }

    private static boolean validPhotoMessage(Object id) {
        return id instanceof String text && text.matches("[A-Za-z0-9_-]{1,64}");
    }

    private static Line codingLine(HerCodingSessions.Card card) {
        return new Line(card.key(), "her", "", "", List.of(), List.of(), null, null, List.of(), 0, card, null, null);
    }

    private static String cardNote(JSONObject card, Map<String, String> ended, JSONObject live) {
        String id = card.optString("id");
        if (id.isEmpty()) return "card";
        String state = live.optString(id, ended.getOrDefault(id, ""));
        switch (state) {
            case "done", "declined", "failed", "expired", "replaced": return "card-" + state;
            default: break;
        }
        try {
            if (!Instant.parse(card.optString("expires_at")).isAfter(Instant.now())) return "card-expired";
        } catch (DateTimeParseException ignored) {
            // Older hosts may omit expiry; the card stays read-only.
        }
        return switch (state) {
            case "working", "sign_in" -> "card-working";
            default -> "card";
        };
    }

    private static String plainText(JSONObject message) {
        List<String> text = new ArrayList<>();
        for (JSONObject block : objects(message.optJSONArray("content"))) {
            if (!"text".equals(block.optString("type"))) continue;
            String words = block.optString("text");
            if (words.startsWith("<resource uri=\"her-reply:") && words.endsWith("</resource>")) continue;
            String attached = "\n\nAttached files:\n- ";
            int fileList = words.indexOf(attached);
            if (fileList >= 0) words = words.substring(0, fileList);
            if (words.startsWith("Attached files:\n") || words.startsWith("Attached files. For XLSX and XLSM")) continue;
            if (!words.isEmpty()) text.add(words);
        }
        return String.join("\n", text);
    }

    private static String ownQuoteText(JSONObject message) {
        List<String> text = new ArrayList<>();
        for (JSONObject block : objects(message.optJSONArray("content"))) {
            if (!"text".equals(block.opt("type")) || !(block.opt("text") instanceof String words)) continue;
            String leading = HerReplyDraft.clean(words);
            if (leading.startsWith("<resource uri=\"") || leading.startsWith("<agent_message")
                    || leading.startsWith("<sent_to_user") || leading.startsWith("<task>")
                    || leading.startsWith("Attached files:\n") || leading.startsWith("Attached files. For XLSX and XLSM")) continue;
            int files = words.indexOf("\n\nAttached files:\n- ");
            if (files >= 0) words = words.substring(0, files);
            if (!words.isEmpty()) text.add(words);
        }
        return HerReplyDraft.clean(String.join("\n", text));
    }

    private boolean canCreate() {
        JSONObject machine = currentMachine();
        return machine != null && reachable(machine) && object(machine, "her").optBoolean("running")
                && object(machine, "her").optBoolean("modelReady") && creatingOn.isEmpty();
    }

    private boolean canSend() {
        JSONObject machine = currentMachine();
        return machine != null && conversationWritable() && currentApproval() == null && !object(state, "bot").optString("id").isEmpty()
                && (sessionId.isEmpty() || !state.optString("conversation").isEmpty())
                && (!reachable(machine) || object(machine, "her").optBoolean("modelReady")
                        && (state.optBoolean("online") || !nativeSession(state).isEmpty()));
    }

    private TextView addPicker(LinearLayout row, String title, Runnable action) {
        LinearLayout column = ui.column();
        ui.add(column, ui.text(title, 12, MUTED, true), MATCH, WRAP);
        TextView button = ui.action("—", false, action);
        ui.limit(button, 1);
        ui.add(column, button, MATCH, WRAP);
        ui.flex(row, column);
        return button;
    }

    private JSONObject currentMachine() {
        return machine(machineId);
    }

    private JSONObject machine(String id) {
        for (JSONObject machine : machines) if (id.equals(machine.optString("machineId"))) return machine;
        return null;
    }

    private String machineName(JSONObject machine) {
        String name = machine.optString("machineName");
        return name.isEmpty() ? machine.optString("machineId") : name;
    }

    private boolean reachable(JSONObject machine) {
        return machine.optBoolean("online") || machine.optBoolean("local");
    }

    private String sessionName(JSONObject session) {
        String name = session.optString("title");
        return name.isEmpty() ? t("Untitled conversation", "未命名对话") : name;
    }

    private String currentSessionName() {
        JSONObject confirmed = currentRecord();
        if (confirmed != null) return sessionName(confirmed);
        if (selectedArchive != null && sessionId.equals(selectedArchive.optString("sessionId"))
                && machineId.equals(selectedArchive.optString("machineId"))) return sessionName(selectedArchive);
        for (JSONObject session : sessions) if (sessionId.equals(session.optString("sessionId"))) return sessionName(session);
        return t("Conversation", "对话");
    }

    private JSONObject currentRecord() {
        return sessionId.isEmpty() ? null : state.optJSONObject("taskRecord");
    }

    private boolean archivedConversation() {
        JSONObject confirmed = currentRecord();
        return HerConversationActions.archived(confirmed == null ? selectedArchive : confirmed);
    }

    private boolean conversationWritable() {
        return queued == null && !state.optBoolean("changingConversation") &&
                (sessionId.isEmpty() || HerConversationActions.writable(currentRecord()));
    }

    private JSONObject environmentState() {
        if (conversationWritable()) return state;
        return new JSONObject(Map.of("bot", object(state, "bot"), "snapshot", object(state, "snapshot"), "online", false));
    }

    private boolean reachableCurrentMachine() {
        JSONObject current = currentMachine();
        return current != null && reachable(current);
    }

    private HerConversationActions.Scope conversationScope() {
        JSONObject row = currentRecord();
        return shown ? service.conversationScope(row == null ? "" : row.optString("sessionId"))
                : new HerConversationActions.Scope("", "", "", "");
    }

    private void saveDraft() {
        if (!machineId.isEmpty()) drafts.put(draftKey(), composer.getText().toString());
    }

    private void draftFromWorkspace(String machine, String bot, String cue) {
        if (!shown || !machine.equals(machineId) || !bot.equals(object(state, "bot").optString("id"))) return;
        environmentDetails.dismiss();
        if (!sessionId.isEmpty()) select(machine, "");
        composer.setText(appendDraft(composer.getText().toString(), cue));
        composer.setSelection(composer.length());
        composer.requestFocus();
        saveDraft();
    }

    static String appendDraft(String previous, String cue) {
        return previous.isBlank() ? cue : previous + "\n\n" + cue;
    }

    private String draftKey() { return machineId + "/" + sessionId; }

    private static void enable(View view, boolean enabled) {
        view.setEnabled(enabled);
        view.setAlpha(enabled ? 1f : 0.55f);
    }

    private static JSONObject object(JSONObject parent, String key) {
        JSONObject value = parent.optJSONObject(key);
        return value == null ? new JSONObject() : value;
    }

    private static List<JSONObject> objects(JSONArray array) {
        List<JSONObject> result = new ArrayList<>();
        if (array != null) for (int i = 0; i < array.length(); i++) {
            JSONObject value = array.optJSONObject(i);
            if (value != null) result.add(value);
        }
        return result;
    }

    private String t(String en, String zh) { return ui.t(en, zh); }
}
