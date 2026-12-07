package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Reviews the exact conversation and worktree effects before submitting a message rewind. */
final class SessionMessageRewind {
    static final String PREVIEW = "AndroidPreviewMessageRewind";
    static final String APPLY = "AndroidApplyMessageRewind";
    static final String STOP_PREVIEW = "AndroidPreviewMessageRewindStop";
    static final String STOP_REQUEST = "AndroidRequestMessageRewindStop";
    private static final String IDLE = "SESSION_STATUS_IDLE";
    private static final String RUNNING = "SESSION_STATUS_RUNNING";
    private static final String OWNER = "ACTOR_KIND_OWNER";
    private static final String SUPERVISED = "RUNTIME_MODE_SUPERVISED";
    private static final String WORKTREE = "WORKSPACE_WORKTREE";
    private static final int MAX_DRAFT_BYTES = 32 << 10;
    private static final int MAX_REMOVAL_PATHS = 16;
    private static final int MAX_REMOVAL_PATH_BYTES = 300;
    private static final long WAIT_FOR_IDLE_MILLIS = 20_000;
    private static final long UINT32_MAX = 0xffff_ffffL;
    private static final Pattern WORKSPACE_TOKEN = Pattern.compile("[a-f0-9]{64}");

    interface Result { void complete(JSONObject result, String error); }
    interface Rpc { void call(String method, JSONObject request, Result completion); }
    enum Mode {
        CONVERSATION("conversation"), WORKSPACE("workspace"), BOTH("both");

        final String wire;
        Mode(String wire) { this.wire = wire; }
        boolean restoresFiles() { return this != CONVERSATION; }
        boolean rewindsConversation() { return this != WORKSPACE; }
    }
    record Scope(String ownerId, String deviceKeyId, String machineId, String sessionId) {
        boolean matches(Target target) {
            return id(ownerId) && id(deviceKeyId) && target != null && target.valid()
                    && target.machineId().equals(machineId) && target.sessionId().equals(sessionId);
        }
    }
    record Target(String machineId, String sessionId, String itemId, String runId, long itemSeq) {
        boolean valid() {
            return id(machineId) && id(sessionId) && id(itemId) && id(runId) && itemSeq > 0;
        }
        JSONObject packet() {
            return new JSONObject(Map.of("machineId", machineId, "sessionId", sessionId, "itemId", itemId,
                    "runId", runId, "itemSeq", Long.toString(itemSeq)));
        }
        JSONObject packet(Mode mode) {
            return mode == Mode.CONVERSATION ? packet() : field(packet(), "mode", mode.wire);
        }
    }
    record Applied(Scope scope, JSONObject session, String draftText, Mode mode) {
        boolean restoredFilesOnly() { return mode == Mode.WORKSPACE; }
        boolean restoredFiles() { return mode.restoresFiles(); }
    }
    private record FileChanges(long replaced, long restored, long removed, List<String> removedPaths) {
        JSONObject packet() {
            JSONObject counts = new JSONObject(Map.of("replacedFiles", replaced, "restoredFiles", restored, "removedFiles", removed));
            return removedPaths.isEmpty() ? counts : field(counts, "removedPaths", new JSONArray(removedPaths));
        }
    }
    private record Workspace(String checkpoint, String token, long files, long turns, FileChanges changes) {}
    private record Review(Mode mode, Target target, long before, long seq, String tailRun, long tailOrdinal, long later,
                          String draft, Workspace workspace) {}
    private record StopReview(String activeRunId, long activeOrdinal, long seq) {}
    private static final class StopState {
        final AlertDialog window;
        final Scope scope;
        final Target target;
        final JSONObject item;
        final String activeRunId;
        final long initialSeq;
        JSONObject latestSession;
        StopReview review;
        boolean previewReceived, submitted, receiptReceived, waiting;

        StopState(AlertDialog window, Scope scope, Target target, JSONObject item, JSONObject session) {
            this.window = window;
            this.scope = scope;
            this.target = target;
            this.item = item;
            this.activeRunId = text(session, "activeRunId");
            this.initialSeq = revision(session);
            this.latestSession = session;
        }
    }
    private static final class DialogState {
        final AlertDialog window;
        final Scope scope;
        final RadioGroup choices;
        final TextView details;
        final EnumSet<Mode> pending;
        final EnumMap<Mode, RadioButton> buttons = new EnumMap<>(Mode.class);
        final EnumMap<Mode, Review> reviews = new EnumMap<>(Mode.class);
        final EnumMap<Mode, String> errors = new EnumMap<>(Mode.class);
        boolean submitted;
        Mode mode = Mode.CONVERSATION;

        DialogState(AlertDialog window, Scope scope, RadioGroup choices, TextView details, EnumSet<Mode> pending) {
            this.window = window;
            this.scope = scope;
            this.choices = choices;
            this.details = details;
            this.pending = pending;
        }
    }

    private final Activity activity;
    private final HermeshUi ui;
    private final Supplier<Scope> current;
    private final BooleanSupplier conversationAllowed;
    private final Rpc rpc;
    private final Consumer<Applied> applied;
    private final Handler main = new Handler(Looper.getMainLooper());
    private DialogState dialog;
    private StopState stopping;

