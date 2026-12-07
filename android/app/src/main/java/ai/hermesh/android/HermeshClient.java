package ai.hermesh.android;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/** Drives the shared owner core; all state updates and callbacks run on the main thread. */
final class HermeshClient implements AutoCloseable {
    private static final String LOCAL = "/hermesh.local.v1.LocalService/";
    private static final String SESSION = "/hermesh.session.v1.SessionService/";
    private static final int PAGE = 80;
    private static final ExecutorService LIFECYCLE = Executors.newSingleThreadExecutor();
    private final ExecutorService streams = Executors.newCachedThreadPool();
    private final ExecutorService actions = Executors.newFixedThreadPool(3);
    private final Set<SessionAttachments.Batch> queuedAttachmentSends = ConcurrentHashMap.newKeySet();
    private final Set<PlanRevisionTarget> pendingPlanRevisions = ConcurrentHashMap.newKeySet();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Listener listener;
    private final Channel worldChannel = new Channel();
    private final Channel sessionChannel = new Channel();
    private volatile boolean foreground;
    private volatile boolean ready;
    private volatile boolean changingProfile;
    private volatile int profileVersion;
    private boolean closed;
    private boolean publishingConversation;
    private boolean loadingSessions;
    private boolean pagedSessions;
    private boolean loadingMessages;
    private int lifecycle;
    private int worldVersion;
    private volatile int sessionVersion;
    private volatile int joinVersion;
    private volatile String joinCode;
    private volatile boolean joining;
    private boolean submittingJoin;
    private FreshJoin freshJoin;
    private volatile JSONObject status = new JSONObject();
    private String workVersion = "";
    private String herKeptVersion = "";
    private final Rows sessions = new Rows("sessionId");
    private final Rows machines = new Rows("machineId");
    private final Rows projects = new Rows("machineId", "projectId");
    private final Rows devices = new Rows("keyId");
    private final Rows pairings = new Rows("code");
    private final Rows clients = new Rows("grantId");
    private JSONObject nextSessionPage;
    private Conversation conversation;
    private CodingQuestionAttempt codingQuestionAttempt;
    private CodingPlanAttempt codingPlanAttempt;

    interface Listener {
        default void onCoreStarted() {}
        void onWorld(JSONObject world);
        void onConversation(JSONObject conversation);
        default void onSessionReplacement(String provisionalId, JSONObject session) {}
        void onPairing(JSONObject pairing);
        void onError(String operation, String message);
        default void onOperationComplete(String operation, JSONObject result) {}
    }

    HermeshClient(Listener listener) {
        this.listener = listener;
    }

    void start(File dataDir) {
        if (foreground || closed) return;
        foreground = true;
        int expected = ++lifecycle;
        LIFECYCLE.execute(() -> {
            try {
                NativeCore.start(dataDir.getAbsolutePath());
                NativeCore.resume();
                main.post(() -> {
                    if (lifecycle != expected || !foreground) return;
                    ready = true;
                    listener.onCoreStarted();
                    if (!changingProfile) watchWorld();
                    if (conversation != null) watchConversation(conversation);
                });
            } catch (Exception | LinkageError e) {
                main.post(() -> {
                    if (lifecycle == expected && foreground) error("start", e);
                });
            }
        });
    }

    void stop() {
        if (!foreground) return;
        foreground = false;
        ready = false;
        ++lifecycle;
        worldChannel.cancel();
        sessionChannel.cancel();
        if (conversation != null && conversation.liveProgress) {
            conversation.liveProgress = false;
            queueConversation();
        }
        LIFECYCLE.execute(() -> {
            try {
                NativeCore.pause();
            } catch (LinkageError ignored) {
                // Start already reported the missing library.
            }
        });
    }

    @Override
    public void close() {
        stop();
        closed = true;
        ++joinVersion;
        joining = false;
        streams.shutdownNow();
        actions.shutdownNow();
        for (SessionAttachments.Batch batch : queuedAttachmentSends) {
            if (queuedAttachmentSends.remove(batch)) batch.close();
        }
    }

    void networkChanged(boolean cellularOnly) {
        if (!foreground || closed) return;
        LIFECYCLE.execute(() -> {
            try {
                NativeCore.setCellularOnly(cellularOnly);
                NativeCore.networkChanged();
            } catch (LinkageError ignored) {
                // Start already reported the missing library.
            }
        });
    }

    private void watchWorld() {
        int version = worldChannel.cancel();
        streams.execute(() -> {
            long delay = 500;
            boolean reported = false;
            while (foreground && worldChannel.current(version)) {
                long handle = 0;
                try {
                    handle = worldChannel.open(version, LOCAL + "Watch", new JSONObject());
                    while (handle != 0 && foreground && worldChannel.current(version)) {
                        JSONObject frame = next(handle);
                        if (frame == null) break;
                        main.post(() -> {
                            if (worldChannel.current(version)) applyWorld(frame);
                        });
                        delay = 500;
                        reported = false;
                    }
                } catch (Exception e) {
                    if (!reported && foreground && worldChannel.current(version)) {
                        main.post(() -> {
                            if (worldChannel.current(version)) error("sync", e);
                        });
                        reported = true;
                    }
                } finally {
                    worldChannel.release(version, handle);
                }
                if (foreground && worldChannel.current(version)) SystemClock.sleep(delay);
                delay = Math.min(8000, delay * 2);
            }
        });
    }

    private void applyWorld(JSONObject frame) {
        JSONObject latest = frame.optJSONObject("status");
        boolean sessionDeleted = false;
        if (frame.optBoolean("reset")) {
            ++worldVersion;
            loadingSessions = false;
            String previousOwner = status.optString("ownerId");
            String owner = latest == null ? "" : latest.optString("ownerId");
            if (!previousOwner.equals(owner) || owner.isEmpty() || latest.optBoolean("signedOut")) {
                closeSession();
                sessions.clear();
                pagedSessions = false;
                workVersion = "";
                herKeptVersion = "";
            }
            if (!pagedSessions) nextSessionPage = frame.optJSONObject("next");
            machines.clear();
            devices.clear();
            projects.clear();
            pairings.clear();
            clients.clear();
        }
        if (latest != null) status = latest;
        if (frame.has("workVersion")) workVersion = frame.optString("workVersion");
        if (frame.has("herKeptVersion")) herKeptVersion = frame.optString("herKeptVersion");
        sessions.merge(frame.optJSONArray("sessions"));
        sessions.removeStrings(frame.optJSONArray("deletedSessionIds"));
        machines.merge(frame.optJSONArray("machines"));
        machines.removeStrings(frame.optJSONArray("removedMachineIds"));
        devices.merge(frame.optJSONArray("devices"));
        devices.removeStrings(frame.optJSONArray("removedDeviceKeyIds"));
        projects.merge(frame.optJSONArray("projects"));
        projects.removeRows(frame.optJSONArray("removedProjects"));
        pairings.merge(frame.optJSONArray("pairings"));
        pairings.removeStrings(frame.optJSONArray("removedPairingCodes"));
        clients.merge(frame.optJSONArray("clients"));
        clients.removeStrings(frame.optJSONArray("removedGrantIds"));
        if (conversation != null && !sessions.values.containsKey(conversation.id)) {
            JSONArray deleted = frame.optJSONArray("deletedSessionIds");
            if (deleted != null) {
                for (int i = 0; i < deleted.length(); i++) {
                    if (conversation.id.equals(deleted.optString(i))) {
                        if (conversation.summary.optBoolean("offlineQueued")) {
                            resolveRetiredSession(conversation);
                        } else {
                            closeSession();
                            sessionDeleted = true;
                        }
                        break;
                    }
                }
            }
        }
        publishWorld();
        if (sessionDeleted) listener.onError("sessionDeleted", "This session was deleted.");
    }

    private void publishWorld() {
        listener.onWorld(fields("status", status, "sessions", sessions.array(),
                "machines", machines.array(), "projects", projects.array(),
                "devices", devices.array(), "pairings", pairings.array(), "clients", clients.array(),
                "worldGeneration", worldVersion,
                "workVersion", workVersion,
                "herKeptVersion", herKeptVersion,
                "hasEarlierSessions", nextSessionPage != null));
    }

    void loadEarlierSessions() {
        if (!usable("loadEarlierSessions") || loadingSessions || nextSessionPage == null) return;
        int version = worldVersion;
        loadingSessions = true;
        JSONObject request = fields("limit", 50, "before", nextSessionPage,
                "view", "SESSION_VIEW_BASIC");
        actions.execute(() -> {
            JSONObject result = null;
            Exception failure = null;
            try {
                result = rpc(LOCAL + "ListSessions", request, 15000);
            } catch (Exception e) {
                failure = e;
            }
            JSONObject response = result;
            Exception failed = failure;
            main.post(() -> {
                if (closed || version != worldVersion) return;
                loadingSessions = false;
                if (failed != null) {
                    error("loadEarlierSessions", failed);
                    return;
                }
                sessions.addMissing(response.optJSONArray("sessions"));
                nextSessionPage = response.optJSONObject("next");
                pagedSessions = true;
                publishWorld();
            });
        });
    }

    void openSession(String sessionId, String machineId) {
        if (sessionId.isEmpty() || !usable("openSession")) return;
        if (conversation != null && sessionId.equals(conversation.id) && machineId.equals(conversation.machine)) return;
        closeSession();
        conversation = new Conversation(sessionId, machineId, ++sessionVersion);
        JSONObject summary = sessions.values.get(sessionId);
        if (summary != null && machineId.equals(summary.optString("machineId"))) conversation.summary = summary;
        watchConversation(conversation);
    }

    void closeSession() {
        ++sessionVersion;
        sessionChannel.cancel();
        loadingMessages = false;
        conversation = null;
    }

    private void watchConversation(Conversation selected) {
        int channelVersion = sessionChannel.cancel();
        streams.execute(() -> {
            long delay = 500;
            boolean firstAttempt = true;
            boolean reported = false;
            while (foreground && sessionChannel.current(channelVersion)) {
                long handle = 0;
                try {
                    if (firstAttempt) {
                        try {
                            if (getProjection(selected, channelVersion, true) == null) break;
                        } catch (Exception ignored) {
                            // A session can be opened before any of its messages are cached.
                        }
                        firstAttempt = false;
                    }
                    if (!sessionChannel.current(channelVersion)) break;
                    JSONObject projection = getProjection(selected, channelVersion, false);
                    if (projection == null) break;
                    JSONObject summary = projection.optJSONObject("session");
                    JSONObject progress = summary == null ? null : summary.optJSONObject("progress");
                    long after = progress == null ? 0 : progress.optLong("lastEventSeq");
                    handle = sessionChannel.open(channelVersion, SESSION + "SubscribeSession",
                            fields("sessionId", selected.id, "machineId", selected.machine,
                                    "afterSeq", Long.toUnsignedString(after)));
                    while (handle != 0 && foreground && sessionChannel.current(channelVersion)) {
                        JSONObject frame = next(handle);
                        if (frame == null) break;
                        main.post(() -> {
                            if (sessionChannel.current(channelVersion) && conversation == selected) {
                                selected.apply(frame);
                                selected.liveProgress = true;
                                queueConversation();
                            }
                        });
                        delay = 500;
                        reported = false;
                    }
                } catch (Exception e) {
                    if (!reported && foreground && sessionChannel.current(channelVersion)) {
                        main.post(() -> {
                            if (sessionChannel.current(channelVersion) && conversation == selected) {
                                error("openSession", e);
                            }
                        });
                        reported = true;
                    }
                } finally {
                    sessionChannel.release(channelVersion, handle);
                    main.post(() -> {
                        if (sessionChannel.current(channelVersion) && conversation == selected && selected.liveProgress) {
                            selected.liveProgress = false;
                            queueConversation();
                        }
                    });
                }
                if (foreground && sessionChannel.current(channelVersion)) SystemClock.sleep(delay);
                delay = Math.min(8000, delay * 2);
            }
        });
    }

    private JSONObject getProjection(Conversation selected, int version, boolean cached)
            throws Exception {
        JSONObject data = rpc(SESSION + "GetSession", fields("sessionId", selected.id,
                "machineId", selected.machine, "cachedOnly", cached, "compact", true,
                "itemLimit", PAGE), 15000);
        JSONObject projection = data.optJSONObject("projection");
        if (projection == null) throw new IllegalStateException("This session is unavailable.");
        JSONObject summary = projection.optJSONObject("session");
        if (summary != null && !selected.id.equals(summary.optString("sessionId"))) {
            if (!cached || !replacement(selected.id, selected.machine, summary)) {
                throw new IllegalStateException("The session did not match the requested session.");
            }
            main.post(() -> {
                if (sessionChannel.current(version)) showReplacement(selected, summary);
            });
            return null;
        }
        main.post(() -> {
            if (sessionChannel.current(version) && conversation == selected) {
                selected.resetTail(projection, hasEarlier(data, projection));
                selected.liveProgress = !cached && !data.optBoolean("fromCache");
                queueConversation();
            }
        });
        return projection;
    }

