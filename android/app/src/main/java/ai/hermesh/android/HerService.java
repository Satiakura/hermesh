package ai.hermesh.android;

import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Follows the owner's real Her assistant via the embedded core and its authenticated machine tunnel. */
final class HerService implements AutoCloseable {
    private static final String SESSION = "/hermesh.session.v1.SessionService/";
    private static final int HISTORY = 100;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newCachedThreadPool();
    private final ExecutorService sends = Executors.newSingleThreadExecutor();
    private final Listener listener;
    private final Map<String, JSONObject> waiting = new LinkedHashMap<>();
    private final Map<String, JSONObject> outgoing = new LinkedHashMap<>();
    private final Map<String, TextRefusal> textRefusals = new LinkedHashMap<>();
    private OtherWaitingState retainedOther;
    private volatile WaitingDiscard discarding;
    private final Map<String, AgentHistoryCursor> agentHistory = new LinkedHashMap<>();
    private final Map<String, Object> agentHistoryPending = new LinkedHashMap<>();
    private String machine = "", task = "", conversation = "", connection = "", epoch = "", error = "";
    private JSONObject bot, snapshot;
    private record PhotoTranscript(HerReplyDraft.Target target, JSONObject snapshot) {}
    private PhotoTranscript photoTranscript;
    private record KeptMainQuery(HerReplyDraft.Target target, long revision, JSONObject transcript) {}
    private KeptMainQuery keptMainQuery;
    private KeptMainDisplay keptMainDisplay;
    private Runnable keptMainChanged;
    private boolean keptMainReading;
    private KeptMainReader keptMainReader = request -> rpc("AndroidReadKeptHerMainForDisplay", request, 5_000);
    private volatile JSONObject taskRecord;
    private Creation draftCreation;
    private Stream environment, chat;
    private boolean running, closed, paging, refreshing, refreshAgain, listed;
    private int envFailures, chatFailures, waitRevision;
    private volatile int selection, accountGeneration;
    private volatile int modelKeyGeneration;
    private volatile boolean changingConversation;
    private volatile Object familyArchiveRefresh;
    private volatile ApprovalOffer approval;
    private volatile PermissionOffer permission;
    private ApprovalOffer responding;
    private NotificationOffer changingNotifications;
    private RoutineScope changingRoutine;
    private volatile ConnectorWorkspace connectorWorkspace = new ConnectorWorkspace("", "");
    private int connectorRevision;
    private record AttachmentRoute(ConnectorWorkspace workspace, String machine, String bot,
                                   String task, String conversation, int selection) {}
    private AttachmentRoute attemptedAttachment;
    private HerReplyDraft.Target certifiedAttachment;
    private volatile AttachmentScope currentAttachment;
    private volatile QuoteScope clearingMain;
    private String retiredMain = "";

    interface Listener {
        void onHerState(JSONObject state);
        default void onHerError(String operation, String message) {}
        default void onHerCreated(JSONObject response) {}
    }

    interface SettingsResult {
        void complete(JSONObject response, String error);
    }

    interface RoutineRequest {
        boolean submit(SettingsResult completion);
    }

    interface RoutineStopRequest extends RoutineRequest {}

    interface MemoryClearConnection {
        boolean current();
        void prepare(SettingsResult completion);
        void commit(String token, SettingsResult completion);
    }

    record ApprovalOffer(String machine, String session, String connection, Stream stream, HerApproval request) {}

    record PermissionOffer(String machine, String bot, String session, String connection, String mode, Stream stream,
                           ConnectorWorkspace workspace) {}

    static final String PERMISSION_MODE_READ = "session/permission_mode";
    static final String PERMISSION_MODE_ASK = "session/permission_mode_ask";

    record NotificationOffer(String machine, String bot, boolean muted, String connection, Stream stream,
                             ConnectorWorkspace workspace) {}

    static final String NOTIFICATIONS_METHOD = "bots/update";

    private record ConnectorWorkspace(String owner, String device) { }
    private record AgentHistoryCursor(JSONObject agent, String first, String next) {}
    private record RoutineScope(String machine, String bot, String routine, String state, String started,
                                String connection, Stream stream, ConnectorWorkspace workspace, int account) {}

    enum EnvironmentRead {
        MODELS("models/list"), STORAGE("storage/usage");

        final String method;

        EnvironmentRead(String method) { this.method = method; }
    }

    enum WorkspaceRead {
        ROUTINE("bots/routine"), RUNS("bots/routine_runs"), RUN("bots/routine_run"),
        MEMORY("bots/memory"), DELIVERIES("deliveries/list"), DELIVERY_SOURCES("deliveries/sources");

        final String method;

        WorkspaceRead(String method) { this.method = method; }
    }

    static final int WORKSPACE_PAGE = 20;
    static final String PAUSE_ROUTINE = "bots/routine_set_enabled";
    static final String STOP_ROUTINE = "bots/routine_stop";
    static final String PREPARE_MEMORY_CLEAR = "bots/memory_clear_prepare";
    static final String COMMIT_MEMORY_CLEAR = "bots/memory_clear_commit";

    enum RoutineAction {
        STOP(STOP_ROUTINE, "AndroidHerRoutineStop", "stopRequested"),
        RUN_NOW("bots/routine_run_now", "AndroidHerRoutineRunNow", "runRequested"),
        RESUME(PAUSE_ROUTINE, "AndroidHerRoutineResume", "resumeRequested");

        final String method, adapter, acknowledgment;

        RoutineAction(String method, String adapter, String acknowledgment) {
            this.method = method;
            this.adapter = adapter;
            this.acknowledgment = acknowledgment;
        }
    }

    HerService(Listener listener) {
        this.listener = listener;
    }

    /** Main Her (the default bot's main conversation) on this environment. */
    void open(String machineId) {
        select(machineId, "", "");
    }

    /** Uses the underlying Her conversation ID when it is already available. */
    void open(String machineId, String conversationId) {
        select(machineId, "", conversationId);
    }

    /** A separate Her conversation represented by a normal Hermesh session in the task list. */
    void openSession(String machineId, String hermeshSessionId) {
        if (machine.equals(machineId) && task.equals(hermeshSessionId) && !task.isEmpty()) {
            select(machineId, hermeshSessionId, conversation);
        } else {
            select(machineId, hermeshSessionId, "");
        }
    }

    private void select(String machineId, String taskId, String conversationId) {
        if (closed || machineId.isEmpty()) return;
        if (machine.equals(machineId) && task.equals(taskId) && conversation.equals(conversationId)) {
            if (running) return;
        } else {
            stopStreams();
            clearConversation();
            machine = machineId;
            task = taskId;
            conversation = conversationId;
        }
        running = true;
        int version = ++selection;
        envFailures = chatFailures = 0;
        if (!task.isEmpty()) taskRecord = null;
        publish();
        refreshKept();
        startEnvironment();
        if (!task.isEmpty()) resolveConversation(version, 0);
        else startChat();
    }

    private boolean current(int version) {
        return running && !closed && version == selection;
    }

    /** Releases both Go stream handles when the page or the app goes to the background. */
    void stop() {
        running = false;
        ++selection;
        clearKeptMainForDisplay();
        stopStreams();
    }

    /** The active owner profile changed; never show the old profile's cached conversation. */
    void reset() {
        stop();
        ++accountGeneration;
        draftCreation = null;
        machine = task = conversation = "";
        connectorWorkspace = new ConnectorWorkspace("", "");
        clearConversation();
    }

    private void clearConversation() {
        bot = snapshot = taskRecord = null;
        photoTranscript = null;
        clearKeptMainForDisplay();
        waiting.clear();
        outgoing.clear();
        textRefusals.clear();
        retainedOther = null;
        epoch = error = "";
        listed = false;
        retiredMain = "";
        forgetAttachmentBinding();
    }

    private void stopStreams() {
        changingConversation = false;
        familyArchiveRefresh = null;
        clearingMain = null;
        discarding = null;
        changingNotifications = null;
        changingRoutine = null;
        approval = responding = null;
        permission = null;
        if (environment != null) environment.cancel();
        if (chat != null) chat.cancel();
        environment = chat = null;
        connection = "";
        currentAttachment = null;
        agentHistory.clear();
        agentHistoryPending.clear();
        paging = refreshing = refreshAgain = false;
    }

    @Override public void close() {
        stop();
        clearConversation();
        closed = true;
        main.removeCallbacksAndMessages(null);
        io.shutdownNow();
        // User-submitted messages keep their chance to enter the Go core's outbox.
        sends.shutdown();
    }

    private boolean isMain() {
        return task.isEmpty() && conversation.isEmpty();
    }

    private void resolveConversation(int version, int failures) {
        if (!current(version)) return;
        HerConversationActions.Scope scope = conversationScope(task);
        conversationCommand(scope, HerConversationActions.Action.READ, "", null, (result, failure) -> {
            if (!current(version)) return;
            JSONObject row = result == null ? null : result.optJSONObject("session");
            if (row != null) taskRecord = row;
            String found = row == null ? "" : row.optString("providerSessionRef");
            if (found.isEmpty()) {
                publish();
                main.postDelayed(() -> resolveConversation(version, failures + 1), delay(failures));
            } else {
                if (!conversation.isEmpty() && !conversation.equals(found)) {
                    snapshot = null;
                    photoTranscript = null;
                }
                conversation = found;
                refreshKept();
                startChat();
                publish();
            }
        });
    }

    HerConversationActions.Scope conversationScope(String session) {
        ConnectorWorkspace scope = connectorWorkspace;
        return new HerConversationActions.Scope(scope.owner, scope.device, machine, session);
    }

    void readQueuedConversation(HerConversationActions.Scope scope, Consumer<JSONObject> completion) {
        queuedConversationCommand("AndroidReadQueuedHerConversation", scope, completion);
    }

    void discardQueuedConversation(HerConversationActions.Scope scope, Consumer<JSONObject> completion) {
        queuedConversationCommand("AndroidDiscardQueuedHerConversation", scope, completion);
    }

    JSONObject readQueuedAttachment(HerConversationActions.Scope scope, int index) throws Exception {
        ConnectorWorkspace profile = new ConnectorWorkspace(scope.owner(), scope.device());
        int version = accountGeneration;
        if (!scope.valid() || scope.session().isEmpty() || index < 0 || index >= 10
                || !profile.equals(connectorWorkspace)) throw new IOException("attachment unavailable");
        JSONObject response = rpc("AndroidReadQueuedHerAttachment", fields("owner", scope.owner(),
                "device", scope.device(), "machine", scope.machine(), "session", scope.session(), "index", index), 5_000);
        if (version != accountGeneration || !profile.equals(connectorWorkspace)) throw new IOException("attachment unavailable");
        return response;
    }

    private void queuedConversationCommand(String method, HerConversationActions.Scope scope, Consumer<JSONObject> completion) {
        ConnectorWorkspace profile = new ConnectorWorkspace(scope.owner(), scope.device());
        if (closed || !scope.valid() || scope.session().isEmpty() || !profile.equals(connectorWorkspace)) return;
        int version = accountGeneration;
        io.execute(() -> {
            if (version != accountGeneration || !profile.equals(connectorWorkspace)) return;
            JSONObject reply = null;
            try {
                reply = rpc(method, fields("owner", scope.owner(),
                        "device", scope.device(), "machine", scope.machine(), "session", scope.session()), 5_000);
            } catch (Exception ignored) {
                // Do not expose native transport details or blindly repeat a mutation.
            }
            JSONObject result = reply;
            main.post(() -> {
                if (!closed && version == accountGeneration && profile.equals(connectorWorkspace)) completion.accept(result);
            });
        });
    }

    void conversationCommand(HerConversationActions.Scope scope, HerConversationActions.Action action, String title,
                             JSONObject before, SettingsResult completion) {
        boolean write = action != HerConversationActions.Action.READ && action != HerConversationActions.Action.ARCHIVED;
        if (!running || closed || !scope.valid() || !scope.equals(conversationScope(scope.session())) ||
                write && (changingConversation || familyArchiveRefresh != null || !HerConversationActions.matches(taskRecord, scope))) {
            completion.complete(null, "unavailable");
            return;
        }
        int version = selection;
        if (write) {
            changingConversation = true;
            publish();
        }
        JSONObject request = HerConversationActions.request(scope, action, title, before);
        (write ? sends : io).execute(() -> {
            if (version != selection || !scope.equals(conversationScope(scope.session()))) return;
            JSONObject reply = null;
            try {
                reply = rpc("AndroidHerConversation", request, 20_000);
            } catch (Exception ignored) {
                // The UI reports the failure without exposing native transport details.
            }
            JSONObject result = reply;
            main.post(() -> {
                if (!current(version) || !scope.equals(conversationScope(scope.session()))) return;
                if (write) {
                    JSONObject row = result == null ? null : result.optJSONObject("session");
                    if (HerConversationActions.matches(row, scope)) taskRecord = row;
                    changingConversation = false;
                    publish();
                }
                completion.complete(result, result == null ? "unavailable" : null);
            });
        });
    }

    void refreshFamilyArchiveRecord(HerConversationActions.Scope scope) {
        if (!running || closed || task.isEmpty() || !scope.equals(conversationScope(task))) return;
        Object refresh = new Object();
        familyArchiveRefresh = refresh;
        publish();
        readFamilyArchiveRecord(scope, refresh, 0);
    }

    private void readFamilyArchiveRecord(HerConversationActions.Scope scope, Object refresh, int attempts) {
        if (familyArchiveRefresh != refresh || !running || closed || !scope.equals(conversationScope(task))) return;
        conversationCommand(scope, HerConversationActions.Action.READ, "", null, (result, failure) -> {
            if (familyArchiveRefresh != refresh || !running || closed || !scope.equals(conversationScope(task))) return;
            JSONObject row = result == null ? null : result.optJSONObject("session");
            if (failure == null && !conversation.isEmpty() && HerConversationActions.matches(row, scope)
                    && conversation.equals(row.optString("providerSessionRef"))) {
                // Watch may already have a newer record; don't replace it with an earlier reply.
                try {
                    Instant verifiedAt = Instant.parse(row.optString("updatedAt"));
                    if (taskRecord == null || !verifiedAt.isBefore(Instant.parse(taskRecord.optString("updatedAt")))) {
                        taskRecord = row;
                    }
                    familyArchiveRefresh = null;
                    publish();
                    return;
                } catch (java.time.format.DateTimeParseException ignored) {
                    // Do not unlock the composer using an incomplete receipt.
                }
            }
            main.postDelayed(() -> readFamilyArchiveRecord(scope, refresh, Math.min(attempts + 1, 5)), delay(attempts));
        });
    }

    void observeConversation(JSONObject row) {
        if (row == null || taskRecord == null ||
                !HerConversationActions.matches(row, conversationScope(taskRecord.optString("sessionId")))) return;
        try {
            if (Instant.parse(row.optString("updatedAt")).isAfter(Instant.parse(taskRecord.optString("updatedAt")))) {
                // Keep the native provider binding from the trusted session lookup.
                JSONObject updated = new JSONObject(row.toString());
                put(updated, "providerSessionRef", taskRecord.optString("providerSessionRef"));
                taskRecord = updated;
                publish();
            }
        } catch (Exception ignored) {
            // Ignore incomplete or older Watch rows.
        }
    }

    private boolean writableConversation() {
        return clearingMain == null && familyArchiveRefresh == null && !changingConversation
                && (task.isEmpty() || HerConversationActions.writable(taskRecord));
    }

    void createConversation(String initialPrompt) {
        if (!running || machine.isEmpty() || initialPrompt.trim().isEmpty()) return;
        if (draftCreation == null || !draftCreation.machine.equals(machine)
                || !draftCreation.text.equals(initialPrompt)) {
            draftCreation = new Creation(machine, initialPrompt, UUID.randomUUID().toString());
        }
        Creation creation = draftCreation;
        int owner = accountGeneration;
        JSONObject request = fields("machineId", creation.machine, "commandId", creation.id,
                "initialPrompt", initialPrompt, "locale", locale(),
                "modelSelection", fields("instanceId", "her"),
                "interactionMode", "INTERACTION_MODE_CODE");
        io.execute(() -> {
            if (owner != accountGeneration) return;
            try {
                JSONObject reply = rpc(SESSION + "StartSession", request, 30_000);
                main.post(() -> {
                    if (closed || owner != accountGeneration) return;
                    if (draftCreation == creation) draftCreation = null;
                    listener.onHerCreated(reply);
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (!closed && owner == accountGeneration) listener.onHerError("createConversation", message(e));
                });
            }
        });
    }

    private void startEnvironment() {
        if (!running || environment != null) return;
        environment = start(true, request("bots/subscribe", new JSONObject()));
    }

    void onModelReady(String machineId) {
        if (machine.equals(machineId)) startChat();
    }

    private void startChat() {
        if (!running || chat != null || bot == null || clearingMain != null
                || !task.isEmpty() && (taskRecord == null || conversation.isEmpty())) return;
        JSONObject params = fields("bot_id", bot.optString("id"), "history_limit", HISTORY,
                "events", fields("exclude", new JSONArray(java.util.List.of(
                        "text_delta", "thinking_delta", "tool_call_delta", "tool_progress"))));
        if (!conversation.isEmpty()) put(params, "conversation", conversation);
        // Kept snapshots are useful for text immediately; only a previously authenticated
        // transcript can seed incremental reads for inline pictures.
        if (verifiedPhotoTranscript() && snapshot.optLong("last_seq") > 0 && !epoch.isEmpty()) {
            put(params, "session_id", nativeSession());
            put(params, "resume_epoch", epoch);
            put(params, "after_seq", snapshot.optLong("last_seq"));
        }
        chat = start(false, request("bots/open", params));
    }