    SessionMessageRewind(Activity activity, HermeshUi ui, Supplier<Scope> current, Rpc rpc, Consumer<Applied> applied) {
        this(activity, ui, current, () -> true, rpc, applied);
    }

    SessionMessageRewind(Activity activity, HermeshUi ui, Supplier<Scope> current, BooleanSupplier conversationAllowed,
                         Rpc rpc, Consumer<Applied> applied) {
        this.activity = activity;
        this.ui = ui;
        this.current = current;
        this.conversationAllowed = conversationAllowed;
        this.rpc = rpc;
        this.applied = applied;
    }

    static boolean eligible(JSONObject session, JSONObject item) {
        return eligibleTurn(session, item) && IDLE.equals(text(session, "status")) && idle(session)
                && conversationSource(item);
    }

    static boolean mayRestoreFiles(JSONObject session, JSONObject item) {
        return eligibleTurn(session, item) && IDLE.equals(text(session, "status")) && idle(session)
                && workspaceSource(session, item);
    }

    static boolean mayStopBeforeRewind(JSONObject session, JSONObject item, boolean allowConversation) {
        return eligibleTurn(session, item) && RUNNING.equals(text(session, "status"))
                && id(text(session, "activeRunId")) && id(text(session, "activeProviderSessionId"))
                && !session.optBoolean("queueHeld") && noPendingWork(session)
                && revision(session) > 0
                && (workspaceSource(session, item) || allowConversation && conversationSource(item));
    }

    private static boolean conversationSource(JSONObject item) {
        return noItems(item, "attachments") && noItems(item, "quotes") && validDraft(text(item, "text"));
    }

    private static boolean workspaceSource(JSONObject session, JSONObject item) {
        return WORKTREE.equals(text(session.optJSONObject("workspaceStrategy"), "mode"))
                && (validDraft(text(item, "text")) || hasItems(item, "attachments") || hasItems(item, "quotes"));
    }

    private static boolean eligibleTurn(JSONObject session, JSONObject item) {
        if (session == null || !SessionForkFromMessage.messageCandidate(item)) return false;
        String model = text(session.optJSONObject("modelSelection"), "instanceId");
        return target(session, item) != null && "owner".equals(text(session, "createdBy"))
                && OWNER.equals(text(session.optJSONObject("actor"), "kind"))
                && !model.isEmpty() && !"her".equals(model) && !"her".equals(text(session, "agent"))
                && SUPERVISED.equals(text(session, "runtimeMode")) && SUPERVISED.equals(text(session, "effectiveRuntimeMode"));
    }

    private static boolean idle(JSONObject session) {
        return text(session, "activeRunId").isEmpty() && noPendingWork(session);
    }

    private static boolean noPendingWork(JSONObject session) {
        return !session.optBoolean("offlineQueued") && text(session, "pendingRequestId").isEmpty()
                && number(session, "queuedRunCount", 0) == 0 && number(session, "activeBackgroundCount", 0) == 0
                && number(session, "activeDaemonCount", 0) == 0;
    }

    static Target target(JSONObject session, JSONObject item) {
        if (!text(session, "sessionId").equals(text(item, "sessionId"))) return null;
        Target target = new Target(text(session, "machineId"), text(item, "sessionId"), text(item, "itemId"),
                text(item, "runId"), number(item, "seq", -1));
        return target.valid() ? target : null;
    }

    void show(JSONObject session, JSONObject item) {
        Target target = target(session, item);
        Scope scope = current.get();
        if (window() != null || scope == null || !scope.matches(target)) return;
        boolean allowConversation = conversationAllowed.getAsBoolean();
        if (mayStopBeforeRewind(session, item, allowConversation)) {
            showStop(scope, target, item, session);
            return;
        }
        boolean probeConversation = eligible(session, item) && allowConversation;
        boolean probeWorkspace = mayRestoreFiles(session, item);
        if (!probeConversation && !probeWorkspace) return;
        EnumSet<Mode> modes = EnumSet.noneOf(Mode.class);
        if (probeConversation) modes.add(Mode.CONVERSATION);
        if (probeWorkspace) modes.add(Mode.WORKSPACE);
        if (probeConversation && probeWorkspace) modes.add(Mode.BOTH);
        LinearLayout body = ui.column();
        ui.pad(body, 24, 8, 24, 12);
        RadioGroup choices = new RadioGroup(activity);
        choices.setOrientation(RadioGroup.VERTICAL);
        ui.add(body, choices, HermeshUi.MATCH, HermeshUi.WRAP);
        TextView details = ui.text("", 16, HermeshUi.INK, false);
        details.setTag("rewind-details");
        details.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.add(body, details, HermeshUi.MATCH, HermeshUi.WRAP);
        ScrollView scroll = ui.scroll(body);
        scroll.setVerticalScrollBarEnabled(true);
        AlertDialog shown = new AlertDialog.Builder(activity)
                .setTitle(ui.t("Review rewind", "确认回退"))
                .setView(scroll)
                .setNegativeButton(ui.t("Cancel", "取消"), null)
                .setPositiveButton(ui.t("Rewind conversation", "回退对话"), null)
                .create();
        DialogState state = new DialogState(shown, scope, choices, details, EnumSet.copyOf(modes));
        for (Mode mode : modes) {
            RadioButton choice = new RadioButton(activity);
            choice.setId(View.generateViewId());
            choice.setText(modeLabel(mode));
            choice.setMinHeight(ui.dp(48));
            choices.addView(choice, new RadioGroup.LayoutParams(HermeshUi.MATCH, HermeshUi.WRAP));
            choice.setOnClickListener(ignored -> {
                if (!active(state) || state.submitted) return;
                state.mode = mode;
                render(state);
            });
            state.buttons.put(mode, choice);
        }
        dialog = state;
        shown.setOnDismissListener(ignored -> { if (dialog == state) dialog = null; });
        shown.show();
        shown.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(ignored -> submit(state));
        render(state);
        for (Mode mode : modes) {
            if (active(state) && !state.submitted) preview(state, target, mode, text(item, "text"));
        }
    }