    private void resolveRetiredSession(Conversation selected) {
        if (selected.resolvingReplacement || selected.replacementShown) return;
        selected.resolvingReplacement = true;
        actions.execute(() -> {
            JSONObject replacement = null;
            try {
                JSONObject reply = rpc(SESSION + "GetSession", fields("sessionId", selected.id,
                        "machineId", selected.machine, "cachedOnly", true, "compact", true, "itemLimit", 1), 10_000);
                JSONObject projection = reply.optJSONObject("projection");
                if (projection != null) replacement = projection.optJSONObject("session");
            } catch (Exception ignored) {
                // A deliberately deleted queued session has no replacement.
            }
            JSONObject resolved = replacement;
            main.post(() -> {
                if (closed || conversation != selected || selected.replacementShown) return;
                if (replacement(selected.id, selected.machine, resolved)) showReplacement(selected, resolved);
                else {
                    closeSession();
                    listener.onError("sessionDeleted", "This session was deleted.");
                }
            });
        });
    }

    private void showReplacement(Conversation selected, JSONObject session) {
        if (closed || conversation != selected || selected.replacementShown) return;
        selected.replacementShown = true;
        sessions.values.remove(selected.id);
        sessions.upsert(session);
        publishWorld();
        listener.onSessionReplacement(selected.id, session);
    }

    static boolean replacement(String oldId, String machine, JSONObject session) {
        return session != null && !machine.isEmpty() && machine.equals(session.optString("machineId"))
                && !session.optString("sessionId").isEmpty() && !oldId.equals(session.optString("sessionId"));
    }

    private static boolean hasEarlier(JSONObject response, JSONObject projection) {
        return response.optBoolean("hasEarlierItems") || projection.optBoolean("hasEarlierItems");
    }

    boolean loadEarlierMessages(long before) {
        Conversation selected = conversation;
        String owner = status.optString("ownerId"), device = status.optString("deviceKeyId");
        if (selected == null || !foreground || !isWorkspaceDevice(owner, device) || loadingMessages
                || !selected.hasEarlier || before <= 0 || selected.before != before) return false;
        loadingMessages = true;
        JSONObject request = fields("sessionId", selected.id, "machineId", selected.machine,
                "compact", true, "itemLimit", PAGE, "beforeItemSeq", Long.toUnsignedString(before));
        workspaceRpc(owner, SESSION + "GetSessionScoped",
                fields("ownerId", owner, "deviceKeyId", device, "request", request), 15_000,
                () -> foreground && selected.version == sessionVersion && isWorkspaceDevice(owner, device),
                (result, problem) -> {
                    if (conversation != selected) return;
                    loadingMessages = false;
                    if (!foreground || !isWorkspaceDevice(owner, device) || selected.before != before) return;
                    JSONObject projection = result == null ? null : result.optJSONObject("projection");
                    JSONArray items = projection == null ? null : projection.optJSONArray("items");
                    boolean more = result != null && projection != null && hasEarlier(result, projection);
                    if (!matchesEarlierPage(projection, selected.machine, selected.id, before)
                            || more && (items == null || items.length() == 0)) {
                        listener.onError("loadEarlierMessages", problem == null
                                ? "Earlier messages are unavailable." : problem);
                        return;
                    }
                    selected.addEarlier(items, projection.optJSONArray("requests"), more, before);
                    queueConversation();
                });
        return true;
    }