    private Stream start(boolean bots, JSONObject setup) {
        Stream stream = new Stream(bots, selection);
        JSONObject request = fields("machineId", machine, "open",
                fields("setup", new JSONArray().put(setup)));
        io.execute(() -> {
            String failure = "";
            try {
                long handle = NativeCore.openStream("HerOpen", encode(request));
                stream.handle = handle;
                while (!stream.cancelled) {
                    byte[] frame = NativeCore.nextFrame(handle);
                    if (frame == null) break;
                    JSONObject event = object(frame);
                    main.post(() -> frame(stream, event));
                }
            } catch (Exception e) {
                failure = message(e);
            } finally {
                stream.ended = true;
                if (stream.handle != 0) NativeCore.closeStream(stream.handle);
                String why = failure;
                main.post(() -> ended(stream, why));
            }
        });
        return stream;
    }

    private boolean current(Stream stream) {
        return current(stream.version) && (stream.bots ? environment : chat) == stream;
    }

    private void frame(Stream stream, JSONObject event) {
        if (!current(stream)) return;
        try {
            JSONObject opened = event.optJSONObject("opened");
            if (opened != null) {
                JSONArray results = opened.getJSONArray("responses");
                JSONObject answer = result(results.getJSONObject(0));
                if (stream.bots) {
                    envFailures = 0;
                    listed = true;
                    stream.connectionId = opened.getString("connectionId");
                    setBot(defaultBot(answer.optJSONArray("bots")));
                } else {
                    String session = answer.getString("session_id");
                    if (session.isEmpty() || !conversation.isEmpty() && !conversation.equals(session)
                            || isMain() && session.equals(retiredMain)) {
                        throw new JSONException("Her returned another conversation.");
                    }
                    String openedConnection = opened.getString("connectionId");
                    clearKeptMainForDisplay();
                    if (answer.optBoolean("incremental") && verifiedPhotoTranscript() && session.equals(nativeSession())) {
                        JSONArray missed = answer.optJSONArray("events");
                        for (int i = 0; missed != null && i < missed.length(); i++) {
                            reduce(snapshot, missed.getJSONObject(i));
                        }
                        put(snapshot, "last_seq", Math.max(snapshot.optLong("last_seq"), answer.optLong("last_seq")));
                    } else {
                        JSONObject next = answer.getJSONObject("snapshot");
                        if (!session.equals(nativeSession(next))) throw new JSONException("Her returned another conversation.");
                        HerAgentRecords.install(next);
                        snapshot = next;
                        HerReplyDraft.Target photoTarget = nativePhotoTarget();
                        photoTranscript = photoTarget != null && !openedConnection.isEmpty()
                                ? new PhotoTranscript(photoTarget, next) : null;
                        agentHistory.clear();
                    }
                    epoch = answer.optString("resume_epoch", snapshot.optString("resume_epoch"));
                    connection = openedConnection;
                    chatFailures = 0;
                    error = "";
                    settle();
                    refreshKept();
                }
                publish();
                return;
            }
            JSONObject notification = event.optJSONObject("notification");
            if (notification == null) return;
            String method = notification.optString("method");
            if (stream.bots && method.equals("bots/changed")) {
                JSONObject params = embedded(notification, "params");
                JSONObject next = defaultBot(params.optJSONArray("bots"));
                if (next != null) setBot(next);
                else if (bot != null && contains(params.optJSONArray("deleted"), bot.optString("id"))) {
                    setBot(null);
                }
                publish();
            } else if (stream.bots && method.equals("mcp/changed") && !stream.connectionId.isEmpty()) {
                connectorRevision++;
                publish();
            } else if (!stream.bots && (method.equals("session/event") || method.equals("session/detached"))) {
                JSONObject params = embedded(notification, "params");
                if (snapshot == null || !nativeSession().equals(params.optString("session_id"))) return;
                if (method.equals("session/detached")) {
                    if (closedAttachmentConversation(nativeSession(), params)) {
                        forgetAttachmentBinding();
                        if (isMain()) {
                            retiredMain = nativeSession();
                            if (clearingMain == null) discardRetiredSnapshot();
                        }
                    }
                    ended(stream, "");
                } else {
                    reduce(snapshot, params.getJSONObject("event"));
                    settle();
                    publish();
                }
            }
        } catch (Exception e) {
            ended(stream, message(e));
        }
    }

    private void ended(Stream stream, String failure) {
        if (!current(stream)) return;
        stream.cancel();
        if (stream.bots) {
            environment = null;
            if (bot == null) error = failure;
            main.postDelayed(() -> {
                if (current(stream.version)) startEnvironment();
            }, delay(envFailures++));
        } else {
            chat = null;
            connection = "";
            agentHistory.clear();
            error = failure;
            main.postDelayed(() -> {
                if (current(stream.version)) startChat();
            }, delay(chatFailures++));
        }
        publish();
    }

    private void setBot(JSONObject value) {
        String old = bot == null ? "" : bot.optString("id");
        String next = value == null ? "" : value.optString("id");
        bot = value;
        if (value == null) error = "Her is not available on this environment.";
        if (!old.equals(next)) {
            discarding = null;
            approval = responding = null;
            if (chat != null) chat.cancel();
            chat = null;
            if (!old.isEmpty()) {
                snapshot = null;
                photoTranscript = null;
                epoch = "";
                connection = "";
                retiredMain = "";
                clearingMain = null;
                forgetAttachmentBinding();
            }
            waiting.clear();
            retainedOther = null;
            waitRevision++;
            if (value != null) {
                error = "";
                refreshKept();
            }
        }
        startChat();
    }

    private static JSONObject defaultBot(JSONArray bots) {
        for (int i = 0; bots != null && i < bots.length(); i++) {
            JSONObject bot = bots.optJSONObject(i);
            if (bot != null && bot.optBoolean("default") && !bot.optString("id").isEmpty()) return bot;
        }
        return null;
    }

    void refreshKept() {
        if (!running || closed || machine.isEmpty()) return;
        if (refreshing) {
            refreshAgain = true;
            return;
        }
        refreshing = true;
        int version = selection;
        int revision = waitRevision;
        String here = machine;
        String assistant = bot == null ? "" : bot.optString("id");
        ConnectorWorkspace workspace = connectorWorkspace;
        io.execute(() -> {
            JSONObject kept = null;
            JSONArray outbox = null;
            try {
                kept = rpc("GetHerConversation", fields("machineId", here), 5_000);
            } catch (Exception ignored) {
                // An unavailable transcript must not prevent reading the local outbox.
            }
            try {
                JSONObject result = rpc("ListHerWaiting", fields("machineId", here, "botId", assistant), 5_000);
                outbox = result.has("waiting") ? result.optJSONArray("waiting") : new JSONArray();
            } catch (Exception ignored) {
                // The live stream may still be ready; retained state is best effort.
            }
            JSONObject saved = kept;
            JSONArray messages = outbox;
            main.post(() -> {
                if (!current(version)) return;
                if (saved != null && workspace.equals(connectorWorkspace)) applyKept(saved);
                if (revision == waitRevision && workspace.equals(connectorWorkspace) && messages != null) {
                    waiting.clear();
                    for (int i = 0; messages != null && i < messages.length(); i++) {
                        JSONObject row = messages.optJSONObject(i);
                        if (row != null && matchesSelection(row)) {
                            JSONArray paths = row.optJSONArray("localPaths");
                            if (paths != null && paths.length() != 0) put(row, "attachmentCount", Math.min(8, paths.length()));
                            row.remove("localPaths");
                            waiting.put(row.optString("id"), row);
                        }
                    }
                    OtherWaitingScope scope = otherWaitingScope();
                    retainedOther = scope == null ? null : projectOtherWaiting(scope, messages);
                    settle();
                } else if (revision != waitRevision || !workspace.equals(connectorWorkspace)) {
                    refreshAgain = true;
                }
                refreshing = false;
                publish();
                if (refreshAgain) {
                    refreshAgain = false;
                    refreshKept();
                }
            });
        });
    }

    private void applyKept(JSONObject kept) {
        if (!connection.isEmpty() || verifiedPhotoTranscript()) return;
        try {
            JSONObject savedBot = embedded(kept, "bot");
            if (bot == null && !listed && !savedBot.optString("id").isEmpty()) setBot(savedBot);
            if (!isMain() || bot == null || !bot.optString("id").equals(savedBot.optString("id"))) return;
            JSONObject saved = embedded(kept, "snapshot");
            if (!nativeSession(saved).isEmpty() && !nativeSession(saved).equals(retiredMain) && (snapshot == null
                    || nativeSession(saved).equals(nativeSession()) && saved.optLong("last_seq") > snapshot.optLong("last_seq"))) {
                HerAgentRecords.install(saved);
                snapshot = saved;
                photoTranscript = null;
                epoch = saved.optString("resume_epoch");
                settle();
            }
        } catch (JSONException | IllegalArgumentException ignored) {
            // The cache may be empty until a Her client has opened this conversation.
        }
    }

    private String mainWaitingSession() {
        return isMain() ? mainWaitingSession(nativeSession(), currentAttachment) : "";
    }

    static String mainWaitingSession(String snapshotSession, AttachmentScope allowed) {
        return snapshotSession.isEmpty() && allowed != null ? allowed.target().session() : snapshotSession;
    }

    static boolean closedAttachmentConversation(String session, JSONObject params) {
        return !session.isEmpty() && session.equals(params.opt("session_id")) && "closed".equals(params.opt("reason"));
    }

    private boolean matchesSelection(JSONObject message) {
        return bot != null && (task.isEmpty() || !conversation.isEmpty()) && waitingBelongs(message, machine,
                bot.optString("id"), waitingConversation(message, conversation, mainWaitingSession()),
                message.optString("id"));
    }

    static String waitingConversation(JSONObject row, String logical, String mainSession) {
        return row != null && logical.isEmpty() && !mainSession.isEmpty() && mainSession.equals(row.opt("conversation"))
                ? mainSession : logical;
    }

    record WaitingDiscard(String owner, String device, String machine, String bot, String conversation,
                          String id, int selection, int account) {}

    record OtherWaitingScope(String owner, String device, String machine, String bot, String main,
                             int selection, int account) {}

    record OtherWaiting(WaitingDiscard offer, Instant created) {}

    record OtherWaitingState(OtherWaitingScope scope, List<OtherWaiting> rows) {}

    private OtherWaitingScope otherWaitingScope() {
        ConnectorWorkspace workspace = connectorWorkspace;
        String main = mainWaitingSession(), assistant = bot == null ? "" : bot.optString("id");
        if (!running || closed || !isMain() || machine.isEmpty() || main.isEmpty() || assistant.isEmpty()
                || workspace.owner.isEmpty() || workspace.device.isEmpty()) return null;
        return new OtherWaitingScope(workspace.owner, workspace.device, machine, assistant, main, selection, accountGeneration);
    }

    OtherWaitingState otherWaiting() {
        OtherWaitingScope scope = otherWaitingScope();
        if (scope == null) return null;
        return retainedOther != null && scope.equals(retainedOther.scope) ? retainedOther
                : new OtherWaitingState(scope, List.of());
    }

    static OtherWaitingState projectOtherWaiting(OtherWaitingScope scope, JSONArray messages) {
        Map<String, OtherWaiting> rows = new LinkedHashMap<>();
        for (int i = 0; messages != null && i < messages.length(); i++) {
            JSONObject row = messages.optJSONObject(i);
            if (row == null || !(row.opt("conversation") instanceof String route) || route.isEmpty()
                    || route.equals(scope.main) || route.getBytes(StandardCharsets.UTF_8).length > 256
                    || route.codePoints().anyMatch(c -> Character.isISOControl(c) || Character.isSpaceChar(c)
                            || Character.isWhitespace(c))) continue;
            String id = row.optString("id");
            if (!id.matches("[A-Za-z0-9_-]{1,64}") || !waitingBelongs(row, scope.machine, scope.bot, route, id)) continue;
            WaitingDiscard offer = new WaitingDiscard(scope.owner, scope.device, scope.machine, scope.bot, route,
                    id, scope.selection, scope.account);
            rows.putIfAbsent(id, new OtherWaiting(offer, waitingDate(row)));
        }
        return new OtherWaitingState(scope, List.copyOf(rows.values()));
    }

    private static Instant waitingDate(JSONObject row) {
        String value = row.optString("createdAt");
        if (value.length() > 64) return null;
        try {
            Instant time = Instant.parse(value);
            return time.getEpochSecond() >= 0 && time.getEpochSecond() < 253_402_300_800L ? time : null;
        } catch (java.time.format.DateTimeParseException ignored) {
            return null;
        }
    }

    WaitingDiscard waitingDiscard(String id) {
        ConnectorWorkspace workspace = connectorWorkspace;
        JSONObject row = waiting.get(id);
        JSONObject attempt = outgoing.get(id);
        String botId = bot == null ? "" : bot.optString("id");
        if (!running || closed || discarding != null || row == null || workspace.owner.isEmpty() || workspace.device.isEmpty()
                || (!task.isEmpty() && conversation.isEmpty()) || (attempt != null && attempt.optBoolean("sending"))
                || !matchesSelection(row)) return null;
        return new WaitingDiscard(workspace.owner, workspace.device, machine, botId,
                waitingConversation(row, conversation, mainWaitingSession()), id,
                selection, accountGeneration);
    }

    static boolean waitingBelongs(JSONObject row, String machine, String bot, String conversation, String id) {
        return row != null && !id.isBlank() && id.length() <= 256 && !machine.isEmpty() && !bot.isEmpty()
                && id.equals(row.opt("id")) && machine.equals(row.opt("machineId")) && bot.equals(row.opt("botId"))
                && conversation.equals(row.has("conversation") ? row.opt("conversation") : "")
                && !row.optBoolean("sending") && !row.optBoolean("delivered") && !row.optBoolean("sendFailed");
    }

    static JSONObject waitingDiscardRequest(WaitingDiscard offer) {
        return fields("owner", offer.owner, "device", offer.device, "machine", offer.machine, "bot", offer.bot,
                "conversation", offer.conversation, "id", offer.id);
    }

    static boolean waitingDiscarded(String id, JSONObject receipt) {
        return receipt != null && receipt.length() == 2 && id.equals(receipt.opt("id"))
                && Boolean.TRUE.equals(receipt.opt("discarded"));
    }

    boolean discardWaiting(WaitingDiscard offer, SettingsResult completion) {
        if (offer == null || !offer.equals(waitingDiscard(offer.id))) return false;
        return discardWaiting(offer, null, completion);
    }

    boolean discardOtherWaiting(OtherWaitingScope expected, WaitingDiscard offer, SettingsResult completion) {
        OtherWaitingState current = otherWaiting();
        if (discarding != null || offer == null || current == null || !current.scope.equals(expected)
                || current.rows.stream().noneMatch(row -> offer.equals(row.offer))) return false;
        return discardWaiting(offer, expected, completion);
    }

    private boolean discardWaiting(WaitingDiscard offer, OtherWaitingScope other, SettingsResult completion) {
        discarding = offer;
        publish();
        io.execute(() -> {
            if (discarding != offer || !currentDiscardScope(offer)) return;
            JSONObject reply = null;
            String error = null;
            try {
                reply = rpc("AndroidDiscardHerWaiting", waitingDiscardRequest(offer), 7_000);
            } catch (NativeCore.RpcException failure) {
                error = failure.code;
            } catch (Exception failure) {
                error = "unavailable";
            }
            JSONObject receipt = reply;
            String failure = error;
            main.post(() -> {
                if (discarding != offer || !currentDiscardScope(offer)) return;
                discarding = null;
                boolean removed = failure == null && waitingDiscarded(offer.id, receipt);
                if (removed) {
                    waiting.remove(offer.id);
                    outgoing.remove(offer.id);
                    if (other != null && retainedOther != null && other.equals(retainedOther.scope)) {
                        List<OtherWaiting> remaining = new ArrayList<>(retainedOther.rows);
                        remaining.removeIf(row -> offer.equals(row.offer));
                        retainedOther = new OtherWaitingState(other, List.copyOf(remaining));
                    }
                }
                ++waitRevision;
                refreshKept();
                publish();
                completion.complete(removed ? receipt : null, removed ? null : failure == null ? "unavailable" : failure);
            });
        });
        return true;
    }

    private boolean currentDiscardScope(WaitingDiscard offer) {
        ConnectorWorkspace workspace = connectorWorkspace;
        return current(offer.selection) && accountGeneration == offer.account
                && offer.owner.equals(workspace.owner) && offer.device.equals(workspace.device);
    }

    String send(String text) {
        if (!running || closed || !writableConversation() || text.trim().isEmpty()) return "";
        if (bot == null || !isMain() && conversation.isEmpty()) {
            listener.onHerError("send", "Her has not opened this conversation yet.");
            return "";
        }
        String id = "hw_" + UUID.randomUUID();
        int owner = accountGeneration;
        JSONObject message = fields("id", id, "machineId", machine, "botId", bot.optString("id"),
                "conversation", conversation, "text", text, "locale", locale());
        if (!connection.isEmpty()) {
            put(message, "connectionId", connection);
            put(message, "sessionId", nativeSession());
        }
        JSONObject pending = fields("id", id, "text", text, "sending", true,
                "createdAt", Instant.now().toString());
        outgoing.put(id, pending);
        publish();
        sends.execute(() -> {
            if (owner != accountGeneration) return;
            try {
                JSONObject reply = rpc("HerSend", message, 45_000);
                main.post(() -> {
                    if (closed || !outgoing.containsKey(id)) return;
                    JSONObject kept = reply.optJSONObject("waiting");
                    if (kept != null && id.equals(kept.opt("id")) && matchesSelection(kept)) {
                        outgoing.remove(id);
                        waiting.put(id, kept);
                        waitRevision++;
                        refreshKept();
                    } else {
                        put(pending, "sending", false);
                        put(pending, "delivered", reply.optBoolean("delivered"));
                    }
                    settle();
                    publish();
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (closed || !outgoing.containsKey(id)) return;
                    put(pending, "sending", false);
                    put(pending, "sendUnknown", true);
                    put(pending, "error", message(e));
                    listener.onHerError("send", message(e));
                    refreshKept();
                    publish();
                });
            }
        });
        return id;
    }