    private void showStop(Scope scope, Target target, JSONObject item, JSONObject session) {
        AlertDialog shown = new AlertDialog.Builder(activity)
                .setTitle(ui.t("Stop the running turn?", "停止正在运行的对话轮次？"))
                .setMessage(ui.t("Checking which turn is running…", "正在核对当前运行的轮次…"))
                .setNegativeButton(ui.t("Cancel", "取消"), null)
                .setPositiveButton(ui.t("Stop this run", "停止此次运行"), null)
                .create();
        StopState state = new StopState(shown, scope, target, item, session);
        stopping = state;
        shown.setOnDismissListener(ignored -> { if (stopping == state) stopping = null; });
        shown.show();
        Button stop = shown.getButton(AlertDialog.BUTTON_POSITIVE);
        stop.setEnabled(false);
        stop.setOnClickListener(ignored -> requestStop(state));
        JSONObject request = new JSONObject(Map.of("target", target.packet(), "activeRunId", state.activeRunId));
        rpc.call(STOP_PREVIEW, envelope(scope, request), (reply, error) -> {
            if (!active(state) || state.previewReceived) return;
            state.previewReceived = true;
            StopReview review = error == null ? readStopReview(state, reply) : null;
            if (review == null) {
                stopMessage(state, error != null && (error.contains("unimplemented") || error.contains("needs a newer Hermesh"))
                        ? ui.t("Update Hermesh on the execution machine to stop this turn from a rewind review.",
                                "请更新执行环境上的 Hermesh，以从回退确认中停止此轮运行。")
                        : ui.t("The machine could not verify this running turn. Open a fresh rewind review.",
                                "执行环境未能核实此轮运行。请重新打开回退确认。"));
                return;
            }
            state.review = review;
            if (!sameRunningTurn(state)) {
                stopChanged(state);
                return;
            }
            shown.setMessage(String.format(Locale.getDefault(), ui.t("Stop the current run (turn %d) before reviewing the rewind?",
                    "是否停止当前运行（第 %d 轮），然后再确认回退？"), review.activeOrdinal())
                    + "\n\n" + ui.t("This step only stops the run. It does not rewind the conversation or restore files. You will review any rewind separately.",
                    "此步骤仅停止运行，不回退对话或恢复文件。回退范围需要另行确认。"));
            stop.setEnabled(true);
        });
    }

    private void requestStop(StopState state) {
        Button stop = state.window.getButton(AlertDialog.BUTTON_POSITIVE);
        if (!active(state) || state.submitted || state.review == null || !stop.isEnabled()) return;
        if (!sameRunningTurn(state)) {
            stopChanged(state);
            return;
        }
        state.submitted = true;
        stop.setEnabled(false);
        Button cancel = state.window.getButton(AlertDialog.BUTTON_NEGATIVE);
        cancel.setEnabled(false);
        state.window.setCancelable(false);
        state.window.setCanceledOnTouchOutside(false);
        state.window.setMessage(ui.t("Requesting a stop for the reviewed run…", "正在请求停止已确认的运行…"));
        StopReview review = state.review;
        JSONObject exact = new JSONObject(Map.of("target", state.target.packet(), "activeRunId", review.activeRunId(),
                "activeRunOrdinal", review.activeOrdinal(), "expectedLastEventSeq", Long.toString(review.seq())));
        JSONObject request = new JSONObject(Map.of("review", exact, "commandId", UUID.randomUUID().toString()));
        rpc.call(STOP_REQUEST, envelope(state.scope, request), (reply, error) -> {
            if (!active(state) || state.receiptReceived) return;
            state.receiptReceived = true;
            if (error != null || reply == null || !Boolean.TRUE.equals(reply.opt("stopRequested"))
                    || !review.equals(readStopReview(state, reply.optJSONObject("review")))) {
                stopMessage(state, stale(error) ? ui.t("The run changed before the stop was confirmed. Open a fresh rewind review.",
                                "确认停止前，此轮运行已变化。请重新打开回退确认。")
                        : ui.t("The machine did not confirm the stop request. Check the current run before trying again.",
                                "执行环境未确认停止请求。请检查当前运行后再试。"));
                return;
            }
            state.waiting = true;
            cancel.setText(ui.t("Close", "关闭"));
            cancel.setEnabled(true);
            state.window.setCancelable(true);
            state.window.setMessage(ui.t("Stop requested. Waiting for the session to become idle…", "已请求停止，正在等待会话结束运行…"));
            if (!resumeRewindWhenIdle(state)) {
                main.postDelayed(() -> {
                    if (active(state) && state.waiting) {
                        stopMessage(state, ui.t("The machine has not reported the session idle. Open a fresh rewind review after the run stops.",
                                "执行环境尚未报告会话空闲。请在运行停止后重新打开回退确认。"));
                    }
                }, WAIT_FOR_IDLE_MILLIS);
            }
        });
    }

