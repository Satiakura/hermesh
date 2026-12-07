package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;

import android.Manifest;
import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.app.KeyguardManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.qrcode.QRCodeWriter;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

public final class MainActivity extends Activity implements HermeshClient.Listener {
    private enum Page { START, JOIN, SETUP, PAIR, SESSIONS, MACHINES, HER, OVERVIEW, SETTINGS, CONVERSATION, SCREEN }

    private static final int SCAN_INVITE = 10;
    private static final int INSTALL_GUIDE = 11;
    private static final int DEMO = 13;
    private static final int PUSH_PERMISSION = 18;
    private static final int SCAN_PAIRING_APPROVAL = 19;
    private static final int PICK_HER_SKILL_ARCHIVE = 20;
    private static final int PICK_HER_ATTACHMENT = 21;
    private static final int ONBOARDING_NOTIFICATION_SETTINGS = 22;
    private static final int WELCOME_INK = 0xff09090b, WELCOME_WHITE = 0xfffafafa;
    private static final int WELCOME_MUTED = 0xffb1b1bf, WELCOME_HAIRLINE = 0xff3d3d4a;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable redrawConversation = this::renderConversation;
    private final Runnable publishNetwork = this::publishNetwork;
    private final Runnable hideExpiredArchive = this::showArchiveStatus;
    private final Runnable credentialTimeout = this::stopBackgroundCredential;
    private final Runnable cleanErasedWorkspaces = this::cleanErasedWorkspaces;
    private int cleanupRetries;
    private Runnable unregisterBack;
    private HermeshUi ui;
    private HermeshClient client;
    private final SessionGitRefresh gitRefresh = new SessionGitRefresh(
            (scope, machine, ids, sync, force, current, completion) ->
                    client.refreshSessionGit(scope, machine, ids, sync, force, current, completion));
    private final Map<View, SessionGitRefresh.Key> gitSessionRows = new LinkedHashMap<>();
    private final Runnable sampleGitViewport = () -> gitRefresh.observe(gitRefreshSnapshot());
    private final Runnable expireSessionPull = this::sessionPullTimedOut;
    private record SessionPull(SessionPullRefresh source, String owner, String device, AtomicBoolean current) {}
    private SessionPullRefresh sessionPullRefresh;
    private SessionPull sessionPull;
    private boolean sessionPullConnecting;
    private PushRegistration pushRegistration;
    private OnboardingNotifications onboardingNotifications;
    private PairingApprovalScan.Scope onboardingNotificationSettings;
    private Intent pendingPush;
    private CodingNoticeAnswer codingNoticeAnswer;
    private String pushPermissionOwner = "", pushPermissionDevice = "";
    private DeviceSigner signer;
    private WorkspaceErase workspaceErase;
    private WorkspaceDrawer workspaceDrawer;
    private Dialog welcomeOptions;
    private SessionModelSettings sessionModels;
    private SessionModeSettings sessionModes;
    private SessionRetry sessionRetry;
    private SessionFailureRecovery sessionFailureRecovery;
    private SessionBackgroundTasks backgroundTasks;
    private SessionWorkStatus sessionWorkStatus;
    private SessionTodoProgress sessionTodoProgress;
    private SessionLatest sessionLatest;
    private CodingTimeline codingTimeline;
    private CodingTimeline.Running timelineRunning = CodingTimeline.Running.NONE;
    private GrantsPage grantsPage;
    private GrantsPage agentPairingReview;
    private ScreenViewer screenViewer;
    private ScreenReturn screenReturn;
    private AlertDialog accountDeletionDialog;
    private AlertDialog machinePairingGuide;
    private FirstComputer firstComputer;
    private FirstOwnerGuide firstOwnerGuide;
    private LinearLayout overviewGuideHost, overviewDetails;
    private MachinePairingReview machinePairingReview;
    private TrustedDeviceReview trustedDeviceReview;
    private TrustedDeviceSetup trustedDeviceSetup;
    private int trustedDeviceInvite;
    private MachineJoining machineJoining;
    private AgentFirstTask agentFirstTask;
    private static final PairingDeferrals pairingDeferrals = new PairingDeferrals();
    private boolean credentialBackground, herAuthBackground, herPickerBackground;
    private record SkillArchiveSelection(String owner, String device, Uri uri) {}
    private SkillArchiveSelection skillArchiveSelection;
    private record HerAttachmentSelection(String owner, String device, Intent data) {}
    private HerAttachmentSelection herAttachmentSelection;
    private HostedSignIn hostedSignIn;
    private SelfHostedRelaySetup selfHostedRelaySetup;
    private HostedSignIn.Callback pendingHosted;
    private record HostedSetup(String relay, HostedSignIn.Callback callback) {}
    private HostedSetup hostedSetup;
    private AlertDialog hostedSetupDialog;
    private final Runnable expireHostedSetup = this::expireHostedSetup;
    private SessionActions sessionActions;
    private SessionFiles sessionFiles;
    private SessionInfoPage sessionInfo;
    private SessionLibrary sessionLibrary;
    private SessionQueue sessionQueue;
    private SessionQueueInline sessionQueueInline;
    private SessionCheckpoints sessionCheckpoints;
    private SessionForkFromMessage sessionFork;
    private SessionWholeFork sessionWholeFork;
    private SessionMessageRewind sessionRewind;
    private SessionRewindCommand rewindCommand;
    private SessionAttachments sessionAttachments;
    private SessionQuotes sessionQuotes;
    private SessionSendMenu sessionSendMenu;
    private ConversationMedia conversationMedia;
    private SessionImageThumbnails sessionImages;
    private CodingDrafts codingDrafts;
    private StartSessionDialog startSessionDialog;
    private HerPage herPage;
    private HerFamilyArchive herFamilyArchive;
    private HerProviderHandoff herHandoffs;
    private HerSharingConsent herHandoffSharing;
    private final Set<Runnable> herHandoffWatches = new HashSet<>();
    private record NetworkPanel(BooleanSupplier current, Runnable close) {}
    private NetworkPanel executionNetworkPanel;
    private HerConnectorAuth connectorAuth;
    private HerChatGptAuth chatGptAuth;
    private HerEnvironmentPower herEnvironmentPower;
    private WorkOverview overview;
    private TranscriptViews transcriptViews;
    private RequestsUi requestsUi;
    private CodingQuestionPanel codingQuestionPanel;
    private CodingPlanReviewPanel codingPlanReview;
    private volatile int codingQuestionForegroundVersion;
    private ProfilesPage profilesPage;
    private SharedPreferences preferences;
    private ConnectivityManager connectivity;
    private ConnectivityManager.NetworkCallback networkCallback;
    private Network lastNetwork;
    private LinkProperties lastLink;
    private Boolean lastCellularOnly;
    private Page page = Page.START;
    private Page pairingOrigin = Page.JOIN;
    private JSONObject world = new JSONObject(), conversation, pairing;
    private JSONObject pairingToResume;
    private static final List<String> PAIRING_STATE_FIELDS =
            List.of("stage", "code", "verificationCode", "expiresAt", "approvedBy");
    private boolean haveWorld, bootFailed, showArchived, sendPending, pendingPairOperation, forceBottom;
    private long displayedFirstSeq;
    private TextView welcomeDemo;
    private boolean coreReady;
    private String hostedError = "";
    private String pendingApproval, resumeSavedOwner = "";
    private PairingApprovalScan.Scope approvalCameraScope;
    private ScannedApproval scannedApproval;
    private boolean approvalScanNeedsWorld;
    private String settingsResumeOwner = "", settingsResumeDevice = "";
    private boolean checkingSignIn, resumed, linuxInstallSignIn;
    private int pullRequestOpen;
    private String herMachine = "", herSession = "";
    private String query = "", sessionId = "", machineId = "", lastTranscript = "",
            lastRequests = "", pendingInvite = "", pairingAddress = "", lastErrorOperation = "";
    private LinearLayout root, dynamic, transcript, requests, composerBar, attachmentRows, quoteBar;
    private LinearLayout inlineCodingRequest;
    private LinearLayout savedWorkspaceLookup;
    private LinearLayout sessionRows, sessionListTools;
    private LinearLayout archiveStatus;
    private LinearLayout retryActions;
    private ScrollView scroll;
    private ScrollView sessionListScroll;
    private int sessionListPosition;
    private AdaptiveSessionLayout sessionLayout;
    private ScrollView attachmentPane;
    private EditText composer, sessionSearch;
    private TextView topTitle, topSubtitle, banner;
    private TextView archivedNote;
    private View sendButton, stopButton, attachButton;
    private String attachmentAgent = "";
    private Boolean composerMidTurnSteer;
    private Boolean attachmentsEditable;
    private ArchiveChange archiveChange;
    private SessionReplacement sessionReplacement;
    private HerCardReturn herCardReturn;

    private record SessionReplacement(String provisionalId, JSONObject session) {}
    private record ScannedApproval(PairingApprovalScan.Scope scope, String code) {}
    private record HerCardReturn(String owner, String device, String machine, String conversation) {}