    record TextRefusal(HerReplyDraft.Target target, String id, String text) {}

    TextRefusal textRefusal(String id, QuoteScope scope) {
        TextRefusal refusal = textRefusals.get(id);
        return scope != null && scope.equals(quoteScope()) && refusal != null && refusal.target.equals(scope.target)
                && outgoing.containsKey(id) && !waiting.containsKey(id) ? refusal : null;
    }

    boolean editText(QuoteScope scope, TextRefusal refusal) {
        if (refusal != textRefusal(refusal.id, scope)) return false;
        textRefusals.remove(refusal.id);
        outgoing.remove(refusal.id);
        publish();
        return true;
    }

    boolean retryText(QuoteScope scope, TextRefusal refusal) {
        return refusal == textRefusal(refusal.id, scope) && sendScopedText(scope, refusal);
    }

    String sendText(QuoteScope scope, String text) {
        if (scope == null || text.getBytes(StandardCharsets.UTF_8).length > (64 << 10)) return send(text);
        TextRefusal attempt = new TextRefusal(scope.target, "hw_" + UUID.randomUUID(), text);
        return sendScopedText(scope, attempt) ? attempt.id : "";
    }

    private boolean sendScopedText(QuoteScope scope, TextRefusal attempt) {
        if (scope == null || !scope.equals(quoteScope()) || !attempt.target.equals(scope.target) || attempt.text.isBlank()) return false;
        JSONObject pending = fields("id", attempt.id, "text", attempt.text, "sending", true,
                "createdAt", Instant.now().toString());
        JSONObject previous = outgoing.put(attempt.id, pending);
        TextRefusal previousRefusal = textRefusals.remove(attempt.id);
        JSONObject request = scopedTextRequest(attempt, scope.connection, locale());
        try {
            sends.execute(() -> {
                JSONObject result = null;
                if (currentQuote(scope)) {
                    try {
                        result = rpc("AndroidHerSendText", request, 45_000);
                    } catch (Exception ignored) {
                        // Only an exact typed refusal can enable editing or resending the message.
                    }
                }
                JSONObject receipt = result;
                main.post(() -> {
                    if (closed || scope.account != accountGeneration || outgoing.get(attempt.id) != pending) return;
                    put(pending, "sending", false);
                    switch (textReceipt(attempt, receipt)) {
                        case REFUSED -> {
                            put(pending, "sendFailed", true);
                            waiting.remove(attempt.id);
                            textRefusals.put(attempt.id, attempt);
                        }
                        case DELIVERED -> put(pending, "delivered", true);
                        case WAITING -> {
                            outgoing.remove(attempt.id);
                            waiting.put(attempt.id, receipt.optJSONObject("waiting"));
                        }
                        case UNCONFIRMED -> put(pending, "sendUnknown", true);
                    }
                    waitRevision++;
                    settle();
                    refreshKept();
                    publish();
                });
            });
        } catch (RejectedExecutionException ignored) {
            if (previous == null) outgoing.remove(attempt.id);
            else outgoing.put(attempt.id, previous);
            if (previousRefusal != null) textRefusals.put(attempt.id, previousRefusal);
            return false;
        }
        publish();
        return true;
    }

    static JSONObject scopedTextRequest(TextRefusal attempt, String connection, String locale) {
        HerReplyDraft.Target target = attempt.target;
        return fields("owner", target.owner(), "device", target.device(), "machine", target.machine(), "locale", locale,
                "bot", target.bot(), "conversation", target.conversation(), "session", target.session(),
                "connection", connection, "id", attempt.id, "text", attempt.text);
    }

    enum TextReceipt { REFUSED, DELIVERED, WAITING, UNCONFIRMED }

    static TextReceipt textReceipt(TextRefusal attempt, JSONObject receipt) {
        HerReplyDraft.Target scope = attempt.target;
        if (receipt == null || !attempt.id.equals(receipt.opt("id")) || !scope.machine().equals(receipt.opt("machine"))
                || !scope.bot().equals(receipt.opt("bot")) || !scope.session().equals(receipt.opt("session"))) {
            return TextReceipt.UNCONFIRMED;
        }
        boolean pure = !receipt.has("waiting");
        if (pure && !receipt.has("delivered") && Boolean.TRUE.equals(receipt.opt("refused"))) return TextReceipt.REFUSED;
        if (pure && !receipt.has("refused") && Boolean.TRUE.equals(receipt.opt("delivered"))) return TextReceipt.DELIVERED;
        JSONObject row = receipt.optJSONObject("waiting");
        return !receipt.has("delivered") && !receipt.has("refused")
                && waitingBelongs(row, scope.machine(), scope.bot(), scope.session(), attempt.id)
                && attempt.text.equals(row.opt("text")) && !row.has("localPaths") && !row.has("quotes") && !row.has("reply")
                ? TextReceipt.WAITING : TextReceipt.UNCONFIRMED;
    }

    record QuoteScope(HerReplyDraft.Target target, String connection, Stream stream, int selection, int account) {}

    record AttachmentScope(HerReplyDraft.Target target, boolean online) {}

    AttachmentScope attachmentScope() { return currentAttachment; }

    private AttachmentRoute attachmentRoute() {
        ConnectorWorkspace workspace = connectorWorkspace;
        if (!running || closed || !writableConversation() || machine.isEmpty() || bot == null
                || workspace.owner.isEmpty() || workspace.device.isEmpty()
                || !task.isEmpty() && conversation.isEmpty()) return null;
        String assistant = bot.optString("id");
        return assistant.isEmpty() ? null : new AttachmentRoute(workspace, machine, assistant, task, conversation, selection);
    }

    private void forgetAttachmentBinding() {
        attemptedAttachment = null;
        certifiedAttachment = null;
        currentAttachment = null;
    }

    private void updateAttachmentScope() {
        AttachmentRoute route = attachmentRoute();
        if (route == null) {
            currentAttachment = null;
            return;
        }
        QuoteScope live = quoteScope();
        if (live != null) {
            attemptedAttachment = route;
            certifiedAttachment = live.target();
            currentAttachment = new AttachmentScope(live.target(), true);
            return;
        }
        String visible = nativeSession();
        HerReplyDraft.Target retained = certifiedAttachment;
        if (retained != null && (!retained.equals(attachmentTarget(route, retained.session()))
                || !visible.isEmpty() && !visible.equals(retained.session()))) retained = null;
        currentAttachment = retained == null ? null : new AttachmentScope(retained, false);
        if (route.equals(attemptedAttachment)) return;
        attemptedAttachment = route;
        JSONObject input = fields("owner", route.workspace.owner, "device", route.workspace.device, "machine", route.machine,
                "bot", route.bot, "conversation", route.conversation);
        io.execute(() -> {
            String session = "";
            try {
                JSONObject reply = rpc("AndroidHerAttachmentBinding", input, 5_000);
                if (reply.length() == 1 && reply.opt("session") instanceof String value) session = value;
            } catch (Exception ignored) {
                // Missing authority leaves the picker and the local queue unavailable.
            }
            HerReplyDraft.Target result = attachmentTarget(route, session);
            main.post(() -> {
                if (!route.equals(attachmentRoute()) || quoteScope() != null) return;
                certifiedAttachment = result.valid() ? result : null;
                publish();
                if (certifiedAttachment != null) refreshKept();
            });
        });
    }

    private static HerReplyDraft.Target attachmentTarget(AttachmentRoute r, String session) {
        return new HerReplyDraft.Target(r.workspace.owner, r.workspace.device, r.machine, r.task, r.bot, r.conversation, session);
    }

    QuoteScope quoteScope() {
        Stream stream = chat;
        ConnectorWorkspace workspace = connectorWorkspace;
        if (!running || closed || !writableConversation() || stream == null || stream.cancelled || stream.ended
                || connection.isEmpty() || bot == null) return null;
        HerReplyDraft.Target target = new HerReplyDraft.Target(workspace.owner, workspace.device, machine, task,
                bot.optString("id"), conversation, nativeSession());
        return target.valid() ? new QuoteScope(target, connection, stream, selection, accountGeneration) : null;
    }

    private boolean currentQuote(QuoteScope scope) {
        ConnectorWorkspace workspace = connectorWorkspace;
        return current(scope.selection) && scope.account == accountGeneration && !scope.stream.cancelled
                && !scope.stream.ended && scope.target.owner().equals(workspace.owner)
                && scope.target.device().equals(workspace.device);
    }

    boolean sendQuoted(QuoteScope scope, HerReplyDraft.Attempt sent, SettingsResult completion) {
        if (scope == null || !scope.equals(quoteScope()) || !sent.validFor(scope.target)
                || sent.text().getBytes(StandardCharsets.UTF_8).length > (64 << 10)) return false;
        JSONObject request = HerReplyDraft.request(sent, scope.connection, locale());
        try {
            sends.execute(() -> {
                JSONObject reply = null;
                if (currentQuote(scope)) {
                    try {
                        reply = rpc("AndroidHerSendQuoted", request, 45_000);
                    } catch (Exception ignored) {
                        // The same message ID can be explicitly retried; never fall back to plain send.
                    }
                }
                JSONObject receipt = reply;
                main.post(() -> {
                    if (closed || scope.account != accountGeneration) return;
                    JSONObject row = quotedWaiting(scope.target, sent, receipt);
                    boolean delivered = receipt != null && !receipt.has("waiting") && Boolean.TRUE.equals(receipt.opt("delivered"));
                    if (!delivered && row == null) {
                        completion.complete(null, "unconfirmed");
                        return;
                    }
                    QuoteScope live = quoteScope();
                    if (live != null && scope.target.equals(live.target)) {
                        if (row != null) {
                            waiting.put(sent.id(), row);
                            waitRevision++;
                            refreshKept();
                        } else {
                            JSONArray quotes = new JSONArray();
                            for (HerReplyDraft.Selection pick : sent.quotes()) quotes.put(pick.quote().json());
                            outgoing.put(sent.id(), fields("id", sent.id(), "text", sent.text(), "delivered", true,
                                    "quotes", quotes));
                        }
                        settle();
                        publish();
                    }
                    completion.complete(receipt, null);
                });
            });
            return true;
        } catch (RejectedExecutionException ignored) {
            return false;
        }
    }

    static JSONObject quotedWaiting(HerReplyDraft.Target target, HerReplyDraft.Attempt sent, JSONObject receipt) {
        JSONObject row = receipt == null || Boolean.TRUE.equals(receipt.opt("delivered")) ? null : receipt.optJSONObject("waiting");
        if (!waitingBelongs(row, target.machine(), target.bot(), target.session(), sent.id())
                || !sent.text().equals(row.has("text") ? row.opt("text") : "")) return null;
        List<HerReplyDraft.Quote> quotes = HerReplyDraft.waitingQuotes(row);
        if (quotes.size() != sent.quotes().size()) return null;
        for (int i = 0; i < quotes.size(); i++) if (!quotes.get(i).equals(sent.quotes().get(i).quote())) return null;
        return row;
    }

    record Attachment(String stageId, String name, String kind, long size, String sha256) {
        JSONObject sendJSON() {
            return fields("stageId", stageId, "name", name, "kind", kind, "size", size, "sha256", sha256);
        }
    }