    void sessionUpdated(JSONObject session) {
        StopState state = stopping;
        if (state == null || !active(state) || !state.target.machineId().equals(text(session, "machineId"))
                || !state.target.sessionId().equals(text(session, "sessionId"))
                || revision(session) <= revision(state.latestSession)) return;
        state.latestSession = session;
        if (state.waiting) resumeRewindWhenIdle(state);
        else if (!state.submitted && state.review != null && !sameRunningTurn(state)) stopChanged(state);
    }

    private boolean sameRunningTurn(StopState state) {
        return state.activeRunId.equals(text(state.latestSession, "activeRunId"))
                && revision(state.latestSession) <= state.review.seq()
                && number(state.latestSession.optJSONObject("progress"), "turnCount", -1) == state.review.activeOrdinal()
                && mayStopBeforeRewind(state.latestSession, state.item, conversationAllowed.getAsBoolean());
    }

    private boolean resumeRewindWhenIdle(StopState state) {
        JSONObject session = state.latestSession;
        if (!active(state) || revision(session) <= state.review.seq()) return false;
        if (!text(session, "activeRunId").isEmpty()) {
            if (state.activeRunId.equals(text(session, "activeRunId"))) return false;
            stopMessage(state, ui.t("A different run is active. Open a fresh rewind review when it finishes.",
                    "另一项运行已开始。请在其结束后重新打开回退确认。"));
            return true;
        }
        if (!IDLE.equals(text(session, "status"))) return false;
        if (!state.target.equals(target(session, state.item))) {
            stopChanged(state);
            return true;
        }
        if (mayRestoreFiles(session, state.item) || eligible(session, state.item) && conversationAllowed.getAsBoolean()) {
            dismiss();
            show(session, state.item);
        } else if (number(session, "queuedRunCount", 0) > 0) {
            stopMessage(state, ui.t("The run stopped. Queued messages are still held. Review the queue before rewinding.",
                    "运行已停止。排队消息仍处于暂停状态，请先处理队列，再回退。"));
        } else {
            stopMessage(state, ui.t("The run stopped. Your session or draft no longer allows a rewind. Open a fresh review when ready.",
                    "运行已停止。当前会话或草稿不允许回退，请准备好后重新打开确认。"));
        }
        return true;
    }

    private void stopChanged(StopState state) {
        stopMessage(state, ui.t("The running turn or session changed. Close this and open a fresh rewind review.",
                "运行轮次或当前会话已变化。请关闭此窗口，重新打开回退确认。"));
    }

    private void stopMessage(StopState state, String message) {
        state.waiting = false;
        state.window.setMessage(message);
        state.window.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
        Button cancel = state.window.getButton(AlertDialog.BUTTON_NEGATIVE);
        cancel.setText(ui.t("Close", "关闭"));
        cancel.setEnabled(true);
        state.window.setCancelable(true);
    }

    private static StopReview readStopReview(StopState state, JSONObject reply) {
        if (reply == null) return null;
        JSONObject exact = reply.optJSONObject("target");
        long ordinal = number(reply, "activeRunOrdinal", -1);
        long seq = number(reply, "expectedLastEventSeq", -1);
        if (exact == null || exact.has("mode") || !matchesTarget(state.target, exact)
                || !state.activeRunId.equals(text(reply, "activeRunId")) || ordinal < 1 || ordinal > UINT32_MAX
                || seq < state.initialSeq || seq < state.target.itemSeq()) return null;
        return new StopReview(state.activeRunId, ordinal, seq);
    }

    private void preview(DialogState state, Target target, Mode mode, String expectedDraft) {
        rpc.call(PREVIEW, envelope(state.scope, target.packet(mode)), (reply, error) -> {
            if (!active(state) || state.submitted || !state.pending.remove(mode)) return;
            Review review = error == null ? readReview(reply, target, mode) : null;
            if (review != null && (!mode.rewindsConversation() || expectedDraft.equals(review.draft()))) {
                state.reviews.put(mode, review);
            }
            if (error != null) state.errors.put(mode, error);
            render(state);
        });
    }

    private static boolean selectable(Review review, boolean allowConversation) {
        return review != null && (allowConversation || !review.mode().rewindsConversation())
                && (!review.mode().restoresFiles() || review.workspace().files() > 0);
    }