    @Override public void onCreate(Bundle savedInstanceState) {
        Appearance.apply(this, Appearance.saved(this));
        super.onCreate(savedInstanceState);
        ui = new HermeshUi(this);
        workspaceDrawer = new WorkspaceDrawer(this, ui);
        preferences = getSharedPreferences("ui", MODE_PRIVATE);
        codingDrafts = new CodingDrafts(getSharedPreferences("coding_drafts", MODE_PRIVATE));
        client = new HermeshClient(this);
        pushRegistration = new PushRegistration(this, client, this::renderSettings);
        onboardingNotifications = new OnboardingNotifications(this, ui, this::status, pushRegistration::configured,
                () -> PushSettings.enabled(this), this::enableOnboardingNotifications, this::maybeShowFirstOwnerGuide);
        signer = new DeviceSigner(this);
        workspaceErase = new WorkspaceErase(this, ui, this::status, this::workspaceEraseRpc);
        firstComputer = new FirstComputer(ui, client::firstComputerInventory, scope -> {
            if (currentFirstComputer(scope) && connected() && FirstComputer.emptyWorkspaceLists(world)) {
                showMachinePairingGuide();
            }
        }, scope -> {
            if (currentFirstComputer(scope)) client.reconnect();
        });
        firstOwnerGuide = new FirstOwnerGuide(this, ui, () -> world, new FirstOwnerGuide.Actions() {
            @Override public void connectComputer() { showMachinePairingGuide(); }
            @Override public Runnable addProject(PairingApprovalScan.Scope scope, JSONObject machine,
                                                BooleanSupplier current, Runnable closed) {
                return openProjectPicker(scope.owner(), scope.device(), machine, array(world, "projects"), current,
                        current, result -> firstOwnerGuide.update(), closed);
            }
            @Override public void configureCodingAgents(JSONObject machine) { firstOwnerAgentSettings(machine); }
            @Override public void checkAgents(FirstOwnerGuide.AgentDiscovery selected, BooleanSupplier current,
                                               EnvironmentSettings.Result result) {
                JSONObject machine = noticeMachine(selected.machine());
                if (!resumed || !connected() || !selected.scope().matches(status()) || machine == null
                        || !StartSessionDialog.reachable(machine)
                        || selected.worldGeneration() != world.optInt("worldGeneration")) {
                    result.complete(null, t("The selected workspace or computer changed.", "所选工作台或电脑已切换。"));
                    return;
                }
                client.checkFirstOwnerAgents(selected.scope(), selected.machine(), current, result);
            }
            @Override public void connectAgent() { navigate(Page.SETTINGS); showAgentAccess(); }
            @Override public void readFirstAnswer(FirstOwnerGuide.TaskPreview selected, BooleanSupplier current,
                                                    EnvironmentSettings.Result result) {
                if (!resumed || !connected() || !selected.scope().matches(status())
                        || selected.worldGeneration() != world.optInt("worldGeneration")) {
                    result.complete(null, t("The selected workspace or task changed.", "所选工作台或任务已切换。"));
                    return;
                }
                client.firstOwnerAnswer(selected, current, result);
            }
            @Override public void openSession(String session, String machine) { MainActivity.this.openSession(session, machine); }
        });
        machineJoining = new MachineJoining(this, ui, () -> world, this::currentPairingApproval, this::machineDetails);
        agentFirstTask = new AgentFirstTask(this, ui, () -> world, this::currentPairingApproval,
                text -> copy(t("First task", "首次任务"), text),
                text -> startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND)
                        .setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null)),
                this::openSession);
        machinePairingReview = new MachinePairingReview(this, ui, this::canPairInSettings, () -> resumed,
                client::machinePairingRpc, result -> {
                    if ("machinePairing".equals(lastErrorOperation)) clearError();
                    machineJoining.show(result);
                },
                error -> onError("machinePairing", error), pairingDeferrals, this::putOffPairing);
        trustedDeviceReview = new TrustedDeviceReview(this, ui, this::samePairingScopeInSettings,
                () -> resumed && connected(),
                client::approveTrustedDevice, error -> onError("approvePairing", error), pairingDeferrals,
                this::putOffPairing);
        sessionModels = new SessionModelSettings(this, ui, client::sessionModelRpc,
                (id, reply) -> client.applySessionAction("modelSettings", id, reply));
        sessionModes = new SessionModeSettings(this, ui, client::sessionModelRpc,
                (id, reply) -> client.applySessionAction("sessionMode", id, reply));
        sessionRetry = new SessionRetry(this, ui, client::sessionRetryRpc,
                (id, reply) -> client.applySessionAction("retryTurn", id, reply));
        sessionFailureRecovery = new SessionFailureRecovery(this, ui, client::sessionRetryRpc,
                this::sessionFailureRecoveryTarget, (id, reply) -> {
                    forceBottom = true;
                    client.applySessionAction("recoverCodingTurn", id, reply);
                });
        backgroundTasks = new SessionBackgroundTasks(this, ui, this::mayStopBackgroundTask, client::backgroundTaskStopRpc);
        hostedSignIn = new HostedSignIn(this);
        selfHostedRelaySetup = new SelfHostedRelaySetup(this, ui);
        sessionActions = new SessionActions(this, this::onError, this::onSessionAction);
        sessionFiles = new SessionFiles(this, ui, this::status);
        codingNoticeAnswer = new CodingNoticeAnswer(this, ui, new CodingNoticeAnswer.Calls() {
            @Override public void review(CodingNoticeAnswer.Target target, java.util.function.BooleanSupplier lease,
                                         java.util.function.BiConsumer<JSONObject, String> result) {
                client.reviewCodingNotice(target, lease, result);
            }

            @Override public void answer(CodingNoticeAnswer.Target target, HerCodingQuickAnswer.Offer offer,
                                         String label, java.util.function.BooleanSupplier lease,
                                         java.util.function.BiConsumer<JSONObject, String> result) {
                client.answerCodingNotice(target, offer, label, lease, result);
            }
        });
        sessionInfo = new SessionInfoPage(this, ui);
        trustedDeviceSetup = new TrustedDeviceSetup(this, ui, this::currentTrustedDeviceSetup,
                this::reviewPairing, address -> copy(t("Connection address", "连接地址"), address),
                this::shareTrustedDeviceAddress, this::requestTrustedDeviceInvite);
        sessionLibrary = new SessionLibrary(this, ui);
        sessionQueue = new SessionQueue(this, ui, this::onError, this::scheduleConversation);
        sessionQueue.setInlineChangeListener(client::applyInlineQueue);
        sessionCheckpoints = new SessionCheckpoints(this, ui, client::checkpointRpc, new SessionCheckpoints.Listener() {
            @Override public void onCheckpointRestored(JSONObject session) { refreshCheckpointSession(session); }
            @Override public void onCheckpointForked(JSONObject session) {
                String id = session.optString("sessionId");
                if (id.isEmpty() || session.optString("machineId").isEmpty()) return;
                client.applySessionAction("forkCheckpoint", id, new JSONObject(Map.of("session", session)));
                openSession(id, session.optString("machineId"));
            }
        });
        sessionFork = new SessionForkFromMessage(this, ui, this::status, client::sessionForkFromMessageRpc,
                new SessionForkFromMessage.Listener() {
                    @Override public void forked(String owner, String device, String source, JSONObject fork, String draft) {
                        String id = fork.optString("sessionId");
                        String machine = fork.optString("machineId");
                        if (page != Page.CONVERSATION || !initialized() || removed() || !owner.equals(status().optString("ownerId"))
                                || !device.equals(status().optString("deviceKeyId")) || !source.equals(sessionId)
                                || !machine.equals(machineId) || id.isEmpty() || id.equals(source)) return;
                        boolean draftNeedsSpace = codingDrafts.get(owner, id).isBlank()
                                && !codingDrafts.seedForkDraft(owner, id, draft);
                        client.applySessionAction("forkMessage", id, new JSONObject(Map.of("session", fork)));
                        openSession(id, machine);
                        if (draftNeedsSpace) toast(t("Draft storage is full. Copy the message from the original conversation.",
                                "草稿已满。可从原会话复制这条消息。"));
                    }

                    @Override public void failed(String message) { onError("forkMessage", message); }
                });
        sessionWholeFork = new SessionWholeFork(this, ui, this::wholeForkScope, this::activeSession,
                client::forkWholeSessionRpc, fork -> {
                    String id = fork.optString("sessionId");
                    client.applySessionAction("forkWholeSession", id, new JSONObject(Map.of("session", fork)));
                    openSession(id, fork.optString("machineId"));
                });
        sessionAttachments = new SessionAttachments(this, this::composerAttachmentsChanged,
                message -> onError("attachments", message));
        sessionQuotes = new SessionQuotes(this, ui);
        sessionSendMenu = new SessionSendMenu(this, ui);
        sessionRewind = new SessionMessageRewind(this, ui, this::rewindScope,
                this::canRestoreRewindDraft, client::sessionMessageRewindRpc, this::onMessageRewound);
        rewindCommand = new SessionRewindCommand(this, ui, this::rewindCommandState, (session, item) -> {
            codingDrafts.flush();
            sessionRewind.show(session, item);
        }, this::toast);
        conversationMedia = new ConversationMedia(this, ui, () -> status().optString("ownerId"));
        sessionQueue.setAttachmentOpener((session, machine, ref) -> conversationMedia.open(
                status().optString("ownerId"), session, machine, ref));
        startSessionDialog = new StartSessionDialog(this, this::onError, this::onSessionStarted);
        startSessionDialog.setCodingDrafts(codingDrafts);
        startSessionDialog.setAgentChecker(client::checkCodingAgents);
        startSessionDialog.setHerStart(() -> world, new HerSharingConsent(this, ui));
        herHandoffs = new HerProviderHandoff(getSharedPreferences("her_provider_handoffs", MODE_PRIVATE));
        herHandoffSharing = new HerSharingConsent(this, ui);
        startSessionDialog.setProjectAdder((owner, device, machine, projects, current, added) ->
                openProjectPicker(owner, device, machine, projects, current, () -> true, added, () -> {}));
        herEnvironmentPower = new HerEnvironmentPower(this, signer, client::setHerPower);
        connectorAuth = new HerConnectorAuth(this,
                () -> initialized() && !removed() ? status().optString("ownerId") : "", this::herAuthIdle);
        chatGptAuth = new HerChatGptAuth(this, ui,
                target -> page == Page.HER && initialized() && !removed() && herPage != null
                        && herPage.matchesAuthTarget(target),
                this::herAuthIdle);
        herPage = new HerPage(this, () -> herEnvironmentPower.show(world), connectorAuth, chatGptAuth,
                intent -> startActivityForResult(intent, PICK_HER_SKILL_ARCHIVE),
                intent -> startActivityForResult(intent, PICK_HER_ATTACHMENT), this::openHerCodingSession);
        herFamilyArchive = new HerFamilyArchive(this, ui, client::herFamilyArchiveRpc, herPage::onFamilyArchiveResult);
        herPage.setFamilyArchive(herFamilyArchive);
        herPage.setQueuedAttachmentPreview(conversationMedia);
        herPage.setConversationStarter(machine -> startSessionDialog.showHer(world, machine));
        herPage.setCodingQuickAnswer((source, offer, label, completion) -> {
            if (!resumed || page != Page.HER || !matchesDrawerWorkspace(source.owner(), source.device())
                    || !client.isWorkspaceDevice(source.owner(), source.device())) completion.accept(false);
            else client.answerCodingQuick(source, offer, label, completion);
        });
        herPage.setWorkOverview(source -> {
            if (resumed && page == Page.HER && matchesDrawerWorkspace(source.owner(), source.device())
                    && client.isWorkspaceDevice(source.owner(), source.device())) navigate(Page.OVERVIEW);
        });
        overview = new WorkOverview(this, ui, () -> navigate(Page.SESSIONS), () -> navigate(Page.SETTINGS),
                this::openWorkspaceSession);
        transcriptViews = new TranscriptViews(ui, ref -> conversationMedia.open(
                status().optString("ownerId"), sessionId, machineId, ref));
        sessionImages = new SessionImageThumbnails(ui, this::codingImageScope, this::canReadCodingImages,
                conversationMedia::attachmentThumbnail,
                (scope, refs, index) -> conversationMedia.openImageGallery(scope, refs, index,
                        () -> scope.equals(codingImageScope()), this::canReadCodingImages));
        transcriptViews.setSessionImages(sessionImages);
        transcriptViews.setReplyImageGallery((scope, run, item, refs, index) -> {
            String text = codingReplyText(run, item);
            if (text.isEmpty() || !refs.equals(SessionReplyImages.collect(text))) return;
            conversationMedia.openReplyImageGallery(new SessionReplyImages.Scope(
                            scope.owner(), scope.device(), scope.machine(), scope.session()), run, refs, index,
                    () -> scope.equals(codingImageScope()) && text.equals(codingReplyText(run, item)),
                    this::canReadCodingImages);
        });
        transcriptViews.setSessionQuotes(sessionQuotes);
        transcriptViews.setForkFromMessage(
                item -> page == Page.CONVERSATION && connected() && !sendPending
                        && SessionForkFromMessage.eligible(activeSession(), item),
                item -> { if (!sendPending) sessionFork.show(activeSession(), item); });
        transcriptViews.setRewindFromMessage(this::canRewindMessage,
                item -> { if (canRewindMessage(item)) sessionRewind.show(activeSession(), item); });
        transcriptViews.setSessionFileLinks((run, link) -> {
            if (page == Page.CONVERSATION) sessionFiles.openLink(activeSession(), run, link);
        });
        transcriptViews.setSessionLinks(this::openSessionLink);
        transcriptViews.setToolBlobs(ref -> conversationMedia.openTool(
                status().optString("ownerId"), sessionId, machineId, ref));
        requestsUi = new RequestsUi(this, ui, client);
        codingQuestionPanel = new CodingQuestionPanel(this, ui);
        codingPlanReview = new CodingPlanReviewPanel(this, ui);
        profilesPage = new ProfilesPage(this, (method, request, completion) ->
                client.profileRpc(method, request, (result, error) -> {
                    if (error != null && ("AddProfile".equals(method) || "SwitchProfile".equals(method))) {
                        pushRegistration.resumeProfile(status());
                    }
                    completion.complete(result, error);
                }), new ProfilesPage.Listener() {
            @Override public void onProfileChanging() {
                firstOwnerGuide.dismiss();
                sessionFailureRecovery.dismiss();
                trustedDeviceSetup.dismiss();
                trustedDeviceInvite++;
                workspaceDrawer.dismiss();
                cancelHostedFlow();
                machinePairingReview.dismiss();
                trustedDeviceReview.dismiss();
                connectorAuth.cancel();
                chatGptAuth.cancel();
                sessionFiles.dismiss();
                conversationMedia.dismiss();
                startSessionDialog.dismiss();
                workspaceErase.dismiss();
                sessionModels.dismiss();
                sessionModes.dismiss();
                sessionRetry.dismiss();
                sessionFork.dismiss();
                sessionWholeFork.dismiss();
                dismissRewind();
                backgroundTasks.update("", "", null, null);
                dismissGrantPage();
                signer.clearWorkspaceChanges();
                pushRegistration.suspendProfile();
            }
            @Override public void onProfileChanged(String id, boolean added, boolean signedOut) {
                resetWorkspaceView();
            }
        });
        if (savedInstanceState != null) {
            settingsResumeOwner = savedInstanceState.getString("settingsOwner", "");
            settingsResumeDevice = savedInstanceState.getString("settingsDevice", "");
            query = savedInstanceState.getString("query", "");
            showArchived = savedInstanceState.getBoolean("archived");
            sessionId = savedInstanceState.getString("session", "");
            machineId = savedInstanceState.getString("machine", "");
            pendingApproval = savedInstanceState.getString("pendingApproval");
            Bundle savedPairing = savedInstanceState.getBundle("pairing");
            if (savedPairing != null) {
                Map<String, String> fields = new LinkedHashMap<>();
                for (String key : PAIRING_STATE_FIELDS) fields.put(key, savedPairing.getString(key, ""));
                pairingToResume = new JSONObject(fields);
            }
        }
        if (!acceptPushIntent(getIntent()) && !acceptApprovalLink(getIntent())
                && !acceptHostedCallback(getIntent()) && savedInstanceState == null) {
            acceptInvite(getIntent());
        }
        getWindow().setDecorFitsSystemWindows(false);
        if (Build.VERSION.SDK_INT < 35) {
            getWindow().setStatusBarColor(0x00000000);
            getWindow().setNavigationBarColor(0x00000000);
        }
        getWindow().setStatusBarContrastEnforced(false);
        getWindow().setNavigationBarContrastEnforced(false);
        connectivity = getSystemService(ConnectivityManager.class);
        navigate(Page.START);
    }

    @Override protected void onStart() {
        super.onStart();
        if (credentialBackground || herAuthBackground || herPickerBackground) {
            credentialBackground = herAuthBackground = herPickerBackground = false;
            handler.removeCallbacks(credentialTimeout);
            signer.start();
            pushRegistration.setForeground(true);
            if (page == Page.HER) showHer();
        } else startCore();
        watchNetwork();
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        herPage.onDeliveryForeground();
        if (hostedSetup != null && hostedSetup.callback().expiresAtElapsed() <= SystemClock.elapsedRealtime()) {
            clearHostedSetup();
        }
        chatGptAuth.foreground(true);
        if (screenViewer != null) screenViewer.visible(true);
        if (coreReady && haveWorld) {
            scheduleWorkspaceCleanup();
            pushRegistration.update(status());
            if (page == Page.SETTINGS) renderSettings();
            if (page == Page.SESSIONS) renderSessions();
            if (page == Page.OVERVIEW) renderOverview();
        }
        maybeShowFirstOwnerGuide();
        followScannedApproval();
        followApprovalLink();
        followLinuxInstallSignIn();
        followPushIntent();
        followSkillArchiveResult();
        followHerAttachmentResult();
        renderStart();
        updateComposerControls();
        if (page == Page.CONVERSATION) scheduleConversation();
        sessionImages.refresh();
        backgroundTasks.refreshActions();
        sampleSessionGit();
        machineJoining.update();
        agentFirstTask.update();
    }

    @Override protected void onPause() {
        resumed = false;
        dismissAgentPairingReview();
        if (grantsPage != null) grantsPage.dismissPairingReview();
        dismissRewind();
        herFamilyArchive.invalidate();
        ++codingQuestionForegroundVersion;
        requestsUi.dismiss();
        codingPlanReview.dismissFullPlan();
        selfHostedRelaySetup.cancel();
        sessionActions.dismissDiff();
        codingNoticeAnswer.dismiss();
        sessionImages.refresh();
        sessionAttachments.dismissPreview();
        startSessionDialog.dismissAttachmentPreview();
        startSessionDialog.dismissAgentLoginGuide();
        sessionFailureRecovery.dismiss();
        firstComputer.reset();
        onboardingNotifications.dismiss();
        firstOwnerGuide.dismiss();
        sessionQueue.dismissInline();
        trustedDeviceInvite++;
        pullRequestOpen++;
        handler.removeCallbacks(sampleGitViewport);
        gitRefresh.leave();
        clearSessionPull();
        sessionSendMenu.dismiss();
        backgroundTasks.refreshActions();
        machineJoining.update();
        herPage.onSkillArchiveBackground();
        herPage.onDeliveryShareBackground();
        if (screenViewer != null) screenViewer.visible(false);
        super.onPause();
    }

    private void startCore() {
        bootFailed = false;
        renderStart();
        client.start(new File(getNoBackupFilesDir(), "core"));
    }

    @Override public void onCoreStarted() {
        coreReady = true;
        pushRegistration.setForeground(true);
        signer.start();
        if (page == Page.HER) showHer();
        if (haveWorld) followHostedCallback();
        followApprovalLink();
        followLinuxInstallSignIn();
        followSkillArchiveResult();
        followHerAttachmentResult();
    }

    @Override protected void onStop() {
        machineJoining.dismiss();
        if (approvalCameraScope != null || scannedApproval != null) approvalScanNeedsWorld = true;
        credentialBackground = signer.isAuthenticating();
        herAuthBackground = connectorAuth.awaitingBrowser() || chatGptAuth.awaitingBrowser();
        // Keep the exact Her selection alive only while its system picker is outstanding.
        herPickerBackground = page == Page.HER && herPickerPending();
        if (!connectorAuth.awaitingBrowser()) connectorAuth.cancel();
        chatGptAuth.foreground(false);
        sessionFork.dismiss();
        sessionWholeFork.dismiss();
        if (screenViewer != null && !signer.isAuthenticatingScreen()) screenViewer.stop();
        if (!signer.isAuthenticatingHerPower()) herEnvironmentPower.dismiss();
        if (credentialBackground) {
            // The system credential activity may cover MainActivity.
            handler.postDelayed(credentialTimeout, 75_000);
        } else if (!herAuthBackground && !herPickerBackground) {
            coreReady = false;
        }
        pushRegistration.setForeground(false);
        PushNotifications.clearViewing();
        codingDrafts.flush();
        if (!herPickerBackground) herPage.hide();
        if (connectivity != null && networkCallback != null) {
            connectivity.unregisterNetworkCallback(networkCallback);
            networkCallback = null;
        }
        handler.removeCallbacks(publishNetwork);
        lastNetwork = null;
        lastLink = null;
        lastCellularOnly = null;
        signer.stop();
        if (!credentialBackground && !herAuthBackground && !herPickerBackground) client.stop();
        super.onStop();
    }

    private void stopBackgroundCredential() {
        if (!credentialBackground) return;
        signer.cancelBackgroundAuthentication();
        if (screenViewer != null) screenViewer.stop();
        herEnvironmentPower.dismiss();
        finishBackgroundCredential();
    }

    private void finishBackgroundCredential() {
        if (!credentialBackground) return;
        credentialBackground = false;
        handler.removeCallbacks(credentialTimeout);
        if (herAuthBackground || herPickerBackground) return;
        coreReady = false;
        client.stop();
    }

    private void herAuthIdle() {
        if (!herAuthBackground || connectorAuth.awaitingBrowser() || chatGptAuth.awaitingBrowser()) return;
        herAuthBackground = false;
        if (credentialBackground || herPickerBackground) return;
        coreReady = false;
        client.stop();
    }

    private boolean herPickerPending() {
        return herPage.skillArchivePickerPending() || herPage.composerAttachmentPickerPending();
    }

    private void releaseLostHerPicker() {
        if (!herPickerBackground || herPickerPending()) return;
        herPickerBackground = false;
        if (credentialBackground || herAuthBackground) return;
        coreReady = false;
        client.stop();
    }

    @Override protected void onDestroy() {
        herFamilyArchive.invalidate();
        dismissExecutionNetwork();
        herHandoffSharing.dismiss();
        herHandoffWatches.clear();
        selfHostedRelaySetup.close();
        codingNoticeAnswer.dismiss();
        sessionFailureRecovery.dismiss();
        onboardingNotifications.cancel();
        firstOwnerGuide.dismiss();
        trustedDeviceSetup.dismiss();
        handler.removeCallbacksAndMessages(null);
        codingDrafts.flush();
        if (unregisterBack != null) unregisterBack.run();
        workspaceDrawer.dismiss();
        dismissWelcomeOptions();
        requestsUi.dismiss();
        codingQuestionPanel.clear();
        codingPlanReview.clear();
        workspaceErase.dismiss();
        sessionModels.dismiss();
        sessionModes.dismiss();
        sessionRetry.dismiss();
        backgroundTasks.dismiss();
        dismissGrantPage();
        if (accountDeletionDialog != null) accountDeletionDialog.dismiss();
        if (machinePairingGuide != null) machinePairingGuide.dismiss();
        machinePairingReview.dismiss();
        trustedDeviceReview.dismiss();
        machineJoining.dismiss();
        agentFirstTask.dismiss();
        clearHostedSetup();
        sessionActions.close();
        sessionFiles.close();
        sessionInfo.dismiss();
        sessionQueue.close();
        sessionCheckpoints.dismiss();
        sessionFork.dismiss();
        sessionWholeFork.dismiss();
        dismissRewind();
        sessionSendMenu.dismiss();
        sessionAttachments.close();
        sessionQuotes.detach();
        sessionImages.close();
        conversationMedia.close();
        profilesPage.close();
        startSessionDialog.close();
        if (screenViewer != null) screenViewer.close();
        herEnvironmentPower.dismiss();
        connectorAuth.close();
        chatGptAuth.close();
        herPage.close();
        overview.close();
        pushRegistration.close();
        signer.close();
        client.close();
        super.onDestroy();
    }

    @Override protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString("query", query);
        outState.putBoolean("archived", showArchived);
        outState.putString("session", sessionId);
        outState.putString("machine", machineId);
        if (page == Page.SETTINGS) {
            outState.putString("settingsOwner", status().optString("ownerId"));
            outState.putString("settingsDevice", status().optString("deviceKeyId"));
        }
        if (pendingApproval != null) outState.putString("pendingApproval", pendingApproval);
        JSONObject remembered = pairing == null ? pairingToResume : pairing;
        if (remembered != null && ("waiting".equals(remembered.optString("stage"))
                || "match".equals(remembered.optString("stage")))) {
            Bundle savedPairing = new Bundle();
            for (String key : PAIRING_STATE_FIELDS) savedPairing.putString(key, remembered.optString(key));
            outState.putBundle("pairing", savedPairing);
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (acceptPushIntent(intent)) {
            followPushIntent();
            return;
        }
        if (acceptApprovalLink(intent)) {
            followApprovalLink();
            return;
        }
        if (acceptHostedCallback(intent)) {
            if (coreReady && haveWorld) followHostedCallback();
            return;
        }
        if (initialized()) return;
        if (acceptInvite(intent) && haveWorld && !pendingPairOperation) navigate(Page.JOIN);
    }

    private boolean acceptApprovalLink(Intent intent) {
        Uri data = intent == null ? null : intent.getData();
        if (data == null || !Intent.ACTION_VIEW.equals(intent.getAction())) return false;
        if ("hermesh".equals(data.getScheme()) && "pair".equals(data.getHost())) {
            pendingApproval = PairingAddress.approvalCode(data.toString());
        } else {
            PairingAppLink.Parsed link = PairingAppLink.parse(data.toString());
            if (link == null || link.kind() != PairingAppLink.Kind.APPROVAL) return false;
            pendingApproval = link.value();
        }
        if (pendingApproval == null) pendingApproval = "";
        intent.setData(null);
        return true;
    }

    private void followApprovalLink() {
        if (pendingApproval == null || !resumed || !coreReady || !haveWorld) return;
        String code = pendingApproval;
        pendingApproval = null;
        if (code.isEmpty()) {
            onError("lookupPairing", t("This pairing link is invalid.", "此配对链接无效。"));
        } else if (!initialized() || removed()) {
            onError("lookupPairing", t("Join or sign in to the workspace before reviewing this pairing request.",
                    "请先加入工作台或登录，再查看这条配对请求。"));
        } else {
            PairingApprovalScan.Scope scope = PairingApprovalScan.Scope.from(status());
            navigate(Page.SETTINGS);
            lookupPairingApproval(scope, code);
        }
    }

    private boolean acceptPushIntent(Intent intent) {
        if (intent == null || !NotificationSeal.isTapAction(intent.getAction())) return false;
        pendingPush = new Intent(intent);
        // Consume the Activity intent so configuration changes cannot replay this tap.
        intent.setAction(null);
        return true;
    }

    private void followPushIntent() {
        if (pendingPush == null || !coreReady || !haveWorld) return;
        if (NotificationSeal.ACTION_ANSWER.equals(pendingPush.getAction()) && !resumed) return;
        Intent tapped = pendingPush;
        pendingPush = null;
        if (!initialized() || removed() || !PushSettings.enabled(this)) return;
        NotificationSeal.Route route = NotificationSeal.openTap(this, tapped, status());
        if (route == null) return;
        if (NotificationSeal.ACTION_ANSWER.equals(tapped.getAction())) {
            reviewCodingNotice(route);
            return;
        }
        switch (route.kind()) {
            case "pairing" -> {
                if (!route.pairingCode().matches("[A-Z0-9]{4}(-[A-Z0-9]{4}){2}")) return;
                navigate(Page.SETTINGS);
                PairingApprovalScan.Scope scope = PairingApprovalScan.Scope.from(status());
                for (JSONObject request : list(world, "pairings")) {
                    if (route.pairingCode().equals(request.optString("code")) && visiblePairing(scope, request)) {
                        reviewPairing(request);
                        return;
                    }
                }
                // A push points to the pending list. It isn't a pairing code the person checked.
            }
            case "her" -> {
                for (JSONObject machine : list(world, "machines")) {
                    if (route.machineId().equals(machine.optString("machineId"))
                            && object(machine, "her").optBoolean("enabled")) {
                        herMachine = route.machineId();
                        herSession = "";
                        navigate(Page.HER);
                        return;
                    }
                }
            }
            default -> {
                String address = route.machineId().isEmpty() ? route.sessionId()
                        : route.machineId() + "/" + route.sessionId();
                SessionInfoPage.Ref ref = SessionInfoPage.Ref.parse(address);
                if (ref != null) openSessionLink(ref);
            }
        }
    }

    private void reviewCodingNotice(NotificationSeal.Route route) {
        SessionInfoPage.Ref ref = SessionInfoPage.Ref.parse(route.machineId() + "/" + route.sessionId());
        if (ref == null || !PushSettings.allows(this, "question", "") || !PushSettings.systemAllowed(this)) return;
        CodingNoticeAnswer.Target target = new CodingNoticeAnswer.Target(status().optString("ownerId"),
                status().optString("deviceKeyId"), route.machineId(), route.sessionId(), route.questionId(),
                route.answerExpiresAt());
        Runnable openSession = () -> openSessionLink(ref);
        if (!codingNoticeAnswer.open(target, () -> noticeMachine(target.machine()),
                () -> currentCodingNotice(target), openSession)) openSession.run();
    }

    private JSONObject noticeMachine(String machine) {
        for (JSONObject row : list(world, "machines")) {
            if (machine.equals(row.optString("machineId"))) return row;
        }
        return null;
    }

    private boolean currentCodingNotice(CodingNoticeAnswer.Target target) {
        KeyguardManager lock = getSystemService(KeyguardManager.class);
        JSONObject machine = noticeMachine(target.machine());
        return resumed && connected() && coreReady && lock != null && lock.isDeviceSecure() && !lock.isDeviceLocked()
                && matchesDrawerWorkspace(target.owner(), target.device())
                && client.isWorkspaceDevice(target.owner(), target.device()) && PushSettings.allows(this, "question", "")
                && PushSettings.systemAllowed(this) && machine != null && StartSessionDialog.reachable(machine);
    }

    private boolean acceptHostedCallback(Intent intent) {
        Uri uri = intent == null ? null : intent.getData();
        if (uri == null || !Intent.ACTION_VIEW.equals(intent.getAction())
                || !"hermesh".equals(uri.getScheme())
                || !("link".equals(uri.getHost()) || "join".equals(uri.getHost()))) return false;
        intent.setData(null);
        try {
            pendingHosted = hostedSignIn.consume(uri);
        } catch (Exception ignored) {
            hostedError = t("This sign-in return link has expired or is invalid. Start sign-in again.",
                            "此登录回调无效或已过期，请重新登录。");
        }
        return true;
    }

    private void startHostedSignIn() {
        clearError();
        if (!resumed || !haveWorld || initialized() || removed() || pendingPairOperation) return;
        JSONObject current = status();
        if (!current.optBoolean("signedOut")) {
            if (hostedSetup != null) showHostedSetup(hostedSetup);
            else if (ensureSecureScreenLock()) openHostedSignIn(HostedSignIn.OFFICIAL_CENTER, "");
        } else if (current.optBoolean("hosted")) {
            openHostedResume(current);
        } else if (!checkingSignIn) {
            String owner = current.optString("ownerId");
            View origin = root;
            checkingSignIn = true;
            client.resumeSignIn(owner, (latest, error) -> {
                checkingSignIn = false;
                if (!resumed || root != origin || !owner.equals(status().optString("ownerId"))
                        || !status().optBoolean("signedOut")) return;
                if (latest != null) openHostedResume(latest);
                else if (error != null) onError("signIn", error);
            });
        }
    }

    private void openHostedResume(JSONObject current) {
        String center = HostedSignIn.centerFromConsole(current.optString("consoleUrl"));
        openHostedSignIn(center == null ? HostedSignIn.OFFICIAL_CENTER : center, current.optString("ownerId"));
    }

    private void openHostedSignIn(String center, String owner) {
        if (!resumed) return;
        try {
            startActivity(hostedSignIn.begin(center, owner, List.of(), false));
        } catch (Exception error) {
            hostedSignIn.cancel();
            onError("hostedSignIn", t("Could not open Hermesh sign-in in your browser.",
                                     "无法在浏览器中打开 Hermesh 登录。"));
        }
    }

    private void followHostedCallback() {
        if (!hostedError.isEmpty()) {
            String message = hostedError;
            hostedError = "";
            onError("hostedSignIn", message);
        }
        HostedSignIn.Callback callback = pendingHosted;
        pendingHosted = null;
        if (callback == null) return;
        if (!callback.resumeOwner().isEmpty()) {
            if (status().optBoolean("signedOut") && !removed()
                    && callback.resumeOwner().equals(status().optString("ownerId"))) {
                client.signIn(callback);
            } else {
                onError("hostedSignIn", t("The account on this device changed while signing in.",
                                         "登录期间，本机账号已更改。"));
            }
            return;
        }
        if (initialized() || removed() || !callback.isJoin() && status().optBoolean("signedOut")) {
            onError("hostedSignIn", t("This device already has a workspace.",
                                     "此设备已经加入了一个工作台。"));
            return;
        }
        View origin = root;
        client.discoverHosted(callback, relay -> {
            if (initialized() || removed()) return;
            if (callback.isJoin()) {
                String address = relay + "/" + callback.owner();
                withSavedWorkspace(PairingAddress.parse(address), saved -> {
                    if (saved != null) openSavedWorkspace(saved);
                    else if (status().optBoolean("signedOut")) showSwitchToJoin();
                    else {
                        // The callback suggests an owner; it cannot approve a new device.
                        pendingInvite = address;
                        navigate(Page.JOIN);
                    }
                });
            } else if (root == origin && canSetUpHostedDevice()) {
                clearHostedSetup();
                HostedSetup setup = new HostedSetup(relay, callback);
                hostedSetup = setup;
                long remaining = callback.expiresAtElapsed() - SystemClock.elapsedRealtime();
                if (remaining <= 0) {
                    expireHostedSetup();
                    return;
                }
                handler.postDelayed(expireHostedSetup, remaining);
                renderStart();
                if (resumed) showHostedSetup(setup);
            }
        });
    }

    private boolean canSetUpHostedDevice() {
        return page == Page.START && !initialized() && !removed() && !pendingPairOperation
                && !status().optBoolean("signedOut");
    }

    private void showHostedSetup(HostedSetup setup) {
        if (!resumed || setup != hostedSetup || !canSetUpHostedDevice() || hostedSetupDialog != null) return;
        if (setup.callback().expiresAtElapsed() <= SystemClock.elapsedRealtime()) {
            expireHostedSetup();
            return;
        }
        if (!ensureSecureScreenLock()) return;
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(t("Set up this trusted device", "设置此可信设备"))
                .setMessage(t("Continue to create a key on this device for your Hermesh account.",
                        "继续为你的 Hermesh 账号在本机创建密钥。"))
                .setNegativeButton(android.R.string.cancel, (d, which) -> {
                    if (setup == hostedSetup) discardHostedSetup();
                })
                .setPositiveButton(t("Continue", "继续"), (d, which) -> {
                    if (!resumed || setup != hostedSetup || !canSetUpHostedDevice()) return;
                    if (setup.callback().expiresAtElapsed() <= SystemClock.elapsedRealtime()) {
                        expireHostedSetup();
                        return;
                    }
                    if (!ensureSecureScreenLock()) return;
                    clearHostedSetup();
                    pairingOrigin = Page.START;
                    client.setupHosted(setup.relay(), setup.callback(),
                            preferences.getString("name", Build.MODEL == null ? "Android" : Build.MODEL));
                }).create();
        dialog.setOnCancelListener(d -> {
            if (setup == hostedSetup) discardHostedSetup();
        });
        dialog.setOnDismissListener(d -> {
            if (hostedSetupDialog == dialog) hostedSetupDialog = null;
        });
        hostedSetupDialog = dialog;
        dialog.show();
    }

    private void expireHostedSetup() {
        if (hostedSetup == null) return;
        discardHostedSetup();
        if (page == Page.START && resumed) {
            onError("hostedSignIn", t("This sign-in has expired. Start sign-in again.",
                    "此登录已过期，请重新登录。"));
        }
    }

    private void discardHostedSetup() {
        clearHostedSetup();
        renderStart();
    }

    private void clearHostedSetup() {
        hostedSetup = null;
        handler.removeCallbacks(expireHostedSetup);
        AlertDialog dialog = hostedSetupDialog;
        hostedSetupDialog = null;
        if (dialog != null) dialog.dismiss();
    }

    private void openScanner() {
        startActivityForResult(new Intent(this, QrScanActivity.class), SCAN_INVITE);
    }

    private void openApprovalScanner() {
        openApprovalScanner(PairingApprovalScan.Scope.from(status()));
    }

    private void openApprovalScanner(PairingApprovalScan.Scope scope) {
        if (!currentPairingApproval(scope)) return;
        scannedApproval = null;
        approvalCameraScope = scope;
        approvalScanNeedsWorld = false;
        startActivityForResult(new Intent(this, QrScanActivity.class)
                .putExtra(QrScanActivity.EXTRA_APPROVAL_MODE, true), SCAN_PAIRING_APPROVAL);
    }

    private void receiveApprovalScan(int result, Intent data) {
        PairingApprovalScan.Scope scope = approvalCameraScope;
        approvalCameraScope = null;
        if (scope == null || page != Page.SETTINGS) return;
        String code = result == RESULT_OK && data != null
                ? PairingApprovalScan.code(data.getStringExtra(QrScanActivity.EXTRA_APPROVAL_CODE)) : null;
        if (code == null && result != QrScanActivity.RESULT_PASTE) return;
        ScannedApproval pending = new ScannedApproval(scope, code);
        scannedApproval = pending;
        handler.postDelayed(() -> {
            if (scannedApproval != pending) return;
            scannedApproval = null;
            if (resumed && page == Page.SETTINGS) onError("lookupPairing",
                    t("Reconnect to the workspace and scan again.", "请重新连接工作台，再次扫码。"));
        }, 25_000);
        followScannedApproval();
    }

    private void followScannedApproval() {
        ScannedApproval pending = scannedApproval;
        if (pending == null || !resumed || !coreReady || approvalScanNeedsWorld || page != Page.SETTINGS) return;
        if (!pending.scope().matches(status())) {
            scannedApproval = null;
            return;
        }
        if (!currentPairingApproval(pending.scope())) return;
        scannedApproval = null;
        if (pending.code() == null) findPairing(pending.scope());
        else lookupPairingApproval(pending.scope(), pending.code());
    }

    private void openInstallGuide() {
        startActivityForResult(new Intent(this, InstallGuideActivity.class), INSTALL_GUIDE);
    }

    private void followLinuxInstallSignIn() {
        if (!linuxInstallSignIn || !resumed || !coreReady || !haveWorld) return;
        linuxInstallSignIn = false;
        if (page == Page.START && !initialized() && !removed() && !pendingPairOperation) startHostedSignIn();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == ONBOARDING_NOTIFICATION_SETTINGS) {
            PairingApprovalScan.Scope selected = onboardingNotificationSettings;
            onboardingNotificationSettings = null;
            if (selected != null && selected.matches(status()) && client.isWorkspaceDevice(selected.owner(), selected.device())
                    && pushRegistration.systemAllowed()) enablePushNotifications();
            maybeShowFirstOwnerGuide();
        } else if (request == SCAN_INVITE) {
            if (result == RESULT_OK && data != null) {
                String invite = data.getStringExtra(QrScanActivity.EXTRA_INVITE);
                if (invite != null && !invite.isEmpty()) {
                    pendingInvite = invite;
                    navigate(Page.JOIN);
                }
            } else if (result == QrScanActivity.RESULT_PASTE) {
                navigate(Page.JOIN);
            } else if (result == QrScanActivity.RESULT_GUIDE) {
                openInstallGuide();
            }
        } else if (request == SCAN_PAIRING_APPROVAL) {
            receiveApprovalScan(result, data);
        } else if (request == INSTALL_GUIDE) {
            if (result == InstallGuideActivity.RESULT_SCAN) openScanner();
            else if (result == InstallGuideActivity.RESULT_PASTE) navigate(Page.JOIN);
            else if (result == InstallGuideActivity.RESULT_LINUX_SIGN_IN && page == Page.START) {
                linuxInstallSignIn = true;
                followLinuxInstallSignIn();
            }
        } else if (request == DEMO && result == DemoActivity.RESULT_CONNECT) {
            openScanner();
        } else if (request == SessionFiles.EXPORT_REQUEST) {
            sessionFiles.destination(result == RESULT_OK && data != null ? data.getData() : null);
        } else if (request == SessionAttachments.COMPOSER_REQUEST) {
            if (page == Page.CONVERSATION) sessionAttachments.receive(result == RESULT_OK ? data : null);
        } else if (request == SessionAttachments.START_REQUEST) {
            startSessionDialog.attachmentPicked(result == RESULT_OK ? data : null);
        } else if (request == ConversationMedia.EXPORT_REQUEST) {
            conversationMedia.destination(result == RESULT_OK && data != null ? data.getData() : null);
        } else if (request == HerDeliveryPreview.EXPORT_REQUEST) {
            herPage.deliveryDestination(result == RESULT_OK && data != null ? data.getData() : null);
        } else if (request == PICK_HER_SKILL_ARCHIVE) {
            if (page == Page.HER && herPage.skillArchivePickerPending()) {
                skillArchiveSelection = new SkillArchiveSelection(status().optString("ownerId"),
                        status().optString("deviceKeyId"), result == RESULT_OK && data != null ? data.getData() : null);
                followSkillArchiveResult();
            } else {
                herPage.onSkillArchiveResult(null);
            }
        } else if (request == PICK_HER_ATTACHMENT) {
            if (result == RESULT_OK && data != null && page == Page.HER
                    && herPage.composerAttachmentPickerPending()) {
                herAttachmentSelection = new HerAttachmentSelection(
                        status().optString("ownerId"), status().optString("deviceKeyId"), data);
                followHerAttachmentResult();
            } else {
                herAttachmentSelection = null;
                herPage.onComposerAttachmentsResult(null);
            }
        }
    }

    private void followSkillArchiveResult() {
        if (!resumed || !coreReady || !haveWorld || skillArchiveSelection == null) return;
        SkillArchiveSelection selection = skillArchiveSelection;
        skillArchiveSelection = null;
        boolean same = page == Page.HER && initialized() && !removed()
                && client.isWorkspaceDevice(selection.owner(), selection.device()) && herPage.skillArchivePickerPending();
        herPage.onSkillArchiveResult(same ? selection.uri() : null);
    }

    private void followHerAttachmentResult() {
        if (!resumed || !coreReady || !haveWorld || herAttachmentSelection == null) return;
        HerAttachmentSelection selection = herAttachmentSelection;
        herAttachmentSelection = null;
        boolean same = page == Page.HER && initialized() && !removed()
                && client.isWorkspaceDevice(selection.owner(), selection.device());
        herPage.onComposerAttachmentsResult(same ? selection.data() : null);
    }

    private boolean acceptInvite(Intent intent) {
        Uri data = intent == null ? null : intent.getData();
        if (data == null || !Intent.ACTION_VIEW.equals(intent.getAction())) return false;
        if ("hermesh".equals(data.getScheme()) && "invite".equals(data.getHost())) {
            pendingInvite = data.toString();
            return true;
        } else {
            PairingAppLink.Parsed link = PairingAppLink.parse(data.toString());
            if (link != null && link.kind() == PairingAppLink.Kind.INVITE) {
                intent.setData(null);
                if (!link.value().isEmpty()) {
                    pendingInvite = link.value();
                    return true;
                }
            }
        }
        return false;
    }

    private void watchNetwork() {
        if (connectivity == null) return;
        networkCallback = new ConnectivityManager.NetworkCallback() {
            private void refresh() {
                handler.post(() -> {
                    if (networkCallback != this) return;
                    handler.removeCallbacks(publishNetwork);
                    handler.postDelayed(publishNetwork, 250);
                });
            }

            @Override public void onAvailable(Network network) { refresh(); }

            @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                refresh();
            }

            @Override public void onLinkPropertiesChanged(Network network, LinkProperties link) { refresh(); }

            @Override public void onLost(Network network) { refresh(); }
        };
        try {
            connectivity.registerDefaultNetworkCallback(networkCallback);
            handler.postDelayed(publishNetwork, 250);
        } catch (RuntimeException inaccessible) {
            networkCallback = null;
        }
    }

    private void publishNetwork() {
        if (connectivity == null || networkCallback == null) return;
        Network network = connectivity.getActiveNetwork();
        NetworkCapabilities caps = network == null ? null : connectivity.getNetworkCapabilities(network);
        LinkProperties link = network == null ? null : connectivity.getLinkProperties(network);
        boolean cellularOnly = caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                && !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                && !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET);
        if (Objects.equals(lastNetwork, network) && Objects.equals(lastLink, link)
                && Boolean.valueOf(cellularOnly).equals(lastCellularOnly)) return;
        lastNetwork = network;
        lastLink = link;
        lastCellularOnly = cellularOnly;
        client.networkChanged(cellularOnly);
    }

    @Override public void onWorld(JSONObject snapshot) {
        boolean first = !haveWorld;
        boolean before = initialized();
        String oldOwner = status().optString("ownerId");
        JSONObject nextStatus = object(snapshot, "status");
        String newOwner = nextStatus.optString("ownerId");
        if (before && !oldOwner.equals(newOwner)) {
            resetWorkspaceView();
            before = false;
            first = true;
        } else if (before && (nextStatus.optBoolean("removed")
                || nextStatus.optBoolean("signedOut")
                || !status().optString("deviceKeyId").equals(nextStatus.optString("deviceKeyId")))) {
            herFamilyArchive.invalidate();
            workspaceDrawer.dismiss();
            dismissWelcomeOptions();
            requestsUi.dismiss();
            codingPlanReview.clear();
            sessionFiles.dismiss();
            sessionImages.invalidate();
            conversationMedia.dismiss();
            onboardingNotifications.cancel();
            onboardingNotificationSettings = null;
            sessionModels.dismiss();
            sessionModes.dismiss();
            sessionRetry.dismiss();
            sessionFork.dismiss();
            sessionWholeFork.dismiss();
            dismissRewind();
            sessionSendMenu.dismiss();
            backgroundTasks.update("", "", null, null);
            dismissGrantPage();
            signer.clearWorkspaceChanges();
        }
        world = snapshot;
        if (executionNetworkPanel != null && !executionNetworkPanel.current().getAsBoolean()) dismissExecutionNetwork();
        if (grantsPage != null) grantsPage.update();
        if (agentPairingReview != null) agentPairingReview.update();
        for (Runnable watcher : List.copyOf(herHandoffWatches)) watcher.run();
        startSessionDialog.updateWorld(snapshot);
        haveWorld = true;
        followLinuxInstallSignIn();
        codingNoticeAnswer.refresh();
        sessionImages.refresh();
        firstOwnerGuide.update();
        machinePairingReview.dismissIfChanged(nextStatus);
        trustedDeviceReview.dismissIfChanged(nextStatus);
        if (page == Page.SETTINGS) updateTrustedDeviceSetup(false);
        machineJoining.update();
        handler.post(agentFirstTask::update);
        approvalScanNeedsWorld = false;
        if (scannedApproval != null) handler.post(this::followScannedApproval);
        if (first || !oldOwner.equals(newOwner)) scheduleWorkspaceCleanup();
        workspaceErase.update();
        herEnvironmentPower.update(world);
        if (page == Page.SCREEN && screenViewer != null
                && (!initialized() || removed() || !screenViewer.owner().equals(newOwner))) {
            navigate(Page.MACHINES);
        }
        pushRegistration.update(status());
        publishPushViewing();
        if (pendingPush != null) handler.post(this::followPushIntent);
        if (pendingApproval != null) handler.post(this::followApprovalLink);
        if (!resumeSavedOwner.isEmpty() && resumeSavedOwner.equals(newOwner)) {
            resumeSavedOwner = "";
            handler.post(() -> {
                if (newOwner.equals(status().optString("ownerId")) && status().optBoolean("signedOut")
                        && !removed() && page == Page.START) startHostedSignIn();
            });
        }
        sessionLibrary.setWorkspace(status().optString("ownerId"));
        if ("sync".equals(lastErrorOperation) || "start".equals(lastErrorOperation)) clearError();
        followHostedCallback();
        if (removed()) {
            if (page != Page.START) navigate(Page.START);
            else renderStart();
            return;
        }
        if (!before && initialized()) {
            pendingPairOperation = false;
            pairing = pairingToResume = null;
            pendingInvite = pairingAddress = "";
            if (first && !newOwner.isEmpty() && newOwner.equals(settingsResumeOwner)
                    && settingsResumeDevice.equals(nextStatus.optString("deviceKeyId"))) {
                settingsResumeOwner = settingsResumeDevice = "";
                navigate(Page.SETTINGS);
            } else if (first && !sessionId.isEmpty()) {
                String id = sessionId, machine = machineId;
                openSession(id, machine);
            } else {
                settingsResumeOwner = settingsResumeDevice = "";
                navigate(Page.SESSIONS);
            }
            maybeShowFirstOwnerGuide();
            return;
        }
        if (before && !initialized()) {
            sessionId = machineId = "";
            conversation = null;
            navigate(Page.START);
            return;
        }
        if (first && !initialized()) {
            if (pairingToResume != null) {
                JSONObject previous = pairingToResume;
                pairingToResume = null;
                client.resumeJoin(previous);
            } else if (!pendingInvite.isEmpty()) {
                navigate(Page.JOIN);
            }
        }
        switch (page) {
            case START: renderStart(); break;
            case SESSIONS: renderSessions(); maybeShowFirstOwnerGuide(); break;
            case MACHINES: renderMachines(); break;
            case HER:
                herPage.updateWorld(world);
                releaseLostHerPicker();
                followSkillArchiveResult();
                followHerAttachmentResult();
                break;
            case OVERVIEW: renderOverview(); break;
            case SETTINGS: renderSettings(); break;
            case CONVERSATION: renderSessions(); scheduleConversation(); backgroundTasks.refreshActions(); break;
            default: break;
        }
    }

    private void cancelHostedFlow() {
        hostedSignIn.cancel();
        pendingHosted = null;
        clearHostedSetup();
        hostedError = "";
        resumeSavedOwner = "";
        checkingSignIn = false;
    }

    private void scheduleWorkspaceCleanup() {
        cleanupRetries = 0;
        handler.removeCallbacks(cleanErasedWorkspaces);
        handler.post(cleanErasedWorkspaces);
    }

    private void cleanErasedWorkspaces() {
        if (haveWorld && WorkspaceCleanup.finish(this, status().optString("ownerId"), codingDrafts)
                && ++cleanupRetries <= 3) handler.postDelayed(cleanErasedWorkspaces, 2_000);
    }

    private void resetWorkspaceView() {
        herFamilyArchive.invalidate();
        selfHostedRelaySetup.cancel();
        sessionActions.dismissDiff();
        codingNoticeAnswer.dismiss();
        onboardingNotifications.cancel();
        onboardingNotificationSettings = null;
        firstOwnerGuide.dismiss();
        cancelHostedFlow();
        machinePairingReview.dismiss();
        trustedDeviceReview.dismiss();
        workspaceErase.dismiss();
        sessionModels.dismiss();
        sessionModes.dismiss();
        sessionRetry.dismiss();
        sessionFork.dismiss();
        sessionWholeFork.dismiss();
        dismissRewind();
        backgroundTasks.update("", "", null, null);
        dismissGrantPage();
        signer.clearWorkspaceChanges();
        pushRegistration.suspendProfile();
        pendingPush = null;
        pendingApproval = null;
        if (accountDeletionDialog != null) accountDeletionDialog.dismiss();
        if (machinePairingGuide != null) machinePairingGuide.dismiss();
        connectorAuth.cancel();
        chatGptAuth.cancel();
        herEnvironmentPower.dismiss();
        herPage.resetDeliveryPreview();
        pendingInvite = pairingAddress = sessionId = machineId = herMachine = herSession = "";
        pairing = pairingToResume = conversation = null;
        pendingPairOperation = sendPending = showArchived = false;
        savedWorkspaceLookup = null;
        startSessionDialog.dismiss();
        query = "";
        world = new JSONObject();
        haveWorld = false;
        archiveChange = null;
        handler.removeCallbacks(hideExpiredArchive);
        sessionFiles.dismiss();
        sessionInfo.dismiss();
        sessionListScroll = null;
        sessionListPosition = 0;
        sessionQueue.dismiss();
        sessionCheckpoints.dismiss();
        navigate(Page.START);
    }

    @Override public void onConversation(JSONObject projection) {
        JSONObject current = object(projection, "session");
        if (page != Page.CONVERSATION || !sessionId.equals(current.optString("sessionId"))
                || !machineId.equals(current.optString("machineId"))) return;
        sessionQueue.update(current);
        conversation = projection;
        conversationMedia.updateImageScope();
        if ("loadEarlierMessages".equals(lastErrorOperation)
                && (displayedFirstSeq > 0 && projection.optLong("historyPrependBefore") == displayedFirstSeq
                    || !projection.optBoolean("hasEarlierItems"))) clearError();
        backgroundTasks.update(status().optString("ownerId"), status().optString("deviceKeyId"), current, projection);
        if ("openSession".equals(lastErrorOperation)) clearError();
        sampleSessionGit();
        scheduleConversation();
    }

    @Override public void onSessionReplacement(String provisionalId, JSONObject session) {
        if (page == Page.CONVERSATION && sessionId.equals(provisionalId)
                && machineId.equals(session.optString("machineId"))) {
            sessionReplacement = new SessionReplacement(provisionalId, session);
            followSessionReplacement();
        }
    }

    private void followSessionReplacement() {
        SessionReplacement replacement = sessionReplacement;
        if (replacement == null || page != Page.CONVERSATION || !sessionId.equals(replacement.provisionalId)
                || sendPending || sessionAttachments.isReading()) return;
        String owner = status().optString("ownerId");
        String next = replacement.session.optString("sessionId");
        boolean sourceHasDraft = !codingDrafts.get(owner, sessionId).isEmpty()
                || sessionAttachments.hasDraft(owner, sessionId);
        boolean conflict = sourceHasDraft && (!codingDrafts.get(owner, next).isEmpty()
                || sessionAttachments.hasDraft(owner, next));
        boolean kept = conflict;
        if (sourceHasDraft && !conflict) {
            CodingDrafts.Replacement files = sessionAttachments.followReplacement(owner, sessionId, next);
            if (files == CodingDrafts.Replacement.BUSY) return;
            kept = files == CodingDrafts.Replacement.CONFLICT || files == CodingDrafts.Replacement.FAILED;
            if (!kept) {
                CodingDrafts.Replacement text = codingDrafts.followReplacement(owner, sessionId, next);
                kept = text == CodingDrafts.Replacement.CONFLICT || text == CodingDrafts.Replacement.FAILED;
            }
        }
        openSession(next, replacement.session.optString("machineId"));
        if (kept) toast(t("The original draft was kept separately because it couldn't be moved.",
                "原草稿无法移到正式会话，已单独保留。"));
    }

    @Override public void onPairing(JSONObject update) {
        String stage = update.optString("stage");
        JSONObject previous = pairing;
        pairing = update;
        if ("complete".equals(stage)) {
            pendingPairOperation = false;
            if (initialized()) navigate(Page.SESSIONS);
        } else if ("failed".equals(stage)) {
            pendingPairOperation = false;
            if (page == Page.PAIR) navigate(pairingOrigin);
        } else if ("cancelled".equals(stage)) {
            pendingPairOperation = false;
        } else if (!initialized()) {
            pendingPairOperation = "requesting".equals(stage);
            if (page != Page.PAIR) navigate(Page.PAIR);
            else if (previous == null || !stage.equals(previous.optString("stage"))
                    || !update.optString("approvedBy").equals(previous.optString("approvedBy"))
                    || !update.optString("verificationCode").equals(previous.optString("verificationCode"))) {
                renderPair();
            }
        }
    }

    @Override public void onError(String operation, String message) {
        if ("signOut".equals(operation) || "leave".equals(operation)) {
            pushRegistration.resumeProfile(status());
        }
        if ("start".equals(operation)) {
            bootFailed = true;
            renderStart();
        }
        if ("sessionDeleted".equals(operation) && page == Page.CONVERSATION) {
            navigate(Page.SESSIONS);
        }
        if ("send".equals(operation) || "interruptAndSend".equals(operation)) {
            if ("interruptAndSend".equals(operation)) {
                message = t("Could not confirm interruption and delivery. Check the conversation before sending again.",
                        "无法确认中断和发送结果。再次发送前请查看会话。");
            }
            sendPending = false;
            if (page == Page.CONVERSATION) updateComposerControls();
            handler.post(this::followSessionReplacement);
        }
        if (page == Page.JOIN || page == Page.SETUP || page == Page.PAIR) {
            pendingPairOperation = false;
            if (page == Page.PAIR && pairing != null && "requesting".equals(pairing.optString("stage"))) {
                pairing = null;
                navigate(pairingOrigin);
            }
        }
        lastErrorOperation = operation;
        setError(message.isEmpty() ? t("The operation failed.", "操作失败。") : message);
    }

    @Override public void onOperationComplete(String operation, JSONObject result) {
        if (operation.equals(lastErrorOperation)) clearError();
        if ("firstOwnerSetup".equals(operation)) {
            firstOwnerGuide.recordCreatedOwner(result);
            onboardingNotifications.arm(result);
            maybeShowFirstOwnerGuide();
            if (page == Page.OVERVIEW) renderOverview();
        } else if ("trustedDeviceJoined".equals(operation)) {
            onboardingNotifications.arm(result);
            maybeShowFirstOwnerGuide();
        } else if ("send".equals(operation)) {
            sendPending = false;
            if (page == Page.CONVERSATION && composer != null) {
                sessionQuotes.clear(status().optString("ownerId"), sessionId);
                composer.setText("");
                forceBottom = true;
                updateComposerControls();
                if (result.optBoolean("queuedOffline"))
                    toast(t("Queued for when the machine returns.", "已排队，机器恢复连接后发送。"));
            }
            handler.post(this::followSessionReplacement);
        } else if ("removeDevice".equals(operation)) {
            toast(t("Trusted device removed.", "已移除可信设备。"));
        }
    }

    private void navigate(Page target) {
        herFamilyArchive.dismissReview();
        if (target != Page.START) linuxInstallSignIn = false;
        selfHostedRelaySetup.cancel();
        sessionActions.dismissDiff();
        codingNoticeAnswer.dismiss();
        if (target != page) firstOwnerGuide.dismiss();
        sessionFailureRecovery.dismiss();
        trustedDeviceSetup.dismiss();
        if (target != Page.CONVERSATION) herCardReturn = null;
        if (target != Page.SESSIONS) firstComputer.reset();
        trustedDeviceInvite++;
        handler.removeCallbacks(sampleGitViewport);
        gitRefresh.leave();
        clearSessionPull();
        sessionPullRefresh = null;
        gitSessionRows.clear();
        workspaceDrawer.dismiss();
        dismissWelcomeOptions();
        sessionSendMenu.dismiss();
        backgroundTasks.dismiss();
        if (target != Page.HER && skillArchiveSelection != null) {
            skillArchiveSelection = null;
            herPage.onSkillArchiveResult(null);
        }
        if (target != Page.HER && herAttachmentSelection != null) {
            herAttachmentSelection = null;
            herPage.onComposerAttachmentsResult(null);
        }
        if (target != Page.SETTINGS) workspaceErase.dismiss();
        if (target != Page.SETTINGS) {
            approvalCameraScope = null;
            scannedApproval = null;
            machinePairingReview.dismiss();
            trustedDeviceReview.dismiss();
            dismissGrantPage();
            machineJoining.dismiss();
            agentFirstTask.dismiss();
        }
        if (target != page) {
            sessionModels.dismiss();
            sessionModes.dismiss();
            sessionRetry.dismiss();
            sessionFork.dismiss();
            sessionWholeFork.dismiss();
            dismissRewind();
        }
        if (page == Page.SCREEN && target != Page.SCREEN) {
            if (screenViewer != null) screenViewer.close();
            screenViewer = null;
            screenReturn = null;
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
        if (sessionListScroll != null && (page == Page.SESSIONS || sessionLayout != null && sessionLayout.isExpanded())) {
            sessionListPosition = sessionListScroll.getScrollY();
        }
        if (page == Page.OVERVIEW) overview.detach();
        if (page == Page.HER) {
            if (target != Page.HER) {
                connectorAuth.cancel();
                chatGptAuth.cancel();
            }
            herPage.hide();
            releaseLostHerPicker();
            herEnvironmentPower.dismiss();
        }
        if (page == Page.CONVERSATION && target != Page.CONVERSATION) {
            sessionReplacement = null;
            client.closeSession();
            sessionQueue.dismiss();
            sessionCheckpoints.dismiss();
            sessionId = machineId = "";
            conversation = null;
            if (codingTimeline != null) codingTimeline.clear();
            resetConversationParts();
        }
        handler.removeCallbacks(redrawConversation);
        page = target;
        lastErrorOperation = "";
        if (Build.VERSION.SDK_INT >= 33) {
            if (target == Page.START || target == Page.SESSIONS) {
                if (unregisterBack != null) unregisterBack.run();
                unregisterBack = null;
            } else if (unregisterBack == null) {
                unregisterBack = BackApi33.register(this, this::handleAppBack);
            }
        }
        dynamic = transcript = requests = composerBar = attachmentRows = quoteBar = null;
        sessionRows = sessionListTools = null;
        sessionLayout = null;
        sessionListScroll = null;
        archiveStatus = null;
        retryActions = null;
        archivedNote = null;
        scroll = attachmentPane = null;
        sessionLatest = null;
        attachmentsEditable = null;
        composer = sessionSearch = null;
        sendButton = stopButton = attachButton = null;
        topTitle = topSubtitle = null;
        root = ui.column();
        if (target == Page.START) root.setBackground(ui.gradient(0xff1c2140, WELCOME_INK, 0));
        else root.setBackgroundColor(ui.fill(BG));
        root.setLayoutParams(new FrameLayout.LayoutParams(MATCH, MATCH));
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets area = insets.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            view.setPadding(area.left, area.top, area.right, area.bottom);
            return WindowInsets.CONSUMED;
        });
        root.setFocusableInTouchMode(true);
        setContentView(root);
        Appearance.systemBars(this, target == Page.START);
        root.requestApplyInsets();
        root.requestFocus();
        switch (target) {
            case START: buildStart(); break;
            case JOIN: buildConnectionForm(false); break;
            case SETUP: buildConnectionForm(true); break;
            case PAIR: buildPair(); break;
            case SESSIONS: buildSessions(); break;
            case MACHINES: buildMachines(); break;
            case HER: buildHer(); break;
            case OVERVIEW: buildOverview(); break;
            case SETTINGS: buildSettings(); break;
            case CONVERSATION: buildConversationWindow(); break;
            case SCREEN: buildScreen(); break;
        }
        publishPushViewing();
    }

    private void publishPushViewing() {
        if (coreReady && haveWorld && page == Page.CONVERSATION) {
            PushNotifications.setViewing(status(), sessionId, machineId, "", "");
        } else {
            PushNotifications.clearViewing();
        }
    }

    @SuppressLint("GestureBackNavigation") // Android 12 and 12L predate OnBackInvokedDispatcher.
    @Override public void onBackPressed() {
        if (!handleAppBack()) super.onBackPressed();
    }

    private boolean handleAppBack() {
        switch (page) {
            case JOIN:
            case SETUP: navigate(Page.START); break;
            case PAIR: cancelPairing(); break;
            case SCREEN: returnFromScreen(); break;
            case MACHINES:
            case HER:
            case OVERVIEW:
            case SETTINGS: navigate(Page.SESSIONS); break;
            case CONVERSATION: {
                HerCardReturn source = herCardReturn;
                if (source != null && matchesDrawerWorkspace(source.owner(), source.device())) {
                    herMachine = source.machine();
                    herSession = source.conversation();
                    navigate(Page.HER);
                } else navigate(Page.SESSIONS);
                break;
            }
            default: return false;
        }
        return true;
    }

    private void header(String title, String subtitle, boolean back, String rightGlyph,
            String rightDescription, Runnable rightAction) {
        header(title, subtitle, back, rightGlyph, rightDescription, rightAction, null);
    }

    private void header(String title, String subtitle, boolean back, String rightGlyph,
            String rightDescription, Runnable rightAction, View secondAction) {
        LinearLayout header = ui.row();
        ui.pad(header, 18, 8, 18, 10);
        boolean welcome = page == Page.START;
        if (back) {
            ui.add(header, ui.icon("back", t("Back", "返回"), INK, SURFACE, this::handleAppBack), 48, 48);
            ui.space(header, 12);
        } else if (page == Page.SESSIONS || page == Page.MACHINES || page == Page.OVERVIEW || page == Page.HER) {
            ui.add(header, ui.icon("sidebar", t("Open menu", "打开菜单"), INK, SURFACE,
                    this::showWorkspaceDrawer), 48, 48);
            ui.space(header, 12);
        } else {
            ui.add(header, mark(), welcome ? 28 : 38, welcome ? 28 : 38);
            ui.space(header, welcome ? 8 : 10);
        }
        LinearLayout text = ui.column();
        topTitle = ui.title(title, back ? 20 : 21);
        if (welcome) topTitle.setTextColor(WELCOME_WHITE);
        ui.limit(topTitle, 1);
        ui.add(text, topTitle, MATCH, WRAP);
        topSubtitle = ui.text(subtitle, 12, MUTED, false);
        ui.limit(topSubtitle, 1);
        if (!subtitle.isEmpty()) ui.space(text, 4);
        ui.add(text, topSubtitle, MATCH, WRAP);
        topSubtitle.setVisibility(subtitle.isEmpty() ? View.GONE : View.VISIBLE);
        ui.flex(header, text);
        if (secondAction != null) {
            ui.space(header, 8);
            ui.add(header, secondAction, welcome ? WRAP : 48, 48);
        }
        if (rightGlyph != null) {
            ui.space(header, 8);
            View action = ui.icon(rightGlyph, rightDescription, INK, SURFACE, rightAction);
            ui.add(header, action, 48, 48);
        }
        ui.add(root, header, MATCH, WRAP);
        banner = ui.text("", 13, RED, true);
        ui.pad(banner, 16, 11, 16, 11);
        banner.setBackground(ui.shape(RED_LIGHT, 12, 0));
        banner.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        LinearLayout.LayoutParams errorLayout = new LinearLayout.LayoutParams(MATCH, WRAP);
        errorLayout.setMargins(ui.dp(18), 0, ui.dp(18), ui.dp(6));
        root.addView(banner, errorLayout);
        banner.setVisibility(View.GONE);
        if (page == Page.SESSIONS || page == Page.CONVERSATION) {
            archiveStatus = ui.row();
            ui.pad(archiveStatus, 14, 4, 6, 4);
            archiveStatus.setBackground(ui.shape(BLUE_LIGHT, 12, 0));
            LinearLayout.LayoutParams archiveLayout = new LinearLayout.LayoutParams(MATCH, WRAP);
            archiveLayout.setMargins(ui.dp(18), 0, ui.dp(18), ui.dp(6));
            root.addView(archiveStatus, archiveLayout);
            showArchiveStatus();
        }
    }

    private void mountBody(LinearLayout body) {
        scroll = ui.scroll(body);
        ui.flex(root, scroll);
    }

    private LinearLayout body() {
        LinearLayout body = ui.column();
        ui.pad(body, 18, 8, 18, 20);
        return body;
    }

    private void buildStart() {
        welcomeDemo = welcomeAction(t("Try it first", "先体验"), false,
                () -> startActivityForResult(new Intent(this, DemoActivity.class), DEMO));
        header("Hermesh", "", false, null, null, null, welcomeDemo);
        dynamic = body();
        mountBody(dynamic);
        renderStart();
    }

    private void renderStart() {
        if (dynamic == null || page != Page.START) return;
        dynamic.removeAllViews();
        boolean available = haveWorld && !bootFailed && !removed() && !status().optBoolean("signedOut");
        welcomeDemo.setVisibility(available ? View.VISIBLE : View.GONE);
        TextView title = ui.title(t("Welcome to Hermesh", "欢迎使用 Hermesh"), 32);
        title.setTextColor(WELCOME_WHITE);
        ui.add(dynamic, title, MATCH, WRAP);
        ui.space(dynamic, 6);
        ui.add(dynamic, ui.text(t("A dedicated assistant and a securely connected agent team, moving work forward wherever you are.",
                "配备专属助手和安全连接的智能体团队，无论身在何处，都能推进工作。"), 15, WELCOME_MUTED, false), MATCH, WRAP);
        if (available) {
            ui.space(dynamic, 14);
            LinearLayout preview = ui.column();
            ui.pad(preview, 14, 12, 14, 12);
            preview.setBackground(ui.shape(0xff131316, 18, WELCOME_HAIRLINE));
            ui.add(preview, ui.eyebrow(t("Her · Example", "Her · 示例"), 0xff9db0ff), MATCH, WRAP);
            ui.space(preview, 5);
            ui.add(preview, ui.text(t("Her coordinates your coding sessions while you’re away.",
                    "离开电脑时，Her 可以协调你的编码会话。"), 14, WELCOME_WHITE, false), MATCH, WRAP);
            ui.add(dynamic, preview, MATCH, WRAP);
        }
        ui.space(dynamic, 20);
        JSONObject erased = status().optJSONObject("erased");
        if (erased != null && !erased.optString("eraseId").isEmpty()) {
            String detail = array(erased, "pending").length() > 0
                    ? t("Some devices had not confirmed the erase. Check those devices before using them again.",
                            "部分设备尚未确认清除。再次使用前，请在这些设备上检查。")
                    : t("Set up or join a workspace to use Hermesh again.", "设置或加入工作台后即可继续使用 Hermesh。");
            ui.add(dynamic, welcomeNotice(t("Workspace erased", "工作台已清除"), detail), MATCH, WRAP);
            ui.space(dynamic, 12);
        }
        if (bootFailed) {
            ui.add(dynamic, welcomeAction(t("Retry starting Hermesh", "重试启动 Hermesh"), true, () -> {
                client.stop();
                clearError();
                startCore();
            }), MATCH, WRAP);
        } else if (!haveWorld) {
            ui.add(dynamic, welcomeNotice(t("Starting Hermesh", "正在启动 Hermesh"),
                    t("Preparing the local connection service.", "正在准备本机连接服务。")),
                    MATCH, WRAP);
        } else if (removed()) {
            ui.add(dynamic, welcomeNotice(t("This device was removed", "此设备已被移除"),
                    t("Reset the device before you pair it again.", "重新配对前，请先重置此设备。")),
                    MATCH, WRAP);
            ui.space(dynamic, 12);
            ui.add(dynamic, welcomeAction(t("Reset this device", "重置此设备"), false, this::confirmLeave), MATCH, WRAP);
            workspaceSwitcher();
        } else if (status().optBoolean("signedOut")) {
            ui.add(dynamic, welcomeAction(t("Sign in again", "重新登录"), true, this::startHostedSignIn), MATCH, WRAP);
            ui.space(dynamic, 10);
            ui.add(dynamic, welcomeAction(t("Scan the QR code on your computer", "扫描电脑上的二维码"), false,
                    this::openScanner), MATCH, WRAP);
            ui.add(dynamic, welcomeLink(t("More options", "更多选项"), this::showWelcomeOptions), MATCH, WRAP);
        } else {
            ui.add(dynamic, welcomeAction(t("Scan the QR code on your computer", "扫描电脑上的二维码"), true,
                    this::openScanner), MATCH, WRAP);
            ui.space(dynamic, 10);
            String hostedAction = hostedSetup == null ? t("Sign in with account", "使用账号登录")
                    : t("Continue account setup", "继续设置账号");
            ui.add(dynamic, welcomeAction(hostedAction, false,
                    this::startHostedSignIn), MATCH, WRAP);
            ui.space(dynamic, 10);
            ui.add(dynamic, welcomeLink(t("More options", "更多选项"), this::showWelcomeOptions), MATCH, WRAP);
            ui.space(dynamic, 18);
            boolean secure = hasSecureScreenLock();
            ui.add(dynamic, welcomeNotice(t("Only this device holds its key", "密钥仅保存在此设备"),
                    secure ? t("Screen lock is set up. Android will verify your identity during pairing.",
                            "已设置系统锁屏。配对时，Android 会验证你的身份。")
                            : screenLockExplanation()), MATCH, WRAP);
            if (!secure) {
                ui.space(dynamic, 8);
                ui.add(dynamic, welcomeAction(t("Open Android security settings", "打开 Android 安全设置"), false,
                        this::openScreenLockSettings), MATCH, WRAP);
            }
        }
    }

    private void workspaceSwitcher() {
        ui.space(dynamic, 10);
        String label = t("Workspaces on this device", "此设备上的工作台");
        ui.add(dynamic, page == Page.START ? welcomeAction(label, false, profilesPage::show)
                : ui.action(label, false, profilesPage::show), MATCH, WRAP);
    }

    private void showWelcomeOptions() {
        if (page != Page.START || !haveWorld || bootFailed || removed()
                || welcomeOptions != null && welcomeOptions.isShowing()) return;
        boolean signedOut = status().optBoolean("signedOut");
        welcomeOptions = OnboardingOtherWays.show(this, ui, signedOut, new OnboardingOtherWays.Actions(
                this::openInstallGuide, profilesPage::show, () -> navigate(Page.JOIN),
                signedOut ? profilesPage::show : () -> navigate(Page.SETUP), this::chooseAppearance));
    }

    private void dismissWelcomeOptions() {
        if (welcomeOptions == null) return;
        welcomeOptions.dismiss();
        welcomeOptions = null;
    }

    private TextView welcomeAction(String label, boolean primary, Runnable action) {
        int fill = primary ? WELCOME_WHITE : 0x17ffffff;
        int border = primary ? 0 : WELCOME_HAIRLINE;
        TextView button = ui.action(label, primary ? WELCOME_INK : WELCOME_WHITE, fill, border, action);
        button.setBackground(ui.ripple(fill, 28, border, primary ? 0x1609090b : 0x22ffffff));
        button.setMinHeight(ui.dp(50));
        return button;
    }

    private TextView welcomeLink(String label, Runnable action) {
        TextView button = ui.action(label, WELCOME_MUTED, 0, 0, action);
        button.setBackground(ui.ripple(0, 22, 0, 0x22ffffff));
        return button;
    }

    private LinearLayout welcomeNotice(String title, String detail) {
        LinearLayout notice = ui.row();
        ui.pad(notice, 12, 12, 14, 12);
        notice.setBackground(ui.shape(0xff131316, 18, WELCOME_HAIRLINE));
        ui.add(notice, ui.icon("shield", null, 0xff9db0ff, 0x1c5b79ff, null), 36, 36);
        ui.space(notice, 11);
        LinearLayout text = ui.column();
        ui.add(text, ui.text(title, 14, WELCOME_WHITE, true), MATCH, WRAP);
        ui.space(text, 4);
        ui.add(text, ui.text(detail, 13, WELCOME_MUTED, false), MATCH, WRAP);
        ui.flex(notice, text);
        return notice;
    }

    private void buildConnectionForm(boolean setup) {
        header(setup ? t("Relay setup", "中继设置") : t("Join workspace", "加入工作台"),
                t("TRUSTED DEVICE", "可信设备"), true, null, null, null);
        LinearLayout body = body();
        ui.add(body, hero(t("CONNECT", "连接"),
                setup ? t("Set up your relay", "设置你的中继") : t("Add this Android device", "添加这台 Android 设备"),
                setup ? t("Use the relay address and claim code shown when you started the relay.",
                          "请填写中继启动时显示的地址和认领码。")
                        : t("Paste the invitation link shown by another trusted device or the workspace connection address.",
                            "粘贴另一台可信设备提供的邀请链接，或填写工作台的连接地址。")), MATCH, WRAP);
        ui.space(body, 14);
        LinearLayout form = ui.card(SURFACE, FAINT, 16);
        EditText address = field(form,
                setup ? t("Relay address", "中继地址") : t("Invitation or connection address", "邀请链接或连接地址"),
                setup ? "https://relay.example.com" : "hermesh://invite?…",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        address.setImeOptions(address.getImeOptions() | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        address.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        if (!setup && !pendingInvite.isEmpty()) address.setText(pendingInvite);
        else if (!pairingAddress.isEmpty() && pairingOrigin == (setup ? Page.SETUP : Page.JOIN)) address.setText(pairingAddress);
        if (!setup) {
            TextView httpNotice = ui.text(t(
                    "This relay uses unencrypted HTTP. Your sessions stay end-to-end encrypted, but people on this network could see the invitation or pairing details and which computers are online. Use HTTPS or continue only on a network you trust.",
                    "此中继使用未加密的 HTTP。会话仍采用端到端加密，但此网络上的其他人可能看到邀请或配对信息，以及哪些电脑在线。请使用 HTTPS，或仅在可信网络上继续。"),
                    14, AMBER, false);
            httpNotice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            Runnable showHttpNotice = () -> {
                boolean warn = false;
                try {
                    PairingAddress parsed = PairingAddress.parse(value(address));
                    warn = SelfHostedRelaySetup.plainHttp(java.net.URI.create(parsed.relay));
                } catch (IllegalArgumentException invalid) {
                    // Incomplete or invalid addresses are handled by the normal pairing action.
                }
                httpNotice.setVisibility(warn ? View.VISIBLE : View.GONE);
            };
            showHttpNotice.run();
            address.addTextChangedListener(new Changes(showHttpNotice));
            ui.add(form, httpNotice, MATCH, WRAP);
        }
        EditText claim = setup ? field(form, t("Claim code", "认领码"), t("From the relay terminal", "从中继终端获取"),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD) : null;
        if (claim != null) {
            claim.setImeOptions(claim.getImeOptions() | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
            claim.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        }
        String defaultName = Build.MODEL == null || Build.MODEL.trim().isEmpty() ? "Android" : Build.MODEL;
        EditText name = field(form, t("Device name", "设备名称"), defaultName,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        name.setText(preferences.getString("name", defaultName));
        if (setup) {
            address.addTextChangedListener(new Changes(selfHostedRelaySetup::cancel));
            claim.addTextChangedListener(new Changes(selfHostedRelaySetup::cancel));
            name.addTextChangedListener(new Changes(selfHostedRelaySetup::cancel));
        }
        ui.space(form, 4);
        ui.add(form, ui.action(setup ? t("Set up relay", "设置中继") : t("Request pairing", "请求配对"), true, () -> {
            if (pendingPairOperation) return;
            String source = value(address);
            String label = value(name);
            if (source.isEmpty()) {
                address.setError(t("Enter an address or link.", "请输入地址或链接。"));
                return;
            }
            if (setup && value(claim).isEmpty()) {
                claim.setError(t("Enter a claim code.", "请输入认领码。"));
                return;
            }
            String requestedName = label.isEmpty() ? defaultName : label;
            if (setup) {
                if (!ensureSecureScreenLock()) return;
                View origin = root;
                String owner = status().optString("ownerId"), device = status().optString("deviceKeyId");
                BooleanSupplier current = () -> resumed && root == origin && page == Page.SETUP
                        && !initialized() && !removed() && !pendingPairOperation
                        && owner.equals(status().optString("ownerId")) && device.equals(status().optString("deviceKeyId"));
                selfHostedRelaySetup.start(source, current,
                        relay -> requestPairing(relay, requestedName, value(claim)),
                        error -> onError("setup", error));
            } else resumeSavedOrJoin(source, requestedName);
        }), MATCH, WRAP);
        ui.add(body, form, MATCH, WRAP);
        mountBody(body);
    }

    private void resumeSavedOrJoin(String source, String label) {
        PairingAddress target;
        try {
            target = PairingAddress.parse(source);
        } catch (IllegalArgumentException invalid) {
            onError("join", invalid.getMessage());
            return;
        }
        withSavedWorkspace(target, profile -> {
            if (profile != null) openSavedWorkspace(profile);
            else if (status().optBoolean("signedOut")) showSwitchToJoin();
            else requestPairing(source, label, null);
        });
    }

    private void withSavedWorkspace(PairingAddress target, java.util.function.Consumer<JSONObject> proceed) {
        LinearLayout origin = root;
        if (savedWorkspaceLookup == origin) return;
        savedWorkspaceLookup = origin;
        client.profileRpc("ListProfiles", new JSONObject(), (response, error) -> {
            if (savedWorkspaceLookup != origin) return;
            savedWorkspaceLookup = null;
            if (root != origin) return;
            if (error != null) {
                onError("join", error);
                return;
            }
            for (JSONObject profile : list(response, "profiles")) {
                if (!target.owner.equals(profile.optString("ownerId")) || profile.optBoolean("machineOnly")
                        || profile.optString("id").isEmpty()) continue;
                if (!PairingAddress.sameRelay(target.relay, profile.optString("relayUrl"))) continue;
                proceed.accept(profile);
                return;
            }
            proceed.accept(null);
        });
    }

    private void showSwitchToJoin() {
        onError("join", t("To join another workspace, add an account under Workspaces on this device.",
                "要加入其他工作台，请先在「此设备上的工作台」中添加账号。"));
    }

    private void openSavedWorkspace(JSONObject profile) {
        String account = profile.optString("account");
        new AlertDialog.Builder(this)
                .setTitle(t("Open the saved workspace?", "打开已保存的工作台？"))
                .setMessage(account.isEmpty()
                        ? t("This device already has a pairing for this workspace.", "此设备已保存这个工作台的配对。")
                        : account)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Open workspace", "打开工作台"), (dialog, which) -> {
                    cancelHostedFlow();
                    if (profile.optBoolean("current")) {
                        pendingInvite = pairingAddress = "";
                        navigate(initialized() ? Page.SESSIONS : Page.START);
                        if (status().optBoolean("signedOut") && !removed()) startHostedSignIn();
                        return;
                    }
                    pendingPairOperation = true;
                    pushRegistration.suspendProfile();
                    client.profileRpc("SwitchProfile", new JSONObject(Map.of("id", profile.optString("id"))),
                            (response, error) -> {
                        pendingPairOperation = false;
                        if (error == null) {
                            resetWorkspaceView();
                            if (profile.optBoolean("signedOut")) resumeSavedOwner = profile.optString("ownerId");
                        } else {
                            pushRegistration.resumeProfile(status());
                            onError("join", error);
                        }
                    });
                }).show();
    }

    private void requestPairing(String source, String label, String claim) {
        if (!ensureSecureScreenLock()) return;
        cancelHostedFlow();
        pendingPairOperation = true;
        pairingOrigin = claim == null ? Page.JOIN : Page.SETUP;
        pairingAddress = source;
        pendingInvite = "";
        preferences.edit().putString("name", label).apply();
        clearError();
        toast(t("Starting secure pairing…", "正在发起安全配对…"));
        if (claim == null) client.join(source, label);
        else client.setup(source, claim, label);
    }

    private boolean ensureSecureScreenLock() {
        if (!hasSecureScreenLock()) {
            new AlertDialog.Builder(this)
                    .setTitle(t("Screen lock required to pair", "配对需要安全锁屏"))
                    .setMessage(screenLockExplanation())
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(t("Open settings", "打开设置"), (dialog, which) -> openScreenLockSettings())
                    .show();
            return false;
        }
        return true;
    }

    private boolean hasSecureScreenLock() {
        KeyguardManager keyguard = getSystemService(KeyguardManager.class);
        return keyguard != null && keyguard.isDeviceSecure();
    }

    private String screenLockExplanation() {
        return t("Android reports no screen lock PIN, pattern, or password for the profile running Hermesh. Set one before pairing.",
                "Android 未在 Hermesh 所在的用户或工作资料中检测到锁屏 PIN、图案或密码。请设置后再配对。");
    }

    private void openScreenLockSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_SECURITY_SETTINGS));
        } catch (android.content.ActivityNotFoundException error) {
            onError("screenLock", t("Open Android Settings to check your screen lock.",
                    "请在 Android 系统设置中检查锁屏。"));
        }
    }

    private void buildPair() {
        header(t("Pair device", "配对设备"), t("TRUSTED DEVICE", "可信设备"), true, null, null, null);
        dynamic = body();
        mountBody(dynamic);
        renderPair();
    }

    private void renderPair() {
        if (dynamic == null || page != Page.PAIR) return;
        dynamic.removeAllViews();
        JSONObject step = pairing == null ? new JSONObject() : pairing;
        String stage = step.optString("stage");
        boolean match = "match".equals(stage);
        boolean waiting = "waiting".equals(stage);
        String approver = step.optString("approvedBy");
        ui.add(dynamic, hero(t("PAIRING", "设备配对"),
                match ? t("Confirm approval", "确认授权") : waiting ? t("Waiting for approval", "等待授权")
                        : t("Connecting this device", "正在连接此设备"),
                match ? t("Enter the two digits shown on the device that approved this request.",
                          "请输入批准请求的设备上显示的两位数字。")
                        : waiting ? t("Open Hermesh on an existing trusted device to approve this request.",
                                      "请在现有可信设备上打开 Hermesh，批准这次请求。")
                        : t("Follow the system prompt to verify your identity.", "请按系统提示完成身份验证。")),
                MATCH, WRAP);
        ui.space(dynamic, 14);
        if (match) {
            LinearLayout form = ui.card(SURFACE, FAINT, 16);
            if (!approver.isEmpty()) {
                ui.add(form, ui.text(t("Approved by: ", "批准设备：") + approver, 14, MUTED, false), MATCH, WRAP);
                ui.space(form, 12);
            }
            EditText digits = field(form, t("Two-digit code", "两位验证码"), "00", InputType.TYPE_CLASS_NUMBER);
            digits.setFilters(new InputFilter[] {new InputFilter.LengthFilter(2)});
            ui.add(form, ui.action(t("Confirm and join", "确认并加入"), true, () -> {
                if (pendingPairOperation) return;
                if (!value(digits).matches("[0-9]{2}")) {
                    digits.setError(t("Enter two digits.", "请输入两位数字。"));
                    return;
                }
                clearError();
                pendingPairOperation = true;
                client.confirmJoin(value(digits));
            }), MATCH, WRAP);
            ui.add(dynamic, form, MATCH, WRAP);
        } else if (waiting) {
            String verify = step.optString("verificationCode");
            String pairingCode = step.optString("code");
            if (!verify.isEmpty()) {
                ui.add(dynamic, codeCard(t("Compare this verification code", "核对以下验证码"), verify), MATCH, WRAP);
                ui.space(dynamic, 10);
            }
            if (!pairingCode.isEmpty()) {
                ui.add(dynamic, codeCard(t("Pairing request code", "配对请求码"), pairingCode), MATCH, WRAP);
                ui.space(dynamic, 10);
            }
        }
        if (waiting || pairingOrigin != Page.SETUP) {
            ui.space(dynamic, 10);
            ui.add(dynamic, ui.action(t("Cancel pairing", "取消配对"), false, this::cancelPairing), MATCH, WRAP);
        }
    }

    private void cancelPairing() {
        if (pendingPairOperation && (pairingOrigin == Page.SETUP
                || pairing != null && "match".equals(pairing.optString("stage")))) return;
        client.cancelJoin();
        pendingPairOperation = false;
        pairing = null;
        navigate(pairingOrigin);
    }

    private void buildSessions() {
        header(t("Sessions", "会话"), "", false, "add", t("New session", "新建会话"),
                () -> startSessionDialog.show(world));
        LinearLayout details = ui.column();
        details.setGravity(Gravity.CENTER);
        ui.pad(details, 24, 15, 24, 15);
        ui.add(details, info(t("Choose a session", "选择一个会话"),
                t("Open a session from the list to see its conversation.", "从列表打开会话后，可在这里查看对话。"),
                "chat"), MATCH, WRAP);
        mountSessionLayout(sessionListView(false), details, false);
    }

    private View sessionListView(boolean sidebar) {
        LinearLayout body = body();
        if (sidebar) {
            LinearLayout heading = ui.row();
            ui.flex(heading, ui.title(t("Sessions", "会话"), 20));
            ui.add(heading, ui.icon("sidebar", t("Open menu", "打开菜单"), INK, SURFACE,
                    this::showWorkspaceDrawer), 44, 44);
            ui.add(body, heading, MATCH, WRAP);
            ui.space(body, 8);
        }
        sessionRows = ui.column();
        sessionListTools = ui.column();
        sessionSearch = sessionLibrary.addSearchControls(sessionListTools, query, text -> {
            query = text;
            renderSessions();
        }, this::renderSessions);
        ui.space(sessionListTools, 8);
        ui.add(sessionListTools, ui.action(t("New session", "新建会话"), false, () -> startSessionDialog.show(world)),
                MATCH, WRAP);
        ui.space(sessionListTools, 6);
        ui.add(sessionListTools, ui.action(t("Refresh Git status", "刷新 Git 状态"), false, () -> {
            if (sessionPullRefresh != null) sessionPullRefresh.refresh();
        }),
                MATCH, WRAP);
        ui.space(sessionListTools, 14);
        ui.add(body, sessionListTools, MATCH, WRAP);
        ui.add(body, sessionRows, MATCH, WRAP);
        sessionPullRefresh = new SessionPullRefresh(this, ui, body, this::beginSessionPull);
        sessionListScroll = sessionPullRefresh.scroll();
        sessionListScroll.setOnScrollChangeListener((view, x, y, previousX, previousY) -> sampleSessionGit());
        return sessionPullRefresh;
    }

    private void mountSessionLayout(View list, View detail, boolean selected) {
        AdaptiveSessionLayout layout = new AdaptiveSessionLayout(this, list, detail, selected);
        sessionLayout = layout;
        layout.onExpandedChanged(() -> {
            if (sessionLayout == layout) {
                if (!layout.isExpanded() && selected && sessionListScroll != null) {
                    sessionListPosition = sessionListScroll.getScrollY();
                }
                renderSessions();
                restoreSessionListPosition();
            }
        });
        ui.flex(root, layout);
        renderSessions();
        restoreSessionListPosition();
    }

    private void restoreSessionListPosition() {
        ScrollView list = sessionListScroll;
        if (list == null || sessionListPosition == 0 || list.getVisibility() == View.GONE) return;
        int y = sessionListPosition;
        list.post(() -> { if (list == sessionListScroll) list.scrollTo(0, y); });
    }

    private void renderSessions() {
        sampleSessionGit();
        LinearLayout rows = sessionRows;
        if (rows == null || (page != Page.SESSIONS
                && (page != Page.CONVERSATION || sessionLayout == null || !sessionLayout.isExpanded()))) return;
        rows.removeAllViews();
        gitSessionRows.clear();
        List<JSONObject> sessions = list(world, "sessions");
        long needsYou = sessions.stream().filter(s -> sessionStatus(s).equals("WAITING_INPUT")).count();
        long running = sessions.stream().filter(this::running).count();
        String context = needsYou + t(" need you", " 待处理") + "  ·  " + running + t(" in progress", " 进行中");
        if (page == Page.SESSIONS) {
            ui.add(rows, hero(connected() ? t("RELAY CONNECTED", "中继已连接") : t("RECONNECTING", "正在重新连接"),
                    t("Sessions", "会话"), context), MATCH, WRAP);
        } else ui.add(rows, ui.text(context, 13, MUTED, false), MATCH, WRAP);
        PairingApprovalScan.Scope pairingScope = PairingApprovalScan.Scope.from(status());
        long approvals = list(world, "pairings").stream().filter(request -> visiblePairing(pairingScope, request)).count();
        if (approvals != 0) {
            ui.space(rows, 9);
            ui.add(rows, itemRow("shield", t("Pairing requests", "设备配对请求"),
                    t("Review requests in Settings.", "在设置中查看待处理请求。"), "",
                    ui.pill(Long.toString(approvals), AMBER, AMBER_LIGHT), () -> navigate(Page.SETTINGS)), MATCH, WRAP);
        }
        boolean onboarding = firstComputer.render(rows, world, currentFirstComputer(pairingScope), this::renderSessions);
        if (sessionListTools != null) sessionListTools.setVisibility(onboarding ? View.GONE : View.VISIBLE);
        if (onboarding) return;
        ui.space(rows, 15);
        LinearLayout tools = ui.row();
        ui.flex(tools, ui.eyebrow(showArchived ? t("ALL SESSIONS", "全部会话") : t("RECENT ACTIVITY", "最近活动"), MUTED));
        ui.add(tools, ui.action(showArchived ? t("Hide archived", "隐藏已归档") : t("Show archived", "显示已归档"),
                false, () -> { showArchived = !showArchived; renderSessions(); }), WRAP, WRAP);
        ui.add(rows, tools, MATCH, WRAP);
        ui.space(rows, 9);
        List<SessionLibrary.Group> groups = sessionLibrary.groups(sessions, list(world, "machines"), query, showArchived);
        if (groups.isEmpty()) {
            String description = t("Try a different search or change the filters.",
                    "可以换个关键词或调整筛选条件。");
            ui.add(rows, info(t("No sessions to show", "没有可显示的会话"), description, "chat"), MATCH, WRAP);
        }
        for (SessionLibrary.Group group : groups) {
            if ("results".equals(group.id())) section(rows, group.title());
            else if (!"none".equals(group.id()) && !group.title().isEmpty()) {
                ui.add(rows, ui.action((group.collapsed() ? "▸ " : "▾ ") + group.title(), false, () -> {
                    sessionLibrary.toggle(group.id());
                    renderSessions();
                }), MATCH, WRAP);
                ui.space(rows, 6);
            }
            if (!group.collapsed()) {
                for (JSONObject session : group.rows()) addSessionFamily(rows, group, session);
            }
        }
        if (world.optBoolean("hasEarlierSessions")) {
            ui.space(rows, 4);
            ui.add(rows, ui.action(t("Load earlier sessions", "加载更早会话"), false,
                    client::loadEarlierSessions), MATCH, WRAP);
        }
    }

    private void addSessionFamily(LinearLayout rows, SessionLibrary.Group group, JSONObject parent) {
        List<JSONObject> children = group.children(parent);
        boolean collapsed = !children.isEmpty() && sessionLibrary.familyCollapsed(parent);
        addSessionRow(rows, parent, group.family());
        if (children.isEmpty()) return;
        String owner = status().optString("ownerId"), device = status().optString("deviceKeyId");
        String machine = parent.optString("machineId"), id = parent.optString("sessionId");
        LinearLayout tree = ui.column();
        ui.pad(tree, 24, 0, 0, 5);
        int count = children.size();
        String label = t(count == 1 ? "1 delegated session" : count + " delegated sessions", count + " 个委派任务");
        TextView disclosure = ui.action((collapsed ? "▸ " : "▾ ") + label, false, () -> {
            if (!matchesDrawerWorkspace(owner, device)) return;
            sessionLibrary.toggleFamily(machine, id);
            renderSessions();
        });
        disclosure.setContentDescription((collapsed ? t("Show ", "展开") : t("Hide ", "收起")) + label);
        ui.add(tree, disclosure, MATCH, WRAP);
        if (!collapsed) {
            ui.space(tree, 4);
            SessionFamily.Slice childSlice = sessionLibrary.visibleChildren(group, parent, sessionId);
            for (JSONObject child : childSlice.visible()) addSessionRow(tree, child, group.family());
            if (childSlice.hiddenCount() != 0) {
                ui.add(tree, ui.action(t("Show more", "显示更多"), false, () -> {
                    if (!matchesDrawerWorkspace(owner, device)) return;
                    sessionLibrary.expandFamily(parent);
                    renderSessions();
                }), MATCH, WRAP);
            }
        }
        ui.add(rows, tree, MATCH, WRAP);
    }

    private void addSessionRow(LinearLayout rows, JSONObject session, SessionFamily family) {
        String id = session.optString("sessionId");
        if (id.isEmpty()) return;
        String excerpt = sessionLibrary.showPreview()
                ? object(session, "progress").optString("lastMessageExcerpt") : "";
        String details = sessionLibrary.showMetadata()
                ? joinLabels(session.optString("projectId"), session.optString("agent"), time(session.optString("updatedAt")))
                : "";
        View badge = statusPill(session);
        if (family.summary(session).count() != 0) {
            badge = switch (family.mark(session, Set.of())) {
                case WAITING -> ui.pill(t("Needs you", "待处理"), AMBER, AMBER_LIGHT);
                case FAILED -> ui.pill(t("Failed", "运行失败"), RED, RED_LIGHT);
                default -> family.summary(session).phase() == SessionFamily.Phase.ACTIVE
                        ? ui.pill(t("Running", "运行中"), BLUE_INK, BLUE_LIGHT) : badge;
            };
        }
        if (badge == null) badge = sessionLibrary.rowBadge(session);
        View row = itemRow("chat", sessionTitle(session), details, excerpt, badge, sessionLibrary.gitPreview(session), () -> {
            sessionLibrary.remember(query);
            openWorkspaceSession(session);
        });
        if (selectedSession(session.optString("machineId"), id)) {
            row.setSelected(true);
            row.setBackground(ui.ripple(BLUE_LIGHT, 17, BLUE, 0x15364fe7));
        }
        row.setOnLongClickListener(view -> {
            sessionMenu(session);
            return true;
        });
        gitSessionRows.put(row, new SessionGitRefresh.Key(session.optString("machineId"), id));
        ui.add(rows, row, MATCH, WRAP);
        ui.space(rows, 8);
    }

    private void sampleSessionGit() {
        followSessionPull();
        if (!resumed || !initialized() || !connected()) {
            handler.removeCallbacks(sampleGitViewport);
            gitRefresh.observe(null);
        } else if ((page == Page.SESSIONS || page == Page.CONVERSATION)
                && !handler.hasCallbacks(sampleGitViewport)) {
            handler.postDelayed(sampleGitViewport, 120);
        }
    }

    private SessionGitRefresh.Snapshot gitRefreshSnapshot() {
        if (!resumed || !coreReady || !initialized() || !connected()
                || page != Page.SESSIONS && page != Page.CONVERSATION) return null;
        String owner = status().optString("ownerId"), device = status().optString("deviceKeyId");
        if (!client.isWorkspaceDevice(owner, device)) return null;
        var reachable = new HashSet<String>();
        for (JSONObject machine : list(world, "machines")) {
            if (machine.optBoolean("local") || machine.optBoolean("online")
                    && !machine.optBoolean("syncing") && machine.optString("unreachable").isEmpty()) {
                reachable.add(machine.optString("machineId"));
            }
        }
        var visible = new HashSet<SessionGitRefresh.Key>();
        if (page == Page.SESSIONS || sessionLayout != null && sessionLayout.isExpanded()) {
            Rect bounds = new Rect();
            for (var row : gitSessionRows.entrySet()) {
                View child = row.getKey();
                if (child.isShown() && child.getGlobalVisibleRect(bounds)) visible.add(row.getValue());
            }
        }
        List<SessionGitRefresh.Candidate> candidates = new ArrayList<>();
        SessionGitRefresh.Key selected = page == Page.CONVERSATION
                ? new SessionGitRefresh.Key(machineId, sessionId) : null;
        if (selected != null && reachable.contains(selected.machine())) {
            SessionGitRefresh.Candidate focused = SessionGitRefresh.candidate(activeSession(), true, visible.contains(selected));
            if (focused != null) candidates.add(focused);
        }
        for (JSONObject session : list(world, "sessions")) {
            SessionGitRefresh.Key key = new SessionGitRefresh.Key(session.optString("machineId"), session.optString("sessionId"));
            if (key.equals(selected) || !reachable.contains(key.machine())) continue;
            SessionGitRefresh.Candidate entry = SessionGitRefresh.candidate(session, false, visible.contains(key));
            if (entry != null) candidates.add(entry);
        }
        return new SessionGitRefresh.Snapshot(new SessionGitRefresh.Scope(owner, device), candidates);
    }

    private void beginSessionPull() {
        SessionPullRefresh source = sessionPullRefresh;
        if (source == null || sessionPull != null) return;
        String owner = status().optString("ownerId"), device = status().optString("deviceKeyId");
        if (!resumed || !coreReady || !initialized() || !client.isWorkspaceDevice(owner, device)) {
            source.finish();
            toast(t("Connect to the session machine to refresh Git status.", "连接会话机器后可刷新 Git 状态。"));
            return;
        }
        SessionPull pending = new SessionPull(source, owner, device, new AtomicBoolean(true));
        sessionPull = pending;
        sessionPullConnecting = true;
        if (connected()) {
            followSessionPull();
        } else {
            handler.postDelayed(expireSessionPull, 12_000);
            client.reconnectSessionGit(owner, device, pending.current()::get, () -> {
                if (sessionPull == pending) sessionPullTimedOut();
            });
        }
    }

    private void followSessionPull() {
        SessionPull pending = sessionPull;
        if (pending == null) return;
        if (!resumed || pending.source() != sessionPullRefresh || !pending.source().isShown()
                || !client.isWorkspaceDevice(pending.owner(), pending.device())) {
            clearSessionPull();
        } else if (!connected()) {
            if (!sessionPullConnecting) clearSessionPull();
        } else if (sessionPullConnecting) {
            SessionGitRefresh.Snapshot view = gitRefreshSnapshot();
            if (view == null) {
                clearSessionPull();
                return;
            }
            sessionPullConnecting = false;
            handler.removeCallbacks(expireSessionPull);
            gitRefresh.refresh(view, null, result -> {
                if (sessionPull != pending) return;
                clearSessionPull();
                showGitRefreshOutcome(result);
            });
        }
    }

    private void clearSessionPull() {
        handler.removeCallbacks(expireSessionPull);
        if (sessionPull != null) sessionPull.current().set(false);
        sessionPull = null;
        sessionPullConnecting = false;
        if (sessionPullRefresh != null) sessionPullRefresh.finish();
    }

    private void sessionPullTimedOut() {
        if (sessionPull == null || !sessionPullConnecting) return;
        clearSessionPull();
        toast(t("Could not reconnect to refresh Git status.", "未能重新连接以刷新 Git 状态。"));
    }

    private void refreshSessionGit(SessionGitRefresh.Key only) {
        SessionGitRefresh.Snapshot view = gitRefreshSnapshot();
        if (view == null) {
            toast(t("Connect to the session machine to refresh Git status.", "连接会话机器后可刷新 Git 状态。"));
            return;
        }
        gitRefresh.refresh(view, only, this::showGitRefreshOutcome);
    }

    private void showGitRefreshOutcome(SessionGitRefresh.Outcome result) {
        if (result.requested() == 0) toast(t("No sessions need a Git refresh right now.", "目前没有需要刷新 Git 状态的会话。"));
        else if (result.refreshed() == 0) toast(t("Could not refresh Git status.", "无法刷新 Git 状态。"));
        else if (result.refreshed() < result.requested()) {
            toast(t("Some sessions could not be refreshed.", "部分会话未能刷新。"));
        } else toast(t("Git status refreshed.", "已刷新 Git 状态。"));
    }

    private void buildMachines() {
        header(t("Machines", "机器"), "", false, null, null, null);
        dynamic = body();
        mountBody(dynamic);
        renderMachines();
    }

    private void buildOverview() {
        header(t("Overview", "概览"), "", false, null, null, null);
        dynamic = body();
        mountBody(dynamic);
        overviewGuideHost = ui.column();
        overviewDetails = ui.column();
        ui.add(dynamic, overviewGuideHost, MATCH, WRAP);
        ui.add(dynamic, overviewDetails, MATCH, WRAP);
        renderOverview();
    }

    private void renderOverview() {
        if (dynamic == null || overviewGuideHost == null || page != Page.OVERVIEW) return;
        overviewGuideHost.removeAllViews();
        firstOwnerGuide.render(overviewGuideHost);
        overview.render(overviewDetails, world);
    }

    private void maybeShowFirstOwnerGuide() {
        if (resumed && coreReady && haveWorld && page == Page.SESSIONS && pendingApproval == null
                && scannedApproval == null && pushPermissionOwner.isEmpty() && onboardingNotificationSettings == null
                && !onboardingNotifications.maybeShow()) {
            firstOwnerGuide.maybeShow();
        }
    }

    private void buildHer() {
        header("Her", "", false, "computer", t("View remote screen", "查看远程屏幕"),
                () -> openScreenShortcut(herPage.selectedMachineId()));
        ui.flex(root, herPage.view());
        if (coreReady) showHer();
    }

    private void showHer() {
        if (!herMachine.isEmpty()) {
            herPage.showSession(world, herMachine, herSession);
            herSession = herMachine = "";
        } else herPage.show(world);
    }

    private void renderMachines() {
        if (dynamic == null || page != Page.MACHINES) return;
        dynamic.removeAllViews();
        List<JSONObject> machines = list(world, "machines");
        long online = machines.stream().filter(m -> m.optBoolean("online")).count();
        ui.add(dynamic, hero(t("ENVIRONMENTS", "运行环境"), t("Connected machines", "工作台中的机器"),
                online + t(" online", " 台在线") + "  ·  " + machines.size() + t(" total", " 台机器")),
                MATCH, WRAP);
        ui.space(dynamic, 10);
        ui.add(dynamic, ui.action(t("Add a machine", "添加机器"), false, this::showMachinePairingGuide), MATCH, WRAP);
        ui.space(dynamic, 17);
        if (machines.isEmpty()) {
            ui.add(dynamic, info(t("No machines yet", "暂无机器"),
                    t("Pair a machine with your workspace to see its projects and agents.",
                      "将机器与工作台配对后，即可在此查看项目和智能体。"), "computer"), MATCH, WRAP);
        }
        machines.sort(Comparator.comparing((JSONObject m) -> !m.optBoolean("online"))
                .thenComparing(m -> m.optString("machineName"), String.CASE_INSENSITIVE_ORDER));
        for (JSONObject machine : machines) {
            boolean live = machine.optBoolean("online");
            JSONObject status = object(machine, "status");
            String details = joinLabels(status.optString("platform"), machine.optString("version"));
            if (!live) details = joinLabels(details, time(machine.optString("lastSeen")));
            TextView badge = live ? ui.pill(t("Online", "在线"), GREEN, GREEN_LIGHT)
                    : ui.pill(t("Offline", "离线"), MUTED, LIGHT);
            ui.add(dynamic, itemRow("computer", machineName(machine), details, machine.optString("unreachable"),
                    badge, () -> machineDetails(machine)), MATCH, WRAP);
            ui.space(dynamic, 8);
        }
    }

    private Runnable openProjectPicker(String owner, String device, JSONObject machine, JSONArray projects,
                                       BooleanSupplier current, BooleanSupplier lease,
                                       java.util.function.Consumer<JSONObject> added, Runnable closed) {
        String machineId = machine.optString("machineId");
        BooleanSupplier available = () -> resumed && current.getAsBoolean()
                && matchesDrawerWorkspace(owner, device) && connected()
                && client.isWorkspaceDevice(owner, device)
                && list(world, "machines").stream().anyMatch(row -> machineId.equals(row.optString("machineId"))
                        && StartSessionDialog.reachable(row));
        String changed = t("The selected workspace or computer changed.", "所选工作台或电脑已切换。");
        return EnvironmentSettings.showProjectPicker(this, machine, projects,
                (method, request, result) -> {
                    if (!available.getAsBoolean()) {
                        result.complete(null, changed);
                        return;
                    }
                    client.startProjectRpc(owner, device, machineId, method, request, lease, (reply, error) -> {
                        if (current.getAsBoolean()) {
                            boolean same = available.getAsBoolean();
                            result.complete(same ? reply : null, same ? error : changed);
                        }
                    });
                },
                (target, project, result) -> {
                    if (!machineId.equals(target) || !available.getAsBoolean()) {
                        result.complete(null, changed);
                        return;
                    }
                    client.projectGrantDisclosure(owner, device, target, project, (reply, error) -> {
                        if (current.getAsBoolean()) {
                            boolean same = available.getAsBoolean();
                            result.complete(same ? reply : null, same ? error : changed);
                        }
                    });
                }, available, added, closed);
    }

    private void machineDetails(JSONObject machine) {
        String owner = status().optString("ownerId");
        String device = status().optString("deviceKeyId");
        String machineId = machine.optString("machineId");
        EnvironmentSettings.show(this, machine, array(world, "projects"),
                (method, request, result) -> {
                    if (("ReleaseWorkspaces".equals(method) || "AddProject".equals(method) || "CheckAgents".equals(method))
                            && (!client.isWorkspaceDevice(owner, device)
                            || !machineId.equals(request.optString("machineId")))) {
                        result.complete(null, t("The selected workspace or computer changed.", "所选工作台或电脑已切换。"));
                    } else if ("CheckAgents".equals(method)) {
                        client.checkCodingAgents(owner, device, machineId, () -> true, result);
                    } else if ("ListMachines".equals(method)) {
                        readEnvironmentMachines(owner, device, request, result);
                    } else client.environmentRpc(owner, method, request, result);
                },
                (target, interactive) -> openScreen(owner, target, interactive),
                (target, enabled, result) -> client.setScreenPolicy(owner, target, enabled, result),
                providerMaintenance(owner, device, machineId),
                (target, project, result) -> client.projectGrantDisclosure(owner, device, target, project, result),
                herProviderHandoff(owner, device, machineId),
                (shown, parent) -> showExecutionNetwork(owner, device, machineId, shown, parent));
    }

    private Runnable showExecutionNetwork(String owner, String device, String machine, JSONObject shown,
                                          BooleanSupplier parent) {
        dismissExecutionNetwork();
        BooleanSupplier current = () -> parent.getAsBoolean() && !isFinishing() && !isDestroyed()
                && client.isWorkspaceDevice(owner, device) && noticeMachine(machine) != null;
        EnvironmentSettings.Rpc rpc = (method, request, result) -> {
            JSONObject selected = noticeMachine(machine);
            if (!current.getAsBoolean() || !resumed || !connected() || selected == null
                    || !ExecutionNetworkProxy.online(selected)) {
                result.complete(null, t("The selected workspace or computer is not available.",
                        "所选工作台或电脑不可用。"));
                return;
            }
            client.executionNetworkRpc(owner, device, machine, method, request, (reply, error) -> {
                if (current.getAsBoolean()) result.complete(reply, error);
                else result.complete(null, t("The selected workspace or computer changed.", "所选工作台或电脑已切换。"));
            });
        };
        NetworkPanel panel = new NetworkPanel(current, ExecutionNetworkPage.show(this, shown, rpc, current));
        executionNetworkPanel = panel;
        return () -> {
            if (executionNetworkPanel == panel) dismissExecutionNetwork();
        };
    }

    private void dismissExecutionNetwork() {
        NetworkPanel opened = executionNetworkPanel;
        executionNetworkPanel = null;
        if (opened != null) opened.close().run();
    }

    private void firstOwnerAgentSettings(JSONObject machine) {
        String owner = status().optString("ownerId"), device = status().optString("deviceKeyId");
        String selected = machine.optString("machineId");
        if (!resumed || !client.isWorkspaceDevice(owner, device)) return;
        JSONObject live = noticeMachine(selected);
        if (live == null) return;
        EnvironmentSettings.Rpc rpc = (method, request, result) -> {
            if (!client.isWorkspaceDevice(owner, device)
                    || !("ListMachines".equals(method) || selected.equals(request.optString("machineId")))) {
                result.complete(null, t("The selected workspace or computer changed.", "所选工作台或电脑已切换。"));
            } else if ("CheckAgents".equals(method)) {
                client.checkCodingAgents(owner, device, selected, () -> true, result);
            } else if ("ListMachines".equals(method)) {
                readEnvironmentMachines(owner, device, request, result);
            } else client.environmentRpc(owner, method, request, result);
        };
        if (ProviderMaintenancePage.isRemote(live))
            ProviderMaintenancePage.show(this, live, rpc, providerMaintenance(owner, device, selected),
                    herProviderHandoff(owner, device, selected));
        else MachineAgents.show(this, live, rpc);
    }

    private void readEnvironmentMachines(String owner, String device, JSONObject request, EnvironmentSettings.Result result) {
        String changed = t("The selected workspace or computer changed.", "所选工作台或电脑已切换。");
        if (!client.isWorkspaceDevice(owner, device)) {
            result.complete(null, changed);
            return;
        }
        client.environmentRpc(owner, "ListMachines", request, (reply, error) -> {
            boolean same = client.isWorkspaceDevice(owner, device);
            result.complete(same ? reply : null, same ? error : changed);
        });
    }

    private ProviderMaintenancePage.Submit providerMaintenance(String owner, String device, String machine) {
        return (machineId, name, operation, result) -> {
            if (!machine.equals(machineId) || !client.isWorkspaceDevice(owner, device) || !hasSecureScreenLock()) {
                result.complete(null, t("Use the original workspace and set a secure screen lock.",
                        "请回到原工作台并设置安全锁屏。"));
                return;
            }
            DeviceSigner.MaintenanceApproval approval = signer.expectMaintenance(owner, device, machineId, name, operation);
            client.maintainProvider(owner, device, machineId, operation, (reply, error) -> {
                signer.clearMaintenance(approval);
                result.complete(reply, error);
            });
        };
    }

    private ProviderMaintenancePage.HerHandoff herProviderHandoff(String owner, String device, String machine) {
        return new ProviderMaintenancePage.HerHandoff() {
            @Override public boolean ready(String machineId) {
                return machine.equals(machineId) && resumed && client.isWorkspaceDevice(owner, device)
                        && HerProviderHandoff.liveMachine(world, owner, device, machine) != null;
            }

            @Override public HerProviderHandoff.Link linked(String machineId, String provider) {
                return machine.equals(machineId) && client.isWorkspaceDevice(owner, device)
                        ? herHandoffs.lookup(owner, device, machine, provider, world) : null;
            }

            @Override public Runnable watch(Runnable changed) {
                herHandoffWatches.add(changed);
                return () -> herHandoffWatches.remove(changed);
            }

            @Override public void start(HerProviderHandoff.Target target, BooleanSupplier current,
                                        EnvironmentSettings.Result result) {
                String unavailable = t("The selected computer or Her is no longer available.",
                        "所选电脑或 Her 已不可用。");
                BooleanSupplier valid = () -> current.getAsBoolean() && ready(target.machine());
                if (!valid.getAsBoolean()) {
                    result.complete(null, unavailable);
                    return;
                }
                herHandoffSharing.request("", valid, () -> {
                    if (!valid.getAsBoolean()) {
                        result.complete(null, unavailable);
                        return;
                    }
                    String language = getResources().getConfiguration().getLocales().get(0).toLanguageTag();
                    JSONObject request = herHandoffs.pendingRequest(owner, device, target, language);
                    if (request == null) {
                        result.complete(null, unavailable);
                        return;
                    }
                    client.startHerProviderHandoff(owner, device, request, (reply, error) -> {
                        if (!client.isWorkspaceDevice(owner, device) || error != null
                                || !herHandoffs.remember(owner, device, target, request.optString("commandId"), reply)) {
                            result.complete(null, t("Could not confirm the Her conversation. Try the same request again.",
                                    "无法确认 Her 对话是否已创建。可以重试同一请求。"));
                            return;
                        }
                        JSONObject session = reply.optJSONObject("session");
                        String id = session.optString("sessionId");
                        if (list(world, "sessions").stream().noneMatch(row -> id.equals(row.opt("sessionId"))))
                            client.applySessionAction("herProviderHandoff", id, reply);
                        result.complete(reply, null);
                    });
                }, () -> result.complete(null, t("AI sharing was not allowed.", "尚未允许向 AI 分享数据。")));
            }

            @Override public void open(String machineId, String provider, HerProviderHandoff.Link shown, Runnable beforeOpen) {
                HerProviderHandoff.Link latest = linked(machineId, provider);
                if (!resumed || latest == null || !latest.session().equals(shown.session())) return;
                beforeOpen.run();
                openWorkspaceSession(latest.snapshot());
            }
        };
    }

    private void workspaceEraseRpc(String owner, String device, String method, JSONObject request,
                                   WorkspaceErase.Result result) {
        if (!WorkspaceErase.BEGIN.equals(method)) {
            client.eraseRpc(owner, device, method, request, result);
            return;
        }
        if (!client.isWorkspaceDevice(owner, device) || !hasSecureScreenLock()) {
            result.complete(null, t("Use this workspace’s trusted device with a screen lock PIN, pattern or password.",
                    "请使用此工作台的可信设备，并设置锁屏 PIN、图案或密码。"));
            return;
        }
        DeviceSigner.EraseApproval approval = signer.expectErase(owner, device);
        client.eraseRpc(owner, device, method, request, (reply, error) -> {
            signer.clearErase(approval);
            result.complete(reply, error);
        });
    }

    private boolean currentFirstComputer(PairingApprovalScan.Scope scope) {
        return resumed && coreReady && haveWorld && page == Page.SESSIONS && scope != null
                && scope.matches(status()) && client.isPairingWorkspace(scope);
    }

    private void showMachinePairingGuide() {
        JSONObject current = status();
        PairingApprovalScan.Scope selected = PairingApprovalScan.Scope.from(current);
        if (selected == null) return;
        PairingApprovalScan.Scope hosted = MachinePairingGuide.officialHostedScope(current);
        Page origin = page;
        java.util.function.BooleanSupplier stillHere = () -> resumed && coreReady && page == origin
                && selected.matches(status()) && client.isPairingWorkspace(selected);
        Runnable scan = hosted == null ? null : () -> {
            if (!stillHere.getAsBoolean() || !hosted.equals(MachinePairingGuide.officialHostedScope(status()))) return;
            navigate(Page.SETTINGS);
            openApprovalScanner(hosted);
        };
        if (machinePairingGuide != null) machinePairingGuide.dismiss();
        machinePairingGuide = MachinePairingGuide.show(this, current, () -> {
            if (stillHere.getAsBoolean()) navigate(Page.SETTINGS);
        }, () -> {
            if (!stillHere.getAsBoolean()) return;
            navigate(Page.SETTINGS);
            findPairing(selected);
        }, scan);
    }

    private void openScreen(String owner, String machineId, boolean interactive) {
        if (!coreReady || !initialized() || removed() || !owner.equals(status().optString("ownerId"))
                || !machineId.matches("m_[a-z2-7]{24}")) return;
        if (!hasSecureScreenLock()) {
            new AlertDialog.Builder(this)
                    .setTitle(t("Screen lock required", "需要安全锁屏"))
                    .setMessage(t("Set an Android PIN, pattern or password before opening a remote desktop.",
                            "打开远程桌面前，请在 Android 设置锁屏 PIN、图案或密码。"))
                    .setPositiveButton(android.R.string.ok, null).show();
            return;
        }
        for (JSONObject row : list(world, "machines")) {
            if (!machineId.equals(row.optString("machineId"))) continue;
            if (screenViewer != null) screenViewer.close();
            screenReturn = new ScreenReturn(page, owner, status().optString("deviceKeyId"), sessionId, machineId);
            screenViewer = new ScreenViewer(this, signer, owner, machineId, machineName(row), interactive,
                    this::finishBackgroundCredential);
            navigate(Page.SCREEN);
            screenViewer.start();
            return;
        }
    }

    private record ScreenReturn(Page page, String owner, String device, String session, String machine) {}

    private void returnFromScreen() {
        ScreenReturn origin = screenReturn;
        if (origin != null && client.isWorkspaceDevice(origin.owner, origin.device)) {
            if (origin.page == Page.CONVERSATION && !origin.session.isEmpty()) {
                openSession(origin.session, origin.machine);
                return;
            }
            if (origin.page == Page.HER) {
                navigate(Page.HER);
                return;
            }
        }
        navigate(Page.MACHINES);
    }

    private void openScreenShortcut(String targetMachine) {
        String owner = status().optString("ownerId"), device = status().optString("deviceKeyId");
        Page source = page;
        String sourceSession = sessionId;
        if (!client.isWorkspaceDevice(owner, device) || targetMachine.isEmpty()) {
            toast(t("Select an available computer first.", "请先选择一台可用的电脑。"));
            return;
        }
        client.environmentRpc(owner, "ListMachines", new JSONObject(), (reply, error) -> {
            if (!client.isWorkspaceDevice(owner, device) || page != source || (source == Page.CONVERSATION
                    && (!sourceSession.equals(sessionId) || !targetMachine.equals(machineId)))
                    || (source == Page.HER && !targetMachine.equals(herPage.selectedMachineId()))) return;
            JSONObject machine = screenShortcutTarget(reply, targetMachine);
            if (error != null || machine == null) {
                toast(t("This computer is not ready to share its screen.", "这台电脑目前无法共享屏幕。"));
                return;
            }
            openScreen(owner, targetMachine, false);
        });
    }

    static JSONObject screenShortcutTarget(JSONObject reply, String machineId) {
        if (reply == null || machineId == null || !machineId.matches("m_[a-z2-7]{24}")) return null;
        for (JSONObject row : list(reply, "machines")) {
            if (machineId.equals(row.optString("machineId"))
                    && EnvironmentSettings.screenState(row) == EnvironmentSettings.ScreenState.READY) return row;
        }
        return null;
    }

    private void buildScreen() {
        if (screenViewer == null) return;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        header(screenViewer.name(), screenViewer.interactive() ? t("REMOTE DESKTOP", "远程桌面")
                : t("REMOTE SCREEN · VIEW ONLY", "远程屏幕 · 仅查看"), true, null, null, null);
        ui.flex(root, screenViewer.view());
    }

    private void buildSettings() {
        header(t("Settings", "设置"), t("THIS DEVICE", "这台设备"), true, null, null, null);
        dynamic = body();
        mountBody(dynamic);
        renderSettings();
    }

    private void renderSettings() {
        if (dynamic == null || page != Page.SETTINGS) return;
        dynamic.removeAllViews();
        JSONObject status = status();
        String account = status.optString("account");
        ui.add(dynamic, hero(t("TRUSTED DEVICE", "可信设备"), t("Account and devices", "账号与设备"),
                account.isEmpty() ? t("This Android device is paired with your workspace.", "这台 Android 设备已与工作台配对。") : account),
                MATCH, WRAP);
        ui.space(dynamic, 14);
        String phase = connected() ? t("Connected", "已连接") : t("Reconnecting", "正在重新连接");
        LinearLayout connection = info(phase, status.optString("relayUrl"), "shield");
        ui.add(dynamic, connection, MATCH, WRAP);
        String url = status.optString("connectAddress");
        if (!url.isEmpty()) {
            ui.space(dynamic, 8);
            ui.add(dynamic, ui.action(t("Copy workspace connection address", "复制工作台连接地址"), false,
                    () -> copy(t("Connection address", "连接地址"), url)), MATCH, WRAP);
        }
        if (PairingApprovalScan.Scope.from(status) != null) {
            ui.space(dynamic, 8);
            ui.add(dynamic, ui.action(t("Add a trusted device", "添加可信设备"), false,
                    () -> updateTrustedDeviceSetup(true)), MATCH, WRAP);
        }
        if (connected()) {
            ui.space(dynamic, 8);
            ui.add(dynamic, ui.action(t("Enter a pairing code or link", "输入配对码或链接"), false,
                    this::findPairing), MATCH, WRAP);
            ui.space(dynamic, 8);
            ui.add(dynamic, ui.action(t("Scan a pairing code", "扫描配对二维码"), false,
                    this::openApprovalScanner), MATCH, WRAP);
        }
        ui.space(dynamic, 8);
        ui.add(dynamic, ui.action(t("Agent access and MCP", "代理授权和 MCP"), false,
                this::showAgentAccess), MATCH, WRAP);
        String console = status.optString("consoleUrl");
        if (status.optBoolean("hosted") && HostedSignIn.centerFromConsole(console) != null) {
            ui.space(dynamic, 8);
            ui.add(dynamic, ui.action(t("Web console", "网页控制台"), false,
                    () -> openWorkspaceConsole(console)), MATCH, WRAP);
        }
        ui.space(dynamic, 8);
        ui.add(dynamic, ui.action(t("Network diagnostics", "网络诊断"), false,
                () -> NetworkDiagnostics.show(this, result -> result.complete(world, null), client::reconnect)),
                MATCH, WRAP);
        ui.space(dynamic, 8);
        ui.add(dynamic, itemRow("shield", t("Notifications", "通知"), pushRegistration.description(ui),
                "", null, () -> PushSettings.show(this, pushRegistration.configured(),
                        this::enablePushNotifications, () -> {
                            pushRegistration.update(status());
                            renderSettings();
                        })), MATCH, WRAP);
        ui.space(dynamic, 8);
        ui.add(dynamic, itemRow("gear", t("Appearance", "外观"), Appearance.saved(this).title(ui),
                "", null, this::chooseAppearance), MATCH, WRAP);
        ui.space(dynamic, 16);
        PairingApprovalScan.Scope pairingScope = PairingApprovalScan.Scope.from(status);
        List<JSONObject> pending = list(world, "pairings");
        pending.removeIf(request -> !visiblePairing(pairingScope, request));
        if (!pending.isEmpty()) {
            section(dynamic, t("Pairing requests", "配对请求"));
            for (JSONObject request : pending) {
                String label = request.optString("label", t("Unnamed device", "未命名设备"));
                ui.add(dynamic, itemRow("shield", label, request.optString("platform"),
                        request.optString("verificationCode"), ui.pill(t("Pending", "待处理"), AMBER, AMBER_LIGHT),
                        () -> reviewPairing(request)), MATCH, WRAP);
                ui.space(dynamic, 8);
            }
        }
        section(dynamic, t("Trusted devices", "可信设备"));
        for (JSONObject device : list(world, "devices")) {
            String keyId = device.optString("keyId");
            boolean self = device.optBoolean("thisDevice") || keyId.equals(status.optString("deviceKeyId"));
            ui.add(dynamic, itemRow("shield", device.optString("label", t("Unnamed device", "未命名设备")),
                    device.optString("platform"), "", self ? ui.pill(t("This device", "本机"), BLUE_INK, BLUE_LIGHT) : null,
                    self || keyId.isEmpty() || !connected() ? null : () -> confirmRemoveDevice(device)), MATCH, WRAP);
            ui.space(dynamic, 8);
        }
        ui.space(dynamic, 10);
        workspaceSwitcher();
        ui.space(dynamic, 10);
        ui.add(dynamic, ui.action(t("Sign out", "退出登录"), false, () ->
                new AlertDialog.Builder(this)
                        .setTitle(t("Sign out of Hermesh?", "退出 Hermesh 登录？"))
                        .setMessage(t("This device stays trusted. Sign back in to resume syncing.",
                                      "此设备仍受信任，重新登录后可继续同步。"))
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(t("Sign out", "退出登录"), (dialog, which) -> {
                            pushRegistration.suspendProfile();
                            client.signOut();
                        })
                        .show()), MATCH, WRAP);
        ui.space(dynamic, 10);
        ui.add(dynamic, ui.action(t("Forget pairing on this device", "清除此设备上的配对"), RED, RED_LIGHT, 0,
                this::confirmLeave), MATCH, WRAP);
        if (WorkspaceErase.eligible(status) && client.isWorkspaceDevice(status.optString("ownerId"),
                status.optString("deviceKeyId"))) {
            ui.space(dynamic, 10);
            ui.add(dynamic, ui.action(t("Erase workspace…", "清除整个工作台…"), RED, RED_LIGHT, 0,
                    workspaceErase::show), MATCH, WRAP);
        }
        if (HostedAccountDeletion.browserUri(status, BuildConfig.ACCOUNT_DELETION_ORIGINS) != null) {
            ui.space(dynamic, 10);
            ui.add(dynamic, ui.action(t("Delete hosted account…", "删除托管账号…"), RED, RED_LIGHT, 0,
                    () -> accountDeletionDialog = HostedAccountDeletion.show(this, status(), this::status,
                            BuildConfig.ACCOUNT_DELETION_ORIGINS, this::openAccountDeletion)), MATCH, WRAP);
        }
    }

    private void enablePushNotifications() {
        if (!initialized() || !pushRegistration.configured()) return;
        if (pushRegistration.systemAllowed()) {
            PushSettings.setEnabled(this, true);
            PushNotifications.ensureChannels(this);
            pushRegistration.update(status());
            renderSettings();
        } else if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            if (preferences.getBoolean("pushPermissionRequested", false)
                    && !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
                openSystemNotificationSettings();
                return;
            }
            pushPermissionOwner = status().optString("ownerId");
            pushPermissionDevice = status().optString("deviceKeyId");
            preferences.edit().putBoolean("pushPermissionRequested", true).apply();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, PUSH_PERMISSION);
        } else openSystemNotificationSettings();
    }

    private void enableOnboardingNotifications(PairingApprovalScan.Scope selected) {
        if (!resumed || !selected.matches(status()) || !client.isWorkspaceDevice(selected.owner(), selected.device())) return;
        boolean requestPermission = Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                && (!preferences.getBoolean("pushPermissionRequested", false)
                    || shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS));
        if (pushRegistration.systemAllowed() || requestPermission) {
            enablePushNotifications();
            maybeShowFirstOwnerGuide();
            return;
        }
        onboardingNotificationSettings = selected;
        try {
            startActivityForResult(systemNotificationSettingsIntent(), ONBOARDING_NOTIFICATION_SETTINGS);
        } catch (RuntimeException unavailable) {
            onboardingNotificationSettings = null;
            maybeShowFirstOwnerGuide();
        }
    }

    private void openSystemNotificationSettings() {
        startActivity(systemNotificationSettingsIntent());
    }

    private Intent systemNotificationSettingsIntent() {
        return new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(request, permissions, grantResults);
        if (request != PUSH_PERMISSION) return;
        boolean same = initialized() && !pushPermissionOwner.isEmpty() && !pushPermissionDevice.isEmpty()
                && pushPermissionOwner.equals(status().optString("ownerId"))
                && pushPermissionDevice.equals(status().optString("deviceKeyId"));
        pushPermissionOwner = pushPermissionDevice = "";
        if (same && grantResults.length == 1 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            enablePushNotifications();
        }
        maybeShowFirstOwnerGuide();
    }

    private void reviewPairing(JSONObject request) {
        reviewPairing(request, null);
    }

    private void reviewPairing(JSONObject request, PairingApprovalScan.Scope scope) {
        String code = request.optString("code");
        String kind = request.optString("kind");
        if (code.isEmpty()) return;
        if ("PAIRING_KIND_MACHINE".equals(kind)) {
            PairingApprovalScan.Scope selected = scope == null ? PairingApprovalScan.Scope.from(status()) : scope;
            if (currentPairingApproval(selected)) machinePairingReview.show(selected, request);
            else onError("machinePairing", t("Reconnect to the workspace before reviewing the pairing request.",
                    "请重新连接工作台后再查看配对请求。"));
            return;
        }
        if ("PAIRING_KIND_CLIENT".equals(kind)) {
            PairingApprovalScan.Scope selected = scope == null ? PairingApprovalScan.Scope.from(status()) : scope;
            if (!resumed || !samePairingScopeInSettings(selected)) return;
            dismissAgentPairingReview();
            agentPairingReview = GrantsPage.review(this, world, request, agentAccessRpc(selected), () -> world,
                    this::onAgentApproved, pairingDeferrals, this::putOffAgentPairing);
            return;
        }
        if ("PAIRING_KIND_DEVICE".equals(kind)) {
            PairingApprovalScan.Scope selected = scope == null ? PairingApprovalScan.Scope.from(status()) : scope;
            trustedDeviceReview.show(selected, request);
        }
    }

    private boolean putOffPairing(PairingApprovalScan.Scope scope, JSONObject request) {
        if (!currentPairingApproval(scope) || !pairingDeferrals.putOff(scope, request)) return false;
        renderSettings();
        return true;
    }

    private boolean putOffAgentPairing(PairingApprovalScan.Scope scope, JSONObject request) {
        if (!resumed || !samePairingScopeInSettings(scope) || !pairingDeferrals.putOff(scope, request)) return false;
        renderSettings();
        return true;
    }

    private boolean currentPairingApproval(PairingApprovalScan.Scope scope) {
        return resumed && canPairInSettings(scope);
    }

    private boolean canPairInSettings(PairingApprovalScan.Scope scope) {
        return connected() && samePairingScopeInSettings(scope);
    }

    private boolean samePairingScopeInSettings(PairingApprovalScan.Scope scope) {
        return scope != null && coreReady && page == Page.SETTINGS
                && scope.matches(status()) && client.isPairingWorkspace(scope);
    }

    private void lookupPairingApproval(PairingApprovalScan.Scope scope, String code) {
        if (!currentPairingApproval(scope)) {
            onError("lookupPairing", t("Reconnect to the workspace before reviewing the pairing request.",
                    "请重新连接工作台后再查看配对请求。"));
            return;
        }
        String canonical = code.replace('I', '1').replace('L', '1').replace('O', '0');
        client.lookupPairing(scope, canonical, (reply, error) -> {
            if (!currentPairingApproval(scope)) return;
            JSONObject details = PairingApprovalScan.details(canonical, reply);
            if (error != null || details == null || !supportedPairing(details)) {
                onError("lookupPairing", t("Could not find a supported pairing request for this code.",
                        "未找到与此配对码匹配的受支持请求。"));
            } else {
                if ("lookupPairing".equals(lastErrorOperation)) clearError();
                if (pairingDeferrals.reopen(scope, details)) renderSettings();
                reviewPairing(details, scope);
            }
        });
    }

    private void findPairing() {
        findPairing(PairingApprovalScan.Scope.from(status()));
    }

    private void findPairing(PairingApprovalScan.Scope scope) {
        EditText input = ui.input(t("Pairing code or link", "配对码或链接"), false);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        input.setImeOptions(input.getImeOptions() | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        LinearLayout body = ui.column();
        ui.pad(body, 24, 4, 24, 0);
        ui.add(body, input, MATCH, WRAP);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(t("Enter a pairing code or link", "输入配对码或链接"))
                .setView(body)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Find", "查找"), null)
                .show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            String code = PairingAddress.approvalCode(value(input));
            if (code == null) {
                input.setError(t("Enter the pairing code or link shown on the other device.",
                        "请输入另一台设备上显示的配对码或链接。"));
                return;
            }
            dialog.dismiss();
            lookupPairingApproval(scope, code);
        });
    }

    private boolean currentTrustedDeviceSetup(PairingApprovalScan.Scope scope) {
        return resumed && coreReady && page == Page.SETTINGS && scope.matches(status())
                && client.isPairingWorkspace(scope);
    }

    private void updateTrustedDeviceSetup(boolean open) {
        JSONObject profile = status();
        PairingApprovalScan.Scope scope = PairingApprovalScan.Scope.from(profile);
        List<JSONObject> requests = list(world, "pairings");
        requests.removeIf(request -> !visiblePairing(scope, request));
        if (open) trustedDeviceSetup.show(profile, requests);
        else trustedDeviceSetup.update(profile, requests);
    }

    private void shareTrustedDeviceAddress(Intent chooser) {
        try { startActivity(chooser); }
        catch (android.content.ActivityNotFoundException unavailable) {
            toast(t("No app can share the connection address.", "没有应用可以分享此连接地址。"));
        }
    }

    private void requestTrustedDeviceInvite() {
        PairingApprovalScan.Scope scope = PairingApprovalScan.Scope.from(status());
        if (!currentPairingApproval(scope)) return;
        int request = ++trustedDeviceInvite;
        client.createInvite(scope, (result, error) -> {
            if (trustedDeviceInvite != request || !currentPairingApproval(scope)) return;
            if (result == null) {
                toast(t("Could not create the invitation.", "无法创建邀请。"));
                return;
            }
            String link = result.optString("link"), expiry = result.optString("expiresAt");
            try {
                PairingAddress parsed = PairingAddress.parse(link);
                if (!scope.owner().equals(parsed.owner) || !PairingAddress.sameRelay(scope.relay(), parsed.relay)
                        || parsed.inviteKey.isEmpty() || !Instant.parse(expiry).isAfter(Instant.now())) return;
            } catch (RuntimeException invalid) {
                toast(t("Could not verify the invitation.", "无法核实邀请。"));
                return;
            }
            showDeviceInvitation(link, expiry);
        });
    }

    private void showDeviceInvitation(String link, String expiry) {
        try {
            PairingAddress.parse(link);
            var code = new QRCodeWriter().encode(link, BarcodeFormat.QR_CODE, 360, 360);
            int w = code.getWidth(), h = code.getHeight();
            int[] pixels = new int[w * h];
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) pixels[y * w + x] = code.get(x, y) ? 0xff000000 : 0xffffffff;
            }
            LinearLayout body = ui.column();
            ui.pad(body, 24, 0, 24, 8);
            ImageView qr = new ImageView(this);
            qr.setImageBitmap(Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888));
            qr.setContentDescription(t("One-time trusted device invitation", "一次性可信设备邀请二维码"));
            ui.add(body, qr, MATCH, 240);
            ui.add(body, ui.text(t("Scan from the other device and then approve it on this phone.",
                    "请用另一台设备扫码，然后在本机批准此次配对。"), 14, INK, false), MATCH, WRAP);
            if (!expiry.isEmpty()) {
                ui.add(body, ui.text(t("Expires: ", "过期时间：") + time(expiry), 13, MUTED, false), MATCH, WRAP);
            }
            new AlertDialog.Builder(this)
                    .setTitle(t("Add a trusted device", "添加可信设备"))
                    .setView(body)
                    .setPositiveButton(t("Done", "完成"), null)
                    .setNeutralButton(t("Copy invitation", "复制邀请链接"), (dialog, which) -> {
                        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
                        if (clipboard == null) return;
                        ClipData clip = ClipData.newPlainText(t("Device invitation", "设备邀请"), link);
                        PersistableBundle extras = new PersistableBundle();
                        extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
                        clip.getDescription().setExtras(extras);
                        clipboard.setPrimaryClip(clip);
                    }).show();
        } catch (Exception error) {
            onError("createInvite", t("Could not display the invitation.", "无法显示设备邀请。"));
        }
    }

    private boolean supportedPairing(JSONObject request) {
        String kind = request.optString("kind");
        return "PAIRING_KIND_DEVICE".equals(kind) || "PAIRING_KIND_MACHINE".equals(kind)
                || "PAIRING_KIND_CLIENT".equals(kind);
    }

    private boolean visiblePairing(PairingApprovalScan.Scope scope, JSONObject request) {
        return supportedPairing(request) && !pairingDeferrals.hidden(scope, request);
    }

    private GrantsPage.Rpc agentAccessRpc(PairingApprovalScan.Scope scope) {
        String owner = status().optString("ownerId");
        return (method, request, completion) -> client.grantsRpc(owner, scope, method, request, completion);
    }

    private void onAgentApproved(AgentFirstTask.Approved result) {
        if (page == Page.SETTINGS) agentFirstTask.show(result);
    }

    private void showAgentAccess() {
        dismissGrantPage();
        grantsPage = GrantsPage.open(this, world, agentAccessRpc(PairingApprovalScan.Scope.from(status())),
                () -> world, this::onAgentApproved, pairingDeferrals, this::putOffAgentPairing);
    }

    private void dismissGrantPage() {
        dismissAgentPairingReview();
        if (grantsPage != null) grantsPage.dismiss();
        grantsPage = null;
    }

    private void dismissAgentPairingReview() {
        if (agentPairingReview != null) agentPairingReview.dismiss();
        agentPairingReview = null;
    }

    private void chooseAppearance() {
        Appearance.show(this, ui, Appearance.saved(this), mode -> {
            Appearance.set(this, mode);
            recreate();
        });
    }

    private void confirmRemoveDevice(JSONObject device) {
        String id = device.optString("keyId");
        if (id.isEmpty() || device.optBoolean("thisDevice") || id.equals(status().optString("deviceKeyId"))) return;
        String name = device.optString("label", t("Unnamed device", "未命名设备"));
        String detail = t("This device will lose access to the workspace.",
                "这台设备将失去工作台访问权限。");
        if (!device.optString("machineId").isEmpty()) {
            detail += "\n\n" + t("Its own machine will also be removed from the workspace.",
                    "该设备自己的运行环境也会从工作台移除。");
        }
        new AlertDialog.Builder(this)
                .setTitle(t("Remove trusted device: ", "移除可信设备：") + name)
                .setMessage(detail)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Remove device", "移除设备"), (dialog, which) -> client.removeTrustedDevice(id))
                .show();
    }

    private void openWorkspaceConsole(String console) {
        if (HostedSignIn.centerFromConsole(console) == null) return;
        Uri address = Uri.parse(console);
        new AlertDialog.Builder(this)
                .setTitle(t("Open the web console?", "打开网页控制台？"))
                .setMessage(t("Your browser will open ", "浏览器将打开 ") + address.getHost())
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Open in browser", "在浏览器中打开"), (dialog, which) -> {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, address).addCategory(Intent.CATEGORY_BROWSABLE));
                    } catch (android.content.ActivityNotFoundException error) {
                        onError("webConsole", t("No browser is available.", "没有可用的浏览器。"));
                    }
                }).show();
    }

    private void openAccountDeletion(Uri uri) {
        if (!resumed) return;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE));
        } catch (android.content.ActivityNotFoundException error) {
            onError("accountDeletion", t("No browser is available.", "没有可用的浏览器。"));
        }
    }

    private void confirmLeave() {
        new AlertDialog.Builder(this)
                .setTitle(t("Forget this workspace on the phone?", "清除本机上的工作台配对？"))
                .setMessage(t("This clears the pairing and cached workspace data on this phone. Use another trusted device to revoke this phone’s workspace access.",
                        "此操作会清除本机配对与工作台缓存。若要撤销这台手机的工作台访问权限，请在另一台可信设备上操作。"))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Forget pairing", "清除配对"), (dialog, which) -> {
                    pushRegistration.suspendProfile();
                    client.leave();
                })
                .show();
    }

    private void showWorkspaceDrawer() {
        if (!initialized() || removed() || status().optBoolean("signedOut")) return;
        JSONObject workspace = status();
        String owner = workspace.optString("ownerId"), device = workspace.optString("deviceKeyId");
        var selected = switch (page) {
            case SESSIONS, CONVERSATION -> WorkspaceDrawer.Destination.SESSIONS;
            case HER -> WorkspaceDrawer.Destination.HER;
            case OVERVIEW -> WorkspaceDrawer.Destination.OVERVIEW;
            case MACHINES -> WorkspaceDrawer.Destination.MACHINES;
            case SETTINGS -> WorkspaceDrawer.Destination.SETTINGS;
            default -> null;
        };
        List<JSONObject> sessions = list(world, "sessions");
        List<WorkspaceDrawer.Shortcut> recent = sessions.stream()
                .filter(session -> !archived(session) && !session.optString("sessionId").isEmpty()
                        && !session.optString("machineId").isEmpty())
                .sorted(Comparator.comparing((JSONObject row) -> row.optString("updatedAt")).reversed())
                .limit(6)
                .map(this::drawerShortcut)
                .collect(java.util.stream.Collectors.toList());
        List<WorkspaceDrawer.SessionGroup> groups = sessionLibrary.drawerGroups(sessions, list(world, "machines")).stream()
                .map(group -> new WorkspaceDrawer.SessionGroup(group.id(), group.title(), group.rows().stream()
                        .map(row -> drawerShortcut(row, group)).collect(java.util.stream.Collectors.toList())))
                .collect(java.util.stream.Collectors.toList());
        String name = workspace.optString("account");
        workspaceDrawer.show(name.isBlank() ? "Hermesh" : name,
                connected() ? t("Connected workspace", "工作台已连接") : t("Reconnecting", "正在重新连接"),
                selected, owner + "/" + device, recent, groups, destination -> {
                    if (matchesDrawerWorkspace(owner, device)) openWorkspaceDestination(destination);
                }, shortcut -> {
                    if (!matchesDrawerWorkspace(owner, device)) return;
                    for (JSONObject session : list(world, "sessions")) {
                        if (shortcut.sessionId().equals(session.optString("sessionId"))
                                && shortcut.machineId().equals(session.optString("machineId")) && !archived(session)) {
                            openWorkspaceSession(session);
                            return;
                        }
                    }
                }, move -> {
                    if (!matchesDrawerWorkspace(owner, device)) return;
                    if (sessionLibrary.move(list(world, "sessions"), list(world, "machines"), move)) {
                        if (page == Page.SESSIONS || page == Page.CONVERSATION) renderSessions();
                        if (!workspaceDrawer.refreshAfterMove(move)) {
                            workspaceDrawer.dismiss();
                            showWorkspaceDrawer();
                        }
                    }
                }, sessionLibrary.collapsedFamilies(), shortcut -> {
                    if (matchesDrawerWorkspace(owner, device)) {
                        sessionLibrary.toggleFamily(shortcut.machineId(), shortcut.sessionId());
                        if (page == Page.SESSIONS || page == Page.CONVERSATION) renderSessions();
                    }
                });
    }

    private WorkspaceDrawer.Shortcut drawerShortcut(JSONObject session) {
        return drawerShortcut(session, null);
    }

    private WorkspaceDrawer.Shortcut drawerShortcut(JSONObject session, SessionLibrary.Group group) {
        String machine = session.optString("machineId"), id = session.optString("sessionId");
        List<WorkspaceDrawer.Shortcut> children = new ArrayList<>();
        if (group != null) {
            for (JSONObject child : group.children(session)) children.add(drawerShortcut(child));
        }
        return new WorkspaceDrawer.Shortcut(machine, id, sessionTitle(session), session.optString("agent"),
                selectedSession(machine, id), group == null ? SessionLibrary.drawerPriority(session)
                        : group.family().summary(session).phase() != SessionFamily.Phase.DONE, children);
    }

    private boolean selectedSession(String machine, String id) {
        return page == Page.CONVERSATION && sessionId.equals(id) && machineId.equals(machine)
                || page == Page.HER && herPage != null && !id.isEmpty() && machine.equals(herPage.selectedMachineId())
                        && id.equals(herPage.selectedConversationId());
    }

    private boolean matchesDrawerWorkspace(String owner, String device) {
        return initialized() && !removed() && !status().optBoolean("signedOut") && !owner.isEmpty() && !device.isEmpty()
                && owner.equals(status().optString("ownerId")) && device.equals(status().optString("deviceKeyId"));
    }

    private void openWorkspaceDestination(WorkspaceDrawer.Destination destination) {
        Page target = switch (destination) {
            case SESSIONS, SEARCH -> Page.SESSIONS;
            case HER -> Page.HER;
            case OVERVIEW -> Page.OVERVIEW;
            case MACHINES -> Page.MACHINES;
            case SETTINGS -> Page.SETTINGS;
            case NEW_SESSION -> null;
        };
        if (target != null && target != page) navigate(target);
        if (destination == WorkspaceDrawer.Destination.NEW_SESSION) startSessionDialog.show(world);
        else if (destination == WorkspaceDrawer.Destination.SEARCH && sessionSearch != null) {
            EditText search = sessionSearch;
            search.post(() -> {
                if (page != Page.SESSIONS || sessionSearch != search || !search.requestFocus()) return;
                InputMethodManager keyboard = getSystemService(InputMethodManager.class);
                if (keyboard != null) keyboard.showSoftInput(search, InputMethodManager.SHOW_IMPLICIT);
            });
        }
    }

    private void openSession(String id, String machine) {
        if (page == Page.CONVERSATION && sessionId.equals(id) && machineId.equals(machine)) return;
        herCardReturn = null;
        sessionReplacement = null;
        sessionModels.dismiss();
        sessionModes.dismiss();
        sessionRetry.dismiss();
        sessionFork.dismiss();
        sessionWholeFork.dismiss();
        dismissRewind();
        sessionQueue.dismiss();
        conversation = null;
        resetConversationParts();
        sessionId = id;
        machineId = machine;
        sendPending = false;
        lastTranscript = lastRequests = "";
        if (codingTimeline != null) codingTimeline.clear();
        forceBottom = true;
        navigate(Page.CONVERSATION);
        client.openSession(id, machine);
    }

    private void resetConversationParts() {
        backgroundTasks.update("", "", null, null);
        requestsUi.dismiss();
        codingQuestionPanel.clear();
        codingPlanReview.clear();
        ++codingQuestionForegroundVersion;
        attachmentAgent = "";
        composerMidTurnSteer = null;
        sessionAttachments.detachDraft();
        sessionAttachments.configure(null);
        sessionQuotes.detach();
        sessionFiles.dismiss();
        sessionInfo.dismiss();
        sessionImages.invalidate();
        conversationMedia.dismiss();
    }

    private void openWorkspaceSession(JSONObject session) {
        String id = session.optString("sessionId");
        String machine = session.optString("machineId");
        if (id.isEmpty() || machine.isEmpty()) return;
        if (HerStartTargets.her(session)) {
            if (session.optBoolean("offlineQueued")) herPage.rememberQueuedSession(world, session);
            herSession = id;
            herMachine = machine;
            navigate(Page.HER);
        } else openSession(id, machine);
    }

    private void openHerCodingSession(String owner, String device, String session, String machine) {
        if (!resumed || page != Page.HER || !matchesDrawerWorkspace(owner, device)
                || !client.isWorkspaceDevice(owner, device)
                || HerPage.codingSession(world, owner, device, session, machine) == null) return;
        String sourceMachine = herPage.selectedMachineId();
        if (sourceMachine.isEmpty()) return;
        HerCardReturn source = new HerCardReturn(owner, device, sourceMachine, herPage.selectedConversationId());
        openSession(session, machine);
        herCardReturn = source;
    }

    private void openSessionLink(SessionInfoPage.Ref ref) {
        if (!initialized()) return;
        for (JSONObject session : list(world, "sessions")) {
            if (ref.sessionId().equals(session.optString("sessionId")) && (ref.machineId().isEmpty()
                    || ref.machineId().equals(session.optString("machineId")))) {
                openWorkspaceSession(session);
                return;
            }
        }
        String owner = status().optString("ownerId");
        View origin = root;
        client.findSavedSession(owner, ref.sessionId(), ref.machineId(), (session, error) -> {
            if (root != origin || !owner.equals(status().optString("ownerId"))) return;
            if (session == null) {
                toast(t("This linked session is not available on this device.", "此设备上没有可打开的链接会话。"));
                return;
            }
            client.applySessionAction("linkedSession", ref.sessionId(), new JSONObject(Map.of("session", session)));
            openWorkspaceSession(session);
        });
    }

    private void showSessionInfo(JSONObject session) {
        String owner = status().optString("ownerId"), device = status().optString("deviceKeyId");
        String id = session.optString("sessionId");
        String machine = session.optString("machineId");
        View origin = root;
        Page originPage = page;
        String originSession = sessionId, originMachine = machineId;
        pullRequestOpen++;
        String label = machine;
        for (JSONObject row : list(world, "machines")) {
            if (machine.equals(row.optString("machineId"))) {
                label = machineName(row);
                break;
            }
        }
        String createdBy = session.optString("createdBy");
        String startedBy = "";
        if (!createdBy.isEmpty()) {
            for (JSONObject client : list(world, "clients")) {
                if (createdBy.equals(client.optString("clientId"))) {
                    startedBy = client.optString("label");
                    break;
                }
            }
        }
        sessionInfo.show(session, label, startedBy, this::openSessionLink, () -> showSessionChanges(session),
                pullRequest -> {
                    java.util.function.BooleanSupplier current = () -> resumed && root == origin && page == originPage
                            && originSession.equals(sessionId) && originMachine.equals(machineId)
                            && client.isWorkspaceDevice(owner, device) && matchesPullRequest(id, machine, pullRequest);
                    if (!current.getAsBoolean()) return;
                    int request = ++pullRequestOpen;
                    client.resolveSessionPullRequest(owner, device, id, machine, pullRequest, (result, error) -> {
                        if (request != pullRequestOpen || !current.getAsBoolean()) return;
                        String address = pullRequest.resolvedUrl(result);
                        if (address.isEmpty()) {
                            toast(t("This pull request is unavailable from its execution machine.",
                                    "暂时无法从执行机器核实此拉取请求。"));
                            return;
                        }
                        try {
                            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(address))
                                    .addCategory(Intent.CATEGORY_BROWSABLE));
                        } catch (android.content.ActivityNotFoundException unavailable) {
                            toast(t("No browser is available.", "没有可用的浏览器。"));
                        }
                    });
                });
    }

    private boolean matchesPullRequest(String id, String machine, SessionGitStatus.PullRequest pullRequest) {
        if (id.isEmpty() || machine.isEmpty()) return false;
        JSONObject active = activeSession();
        if (page == Page.CONVERSATION && id.equals(active.optString("sessionId"))
                && machine.equals(active.optString("machineId"))) {
            return pullRequest.equals(SessionGitStatus.pullRequest(active));
        }
        return list(world, "sessions").stream().anyMatch(session -> id.equals(session.optString("sessionId"))
                && machine.equals(session.optString("machineId"))
                && pullRequest.equals(SessionGitStatus.pullRequest(session)));
    }

    private void buildConversationWindow() {
        LinearLayout window = root;
        LinearLayout detail = ui.column();
        mountSessionLayout(sessionListView(true), detail, true);
        root = detail;
        try {
            buildConversation();
        } finally {
            root = window;
        }
    }

    private void buildConversation() {
        JSONObject session = activeSession();
        header(sessionTitle(session), joinLabels(session.optString("agent"), session.optString("projectId")),
                true, "more", t("Session actions", "会话操作"), this::conversationMenu,
                ui.icon("sidebar", t("Open menu", "打开菜单"), INK, SURFACE, this::showWorkspaceDrawer));
        archivedNote = ui.text("", 13, MUTED, false);
        ui.pad(archivedNote, 18, 4, 18, 5);
        ui.add(root, archivedNote, MATCH, WRAP);
        transcript = body();
        codingTimeline = new CodingTimeline(ui, transcript, transcriptViews);
        timelineRunning = CodingTimeline.Running.NONE;
        LinearLayout conversationRows = ui.column();
        ui.add(conversationRows, transcript, MATCH, WRAP);
        sessionQueueInline = new SessionQueueInline(ui, sessionQueue);
        ui.pad(sessionQueueInline.view(), 14, 0, 14, 8);
        ui.add(conversationRows, sessionQueueInline.view(), MATCH, WRAP);
        inlineCodingRequest = ui.column();
        ui.pad(inlineCodingRequest, 14, 0, 14, 8);
        inlineCodingRequest.setVisibility(View.GONE);
        ui.add(conversationRows, inlineCodingRequest, MATCH, WRAP);
        sessionLatest = new SessionLatest(this, ui, conversationRows,
                cursor -> resumed && page == Page.CONVERSATION && client.loadEarlierMessages(cursor));
        scroll = sessionLatest.scroll();
        ui.flex(root, sessionLatest);
        sessionTodoProgress = new SessionTodoProgress(ui);
        ui.add(root, sessionTodoProgress.view(), MATCH, WRAP);
        sessionWorkStatus = new SessionWorkStatus(ui);
        ui.add(root, sessionWorkStatus.view(), MATCH, WRAP);
        requests = ui.column();
        lastRequests = "";
        ui.pad(requests, 14, 0, 14, 0);
        ui.add(root, requests, MATCH, WRAP);
        quoteBar = ui.column();
        ui.pad(quoteBar, 14, 0, 14, 0);
        ui.add(root, quoteBar, MATCH, WRAP);
        attachmentRows = ui.column();
        ui.pad(attachmentRows, 14, 0, 14, 0);
        attachmentPane = new ScrollView(this) {
            @Override protected void onMeasure(int width, int height) {
                int limit = ui.dp(136);
                if (MeasureSpec.getMode(height) != MeasureSpec.UNSPECIFIED) {
                    limit = Math.min(limit, MeasureSpec.getSize(height));
                }
                super.onMeasure(width, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST));
            }
        };
        attachmentPane.addView(attachmentRows, MATCH, WRAP);
        ui.add(root, attachmentPane, MATCH, WRAP);
        retryActions = ui.column();
        ui.pad(retryActions, 14, 4, 14, 4);
        retryActions.setVisibility(View.GONE);
        ui.add(root, retryActions, MATCH, WRAP);
        composerBar = ui.row();
        ui.pad(composerBar, 14, 7, 14, 9);
        stopButton = ui.icon("stop", t("Interrupt run", "中断运行"), RED, RED_LIGHT, this::confirmInterrupt);
        ui.add(composerBar, stopButton, 48, 48);
        stopButton.setVisibility(View.GONE);
        attachButton = ui.icon("add", t("Attach files", "添加附件"), BLUE_INK, BLUE_LIGHT,
                () -> sessionAttachments.pick(SessionAttachments.COMPOSER_REQUEST));
        ui.add(composerBar, attachButton, 48, 48);
        attachButton.setVisibility(View.GONE);
        composer = ui.input(t("Message this session…", "发送消息到此会话…"), true);
        String draftOwner = status().optString("ownerId");
        String draftSession = sessionId;
        sessionAttachments.bindDraft(draftOwner, draftSession);
        EditText draftInput = composer;
        draftInput.setText(codingDrafts.get(draftOwner, draftSession));
        draftInput.setSelection(draftInput.length());
        LinearLayout.LayoutParams inputLayout = new LinearLayout.LayoutParams(0, WRAP, 1);
        inputLayout.setMarginEnd(ui.dp(8));
        composerBar.addView(composer, inputLayout);
        sendButton = ui.icon("send", t("Send", "发送"), SURFACE, BLUE, this::send);
        View boundSend = sendButton;
        sessionSendMenu.bind(boundSend, () -> sendButton == boundSend ? composerSendChoice() : null,
                this::captureSendDraft, client::checkInterruptAndSend, this::sendAlternate, this::toast);
        ui.add(composerBar, sendButton, 48, 48);
        composer.addTextChangedListener(new Changes(() -> {
            codingDrafts.put(draftOwner, draftSession, draftInput.getText().toString());
            updateComposerControls();
        }));
        ui.add(root, composerBar, MATCH, WRAP);
        renderConversation();
    }

    private void scheduleConversation() {
        if (!handler.hasCallbacks(redrawConversation)) handler.postDelayed(redrawConversation, 100);
    }

    private void renderConversation() {
        if (page != Page.CONVERSATION || transcript == null) return;
        JSONObject session = activeSession();
        boolean retryOnline = connected() && list(world, "machines").stream().anyMatch(row ->
                machineId.equals(row.optString("machineId")) && StartSessionDialog.reachable(row)
                        && SessionRetry.supported(row));
        View retry = sessionRetry.action(status().optString("ownerId"), status().optString("deviceKeyId"),
                session, conversation, retryOnline);
        View recovery = sessionFailureRecovery.action(codingProject(session));
        View firstAction = retry == null ? recovery : retry;
        View secondAction = retry == null ? null : recovery;
        if (retryActions.getChildAt(0) != firstAction || retryActions.getChildAt(1) != secondAction) {
            retryActions.removeAllViews();
            if (firstAction != null) ui.add(retryActions, firstAction, MATCH, WRAP);
            if (secondAction != null) {
                ui.add(retryActions, secondAction, MATCH, WRAP);
                ((LinearLayout.LayoutParams) secondAction.getLayoutParams()).topMargin = ui.dp(4);
            }
        }
        retryActions.setVisibility(firstAction == null ? View.GONE : View.VISIBLE);
        boolean isArchived = archived(session);
        archivedNote.setVisibility(isArchived ? View.VISIBLE : View.GONE);
        if (isArchived) {
            archivedNote.setText(object(session, "workspaceStrategy").optBoolean("worktreeKept")
                    ? t("Archived · Read only. The worktree was kept for local files.",
                            "已归档 · 只读。工作树已保留本地文件。")
                    : t("Archived · Read only", "已归档 · 只读"));
        }
        topTitle.setText(sessionTitle(session));
        String subtitle = joinLabels(session.optString("agent"), session.optString("projectId"),
                connected() ? stateLabel(session) : t("Reconnecting", "正在重新连接"));
        topSubtitle.setText(subtitle);
        topSubtitle.setVisibility(subtitle.isEmpty() ? View.GONE : View.VISIBLE);
        boolean live = connected() && conversation != null && conversation.optBoolean("liveProgress");
        sessionWorkStatus.update(machineId, sessionId, conversation, live);
        sessionTodoProgress.update(machineId, sessionId, conversation, live && !isArchived);
        if (live) sessionRewind.sessionUpdated(session);
        SessionQueueInline.Scope queueScope = new SessionQueueInline.Scope(status().optString("ownerId"),
                status().optString("deviceKeyId"), machineId, sessionId);
        boolean followQueue = forceBottom || sessionLatest.nearEnd();
        int queueScrollY = scroll.getScrollY();
        boolean queueLive = codingQueueLive();
        boolean inlineChanged = sessionQueueInline.update(isArchived ? null : queueScope, conversation, queueLive,
                () -> resumed && page == Page.CONVERSATION && queueScope.machine().equals(machineId)
                        && queueScope.session().equals(sessionId) && !archived(activeSession())
                        && client.isWorkspaceDevice(queueScope.owner(), queueScope.device()), this::codingQueueLive);

        if (conversation == null) {
            codingQuestionPanel.clear();
            codingPlanReview.clear();
            mountInlineCodingRequest(null, false, false);
            if (transcript.getChildCount() == 0) ui.add(transcript,
                    info(t("Opening conversation", "正在打开会话"),
                         t("Reading the session timeline.", "正在读取会话记录。"), "chat"), MATCH, WRAP);
            updateComposerControls();
            return;
        }
        JSONArray messages = array(conversation, "items");
        boolean earlier = conversation.optBoolean("hasEarlierItems");
        long cursor = earlier ? conversation.optLong("earlierCursor") : 0;
        long prependBefore = conversation.optLong("historyPrependBefore");
        sessionLatest.earlierPage(cursor, connected());
        Map<String, SessionWakeLinks.Entry> wakes = SessionWakeLinks.read(machineId, sessionId, conversation);
        JSONObject outcomes = object(conversation, "requestOutcomes");
        CodingTimeline.Running running = CodingTimeline.Running.read(sessionId, object(conversation, "session"), conversation, live);
        String signature = earlier + messages.toString() + wakes + outcomes;
        if (!lastTranscript.equals(signature) || !timelineRunning.equals(running)) {
            boolean shown = !lastTranscript.isEmpty();
            lastTranscript = signature;
            timelineRunning = running;
            JSONObject first = messages.optJSONObject(0);
            long firstSeq = first == null ? 0 : first.optLong("seq");
            boolean toBottom = forceBottom || (shown && sessionLatest.nearEnd()
                    && !codingQuestionPanel.typing() && !codingPlanReview.typing());
            boolean preservePrepend = shown && firstSeq > 0 && firstSeq < displayedFirstSeq
                    && prependBefore == displayedFirstSeq;
            displayedFirstSeq = firstSeq;
            forceBottom = false;
            var shownWakes = new HashSet<String>();
            String wakeOwner = status().optString("ownerId"), wakeDevice = status().optString("deviceKeyId");
            String wakeMachine = machineId, wakeSession = sessionId;
            boolean mounted = codingTimeline.render(sessionId, messages, outcomes, earlier, preservePrepend, toBottom, sessionLatest, item -> {
                SessionWakeLinks.Entry wake = wakes.get(item.optString("runId"));
                if (wake == null || !shownWakes.add(wake.runId())) return null;
                return SessionWakeLinks.view(ui, wake, () -> {
                    if (resumed && page == Page.CONVERSATION && wakeMachine.equals(machineId)
                            && wakeSession.equals(sessionId) && client.isWorkspaceDevice(wakeOwner, wakeDevice))
                        backgroundTasks.showWake(wakeOwner, wakeDevice, wake);
                });
            }, running);
            if (!mounted) ui.add(transcript, info(t("The conversation is empty", "会话暂无消息"),
                    t("Messages appear here as this session runs.", "会话运行后，消息会显示在这里。"), "chat"), MATCH, WRAP);
        } else if (inlineChanged) sessionLatest.restoreAfterChange(queueScrollY, followQueue, null, 0);
        JSONArray pending = array(conversation, "requests");
        JSONObject request = pendingRequest(pending, session.optString("pendingRequestId"));
        CodingQuestionPanel.Scope scope = guidedQuestionScope(session, request);
        View guided = scope == null ? null : codingQuestionPanel.bind(scope, session.optString("agent"),
                request, () -> canAnswerGuidedQuestion(scope), this::answerGuidedQuestion);
        if (scope == null) codingQuestionPanel.clear();
        CodingPlanReviewPanel.Scope planScope = codingPlanScope(session, request);
        View plan = planScope == null ? null : codingPlanReview.bind(planScope, session.optString("agent"),
                HermeshClient.codingPlanMode(session), request, () -> canRespondToCodingPlan(planScope, false),
                () -> canRespondToCodingPlan(planScope, true), this::respondToCodingPlan);
        if (planScope == null) codingPlanReview.clear();
        View inline = plan != null ? plan : guided;
        mountInlineCodingRequest(inline, plan != null, followQueue);
        String requestSignature = connected() + ":" + (scope != null) + ":" + (inline != null) + ":"
                + isArchived + ":" + session.optString("pendingRequestId") + ":" + pending;
        if (!lastRequests.equals(requestSignature)) {
            lastRequests = requestSignature;
            requestsUi.sync(pending, connected() && inline == null && scope == null && !isArchived);
            requests.removeAllViews();
            if (inline == null && request != null && !isArchived) {
                View card = requestsUi.card(request, connected(), scope != null || RequestsUi.isPendingPlan(request));
                if (card != null) ui.add(requests, card, MATCH, WRAP);
            }
        }
        updateComposerControls();
    }

    private void mountInlineCodingRequest(View inline, boolean plan, boolean follow) {
        if (inlineCodingRequest.getChildAt(0) != inline) {
            inlineCodingRequest.removeAllViews();
            if (inline != null) {
                if (inline.getParent() instanceof android.view.ViewGroup previous) previous.removeView(inline);
                ui.add(inlineCodingRequest, inline, MATCH, WRAP);
            }
            inlineCodingRequest.setVisibility(inline == null ? View.GONE : View.VISIBLE);
        }
        if (plan) sessionLatest.plan(inline, follow);
        else sessionLatest.question(inline, follow);
    }

    private static JSONObject pendingRequest(JSONArray requests, String exact) {
        JSONObject latest = null;
        for (int i = requests.length() - 1; i >= 0; i--) {
            JSONObject request = requests.optJSONObject(i);
            if (request == null || !"RUNTIME_REQUEST_STATUS_PENDING".equals(request.optString("status"))) continue;
            if (exact.equals(request.optString("requestId"))) return request;
            if (latest == null) latest = request;
        }
        return exact.isEmpty() ? latest : null;
    }

    private CodingQuestionPanel.Scope guidedQuestionScope(JSONObject session, JSONObject request) {
        if (request == null || archived(session)) return null;
        String id = request.optString("requestId"), run = request.optString("runId"), mode = request.optString("responseMode");
        if (id.isEmpty() || run.isEmpty()) return null;
        boolean resume = "RESPONSE_MODE_RESUME_TURN".equals(mode);
        JSONObject workspace = status();
        String owner = workspace.optString("ownerId"), device = workspace.optString("deviceKeyId");
        if (!client.isWorkspaceDevice(owner, device)) return null;
        CodingQuestionPanel.Scope target = new CodingQuestionPanel.Scope(owner, device, machineId, sessionId, run, id, resume);
        if (!HermeshClient.guidedQuestionMatches(target, session, request)) return null;
        String ability = resume ? "session_coding_guided_resume" : "session_coding_guided_answer";
        for (JSONObject machine : list(world, "machines")) {
            if (!machineId.equals(machine.optString("machineId"))) continue;
            JSONArray abilities = array(object(machine, "status"), "abilities");
            for (int i = 0; i < abilities.length(); i++) {
                if (ability.equals(abilities.optString(i))) return target;
            }
        }
        return null;
    }

    private boolean canAnswerGuidedQuestion(CodingQuestionPanel.Scope target) {
        if (!resumed || page != Page.CONVERSATION || !codingQueueLive()) return false;
        JSONObject session = activeSession();
        return target.equals(guidedQuestionScope(session,
                pendingRequest(array(conversation, "requests"), session.optString("pendingRequestId"))));
    }

    private void answerGuidedQuestion(CodingQuestionPanel.Scope target, JSONObject answers, boolean decline,
                                      java.util.function.Consumer<Boolean> complete) {
        if (!canAnswerGuidedQuestion(target)) {
            complete.accept(false);
            return;
        }
        int foreground = codingQuestionForegroundVersion;
        client.answerCodingQuestion(target, answers, decline, () -> foreground == codingQuestionForegroundVersion, complete);
    }

    private CodingPlanReviewPanel.Scope codingPlanScope(JSONObject session, JSONObject request) {
        if (!RequestsUi.isPendingPlan(request) || archived(session) || machineId.isEmpty() || sessionId.isEmpty()
                || !sessionId.equals(request.optString("sessionId"))) return null;
        String owner = status().optString("ownerId"), device = status().optString("deviceKeyId");
        if (!client.isWorkspaceDevice(owner, device)) return null;
        String fingerprint = CodingPlanReviewPanel.fingerprint(request);
        String run = request.optString("runId"), id = request.optString("requestId"), mode = request.optString("responseMode");
        if (fingerprint.isEmpty() || run.isEmpty() || id.isEmpty()) return null;
        if (!"RESPONSE_MODE_LIVE_RPC".equals(mode) && !"RESPONSE_MODE_RESUME_TURN".equals(mode)) return null;
        return new CodingPlanReviewPanel.Scope(owner, device, machineId, sessionId, run, id,
                "RESPONSE_MODE_RESUME_TURN".equals(mode), fingerprint);
    }

    private boolean canRespondToCodingPlan(CodingPlanReviewPanel.Scope target, boolean approve) {
        if (!resumed || page != Page.CONVERSATION || !target.machine().equals(machineId)
                || !target.session().equals(sessionId) || !client.isWorkspaceDevice(target.owner(), target.device())
                || !codingQueueLive()) return false;
        JSONObject session = activeSession();
        JSONObject request = pendingRequest(array(conversation, "requests"), session.optString("pendingRequestId"));
        if (!HermeshClient.codingPlanMatches(target, session, request) || approve && !HermeshClient.codingPlanMode(session))
            return false;
        if (!approve || !target.resumeTurn()) return true;
        for (JSONObject machine : list(world, "machines")) {
            if (!target.machine().equals(machine.optString("machineId"))) continue;
            JSONArray abilities = array(object(machine, "status"), "abilities");
            for (int i = 0; i < abilities.length(); i++) {
                if ("session_parked_plan_approval".equals(abilities.optString(i))) return true;
            }
        }
        return false;
    }

    private void respondToCodingPlan(CodingPlanReviewPanel.Scope target, boolean approve, String feedback,
                                     java.util.function.Consumer<Boolean> complete) {
        if (!canRespondToCodingPlan(target, approve)) {
            complete.accept(false);
            return;
        }
        int foreground = codingQuestionForegroundVersion;
        client.respondToCodingPlan(target, approve, feedback, () -> foreground == codingQuestionForegroundVersion, complete);
    }

    private void updateComposerControls() {
        if (composer == null || page != Page.CONVERSATION) return;
        JSONObject current = activeSession();
        boolean writable = conversation != null && !archived(current);
        if (writable) loadAttachmentCapabilities(current);
        sessionQuotes.bind(status().optString("ownerId"), sessionId,
                writable && SessionQuotes.supported(world.optJSONArray("machines"), machineId),
                writable && !sendPending, quoteBar, composer, this::updateComposerControls);
        composerBar.setVisibility(archived(current) ? View.GONE : View.VISIBLE);
        composer.setEnabled(writable && !sendPending);
        boolean attach = writable && sessionAttachments.canPick();
        attachButton.setVisibility(attach ? View.VISIBLE : View.GONE);
        attachButton.setEnabled(attach && !sendPending && !sessionAttachments.isReading());
        boolean showAttachments = writable && (sessionAttachments.hasItems() || sessionAttachments.isReading());
        attachmentPane.setVisibility(showAttachments ? View.VISIBLE : View.GONE);
        boolean removable = writable && !sendPending;
        if (attachmentsEditable == null || attachmentsEditable != removable) {
            attachmentsEditable = removable;
            sessionAttachments.render(attachmentRows, removable);
        }
        boolean canSend = canSendDraft(current);
        sendButton.setEnabled(canSend);
        sendButton.setAlpha(canSend ? 1f : 0.45f);
        SessionSendMenu.Choice alternate = composerSendChoice();
        sendButton.setLongClickable(alternate != null);
        sessionSendMenu.update(alternate);
        boolean canStop = conversation != null && running(current) && connected();
        stopButton.setVisibility(canStop ? View.VISIBLE : View.GONE);
        stopButton.setEnabled(canStop);
        LinearLayout.LayoutParams input = (LinearLayout.LayoutParams) composer.getLayoutParams();
        int margin = canStop || attach ? ui.dp(8) : 0;
        if (input.getMarginStart() != margin) {
            input.setMarginStart(margin);
            composer.setLayoutParams(input);
        }
    }

    private boolean codingQueueLive() {
        return connected() && conversation != null && conversation.optBoolean("liveProgress")
                && list(world, "machines").stream().anyMatch(machine -> machineId.equals(machine.optString("machineId"))
                        && StartSessionDialog.reachable(machine));
    }

    private SessionImageThumbnails.Scope codingImageScope() {
        if (page != Page.CONVERSATION || conversation == null || !initialized() || removed()) return null;
        SessionImageThumbnails.Scope scope = new SessionImageThumbnails.Scope(status().optString("ownerId"),
                status().optString("deviceKeyId"), machineId, sessionId);
        return scope.valid() && client.isWorkspaceDevice(scope.owner(), scope.device()) ? scope : null;
    }

    private boolean canReadCodingImages() {
        return resumed && connected() && codingImageScope() != null
                && list(world, "machines").stream().anyMatch(machine -> machineId.equals(machine.optString("machineId"))
                        && StartSessionDialog.reachable(machine));
    }

    private String codingReplyText(String run, String id) {
        JSONArray items = array(conversation, "items");
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item != null && run.equals(item.optString("runId")) && id.equals(item.optString("itemId"))
                    && "TURN_ITEM_KIND_ASSISTANT_MESSAGE".equals(item.optString("kind"))) return item.optString("text");
        }
        return "";
    }

    private void loadAttachmentCapabilities(JSONObject session) {
        String instance = object(session, "modelSelection").optString("instanceId");
        if (instance.isEmpty()) instance = session.optString("agent");
        String project = session.optString("projectId");
        if (instance.isEmpty() || machineId.isEmpty()) return;
        String key = composerCapabilitiesKey(project, instance);
        if (key.equals(attachmentAgent)) return;
        attachmentAgent = key;
        composerMidTurnSteer = null;
        client.readComposerCapabilities(machineId, project, instance, capabilities -> {
            if (page == Page.CONVERSATION && key.equals(attachmentAgent)) {
                composerMidTurnSteer = capabilities == null ? null : capabilities.optBoolean("midTurnSteer");
                sessionAttachments.configure(capabilities);
                composerAttachmentsChanged();
            }
        });
    }

    private String composerCapabilitiesKey(String project, String instance) {
        return status().optString("deviceKeyId") + "\n" + machineId + "\n" + project + "\n" + instance + "\n" + connected();
    }

    private void composerAttachmentsChanged() {
        attachmentsEditable = null;
        updateComposerControls();
        if (sessionReplacement != null && !sessionAttachments.isReading()) {
            handler.post(this::followSessionReplacement);
        }
    }

    private boolean canSendDraft(JSONObject session) {
        return !sendPending && composer != null && conversation != null && !archived(session)
                && !sessionAttachments.isReading() && sessionAttachments.isCompatible()
                && (sessionAttachments.hasItems() || SessionQuotes.canSend(value(composer), sessionQuotes.payload()));
    }

    private SessionSendMenu.Choice composerSendChoice() {
        if (!resumed || page != Page.CONVERSATION || !coreReady) return null;
        if (composer != null && SessionRewindCommand.matches(value(composer), sessionAttachments.hasItems(),
                sessionQuotes.payload())) return null;
        String owner = status().optString("ownerId"), device = status().optString("deviceKeyId");
        if (!client.isWorkspaceDevice(owner, device)) return null;
        JSONObject session = activeSession();
        String instance = object(session, "modelSelection").optString("instanceId");
        if (instance.isEmpty()) instance = session.optString("agent");
        Boolean canSteer = attachmentAgent.equals(composerCapabilitiesKey(session.optString("projectId"), instance))
                ? composerMidTurnSteer : null;
        boolean reachable = Boolean.FALSE.equals(canSteer) && list(world, "machines").stream().anyMatch(row ->
                machineId.equals(row.optString("machineId")) && StartSessionDialog.reachable(row));
        return SessionSendMenu.choice(owner, device, machineId, sessionId, session,
                composer == null ? "" : value(composer), canSendDraft(session), connected(), canSteer, reachable);
    }

    private SessionSendMenu.Draft captureSendDraft() {
        if (!canSendDraft(activeSession())) return null;
        try (SessionAttachments.Batch batch = sessionAttachments.snapshot()) {
            return new SessionSendMenu.Draft(composer.getText().toString(), sessionQuotes.payload().toString(), batch.draftIds());
        }
    }

    private void send() { submitDraft(null); }

    private void sendAlternate(SessionSendMenu.Choice choice) {
        if (choice.equals(composerSendChoice())) submitDraft(choice);
    }

    private void submitDraft(SessionSendMenu.Choice choice) {
        if (!canSendDraft(activeSession())) return;
        String text = composer.getText().toString();
        JSONArray quotes = sessionQuotes.payload();
        if (rewindCommand.handle(composer, sessionAttachments.hasItems(), quotes)) return;
        clearError();
        sendPending = true;
        updateComposerControls();
        String owner = status().optString("ownerId");
        String target = sessionId;
        SessionAttachments.Batch batch = sessionAttachments.snapshot();
        Runnable accepted = () -> {
            sessionAttachments.reloadDraft();
            codingDrafts.clearSent(owner, target, text);
        };
        if (choice != null && choice.action() == SessionSendMenu.Action.INTERRUPT) {
            client.interruptAndSend(choice.target(), text, quotes, batch, accepted);
        } else {
            client.send(text, quotes, batch, choice == null ? HermeshClient.SendIntent.AUTO : HermeshClient.SendIntent.QUEUE, accepted);
        }
    }

    private void confirmInterrupt() {
        new AlertDialog.Builder(this)
                .setTitle(t("Interrupt this run?", "中断本次运行？"))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Interrupt", "中断"), (dialog, which) -> client.interrupt()).show();
    }

    private void conversationMenu() {
        sessionMenu(activeSession());
    }

    private boolean mayStopBackgroundTask(SessionBackgroundTasks.StopTarget target) {
        return resumed && coreReady && page == Page.CONVERSATION && connected()
                && machineId.equals(target.machine()) && sessionId.equals(target.session())
                && client.isWorkspaceDevice(target.owner(), target.device())
                && list(world, "machines").stream().anyMatch(row ->
                    target.machine().equals(row.optString("machineId")) && StartSessionDialog.reachable(row));
    }

    private void requestArchive(JSONObject session, boolean archive) {
        if (herFamilyArchive.busy() || archiveChange != null && archiveChange.busy) {
            toast(t("Wait for the current archive change to finish.", "请等当前归档操作完成。"));
            return;
        }
        String owner = status().optString("ownerId");
        if (owner.isEmpty()) return;
        clearError();
        ArchiveChange change = new ArchiveChange(owner, session, archive,
                SystemClock.elapsedRealtime() + HermeshClient.ARCHIVE_GRACE_SECONDS * 1000L);
        archiveChange = change;
        applyArchive(change, false);
    }

    private void applyArchive(ArchiveChange change, boolean reverse) {
        change.busy = true;
        showArchiveStatus();
        client.archiveSession(change.owner, change.session, reverse ? !change.archiving : change.archiving,
                (response, error) -> {
                    if (archiveChange != change || !change.owner.equals(status().optString("ownerId"))) return;
                    change.busy = false;
                    if (error != null) {
                        archiveChange = null;
                        showArchiveStatus();
                        onError("archive", error);
                        return;
                    }
                    client.applySessionAction("archive", change.session.optString("sessionId"), response);
                    if (reverse) {
                        archiveChange = null;
                        toast(t("Archive change undone.", "已撤销归档操作。"));
                    } else if (change.undoRequested) {
                        applyArchive(change, true);
                        return;
                    }
                    showArchiveStatus();
                });
    }

    private void showArchiveStatus() {
        handler.removeCallbacks(hideExpiredArchive);
        if (archiveStatus == null) return;
        ArchiveChange change = archiveChange;
        long remaining = change == null ? 0 : change.deadline - SystemClock.elapsedRealtime();
        archiveStatus.removeAllViews();
        if (change == null || (!change.busy && remaining <= 0)) {
            archiveStatus.setVisibility(View.GONE);
            return;
        }
        archiveStatus.setVisibility(View.VISIBLE);
        String status = change.undoRequested ? t("Undoing change…", "正在撤销…")
                : change.busy ? (change.archiving ? t("Archiving…", "正在归档…") : t("Unarchiving…", "正在取消归档…"))
                : change.archiving ? t("Session archived", "会话已归档") : t("Session unarchived", "会话已取消归档");
        TextView label = ui.text(status, 13, BLUE_INK, true);
        label.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.flex(archiveStatus, label);
        if (!change.undoRequested && remaining > 0) {
            ui.add(archiveStatus, ui.action(t("Undo", "撤销"), false, () -> {
                if (archiveChange != change || SystemClock.elapsedRealtime() >= change.deadline) return;
                change.undoRequested = true;
                if (change.busy) showArchiveStatus();
                else applyArchive(change, true);
            }), WRAP, WRAP);
            handler.postDelayed(hideExpiredArchive, remaining);
        }
    }

    private void showSessionChanges(JSONObject session) {
        View origin = root;
        Page originPage = page;
        String originSession = sessionId, originMachine = machineId;
        String owner = status().optString("ownerId"), device = status().optString("deviceKeyId");
        BooleanSupplier current = () -> resumed && root == origin && page == originPage
                && originSession.equals(sessionId) && originMachine.equals(machineId)
                && client.isWorkspaceDevice(owner, device);
        if (current.getAsBoolean()) sessionActions.diff(session, owner, device, current);
    }

    private void sessionMenu(JSONObject session) {
        String id = session.optString("sessionId");
        if (id.isEmpty()) return;
        boolean archived = archived(session);
        boolean pinned = session.optBoolean("pinned");
        List<String> options = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        options.add(t("Session info", "会话信息"));
        actions.add(() -> showSessionInfo(session));
        if (SessionGitRefresh.candidate(session, true, true) != null) {
            options.add(t("Refresh Git status", "刷新 Git 状态"));
            actions.add(() -> refreshSessionGit(new SessionGitRefresh.Key(session.optString("machineId"), id)));
        }
        options.add(t("Copy session ID", "复制会话 ID"));
        actions.add(() -> copy(t("Session ID", "会话 ID"), id));
        options.add(t("Rename", "重命名"));
        actions.add(() -> sessionActions.rename(session));
        options.add(pinned ? t("Unpin", "取消置顶") : t("Pin", "置顶"));
        actions.add(() -> sessionActions.setPinned(session, !pinned));
        options.add(t("View workspace changes", "查看工作区差异"));
        actions.add(() -> showSessionChanges(session));
        options.add(t("Browse session files", "浏览会话文件"));
        actions.add(() -> sessionFiles.show(session));
        String targetMachine = session.optString("machineId");
        if (!targetMachine.isEmpty() && !"her".equalsIgnoreCase(session.optString("agent"))) {
            if (page == Page.CONVERSATION && id.equals(sessionId) && targetMachine.equals(machineId)
                    && screenShortcutTarget(world, targetMachine) != null) {
                options.add(t("View remote screen", "查看远程屏幕"));
                actions.add(() -> openScreenShortcut(targetMachine));
            }
            if (page == Page.CONVERSATION && id.equals(sessionId) && targetMachine.equals(machineId)
                    && backgroundTasks.available()) {
                options.add(t("Background tasks", "后台任务"));
                actions.add(backgroundTasks::show);
            }
            if (SessionModelSettings.eligible(session)) {
                options.add(t("Model settings", "模型设置"));
                actions.add(() -> showSessionModel(session));
            }
            if (SessionModeSettings.eligible(session)) {
                options.add(t("Session mode", "会话模式"));
                actions.add(() -> sessionModes.show(status().optString("ownerId"),
                        status().optString("deviceKeyId"), session));
            }
            options.add(t("Queued messages", "排队消息"));
            actions.add(() -> sessionQueue.show(id, targetMachine));
            SessionWholeFork.Scope fork = wholeForkScope();
            if (fork != null && fork.session().equals(id) && fork.machine().equals(targetMachine)
                    && SessionWholeFork.eligible(session)) {
                options.add(t("Fork session", "分叉会话"));
                actions.add(() -> {
                    if (fork.equals(wholeForkScope())) sessionWholeFork.show();
                });
            }
            options.add(t("Checkpoints and history", "检查点和历史"));
            actions.add(() -> sessionCheckpoints.show(status().optString("ownerId"), session));
        }
        if (!archived && HerStartTargets.her(session)) {
            if (HerConversationActions.canArchive(session)) {
                View origin = root;
                Page originPage = page;
                HerConversationActions.Scope scope = new HerConversationActions.Scope(
                        status().optString("ownerId"), status().optString("deviceKeyId"), targetMachine, id);
                options.add(t("Archive", "归档"));
                actions.add(() -> {
                    if (archiveChange != null && archiveChange.busy) {
                        toast(t("Wait for the current archive change to finish.", "请等当前归档操作完成。"));
                        return;
                    }
                    herFamilyArchive.review(scope, sessionTitle(session),
                            () -> resumed && root == origin && page == originPage
                                    && client.isWorkspaceDevice(scope.owner(), scope.device()));
                });
            }
        } else {
            options.add(archived ? t("Unarchive", "取消归档") : t("Archive", "归档"));
            actions.add(() -> requestArchive(session, !archived));
        }
        boolean runningMachine = list(world, "machines").stream().anyMatch(machine ->
                machine.optBoolean("online") && session.optString("machineId").equals(machine.optString("machineId")));
        if (session.optBoolean("offlineQueued") || connected() && runningMachine) {
            options.add(t("Delete session", "删除会话"));
            actions.add(() -> sessionActions.delete(session));
        }
        new AlertDialog.Builder(this).setTitle(sessionTitle(session))
                .setItems(options.toArray(new String[0]), (dialog, choice) -> actions.get(choice).run()).show();
    }

    private SessionWholeFork.Scope wholeForkScope() {
        if (page != Page.CONVERSATION || !resumed || !coreReady || !initialized() || removed()
                || sessionId.isEmpty() || machineId.isEmpty()) return null;
        String owner = status().optString("ownerId"), device = status().optString("deviceKeyId");
        if (!client.isWorkspaceDevice(owner, device)) return null;
        JSONObject machine = list(world, "machines").stream()
                .filter(row -> machineId.equals(row.optString("machineId"))).findFirst().orElse(null);
        return SessionWholeFork.reachable(machine) ? new SessionWholeFork.Scope(owner, device, machineId, sessionId) : null;
    }

    private void showSessionModel(JSONObject session) {
        String targetMachine = session.optString("machineId");
        JSONObject projection = page == Page.CONVERSATION && targetMachine.equals(machineId)
                && session.optString("sessionId").equals(sessionId) ? conversation : null;
        sessionModels.show(status().optString("ownerId"), status().optString("deviceKeyId"),
                session, projection == null ? new JSONObject() : projection, codingProject(session));
    }

    private JSONObject codingProject(JSONObject session) {
        String machine = session.optString("machineId"), project = session.optString("projectId");
        return list(world, "projects").stream().filter(row -> machine.equals(row.optString("machineId"))
                && !project.isEmpty() && project.equals(row.optString("projectId"))).findFirst().orElseGet(JSONObject::new);
    }

    private SessionFailureRecovery.Target sessionFailureRecoveryTarget() {
        if (!resumed || page != Page.CONVERSATION || !connected() || conversation == null
                || !conversation.optBoolean("liveProgress")) return null;
        String owner = status().optString("ownerId"), device = status().optString("deviceKeyId");
        if (!client.isWorkspaceDevice(owner, device) || list(world, "machines").stream().noneMatch(row ->
                machineId.equals(row.optString("machineId")) && SessionFailureRecovery.supported(row))) return null;
        JSONObject session = activeSession();
        return SessionFailureRecovery.target(owner, device, session, conversation, codingProject(session));
    }

    private void onSessionAction(String operation, String id, JSONObject result) {
        if (SessionActions.DELETE.equals(operation)) {
            codingDrafts.put(status().optString("ownerId"), id, "");
            if (id.equals(sessionId) && page == Page.CONVERSATION) navigate(Page.SESSIONS);
        }
        if (SessionActions.PIN.equals(operation)) {
            JSONObject receipt = result.optJSONObject("session");
            if (receipt != null && id.equals(receipt.optString("sessionId"))) {
                sessionLibrary.notePin(list(world, "sessions"), list(world, "machines"), receipt);
            }
        }
        client.applySessionAction(operation, id, result);
    }

    private void refreshCheckpointSession(JSONObject session) {
        String id = session.optString("sessionId");
        if (id.isEmpty()) return;
        client.applySessionAction("restoreCheckpoint", id, new JSONObject(Map.of("session", session)));
        if (page != Page.CONVERSATION || !id.equals(sessionId)) return;
        client.closeSession();
        conversation = null;
        if (codingTimeline != null) codingTimeline.clear();
        lastTranscript = lastRequests = "";
        forceBottom = true;
        if (transcript != null) transcript.removeAllViews();
        client.openSession(id, machineId);
        scheduleConversation();
    }

    private SessionMessageRewind.Scope rewindScope() {
        JSONObject workspace = status();
        if (page != Page.CONVERSATION || !initialized() || removed() || workspace.optBoolean("signedOut")) return null;
        return new SessionMessageRewind.Scope(workspace.optString("ownerId"), workspace.optString("deviceKeyId"),
                machineId, sessionId);
    }

    private SessionRewindCommand.State rewindCommandState() {
        var scope = rewindScope();
        if (!resumed || !coreReady || scope == null || !connected() || conversation == null
                || sessionRewind.window() != null || !client.isWorkspaceDevice(scope.ownerId(), scope.deviceKeyId())
                || !canSendDraft(activeSession())) return null;
        String text = composer.getText().toString();
        if (!SessionRewindCommand.matches(text, sessionAttachments.hasItems(), sessionQuotes.payload())) return null;
        String saved = codingDrafts.get(scope.ownerId(), scope.sessionId());
        if (!saved.isEmpty() && !saved.equals(text)) return null;
        return new SessionRewindCommand.State(scope, conversation,
                saved.equals(text) || codingDrafts.canSeedDraft(scope.ownerId(), scope.sessionId()));
    }

    private void dismissRewind() {
        rewindCommand.dismiss();
        sessionRewind.dismiss();
    }

    private boolean canRewindMessage(JSONObject item) {
        if (rewindScope() == null || !connected() || sendPending) return false;
        JSONObject session = activeSession();
        boolean canRestoreDraft = canRestoreRewindDraft();
        return SessionMessageRewind.mayRestoreFiles(session, item)
                || canRestoreDraft && SessionMessageRewind.eligible(session, item)
                || conversation != null && conversation.optBoolean("liveProgress")
                        && SessionMessageRewind.mayStopBeforeRewind(session, item, canRestoreDraft);
    }

    private boolean canRestoreRewindDraft() {
        var scope = rewindScope();
        return scope != null && connected() && !sendPending && rewindDraftEmpty(scope)
                && codingDrafts.canSeedDraft(scope.ownerId(), scope.sessionId());
    }

    private boolean rewindDraftEmpty(SessionMessageRewind.Scope scope) {
        return composer != null && composer.length() == 0 && codingDrafts.get(scope.ownerId(), scope.sessionId()).isEmpty()
                && !sessionAttachments.hasItems() && !sessionAttachments.isReading() && sessionQuotes.payload().length() == 0;
    }

    private void onMessageRewound(SessionMessageRewind.Applied result) {
        var scope = result.scope();
        if (!scope.equals(rewindScope())) return;
        if (result.restoredFilesOnly()) {
            toast(t("Project files restored to the reviewed checkpoint.", "项目文件已恢复到核对过的检查点。"));
            return;
        }
        if (rewindDraftEmpty(scope)) {
            if (codingDrafts.seedForkDraft(scope.ownerId(), scope.sessionId(), result.draftText())) {
                composer.setText(result.draftText());
                composer.setSelection(composer.length());
                if (result.restoredFiles()) toast(t("Project files and conversation restored.",
                        "已恢复项目文件并回退对话。"));
            } else {
                toast(result.restoredFiles()
                        ? t("Files and conversation were restored. Draft storage is full.", "文件和对话已回退，但草稿空间已满。")
                        : t("The conversation was rewound, but draft storage is full.", "对话已回退，但草稿空间已满。"));
            }
        } else {
            toast(result.restoredFiles()
                    ? t("Files and conversation were restored. Your existing draft was kept.",
                            "文件和对话已回退。现有草稿已保留。")
                    : t("The conversation was rewound. Your existing draft was kept.",
                            "对话已回退。现有草稿已保留。"));
        }
        refreshCheckpointSession(result.session());
    }

    private void onSessionStarted(JSONObject result) {
        JSONObject started = result.optJSONObject("session");
        if (started == null || started.optString("sessionId").isEmpty()) return;
        client.applySessionAction(StartSessionDialog.START, started.optString("sessionId"), result);
        openWorkspaceSession(started);
        if (result.optBoolean("queuedOffline")) {
            toast(t("Queued for when the machine returns.", "已排队，机器恢复连接后发送。"));
        }
    }

    private LinearLayout hero(String eyebrow, String title, String description) {
        LinearLayout hero = ui.column();
        hero.setBackground(ui.gradient(DARK, 0xff2c3467, 24));
        ui.pad(hero, 20, 20, 20, 21);
        LinearLayout head = ui.row();
        ui.flex(head, ui.eyebrow(eyebrow, 0xffbfc9ff));
        ui.add(head, mark(), 36, 36);
        ui.add(hero, head, MATCH, WRAP);
        ui.space(hero, 12);
        TextView display = ui.text(title, 30, SURFACE, true);
        display.setLetterSpacing(-.04f);
        display.setAccessibilityHeading(true);
        ui.add(hero, display, MATCH, WRAP);
        if (!description.isEmpty()) {
            ui.space(hero, 10);
            ui.add(hero, ui.text(description, 14, PALE, false), MATCH, WRAP);
        }
        return hero;
    }

    private ImageView mark() {
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.ic_launcher);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        logo.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return logo;
    }

    private LinearLayout itemRow(String icon, String title, String details, String excerpt,
            View badge, Runnable click) {
        return itemRow(icon, title, details, excerpt, badge, null, click);
    }

    private LinearLayout itemRow(String icon, String title, String details, String excerpt,
            View badge, View additional, Runnable click) {
        LinearLayout row = ui.row();
        ui.pad(row, 11, 12, 11, 12);
        row.setBackground(click == null ? ui.shape(SURFACE, 17, FAINT)
                : ui.ripple(SURFACE, 17, FAINT, 0x15364fe7));
        ui.add(row, ui.icon(icon, null, BLUE_INK, BLUE_LIGHT, null), 40, 40);
        ui.space(row, 11);
        LinearLayout words = ui.column();
        TextView headline = ui.text(title, 15, INK, true);
        ui.limit(headline, 2);
        ui.add(words, headline, MATCH, WRAP);
        if (!details.isEmpty()) {
            ui.space(words, 4);
            TextView sub = ui.text(details, 12, MUTED, false);
            ui.limit(sub, 2);
            ui.add(words, sub, MATCH, WRAP);
        }
        if (!excerpt.isEmpty()) {
            ui.space(words, 5);
            TextView sub = ui.text(excerpt, 12, MUTED, false);
            ui.limit(sub, 2);
            ui.add(words, sub, MATCH, WRAP);
        }
        if (additional != null) {
            ui.space(words, 5);
            ui.add(words, additional, MATCH, WRAP);
        }
        ui.flex(row, words);
        if (badge != null) {
            ui.space(row, 7);
            ui.add(row, badge, WRAP, WRAP);
        }
        if (click != null) {
            ui.space(row, 5);
            ui.add(row, ui.icon("next", null, MUTED, SURFACE, null), 19, 36);
            row.setOnClickListener(v -> click.run());
            row.setFocusable(true);
        }
        return row;
    }

    private LinearLayout info(String title, String detail, String glyph) {
        return itemRow(glyph, title, detail, "", null, null);
    }

    private LinearLayout codeCard(String title, String code) {
        LinearLayout card = ui.card(SURFACE, FAINT, 16);
        ui.add(card, ui.eyebrow(title, MUTED), MATCH, WRAP);
        ui.space(card, 10);
        TextView value = ui.title(code, 25);
        value.setTextIsSelectable(true);
        ui.add(card, value, MATCH, WRAP);
        return card;
    }

    private EditText field(LinearLayout parent, String label, String hint, int type) {
        TextView text = ui.text(label, 13, INK, true);
        EditText edit = ui.input(hint, false);
        edit.setId(View.generateViewId());
        text.setLabelFor(edit.getId());
        edit.setInputType(type);
        edit.setSingleLine(true);
        ui.add(parent, text, MATCH, WRAP);
        ui.space(parent, 6);
        ui.add(parent, edit, MATCH, WRAP);
        ui.space(parent, 12);
        return edit;
    }

    private void section(LinearLayout body, String title) {
        TextView heading = ui.eyebrow(title, MUTED);
        heading.setAccessibilityHeading(true);
        ui.add(body, heading, MATCH, WRAP);
        ui.space(body, 8);
    }

    private TextView statusPill(JSONObject session) {
        String state = sessionStatus(session);
        if (state.equals("WAITING_INPUT")) return ui.pill(stateLabel(session), AMBER, AMBER_LIGHT);
        if (state.equals("CRASHED")) return ui.pill(stateLabel(session), RED, RED_LIGHT);
        if (running(session)) return ui.pill(stateLabel(session), BLUE_INK, BLUE_LIGHT);
        if (archived(session)) return ui.pill(stateLabel(session), MUTED, LIGHT);
        return null;
    }

    private String stateLabel(JSONObject session) {
        switch (sessionStatus(session)) {
            case "RUNNING": return t("Running", "运行中");
            case "PREPARING": return t("Preparing", "准备中");
            case "QUEUED": return t("Queued", "排队中");
            case "WAITING_INPUT": return t("Needs you", "待处理");
            case "CRASHED": return t("Failed", "运行失败");
            case "ARCHIVED": return t("Archived", "已归档");
            case "IDLE": return t("Ready", "就绪");
            default: return "";
        }
    }

    private boolean running(JSONObject session) {
        String state = sessionStatus(session);
        return state.equals("RUNNING") || state.equals("PREPARING")
                || state.equals("QUEUED") || state.equals("WAITING_INPUT");
    }

    private boolean archived(JSONObject session) {
        return "ARCHIVED".equals(sessionStatus(session));
    }

    private JSONObject activeSession() {
        if (conversation != null) return object(conversation, "session");
        for (JSONObject s : list(world, "sessions")) {
            if (sessionId.equals(s.optString("sessionId")) && machineId.equals(s.optString("machineId"))) return s;
        }
        return new JSONObject();
    }

    private String sessionStatus(JSONObject session) {
        return session.optString("status").replace("SESSION_STATUS_", "");
    }

    private String sessionTitle(JSONObject session) {
        String title = session.optString("title").trim();
        return title.isEmpty() ? t("Untitled session", "未命名会话") : title;
    }

    private String machineName(JSONObject machine) {
        String name = machine.optString("machineName").trim();
        return name.isEmpty() ? t("Unnamed machine", "未命名机器") : name;
    }

    private JSONObject status() { return object(world, "status"); }
    private boolean initialized() {
        return status().optBoolean("initialized") && !status().optBoolean("signedOut");
    }
    private boolean removed() { return status().optBoolean("removed"); }
    private boolean connected() { return status().optBoolean("relayConnected"); }
    private String t(String en, String zh) { return ui.t(en, zh); }

    private void setError(String message) {
        if (banner != null) {
            banner.setText(message);
            banner.setVisibility(message.isEmpty() ? View.GONE : View.VISIBLE);
        }
    }

    private void clearError() {
        lastErrorOperation = "";
        setError("");
    }

    private void toast(String text) { Toast.makeText(this, text, Toast.LENGTH_SHORT).show(); }

    private void copy(String label, String text) {
        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
        if (clipboard != null) clipboard.setPrimaryClip(ClipData.newPlainText(label, text));
        if (Build.VERSION.SDK_INT < 33) toast(t("Copied", "已复制"));
    }

    private String time(String timestamp) {
        Instant instant = instant(timestamp);
        if (instant.equals(Instant.EPOCH)) return "";
        return DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT)
                .withLocale(getResources().getConfiguration().getLocales().get(0))
                .withZone(ZoneId.systemDefault()).format(instant);
    }

    private static String value(EditText edit) {
        return edit.getText().toString().trim();
    }

    private static String joinLabels(String... labels) {
        ArrayList<String> nonempty = new ArrayList<>();
        for (String label : labels) if (label != null && !label.trim().isEmpty()) nonempty.add(label.trim());
        return TextUtils.join(" · ", nonempty);
    }

    private static Instant instant(String value) {
        try { return Instant.parse(value); }
        catch (RuntimeException invalid) { return Instant.EPOCH; }
    }

    private static JSONObject object(JSONObject json, String key) {
        JSONObject value = json.optJSONObject(key);
        return value == null ? new JSONObject() : value;
    }

    private static JSONArray array(JSONObject json, String key) {
        JSONArray value = json.optJSONArray(key);
        return value == null ? new JSONArray() : value;
    }

    private static List<JSONObject> list(JSONObject json, String key) {
        JSONArray array = array(json, key);
        List<JSONObject> list = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) {
            JSONObject value = array.optJSONObject(i);
            if (value != null) list.add(value);
        }
        return list;
    }

    private static final class Changes implements TextWatcher {
        private final Runnable changed;
        Changes(Runnable changed) { this.changed = changed; }
        @Override public void beforeTextChanged(CharSequence s, int s0, int count, int after) { }
        @Override public void onTextChanged(CharSequence s, int s0, int before, int count) { changed.run(); }
        @Override public void afterTextChanged(Editable s) { }
    }

    private static final class ArchiveChange {
        final String owner;
        final JSONObject session;
        final boolean archiving;
        final long deadline;
        boolean busy, undoRequested;

        ArchiveChange(String owner, JSONObject session, boolean archiving, long deadline) {
            this.owner = owner;
            this.session = session;
            this.archiving = archiving;
            this.deadline = deadline;
        }
    }

    @TargetApi(33)
    private static final class BackApi33 {
        static Runnable register(Activity activity, Runnable onBack) {
            OnBackInvokedDispatcher dispatcher = activity.getOnBackInvokedDispatcher();
            OnBackInvokedCallback callback = onBack::run;
            dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback);
            return () -> dispatcher.unregisterOnBackInvokedCallback(callback);
        }
    }
}