    static String attachmentScope(HerReplyDraft.Target target) {
        String joined = String.join("\0", target.owner(), target.device(), target.machine(), target.bot(), target.session());
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(joined.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(64);
            for (byte value : bytes) {
                out.append(Character.forDigit((value >>> 4) & 15, 16)).append(Character.forDigit(value & 15, 16));
            }
            return out.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    boolean sendAttached(AttachmentScope scope, List<HerReplyDraft.Selection> quotes, String text, String id,
                         List<Attachment> files, SettingsResult completion) {
        if (scope == null || !scope.equals(attachmentScope()) || !id.matches("hw_[A-Za-z0-9_-]{1,61}")
                || files.isEmpty() || files.size() > 8 || quotes.size() > HerReplyDraft.MAX_QUOTES
                || !scope.online && !quotes.isEmpty()
                || quotes.stream().anyMatch(pick -> !scope.target.equals(pick.target()))) return false;
        QuoteScope live = scope.online ? quoteScope() : null;
        if (scope.online && (live == null || !scope.target.equals(live.target))) return false;
        int version = selection, account = accountGeneration;
        String words = HerReplyDraft.clean(text);
        if (words.getBytes(StandardCharsets.UTF_8).length > (64 << 10)) return false;
        List<HerReplyDraft.Selection> picks = List.copyOf(quotes);
        int count = files.size();
        JSONObject request = attachedRequest(scope.target, live == null ? "" : live.connection, locale(), picks, words, id, files);
        try {
            sends.execute(() -> {
                JSONObject reply = null;
                String error = "scope_changed";
                if (version == selection && account == accountGeneration && scope.equals(currentAttachment)
                        && (live == null || currentQuote(live))) {
                    try {
                        reply = rpc("AndroidHerSendAttached", request, 90_000);
                        error = null;
                    } catch (NativeCore.RpcException e) {
                        error = "failed_precondition".equals(e.code) ? e.code : "unconfirmed";
                    } catch (Exception ignored) {
                        error = "unconfirmed";
                    }
                }
                JSONObject receipt = reply;
                String failure = error;
                main.post(() -> {
                    if (closed || !current(version) || account != accountGeneration) {
                        completion.complete(null, "scope_changed");
                        return;
                    }
                    AttachmentScope now = attachmentScope();
                    if (now == null || !scope.target.equals(now.target)) {
                        completion.complete(null, "scope_changed");
                        return;
                    }
                    if (failure != null || !attachedReceipt(scope.target, picks, words, id, count, receipt)) {
                        if (!scope.online && "failed_precondition".equals(failure)) {
                            forgetAttachmentBinding();
                            publish();
                        }
                        completion.complete(null, failure == null ? "unconfirmed" : failure);
                        return;
                    }
                    JSONObject row = receipt.optJSONObject("waiting");
                    if (row != null) {
                        put(row, "attachmentCount", count);
                        waiting.put(id, row);
                        waitRevision++;
                        refreshKept();
                    } else {
                        JSONArray submittedQuotes = new JSONArray();
                        for (HerReplyDraft.Selection pick : picks) submittedQuotes.put(pick.quote().json());
                        outgoing.put(id, fields("id", id, "text", words, "delivered", true,
                                "attachmentCount", count, "quotes", submittedQuotes));
                    }
                    settle();
                    publish();
                    completion.complete(receipt, null);
                });
            });
            return true;
        } catch (RejectedExecutionException ignored) {
            return false;
        }
    }

    static JSONObject attachedRequest(HerReplyDraft.Target target, String connection, String locale,
                                      List<HerReplyDraft.Selection> picks, String text, String id,
                                      List<Attachment> attachments) {
        JSONObject request = picks.isEmpty() ? fields("owner", target.owner(), "device", target.device(),
                "machine", target.machine(), "bot", target.bot(), "conversation", target.conversation(),
                "connection", connection, "session", target.session(), "id", id, "text", text, "locale", locale)
                : HerReplyDraft.request(new HerReplyDraft.Attempt(picks, text, id), connection, locale);
        JSONArray files = new JSONArray();
        for (Attachment attachment : attachments) files.put(attachment.sendJSON());
        put(request, "attachments", files);
        return request;
    }

    static boolean attachedReceipt(HerReplyDraft.Target target, List<HerReplyDraft.Selection> picks,
                                   String text, String id, int count, JSONObject receipt) {
        if (receipt == null || !(receipt.opt("attachmentCount") instanceof Number n) || n.doubleValue() != count
                || !id.equals(receipt.opt("id")) || !target.machine().equals(receipt.opt("machine"))
                || !target.bot().equals(receipt.opt("bot")) || !target.session().equals(receipt.opt("session"))) return false;
        if (Boolean.TRUE.equals(receipt.opt("delivered"))) return !receipt.has("waiting");
        if (receipt.has("delivered")) return false;
        JSONObject row = receipt.optJSONObject("waiting");
        if (!waitingBelongs(row, target.machine(), target.bot(), target.session(), id)
                || !text.equals(row.has("text") ? row.opt("text") : "") || row.has("localPaths")) return false;
        if (picks.isEmpty()) return !row.has("quotes") && !row.has("reply");
        return quotedWaiting(target, new HerReplyDraft.Attempt(picks, text, id), receipt) != null;
    }

    /** Sends a confirmed text choice on this live session without an offline replay. */
    String sendQuestionChoice(String session, String label) {
        Stream stream = chat;
        if (!running || closed || !writableConversation() || stream == null || stream.cancelled || connection.isEmpty()
                || !session.equals(nativeSession()) || !validQuestionChoice(label)) return "";

        String id = "hw_" + UUID.randomUUID();
        JSONObject call = questionCall(machine, connection, session, id, label, locale());
        JSONObject pending = fields("id", id, "text", label, "sending", true,
                "createdAt", Instant.now().toString());
        int owner = accountGeneration;
        outgoing.put(id, pending);
        publish();
        sends.execute(() -> {
            if (owner != accountGeneration) return;
            try {
                if (stream.cancelled) throw new IllegalStateException("Her disconnected before the reply was sent.");
                checkApplicationError(rpc("HerCall", call, 20_000).getJSONObject("response"));
                main.post(() -> {
                    if (closed || !outgoing.containsKey(id)) return;
                    put(pending, "sending", false);
                    put(pending, "delivered", true);
                    settle();
                    publish();
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (closed || !outgoing.containsKey(id)) return;
                    put(pending, "sending", false);
                    put(pending, "sendFailed", true);
                    listener.onHerError("questionReply", message(e));
                    publish();
                });
            }
        });
        return id;
    }

    static boolean validQuestionChoice(String label) {
        return !label.isEmpty() && label.equals(label.trim()) && label.length() <= 1024 && !label.startsWith("/")
                && label.codePoints().noneMatch(Character::isISOControl);
    }

    static JSONObject questionCall(String machine, String connection, String session, String id, String label, String locale) {
        JSONObject prompt = fields("type", "prompt", "id", id,
                "input", new JSONArray().put(fields("type", "text", "text", label)));
        return fields("machineId", machine, "call", fields("connectionId", connection, "locale", locale,
                "request", request("session/op", fields("session_id", session, "op", prompt))));
    }

    ApprovalOffer liveApproval() {
        ApprovalOffer offer = approval;
        return offer == null || offer.stream.cancelled || offer.stream.ended || !writableConversation() ? null : offer;
    }

    boolean answering(ApprovalOffer offer) { return offer != null && offer == responding; }

    boolean respondApproval(ApprovalOffer offer, HerApproval.Decision decision, SettingsResult completion) {
        if (offer == null || decision == HerApproval.Decision.ALLOW_ONCE && !offer.request.canAllow()) return false;
        return submitApproval(offer, decision, completion);
    }

    boolean completeBrowserApproval(ApprovalOffer offer, SettingsResult completion) {
        if (offer == null || offer.request.browserTab() == null) return false;
        return submitApproval(offer, HerApproval.Decision.ALLOW_ONCE, completion);
    }

    private boolean submitApproval(ApprovalOffer offer, HerApproval.Decision decision, SettingsResult completion) {
        if (offer != liveApproval() || responding != null) return false;
        responding = offer;
        int owner = accountGeneration;
        JSONObject call = exactApprovalCall(offer.machine, offer.connection, offer.session, offer.request, decision, locale());
        io.execute(() -> {
            if (owner != accountGeneration || offer != liveApproval()) {
                main.post(() -> approvalFailed(offer, completion, "Her’s permission request changed."));
                return;
            }
            try {
                JSONObject response = rpc("HerCall", call, 20_000).getJSONObject("response");
                checkApplicationError(response);
                // Hold the controls until the live event withdraws this exact request.
                main.post(() -> {
                    if (current(offer.stream)) completion.complete(response, null);
                });
            } catch (Exception e) {
                main.post(() -> approvalFailed(offer, completion, message(e)));
            }
        });
        return true;
    }

    private void approvalFailed(ApprovalOffer offer, SettingsResult completion, String error) {
        if (offer != responding || !current(offer.stream)) return;
        responding = null;
        completion.complete(null, error);
        publish();
    }

    static JSONObject approvalCall(String machine, String connection, String session, HerApproval approval,
                                   HerApproval.Decision decision, String locale) {
        if (decision == HerApproval.Decision.ALLOW_ONCE && !approval.canAllow()) {
            throw new IllegalArgumentException("No current Her approval to answer.");
        }
        return exactApprovalCall(machine, connection, session, approval, decision, locale);
    }

    private static JSONObject exactApprovalCall(String machine, String connection, String session, HerApproval approval,
                                                HerApproval.Decision decision, String locale) {
        if (machine.isEmpty() || connection.isEmpty() || session.isEmpty() || approval.call().isEmpty()) {
            throw new IllegalArgumentException("No current Her approval to answer.");
        }
        boolean nested = !approval.agent().isEmpty();
        JSONObject op = fields("type", nested ? "agent_approval" : "approval", "call_id", approval.call(),
                "decision", fields("type", decision.wire));
        if (nested) put(op, "agent", approval.agent());
        return fields("machineId", machine, "call", fields("connectionId", connection, "locale", locale,
                "request", request("session/op", fields("session_id", session, "op", op))));
    }

    void readEnvironment(String machineId, EnvironmentRead read, SettingsResult completion) {
        environmentRequest(machineId, environmentReadCall(machineId, read, locale()), completion);
    }

    void readBrowserStatus(ModelProviderScope scope, SettingsResult completion) {
        browserStatusRequest(scope, false, completion);
    }

    void installBrowser(ModelProviderScope scope, SettingsResult completion) {
        browserStatusRequest(scope, true, completion);
    }

    private void browserStatusRequest(ModelProviderScope scope, boolean install, SettingsResult completion) {
        if (!current(scope)) {
            completion.complete(null, "unavailable");
            return;
        }
        JSONObject input = fields("owner", scope.owner(), "device", scope.device(), "machine", scope.machine());
        if (install) put(input, "confirmed", true);
        io.execute(() -> {
            if (!current(scope)) return;
            JSONObject reply = null;
            String error = null;
            try {
                reply = rpc(install ? "AndroidInstallHerBrowser" : "AndroidHerBrowserStatus", input,
                        install ? 120_000 : 20_000);
            } catch (NativeCore.RpcException e) {
                error = e.code;
            } catch (Exception ignored) {
                error = "unavailable";
            }
            JSONObject result = reply;
            String code = error;
            main.post(() -> {
                if (current(scope)) completion.complete(result, code);
            });
        });
    }

    void updateBrowser(ModelProviderScope scope, String action, String expected, String value, SettingsResult completion) {
        boolean valid = expected != null && switch (action) {
            case "control" -> "off".equals(value) && List.of("on", "automatic").contains(expected);
            case "default" -> "builtin".equals(value) && "extension".equals(expected);
            case "sitePolicy" -> "ask".equals(value) && List.of("navigate", "act").contains(expected);
            default -> false;
        };
        if (!valid) {
            completion.complete(null, "unavailable");
            return;
        }
        environmentSettingsRequest(scope, "AndroidUpdateHerBrowser", fields("action", action, "expected", expected, "value", value),
                35_000, false, completion);
    }

    void listBrowserSitePermissions(ModelProviderScope scope, SettingsResult completion) {
        environmentSettingsRequest(scope, "AndroidListHerBrowserSitePermissions", null, completion);
    }

    void revokeBrowserSitePermission(ModelProviderScope scope, String origin, String level, String version,
                                     SettingsResult completion) {
        if (!HerBrowserSites.validOrigin(origin) || !HerBrowserSites.validLevel(level) || !HerBrowserSites.validVersion(version)) {
            completion.complete(null, "invalid_argument");
            return;
        }
        environmentSettingsRequest(scope, "AndroidRevokeHerBrowserSitePermission",
                fields("origin", origin, "level", level, "version", version), completion);
    }

    record ModelProviderScope(String owner, String device, String machine, int selection, int account) {}

    ModelProviderScope modelProviderScope(String machineId) {
        ConnectorWorkspace workspace = connectorWorkspace;
        if (!running || closed || !machine.equals(machineId) || machineId.isEmpty()
                || workspace.owner.isEmpty() || workspace.device.isEmpty()) return null;
        return new ModelProviderScope(workspace.owner, workspace.device, machineId, selection, accountGeneration);
    }

    private boolean current(ModelProviderScope scope) {
        ConnectorWorkspace workspace = connectorWorkspace;
        return scope != null && current(scope.selection()) && scope.account() == accountGeneration
                && scope.machine().equals(machine) && scope.owner().equals(workspace.owner)
                && scope.device().equals(workspace.device);
    }

    void readModelProviders(ModelProviderScope scope, SettingsResult completion) {
        environmentSettingsRequest(scope, "AndroidHerModelProviders", null, completion);
    }

    void invalidateModelKeyOperations() { modelKeyGeneration++; }

    void offerModelKey(ModelProviderScope scope, String keyRef, HerModelKeySetup.Action action,
                       SettingsResult completion) {
        if (keyRef == null || !keyRef.matches("[0-9a-f]{64}") || action == null) {
            completion.complete(null, "unavailable");
            return;
        }
        boolean add = action == HerModelKeySetup.Action.ADD;
        int generation = modelKeyGeneration;
        environmentSettingsRequest(scope, add ? "AndroidHerModelKeyOffer" : "AndroidHerModelKeyEditOffer",
                add ? fields("keyRef", keyRef) : fields("keyRef", keyRef, "action", action.wire),
                (reply, error) -> {
                    if (generation == modelKeyGeneration) completion.complete(reply, error);
                });
    }

    static byte[] modelKeyRequest(ModelProviderScope scope, String locale, HerModelKeySetup.Offer offer, byte[] key) {
        if (scope == null || offer == null || offer.keyRef() == null || !offer.keyRef().matches("[0-9a-f]{64}")
                || offer.token() == null || !offer.token().matches("[0-9a-f]{64}") || offer.action() == null) return null;
        boolean remove = offer.action() == HerModelKeySetup.Action.REMOVE;
        if (remove ? key != null : key == null || key.length == 0 || key.length > 4096) return null;
        if (key != null) for (byte value : key) if (value < '!' || value > '~') return null;
        JSONObject metadata = fields("owner", scope.owner(), "device", scope.device(), "machine", scope.machine(),
                "locale", locale, "keyRef", offer.keyRef(), "token", offer.token());
        if (offer.action() != HerModelKeySetup.Action.ADD) put(metadata, "action", offer.action().wire);
        byte[] header = encode(metadata);
        if (remove) return header;
        byte[] body = Arrays.copyOf(header, header.length + 1 + key.length);
        body[header.length] = '\n';
        System.arraycopy(key, 0, body, header.length + 1, key.length);
        return body;
    }

    void writeModelKey(ModelProviderScope scope, HerModelKeySetup.Offer offer, byte[] key, SettingsResult completion) {
        int generation = modelKeyGeneration;
        byte[] input;
        try {
            input = current(scope) ? modelKeyRequest(scope, locale(), offer, key) : null;
        } finally {
            if (key != null) HerConnectorToken.clear(key);
        }
        if (input == null) {
            completion.complete(null, "unavailable");
            return;
        }
        try {
            io.execute(() -> {
                JSONObject receipt = null;
                String error = "unavailable";
                try {
                    if (generation != modelKeyGeneration || !current(scope)) return;
                    String method = offer.action() == HerModelKeySetup.Action.ADD
                            ? "AndroidHerModelKeyAdd" : "AndroidHerModelKeyUpdate";
                    receipt = modelKeyReceipt(offer, object(NativeCore.unary(method, input, 50_000)));
                    if (receipt != null) error = null;
                } catch (NativeCore.RpcException unavailable) {
                    if (List.of("permission_denied", "failed_precondition", "unimplemented").contains(unavailable.code)) {
                        error = unavailable.code;
                    }
                } catch (Exception ignored) {
                    // Do not expose errors that may contain credential input.
                } finally {
                    HerConnectorToken.clear(input);
                }
                JSONObject result = receipt;
                String status = error;
                main.post(() -> {
                    if (generation == modelKeyGeneration && current(scope)) completion.complete(result, status);
                });
            });
        } catch (RejectedExecutionException closed) {
            HerConnectorToken.clear(input);
            completion.complete(null, "unavailable");
        }
    }

    private static JSONObject modelKeyReceipt(HerModelKeySetup.Offer offer, JSONObject reply) {
        if (!offer.keyRef().equals(reply.opt("keyRef"))) return null;
        boolean add = offer.action() == HerModelKeySetup.Action.ADD;
        if (!add && !offer.action().wire.equals(reply.opt("action"))) return null;
        String status = add ? "added" : "updated";
        if (!Boolean.TRUE.equals(reply.opt(status))) return null;
        JSONObject receipt = fields("keyRef", offer.keyRef(), status, true);
        if (!add) put(receipt, "action", offer.action().wire);
        if (offer.action() == HerModelKeySetup.Action.REMOVE) return reply.length() == 3 ? receipt : null;
        if (!Boolean.TRUE.equals(reply.opt("verified")) || !(reply.opt("modelCount") instanceof Integer count) || count < 1) {
            return null;
        }
        put(receipt, "verified", true);
        put(receipt, "modelCount", count);
        return receipt;
    }

    void webSearchSettings(ModelProviderScope scope, HerWebSearch.Operation operation, JSONObject params,
                           SettingsResult completion) {
        environmentSettingsRequest(scope, operation.method, params, operation == HerWebSearch.Operation.TEST
                ? 45_000 : 25_000, false, completion);
    }

    void webSearchKeyOffer(ModelProviderScope scope, String source, String action, SettingsResult completion) {
        if (!validWebSearchKeyChoice(source, action)) {
            completion.complete(null, "unavailable");
            return;
        }
        environmentSettingsRequest(scope, "AndroidHerWebSearchKeyOffer", fields("source", source, "action", action), completion);
    }

    private static boolean validWebSearchKeyChoice(String source, String action) {
        return source != null && source.matches("[a-z][a-z0-9_-]{0,63}")
                && ("add".equals(action) || "replace".equals(action) || "remove".equals(action));
    }

    static byte[] webSearchKeyRequest(ModelProviderScope scope, String locale, HerWebSearch.KeyOffer offer, byte[] key) {
        if (scope == null || offer == null || !validWebSearchKeyChoice(offer.source(), offer.action())
                || offer.token() == null || !offer.token().matches("[0-9a-f]{64}")
                || ("remove".equals(offer.action()) ? key != null : key == null || key.length == 0 || key.length > 4096)) return null;
        if (key != null) for (byte value : key) if (value < '!' || value > '~') return null;
        byte[] head = fields("owner", scope.owner(), "device", scope.device(), "machine", scope.machine(), "locale", locale,
                "source", offer.source(), "action", offer.action(), "token", offer.token()).toString().getBytes(StandardCharsets.UTF_8);
        if (key == null) return head;
        byte[] body = Arrays.copyOf(head, head.length + 1 + key.length);
        body[head.length] = '\n';
        System.arraycopy(key, 0, body, head.length + 1, key.length);
        return body;
    }

    void webSearchKeyUpdate(ModelProviderScope scope, HerWebSearch.KeyOffer offer, byte[] key, SettingsResult completion) {
        byte[] input;
        try {
            input = current(scope) ? webSearchKeyRequest(scope, locale(), offer, key) : null;
        } finally {
            if (key != null) HerConnectorToken.clear(key);
        }
        if (input == null) {
            completion.complete(null, "unavailable");
            return;
        }
        try {
            io.execute(() -> {
                JSONObject result = null;
                try {
                    if (!current(scope)) return;
                    JSONObject reply = object(NativeCore.unary("AndroidUpdateHerWebSearchKey", input, 50_000));
                    if (offer.source().equals(reply.opt("source")) && offer.action().equals(reply.opt("action"))
                            && reply.opt("updated") instanceof Boolean updated) {
                        result = fields("source", offer.source(), "action", offer.action(), "updated", updated);
                    }
                } catch (Exception ignored) {
                    // Credential operations must not expose host errors or request data.
                } finally {
                    HerConnectorToken.clear(input);
                }
                JSONObject receipt = result;
                main.post(() -> {
                    if (current(scope)) completion.complete(receipt, receipt == null ? "unavailable" : null);
                });
            });
        } catch (RejectedExecutionException closed) {
            HerConnectorToken.clear(input);
            completion.complete(null, "unavailable");
        }
    }

    void readSkills(ModelProviderScope scope, String ref, SettingsResult completion) {
        if (!ref.isEmpty() && !ref.matches("[0-9a-f]{64}")) {
            completion.complete(null, "unavailable");
            return;
        }
        environmentSettingsRequest(scope, ref.isEmpty() ? "AndroidHerSkills" : "AndroidReadHerSkill",
                ref.isEmpty() ? null : fields("ref", ref), completion);
    }

    void readSkillFiles(ModelProviderScope scope, String ref, SettingsResult completion) {
        skillRequest(scope, "AndroidHerSkillFiles", ref, null, completion);
    }

    void readSkillFile(ModelProviderScope scope, String ref, String fileRef, SettingsResult completion) {
        if (fileRef == null || !fileRef.matches("[0-9a-f]{64}")) {
            completion.complete(null, "unavailable");
            return;
        }
        skillRequest(scope, "AndroidReadHerSkillFile", ref, fileRef, completion);
    }

    void removeSkill(ModelProviderScope scope, String ref, SettingsResult completion) {
        skillRequest(scope, "AndroidRemoveHerSkill", ref, null, completion);
    }

    void prepareSkillArchive(ModelProviderScope scope, String stage, String extension, SettingsResult completion) {
        if (stage == null || !stage.matches("[0-9a-f]{32}") || !("zip".equals(extension) || "skill".equals(extension))) {
            completion.complete(null, "unavailable");
            return;
        }
        environmentSettingsRequest(scope, "AndroidPrepareHerSkillArchive", fields("stageId", stage, "extension", extension),
                90_000, true, completion);
    }

    void commitSkillArchive(ModelProviderScope scope, String token, String decision, SettingsResult completion) {
        if (token == null || !token.matches("[0-9a-f]{64}") || !("add".equals(decision) || "replace".equals(decision))) {
            completion.complete(null, "unavailable");
            return;
        }
        environmentSettingsRequest(scope, "AndroidCommitHerSkillArchive", fields("token", token, "decision", decision),
                90_000, false, completion);
    }

    private void skillRequest(ModelProviderScope scope, String method, String ref, String fileRef, SettingsResult completion) {
        if (ref == null || !ref.matches("[0-9a-f]{64}")) {
            completion.complete(null, "unavailable");
            return;
        }
        environmentSettingsRequest(scope, method, fileRef == null ? fields("ref", ref) : fields("ref", ref, "fileRef", fileRef), completion);
    }

    void setSkillEnabled(ModelProviderScope scope, String ref, boolean expectedEnabled, boolean enabled,
                         SettingsResult completion) {
        if (ref == null || !ref.matches("[0-9a-f]{64}") || expectedEnabled == enabled) {
            completion.complete(null, "unavailable");
            return;
        }
        environmentSettingsRequest(scope, "AndroidSetHerSkillEnabled",
                fields("ref", ref, "expectedEnabled", expectedEnabled, "enabled", enabled), completion);
    }

    void setModelVisibility(ModelProviderScope scope, String ref, boolean expected, boolean shown,
                            SettingsResult completion) {
        if (ref == null || !ref.matches("[0-9a-f]{64}") || expected == shown) {
            completion.complete(null, "unavailable");
            return;
        }
        environmentSettingsRequest(scope, "AndroidHerSetModelVisibility",
                fields("visibilityRef", ref, "expectedShown", expected, "shown", shown), completion);
    }

    void refreshModelProvider(ModelProviderScope scope, String ref, SettingsResult completion) {
        if (ref == null || !ref.matches("[0-9a-f]{64}")) {
            completion.complete(null, "unavailable");
            return;
        }
        environmentSettingsRequest(scope, "AndroidHerRefreshProvider", fields("refreshRef", ref),
                45_000, true, completion);
    }

    void disconnectChatGpt(ModelProviderScope scope, String ref, SettingsResult completion) {
        if (ref == null || !ref.matches("[0-9a-f]{64}")) {
            completion.complete(null, "unavailable");
            return;
        }
        environmentSettingsRequest(scope, "AndroidHerChatGPTDisconnect", fields("disconnectRef", ref),
                45_000, true, completion);
    }

    private void environmentSettingsRequest(ModelProviderScope scope, String method, JSONObject extra,
                                      SettingsResult completion) {
        environmentSettingsRequest(scope, method, extra, extra == null ? 20_000 : 35_000, false, completion);
    }

    private void environmentSettingsRequest(ModelProviderScope scope, String method, JSONObject extra, int timeout,
                                            boolean finishWhenStale, SettingsResult completion) {
        if (!current(scope)) {
            completion.complete(null, "unavailable");
            return;
        }
        JSONObject body = extra == null ? new JSONObject() : extra;
        put(body, "owner", scope.owner());
        put(body, "device", scope.device());
        put(body, "machine", scope.machine());
        put(body, "locale", locale());
        io.execute(() -> {
            if (!current(scope)) {
                if (finishWhenStale) main.post(() -> completion.complete(null, "scope_changed"));
                return;
            }
            JSONObject reply = null;
            String error = null;
            try {
                reply = rpc(method, body, timeout);
            } catch (NativeCore.RpcException e) {
                error = e.code;
            } catch (Exception ignored) {
                error = "unavailable";
            }
            JSONObject result = reply;
            String failure = error;
            main.post(() -> {
                if (current(scope)) completion.complete(result, failure);
                else if (finishWhenStale) completion.complete(null, "scope_changed");
            });
        });
    }

    void connectorRequest(String machineId, HerConnectors.Call call, SettingsResult completion) {
        environmentRequest(machineId, fields("machineId", machineId, "call",
                fields("locale", locale(), "request", request(call.method, call.params))), completion);
    }

    boolean setConnectorWorkspace(String owner, String device) {
        ConnectorWorkspace next = new ConnectorWorkspace(owner, device);
        ConnectorWorkspace before = connectorWorkspace;
        connectorWorkspace = next;
        if (!before.equals(next)) {
            photoTranscript = null;
            clearKeptMainForDisplay();
            forgetAttachmentBinding();
            publishPermission();
        }
        return !before.equals(next);
    }

    void connectorTokenRequest(String machineId, HerConnectors.Checked checked, byte[] token, SettingsResult completion) {
        ConnectorWorkspace workspace = connectorWorkspace;
        byte[] input;
        try {
            if (!running || closed || !machine.equals(machineId) || workspace.owner.isEmpty() || workspace.device.isEmpty()) {
                completion.complete(null, "This Her environment is no longer open.");
                return;
            }
            input = HerConnectorToken.request(workspace.owner, workspace.device, machineId, checked, token);
        } finally {
            HerConnectorToken.clear(token);
        }
        int version = selection;
        int owner = accountGeneration;
        io.execute(() -> {
            boolean saved = false;
            try {
                if (version != selection || owner != accountGeneration || !workspace.equals(connectorWorkspace)) return;
                saved = object(NativeCore.unary("AndroidConnectorAddWithToken", input, 80_000)).optBoolean("saved");
            } catch (Exception ignored) {
                // Host or upstream errors can contain request data; never show them for a credential operation.
            } finally {
                HerConnectorToken.clear(input);
            }
            boolean success = saved;
            main.post(() -> {
                if (current(version) && workspace.equals(connectorWorkspace)) {
                    completion.complete(success ? fields("saved", true) : null,
                            success ? null : "Could not verify or save the connector.");
                }
            });
        });
    }

    private void environmentRequest(String machineId, JSONObject call, SettingsResult completion) {
        if (!running || closed || !machine.equals(machineId)) {
            completion.complete(null, "This Her environment is no longer open.");
            return;
        }
        int version = selection;
        int owner = accountGeneration;
        io.execute(() -> {
            if (owner != accountGeneration || version != selection) return;
            try {
                JSONObject value = result(rpc("HerCall", call, 20_000).getJSONObject("response"));
                main.post(() -> {
                    if (current(version)) completion.complete(value, null);
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (current(version)) completion.complete(null, message(e));
                });
            }
        });
    }

    NotificationOffer notificationOffer(String machineId, String botId) {
        Stream stream = environment;
        ConnectorWorkspace owner = connectorWorkspace;
        if (!workspaceCurrent(machineId, botId) || stream == null || stream.cancelled || stream.ended
                || stream.connectionId.isEmpty() || owner.owner.isEmpty() || owner.device.isEmpty() || !bot.optBoolean("default")) {
            return null;
        }
        return new NotificationOffer(machineId, botId, bot.optBoolean("muted"), stream.connectionId, stream, owner);
    }

    boolean setNotifications(NotificationOffer offer, SettingsResult completion) {
        if (offer == null || changingNotifications != null || !offer.equals(notificationOffer(offer.machine, offer.bot))) return false;
        changingNotifications = offer;
        JSONObject before = bot;
        JSONObject input = notificationRequest(offer.workspace.owner, offer.workspace.device, offer.machine,
                offer.bot, offer.connection, !offer.muted, locale());
        io.execute(() -> {
            if (offer.stream.version != selection || !offer.workspace.equals(connectorWorkspace)) return;
            JSONObject result = null;
            if (!offer.stream.cancelled && !offer.stream.ended) {
                try {
                    JSONObject reply = rpc("AndroidHerNotifications", input, 15_000);
                    if (HerNotificationSettings.confirmed(reply, offer.bot, !offer.muted)) result = reply;
                } catch (Exception ignored) {
                    // Do not retry a preference change after disconnection or show the raw response.
                }
            }
            JSONObject receipt = result;
            main.post(() -> {
                if (changingNotifications != offer) return;
                changingNotifications = null;
                NotificationOffer current = notificationOffer(offer.machine, offer.bot);
                boolean sameScope = current != null && current.stream == offer.stream
                        && current.connection.equals(offer.connection) && current.workspace.equals(offer.workspace);
                if (sameScope && receipt != null && bot == before) {
                    put(bot, "muted", !offer.muted);
                    publish();
                }
                completion.complete(sameScope ? receipt : null, sameScope && receipt != null ? null : "unavailable");
            });
        });
        return true;
    }

    static JSONObject notificationRequest(String owner, String device, String machine, String bot, String connection,
                                          boolean muted, String locale) {
        return fields("owner", owner, "device", device, "machine", machine, "bot", bot, "connection", connection,
                "muted", muted, "locale", locale);
    }

    void readWorkspace(String machineId, String botId, WorkspaceRead read, String routine, String cursor,
                       SettingsResult completion) {
        if (read == WorkspaceRead.RUN) {
            readRoutineRun(machineId, botId, routine, cursor, completion);
            return;
        }
        if (!workspaceCurrent(machineId, botId)) {
            completion.complete(null, "This Her workspace is no longer open.");
            return;
        }
        JSONObject call = workspaceReadCall(machineId, botId, read, routine, cursor, locale());
        workspaceQuery(machineId, botId, () -> result(rpc("HerCall", call, 20_000).getJSONObject("response")),
                completion);
    }

    private void readRoutineRun(String machineId, String botId, String routine, String run, SettingsResult completion) {
        if (!hasMemoryPageConnection(machineId, botId) || !listedRoutine(routine) || !validRoutineReadId(run)) {
            completion.complete(null, "unavailable");
            return;
        }
        Stream stream = chat;
        ConnectorWorkspace owner = connectorWorkspace;
        String liveConnection = connection, liveSession = nativeSession();
        JSONObject call = routineRunCall(machineId, botId, routine, run, liveConnection, locale());
        io.execute(() -> {
            if (stream.version != selection || !owner.equals(connectorWorkspace)) return;
            JSONObject response = null;
            if (!stream.cancelled && !stream.ended) {
                response = requestRoutineRun(call, run, false);
            }
            JSONObject detail = response;
            main.post(() -> {
                if (!current(stream.version) || !owner.equals(connectorWorkspace) || !workspaceCurrent(machineId, botId)) return;
                boolean unchanged = current(stream) && !stream.cancelled && !stream.ended
                        && connection.equals(liveConnection) && nativeSession().equals(liveSession) && listedRoutine(routine);
                completion.complete(unchanged ? detail : null, unchanged && detail != null ? null : "unavailable");
            });
        });
    }

    HerWorkspacePanel.RoutineSourceRead routineRunSource(QuoteScope selected, HerPage.RoutineAnchor anchor) {
        if (selected == null || anchor == null || anchor.source() == null || !selected.equals(quoteScope())) return null;
        HerReplyDraft.Target target = selected.target();
        HerPage.RoutineSource source = anchor.source();
        if (!target.task().isEmpty() || !target.conversation().isEmpty() || !target.machine().equals(anchor.machine())
                || !target.bot().equals(anchor.bot()) || !target.session().equals(anchor.nativeSession())
                || !validRoutineReadId(source.routine()) || !validRoutineReadId(source.run())
                || !validRoutineReadId(anchor.row()) || !validRoutineReadId(selected.connection())) return null;
        HerWorkspacePanel.RoutineSourceRead bound = new HerWorkspacePanel.RoutineSourceRead() {
            private JSONArray checked;
            private int checkedCount = -1;
            private boolean proven;

            @Override public boolean current() {
                if (!selected.equals(quoteScope()) || snapshot == null || bot == null
                        || !Boolean.TRUE.equals(bot.opt("default"))) return false;
                JSONArray items = transcript(snapshot).optJSONArray("items");
                if (items == null) return false;
                // The reducer appends to the current array or replaces it on rewind/full refresh.
                if (items != checked || items.length() != checkedCount) {
                    checked = items;
                    checkedCount = items.length();
                    proven = source.equals(HerPage.routineSources(items).get(anchor.row()));
                }
                return proven;
            }

            @Override public void read(SettingsResult completion) {
                if (!current()) {
                    completion.complete(null, "unavailable");
                    return;
                }
                JSONObject call = routineRunCall(target.machine(), target.bot(), source.routine(), source.run(),
                        selected.connection(), locale());
                io.execute(() -> {
                    JSONObject detail = currentQuote(selected) ? requestRoutineRun(call, source.run(), true) : null;
                    main.post(() -> {
                        boolean accepted = current() && detail != null;
                        completion.complete(accepted ? detail : null, accepted ? null : "unavailable");
                    });
                });
            }
        };
        return bound.current() ? bound : null;
    }

    HerWorkspacePanel.RoutineSourceRead progressRoutineRunSource(QuoteScope selected, String agent,
                                                                  HerProgressOrigin.Origin source) {
        if (selected == null || source == null || source.kind() != HerProgressOrigin.Kind.ROUTINE
                || !validRoutineReadId(source.routine()) || !validRoutineReadId(source.run())
                || !validRoutineReadId(selected.connection()) || !selected.target().task().isEmpty()
                || !selected.target().conversation().isEmpty()) return null;
        HerReplyDraft.Target target = selected.target();
        HerWorkspacePanel.RoutineSourceRead bound = new HerWorkspacePanel.RoutineSourceRead() {
            @Override public boolean current() {
                return selected.equals(quoteScope()) && bot != null && Boolean.TRUE.equals(bot.opt("default"))
                        && verifiedPhotoTranscript()
                        && source.equals(HerProgressOrigin.derive(snapshot, target.session()).get(agent));
            }

            @Override public void read(SettingsResult completion) {
                if (!current()) {
                    completion.complete(null, "unavailable");
                    return;
                }
                JSONObject call = routineRunCall(target.machine(), target.bot(), source.routine(), source.run(),
                        selected.connection(), locale());
                io.execute(() -> {
                    JSONObject reply = currentQuote(selected) ? requestRoutineRun(call, source.run(), true) : null;
                    main.post(() -> {
                        boolean accepted = reply != null && current();
                        completion.complete(accepted ? reply : null, accepted ? null : "unavailable");
                    });
                });
            }
        };
        return bound.current() ? bound : null;
    }

    private JSONObject requestRoutineRun(JSONObject call, String run, boolean fromSource) {
        try {
            JSONObject wire = rpc("HerCall", call, 20_000).getJSONObject("response");
            if (wire.optString("result").length() <= 8 * 1024 * 1024) {
                JSONObject reply = result(wire);
                return fromSource ? projectRoutineSourceRun(reply, run) : HerRoutineRunDetails.project(reply, run);
            }
        } catch (Exception ignored) {
            // Show a local message that has no unrelated transport or transcript content.
        }
        return null;
    }

    static JSONObject projectRoutineSourceRun(JSONObject reply, String run) throws JSONException {
        JSONObject display = HerRoutineRunDetails.project(reply, run);
        if (reply.opt("routine_name") instanceof String name && name.length() <= 1024) {
            display.put("routineName", HerWorkspacePanel.safeRoutineName(name));
        }
        if (Boolean.TRUE.equals(reply.opt("routine_deleted"))) display.put("routineDeleted", true);
        return display;
    }

    BooleanSupplier routineRunConnection(String machineId, String botId) {
        if (!hasMemoryPageConnection(machineId, botId)) return () -> false;
        Stream stream = chat;
        ConnectorWorkspace workspace = connectorWorkspace;
        String link = connection, session = nativeSession();
        return () -> hasMemoryPageConnection(machineId, botId) && current(stream)
                && workspace.equals(connectorWorkspace) && link.equals(connection) && session.equals(nativeSession());
    }

    private boolean listedRoutine(String routine) {
        if (!validRoutineReadId(routine) || bot == null) return false;
        JSONArray rows = bot.optJSONArray("routines");
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row != null && routine.equals(row.optString("id"))) return true;
        }
        return false;
    }