    static boolean matchesEarlierPage(JSONObject projection, String machine, String id, long before) {
        JSONObject session = projection == null ? null : projection.optJSONObject("session");
        if (session == null || !machine.equals(session.optString("machineId"))
                || !id.equals(session.optString("sessionId"))) return false;
        JSONArray items = projection.optJSONArray("items");
        long previous = 0;
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null || item.optString("itemId").isEmpty() || !id.equals(item.optString("sessionId"))) return false;
            long seq = item.optLong("seq");
            if (seq <= previous || seq >= before) return false;
            previous = seq;
        }
        return true;
    }

    private void queueConversation() {
        CodingQuestionAttempt attempt = codingQuestionAttempt;
        if (attempt != null) {
            Conversation selected = attempt.selected();
            JSONObject request = selected.requests.values.get(attempt.target().request());
            if (conversation != selected || !selected.liveProgress || !guidedQuestionMatches(attempt.target(), selected.summary, request)
                    || !attempt.snapshot().equals(request.toString())) attempt.valid().set(false);
        }
        CodingPlanAttempt plan = codingPlanAttempt;
        if (plan != null) {
            Conversation selected = plan.selected();
            if (conversation != selected || !selected.liveProgress || !sameCodingPlanSnapshot(plan)
                    || !codingPlanSessionMatches(plan.target(), selected.summary, plan.approve()))
                plan.valid().set(false);
        }
        if (publishingConversation) return;
        publishingConversation = true;
        main.postDelayed(() -> {
            publishingConversation = false;
            if (conversation != null && !closed) listener.onConversation(conversation.snapshot());
        }, 40);
    }

    void applyInlineQueue(SessionQueueInline.Scope scope, JSONObject reply) {
        Conversation selected = conversation;
        JSONObject session = reply == null ? null : reply.optJSONObject("session");
        if (selected == null || !scope.matches(session) || !selected.acceptsQueueSend(session)
                || !isWorkspaceDevice(scope.owner(), scope.device())) return;
        long revision = revisionOf(session), known = revisionOf(selected.summary);
        if (revision != known) selected.summary = session;
        else if (selected.matches(selected.summary)) {
            put(selected.summary, "queueHeld", session.optBoolean("queueHeld"));
            put(selected.summary, "queuedRunCount", session.optInt("queuedRunCount"));
            put(selected.summary, "offlineQueued", session.optBoolean("offlineQueued"));
        }
        selected.replaceQueuedRuns(reply.optJSONArray("queuedRuns"));
        queueConversation();
    }

    private static long revisionOf(JSONObject session) {
        if (session == null) return 0;
        JSONObject progress = session.optJSONObject("progress");
        if (progress == null) return 0;
        try {
            return Long.parseUnsignedLong(progress.optString("lastEventSeq", "0"));
        } catch (NumberFormatException malformed) {
            return 0;
        }
    }

    void readComposerCapabilities(String machine, String project, String instance,
                                  java.util.function.Consumer<JSONObject> completion) {
        if (!ready || closed || changingProfile || machine.isEmpty() || instance.isEmpty()) {
            completion.accept(null);
            return;
        }
        int profile = profileVersion, selected = sessionVersion;
        actions.execute(() -> {
            JSONObject result = null;
            try {
                if (profile != profileVersion || selected != sessionVersion) return;
                JSONObject reply = rpc(SESSION + "ListProviders", fields("machineId", machine, "projectId", project), 15_000);
                JSONArray providers = reply.optJSONArray("providers");
                for (int i = 0; providers != null && i < providers.length(); i++) {
                    JSONObject provider = providers.optJSONObject(i);
                    if (provider != null && instance.equals(provider.optString("instanceId"))) {
                        result = provider.optJSONObject("capabilities");
                        break;
                    }
                }
            } catch (Exception ignored) {
                // Text stays available when the optional attachment catalog cannot be read.
            }
            JSONObject capabilities = result;
            main.post(() -> {
                if (!closed && profile == profileVersion && selected == sessionVersion) {
                    completion.accept(capabilities);
                }
            });
        });
    }

    enum SendIntent { AUTO, QUEUE }

    void send(String text, JSONArray quotes, SessionAttachments.Batch attachments, SendIntent intent, Runnable accepted) {
        send(text, quotes, attachments, intent, null, accepted);
    }

    void checkInterruptAndSend(SessionSendMenu.Target target, java.util.function.BiConsumer<JSONObject, String> completion) {
        int profile = profileVersion, selected = sessionVersion;
        if (!currentInterruptSend(target, profile, selected)) {
            completion.accept(null, "Turn changed.");
            return;
        }
        workspaceRpc(target.owner(), "AndroidCheckInterruptAndDispatch", interruptSendTarget(target), 15_000,
                () -> activeInterruptScope(target, profile, selected), (reply, failure) -> {
                    if (currentInterruptSend(target, profile, selected)) completion.accept(reply, failure);
                    else completion.accept(null, "Turn changed.");
                });
    }

    void interruptAndSend(SessionSendMenu.Target target, String text, JSONArray quotes,
                          SessionAttachments.Batch attachments, Runnable accepted) {
        send(text, quotes, attachments, SendIntent.AUTO, target, accepted);
    }

    private void send(String text, JSONArray quotes, SessionAttachments.Batch attachments, SendIntent intent,
                      SessionSendMenu.Target interrupt, Runnable accepted) {
        Conversation selected = conversation;
        if (selected == null || !usable("send")) {
            attachments.close();
            return;
        }
        int profile = profileVersion;
        if (interrupt != null && !currentInterruptSend(interrupt, profile, selected.version)) {
            attachments.close();
            listener.onError("interruptAndSend", "");
            return;
        }
        boolean queue = intent == SendIntent.QUEUE;
        if ((queue || interrupt != null) && SessionSendMenu.shellDraft(text)) {
            attachments.close();
            listener.onError(interrupt == null ? "send" : "interruptAndSend",
                    "This message cannot be dispatched from the send menu.");
            return;
        }
        JSONObject body;
        if (interrupt == null) {
            body = fields("machineId", selected.machine, "sessionId", selected.id);
            if (queue) put(body, "intent", "DISPATCH_INTENT_QUEUE");
            if (quotes.length() != 0) put(body, "quotes", quotes);
        } else {
            body = interruptSendTarget(interrupt);
            put(body, "quotes", quotes);
            put(body, "attachments", new JSONArray());
        }
        put(body, "text", text);
        put(body, "locale", Locale.getDefault().toLanguageTag());
        put(body, "commandId", UUID.randomUUID().toString());
        queuedAttachmentSends.add(attachments);
        actions.execute(() -> {
            if (!queuedAttachmentSends.remove(attachments)) return;
            try (attachments) {
                if (queue) requireCurrentSend(profile, selected.version);
                if (interrupt != null) requireInterruptScope(interrupt, profile, selected.version);
                boolean withAttachments = !attachments.isEmpty();
                if (withAttachments) {
                    JSONArray uploaded = attachments.upload(selected.machine, request -> {
                        requireCurrentSend(profile, selected.version);
                        if (interrupt != null) {
                            requireInterruptScope(interrupt, profile, selected.version);
                            return rpc(SESSION + "UploadBlobScoped",
                                    fields("ownerId", interrupt.owner(), "deviceKeyId", interrupt.device(), "request", request), 30_000);
                        }
                        return rpc(SESSION + "UploadBlob", request, 30_000);
                    });
                    requireCurrentSend(profile, selected.version);
                    put(body, "attachments", uploaded);
                } else if (changingProfile || profile != profileVersion) return;
                if (interrupt != null) requireInterruptScope(interrupt, profile, selected.version);
                JSONObject result = rpc(interrupt == null ? SESSION + "DispatchMessage" : "AndroidInterruptAndDispatch",
                        body, withAttachments ? 60_000 : 20_000);
                if (interrupt != null && !verifiedInterruptSend(interrupt, result)) {
                    throw new IllegalStateException("The host response did not confirm delivery.");
                }
                boolean cleared = attachments.clearSent();
                main.post(() -> {
                    if (!closed) accepted.run();
                    completeAction("send", result, profile, selected.version);
                    if (!cleared && !closed && profile == profileVersion && selected.version == sessionVersion) {
                        listener.onError("attachments", "Message sent, but some local attachment drafts could not be removed.");
                    }
                });
            } catch (Exception failure) {
                main.post(() -> {
                    if (!closed && profile == profileVersion && selected.version == sessionVersion) {
                        if (interrupt == null) error("send", failure);
                        else listener.onError("interruptAndSend", "");
                    }
                });
            }
        });
    }

    private static JSONObject interruptSendTarget(SessionSendMenu.Target target) {
        return fields("owner", target.owner(), "device", target.device(), "machine", target.machine(),
                "session", target.session(), "run", target.run());
    }

    private boolean activeInterruptScope(SessionSendMenu.Target target, int profile, int selected) {
        return foreground && profile == profileVersion && selected == sessionVersion && status.optBoolean("relayConnected")
                && isWorkspaceDevice(target.owner(), target.device());
    }

    private boolean currentInterruptSend(SessionSendMenu.Target target, int profile, int selected) {
        Conversation current = conversation;
        if (current == null || !activeInterruptScope(target, profile, selected)
                || !target.machine().equals(current.machine) || !target.session().equals(current.id)) return false;
        JSONObject summary = current.summary;
        return target.run().equals(summary.optString("activeRunId"))
                && "SESSION_STATUS_RUNNING".equals(summary.optString("status"))
                && summary.optString("pendingRequestId").isEmpty() && !summary.optBoolean("queueHeld");
    }

    private void requireInterruptScope(SessionSendMenu.Target target, int profile, int selected) {
        if (!activeInterruptScope(target, profile, selected)) throw new IllegalStateException("The conversation changed.");
    }

    static boolean verifiedInterruptSend(SessionSendMenu.Target target, JSONObject result) {
        JSONObject session = result.optJSONObject("session"), run = result.optJSONObject("run");
        return target.matchesReceipt(result.optJSONObject("target")) && !result.optBoolean("queuedOffline")
                && session != null && target.machine().equals(session.optString("machineId"))
                && target.session().equals(session.optString("sessionId"))
                && run != null && target.session().equals(run.optString("sessionId"))
                && !run.optString("runId").isEmpty() && !target.run().equals(run.optString("runId"));
    }

    private void requireCurrentSend(int profile, int selected) {
        if (!ready || changingProfile || profile != profileVersion || selected != sessionVersion) {
            throw new IllegalStateException("The conversation changed before the message was sent.");
        }
    }

    void interrupt() {
        if (conversation == null) return;
        command("interrupt", "InterruptSession",
                fields("runId", conversation.summary.optString("activeRunId")), 15000);
    }

    void backgroundTaskStopRpc(SessionBackgroundTasks.StopTarget target, String provider,
                               java.util.function.BiConsumer<JSONObject, String> completion) {
        Conversation selected = conversation;
        int profile = profileVersion, selection = sessionVersion;
        java.util.function.BooleanSupplier current = () -> foreground && profileVersion == profile
                && sessionVersion == selection && status.optBoolean("relayConnected")
                && isWorkspaceDevice(target.owner(), target.device());
        if (!current.getAsBoolean() || selected == null || !target.machine().equals(selected.machine)
                || !target.session().equals(selected.id) || !target.matchesRunning(selected.backgroundTasks.values.get(target.task()))) {
            completion.accept(null, "The selected background task changed.");
            return;
        }
        JSONObject body = fields("owner", target.owner(), "device", target.device(), "machine", target.machine(),
                "session", target.session(), "task", target.task(), "run", target.run(), "item", target.item(),
                "startedAt", target.startedAt());
        boolean stopping = !provider.isEmpty();
        if (stopping) {
            put(body, "providerSessionId", provider);
            put(body, "commandId", UUID.randomUUID().toString());
        }
        workspaceRpc(target.owner(), stopping ? "AndroidStopExactBackgroundTask" : "AndroidCheckStopBackgroundTask",
                body, stopping ? 25_000 : 12_000, current, completion);
    }

    void answer(String requestId, JSONObject answers, boolean decline) {
        command("answer", "RespondRuntimeRequest", response(requestId, decline, answers), 15000);
    }

    private record CodingQuestionAttempt(Conversation selected, CodingQuestionPanel.Scope target,
                                         String snapshot, AtomicBoolean valid) {}

    void answerCodingQuestion(CodingQuestionPanel.Scope target, JSONObject answers, boolean decline,
                              BooleanSupplier visible, java.util.function.Consumer<Boolean> completion) {
        Conversation selected = conversation;
        int profile = profileVersion, selection = sessionVersion;
        BooleanSupplier current = () -> visible.getAsBoolean() && foreground && profile == profileVersion && selection == sessionVersion
                && isWorkspaceDevice(target.owner(), target.device());
        if (!current.getAsBoolean() || !status.optBoolean("relayConnected") || selected == null || !selected.liveProgress
                || !target.machine().equals(selected.machine)
                || !target.session().equals(selected.id)
                || !guidedQuestionMatches(target, selected.summary, selected.requests.values.get(target.request()))) {
            completion.accept(false);
            return;
        }
        JSONObject pending = selected.requests.values.get(target.request());
        JSONObject request = fields("commandId", UUID.randomUUID().toString(), "machineId", target.machine(),
                "sessionId", target.session(), "runId", target.run(), "requestId", target.request(),
                "answers", answers, "decline", decline);
        if (target.resumeTurn()) put(request, "resumeTurn", true);
        if (codingQuestionAttempt != null) codingQuestionAttempt.valid().set(false);
        CodingQuestionAttempt attempt = new CodingQuestionAttempt(selected, target, pending.toString(), new AtomicBoolean(true));
        codingQuestionAttempt = attempt;
        actions.execute(() -> {
            JSONObject reply = null;
            try {
                if (current.getAsBoolean() && status.optBoolean("relayConnected") && attempt.valid().get())
                    reply = rpc("AndroidAnswerCodingQuestion",
                            fields("ownerId", target.owner(), "deviceKeyId", target.device(), "request", request), 25_000);
            } catch (Exception ignored) { }
            JSONObject receipt = reply;
            main.post(() -> {
                if (codingQuestionAttempt == attempt) codingQuestionAttempt = null;
                boolean accepted = current.getAsBoolean() && codingQuestionReceipt(target, receipt, decline);
                if (accepted && conversation == selected) {
                    // The live stream can already be ahead of the mutation response.
                    if (selected.requests.values.get(target.request()) == pending) {
                        selected.requests.upsert(receipt.optJSONObject("request"));
                        queueConversation();
                    }
                }
                completion.accept(accepted);
            });
        });
    }

    static boolean guidedQuestionMatches(CodingQuestionPanel.Scope target, JSONObject session, JSONObject request) {
        if (session == null || request == null || session.optBoolean("offlineQueued")
                || !target.machine().equals(session.optString("machineId")) || !target.session().equals(session.optString("sessionId"))
                || !target.request().equals(session.optString("pendingRequestId"))
                || !"SESSION_STATUS_WAITING_INPUT".equals(session.optString("status"))
                || !target.session().equals(request.optString("sessionId")) || !target.run().equals(request.optString("runId"))
                || !target.request().equals(request.optString("requestId"))
                || !"RUNTIME_REQUEST_KIND_USER_INPUT".equals(request.optString("kind"))
                || !"RUNTIME_REQUEST_STATUS_PENDING".equals(request.optString("status"))) return false;
        JSONObject progress = session.optJSONObject("progress");
        JSONObject question = progress == null ? null : progress.optJSONObject("pendingQuestion");
        if (question == null || !target.request().equals(question.optString("questionId"))
                || !question.optBoolean("localAnswerAvailable")) return false;
        if (target.resumeTurn()) {
            return "RESPONSE_MODE_RESUME_TURN".equals(request.optString("responseMode"))
                    && session.optString("activeRunId").isEmpty() && !session.optBoolean("queueHeld")
                    && session.optInt("queuedRunCount") == 0;
        }
        return "RESPONSE_MODE_LIVE_RPC".equals(request.optString("responseMode"))
                && target.run().equals(session.optString("activeRunId")) && question.optBoolean("scopedQuickAnswerAvailable");
    }

    static boolean codingQuestionReceipt(CodingQuestionPanel.Scope target, JSONObject reply, boolean decline) {
        if (reply == null) return false;
        JSONObject updated = reply.optJSONObject("session"), result = reply.optJSONObject("request");
        String mode = target.resumeTurn() ? "RESPONSE_MODE_RESUME_TURN" : "RESPONSE_MODE_LIVE_RPC";
        return !reply.optBoolean("queuedOffline") && updated != null && result != null && !updated.optBoolean("offlineQueued")
                && target.machine().equals(updated.optString("machineId")) && target.session().equals(updated.optString("sessionId"))
                && target.session().equals(result.optString("sessionId")) && target.run().equals(result.optString("runId"))
                && target.request().equals(result.optString("requestId")) && mode.equals(result.optString("responseMode"))
                && (!target.resumeTurn() || (!updated.optString("activeRunId").isEmpty()
                        && !target.run().equals(updated.optString("activeRunId"))
                        && "SESSION_STATUS_RUNNING".equals(updated.optString("status"))))
                && "RUNTIME_REQUEST_STATUS_RESOLVED".equals(result.optString("status"))
                && (decline ? "QUESTION_RESOLUTION_DECLINED" : "QUESTION_RESOLUTION_ANSWERED")
                        .equals(result.optString("questionResolution"));
    }

    void answerCodingQuick(HerReplyDraft.Target source, HerCodingQuickAnswer.Offer offer, String label,
                           java.util.function.Consumer<Boolean> completion) {
        workspaceRpc(source.owner(), "AndroidSubmitCodingQuickAnswer",
                quickAnswerRequest(source.owner(), source.device(), offer, label), 20_000,
                () -> isWorkspaceDevice(source.owner(), source.device()),
                (reply, error) -> completion.accept(reply != null && error == null));
    }

    void reviewCodingNotice(CodingNoticeAnswer.Target target, java.util.function.BooleanSupplier lease,
                            java.util.function.BiConsumer<JSONObject, String> completion) {
        workspaceRpc(target.owner(), "AndroidReviewCodingQuickAnswer", fields("ownerId", target.owner(),
                        "deviceKeyId", target.device(), "machineId", target.machine(),
                        "sessionId", target.session(), "requestId", target.request()), 15_000,
                () -> currentCodingNotice(target, lease), completion);
    }

    void answerCodingNotice(CodingNoticeAnswer.Target target, HerCodingQuickAnswer.Offer offer, String label,
                            java.util.function.BooleanSupplier lease,
                            java.util.function.BiConsumer<JSONObject, String> completion) {
        workspaceRpc(target.owner(), "AndroidSubmitCodingQuickAnswer",
                quickAnswerRequest(target.owner(), target.device(), offer, label), 20_000,
                () -> target.matches(offer) && currentCodingNotice(target, lease), completion);
    }

    private boolean currentCodingNotice(CodingNoticeAnswer.Target target, java.util.function.BooleanSupplier lease) {
        return lease.getAsBoolean() && isWorkspaceDevice(target.owner(), target.device()) && status.optBoolean("relayConnected");
    }

    private static JSONObject quickAnswerRequest(String owner, String device, HerCodingQuickAnswer.Offer offer, String label) {
        JSONObject target = fields("machineId", offer.machine(), "sessionId", offer.session(),
                "runId", offer.run(), "requestId", offer.request(), "itemId", offer.item());
        return fields("ownerId", owner, "deviceKeyId", device, "request", fields("target", target, "optionLabel", label));
    }

    private record CodingPlanAttempt(Conversation selected, CodingPlanReviewPanel.Scope target,
                                     JSONObject pending, boolean approve, AtomicBoolean valid) {}

    private static boolean sameCodingPlanSnapshot(CodingPlanAttempt attempt) {
        return sameCodingPlanSnapshot(attempt.pending(), attempt.selected().requests.values.get(attempt.target().request()));
    }

    static boolean sameCodingPlanSnapshot(JSONObject pending, JSONObject current) {
        return pending != null && current != null && (current == pending || pending.toString().equals(current.toString()));
    }

    void respondToCodingPlan(CodingPlanReviewPanel.Scope target, boolean approve, String feedback,
                             BooleanSupplier visible, java.util.function.Consumer<Boolean> completion) {
        Conversation selected = conversation;
        int profile = profileVersion, selection = sessionVersion;
        BooleanSupplier current = () -> visible.getAsBoolean() && foreground && profile == profileVersion
                && selection == sessionVersion && isWorkspaceDevice(target.owner(), target.device());
        String plain = approve ? "" : RequestsUi.planFeedback(feedback);
        JSONObject pending = selected == null ? null : selected.requests.values.get(target.request());
        if (!current.getAsBoolean() || !status.optBoolean("relayConnected") || selected == null || !selected.liveProgress
                || !target.machine().equals(selected.machine) || !target.session().equals(selected.id)
                || !codingPlanMatches(target, selected.summary, pending)
                || (approve ? !codingPlanMode(selected.summary) : plain.isEmpty())
                || codingPlanAttempt != null && codingPlanAttempt.selected() == selected
                   && codingPlanAttempt.target().equals(target)) {
            completion.accept(false);
            return;
        }
        boolean startsTurn = approve && target.resumeTurn();
        JSONObject request = fields("commandId", UUID.randomUUID().toString(), "machineId", target.machine(),
                "sessionId", target.session(), "runId", target.run(), "requestId", target.request(),
                "expectedPlanSha256", target.planSha256());
        if (!startsTurn) {
            put(request, "approve", approve);
            put(request, "feedback", plain);
        }
        if (codingPlanAttempt != null) codingPlanAttempt.valid().set(false);
        CodingPlanAttempt attempt = new CodingPlanAttempt(selected, target, pending, approve, new AtomicBoolean(true));
        codingPlanAttempt = attempt;
        actions.execute(() -> {
            JSONObject reply = null;
            try {
                if (current.getAsBoolean() && status.optBoolean("relayConnected") && attempt.valid().get()) {
                    reply = rpc(startsTurn ? "AndroidApproveCodingPlan" : "AndroidRespondInlinePlan",
                            fields("ownerId", target.owner(), "deviceKeyId", target.device(), "request", request), 25_000);
                }
            } catch (Exception ignored) {
                // The panel holds the exact review and its feedback on a failed attempt.
            }
            JSONObject receipt = reply;
            main.post(() -> {
                if (codingPlanAttempt == attempt) codingPlanAttempt = null;
                boolean accepted = current.getAsBoolean() && codingPlanReceipt(target, receipt, approve, plain);
                if (accepted && conversation == selected && sameCodingPlanSnapshot(attempt)) {
                    JSONObject summary = receipt.optJSONObject("session");
                    if (selected.acceptsQueueSend(summary)) selected.summary = summary;
                    selected.requests.upsert(receipt.optJSONObject("request"));
                    queueConversation();
                }
                completion.accept(accepted);
            });
        });
    }

    static boolean codingPlanMode(JSONObject session) {
        return session != null && "INTERACTION_MODE_PLAN".equals(session.optString("interactionMode"));
    }

    private static boolean codingPlanSessionMatches(CodingPlanReviewPanel.Scope target, JSONObject session, boolean approve) {
        return session != null && !session.optBoolean("offlineQueued") && !"her".equalsIgnoreCase(session.optString("agent"))
                && target.machine().equals(session.optString("machineId")) && target.session().equals(session.optString("sessionId"))
                && target.request().equals(session.optString("pendingRequestId"))
                && "SESSION_STATUS_WAITING_INPUT".equals(session.optString("status"))
                && (!approve || codingPlanMode(session))
                && (target.resumeTurn() ? session.optString("activeRunId").isEmpty() && !session.optBoolean("queueHeld")
                    && session.optInt("queuedRunCount") == 0 : target.run().equals(session.optString("activeRunId")));
    }

    static boolean codingPlanMatches(CodingPlanReviewPanel.Scope target, JSONObject session, JSONObject request) {
        if (!codingPlanSessionMatches(target, session, false) || !RequestsUi.isPendingPlan(request)
                || !planRequestMatches(target, request)) return false;
        String expiry = request.optString("expiresAt");
        try {
            return expiry.isEmpty() || Instant.now().isBefore(Instant.parse(expiry));
        } catch (DateTimeParseException invalid) {
            return false;
        }
    }

    private static boolean planRequestMatches(CodingPlanReviewPanel.Scope target, JSONObject request) {
        return target.session().equals(request.optString("sessionId")) && target.run().equals(request.optString("runId"))
                && target.request().equals(request.optString("requestId"))
                && (target.resumeTurn() ? "RESPONSE_MODE_RESUME_TURN" : "RESPONSE_MODE_LIVE_RPC")
                    .equals(request.optString("responseMode"))
                && target.planSha256().equals(CodingPlanReviewPanel.fingerprint(request));
    }

    static boolean codingPlanReceipt(CodingPlanReviewPanel.Scope target, JSONObject reply, boolean approve, String feedback) {
        if (reply == null || reply.optBoolean("queuedOffline")) return false;
        JSONObject session = reply.optJSONObject("session"), request = reply.optJSONObject("request");
        if (session == null || request == null || session.optBoolean("offlineQueued")
                || !target.machine().equals(session.optString("machineId")) || !target.session().equals(session.optString("sessionId"))
                || !planRequestMatches(target, request) || !"RUNTIME_REQUEST_KIND_PLAN_REVIEW".equals(request.optString("kind"))
                || !"RUNTIME_REQUEST_STATUS_RESOLVED".equals(request.optString("status"))
                || !feedback.equals(request.optString("resolvedFeedback"))) return false;
        JSONObject actor = request.optJSONObject("resolvedBy");
        if (actor == null || !"ACTOR_KIND_OWNER".equals(actor.optString("kind")) || actor.optString("id").isEmpty()) return false;
        if (!approve) return "APPROVAL_DECISION_DECLINE".equals(request.optString("resolvedDecision"));
        String next = session.optString("activeRunId");
        return "APPROVAL_DECISION_ACCEPT_ONCE".equals(request.optString("resolvedDecision"))
                && "INTERACTION_MODE_CODE".equals(session.optString("interactionMode"))
                && "SESSION_STATUS_RUNNING".equals(session.optString("status")) && session.optString("pendingRequestId").isEmpty()
                && (target.resumeTurn() ? !next.isEmpty() && !target.run().equals(next) : target.run().equals(next));
    }

    private record PlanRevisionTarget(String owner, String device, String machine, String session,
                                      String request, String snapshot, int profile, int selection) {}

    Predicate<String> bindPlanRevision(JSONObject request) {
        Conversation selected = conversation;
        if (selected == null || !RequestsUi.isPendingPlan(request)) return null;
        JSONObject workspace = status;
        PlanRevisionTarget target = new PlanRevisionTarget(workspace.optString("ownerId"), workspace.optString("deviceKeyId"),
                selected.machine, selected.id, request.optString("requestId"), request.toString(),
                profileVersion, selected.version);
        return currentPlanRevision(target) && !pendingPlanRevisions.contains(target)
                ? feedback -> revisePlan(target, feedback) : null;
    }

    private boolean currentPlanRevision(PlanRevisionTarget target) {
        if (!samePlanWorkspace(target) || conversation == null || target.machine().isEmpty()
                || !target.machine().equals(conversation.machine) || !target.session().equals(conversation.id)) return false;
        JSONObject pending = conversation.requests.values.get(target.request());
        return RequestsUi.isPendingPlan(pending) && target.session().equals(pending.optString("sessionId"))
                && target.snapshot().equals(pending.toString());
    }

    private boolean samePlanWorkspace(PlanRevisionTarget target) {
        return foreground && target.profile() == profileVersion && target.selection() == sessionVersion
                && status.optBoolean("relayConnected") && isWorkspaceDevice(target.owner(), target.device());
    }

    private boolean revisePlan(PlanRevisionTarget target, String feedback) {
        String plain = RequestsUi.planFeedback(feedback);
        if (plain.isEmpty() || !currentPlanRevision(target) || !pendingPlanRevisions.add(target)) return false;
        JSONObject body = fields("ownerId", target.owner(), "deviceKeyId", target.device(), "request",
                fields("machineId", target.machine(), "sessionId", target.session(), "requestId", target.request(),
                        "commandId", UUID.randomUUID().toString(), "feedback", plain));
        actions.execute(() -> {
            JSONObject reply = null;
            Exception failure = null;
            try {
                if (samePlanWorkspace(target)) reply = rpc("AndroidReviseSessionPlan", body, 25_000);
            } catch (Exception e) {
                failure = e;
            }
            JSONObject result = reply;
            Exception problem = failure;
            main.post(() -> {
                pendingPlanRevisions.remove(target);
                if (!samePlanWorkspace(target)) return;
                if (problem != null) error("reviewPlan", problem);
                else if (result != null) completeAction("reviewPlan", result, target.profile(), target.selection());
            });
        });
        return true;
    }

    private static JSONObject response(String requestId, boolean decline, JSONObject answers) {
        return fields("requestId", requestId, "answers", answers, "decline", decline,
                "decision", decline ? "APPROVAL_DECISION_DECLINE" : "APPROVAL_DECISION_ACCEPT_ONCE");
    }

    static final int ARCHIVE_GRACE_SECONDS = 6;

    static JSONObject archiveRequest(JSONObject session, boolean archived) {
        return fields("sessionId", session.optString("sessionId"),
                "machineId", session.optString("machineId"), "commandId", UUID.randomUUID().toString(),
                "hasArchived", true, "archived", archived, "archiveGraceSeconds", archived ? ARCHIVE_GRACE_SECONDS : 0);
    }

    void archiveSession(String owner, JSONObject session, boolean archived,
                        java.util.function.BiConsumer<JSONObject, String> completion) {
        if (owner.isEmpty() || session.optString("sessionId").isEmpty()) {
            completion.accept(null, "This session is not available.");
            return;
        }
        workspaceRpc(owner, SESSION + "UpdateSession", archiveRequest(session, archived), 60_000, completion);
    }

    void applySessionAction(String operation, String id, JSONObject response) {
        if (SessionActions.DELETE.equals(operation)) {
            sessions.values.remove(id);
        } else {
            JSONObject updated = response.optJSONObject("session");
            if (updated == null) return;
            sessions.upsert(updated);
            if (conversation != null && id.equals(conversation.id)) {
                conversation.summary = updated;
                queueConversation();
            }
        }
        publishWorld();
    }

    private void command(String operation, String procedure, JSONObject body, int timeout) {
        Conversation selected = conversation;
        if (selected == null || !usable(operation)) return;
        put(body, "machineId", selected.machine);
        put(body, "sessionId", selected.id);
        put(body, "commandId", UUID.randomUUID().toString());
        action(operation, SESSION + procedure, body, timeout, selected.version);
    }

    void leave() {
        if (usable("leave")) action("leave", LOCAL + "Leave", fields("forceLocal", true), 30000, -1);
    }

    void signOut() {
        if (usable("signOut")) action("signOut", LOCAL + "SignOut", new JSONObject(), 15000, -1);
    }

    void reconnect() {
        if (ready && !closed) LIFECYCLE.execute(NativeCore::networkChanged);
    }

    void reconnectSessionGit(String owner, String device, java.util.function.BooleanSupplier current,
                             Runnable failed) {
        workspaceRpc(owner, "AndroidReconnectSessionGit", fields("ownerId", owner, "deviceKeyId", device),
                5_000, () -> current.getAsBoolean() && isWorkspaceDevice(owner, device),
                (result, error) -> { if (result == null && current.getAsBoolean()) failed.run(); });
    }

    void profileRpc(String method, JSONObject request, ProfilesPage.Result completion) {
        boolean mutating = "AddProfile".equals(method) || "SwitchProfile".equals(method);
        if (!mutating && !"ListProfiles".equals(method)) {
            completion.complete(null, "This workspace operation is not supported.");
            return;
        }
        if (!ready || closed || changingProfile || joining || submittingJoin) {
            completion.complete(null, "Wait for the current operation to finish.");
            return;
        }
        if (mutating) {
            changingProfile = true;
            ++profileVersion;
            ++worldVersion;
            worldChannel.cancel();
            closeSession();
        }
        int version = profileVersion;
        actions.execute(() -> {
            JSONObject response = null;
            String error = null;
            try {
                if (!ready || version != profileVersion) throw new IllegalStateException("The workspace changed.");
                response = rpc(LOCAL + method, request, mutating ? 30_000 : 10_000);
            } catch (Exception failure) {
                error = failure.getMessage() == null ? "Could not load the workspace." : failure.getMessage();
            }
            JSONObject result = response;
            String message = error;
            main.post(() -> {
                if (closed || profileVersion != version) return;
                if (mutating) {
                    changingProfile = false;
                    // Even an interrupted reply may have switched the core.
                    // A fresh snapshot must never inherit a prior profile's pages.
                    closeSession();
                    ++worldVersion;
                    loadingSessions = false;
                    pagedSessions = false;
                    nextSessionPage = null;
                    status = new JSONObject();
                    sessions.clear();
                    devices.clear();
                    machines.clear();
                    projects.clear();
                    pairings.clear();
                    clients.clear();
                    workVersion = herKeptVersion = "";
                }
                completion.complete(result, message);
                if (mutating && foreground && ready) watchWorld();
            });
        });
    }

    void environmentRpc(String owner, String method, JSONObject request, EnvironmentSettings.Result completion) {
        int timeout = switch (method) {
            case "ListMachines", "ListProjects", "ListMachineFolders", "RenameMachine", "SetMachinePaused",
                    "AddProject", "RemoveProject", "SetWorkspacePolicy", "SetAgentEnabled",
                    "SetAgentDefaults" -> 25_000;
            case "ListWorkspaces" -> 60_000;
            case "CreateMachineFolder" -> 180_000;
            case "CheckAgents" -> 60_000;
            case "TestMachineAgent" -> 120_000;
            case "RemoveMachine" -> 90_000;
            case "ReleaseWorkspaces" -> cleanWorktreeRequest(request) ? 120_000 : 0;
            default -> 0;
        };
        if (owner.isEmpty() || timeout == 0) {
            completion.complete(null, "This environment operation is not available.");
            return;
        }
        workspaceRpc(owner, LOCAL + method, request, timeout, completion::complete);
    }

    void executionNetworkRpc(String owner, String device, String machine, String method, JSONObject request,
                             EnvironmentSettings.Result completion) {
        String wire = switch (method) {
            case "ListMachines" -> "AndroidReadExecutionNetwork";
            case "SetNetworkProxy" -> "AndroidSetExecutionNetwork";
            case "TestNetworkProxy" -> "AndroidTestExecutionNetwork";
            default -> "";
        };
        BooleanSupplier live = () -> foreground && status.optBoolean("relayConnected") && isWorkspaceDevice(owner, device);
        if (wire.isEmpty() || !machine.matches("m_[a-z2-7]{24}") || !machine.equals(request.opt("machineId"))
                || !(request.opt("agent") instanceof String agent) || !live.getAsBoolean()) {
            completion.complete(null, "The selected workspace or computer is not available.");
            return;
        }
        JSONObject body = fields("ownerId", owner, "deviceKeyId", device, "machineId", machine, "agent", agent);
        if (!"ListMachines".equals(method)) {
            put(body, "config", request.optJSONObject("config"));
            put(body, "expected", request.optJSONObject("expected"));
        }
        workspaceRpc(owner, wire, body, 25_000, live, completion::complete);
    }

    void startProjectRpc(String owner, String device, String machine, String method,
                         JSONObject request, EnvironmentSettings.Result completion) {
        startProjectRpc(owner, device, machine, method, request, () -> true, completion);
    }

    void startProjectRpc(String owner, String device, String machine, String method,
                         JSONObject request, BooleanSupplier lease, EnvironmentSettings.Result completion) {
        int timeout = switch (method) {
            case "ListMachineFolders", "ListProjects", "AddProject" -> 25_000;
            case "CreateMachineFolder" -> 180_000;
            default -> 0;
        };
        if (timeout == 0 || machine.isEmpty() || !machine.equals(request.optString("machineId"))) {
            completion.complete(null, "The selected computer changed.");
            return;
        }
        workspaceRpc(owner, LOCAL + method, request, timeout,
                () -> foreground && lease.getAsBoolean() && isWorkspaceDevice(owner, device)
                        && status.optBoolean("relayConnected"),
                completion::complete);
    }

    void firstComputerInventory(PairingApprovalScan.Scope scope, EnvironmentSettings.Result completion) {
        workspaceRpc(scope.owner(), "AndroidCheckFirstComputer", fields("owner", scope.owner(), "device", scope.device()),
                10_000, () -> isPairingWorkspace(scope), completion::complete);
    }

    void checkCodingAgents(String owner, String device, String machine, BooleanSupplier current,
                           EnvironmentSettings.Result completion) {
        if (!machine.matches("m_[a-z2-7]{24}") || !isWorkspaceDevice(owner, device)) {
            completion.complete(null, "The selected workspace or computer changed.");
            return;
        }
        workspaceRpc(owner, LOCAL + "CheckAgents", fields("machineId", machine, "limits", false), 60_000,
                () -> foreground && status.optBoolean("relayConnected") && isWorkspaceDevice(owner, device)
                        && current.getAsBoolean(), completion::complete);
    }

    void checkFirstOwnerAgents(PairingApprovalScan.Scope scope, String machine, BooleanSupplier current,
                               EnvironmentSettings.Result completion) {
        if (!machine.matches("m_[a-z2-7]{24}")) {
            completion.complete(null, "The selected computer changed.");
            return;
        }
        workspaceRpc(scope.owner(), LOCAL + "CheckAgents", fields("machineId", machine, "limits", false), 60_000,
                () -> foreground && status.optBoolean("relayConnected") && isPairingWorkspace(scope)
                        && current.getAsBoolean(), completion::complete);
    }

    void firstOwnerAnswer(FirstOwnerGuide.TaskPreview selected, BooleanSupplier current,
                          EnvironmentSettings.Result completion) {
        PairingApprovalScan.Scope scope = selected.scope();
        workspaceRpc(scope.owner(), SESSION + "GetSessionQueueInlineScoped",
                fields("ownerId", scope.owner(), "deviceKeyId", scope.device(), "request",
                        fields("machineId", selected.machine(), "sessionId", selected.session(), "compact", true,
                                "itemLimit", 64)), 10_000,
                () -> foreground && status.optBoolean("relayConnected") && isPairingWorkspace(scope)
                        && current.getAsBoolean(), completion::complete);
    }

    static boolean cleanWorktreeRequest(JSONObject request) {
        if (request == null || request.length() != 3 || !Boolean.FALSE.equals(request.opt("force"))
                || !request.optString("machineId").matches("m_[a-z2-7]{24}")) return false;
        JSONArray ids = request.optJSONArray("sessionIds");
        return ids != null && ids.length() == 1 && ids.opt(0) instanceof String id
                && id.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}");
    }

    void maintainProvider(String owner, String device, String machine, JSONObject operation,
                          EnvironmentSettings.Result completion) {
        if (!isWorkspaceDevice(owner, device) || !machine.matches("m_[a-z2-7]{24}")) {
            completion.complete(null, "The selected workspace or computer is not available.");
            return;
        }
        workspaceRpc(owner, LOCAL + "MaintainProvider", fields("machineId", machine, "operation", operation),
                180_000, completion::complete);
    }

    void startHerProviderHandoff(String owner, String device, JSONObject request, EnvironmentSettings.Result completion) {
        BooleanSupplier current = () -> foreground && isWorkspaceDevice(owner, device) && status.optBoolean("relayConnected");
        if (!current.getAsBoolean()) {
            completion.complete(null, "The selected workspace or computer is not available.");
            return;
        }
        workspaceRpc(owner, "AndroidStartHerProviderHandoff",
                fields("ownerId", owner, "deviceKeyId", device, "request", request),
                60_000, current, completion::complete);
    }

    void eraseRpc(String owner, String device, String method, JSONObject request, WorkspaceErase.Result completion) {
        int timeout = switch (method) {
            case WorkspaceErase.STATUS -> 15_000;
            case WorkspaceErase.BEGIN -> 120_000;
            case WorkspaceErase.FINISH -> 65_000;
            default -> 0;
        };
        if (timeout == 0 || !isWorkspaceDevice(owner, device)) {
            completion.complete(null, "This trusted workspace is not available.");
            return;
        }
        workspaceRpc(owner, method, fields("ownerId", owner, "deviceKeyId", device, "request", request),
                timeout, completion::complete);
    }

    void sessionModelRpc(String owner, String device, String method, JSONObject request,
                         SessionModelSettings.Result completion) {
        String scoped = switch (method) {
            case "ListProviders", "ListProvidersScoped" -> "ListProvidersScoped";
            case "UpdateSession", "UpdateSessionScoped" -> "UpdateSessionScoped";
            case "UpdateSessionMode" -> "UpdateSessionModeScoped";
            default -> "";
        };
        if (scoped.isEmpty() || !isWorkspaceDevice(owner, device)) {
            completion.complete(null, "This trusted workspace is not available.");
            return;
        }
        workspaceRpc(owner, SESSION + scoped, fields("ownerId", owner, "deviceKeyId", device, "request", request),
                35_000, completion::complete);
    }

    void sessionRetryRpc(String owner, String device, String method, JSONObject request,
                         SessionModelSettings.Result completion) {
        if (!"AndroidRetrySessionTurn".equals(method) || !isWorkspaceDevice(owner, device)) {
            completion.complete(null, "This trusted session is not available.");
            return;
        }
        workspaceRpc(owner, method, fields("ownerId", owner, "deviceKeyId", device, "request", request),
                35_000, completion::complete);
    }

    void sessionRetryRpc(String owner, String device, String method, JSONObject request,
                         java.util.function.BooleanSupplier current, SessionModelSettings.Result completion) {
        String procedure = switch (method) {
            case "ListProviders" -> request.length() == 3
                    && Boolean.TRUE.equals(request.opt("refresh"))
                    && request.opt("machineId") instanceof String machine && machine.matches("m_[a-z2-7]{24}")
                    && request.opt("projectId") instanceof String project && !project.trim().isEmpty()
                    ? SESSION + "ListProvidersScoped" : "";
            case "AndroidRecoverCodingTurn" -> method;
            default -> "";
        };
        java.util.function.BooleanSupplier authority = () -> foreground && current.getAsBoolean()
                && isWorkspaceDevice(owner, device);
        if (procedure.isEmpty() || !authority.getAsBoolean()) {
            completion.complete(null, "This trusted session is not available.");
            return;
        }
        workspaceRpc(owner, procedure, fields("ownerId", owner, "deviceKeyId", device, "request", request),
                35_000, authority, completion::complete);
    }

    void setScreenPolicy(String owner, String machine, boolean enabled, EnvironmentSettings.Result completion) {
        if (owner.isEmpty() || !machine.matches("m_[a-z2-7]{24}")) {
            completion.complete(null, "The selected computer is not available.");
            return;
        }
        workspaceRpc(owner, LOCAL + "SetScreenPolicy", fields("machineId", machine, "enabled", enabled),
                25_000, completion::complete);
    }

    void setHerPower(String owner, String machine, boolean enabled, HerEnvironmentPower.Result completion) {
        if (!owner.matches("o_[a-z2-7]{24}") || !machine.matches("m_[a-z2-7]{24}")
                || !isWorkspaceDevice(owner, status.optString("deviceKeyId"))) {
            completion.complete("The selected computer or trusted device is not available.");
            return;
        }
        workspaceRpc(owner, LOCAL + "SetHer", fields("machineId", machine, "enabled", enabled),
                70_000, (result, error) -> completion.complete(error));
    }

    void projectGrantDisclosure(String owner, String device, String machine, String project,
                                EnvironmentSettings.Result completion) {
        workspaceRpc(owner, ProjectGrantDisclosure.METHOD,
                fields("owner", owner, "device", device, "machine", machine, "project", project),
                15_000, () -> isWorkspaceDevice(owner, device), completion::complete);
    }

    void grantsRpc(String owner, String method, JSONObject request, GrantsPage.Result completion) {
        grantsRpc(owner, null, method, request, completion);
    }

    void grantsRpc(String owner, PairingApprovalScan.Scope scope, String method, JSONObject request,
                   GrantsPage.Result completion) {
        if (owner.isEmpty()) {
            completion.complete(null, "The workspace is not available.");
            return;
        }
        if (GrantsPage.UPDATE_SCOPE.equals(method)) {
            String device = request.optString("device");
            if (!owner.equals(request.optString("owner")) || !foreground || !isWorkspaceDevice(owner, device)
                    || !status.optBoolean("relayConnected")) {
                completion.complete(null, "The trusted workspace changed.");
                return;
            }
            workspaceRpc(owner, method, request, 90_000,
                    () -> isWorkspaceDevice(owner, device), completion::complete);
            return;
        }
        if (GrantsPage.LIST_WAKES.equals(method) || GrantsPage.STOP_WAKE.equals(method)
                || GrantsPage.CHECK_WAKE.equals(method)) {
            String device = request.optString("device");
            BooleanSupplier current = () -> foreground && isWorkspaceDevice(owner, device)
                    && status.optBoolean("relayConnected") && (scope == null || isPairingWorkspace(scope));
            if (!owner.equals(request.opt("owner")) || !current.getAsBoolean()
                    || !GrantsPage.validWakeTarget(owner, device, request.optString("grantId"), request.optString("clientId"))
                    || !GrantsPage.LIST_WAKES.equals(method) && (!(request.opt("name") instanceof String)
                    || !request.optString("revision").matches("[0-9a-f]{64}"))
                    || GrantsPage.CHECK_WAKE.equals(method) && (!(request.opt("grantVersion") instanceof String version)
                    || !version.matches("[1-9][0-9]{0,19}"))) {
                completion.complete(null, "The trusted workspace changed.");
                return;
            }
            workspaceRpc(owner, method, request, 25_000, current, completion::complete);
            return;
        }
        int timeout = switch (method) {
            case "GetStatus", "ListClients", "ListPairingRequests", "ListMachines", "ListProjects", "RevokeClient" -> 25_000;
            case "ApproveClientPairing", "UpdateClient", "RenameClient", "SetMCPAllowed" -> 90_000;
            default -> 0;
        };
        if (timeout == 0) {
            completion.complete(null, "This access operation is not supported.");
            return;
        }
        workspaceRpc(owner, LOCAL + method, request, timeout,
                () -> scope == null || isPairingWorkspace(scope), completion::complete);
    }

    void checkpointRpc(String owner, String method, JSONObject request, SessionCheckpoints.Result completion) {
        int timeout = switch (method) {
            case "GetSession", "GetDiff" -> 20_000;
            case "RollbackCheckpoint", "ForkSession", "UpdateSession" -> 60_000;
            default -> 0;
        };
        if (timeout == 0 || owner.isEmpty()) {
            completion.complete(null, "This checkpoint operation is not available.");
            return;
        }
        workspaceRpc(owner, SESSION + method, request, timeout, completion::complete);
    }

    void sessionForkFromMessageRpc(String owner, String device, JSONObject request,
                                   SessionForkFromMessage.Result completion) {
        if (owner.isEmpty() || device.isEmpty() || !isWorkspaceDevice(owner, device)) {
            completion.complete(null, "The trusted workspace changed.");
            return;
        }
        workspaceRpc(owner, "AndroidForkFromMessage",
                fields("ownerId", owner, "deviceKeyId", device, "request", request), 60_000, completion::complete);
    }

    void forkWholeSessionRpc(JSONObject request, SessionWholeFork.Result completion) {
        String owner = request.optString("owner"), device = request.optString("device");
        if (!isWorkspaceDevice(owner, device)) {
            completion.complete(null, "The trusted workspace changed.");
            return;
        }
        workspaceRpc(owner, SessionWholeFork.METHOD, request, 60_000,
                () -> isWorkspaceDevice(owner, device), completion::complete);
    }

    void herFamilyArchiveRpc(HerConversationActions.Scope scope, HerFamilyArchive.Action action,
                             JSONObject request, HerService.SettingsResult completion) {
        String owner = scope.owner(), device = scope.device();
        workspaceRpc(owner, action.wire, request, action == HerFamilyArchive.Action.PREVIEW ? 30_000 : 60_000,
                () -> foreground && isWorkspaceDevice(owner, device), completion::complete);
    }

    void sessionMessageRewindRpc(String method, JSONObject envelope, SessionMessageRewind.Result completion) {
        String owner = envelope.optString("ownerId"), device = envelope.optString("deviceKeyId");
        boolean preview = SessionMessageRewind.PREVIEW.equals(method) || SessionMessageRewind.STOP_PREVIEW.equals(method);
        if ((!preview && !SessionMessageRewind.APPLY.equals(method) && !SessionMessageRewind.STOP_REQUEST.equals(method))
                || !isWorkspaceDevice(owner, device)) {
            completion.complete(null, "The trusted workspace changed.");
            return;
        }
        workspaceRpc(owner, method, envelope, preview ? 20_000 : 60_000,
                () -> isWorkspaceDevice(owner, device), completion::complete);
    }

    void findSavedSession(String owner, String session, String machine,
                          java.util.function.BiConsumer<JSONObject, String> completion) {
        if (owner.isEmpty() || session.isEmpty()) {
            completion.accept(null, "This session is not available.");
            return;
        }
        workspaceRpc(owner, SESSION + "GetSession", fields("sessionId", session, "machineId", machine,
                "cachedOnly", true, "compact", true, "itemLimit", 1), 10_000, (result, error) -> {
            JSONObject projection = result == null ? null : result.optJSONObject("projection");
            JSONObject found = projection == null ? null : projection.optJSONObject("session");
            if (found == null || !session.equals(found.optString("sessionId")) && !replacement(session, machine, found)
                    || found.optString("machineId").isEmpty()
                    || (!machine.isEmpty() && !machine.equals(found.optString("machineId")))) {
                completion.accept(null, error == null ? "This session is not saved on this device." : error);
            } else completion.accept(found, null);
        });
    }

    void resolveSessionPullRequest(String owner, String device, String id, String machine,
                                   SessionGitStatus.PullRequest pullRequest,
                                   java.util.function.BiConsumer<JSONObject, String> completion) {
        JSONObject request = fields("sessionId", id, "machineId", machine,
                "refs", new JSONArray().put(pullRequest.ref()));
        workspaceRpc(owner, SESSION + "ResolvePullRequestsScoped",
                fields("ownerId", owner, "deviceKeyId", device, "request", request), 10_000,
                () -> isWorkspaceDevice(owner, device), completion);
    }

    void refreshSessionGit(SessionGitRefresh.Scope scope, String machine, List<String> ids, boolean syncRemote,
                           boolean force, java.util.function.BooleanSupplier current,
                           java.util.function.Consumer<Set<String>> completion) {
        Map<String, JSONObject> before = new HashMap<>();
        Conversation selected = conversation;
        JSONObject selectedBefore = selected != null && machine.equals(selected.machine) &&
                ids.contains(selected.id) ? selected.summary : null;
        for (String id : ids) {
            JSONObject session = sessions.values.get(id);
            if (session != null && machine.equals(session.optString("machineId"))) before.put(id, session);
            if (selectedBefore != null && id.equals(selected.id)) before.putIfAbsent(id, selectedBefore);
        }
        if (before.size() != ids.size()) {
            completion.accept(Set.of());
            return;
        }
        JSONObject request = fields("machineId", machine, "sessionIds", new JSONArray(ids),
                "syncRemote", syncRemote, "force", force);
        String owner = scope.owner(), device = scope.device();
        workspaceRpc(owner, SESSION + "RefreshGitStatusScoped",
                fields("ownerId", owner, "deviceKeyId", device, "request", request), 10_000,
                () -> current.getAsBoolean() && isWorkspaceDevice(owner, device), (result, error) -> {
                    Set<String> refreshed = new HashSet<>();
                    JSONArray updates = result == null ? null : result.optJSONArray("sessions");
                    boolean worldChanged = false, conversationChanged = false;
                    for (int i = 0; updates != null && i < updates.length(); i++) {
                        JSONObject row = updates.optJSONObject(i);
                        if (row == null || !machine.equals(row.optString("machineId"))) continue;
                        String id = row.optString("sessionId");
                        JSONObject original = before.get(id);
                        if (original == null || !refreshed.add(id)) continue;
                        JSONObject updated = mergeRefreshedGit(sessions.values.get(id), original, row);
                        if (updated != null) {
                            sessions.upsert(updated);
                            worldChanged = true;
                        }
                        if (selectedBefore != null && selected == conversation && id.equals(selected.id)) {
                            updated = mergeRefreshedGit(conversation.summary, selectedBefore, row);
                            if (updated != null) {
                                conversation.summary = updated;
                                conversationChanged = true;
                            }
                        }
                    }
                    if (worldChanged) publishWorld();
                    if (conversationChanged) queueConversation();
                    completion.accept(refreshed);
                });
    }

    static JSONObject mergeRefreshedGit(JSONObject current, JSONObject before, JSONObject reply) {
        if (current == null || !current.optString("machineId").equals(reply.optString("machineId"))
                || !current.optString("sessionId").equals(reply.optString("sessionId"))
                || !current.optString("activeRunId").equals(reply.optString("activeRunId"))
                || current.optLong("activeBackgroundCount") != reply.optLong("activeBackgroundCount")
                || !current.optString("status").equals(reply.optString("status"))) return null;
        JSONObject progress = current.optJSONObject("progress"), received = reply.optJSONObject("progress");
        if (progress != null && progress.optLong("lastEventSeq") > (received == null ? 0 : received.optLong("lastEventSeq"))) {
            return null;
        }
        String oldGit = current.optString("gitStatus"), newGit = reply.optString("gitStatus");
        if (oldGit.equals(newGit) || !oldGit.equals(before.optString("gitStatus"))) return null;
        try {
            JSONObject merged = new JSONObject(current.toString());
            JSONObject git = reply.optJSONObject("gitStatus");
            if (git == null) merged.remove("gitStatus");
            else merged.put("gitStatus", git);
            return merged;
        } catch (JSONException invalid) {
            return null;
        }
    }

    private boolean sameWorkspace(String owner) {
        JSONObject current = status;
        return owner.equals(current.optString("ownerId")) && !current.optBoolean("signedOut")
                && !current.optBoolean("removed");
    }

    boolean isWorkspaceDevice(String owner, String device) {
        return ready && !closed && !changingProfile && !owner.isEmpty() && !device.isEmpty()
                && device.equals(status.optString("deviceKeyId")) && sameWorkspace(owner);
    }

    void registerPush(String owner, String device, JSONObject request,
                      java.util.function.BiConsumer<JSONObject, String> completion) {
        if (!isWorkspaceDevice(owner, device)) {
            completion.accept(null, "The trusted device changed.");
            return;
        }
        workspaceRpc(owner, LOCAL + "RegisterPush", request, 20_000, completion);
    }

    private void workspaceRpc(String owner, String method, JSONObject request, int timeout,
                              java.util.function.BiConsumer<JSONObject, String> completion) {
        workspaceRpc(owner, method, request, timeout, () -> true, completion);
    }

    private void workspaceRpc(String owner, String method, JSONObject request, int timeout,
                              java.util.function.BooleanSupplier authority,
                              java.util.function.BiConsumer<JSONObject, String> completion) {
        if (!ready || closed || changingProfile) {
            completion.accept(null, "The Hermesh core is not available.");
            return;
        }
        int version = profileVersion;
        actions.execute(() -> {
            try {
                if (!ready || version != profileVersion || !sameWorkspace(owner) || !authority.getAsBoolean()) {
                    throw new IllegalStateException("The workspace changed.");
                }
                JSONObject result = rpc(method, request, timeout);
                main.post(() -> {
                    if (closed) return;
                    boolean same = version == profileVersion && sameWorkspace(owner) && authority.getAsBoolean();
                    completion.accept(same ? result : null, same ? null : "The workspace changed.");
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (closed) return;
                    boolean same = version == profileVersion && sameWorkspace(owner) && authority.getAsBoolean();
                    completion.accept(null, !same ? "The workspace changed."
                            : e.getMessage() == null ? "Request failed." : e.getMessage());
                });
            }
        });
    }

    void removeTrustedDevice(String keyId) {
        if (keyId.isEmpty() || keyId.equals(status.optString("deviceKeyId")) || !usable("removeDevice")) return;
        workspaceRpc(status.optString("ownerId"), LOCAL + "RemoveDevice", fields("keyId", keyId, "eraseHer", false),
                90_000, (result, error) -> {
            if (error == null) listener.onOperationComplete("removeDevice", result);
            else listener.onError("removeDevice", error);
        });
    }

    boolean isPairingWorkspace(PairingApprovalScan.Scope scope) {
        JSONObject current = status;
        return scope != null && isWorkspaceDevice(scope.owner(), scope.device()) && scope.matches(current);
    }

    void lookupPairing(PairingApprovalScan.Scope scope, String code, GrantsPage.Result completion) {
        workspaceRpc(scope.owner(), LOCAL + "LookupPairing", fields("code", code), 20_000,
                () -> isPairingWorkspace(scope) && status.optBoolean("relayConnected"), completion::complete);
    }

    void machinePairingRpc(PairingApprovalScan.Scope scope, String method, JSONObject request,
                           GrantsPage.Result completion) {
        int timeout = switch (method) {
            case MachinePairingReview.PREVIEW -> 20_000;
            case MachinePairingReview.APPROVE -> 90_000;
            default -> 0;
        };
        if (timeout == 0 || !isPairingWorkspace(scope)) {
            completion.complete(null, "The trusted workspace is not available.");
            return;
        }
        workspaceRpc(scope.owner(), method,
                fields("ownerId", scope.owner(), "deviceKeyId", scope.device(), "request", request),
                timeout, () -> isPairingWorkspace(scope), completion::complete);
    }

    void createInvite(PairingApprovalScan.Scope scope, GrantsPage.Result complete) {
        workspaceRpc(scope.owner(), LOCAL + "CreateJoinInvite", new JSONObject(), 20_000,
                () -> isPairingWorkspace(scope) && status.optBoolean("relayConnected"), complete::complete);
    }

    void signIn(HostedSignIn.Callback callback) {
        if (!usable("signIn")) return;
        JSONObject body = fields("claimCode", callback.code(), "claimVerifier", callback.verifier());
        action("signIn", LOCAL + "SignIn", body, 45000, -1);
    }

    /** A cold signed-out profile may learn that its relay is hosted during SignIn. */
    void resumeSignIn(String owner, ProfilesPage.Result completion) {
        if (!ready || closed || changingProfile || owner.isEmpty()) {
            completion.complete(null, "The workspace isn't ready to sign in.");
            return;
        }
        int version = profileVersion;
        actions.execute(() -> {
            JSONObject hosted = null;
            Exception failure = null;
            try {
                if (changingProfile || version != profileVersion) return;
                rpc(LOCAL + "SignIn", new JSONObject(), 45000);
            } catch (Exception error) {
                failure = error;
                if (error instanceof NativeCore.RpcException rpcError && "invalid_argument".equals(rpcError.code)) {
                    try {
                        JSONObject latest = rpc(LOCAL + "GetStatus", new JSONObject(), 10000);
                        if (owner.equals(latest.optString("ownerId")) && latest.optBoolean("signedOut")
                                && latest.optBoolean("hosted") && !latest.optBoolean("removed")) hosted = latest;
                    } catch (Exception ignored) {
                        // Keep the original sign-in error when the status cannot be read.
                    }
                }
            }
            JSONObject result = hosted;
            String message = failure == null || hosted != null ? null : failure.getMessage();
            main.post(() -> {
                if (!closed && version == profileVersion) completion.complete(result, message);
            });
        });
    }

    void discoverHosted(HostedSignIn.Callback callback,
                        java.util.function.Consumer<String> ready) {
        if (!usable("hostedSignIn")) return;
        int version = profileVersion;
        actions.execute(() -> {
            try {
                String relay = HostedSignIn.discoverRelay(callback.center());
                main.post(() -> { if (!closed && version == profileVersion) ready.accept(relay); });
            } catch (Exception e) {
                main.post(() -> { if (!closed && version == profileVersion) error("hostedSignIn", e); });
            }
        });
    }

    void setupHosted(String relay, HostedSignIn.Callback callback, String name) {
        startSetup(fields("relayUrl", relay, "claimCode", callback.code(),
                "claimVerifier", callback.verifier(), "rootLabel", deviceName(name),
                "rootPlatform", "android"));
    }

    void approveTrustedDevice(String code, PairingApprovalScan.Scope scope, GrantsPage.Result completion) {
        if (code.isEmpty() || !isPairingWorkspace(scope)) {
            completion.complete(null, "The trusted workspace is not available.");
            return;
        }
        workspaceRpc(scope.owner(), LOCAL + "ApproveDevicePairing", fields("code", code), 90_000,
                () -> isPairingWorkspace(scope), completion::complete);
    }

    private void action(String operation, String method, JSONObject body, int timeout, int selected) {
        int version = profileVersion;
        actions.execute(() -> {
            try {
                if (changingProfile || version != profileVersion) return;
                JSONObject result = rpc(method, body, timeout);
                main.post(() -> completeAction(operation, result, version, selected));
            } catch (Exception e) {
                main.post(() -> {
                    if (!closed && version == profileVersion && (selected < 0 || sessionVersion == selected)) {
                        error(operation, e);
                    }
                });
            }
        });
    }

    private void completeAction(String operation, JSONObject result, int profile, int selected) {
        if (closed || profile != profileVersion || selected >= 0 && sessionVersion != selected) return;
        if (selected >= 0 && conversation != null) {
            JSONObject updated = result.optJSONObject("session");
            if ("send".equals(operation)) {
                if (conversation.acceptsQueueSend(updated)) {
                    conversation.summary = updated;
                    conversation.updateQueuedRun(result.optJSONObject("run"));
                }
            } else if (updated != null) conversation.summary = updated;
            conversation.requests.upsert(result.optJSONObject("request"));
            queueConversation();
        }
        listener.onOperationComplete(operation, result);
    }

    void setup(String server, String claim, String label) {
        try {
            String relay = PairingAddress.server(server);
            if (claim.trim().isEmpty()) throw new IllegalArgumentException("Enter your server’s claim code.");
            startSetup(fields("relayUrl", relay, "claimCode", claim.trim(),
                    "rootLabel", deviceName(label), "rootPlatform", "android"));
        } catch (IllegalArgumentException e) {
            error("setup", e);
        }
    }

    private void startSetup(JSONObject body) {
        if (!usable("setup") || joining || submittingJoin) return;
        submittingJoin = true;
        int version = ++joinVersion;
        int profile = profileVersion;
        listener.onPairing(fields("stage", "requesting"));
        actions.execute(() -> {
            try {
                JSONObject created = rpc(LOCAL + "Setup", body, 90000);
                pairComplete(version, profile, "firstOwnerSetup", verifiedPairingStatus(created, version, profile));
            } catch (Exception e) {
                pairFailed("setup", e, version);
            }
        });
    }

    // Only joins begun in this Activity may offer the optional notification choice.
    private record FreshJoin(int version, int profile, String owner, String relay) {}

    void join(String addressOrInvite, String label) {
        if (!usable("join") || joining || submittingJoin) return;
        try {
            PairingAddress address = PairingAddress.parse(addressOrInvite);
            int version = ++joinVersion;
            FreshJoin attempt = new FreshJoin(version, profileVersion, address.owner, address.relay);
            freshJoin = attempt;
            joining = true;
            listener.onPairing(fields("stage", "requesting"));
            streams.execute(() -> requestJoin(address, deviceName(label), attempt));
        } catch (IllegalArgumentException e) {
            error("join", e);
        }
    }

    private void requestJoin(PairingAddress address, String deviceName, FreshJoin attempt) {
        int version = attempt.version();
        try {
            JSONObject body = fields("relayUrl", address.relay, "ownerId", address.owner,
                    "rootLabel", deviceName, "rootPlatform", "android");
            if (!address.inviteKey.isEmpty()) put(body, "inviteKey", address.inviteKey);
            JSONObject request = rpc(LOCAL + "RequestJoin", body, 90000);
            String code = request.getString("code");
            String expiresAt = request.optString("expiresAt");
            main.post(() -> {
                if (closed || version != joinVersion) {
                    if (!closed) discardJoin(code);
                    return;
                }
                joinCode = code;
                put(request, "stage", "waiting");
                listener.onPairing(request);
            });
            waitForJoin(code, expiresAt, version, attempt);
        } catch (Exception e) {
            pairFailed("join", e, version);
        }
    }

    void resumeJoin(JSONObject previous) {
        if (!usable("join") || joining || submittingJoin) return;
        String code = previous.optString("code");
        if (code.isEmpty()) return;
        int version = ++joinVersion;
        joining = true;
        joinCode = code;
        freshJoin = null;
        listener.onPairing(previous);
        streams.execute(() -> waitForJoin(code, previous.optString("expiresAt"), version, null));
    }

    private void waitForJoin(String code, String expiresAt, int version, FreshJoin attempt) {
        try {
            Instant expiry;
            try {
                expiry = Instant.parse(expiresAt);
            } catch (DateTimeParseException invalid) {
                expiry = Instant.now().plusSeconds(600);
            }
            while (joining && version == joinVersion && !Thread.currentThread().isInterrupted()) {
                if (Instant.now().isAfter(expiry)) {
                    throw new IllegalStateException("The pairing request expired. Start again.");
                }
                JSONObject wait;
                try {
                    wait = rpc(LOCAL + "WaitJoin", fields("code", code), 65000);
                } catch (NativeCore.RpcException e) {
                    if (!"unavailable".equals(e.code) && !"deadline_exceeded".equals(e.code)) throw e;
                    SystemClock.sleep(2000);
                    continue;
                }
                if (version != joinVersion) return;
                if (wait.optBoolean("expired")) {
                    throw new IllegalStateException("The pairing request expired. Start again.");
                }
                if (wait.optBoolean("done")) {
                    if (wait.optBoolean("matchRequired")) {
                        main.post(() -> {
                            if (closed || version != joinVersion) return;
                            listener.onPairing(fields("stage", "match", "code", code, "expiresAt", expiresAt,
                                    "approvedBy", wait.optString("approvedBy")));
                        });
                    } else {
                        JSONObject confirmed = rpc(LOCAL + "ConfirmJoin", fields("code", code, "accept", true), 30000);
                        completeAcceptedJoin(confirmed, version, attempt);
                    }
                    return;
                }
                SystemClock.sleep(400);
            }
        } catch (Exception e) {
            pairFailed("join", e, version);
        }
    }

    void confirmJoin(String digits) {
        String code = joinCode;
        if (code == null || submittingJoin || !usable("confirmJoin")) return;
        if (!digits.matches("[0-9]{2}")) {
            listener.onError("confirmJoin", "Enter the two digits shown on your other trusted device.");
            return;
        }
        submittingJoin = true;
        int version = joinVersion;
        FreshJoin attempt = freshJoin;
        actions.execute(() -> {
            try {
                JSONObject confirmed = rpc(LOCAL + "ConfirmJoin", fields("code", code, "accept", true,
                        "matchCode", digits), 30000);
                completeAcceptedJoin(confirmed, version, attempt);
            } catch (Exception e) {
                if (e instanceof NativeCore.RpcException
                        && ("permission_denied".equals(((NativeCore.RpcException) e).code)
                            || "not_found".equals(((NativeCore.RpcException) e).code))) {
                    pairFailed("confirmJoin", e, version);
                    return;
                }
                main.post(() -> {
                    if (closed || version != joinVersion) return;
                    submittingJoin = false;
                    error("confirmJoin", e);
                });
            }
        });
    }

    void cancelJoin() {
        if (submittingJoin) return;
        ++joinVersion;
        String code = joinCode;
        joinCode = null;
        freshJoin = null;
        joining = false;
        if (code != null) discardJoin(code);
        listener.onPairing(fields("stage", "cancelled"));
    }

    private void discardJoin(String code) {
        actions.execute(() -> {
            try {
                rpc(LOCAL + "ConfirmJoin", fields("code", code, "accept", false), 15000);
            } catch (Exception ignored) {
                // The request may have expired or already been discarded.
            }
        });
    }

    private void completeAcceptedJoin(JSONObject confirmed, int version, FreshJoin attempt) {
        if (attempt == null || attempt.version() != version) {
            pairComplete(version, profileVersion, null, null);
            return;
        }
        JSONObject established = attempt.owner().equals(confirmed.optString("ownerId"))
                ? verifiedPairingStatus(confirmed, version, attempt.profile()) : null;
        if (established != null && !PairingAddress.sameRelay(attempt.relay(), established.optString("relayUrl"))) {
            established = null;
        }
        pairComplete(version, attempt.profile(), "trustedDeviceJoined", established);
    }

    private JSONObject verifiedPairingStatus(JSONObject receipt, int version, int profile) {
        if (version != joinVersion || profile != profileVersion || changingProfile) return null;
        try {
            JSONObject current = rpc(LOCAL + "GetStatus", new JSONObject(), 10_000);
            PairingApprovalScan.Scope scope = PairingApprovalScan.Scope.from(current);
            String address = receipt.optString("connectAddress");
            if (scope != null && !current.optBoolean("machineOnly") && !address.isEmpty()
                    && scope.owner().equals(receipt.opt("ownerId")) && address.equals(current.opt("connectAddress"))) {
                return current;
            }
        } catch (Exception ignored) {
            // A missed optional prompt must not turn a successful pairing into failure.
        }
        return null;
    }

    private void pairComplete(int version, int profile, String notice, JSONObject established) {
        main.post(() -> {
            if (closed || version != joinVersion) return;
            submittingJoin = false;
            joining = false;
            joinCode = null;
            freshJoin = null;
            if (notice != null && established != null && profile == profileVersion && !changingProfile) {
                listener.onOperationComplete(notice, established);
            }
            listener.onPairing(fields("stage", "complete"));
        });
    }

    private void pairFailed(String operation, Exception e, int version) {
        main.post(() -> {
            if (closed || version != joinVersion) return;
            submittingJoin = false;
            joining = false;
            joinCode = null;
            freshJoin = null;
            listener.onPairing(fields("stage", "failed"));
            error(operation, e);
        });
    }

    private static String deviceName(String label) {
        String name = label.trim();
        return name.isEmpty() ? "Android" : name;
    }

    private boolean usable(String operation) {
        if (ready && !closed && !changingProfile) return true;
        if (!closed) listener.onError(operation, "The Hermesh core is still starting.");
        return false;
    }

    private void error(String operation, Throwable error) {
        String message = error.getMessage();
        listener.onError(operation, message == null || message.trim().isEmpty()
                ? "The Hermesh request did not complete." : message);
    }

    private static JSONObject rpc(String method, JSONObject body, int timeout) throws Exception {
        return decode(NativeCore.unary(method, encode(body), timeout));
    }

    private static JSONObject next(long handle) throws Exception {
        byte[] frame = NativeCore.nextFrame(handle);
        return frame == null ? null : decode(frame);
    }

    private static JSONObject decode(byte[] data) throws JSONException {
        return data == null || data.length == 0 ? new JSONObject()
                : new JSONObject(new String(data, StandardCharsets.UTF_8));
    }

    private static byte[] encode(JSONObject json) {
        return json.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static JSONObject fields(Object... args) {
        JSONObject json = new JSONObject();
        for (int i = 0; i < args.length; i += 2) put(json, (String) args[i], args[i + 1]);
        return json;
    }

    private static void put(JSONObject obj, String key, Object value) {
        try {
            obj.put(key, value);
        } catch (JSONException e) {
            throw new IllegalArgumentException("Could not encode " + key, e);
        }
    }

    private static final class Channel {
        private int version;
        private long stream;

        synchronized boolean current(int expected) {
            return expected == version;
        }

        synchronized int cancel() {
            ++version;
            if (stream != 0) NativeCore.closeStream(stream);
            stream = 0;
            return version;
        }

        synchronized long open(int version, String method, JSONObject request) throws Exception {
            if (version != this.version) return 0;
            stream = NativeCore.openStream(method, encode(request));
            return stream;
        }

        synchronized void release(int version, long handle) {
            if (version == this.version && handle != 0 && stream == handle) {
                stream = 0;
                NativeCore.closeStream(handle);
            }
        }
    }

    private static final class Rows {
        final LinkedHashMap<String, JSONObject> values = new LinkedHashMap<>();
        private final String[] keyFields;

        Rows(String... keyFields) {
            this.keyFields = keyFields;
        }

        private String key(JSONObject row) {
            StringBuilder id = new StringBuilder(row.optString(keyFields[0]));
            for (int i = 1; i < keyFields.length; i++) id.append('\0').append(row.optString(keyFields[i]));
            return id.toString();
        }

        private void forRows(JSONArray rows, java.util.function.Consumer<JSONObject> fn) {
            if (rows == null) return;
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row != null) fn.accept(row);
            }
        }

        void clear() { values.clear(); }
        void merge(JSONArray rows) { forRows(rows, this::upsert); }
        void addMissing(JSONArray rows) { forRows(rows, row -> values.putIfAbsent(key(row), row)); }
        void upsert(JSONObject row) { if (row != null) values.put(key(row), row); }
        void removeRows(JSONArray rows) { forRows(rows, row -> values.remove(key(row))); }
        void removeStrings(JSONArray keys) {
            if (keys == null) return;
            for (int i = 0; i < keys.length(); i++) values.remove(keys.optString(i));
        }
        JSONArray array() { return new JSONArray(values.values()); }
    }

    static JSONObject checklistRun(String session, JSONObject row) {
        if (row == null || !session.equals(row.optString("sessionId"))
                || row.optString("runId").isEmpty() || row.optLong("ordinal") <= 0) return null;
        JSONObject author = row.optJSONObject("author");
        String kind = author == null ? "" : author.optString("kind");
        JSONObject compact = fields("runId", row.optString("runId"), "ordinal", row.optLong("ordinal"),
                "status", row.optString("status"), "authorKind", kind);
        if ("ACTOR_KIND_SYSTEM".equals(kind)) {
            String reason = SessionWakeLinks.safeLabel(row.optString("wakeReason"));
            if (!reason.isEmpty()) put(compact, "wakeLabel", reason);
            String started = row.optString("startedAt");
            if (SessionWakeLinks.instant(started) != null) put(compact, "wakeStartedAt", started);
        }
        return compact;
    }

    static final class Conversation {
        final String id;
        final String machine;
        final int version;
        JSONObject summary = new JSONObject();
        final Rows tail = new Rows("itemId");
        final Rows earlier = new Rows("itemId");
        final Rows requests = new Rows("requestId");
        final Rows backgroundTasks = new Rows("taskId");
        final Rows checklistRuns = new Rows("runId");
        final Rows queuedRuns = new Rows("runId");
        JSONObject codingFailureRun = new JSONObject();
        long streamedRevision;
        boolean hasEarlier, liveProgress;
        boolean resolvingReplacement, replacementShown;
        long before, historyPrependBefore;

        Conversation(String id, String machine, int version) {
            this.id = id;
            this.machine = machine;
            this.version = version;
        }

        void resetTail(JSONObject projection, boolean hasEarlier) {
            JSONObject info = projection.optJSONObject("session");
            if (info != null) summary = info;
            streamedRevision = revisionOf(info);
            // Preserve already visible messages as the server's tail moves forward.
            if (!tail.values.isEmpty() && before != 0) earlier.merge(tail.array());
            tail.clear();
            tail.merge(projection.optJSONArray("items"));
            requests.clear();
            requests.merge(projection.optJSONArray("requests"));
            backgroundTasks.clear();
            backgroundTasks.merge(projection.optJSONArray("backgroundTasks"));
            checklistRuns.clear();
            checklistRuns.forRows(projection.optJSONArray("runs"), row -> checklistRuns.upsert(checklistRun(id, row)));
            replaceQueuedRuns(projection.optJSONArray("runs"));
            codingFailureRun = new JSONObject();
            checklistRuns.forRows(projection.optJSONArray("runs"), this::updateCodingFailureRun);
            long first = firstSeq(projection.optJSONArray("items"));
            if (earlier.values.isEmpty() || before == 0 || (first > 0 && first < before)) {
                before = first;
                this.hasEarlier = hasEarlier;
            }
        }

        void addEarlier(JSONArray items, JSONArray pageRequests, boolean remaining, long expectedBefore) {
            earlier.addMissing(items);
            Rows supplied = new Rows("requestId");
            supplied.merge(pageRequests);
            earlier.forRows(items, item -> {
                String id = CodingRequestOutcome.requestId(this.id, item);
                JSONObject request = supplied.values.get(id);
                if (!requests.values.containsKey(id) && CodingRequestOutcome.project(this.id, item, request) != null)
                    requests.upsert(request);
            });
            long first = firstSeq(items);
            hasEarlier = remaining && first > 0 && first < expectedBefore;
            if (first > 0 && first < expectedBefore) {
                historyPrependBefore = expectedBefore;
                before = first;
            }
        }

        private static long firstSeq(JSONArray items) {
            JSONObject first = items == null ? null : items.optJSONObject(0);
            return first == null ? 0 : first.optLong("seq");
        }

        void apply(JSONObject event) {
            JSONObject state = event.optJSONObject("session");
            if (state != null && !matches(state)) return;
            String eventSession = event.optString("sessionId");
            if (!eventSession.isEmpty() && !id.equals(eventSession)) return;
            if (state != null) {
                summary = state;
                long next = revisionOf(state);
                if (Long.compareUnsigned(next, streamedRevision) > 0) streamedRevision = next;
            }
            try {
                long next = Long.parseUnsignedLong(event.optString("seq", "0"));
                if (Long.compareUnsigned(next, streamedRevision) > 0) streamedRevision = next;
            } catch (NumberFormatException ignored) { }
            JSONObject item = event.optJSONObject("item");
            if (item != null) tail.upsert(item);
            requests.upsert(event.optJSONObject("request"));
            JSONObject run = event.optJSONObject("run");
            checklistRuns.upsert(checklistRun(id, run));
            updateCodingFailureRun(run);
            if (id.equals(event.optString("sessionId")) && (state == null || matches(state))) {
                if (state != null && state.optInt("queuedRunCount") == 0) queuedRuns.clear();
                else updateQueuedRun(run);
            }
            JSONObject task = event.optJSONObject("backgroundTask");
            if (task != null && !task.optString("taskId").isEmpty()) backgroundTasks.upsert(task);
            String target = event.optString("targetItemId");
            String delta = event.optString("textDelta");
            if (item == null && !target.isEmpty() && !delta.isEmpty()) {
                JSONObject previous = tail.values.get(target);
                if (previous == null) previous = earlier.values.get(target);
                if (previous != null) put(previous, "text", previous.optString("text") + delta);
            }
        }

        boolean matches(JSONObject state) {
            return state != null && id.equals(state.optString("sessionId")) && machine.equals(state.optString("machineId"));
        }

        boolean acceptsQueueSend(JSONObject state) {
            if (!matches(state)) return false;
            long observed = revisionOf(summary);
            long seen = Long.compareUnsigned(streamedRevision, observed) > 0 ? streamedRevision : observed;
            return Long.compareUnsigned(revisionOf(state), seen) >= 0;
        }

        void replaceQueuedRuns(JSONArray runs) {
            queuedRuns.clear();
            if (matches(summary)) queuedRuns.forRows(runs, this::updateQueuedRun);
        }

        void updateQueuedRun(JSONObject run) {
            if (run == null || !id.equals(run.optString("sessionId"))) return;
            String runId = run.optString("runId");
            if (runId.isEmpty()) return;
            if ("RUN_STATUS_QUEUED".equals(run.optString("status"))) queuedRuns.upsert(run);
            else queuedRuns.values.remove(runId);
        }

        private void updateCodingFailureRun(JSONObject run) {
            if (run == null || !id.equals(run.optString("sessionId")) || run.optString("runId").isEmpty()) return;
            long ordinal = run.optLong("ordinal"), current = codingFailureRun.optLong("ordinal");
            if (ordinal <= 0 || ordinal < current) return;
            if ("RUN_STATUS_ROLLED_BACK".equals(run.optString("status"))) {
                if (run.optString("runId").equals(codingFailureRun.optString("runId"))) codingFailureRun = new JSONObject();
                return;
            }
            if (ordinal == current && !run.optString("runId").equals(codingFailureRun.optString("runId"))) return;
            codingFailureRun = compactCodingFailureRun(run);
        }

        JSONObject snapshot() {
            ArrayList<JSONObject> ordered = new ArrayList<>(earlier.values.values());
            ordered.removeIf(item -> tail.values.containsKey(item.optString("itemId")));
            ordered.addAll(tail.values.values());
            ordered.sort(Comparator.comparingLong(item -> item.optLong("seq")));
            JSONArray activeRequests = new JSONArray();
            for (JSONObject request : requests.values.values()) {
                if ("RUNTIME_REQUEST_STATUS_PENDING".equals(request.optString("status"))) {
                    activeRequests.put(request);
                }
            }
            JSONObject outcomes = new JSONObject();
            for (JSONObject item : ordered) {
                String anchor = item.optString("itemId");
                String requestId = CodingRequestOutcome.requestId(id, item);
                if (anchor.isEmpty() || requestId.isEmpty()) continue;
                JSONObject outcome = CodingRequestOutcome.project(id, item, requests.values.get(requestId));
                if (outcome != null) put(outcomes, anchor, outcome);
            }
            return fields("session", summary, "items", new JSONArray(ordered),
                    "requests", activeRequests, "requestOutcomes", outcomes,
                    "backgroundTasks", backgroundTasks.array(), "hasEarlierItems", hasEarlier,
                    "earlierCursor", Long.toUnsignedString(before),
                    "historyPrependBefore", Long.toUnsignedString(historyPrependBefore),
                    "liveProgress", liveProgress, "checklistRuns", checklistRuns.array(),
                    "codingFailureRun", codingFailureRun, "queuedRuns", queuedRuns.array());
        }
    }

    static JSONObject compactCodingFailureRun(JSONObject run) {
        JSONObject author = run.optJSONObject("author"), failure = run.optJSONObject("failure");
        return fields("sessionId", run.optString("sessionId"), "runId", run.optString("runId"),
                "ordinal", run.optLong("ordinal"), "status", run.optString("status"),
                "providerSessionId", run.optString("providerSessionId"), "runtimeMode", run.optString("runtimeMode"),
                "interactionMode", run.optString("interactionMode"), "shellShortcut", SessionRetry.shellShortcut(run),
                "modelSelection", run.optJSONObject("modelSelection"),
                "author", author == null ? new JSONObject()
                        : fields("id", author.optString("id"), "kind", author.optString("kind")),
                "failure", failure == null ? new JSONObject()
                        : fields("kind", failure.optString("kind"), "retryable", failure.optBoolean("retryable")));
    }
}