    private void render(DialogState state) {
        AlertDialog shown = state.window;
        Button confirm = shown.getButton(AlertDialog.BUTTON_POSITIVE);
        boolean allowConversation = conversationAllowed.getAsBoolean();
        EnumSet<Mode> available = EnumSet.noneOf(Mode.class);
        for (var option : state.buttons.entrySet()) {
            boolean verified = selectable(state.reviews.get(option.getKey()), allowConversation);
            option.getValue().setVisibility(verified ? View.VISIBLE : View.GONE);
            if (verified) available.add(option.getKey());
        }
        boolean hasFileReview = false, changedFiles = false;
        for (Review review : state.reviews.values()) {
            if (!review.mode().restoresFiles()) continue;
            hasFileReview = true;
            changedFiles |= review.workspace().files() > 0;
        }
        boolean noChanges = hasFileReview && !changedFiles;
        String noWorkspaceChanges = ui.t("No workspace files changed since this turn.", "此轮之后没有工作区文件变更。");
        state.choices.setVisibility(available.size() > 1 ? View.VISIBLE : View.GONE);
        if (!available.contains(state.mode) && !available.isEmpty()) state.mode = available.iterator().next();
        Review review = available.contains(state.mode) ? state.reviews.get(state.mode) : null;
        confirm.setEnabled(review != null);
        if (review == null) {
            state.details.setText(!state.pending.isEmpty()
                    ? ui.t("Checking the selected turn…", "正在核对所选对话轮次…")
                    : noChanges ? noWorkspaceChanges
                    : !allowConversation && state.reviews.containsKey(Mode.CONVERSATION)
                            ? ui.t("Keep or clear your existing draft before rewinding the conversation.",
                            "请先保存或清除现有草稿，再回退对话。")
                    : previewError(state.errors.get(Mode.CONVERSATION), state.errors.get(Mode.WORKSPACE)));
            return;
        }
        state.choices.check(state.buttons.get(review.mode()).getId());
        shown.setTitle(available.size() > 1 ? ui.t("Review rewind", "确认回退") : modeLabel(review.mode()));
        state.details.setText(description(review) + (noChanges && !review.mode().restoresFiles() ? "\n\n" + noWorkspaceChanges : ""));
        confirm.setText(switch (review.mode()) {
            case CONVERSATION -> ui.t("Rewind conversation", "回退对话");
            case WORKSPACE -> ui.t("Restore files", "恢复文件");
            case BOTH -> ui.t("Restore files and rewind", "恢复文件并回退");
        });
    }

    private String modeLabel(Mode mode) {
        return switch (mode) {
            case CONVERSATION -> ui.t("Conversation only", "仅回退对话");
            case WORKSPACE -> ui.t("Files only", "仅恢复文件");
            case BOTH -> ui.t("Files and conversation", "文件和对话");
        };
    }

    AlertDialog window() { return dialog != null ? dialog.window : stopping != null ? stopping.window : null; }

    void dismiss() {
        AlertDialog shown = window();
        dialog = null;
        stopping = null;
        if (shown != null) shown.dismiss();
    }

    private boolean active(DialogState state) {
        if (dialog != state || !state.window.isShowing()) return false;
        if (state.scope.equals(current.get())) return true;
        dismiss();
        return false;
    }

    private boolean active(StopState state) {
        if (stopping != state || !state.window.isShowing()) return false;
        if (state.scope.equals(current.get())) return true;
        dismiss();
        return false;
    }

    private void submit(DialogState state) {
        AlertDialog shown = state.window;
        Button confirm = shown.getButton(AlertDialog.BUTTON_POSITIVE);
        if (!active(state) || state.submitted || !confirm.isEnabled()) return;
        Review review = state.reviews.get(state.mode);
        if (!selectable(review, conversationAllowed.getAsBoolean())) {
            render(state);
            return;
        }
        state.submitted = true;
        confirm.setEnabled(false);
        Button cancel = shown.getButton(AlertDialog.BUTTON_NEGATIVE);
        cancel.setEnabled(false);
        state.choices.setVisibility(View.GONE);
        shown.setCancelable(false);
        shown.setCanceledOnTouchOutside(false);
        boolean files = review.mode().restoresFiles();
        state.details.setText(switch (review.mode()) {
            case CONVERSATION -> ui.t("Rewinding the reviewed conversation…", "正在回退已确认的对话…");
            case WORKSPACE -> ui.t("Restoring the reviewed workspace files…", "正在恢复已确认的工作区文件…");
            case BOTH -> ui.t("Restoring the reviewed files and conversation…", "正在恢复已确认的文件和对话…");
        });
        JSONObject body = new JSONObject(Map.of("target", review.target().packet(review.mode()), "commandId", UUID.randomUUID().toString(),
                "beforeRunOrdinal", review.before(), "expectedLastEventSeq", Long.toString(review.seq()),
                "expectedTailRunId", review.tailRun(), "expectedTailOrdinal", review.tailOrdinal()));
        if (files) {
            field(body, "expectedCheckpointId", review.workspace().checkpoint());
            field(body, "expectedWorkspaceToken", review.workspace().token());
            if (review.workspace().changes() != null) {
                field(body, "expectedWorkspaceFileChanges", review.workspace().changes().packet());
            }
        }
        if (review.mode() == Mode.BOTH) field(body, "expectedDraftSha256", draftDigest(review.draft()));
        rpc.call(APPLY, envelope(state.scope, body), (reply, error) -> {
            if (!active(state)) return;
            JSONObject session = error == null ? confirmedSession(review, reply) : null;
            if (session == null) {
                // A timeout or invalid receipt can follow a committed change. Require a new preview.
                state.details.setText(stale(error)
                        ? ui.t("The session or workspace changed. Close this review and check the selected turn again.",
                                "会话或工作区已变化。请关闭此窗口，重新核对所选对话轮次。")
                        : review.mode() == Mode.BOTH
                                ? ui.t("The machine did not confirm the restore. Check the files and conversation before retrying.",
                                "执行环境未确认恢复成功。请检查文件和对话后再试。")
                        : files ? ui.t("The machine did not confirm the restore. Check the workspace files before retrying.",
                                "执行环境未确认恢复成功。请检查工作区文件后再试。")
                        : ui.t("The machine did not confirm the rewind. Check the conversation before retrying.",
                                "执行环境未确认回退成功。请检查对话后再试。"));
                cancel.setText(ui.t("Close", "关闭"));
                cancel.setEnabled(true);
                shown.setCancelable(true);
                return;
            }
            dismiss();
            applied.accept(new Applied(state.scope, session, review.draft(), review.mode()));
        });
    }