    private static boolean validRoutineReadId(String id) {
        return id != null && !id.isBlank() && id.length() <= 256 && id.equals(id.trim())
                && id.chars().noneMatch(Character::isISOControl);
    }

    static JSONObject routineRunCall(String machine, String bot, String routine, String run, String connection,
                                     String locale) {
        if (!validRoutineReadId(routine) || !validRoutineReadId(run) || !validRoutineReadId(connection)) {
            throw new IllegalArgumentException("A live Her run is required.");
        }
        JSONObject call = workspaceReadCall(machine, bot, WorkspaceRead.RUN, routine, run, locale);
        put(call.optJSONObject("call"), "connectionId", connection);
        return call;
    }

    void readDeliveries(String machineId, String botId, HerDeliveryFilter filter, long before,
                        SettingsResult completion) {
        if (!workspaceCurrent(machineId, botId)) {
            completion.complete(null, "This Her workspace is no longer open.");
            return;
        }
        workspaceQuery(machineId, botId,
                () -> result(rpc("HerCall", deliveryListCall(machineId, botId, filter, before, locale()),
                        20_000).getJSONObject("response")), completion);
    }

    static JSONObject deliveryListCall(String machine, String bot, HerDeliveryFilter filter, long before,
                                       String locale) throws JSONException {
        if (machine.isEmpty()) throw new IllegalArgumentException("Missing Her workspace.");
        return fields("machineId", machine, "call", fields("locale", locale,
                "request", request(WorkspaceRead.DELIVERIES.method, filter.request(bot, before, WORKSPACE_PAGE))));
    }

    void readKeptDeliveries(String machineId, String botId, SettingsResult completion) {
        if (!workspaceCurrent(machineId, botId)) {
            completion.complete(null, "This Her workspace is no longer open.");
            return;
        }
        workspaceQuery(machineId, botId, () -> {
            JSONObject kept = rpc("GetHerConversation", fields("machineId", machineId), 5_000);
            return botId.equals(embedded(kept, "bot").optString("id")) ? embedded(kept, "deliveries") : null;
        }, completion);
    }

    HerDeliverySeen.Connection deliverySeenConnection(String machineId, String botId) {
        ModelProviderScope scope = modelProviderScope(machineId);
        return new HerDeliverySeen.Connection() {
            @Override public boolean current() { return live() != null; }

            private Stream live() {
                Stream stream = environment;
                return HerService.this.current(scope) && workspaceCurrent(machineId, botId) && stream != null
                        && !stream.cancelled && !stream.ended && !stream.connectionId.isEmpty() ? stream : null;
            }

            @Override public void mark(long ceiling, SettingsResult completion) {
                Stream stream = live();
                if (stream == null || ceiling <= 0) return;
                ConnectorWorkspace workspace = connectorWorkspace;
                JSONObject input = fields("owner", scope.owner(), "device", scope.device(), "machine", machineId,
                        "bot", botId, "seq", ceiling);
                io.execute(() -> {
                    if (stream.cancelled || stream.ended || scope.selection() != selection
                            || scope.account() != accountGeneration || !workspace.equals(connectorWorkspace)) return;
                    JSONObject result = null;
                    try {
                        JSONObject reply = rpc("AndroidMarkHerDeliveriesSeen", input, 20_000);
                        if (HerDeliverySeen.confirmed(reply, botId, ceiling)) result = reply;
                    } catch (Exception ignored) {
                        // Cached unread marks stay at the last confirmed value.
                    }
                    JSONObject receipt = result;
                    main.post(() -> {
                        if (live() == stream) completion.complete(receipt, receipt == null ? "unavailable" : null);
                    });
                });
            }
        };
    }

    record DeliveryScope(int owner, int selection, String machine, String bot, String task, String session) { }