    private String description(Review review) {
        Workspace workspace = review.workspace();
        String files = workspace == null ? "" : fileDescription(workspace) + "\n\n";
        String olderPreview = workspace != null && workspace.changes() == null
                ? ui.t("Files added after this turn may be removed. ", "此轮之后新增的文件可能被移除。") : "";
        if (!review.mode().rewindsConversation()) {
            return files + olderPreview + ui.t("The current branch and commit, staged changes, conversation history, and unsent draft are kept.",
                    "当前分支和提交、暂存内容、对话历史和未发送的草稿都会保留。");
        }
        String turns = review.later() == 0
                ? ui.t("This will remove the selected turn from the conversation.",
                        "此操作会移除所选对话轮次。")
                : String.format(Locale.getDefault(), ui.t("This will remove %d turns, including the selected turn.",
                        "此操作会移除 %d 轮对话（包括所选轮次）。"), review.later() + 1);
        String draft = review.draft();
        int end = draft.offsetByCodePoints(0, Math.min(180, draft.codePointCount(0, draft.length())));
        String effects = review.mode() == Mode.BOTH
                ? olderPreview + ui.t("The current branch, commit, and staged changes are kept. The selected message becomes an unsent draft.",
                        "当前分支、提交和暂存内容都会保留。所选消息会恢复为未发送的草稿。")
                : ui.t("Project files stay as they are. The selected message becomes an unsent draft.",
                        "项目文件保持原状。所选消息会恢复为未发送的草稿。");
        return files + turns + "\n\n" + effects
                + "\n\n" + draft.substring(0, end) + (end < draft.length() ? "…" : "");
    }

    private String fileDescription(Workspace workspace) {
        String total = String.format(Locale.getDefault(), ui.t("Restore %d changed workspace files to before this turn.",
                "将 %d 个已变更的工作区文件恢复到此轮对话之前。"), workspace.files());
        FileChanges changes = workspace.changes();
        if (changes == null) return total;
        String breakdown = total + "\n\n" + String.format(Locale.getDefault(), ui.t(
                "Replace existing files: %d\nRestore missing files: %d\nRemove files not in the checkpoint: %d",
                "覆盖现有文件：%d\n恢复缺失文件：%d\n移除检查点中不存在的文件：%d"),
                changes.replaced(), changes.restored(), changes.removed());
        if (changes.removedPaths().isEmpty()) return breakdown;
        StringBuilder details = new StringBuilder(breakdown).append("\n\n")
                .append(ui.t("Files that will be removed:", "将移除以下文件："));
        for (String path : changes.removedPaths()) {
            details.append("\n• \u2066").append(displayPath(path)).append('\u2069');
        }
        return details.toString();
    }

    private static String displayPath(String path) {
        // Keep slash-separated components in order in right-to-left filenames and locales.
        return path.codePoints().anyMatch(code -> {
            byte direction = Character.getDirectionality(code);
            return direction == Character.DIRECTIONALITY_RIGHT_TO_LEFT
                    || direction == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC
                    || direction == Character.DIRECTIONALITY_ARABIC_NUMBER;
        }) ? "\u2068" + path.replace("/", "\u2069/\u2068") + "\u2069" : path;
    }