    DeliveryScope deliveryScope(String machineId, String botId) {
        String session = nativeSession();
        return !workspaceCurrent(machineId, botId) || connection.isEmpty() || session.isEmpty() ? null
                : new DeliveryScope(accountGeneration, selection, machineId, botId, task, session);
    }

    String deliveryConnection(DeliveryScope scope) {
        Stream stream = chat;
        return scope != null && stream != null && !stream.cancelled && !stream.ended
                && scope.equals(deliveryScope(scope.machine(), scope.bot())) ? connection : "";
    }

    // A confirmed export can return after stop() while Android's file picker is in front.
    boolean sameDeliveryScope(DeliveryScope scope) {
        return !closed && scope.owner() == accountGeneration && scope.machine().equals(machine)
                && scope.task().equals(task) && scope.session().equals(nativeSession())
                && bot != null && scope.bot().equals(bot.optString("id"));
    }

    void readDelivery(DeliveryScope scope, HerDeliveryPreview.Ref ref, File cache,
                      Consumer<HerDeliveryPreview.Content> completion) {
        if (!scope.bot().equals(ref.bot()) || !sameDeliveryScope(scope)) return;
        io.execute(() -> {
            if (!deliverySelected(scope)) return;
            HerDeliveryPreview.Content content = null;
            Path directory = null;
            try {
                directory = Files.createTempDirectory(cache.toPath(), "her-sent-").toRealPath();
                if (!deliverySelected(scope)) return;
                JSONObject reply = rpc("HerDownload", fields("machineId", scope.machine(), "botId", scope.bot(),
                        "path", ref.snapshot(), "localDir", directory.toString()), 45_000);
                Path expected = directory.resolve(ref.file().name());
                if (!expected.toString().equals(reply.optString("localPath"))
                        || !Files.isRegularFile(expected, LinkOption.NOFOLLOW_LINKS)) throw new IOException("staging");
                if (!deliverySelected(scope)) return;
                try (var source = Files.newInputStream(expected, LinkOption.NOFOLLOW_LINKS)) {
                    byte[] bytes = HerDeliveryPreview.verifiedContent(ref.file(), source);
                    content = new HerDeliveryPreview.Content(bytes, ConversationMedia.preview(ref.file(), bytes));
                }
            } catch (Exception unavailable) {
                // The dialog reports a failure without exposing a machine's filesystem path.
            } finally {
                if (directory != null) removeDeliveryStage(directory);
            }
            HerDeliveryPreview.Content response = content;
            main.post(() -> {
                if (deliverySelected(scope) && sameDeliveryScope(scope)) {
                    completion.accept(response);
                }
            });
        });
    }

    private boolean deliverySelected(DeliveryScope scope) {
        return scope.owner() == accountGeneration && scope.selection() == selection;
    }

    private static void removeDeliveryStage(Path directory) {
        try (var entries = Files.newDirectoryStream(directory)) {
            for (Path entry : entries) Files.deleteIfExists(entry);
        } catch (IOException ignored) {
            // Android can clear the app cache if cleanup is interrupted.
        }
        try { Files.deleteIfExists(directory); } catch (IOException ignored) { }
    }

    void pauseRoutine(String machineId, String botId, String routineId, SettingsResult completion) {
        if (!workspaceCurrent(machineId, botId) || !canPauseRoutine(bot, routineId)) {
            completion.complete(null, "This scheduled task is no longer active.");
            return;
        }
        JSONObject call = pauseRoutineCall(machineId, botId, routineId, locale());
        workspaceQuery(machineId, botId, () -> {
            JSONObject response = rpc("HerCall", call, 20_000).getJSONObject("response");
            checkApplicationError(response);
            return response;
        }, completion);
    }

    static JSONObject pauseRoutineCall(String machine, String bot, String routine, String locale) {
        if (machine.isEmpty() || bot.isEmpty() || routine.isEmpty()) {
            throw new IllegalArgumentException("Missing scheduled task.");
        }
        return fields("machineId", machine, "call", fields("locale", locale, "request",
                request(PAUSE_ROUTINE, fields("bot_id", bot, "routine_id", routine, "enabled", false))));
    }