    private String previewError(String error, String workspaceError) {
        if (error != null && (error.contains("needs a newer Hermesh") || error.contains("unimplemented"))) {
            return ui.t("Update Hermesh on the execution machine to rewind from a message.",
                    "请更新执行环境上的 Hermesh，再从消息回退对话。");
        }
        if (error == null && workspaceError != null && (workspaceError.contains("unimplemented")
                || workspaceError.contains("needs a newer Hermesh"))) {
            return ui.t("Update Hermesh on the execution machine to restore only files.", "请更新执行环境上的 Hermesh，以仅恢复文件。");
        }
        return stale(error) || stale(workspaceError) ? ui.t("The conversation changed. Close this review and check the selected turn again.",
                "对话已变化。请关闭此窗口，重新核对所选对话轮次。")
                : ui.t("This turn could not be verified for rewind.", "无法核实所选轮次能否回退。");
    }

    private static boolean stale(String error) {
        return error != null && (error.contains("trusted workspace changed") || error.contains("failed_precondition"));
    }

    private static JSONObject envelope(Scope scope, JSONObject packet) {
        return new JSONObject(Map.of("ownerId", scope.ownerId(), "deviceKeyId", scope.deviceKeyId(), "request", packet));
    }

    private static JSONObject field(JSONObject object, String key, Object value) {
        try { return object.put(key, value); } catch (JSONException impossible) { throw new IllegalStateException(impossible); }
    }

    private static boolean mode(JSONObject reply, Mode expected) {
        String mode = text(reply, "mode");
        return expected.wire.equals(mode) || expected == Mode.CONVERSATION && reply != null && !reply.has("mode");
    }

    private static Review readReview(JSONObject reply, Target target, Mode mode) {
        if (reply == null) return null;
        JSONObject exact = reply.optJSONObject("target");
        if (!mode(reply, mode) || !mode(exact, mode) || !matchesTarget(target, exact)) return null;
        long before = number(reply, "beforeRunOrdinal", -1);
        long seq = number(reply, "expectedLastEventSeq", -1);
        long tailOrdinal = number(reply, "expectedTailOrdinal", -1);
        long later = number(reply, "laterRunCount", 0); // ProtoJSON omits a zero count.
        String tail = text(reply, "expectedTailRunId");
        String draft = text(reply, "draftText");
        if (before < 1 || tailOrdinal < before || tailOrdinal > UINT32_MAX || later < 0 || later > tailOrdinal - before
                || seq < target.itemSeq() || !id(tail)
                || (later == 0 && (!tail.equals(target.runId()) || tailOrdinal != before))
                || (later > 0 && tail.equals(target.runId()))) return null;
        if (mode.rewindsConversation() ? !validDraft(draft) : reply.has("draftText")) return null;
        if (!mode.restoresFiles()) {
            if (reply.has("checkpointId") || reply.has("workspaceToken")
                    || reply.has("workspaceChangedFiles") || reply.has("workspaceTurnCount")
                    || reply.has("workspaceFileChanges")) return null;
            return new Review(mode, target, before, seq, tail, tailOrdinal, later, draft, null);
        }
        String checkpoint = text(reply, "checkpointId");
        String token = text(reply, "workspaceToken");
        long changedFiles = number(reply, "workspaceChangedFiles", 0);
        long turns = number(reply, "workspaceTurnCount", 0);
        if (!id(checkpoint) || !WORKSPACE_TOKEN.matcher(token).matches()
                || changedFiles < 0 || changedFiles > UINT32_MAX
                || turns < 1 || turns > UINT32_MAX) return null;
        FileChanges changes = null;
        if (reply.has("workspaceFileChanges")) {
            changes = readFileChanges(reply.optJSONObject("workspaceFileChanges"), changedFiles);
            if (changes == null) return null;
        }
        return new Review(mode, target, before, seq, tail, tailOrdinal, later, mode.rewindsConversation() ? draft : null,
                new Workspace(checkpoint, token, changedFiles, turns, changes));
    }

    private static FileChanges readFileChanges(JSONObject changes, long total) {
        if (changes == null) return null;
        long replaced = fileCount(changes, "replacedFiles");
        long restored = fileCount(changes, "restoredFiles");
        long removed = fileCount(changes, "removedFiles");
        int known = (changes.has("replacedFiles") ? 1 : 0) + (changes.has("restoredFiles") ? 1 : 0)
                + (changes.has("removedFiles") ? 1 : 0) + (changes.has("removedPaths") ? 1 : 0);
        if (changes.length() != known || replaced < 0 || restored < 0 || removed < 0
                || replaced > UINT32_MAX || restored > UINT32_MAX || removed > MAX_REMOVAL_PATHS
                || replaced + restored + removed != total) return null;
        List<String> paths = readRemovalPaths(changes, removed);
        return paths == null ? null : new FileChanges(replaced, restored, removed, paths);
    }

    private static List<String> readRemovalPaths(JSONObject changes, long count) {
        if (!changes.has("removedPaths")) return count == 0 ? List.of() : null;
        JSONArray raw = changes.optJSONArray("removedPaths");
        if (raw == null || raw.length() != count) return null;
        List<String> paths = new ArrayList<>();
        String previous = null;
        for (int i = 0; i < raw.length(); i++) {
            if (!(raw.opt(i) instanceof String path) || !safeRemovalPath(path)
                    || previous != null && !pathBefore(previous, path)) return null;
            paths.add(path);
            previous = path;
        }
        return List.copyOf(paths);
    }