    static boolean canPauseRoutine(JSONObject bot, String routine) {
        if (routine.isEmpty() || bot == null) return false;
        JSONArray rows = bot.optJSONArray("routines");
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row != null && routine.equals(row.optString("id"))) return "active".equals(row.optString("state"));
        }
        return false;
    }

    RoutineStopRequest prepareRoutineStop(String machineId, String botId, String routineId) {
        RoutineRequest offered = prepareRoutineAction(machineId, botId, routineId, RoutineAction.STOP);
        return offered == null ? null : offered::submit;
    }

    RoutineRequest prepareRoutineAction(String machineId, String botId, String routineId, RoutineAction action) {
        RoutineScope offered = routineScope(machineId, botId, routineId, action);
        if (offered == null || changingRoutine != null) return null;
        return new RoutineRequest() {
            private boolean used;

            @Override public boolean submit(SettingsResult completion) {
                if (used || changingRoutine != null || !offered.equals(routineScope(machineId, botId, routineId, action))) {
                    return false;
                }
                used = true;
                changingRoutine = offered;
                JSONObject input = routineActionRequest(action, offered.workspace.owner, offered.workspace.device,
                        machineId, botId, routineId, offered.connection, locale(), offered.state, offered.started);
                io.execute(() -> {
                    JSONObject receipt = null;
                    if (offered.account == accountGeneration && offered.stream.version == selection
                            && offered.workspace.equals(connectorWorkspace) && !offered.stream.ended
                            && !offered.stream.cancelled) {
                        try {
                            JSONObject value = rpc(action.adapter, input, 20_000);
                            if (routineActionConfirmed(value, routineId, action)) receipt = value;
                        } catch (Exception ignored) {
                            // A timeout may be after the host acted. A confirmed request is sent once.
                        }
                    }
                    JSONObject confirmed = receipt;
                    main.post(() -> {
                        if (changingRoutine != offered) return;
                        changingRoutine = null;
                        boolean attached = offered.account == accountGeneration && current(offered.stream)
                                && !offered.stream.ended && !offered.stream.cancelled
                                && offered.workspace.equals(connectorWorkspace) && workspaceCurrent(machineId, botId)
                                && offered.connection.equals(offered.stream.connectionId);
                        completion.complete(attached ? confirmed : null,
                                attached && confirmed != null ? null : "unavailable");
                    });
                });
                return true;
            }
        };
    }

    private RoutineScope routineScope(String machineId, String botId, String routineId, RoutineAction action) {
        Stream stream = environment;
        ConnectorWorkspace workspace = connectorWorkspace;
        if (!workspaceCurrent(machineId, botId) || !bot.optBoolean("default") || stream == null
                || stream.cancelled || stream.ended || !validRoutineReadId(stream.connectionId)
                || !validRoutineReadId(workspace.owner) || !validRoutineReadId(workspace.device)
                || !validRoutineReadId(machineId) || !validRoutineReadId(botId)) return null;
        JSONObject routine = scheduledRoutine(bot, routineId);
        if (!canPerformRoutineAction(routine, action)) return null;
        String state = action == RoutineAction.STOP ? "" : routine.optString("state");
        return new RoutineScope(machineId, botId, routineId, state, routineStart(routine), stream.connectionId,
                stream, workspace, accountGeneration);
    }

    static JSONObject routineStopRequest(String owner, String device, String machine, String bot, String routine,
                                         String connection, String locale) {
        return fields("owner", owner, "device", device, "machine", machine, "bot", bot,
                "routine", routine, "connection", connection, "locale", locale);
    }

    static boolean routineStopConfirmed(JSONObject reply, String routine) {
        return routineActionConfirmed(reply, routine, RoutineAction.STOP);
    }

    static JSONObject routineActionRequest(RoutineAction action, String owner, String device, String machine,
                                           String bot, String routine, String connection, String locale,
                                           String state, String started) {
        JSONObject request = routineStopRequest(owner, device, machine, bot, routine, connection, locale);
        if (action != RoutineAction.STOP) {
            put(request, "expectedState", state);
            put(request, "lastStarted", started);
        }
        return request;
    }

    static boolean routineActionConfirmed(JSONObject reply, String routine, RoutineAction action) {
        return reply != null && reply.length() == 2 && routine.equals(reply.opt("routine"))
                && Boolean.TRUE.equals(reply.opt(action.acknowledgment));
    }

    static boolean canPerformRoutineAction(JSONObject routine, RoutineAction action) {
        if (routine == null) return false;
        if (action == RoutineAction.STOP) return Boolean.TRUE.equals(routine.opt("running"));
        if (routine.has("running") && !(routine.opt("running") instanceof Boolean)) return false;
        if (!routine.isNull("last_run")) {
            String started = routineStart(routine);
            try {
                if (started.length() > 64) return false;
                Instant.parse(started);
            } catch (java.time.format.DateTimeParseException invalid) {
                return false;
            }
        }
        if (!(routine.opt("state") instanceof String state)) return false;
        return switch (action) {
            case RUN_NOW -> !Boolean.TRUE.equals(routine.opt("running"))
                    && ("active".equals(state) || "paused".equals(state) || "finished".equals(state));
            case RESUME -> "paused".equals(state);
            case STOP -> false;
        };
    }

    static JSONObject scheduledRoutine(JSONObject bot, String id) {
        if (bot == null || !validRoutineReadId(id)) return null;
        JSONArray rows = bot.optJSONArray("routines");
        JSONObject found = null;
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null || !id.equals(row.opt("id"))) continue;
            if (found != null) return null;
            found = row;
        }
        return found;
    }

    static String routineStart(JSONObject routine) {
        JSONObject last = routine.optJSONObject("last_run");
        return last != null && last.opt("started") instanceof String start ? start : "";
    }

    boolean hasMemoryPageConnection(String machineId, String botId) {
        return hasReviewConnection(machineId, botId);
    }

    private boolean hasReviewConnection(String machineId, String botId) {
        Stream stream = chat;
        ConnectorWorkspace workspace = connectorWorkspace;
        return workspaceCurrent(machineId, botId) && stream != null && !stream.cancelled && !stream.ended
                && !connection.isEmpty() && !nativeSession().isEmpty() && !workspace.owner.isEmpty()
                && !workspace.device.isEmpty();
    }

    private boolean readyToClearMain(String machineId, String botId) {
        return isMain() && hasReviewConnection(machineId, botId) && snapshot != null && clearingMain == null
                && snapshot.optJSONObject("active_task") == null && waiting.isEmpty()
                && outgoing.values().stream().noneMatch(row -> row.optBoolean("sending"));
    }

    HerConversationClear.Connection mainClearConnection(String machineId, String botId) {
        QuoteScope expected = quoteScope();
        if (expected == null || !readyToClearMain(machineId, botId)) return null;
        return new HerConversationClear.Connection() {
            @Override public boolean current() {
                return expected.equals(quoteScope()) && readyToClearMain(machineId, botId);
            }

            @Override public void prepare(SettingsResult done) { call(null, done); }

            @Override public void commit(String token, SettingsResult done) {
                if (!HerConversationClear.validToken(token)) done.complete(null, "invalid_argument");
                else call(token, done);
            }

            private void call(String token, SettingsResult done) {
                if (!current()) {
                    done.complete(null, "failed_precondition");
                    return;
                }
                boolean commit = token != null;
                HerReplyDraft.Target target = expected.target;
                JSONObject input = fields("owner", target.owner(), "device", target.device(), "machine", machineId,
                        "bot", botId, "session", target.session(), "connection", expected.connection, "token", token);
                if (commit) {
                    clearingMain = expected;
                    publish();
                }
                try {
                    (commit ? sends : io).execute(() -> {
                        JSONObject reply = null;
                        String failure = "failed_precondition";
                        if (currentQuote(expected) && (!commit || clearingMain == expected)) {
                            try {
                                reply = rpc(commit ? "AndroidCommitHerMainClear" : "AndroidPrepareHerMainClear",
                                        input, 30_000);
                                failure = null;
                            } catch (NativeCore.RpcException error) {
                                failure = error.code;
                            } catch (Exception ignored) {
                                failure = "unavailable";
                            }
                        }
                        JSONObject result = reply;
                        String error = failure;
                        main.post(() -> {
                            if (commit) finishMainClear(expected, result, error, done);
                            else if (current()) done.complete(result, error);
                            else done.complete(null, "failed_precondition");
                        });
                    });
                } catch (RejectedExecutionException ignored) {
                    if (commit) finishMainClear(expected, null, "unavailable", done);
                    else done.complete(null, "unavailable");
                }
            }
        };
    }

    private void finishMainClear(QuoteScope expected, JSONObject reply, String failure, SettingsResult done) {
        if (clearingMain != expected) {
            done.complete(null, "failed_precondition");
            return;
        }
        HerReplyDraft.Target target = expected.target;
        ConnectorWorkspace workspace = connectorWorkspace;
        boolean same = current(expected.selection) && accountGeneration == expected.account && isMain()
                && target.owner().equals(workspace.owner) && target.device().equals(workspace.device)
                && workspaceCurrent(target.machine(), target.bot());
        clearingMain = null;
        if (!same) {
            done.complete(null, "failed_precondition");
            return;
        }
        boolean verified = failure == null && reply != null && reply.length() == 3
                && target.bot().equals(reply.opt("bot")) && target.session().equals(reply.opt("oldSession"))
                && Boolean.TRUE.equals(reply.opt("cleared"));
        if (verified) retiredMain = target.session();
        done.complete(verified ? reply : null, verified ? null : failure == null ? "unavailable" : failure);
        if (target.session().equals(retiredMain)) {
            discardRetiredSnapshot();
            if (chat != null) chat.cancel();
            chat = null;
            connection = "";
            chatFailures = 0;
        }
        startChat();
        refreshKept();
        publish();
    }

    private void discardRetiredSnapshot() {
        snapshot = null;
        photoTranscript = null;
        clearKeptMainForDisplay();
        epoch = "";
        outgoing.clear();
        textRefusals.clear();
        agentHistory.clear();
        agentHistoryPending.clear();
        retainedOther = null;
        waitRevision++;
        forgetAttachmentBinding();
    }

    HerManualLogin.Connection manualLoginConnection(HerReplyDraft.Target source, String card) {
        QuoteScope expected = quoteScope();
        if (source == null || expected == null || !source.equals(expected.target)
                || !HerManualLogin.validCardId(card)) return null;
        return new HerManualLogin.Connection() {
            @Override public boolean current() { return expected.equals(quoteScope()); }

            @Override public void review(SettingsResult done) { call(null, done); }

            @Override public void decline(String digest, SettingsResult done) {
                if (!HerManualLogin.validDigest(digest)) done.complete(null, "invalid_argument");
                else call(digest, done);
            }

            private void call(String digest, SettingsResult done) {
                if (!current()) {
                    done.complete(null, "failed_precondition");
                    return;
                }
                JSONObject input = fields("owner", source.owner(), "device", source.device(), "machine", source.machine(),
                        "bot", source.bot(), "session", source.session(), "connection", expected.connection,
                        "card", card, "digest", digest);
                try {
                    (digest == null ? io : sends).execute(() -> {
                        JSONObject answer = null;
                        if (currentQuote(expected)) {
                            try {
                                answer = rpc(digest == null ? HerManualLogin.ANDROID_REVIEW : HerManualLogin.ANDROID_DECLINE,
                                        input, 20_000);
                            } catch (Exception ignored) {
                                // Never display transport details in a login card.
                            }
                        }
                        JSONObject reply = answer;
                        main.post(() -> {
                            boolean valid = current() && reply != null;
                            done.complete(valid ? reply : null, valid ? null : "unavailable");
                        });
                    });
                } catch (RejectedExecutionException ignored) {
                    done.complete(null, "unavailable");
                }
            }
        };
    }

    HerRoutineRemove.Connection routineRemovalConnection(String machineId, String botId, String routine) {
        if (!hasReviewConnection(machineId, botId) || !validRoutineReadId(routine)) return null;
        Stream stream = chat;
        ConnectorWorkspace workspace = connectorWorkspace;
        String session = nativeSession(), attached = connection, language = locale();
        int account = accountGeneration;
        return new HerRoutineRemove.Connection() {
            @Override public boolean current() {
                return hasReviewConnection(machineId, botId) && HerService.this.current(stream) && workspace.equals(connectorWorkspace)
                        && account == accountGeneration && session.equals(nativeSession()) && attached.equals(connection);
            }

            @Override public void prepare(SettingsResult done) { call(null, done); }

            @Override public void commit(String token, SettingsResult done) {
                if (!HerRoutineRemove.validToken(token)) done.complete(null, "invalid_argument");
                else call(token, done);
            }

            private void call(String token, SettingsResult done) {
                if (!current()) {
                    done.complete(null, "failed_precondition");
                    return;
                }
                JSONObject input = fields("owner", workspace.owner, "device", workspace.device, "machine", machineId,
                        "bot", botId, "session", session, "connection", attached, "routine", routine,
                        "locale", language, "token", token);
                try {
                    (token == null ? io : sends).execute(() -> {
                        JSONObject reply = null;
                        String code = "failed_precondition";
                        if (stream.version == selection && !stream.ended && !stream.cancelled
                                && workspace.equals(connectorWorkspace) && account == accountGeneration) {
                            try {
                                reply = rpc(token == null ? "AndroidPrepareHerRoutineRemove" : "AndroidCommitHerRoutineRemove",
                                        input, 30_000);
                                code = null;
                            } catch (NativeCore.RpcException error) {
                                code = error.code;
                            } catch (Exception ignored) {
                                code = "unavailable";
                            }
                        }
                        JSONObject result = reply;
                        String failure = code;
                        main.post(() -> {
                            if (current()) done.complete(result, failure);
                            else done.complete(null, "failed_precondition");
                        });
                    });
                } catch (RejectedExecutionException ignored) {
                    done.complete(null, "unavailable");
                }
            }
        };
    }

    MemoryClearConnection memoryClearConnection(String machineId, String botId) {
        if (!hasMemoryPageConnection(machineId, botId)) return null;
        Stream stream = chat;
        ConnectorWorkspace workspace = connectorWorkspace;
        String session = nativeSession(), attached = connection;
        int account = accountGeneration;
        BooleanSupplier stillAttached = () -> hasMemoryPageConnection(machineId, botId) && current(stream)
                && workspace.equals(connectorWorkspace) && account == accountGeneration
                && attached.equals(connection) && session.equals(nativeSession());
        return new MemoryClearConnection() {
            @Override public boolean current() { return stillAttached.getAsBoolean(); }

            @Override public void prepare(SettingsResult completion) { call(null, completion); }

            @Override public void commit(String token, SettingsResult completion) {
                if (!HerMemoryClear.validToken(token)) {
                    completion.complete(null, "invalid_argument");
                    return;
                }
                call(token, completion);
            }

            private void call(String token, SettingsResult completion) {
                if (!current()) {
                    completion.complete(null, "failed_precondition");
                    return;
                }
                JSONObject input = fields("owner", workspace.owner, "device", workspace.device, "machine", machineId,
                        "bot", botId, "session", session, "connection", attached, "token", token);
                try {
                    (token == null ? io : sends).execute(() -> {
                        JSONObject reply = null;
                        String code = "failed_precondition";
                        if (stream.version == selection && !stream.ended && !stream.cancelled
                                && workspace.equals(connectorWorkspace) && account == accountGeneration) {
                            try {
                                reply = rpc(token == null ? "AndroidPrepareHerMemoryClear" : "AndroidCommitHerMemoryClear",
                                        input, 30_000);
                                code = null;
                            } catch (NativeCore.RpcException error) {
                                code = error.code;
                            } catch (Exception ignored) {
                                code = "unavailable";
                            }
                        }
                        JSONObject result = reply;
                        String failure = code;
                        main.post(() -> {
                            if (current()) completion.complete(result, failure);
                            else completion.complete(null, "failed_precondition");
                        });
                    });
                } catch (RejectedExecutionException ignored) {
                    completion.complete(null, "unavailable");
                }
            }
        };
    }

    void readMemoryPage(String machineId, String botId, String name, SettingsResult completion) {
        if (!hasMemoryPageConnection(machineId, botId) || !HerMemoryPages.canPreview(name)) {
            completion.complete(null, "unavailable");
            return;
        }
        Stream stream = chat;
        ConnectorWorkspace workspace = connectorWorkspace;
        JSONObject input = fields("owner", workspace.owner, "device", workspace.device, "machine", machineId,
                "bot", botId, "session", nativeSession(), "connection", connection, "name", name);
        io.execute(() -> {
            if (stream.cancelled || stream.ended || stream.version != selection || !workspace.equals(connectorWorkspace)) return;
            JSONObject reply = null;
            String code = null;
            try {
                reply = rpc("AndroidHerMemoryPage", input, 20_000);
            } catch (NativeCore.RpcException e) {
                code = e.code;
            } catch (Exception ignored) {
                code = "unavailable";
            }
            JSONObject result = reply;
            String failure = code;
            main.post(() -> {
                if (current(stream) && !stream.cancelled && !stream.ended && workspace.equals(connectorWorkspace)) {
                    completion.complete(result, failure);
                }
            });
        });
    }

    private interface WorkspaceQuery {
        JSONObject call() throws Exception;
    }

    private boolean workspaceCurrent(String machineId, String botId) {
        return running && !closed && !botId.isEmpty() && machine.equals(machineId)
                && bot != null && botId.equals(bot.optString("id"));
    }

    private void workspaceQuery(String machineId, String botId, WorkspaceQuery query, SettingsResult completion) {
        int version = selection, owner = accountGeneration;
        io.execute(() -> {
            if (owner != accountGeneration || version != selection) return;
            try {
                JSONObject value = query.call();
                main.post(() -> {
                    if (current(version) && workspaceCurrent(machineId, botId)) completion.complete(value, null);
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (current(version) && workspaceCurrent(machineId, botId)) completion.complete(null, message(e));
                });
            }
        });
    }

    static JSONObject workspaceReadCall(String machine, String bot, WorkspaceRead read, String routine, String cursor,
                                        String locale) {
        if (machine.isEmpty() || bot.isEmpty()) throw new IllegalArgumentException("Missing Her workspace.");
        JSONObject params = fields("bot_id", bot);
        switch (read) {
            case ROUTINE, RUNS, RUN -> {
                if (routine.isEmpty()) throw new IllegalArgumentException("Missing scheduled task.");
                put(params, "routine_id", routine);
            }
            case MEMORY, DELIVERIES, DELIVERY_SOURCES -> { }
        }
        switch (read) {
            case RUN -> {
                if (cursor.isEmpty()) throw new IllegalArgumentException("Missing scheduled run.");
                put(params, "run_id", cursor);
            }
            case RUNS -> {
                put(params, "limit", WORKSPACE_PAGE);
                if (!cursor.isEmpty()) put(params, "before", cursor);
            }
            case DELIVERIES -> {
                put(params, "limit", WORKSPACE_PAGE);
                if (!cursor.isEmpty()) {
                    long before = Long.parseLong(cursor);
                    if (before <= 0) throw new IllegalArgumentException("Invalid file cursor.");
                    put(params, "before", before);
                }
            }
            case MEMORY, ROUTINE, DELIVERY_SOURCES -> { }
        }
        return fields("machineId", machine, "call", fields("locale", locale, "request", request(read.method, params)));
    }

    boolean setConversationModel(String machineId, String session, String model, String thinking,
                                 SettingsResult completion) {
        Stream stream = chat;
        if (!running || closed || !writableConversation() || stream == null || stream.cancelled || connection.isEmpty()
                || !machine.equals(machineId) || session.isEmpty() || !session.equals(nativeSession())) return false;
        JSONObject call = modelChangeCall(machine, connection, session, model, thinking, locale());
        int owner = accountGeneration;
        sends.execute(() -> {
            if (owner != accountGeneration) return;
            try {
                if (stream.cancelled) throw new IllegalStateException("Her disconnected before the change was sent.");
                JSONObject response = rpc("HerCall", call, 20_000).getJSONObject("response");
                checkApplicationError(response);
                main.post(() -> {
                    if (current(stream.version)) completion.complete(response, null);
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (current(stream.version)) completion.complete(null, message(e));
                });
            }
        });
        return true;
    }

    static JSONObject environmentReadCall(String machine, EnvironmentRead read, String locale) {
        return fields("machineId", machine, "call", fields("locale", locale, "request",
                request(read.method, new JSONObject())));
    }

    static JSONObject modelChangeCall(String machine, String connection, String session, String model,
                                      String thinking, String locale) {
        return fields("machineId", machine, "call", fields("connectionId", connection, "locale", locale, "request",
                request("session/op", fields("session_id", session, "op",
                        fields("type", "set_model", "model", model, "thinking", thinking)))));
    }

    PermissionOffer permissionOffer(String machineId, String session) {
        PermissionOffer offer = permission;
        return livePermission(offer) && offer.machine.equals(machineId) && offer.session.equals(session)
                ? offer : null;
    }

    private boolean livePermission(PermissionOffer offer) {
        return offer != null && permission == offer && offer.workspace.equals(connectorWorkspace)
                && !offer.stream.cancelled && !offer.stream.ended && writableConversation();
    }

    boolean askEveryTime(PermissionOffer offer, boolean reviewed, SettingsResult completion) {
        if (!livePermission(offer)) return false;
        if (reviewed && offer.bot.isEmpty()) return false;
        JSONObject input = reviewed
                ? fields("owner", offer.workspace.owner, "device", offer.workspace.device, "machine", offer.machine,
                        "bot", offer.bot, "connection", offer.connection, "session", offer.session,
                        "expectedMode", offer.mode, "mode", "manual")
                : permissionRequest(offer.workspace.owner, offer.workspace.device, offer.machine,
                        offer.connection, offer.session, locale());
        io.execute(() -> {
            JSONObject reply = null;
            String failure = "unavailable";
            if (livePermission(offer)) {
                try {
                    reply = rpc(reviewed ? "AndroidHerRestorePermissionMode" : "AndroidHerAskEveryTime",
                            input, 20_000);
                    if (reviewed ? permissionRestored(offer, reply) : reply.optBoolean("saved")) failure = null;
                } catch (Exception ignored) {
                    // Report the failed setting change without transport details.
                }
            }
            JSONObject result = reply;
            String error = failure;
            main.post(() -> completion.complete(result, error));
        });
        return true;
    }

    private static boolean permissionRestored(PermissionOffer offer, JSONObject receipt) {
        return offer.bot.equals(receipt.opt("bot")) && offer.session.equals(receipt.opt("session"))
                && offer.mode.equals(receipt.opt("previousMode")) && "manual".equals(receipt.opt("mode"));
    }

    static JSONObject permissionRequest(String owner, String device, String machine, String connection,
                                        String session, String locale) {
        if (owner.isEmpty() || device.isEmpty() || machine.isEmpty() || connection.isEmpty() || session.isEmpty()) {
            throw new IllegalArgumentException("No live trusted Her conversation.");
        }
        return fields("owner", owner, "device", device, "machine", machine, "connection", connection,
                "session", session, "locale", locale);
    }

    static boolean canRestorePermission(String mode) {
        return "accept-edits".equals(mode) || "auto".equals(mode) || "bypass-permissions".equals(mode);
    }

    private void settle() {
        if (snapshot == null) return;
        JSONArray items = transcript(snapshot).optJSONArray("items");
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item != null) acknowledged(item.optString("message_id"));
        }
        JSONArray queued = snapshot.optJSONArray("queued");
        for (int i = 0; queued != null && i < queued.length(); i++) {
            JSONObject item = queued.optJSONObject(i);
            if (item != null) acknowledged(item.optString("id"));
        }
    }

    private void acknowledged(String id) {
        outgoing.remove(id);
        waiting.remove(id);
        textRefusals.remove(id);
    }

    void loadEarlier() {
        loadEarlier(null, null, null);
    }

    boolean loadEarlier(HerReplyDraft.Target target, String expectedBefore, Consumer<Boolean> completion) {
        if (!running || paging || snapshot == null || connection.isEmpty()) return false;
        String before = transcript(snapshot).optString("before", "");
        if (before.isEmpty()) return false;
        QuoteScope expected = target == null ? null : quoteScope();
        if (target != null && (expected == null || !target.equals(expected.target)
                || !before.equals(expectedBefore) || mainHistoryIndex(before) < 1)) return false;
        paging = true;
        publish();
        int version = selection;
        String session = nativeSession();
        String on = connection;
        Stream attached = chat;
        JSONObject original = snapshot;
        JSONObject call = fields("machineId", machine, "call", fields("connectionId", on, "locale", locale(),
                "request", request("session/history", fields("session_id", session, "before", before, "limit", HISTORY))));
        io.execute(() -> {
            try {
                JSONObject page = result(rpc("HerCall", call, 20_000).getJSONObject("response"));
                main.post(() -> {
                    if (!current(version)) return;
                    paging = false;
                    boolean accepted = snapshot == original && attached != null && current(attached)
                            && !attached.cancelled && !attached.ended && on.equals(connection) && session.equals(nativeSession())
                            && before.equals(transcript(snapshot).optString("before", ""))
                            && (expected == null || expected.equals(quoteScope()) && revealHistoryPage(page, before));
                    if (accepted) prepend(snapshot, page);
                    publish();
                    if (completion != null) completion.accept(accepted);
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (!current(version)) return;
                    paging = false;
                    if (completion == null) listener.onHerError("loadEarlier", message(e));
                    publish();
                    if (completion != null) completion.accept(false);
                });
            }
        });
        return true;
    }

    static boolean revealHistoryPage(JSONObject page, String before) {
        JSONArray items = page.optJSONArray("items");
        long end = mainHistoryIndex(before);
        if (items == null || end < 1 || items.length() != Math.min(end, HISTORY)) return false;
        long start = end - items.length();
        Object next = page.opt("before");
        return start == 0 ? next == null : next instanceof String cursor && mainHistoryIndex(cursor) == start;
    }

    private static long mainHistoryIndex(String cursor) {
        // Her's main transcript uses i<n>; sub-agent cursors must never enter this reader.
        if (!cursor.matches("i[1-9][0-9]{0,18}")) return -1;
        try { return Long.parseLong(cursor.substring(1)); }
        catch (NumberFormatException ignored) { return -1; }
    }

    boolean agentHistoryConnected(String machineId, String botId, String sessionId) {
        Stream stream = chat;
        ConnectorWorkspace owner = connectorWorkspace;
        return workspaceCurrent(machineId, botId) && stream != null && !stream.cancelled && !stream.ended
                && !owner.owner.isEmpty() && !owner.device.isEmpty() && !connection.isEmpty() && !sessionId.isEmpty()
                && sessionId.equals(nativeSession());
    }

    HerReplyDraft.Target workingProgressTarget() {
        if (!running || closed || !writableConversation() || bot == null) return null;
        ConnectorWorkspace workspace = connectorWorkspace;
        HerReplyDraft.Target target = new HerReplyDraft.Target(workspace.owner, workspace.device, machine, task,
                bot.optString("id"), conversation, nativeSession());
        return target.valid() && agentHistoryConnected(target.machine(), target.bot(), target.session()) ? target : null;
    }

    HerWorkspacePanel.AgentStopRequest prepareAgentStop(String machineId, String botId, String sessionId,
                                                       String agent, String taskId) {
        Stream stream = chat;
        String attached = connection;
        ConnectorWorkspace owner = connectorWorkspace;
        BooleanSupplier valid = () -> stream != null && current(stream) && owner.equals(connectorWorkspace)
                && attached.equals(connection) && agentHistoryConnected(machineId, botId, sessionId)
                && !taskId.isEmpty() && taskId.equals(HerAgentRecords.runningTask(snapshot, agent));
        if (!valid.getAsBoolean()) return null;
        JSONObject input = fields("owner", owner.owner, "device", owner.device, "machine", machineId,
                "bot", botId, "session", sessionId, "connection", attached, "agent", agent, "task", taskId);
        return new HerWorkspacePanel.AgentStopRequest(valid, result -> io.execute(() -> {
            boolean accepted = false;
            if (!stream.cancelled && !stream.ended && stream.version == selection && owner.equals(connectorWorkspace)) {
                try {
                    JSONObject reply = rpc("AndroidStopHerSubAgentTask", input, 15_000);
                    accepted = sessionId.equals(reply.opt("session")) && agent.equals(reply.opt("agent"))
                            && taskId.equals(reply.opt("task")) && Boolean.TRUE.equals(reply.opt("stopRequested"));
                } catch (Exception ignored) { }
            }
            boolean acknowledged = accepted;
            main.post(() -> result.accept(acknowledged && valid.getAsBoolean()));
        }));
    }

    void readEarlierAgentSteps(String machineId, String botId, String sessionId, String agentId, String before,
                               SettingsResult completion) {
        JSONObject agent = snapshot == null ? null : findAgent(snapshot.optJSONArray("agents"), agentId);
        String first = HerAgentRecords.before(agent);
        AgentHistoryCursor history = agentHistory.get(agentId);
        boolean issued = before.equals(first) || history != null && history.agent == agent && history.first.equals(first)
                && before.equals(history.next);
        if (agent == null || !agentHistoryConnected(machineId, botId, sessionId) || agentHistoryPending.containsKey(agentId)) {
            completion.complete(null, "unavailable");
            return;
        }
        if (!issued || HerAgentRecords.cursorIndex(agentId, before) <= 0) {
            completion.complete(null, "scope_changed");
            return;
        }
        Stream stream = chat;
        String attached = connection;
        ConnectorWorkspace owner = connectorWorkspace;
        Object request = new Object();
        agentHistoryPending.put(agentId, request);
        JSONObject input = agentHistoryRequest(owner.owner, owner.device, machineId, botId, sessionId, attached, agentId, before);
        io.execute(() -> {
            JSONObject page = null;
            if (!stream.cancelled && !stream.ended && stream.version == selection && owner.equals(connectorWorkspace)) {
                try {
                    page = HerAgentRecords.history(rpc("AndroidHerAgentHistory", input, 15_000), agentId, before);
                } catch (Exception ignored) {
                    // Never deliver raw history or an unvalidated cursor to the panel.
                }
            }
            JSONObject result = page;
            main.post(() -> {
                if (agentHistoryPending.get(agentId) != request) return;
                agentHistoryPending.remove(agentId);
                JSONObject active = snapshot == null ? null : findAgent(snapshot.optJSONArray("agents"), agentId);
                if (!current(stream) || !owner.equals(connectorWorkspace) || !attached.equals(connection)
                        || !agentHistoryConnected(machineId, botId, sessionId) || active != agent
                        || !first.equals(HerAgentRecords.before(active))) {
                    completion.complete(null, "scope_changed");
                    return;
                }
                if (result == null) {
                    completion.complete(null, "unavailable");
                    return;
                }
                agentHistory.put(agentId, new AgentHistoryCursor(agent, first, result.optString("before")));
                completion.complete(result, null);
            });
        });
    }

    static JSONObject agentHistoryRequest(String owner, String device, String machine, String bot, String session,
                                          String connection, String agent, String before) {
        return fields("owner", owner, "device", device, "machine", machine, "bot", bot, "session", session,
                "connection", connection, "agent", agent, "before", before);
    }

    static void prepend(JSONObject snapshot, JSONObject earlier) {
        JSONObject transcript = transcript(snapshot);
        boolean contiguous = revealHistoryPage(earlier, transcript.optString("before"));
        JSONArray items = new JSONArray();
        append(items, earlier.optJSONArray("items"));
        if (!contiguous) {
            // Keep ordinary transcript rendering, but never infer an origin across this seam.
            put(transcript, "origin_history_gap", true);
            items.put(fields("type", "origin_gap"));
        }
        append(items, transcript.optJSONArray("items"));
        put(transcript, "items", items);
        if (earlier.isNull("before")) transcript.remove("before");
        else put(transcript, "before", earlier.opt("before"));
        put(snapshot, "transcript", transcript);
    }

    /** Keeps the transcript and actionable task state in the same shape as a full her snapshot. */
    static void reduce(JSONObject snapshot, JSONObject event) {
        long sequence = event.optLong("seq");
        if (sequence <= snapshot.optLong("last_seq")) return;
        put(snapshot, "last_seq", sequence);
        String type = event.optString("type");
        JSONObject transcript = transcript(snapshot);
        JSONArray items = transcript.optJSONArray("items");
        if (items == null) items = new JSONArray();
        switch (type) {
            case "session_started", "settings_changed" -> {
                JSONObject session = snapshot.optJSONObject("session");
                if (session == null) return;
                for (String key : List.of("model", "thinking", "permission_mode")) {
                    if (event.opt(key) instanceof String value) put(session, key, value);
                }
                return;
            }
            case "message_completed" -> items.put(fields("type", "message", "message_id", event.optString("message_id"),
                    "message", event.optJSONObject("message"), "mail", event.optJSONObject("mail")));
            case "tool_completed" -> items.put(fields("type", "tool_result", "call_id", event.optString("call_id"),
                    "result", event.opt("result")));
            case "task_started" -> {
                put(snapshot, "active_task", fields("task_id", event.optString("task_id")));
                if (snapshot.optJSONObject("session") != null) {
                    items.put(fields("type", "task_start", "task_id", event.opt("task_id"),
                            "trigger", event.has("trigger") ? event.opt("trigger") : "user"));
                }
            }
            case "task_completed", "task_interrupted", "task_failed" -> {
                snapshot.remove("active_task");
                if (!type.equals("task_completed")) snapshot.remove("queued");
                items.put(fields("type", "task_end", "task_id", event.opt("task_id"), "outcome", type.substring("task_".length()),
                        "error", event.opt("error"), "usage", event.opt("usage"), "ts", event.opt("ts")));
            }
            case "card_changed" -> {
                String cardId = event.optString("card_id");
                String state = event.optString("state");
                if (!cardId.isEmpty() && !state.isEmpty()) {
                    JSONObject states = snapshot.optJSONObject("cardStates");
                    if (states == null) states = new JSONObject();
                    put(states, cardId, state);
                    put(snapshot, "cardStates", states);
                    if (snapshot.optJSONObject("session") != null
                            && Set.of("done", "declined", "failed", "expired", "replaced").contains(state)) {
                        items.put(fields("type", "card_resolved", "card_id", cardId));
                    }
                }
            }
            case "queue_changed" -> put(snapshot, "queued", event.optJSONArray("queued"));
            case "agent_started", "agent_status" -> {
                reduceAgent(snapshot, event, type.equals("agent_started"));
                return;
            }
            case "agent_event" -> {
                JSONObject agent = findAgent(snapshot.optJSONArray("agents"), event.optString("agent_id"));
                JSONObject nested = event.optJSONObject("event");
                if (agent == null || nested == null || !HerAgentRecords.apply(agent, nested)) return;
                if (!"running".equals(agent.opt("status"))) return;
                switch (nested.optString("type")) {
                    case "task_started", "task_completed", "task_interrupted", "task_failed", "session_closed",
                            "approval_requested", "approval_resolved" -> {
                        reduce(agent, nested);
                        agent.remove("transcript");
                    }
                    default -> { }
                }
                return;
            }
            case "session_closed" -> {
                snapshot.remove("active_task");
                snapshot.remove("queued");
            }
            case "session_rewound" -> {
                JSONArray previous = items;
                String until = event.optString("message_id");
                items = new JSONArray();
                boolean found = false;
                for (int i = 0; i < previous.length(); i++) {
                    JSONObject item = previous.optJSONObject(i);
                    if (item != null && until.equals(item.optString("message_id"))) {
                        found = true;
                        break;
                    }
                    if (item != null) items.put(item);
                }
                if (!found) {
                    items = new JSONArray();
                    transcript.remove("before");
                    // Losing the anchor is not equivalent to having read all earlier history.
                    items.put(fields("type", "origin_gap"));
                }
                JSONArray retired = event.optJSONArray("removed_agents");
                if (retired != null && retired.length() != 0) {
                    Set<String> removed = new HashSet<>();
                    for (int i = 0; i < retired.length(); i++) {
                        if (retired.opt(i) instanceof String id && HerAgentRecords.validAgent(id)) removed.add(id);
                    }
                    if (!removed.isEmpty()) {
                        JSONArray kept = new JSONArray();
                        JSONArray agents = snapshot.optJSONArray("agents");
                        for (int i = 0; agents != null && i < agents.length(); i++) {
                            JSONObject agent = agents.optJSONObject(i);
                            if (agent != null && !removed.contains(agent.optString("agent_id"))) kept.put(agent);
                        }
                        put(snapshot, "agents", kept);
                    }
                }
            }
            case "approval_requested", "approval_resolved" -> {
                JSONObject task = snapshot.optJSONObject("active_task");
                if (task != null) {
                    JSONArray approvals = task.optJSONArray("approvals"), next = new JSONArray();
                    String call = event.optString("call_id");
                    for (int i = 0; approvals != null && i < approvals.length(); i++) {
                        JSONObject old = approvals.optJSONObject(i);
                        if (old != null && !call.equals(old.optString("call_id"))) next.put(old);
                    }
                    if (type.equals("approval_requested")) next.put(event);
                    put(task, "approvals", next);
                }
            }
            default -> { return; }
        }
        put(transcript, "items", items);
        put(snapshot, "transcript", transcript);
    }

    private static void reduceAgent(JSONObject snapshot, JSONObject event, boolean started) {
        String id = event.optString("agent_id");
        if (!HerAgentRecords.validAgent(id) || id.equals(nativeSession(snapshot))) return;
        JSONArray agents = snapshot.optJSONArray("agents");
        if (started) {
            JSONArray next = new JSONArray();
            for (int i = 0; agents != null && i < agents.length(); i++) {
                JSONObject row = agents.optJSONObject(i);
                if (row != null && !id.equals(row.optString("agent_id"))) next.put(row);
            }
            JSONObject agent = fields("agent_id", id, "status", "running", "name", event.optString("name"),
                    "description", event.optString("description"));
            if (event.opt("call_id") instanceof String call && HerProgressOrigin.validId(call)) put(agent, "call_id", call);
            HerAgentRecords.noteStatus(agent, event);
            next.put(agent);
            put(snapshot, "agents", next);
            return;
        }
        JSONObject agent = findAgent(agents, id);
        if (agent == null) return; // Only a snapshot or agent_started proves an agent belongs to this chat.
        HerAgentRecords.noteStatus(agent, event);
        put(agent, "status", event.optString("status"));
        if (!"running".equals(agent.opt("status"))) {
            put(agent, "summary", event.opt("summary"));
            agent.remove("active_task");
            put(agent, "error", event.opt("error"));
            put(agent, "elapsed_ms", event.opt("elapsed_ms"));
        }
    }

    private static JSONObject findAgent(JSONArray agents, String id) {
        if (!HerAgentRecords.validAgent(id)) return null;
        JSONObject found = null;
        for (int i = 0; agents != null && i < agents.length(); i++) {
            JSONObject row = agents.optJSONObject(i);
            if (row != null && id.equals(row.optString("agent_id"))) {
                if (found != null) return null;
                found = row;
            }
        }
        return found;
    }

    private static void append(JSONArray to, JSONArray from) {
        for (int i = 0; from != null && i < from.length(); i++) to.put(from.opt(i));
    }

    private static JSONObject transcript(JSONObject snapshot) {
        JSONObject transcript = snapshot.optJSONObject("transcript");
        return transcript == null ? new JSONObject() : transcript;
    }

    private String nativeSession() {
        return nativeSession(snapshot);
    }

    private static String nativeSession(JSONObject snapshot) {
        JSONObject meta = snapshot == null ? null : snapshot.optJSONObject("session");
        return meta == null ? "" : meta.optString("session_id");
    }

    private HerReplyDraft.Target nativePhotoTarget() {
        if (bot == null) return null;
        ConnectorWorkspace workspace = connectorWorkspace;
        HerReplyDraft.Target target = new HerReplyDraft.Target(workspace.owner, workspace.device, machine, task,
                bot.optString("id"), conversation, nativeSession());
        return target.valid() ? target : null;
    }

    private boolean verifiedPhotoTranscript() {
        return photoTranscript != null && snapshot == photoTranscript.snapshot()
                && photoTranscript.target().equals(nativePhotoTarget());
    }

    boolean authenticatedOwnPhotos(HerReplyDraft.Target target, JSONObject displayed) {
        return running && !closed && listed && target != null && displayed != null && verifiedPhotoTranscript()
                && target.equals(photoTranscript.target())
                && displayed.optJSONObject("transcript") == snapshot.optJSONObject("transcript")
                && displayed.optJSONArray("queued") == snapshot.optJSONArray("queued");
    }

    interface KeptMainReader { JSONObject read(JSONObject request) throws Exception; }
    record KeptMainDisplay(Map<String, JSONArray> photos) {
        JSONArray content(String messageId) { return photos.get(messageId); }
    }

    void setKeptMainReader(KeptMainReader reader) { keptMainReader = reader; }

    void clearKeptMainForDisplay() {
        keptMainQuery = null;
        keptMainDisplay = null;
        keptMainChanged = null;
    }

    KeptMainDisplay keptMainForDisplay(HerReplyDraft.Target target, JSONObject displayed, Runnable changed) {
        if (closed || target == null || !target.valid() || !target.task().isEmpty() || !target.conversation().isEmpty()
                || !target.owner().equals(connectorWorkspace.owner()) || !target.device().equals(connectorWorkspace.device())
                || running && !target.machine().equals(machine)
                || !connection.isEmpty() || !target.session().equals(nativeSession(displayed))) {
            clearKeptMainForDisplay();
            return null;
        }
        JSONObject transcript = displayed.optJSONObject("transcript");
        long revision = keptRevision(displayed);
        if (transcript == null || revision < 0) {
            clearKeptMainForDisplay();
            return null;
        }
        KeptMainQuery query = new KeptMainQuery(target, revision, transcript);
        if (query.equals(keptMainQuery)) return keptMainDisplay;
        keptMainQuery = query;
        keptMainDisplay = null;
        keptMainChanged = changed;
        startKeptMainRead();
        return null;
    }

    private void startKeptMainRead() {
        KeptMainQuery query = keptMainQuery;
        if (closed || keptMainReading || query == null) return;
        keptMainReading = true;
        HerReplyDraft.Target target = query.target();
        KeptMainReader reader = keptMainReader;
        io.execute(() -> {
            KeptMainDisplay read = null;
            try {
                JSONObject reply = reader.read(fields("owner", target.owner(), "device", target.device(),
                        "machine", target.machine(), "bot", target.bot(), "session", target.session()));
                read = acceptKeptMainDisplay(query, reply);
            } catch (Exception ignored) {
                // The ordinary cached history remains visible.
            }
            KeptMainDisplay result = read;
            main.post(() -> {
                keptMainReading = false;
                if (closed) return;
                if (keptMainQuery != query) {
                    startKeptMainRead();
                    return;
                }
                if (!connection.isEmpty() || result == null) return;
                keptMainDisplay = result;
                keptMainChanged.run();
            });
        });
    }

    private static KeptMainDisplay acceptKeptMainDisplay(KeptMainQuery query, JSONObject reply) {
        HerReplyDraft.Target target = query.target();
        if (reply == null || !target.owner().equals(reply.opt("owner")) || !target.device().equals(reply.opt("device"))
                || !target.machine().equals(reply.opt("machine")) || !target.bot().equals(reply.opt("bot"))
                || !target.session().equals(reply.opt("session"))) return null;
        JSONObject saved = reply.optJSONObject("snapshot");
        if (!target.session().equals(nativeSession(saved)) || keptRevision(saved) != query.revision()) return null;
        JSONArray items = transcript(saved).optJSONArray("items");
        if (items == null) return null;
        Map<String, JSONArray> pictures = new HashMap<>();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null || !"message".equals(item.opt("type"))
                    || !(item.opt("message_id") instanceof String id) || !id.matches("[A-Za-z0-9_-]{1,64}")) continue;
            if (!seen.add(id)) {
                pictures.remove(id);
                continue;
            }
            JSONObject message = item.optJSONObject("message");
            if (!item.isNull("mail") || message == null || !"user".equals(message.opt("role"))) continue;
            JSONArray content = message.optJSONArray("content");
            for (int j = 0; content != null && j < content.length(); j++) {
                JSONObject block = content.optJSONObject(j);
                if (block != null && "image".equals(block.opt("type"))) {
                    pictures.put(id, content);
                    break;
                }
            }
        }
        return new KeptMainDisplay(Map.copyOf(pictures));
    }

    private static long keptRevision(JSONObject snapshot) {
        Object revision = snapshot == null ? null : snapshot.opt("last_seq");
        return revision instanceof Integer value ? value.longValue() : revision instanceof Long value ? value : -1;
    }

    private void publish() {
        updateAttachmentScope();
        publishPermission();
        String session = nativeSession();
        HerApproval request = running && chat != null && !chat.cancelled && !chat.ended
                && !connection.isEmpty() && !session.isEmpty() ? HerApproval.pending(snapshot) : null;
        ApprovalOffer next = request == null ? null : new ApprovalOffer(machine, session, connection, chat, request);
        ApprovalOffer previous = approval;
        if (previous != null && previous.equals(next)) next = previous;
        approval = next;
        if (responding != next) responding = null;
        Map<String, JSONObject> messages = new LinkedHashMap<>();
        for (Map.Entry<String, JSONObject> row : waiting.entrySet()) {
            if (matchesSelection(row.getValue())) messages.put(row.getKey(), row.getValue());
        }
        for (Map.Entry<String, JSONObject> row : outgoing.entrySet()) messages.putIfAbsent(row.getKey(), row.getValue());
        listener.onHerState(fields("machineId", machine, "sessionId", task, "conversation", conversation,
                "bot", bot, "snapshot", HerAgentRecords.displaySnapshot(snapshot, verifiedPhotoTranscript()), "waiting", new JSONArray(messages.values()),
                "taskRecord", taskRecord, "changingConversation", changingConversation || clearingMain != null || familyArchiveRefresh != null,
                "online", !connection.isEmpty(), "paging", paging, "error", error,
                "environmentOnline", environment != null && !environment.cancelled && !environment.ended
                        && !environment.connectionId.isEmpty(),
                "connectorRevision", connectorRevision,
                "loading", running && snapshot == null && error.isEmpty(),
                "hasEarlier", snapshot != null && !transcript(snapshot).optString("before", "").isEmpty()));
    }

    private void publishPermission() {
        String session = nativeSession();
        JSONObject meta = snapshot == null ? null : snapshot.optJSONObject("session");
        String mode = meta == null ? "" : meta.optString("permission_mode");
        String assistant = bot == null ? "" : bot.optString("id");
        ConnectorWorkspace workspace = connectorWorkspace;
        PermissionOffer next = running && chat != null && !chat.cancelled && !chat.ended
                && !connection.isEmpty() && !session.isEmpty() && !workspace.owner.isEmpty()
                && !workspace.device.isEmpty() && canRestorePermission(mode)
                ? new PermissionOffer(machine, assistant, session, connection, mode, chat, workspace) : null;
        PermissionOffer current = permission;
        if (current == null || !current.equals(next)) permission = next;
    }

    private static String message(Throwable e) {
        return e.getMessage() == null || e.getMessage().isEmpty() ? "Her could not complete the request." : e.getMessage();
    }

    private static JSONObject result(JSONObject response) throws Exception {
        checkApplicationError(response);
        return embedded(response, "result");
    }

    private static void checkApplicationError(JSONObject response) {
        JSONObject error = response.optJSONObject("error");
        if (error != null) throw new IllegalStateException(error.optString("message", "Her declined the request."));
    }

    private static JSONObject request(String method, JSONObject params) {
        return fields("method", method, "params", Base64.getEncoder().encodeToString(encode(params)));
    }

    private static JSONObject embedded(JSONObject value, String key) throws JSONException {
        String raw = value.optString(key);
        return raw.isEmpty() ? new JSONObject() : object(Base64.getDecoder().decode(raw));
    }

    private static JSONObject rpc(String procedure, JSONObject request, int timeout) throws Exception {
        return object(NativeCore.unary(procedure, encode(request), timeout));
    }

    private static JSONObject object(byte[] data) throws JSONException {
        return data == null || data.length == 0 ? new JSONObject()
                : new JSONObject(new String(data, StandardCharsets.UTF_8));
    }

    private static byte[] encode(JSONObject request) {
        return request.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String locale() {
        return Locale.getDefault().toLanguageTag();
    }

    private static int delay(int failures) {
        return Math.min(15_000, 500 << Math.min(failures, 5));
    }

    private static boolean contains(JSONArray values, String target) {
        for (int i = 0; values != null && i < values.length(); i++) {
            if (target.equals(values.optString(i))) return true;
        }
        return false;
    }

    static JSONObject fields(Object... pairs) {
        JSONObject json = new JSONObject();
        for (int i = 0; i < pairs.length; i += 2) put(json, (String) pairs[i], pairs[i + 1]);
        return json;
    }

    private static void put(JSONObject json, String key, Object value) {
        try {
            json.put(key, value);
        } catch (JSONException e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static final class Stream {
        final boolean bots;
        final int version;
        volatile long handle;
        String connectionId = "";
        volatile boolean cancelled, ended;

        Stream(boolean bots, int version) {
            this.bots = bots;
            this.version = version;
        }

        void cancel() {
            cancelled = true;
            if (handle != 0) NativeCore.closeStream(handle);
        }
    }

    private record Creation(String machine, String text, String id) {}
}