    private static boolean pathBefore(String left, String right) {
        // Code point order matches Go's raw UTF-8 order for valid paths, including astral names.
        for (int i = 0, j = 0; i < left.length() && j < right.length();) {
            int a = left.codePointAt(i), b = right.codePointAt(j);
            if (a != b) return a < b;
            i += Character.charCount(a);
            j += Character.charCount(b);
        }
        return left.length() < right.length();
    }

    private static boolean safeRemovalPath(String path) {
        if (path.isEmpty() || path.length() > MAX_REMOVAL_PATH_BYTES || path.indexOf('\\') >= 0
                || path.indexOf(':') >= 0 || path.indexOf('"') >= 0
                || path.getBytes(StandardCharsets.UTF_8).length > MAX_REMOVAL_PATH_BYTES) return false;
        for (String part : path.split("/", -1)) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part) || ".git".equalsIgnoreCase(part)
                    || edgeSpace(part.codePointAt(0)) || edgeSpace(part.codePointBefore(part.length()))) return false;
            for (int i = 0; i < part.length();) {
                int code = part.codePointAt(i);
                int type = Character.getType(code);
                if (type == Character.CONTROL || type == Character.FORMAT || type == Character.SURROGATE
                        || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR) return false;
                i += Character.charCount(code);
            }
        }
        return true;
    }

    private static boolean edgeSpace(int code) {
        return Character.isWhitespace(code) || Character.isSpaceChar(code);
    }

    private static long fileCount(JSONObject obj, String key) {
        if (!obj.has(key)) return 0; // ProtoJSON omits categories with no affected files.
        Object count = obj.opt(key);
        return count instanceof Integer || count instanceof Long ? ((Number) count).longValue() : -1;
    }

    private static boolean matchesTarget(Target target, JSONObject exact) {
        return target.machineId().equals(text(exact, "machineId")) && target.sessionId().equals(text(exact, "sessionId"))
                && target.itemId().equals(text(exact, "itemId")) && target.runId().equals(text(exact, "runId"))
                && target.itemSeq() == number(exact, "itemSeq", -1);
    }

    private static long revision(JSONObject session) {
        return session == null ? -1 : number(session.optJSONObject("progress"), "lastEventSeq", -1);
    }

    private static JSONObject confirmedSession(Review review, JSONObject reply) {
        if (reply == null || !review.equals(readReview(reply.optJSONObject("review"), review.target(), review.mode()))) return null;
        JSONObject session = reply.optJSONObject("session");
        JSONObject progress = session == null ? null : session.optJSONObject("progress");
        JSONObject strategy = session == null ? null : session.optJSONObject("workspaceStrategy");
        long turns = review.mode().rewindsConversation() ? review.before() - 1 : review.workspace().turns();
        return review.target().machineId().equals(text(session, "machineId"))
                && review.target().sessionId().equals(text(session, "sessionId"))
                && IDLE.equals(text(session, "status")) && idle(session)
                && (!review.mode().restoresFiles() || WORKTREE.equals(text(strategy, "mode"))
                && !text(strategy, "worktreePath").isEmpty())
                && number(progress, "turnCount", 0) == turns
                && number(progress, "lastEventSeq", -1) > review.seq() ? session : null;
    }

    private static boolean validDraft(String draft) {
        String trimmed = draft.trim();
        return !trimmed.isEmpty() && !trimmed.startsWith("!") && draft.length() <= MAX_DRAFT_BYTES
                && draft.getBytes(StandardCharsets.UTF_8).length <= MAX_DRAFT_BYTES;
    }

    private static String draftDigest(String draft) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(draft.getBytes(StandardCharsets.UTF_8));
            StringBuilder encoded = new StringBuilder(hash.length * 2);
            for (byte value : hash) {
                encoded.append(Character.forDigit((value & 0xf0) >>> 4, 16));
                encoded.append(Character.forDigit(value & 0x0f, 16));
            }
            return encoded.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static boolean id(String value) {
        return value != null && !value.isEmpty() && value.length() <= 128;
    }

    private static boolean noItems(JSONObject obj, String key) {
        Object value = obj.opt(key);
        return value == null || value instanceof JSONArray array && array.length() == 0;
    }

    private static boolean hasItems(JSONObject obj, String key) {
        JSONArray array = obj.optJSONArray(key);
        return array != null && array.length() > 0;
    }

    private static String text(JSONObject obj, String key) {
        return obj != null && obj.opt(key) instanceof String value ? value : "";
    }

    private static long number(JSONObject obj, String key, long missing) {
        if (obj == null || !obj.has(key)) return missing;
        Object value = obj.opt(key);
        if (value instanceof Integer || value instanceof Long) return ((Number) value).longValue();
        // uint64 fields use decimal strings; never coerce floating-point input through JSONObject.
        if (!(value instanceof String digits) || digits.isEmpty() || digits.length() > 19) return -1;
        for (int i = 0; i < digits.length(); i++) if (digits.charAt(i) < '0' || digits.charAt(i) > '9') return -1;
        try { return Long.parseLong(digits); } catch (NumberFormatException ignored) { return -1; }
    }
}
