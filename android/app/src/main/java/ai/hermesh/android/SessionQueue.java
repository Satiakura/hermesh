package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

/** Manages turns that haven't started, including messages held in this device's outbox. */
final class SessionQueue implements AutoCloseable {
    private static final String SERVICE = "/hermesh.session.v1.SessionService/";
    private static final String FEATURE = "sessionQueue";
    private static final String OFFLINE = "offline_";
    enum Operation { EDIT, REORDER, CANCEL, PROMOTE_TO_STEER, RESUME_QUEUE }

    record Entry(String id, String text, JSONArray attachments, JSONArray quotes, String sender, boolean own,
                 boolean offline, double order, String options) {}
    record Pending(String method, String summary, String error) {}
    record Snapshot(JSONObject session, List<Entry> runs, List<Pending> pending, JSONArray items, boolean cached) {
        boolean paused() { return session.optBoolean("queueHeld"); }
        boolean archived() { return "SESSION_STATUS_ARCHIVED".equals(session.optString("status")); }
    }

    private final Activity activity;
    private final HermeshUi ui;
    private final BiConsumer<String, String> errors;
    private final Runnable changed;
    private final QueueRpc transport;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private Sheet current;
    private OpenAttachment openAttachment;
    private BiConsumer<SessionQueueInline.Scope, JSONObject> inlineChanged;
    private boolean closed;

    interface OpenAttachment { void open(String session, String machine, JSONObject reference); }
    interface QueueRpc { JSONObject call(String method, JSONObject request, int timeout) throws Exception; }

    SessionQueue(Activity activity, HermeshUi ui, BiConsumer<String, String> onError, Runnable onChanged) {
        this(activity, ui, onError, onChanged, SessionQueue::rpc);
    }

    SessionQueue(Activity activity, HermeshUi ui, BiConsumer<String, String> onError, Runnable onChanged, QueueRpc transport) {
        this.activity = activity;
        this.ui = ui;
        errors = onError;
        changed = onChanged;
        this.transport = transport;
    }

    void setAttachmentOpener(OpenAttachment opener) { openAttachment = opener; }
    void setInlineChangeListener(BiConsumer<SessionQueueInline.Scope, JSONObject> listener) { inlineChanged = listener; }

    void show(String sessionId, String machineId) {
        if (closed || activity.isFinishing() || activity.isDestroyed() || sessionId.isEmpty()) return;
        if (current != null && current.sessionId.equals(sessionId) && current.machineId.equals(machineId)) return;
        open(new Sheet(sessionId, machineId, null, "", () -> true, () -> true));
    }

    void showInline(SessionQueueInline.Scope scope, String focus, BooleanSupplier stillCurrent, BooleanSupplier stillLive) {
        if (closed || activity.isFinishing() || activity.isDestroyed() || !scope.valid() || !stillCurrent.getAsBoolean()) return;
        open(new Sheet(scope.session(), scope.machine(), scope, focus, stillCurrent, stillLive));
    }

    private void open(Sheet sheet) {
        dismiss();
        current = sheet;
        sheet.open();
    }

    /** A session change from the existing Watch/SubscribeSession pipeline, not an extra stream. */
    void update(JSONObject session) {
        if (current == null || session == null || !current.sessionId.equals(session.optString("sessionId"))
                || !current.machineId.equals(session.optString("machineId"))) return;
        if (!current.stillCurrent.getAsBoolean()) {
            dismiss();
            return;
        }
        if ("SESSION_STATUS_ARCHIVED".equals(session.optString("status"))) {
            dismiss();
            return;
        }
        if (current.scope == null) current.update(session);
        else current.draw();
    }

    void dismiss() {
        Sheet sheet = current;
        if (sheet != null) {
            sheet.dismissed = true;
            sheet.dialog.dismiss();
        }
    }

    void dismissInline() {
        if (current != null && current.scope != null) dismiss();
    }

    @Override public void close() {
        closed = true;
        dismiss();
        worker.shutdownNow();
    }

    private final class Sheet {
        final String sessionId;
        final String machineId;
        final SessionQueueInline.Scope scope;
        final BooleanSupplier stillCurrent;
        final BooleanSupplier stillLive;
        final LinearLayout body = ui.column();
        final Runnable reload = this::load;
        AlertDialog dialog;
        AlertDialog actionDialog;
        Snapshot data;
        boolean busy;
        boolean batchRunning;
        boolean needsReload;
        volatile boolean dismissed;
        volatile boolean stopBatch;
        String revision = "";
        String error = "";
        String batchFeedback = "";
        int batchFeedbackColor = MUTED;
        String focus;

        Sheet(String sessionId, String machineId, SessionQueueInline.Scope scope, String focus,
              BooleanSupplier stillCurrent, BooleanSupplier stillLive) {
            this.sessionId = sessionId;
            this.machineId = machineId;
            this.scope = scope;
            this.focus = focus;
            this.stillCurrent = stillCurrent;
            this.stillLive = stillLive;
        }

        void open() {
            ui.pad(body, 16, 12, 16, 8);
            ScrollView scroll = ui.scroll(body);
            // Bound the body so nested editing and long queues do not obscure dialog actions.
            LinearLayout container = ui.column();
            int screenDp = activity.getResources().getConfiguration().screenHeightDp;
            ui.add(container, scroll, MATCH, Math.min(480, Math.max(140, screenDp - 180)));
            dialog = new AlertDialog.Builder(activity).setTitle(t("Queued messages", "排队中的消息"))
                    .setView(container)
                    .setNeutralButton(t("Refresh", "刷新"), null)
                    .setPositiveButton(android.R.string.ok, null).create();
            dialog.setOnDismissListener(d -> {
                dismissed = true;
                main.removeCallbacks(reload);
                if (actionDialog != null) actionDialog.dismiss();
                if (current == this) current = null;
            });
            dialog.show();
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
                if (!batchRunning) load();
                else {
                    stopBatch = true;
                    draw();
                }
            });
            load();
        }

        boolean alive() {
            return !closed && !dismissed && current == this && dialog != null && dialog.isShowing()
                    && stillCurrent.getAsBoolean()
                    && !activity.isFinishing() && !activity.isDestroyed();
        }

        boolean canManage(Entry entry) {
            return scope == null || !SessionSendMenu.shellDraft(entry.text())
                    && (entry.offline() || !data.cached() && stillLive.getAsBoolean());
        }

        boolean liveQueue() { return !data.cached() && (scope == null || stillLive.getAsBoolean()); }

        void update(JSONObject session) {
            JSONObject progress = session.optJSONObject("progress");
            boolean queued = session.optInt("queuedRunCount") > 0
                    || data != null && !data.runs().isEmpty();
            String next = session.optInt("queuedRunCount") + ":" + session.optBoolean("queueHeld") + ":"
                    + session.optBoolean("offlineQueued") + ":" + session.optString("activeRunId") + ":"
                    + session.optString("status") + ":" + (queued && progress != null ? progress.optString("lastEventSeq") : "");
            if (revision.equals(next)) return;
            revision = next;
            needsReload = true;
            scheduleReload();
        }

        void scheduleReload() {
            if (alive() && !busy && actionDialog == null && needsReload && !main.hasCallbacks(reload))
                main.postDelayed(reload, 1000);
        }

        void load() {
            if (!alive()) return;
            if (busy || actionDialog != null) {
                needsReload = true;
                return;
            }
            main.removeCallbacks(reload);
            needsReload = false;
            busy = true;
            error = "";
            draw();
            worker.execute(() -> {
                JSONObject projection = null;
                JSONArray outbox = null;
                boolean cached = true;
                String failure = "";
                try {
                    JSONObject response = queueCall("GetSession", target(sessionId, machineId)
                            .put("compact", true).put("itemLimit", 80), 12_000);
                    projection = response.optJSONObject("projection");
                    cached = response.optBoolean("fromCache");
                    if (scope != null && (projection == null || !scope.matches(projection.optJSONObject("session"))))
                        projection = null;
                    if (projection == null) failure = t("The session queue is not available.", "无法读取此会话的队列。");
                } catch (Exception | LinkageError e) {
                    failure = message(e);
                }
                try {
                    if (scope == null)
                        outbox = rows(transport.call("ListOutbox", new JSONObject().put("machineId", machineId), 4000), "entries");
                } catch (Exception | LinkageError e) {
                    if (failure.isEmpty()) failure = message(e);
                }
                Snapshot next = projection == null && outbox == null ? null : read(projection, outbox, sessionId, cached);
                String problem = failure;
                main.post(() -> {
                    if (!alive()) return;
                    busy = false;
                    if (next != null) data = next;
                    error = problem;
                    String requested = focus;
                    focus = "";
                    int selected = -1;
                    if (!requested.isEmpty() && data != null && !data.archived() && error.isEmpty()) {
                        for (int i = 0; i < data.runs().size(); i++) {
                            if (requested.equals(data.runs().get(i).id()) && canManage(data.runs().get(i))) {
                                selected = i;
                                break;
                            }
                        }
                        if (selected < 0) error = t("The selected queued message changed. Refresh the queue before trying again.",
                                "所选排队消息已变化，请刷新队列后重试。");
                    }
                    draw();
                    scheduleReload();
                    if (selected >= 0) actions(selected);
                });
            });
        }

        void draw() {
            body.removeAllViews();
            dialog.setCancelable(!batchRunning);
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(!batchRunning);
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setText(batchRunning ? t("Stop batch", "停止批处理") : t("Refresh", "刷新"));
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setEnabled(batchRunning ? !stopBatch : !busy);
            if (busy) note(batchRunning ? (stopBatch ? t("Stopping after the current check…", "将在当前核对结束后停止…")
                    : t("Checking and updating the queue…", "正在核对并更新队列…"))
                    : t("Updating queue…", "正在更新队列…"), MUTED);
            if (!batchFeedback.isEmpty()) note(batchFeedback, batchFeedbackColor);
            if (!error.isEmpty()) note(error, RED);
            if (data == null) return;
            if (data.paused()) note(t("Queue paused", "队列已暂停"), AMBER);
            if (scope != null && (data.cached() || !stillLive.getAsBoolean())) {
                note(t("Showing last synced queue. Reconnect to change messages on the computer.",
                        "正在显示上次同步的队列。重新连接后，才可修改电脑上的消息。"), MUTED);
            } else if (data.cached()) {
                note(t("Showing available offline data; some changes may wait for the machine to reconnect.",
                        "正在显示可用的离线数据；部分修改将在机器重新连接后生效。"), MUTED);
            }
            if (data.runs().isEmpty() && data.pending().isEmpty() && error.isEmpty())
                note(t("There are no queued turns.", "没有排队中的轮次。"), MUTED);
            for (int index = 0; index < data.runs().size(); index++) {
                Entry entry = data.runs().get(index);
                LinearLayout card = ui.card(SURFACE, FAINT, 12);
                ui.add(card, ui.eyebrow(t("Next #", "队列编号 #") + (index + 1), MUTED), MATCH, WRAP);
                ui.space(card, 7);
                if (!entry.own()) {
                    String sender = entry.sender().isEmpty() ? t("Another agent", "其他代理") : entry.sender();
                    ui.add(card, ui.text(t("Message from ", "消息来源：") + sender, 12, MUTED, true),
                            MATCH, WRAP);
                    ui.space(card, 4);
                }
                if (!entry.text().isEmpty()) {
                    TextView prompt = ui.text(entry.text(), 15, INK, false);
                    prompt.setTextIsSelectable(true);
                    ui.add(card, prompt, MATCH, WRAP);
                }
                addQuotes(card, entry.quotes());
                for (int i = 0; i < entry.attachments().length(); i++) {
                    JSONObject attachment = entry.attachments().optJSONObject(i);
                    if (attachment == null) continue;
                    ui.space(card, 5);
                    String name = t("Attachment: ", "附件：") + attachment.optString("name", t("Unnamed", "未命名"));
                    TextView file = openAttachment == null || attachment.optString("blobSha256").isEmpty()
                            ? ui.text(name, 13, MUTED, false) : ui.action(name, false,
                            () -> openAttachment.open(sessionId, machineId, attachment));
                    file.setEnabled(!busy);
                    ui.add(card, file, MATCH, WRAP);
                }
                if (entry.offline()) {
                    ui.space(card, 5);
                    ui.add(card, ui.text(t("Waiting on this device", "暂存于此设备"), 12, AMBER, false), MATCH, WRAP);
                }
                if (!data.archived() && error.isEmpty() && canManage(entry)) {
                    ui.space(card, 6);
                    int at = index;
                    TextView options = ui.action(t("Message actions", "消息操作"), false, () -> actions(at));
                    options.setEnabled(!busy);
                    ui.add(card, options, MATCH, WRAP);
                }
                ui.add(body, card, MATCH, WRAP);
                ui.space(body, 8);
            }
            if (data.runs().size() >= 2 && !data.archived() && error.isEmpty()
                    && (scope == null || liveQueue() && data.runs().stream().noneMatch(Entry::offline)
                    && data.runs().stream().allMatch(this::canManage))) addBatchActions();
            if (data.paused() && !data.archived() && !data.runs().isEmpty() && error.isEmpty()
                    && (scope == null || liveQueue() && canManage(data.runs().get(0)))) {
                TextView resume = ui.action(t("Resume queue", "继续队列"), true, () -> confirm(
                        t("Resume queue?", "继续队列？"),
                        t("The next queued turn may start as soon as the machine is available.",
                                "机器可用时，下一条排队消息可能立即开始执行。"),
                        t("Resume", "继续"), () -> mutate(Operation.RESUME_QUEUE, "", "", null, null)));
                resume.setEnabled(!busy);
                ui.add(body, resume, MATCH, WRAP);
                ui.space(body, 8);
            }
            if (!data.pending().isEmpty()) {
                ui.add(body, ui.eyebrow(t("Waiting to sync from this device", "等待此设备同步"), MUTED), MATCH, WRAP);
                for (Pending pending : data.pending()) {
                    ui.space(body, 8);
                    note(pendingLabel(pending.method()) + (pending.summary().isEmpty() ? "" : "\n" + pending.summary()), INK);
                    if (!pending.error().isEmpty()) note(pending.error(), AMBER);
                }
            }
        }

        void addQuotes(LinearLayout card, JSONArray quotes) {
            for (int i = 0; i < Math.min(quotes.length(), 2); i++) {
                JSONObject quote = quotes.optJSONObject(i);
                if (quote == null || quote.optString("text").isEmpty()) continue;
                ui.space(card, 5);
                String title = quote.optBoolean("mark") ? t("Mark", "标记") : t("Quote", "引用");
                TextView text = ui.text(title + ": “" + quote.optString("text") + "”", 13, BLUE_INK, true);
                ui.limit(text, 3);
                ui.add(card, text, MATCH, WRAP);
                if (!quote.optString("note").isEmpty()) {
                    TextView note = ui.text(quote.optString("note"), 13, INK, false);
                    ui.limit(note, 3);
                    ui.add(card, note, MATCH, WRAP);
                }
            }
            if (quotes.length() > 2) ui.add(card,
                    ui.text(t("More quotes or marks: ", "更多引用或标记：") + (quotes.length() - 2), 13, MUTED, false), MATCH, WRAP);
        }

        void addBatchActions() {
            SessionQueueBatch.Block merge = addBatchAction(SessionQueueBatch.Action.MERGE,
                    t("Merge into one", "合并为一条"), false);
            SessionQueueBatch.Block steer = data.paused() ? SessionQueueBatch.Block.PAUSED
                    : addBatchAction(SessionQueueBatch.Action.STEER_ALL, t("Steer all", "全部引导"), true);
            explainBatchBlock(merge);
            if (steer != merge) explainBatchBlock(steer);
        }

        SessionQueueBatch.Block addBatchAction(SessionQueueBatch.Action action, String text, boolean primary) {
            SessionQueueBatch.Block blocked = SessionQueueBatch.blocked(data, action);
            if (blocked == SessionQueueBatch.Block.NONE) {
                TextView button = ui.action(text, primary, () -> confirmBatch(action));
                button.setEnabled(!busy);
                ui.add(body, button, MATCH, WRAP);
                ui.space(body, 8);
            }
            return blocked;
        }

        void explainBatchBlock(SessionQueueBatch.Block blocked) {
            String hint = switch (blocked) {
                case QUOTES -> t("Messages with quotes or marks can’t be combined. Manage them individually.",
                        "无法合并含引用或标记的消息，请逐条处理。");
                case COMMAND -> t("Messages with a shell shortcut must be handled individually.",
                        "含 Shell 快捷命令的消息须逐条处理。");
                case ATTACHMENTS -> t("Some attachments can’t be carried into a merged message.",
                        "合并无法保留部分附件。");
                case OFFLINE -> t("Bulk actions for the machine’s queue need a current connection.",
                        "机器队列的批量操作需要连接机器。");
                default -> "";
            };
            if (!hint.isEmpty()) note(hint, MUTED);
        }

        void confirmBatch(SessionQueueBatch.Action action) {
            if (!alive() || busy || data == null) return;
            SessionQueueBatch.Plan plan = SessionQueueBatch.plan(data, action);
            if (plan == null) return;
            boolean merging = action == SessionQueueBatch.Action.MERGE;
            boolean combines = plan.steps().get(0).operation() == Operation.EDIT;
            String details = combines ? t("The combined text and attachments will stay in the first message and use its settings. The other messages will be removed.",
                    "合并后的文字和附件保留在第一条消息中，沿用其设置。其余消息将从队列中移除。") : "";
            if (!merging) {
                if (!details.isEmpty()) details += "\n\n";
                details += t("This may interrupt the current turn or close a pending request.",
                        "这可能中断当前轮次或关闭待处理请求。");
            }
            confirm(merging ? t("Merge these queued messages?", "合并这些排队消息？")
                            : t("Steer all queued messages?", "引导全部排队消息？"), details,
                    merging ? t("Merge", "合并") : t("Steer all", "全部引导"), () -> runBatch(action, plan));
        }

        void runBatch(SessionQueueBatch.Action action, SessionQueueBatch.Plan plan) {
            if (!alive() || busy) return;
            busy = batchRunning = true;
            stopBatch = false;
            batchFeedback = error = "";
            draw();
            worker.execute(() -> {
                boolean hostQueue = plan.snapshot().runs().stream().anyMatch(entry -> !entry.offline());
                SessionQueueBatch.Result result = SessionQueueBatch.execute(plan, this::freshSnapshot, step -> {
                    requireActive(hostQueue);
                    JSONObject response = queueCall("ManageQueue", request(sessionId, machineId, step.operation(), step.runId(), "",
                            step.text(), step.attachments()), 15_000);
                    publishInline(response);
                }, () -> !stopBatch && active(hostQueue));
                main.post(() -> {
                    if (!alive()) return;
                    busy = batchRunning = false;
                    batchFeedbackColor = result.outcome() == SessionQueueBatch.Outcome.COMPLETE ? GREEN : AMBER;
                    batchFeedback = switch (result.outcome()) {
                        case COMPLETE -> action == SessionQueueBatch.Action.MERGE
                                ? t("Merged into one message.", "已合并为一条消息。")
                                : t("The selected messages were promoted from the queue.", "已将所选消息从队列中提升。");
                        case QUEUE_CHANGED -> t("The queue changed before the batch started. Review it and try again.",
                                "批处理开始前队列已有变化，请核对后再试。");
                        case UNCONFIRMED, STOPPED -> t("Verified ", "已核实 ")
                                + result.verified() + "/" + plan.steps().size()
                                + t(" queue changes. The batch stopped. Review the queue before retrying.",
                                        " 项队列修改。批处理已停止，请核对队列后再试。");
                    };
                    if (!result.detail().isEmpty()) batchFeedback += "\n" + result.detail();
                    if (changed != null) changed.run();
                    draw();
                    load();
                });
            });
        }

        void actions(int at) {
            if (busy || !alive() || data == null || at < 0 || at >= data.runs().size()) return;
            Entry run = data.runs().get(at);
            if (!canManage(run)) return;
            List<String> choices = new ArrayList<>();
            List<Runnable> actions = new ArrayList<>();
            if (run.own()) {
                choices.add(t("Edit", "编辑"));
                actions.add(() -> edit(run));
            }
            if ((scope == null || !run.offline()) && at > 0) {
                Entry previous = data.runs().get(at - 1);
                if (sameQueue(previous, run)) {
                    choices.add(t("Move up", "上移"));
                    actions.add(() -> mutate(Operation.REORDER, run.id(), previous.id(), null, null));
                }
            }
            if ((scope == null || !run.offline()) && at + 1 < data.runs().size()) {
                Entry next = data.runs().get(at + 1);
                if (sameQueue(next, run)) {
                    choices.add(t("Move down", "下移"));
                    actions.add(() -> mutate(Operation.REORDER, next.id(), run.id(), null, null));
                }
            }
            if (liveQueue() && !run.offline()) {
                choices.add(t("Send now / steer", "立即发送／引导"));
                actions.add(() -> confirm(t("Send this queued message now?", "立即发送这条排队消息？"),
                        t("This may interrupt the current turn or close a pending request so this message can go first.",
                                "这可能中断当前轮次或关闭待处理请求，让这条消息优先发送。"),
                        t("Send now", "立即发送"), () -> mutate(Operation.PROMOTE_TO_STEER, run.id(), "", null, null)));
            }
            choices.add(t("Withdraw", "撤回"));
            actions.add(() -> confirm(t("Withdraw this queued message?", "撤回这条排队消息？"),
                    scope != null && run.offline()
                            ? t("This removes the copy waiting on this device. A message the computer already accepted cannot be recalled.",
                            "这会移除此设备的待发副本。电脑已接收的消息无法撤回。")
                            : t("The queued message and its attachments will be removed from the queue.",
                            "消息及其附件会从队列中移除。"),
                    t("Withdraw", "撤回"), () -> mutate(Operation.CANCEL, run.id(), "", null, null)));
            track(new AlertDialog.Builder(activity).setTitle(t("Message actions", "消息操作"))
                    .setItems(choices.toArray(new String[0]), (d, selected) -> {
                        d.dismiss();
                        actions.get(selected).run();
                    }).setNegativeButton(android.R.string.cancel, null).create());
        }

        void edit(Entry run) {
            if (!alive() || !canManage(run)) return;
            EditText input = ui.input(t("Message for the next turn", "下一轮消息"), true);
            input.setText(run.text());
            input.setSelection(input.length());
            LinearLayout container = ui.column();
            ui.pad(container, 20, 8, 20, 0);
            ui.add(container, input, MATCH, WRAP);
            AlertDialog editor = new AlertDialog.Builder(activity).setTitle(t("Edit queued message", "编辑排队消息"))
                    .setView(container).setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(t("Save", "保存"), (d, which) -> mutate(Operation.EDIT, run.id(), "",
                            input.getText().toString(), run.attachments())).create();
            track(editor);
            View save = editor.getButton(AlertDialog.BUTTON_POSITIVE);
            save.setEnabled(false);
            input.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                    String value = s.toString();
                    save.setEnabled(!value.equals(run.text()) && (!value.trim().isEmpty() || run.attachments().length() > 0));
                }
                @Override public void afterTextChanged(Editable s) {}
            });
        }

        void confirm(String title, String message, String action, Runnable confirmed) {
            track(new AlertDialog.Builder(activity).setTitle(title).setMessage(message)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(action, (d, which) -> confirmed.run()).create());
        }

        void track(AlertDialog child) {
            actionDialog = child;
            child.setOnDismissListener(d -> {
                if (actionDialog == child) actionDialog = null;
                scheduleReload();
            });
            child.show();
        }

        void mutate(Operation operation, String run, String before, String text, JSONArray attachments) {
            if (busy || !alive() || data == null || data.archived()) return;
            Snapshot expected = data;
            Entry source = entry(expected, run);
            boolean hostQueue = source == null || !source.offline();
            if (scope != null && (run.isEmpty() ? !liveQueue() : source == null || !canManage(source))) return;
            busy = true;
            error = "";
            draw();
            worker.execute(() -> {
                String failure = "";
                JSONObject response = null;
                try {
                    requireActive(hostQueue);
                    if (scope != null && !stillQueued(expected, freshSnapshot(), operation, run, before)) {
                        throw new IllegalStateException(t("The queued message or its session changed. Refresh and try again.",
                                "排队中的消息或会话已变化，请刷新后重试。"));
                    }
                    requireActive(hostQueue);
                    response = queueCall("ManageQueue", request(sessionId, machineId, operation, run, before, text, attachments), 15_000);
                } catch (Exception | LinkageError e) {
                    failure = message(e);
                }
                String problem = failure;
                JSONObject acknowledged = response;
                main.post(() -> {
                    if (!alive()) return;
                    busy = false;
                    if (!problem.isEmpty()) {
                        error = problem;
                        draw();
                        if (errors != null) errors.accept(FEATURE, problem);
                        return;
                    }
                    if (scope != null && (acknowledged == null || !scope.matches(acknowledged.optJSONObject("session")))) {
                        error = t("The queue response could not be verified. Refresh the queue.", "无法核验队列响应，请刷新队列。");
                        draw();
                        return;
                    }
                    data = reconcile(data, acknowledged, sessionId);
                    if (scope != null && inlineChanged != null) inlineChanged.accept(scope, acknowledged);
                    if (changed != null) changed.run();
                    load();
                });
            });
        }

        Snapshot freshSnapshot() throws Exception {
                JSONObject response = queueCall("GetSession", target(sessionId, machineId)
                    .put("compact", true).put("itemLimit", 80), 12_000);
            JSONObject projection = response.optJSONObject("projection");
            if (scope != null && (projection == null || !scope.matches(projection.optJSONObject("session")))) {
                throw new IllegalStateException(t("The selected session changed.", "所选会话已变化。"));
            }
            return read(projection, null, sessionId, response.optBoolean("fromCache"));
        }

        private JSONObject queueCall(String method, JSONObject request, int timeout) throws Exception {
            if (scope == null) return transport.call(method, request, timeout);
            requireActive(false);
            String alias = "ManageQueue".equals(method) ? "ManageQueueInlineScoped" : "GetSessionQueueInlineScoped";
            return transport.call(alias, new JSONObject().put("ownerId", scope.owner())
                    .put("deviceKeyId", scope.device()).put("request", request), timeout);
        }

        private boolean active(boolean hostQueue) {
            return !dismissed && !Thread.currentThread().isInterrupted()
                    && (scope == null || stillCurrent.getAsBoolean() && (!hostQueue || stillLive.getAsBoolean()));
        }

        private void requireActive(boolean hostQueue) {
            if (!active(hostQueue)) throw new IllegalStateException(t("The selected session or connection changed.", "所选会话或连接已变化。"));
        }

        private void publishInline(JSONObject response) {
            if (scope != null && inlineChanged != null && response != null && scope.matches(response.optJSONObject("session"))) {
                main.post(() -> {
                    if (alive()) inlineChanged.accept(scope, response);
                });
            }
        }

        void note(String text, int color) {
            ui.add(body, ui.text(text, 13, color, false), MATCH, WRAP);
            ui.space(body, 7);
        }
    }

    private static Entry entry(Snapshot queue, String run) {
        if (run.isEmpty()) return null;
        return queue.runs().stream().filter(row -> run.equals(row.id())).findFirst().orElse(null);
    }

    private static boolean sameEntry(Entry expected, Entry current) {
        return expected != null && current != null && expected.id().equals(current.id())
                && expected.offline() == current.offline() && expected.own() == current.own()
                && expected.text().equals(current.text()) && expected.options().equals(current.options())
                && expected.attachments().toString().equals(current.attachments().toString())
                && expected.quotes().toString().equals(current.quotes().toString());
    }

    private static boolean stillQueued(Snapshot expected, Snapshot current, Operation op, String run, String before) {
        if (current.archived()) return false;
        if (op == Operation.RESUME_QUEUE || op == Operation.PROMOTE_TO_STEER) {
            if (current.cached() || expected.paused() != current.paused()
                    || !expected.session().optString("activeRunId").equals(current.session().optString("activeRunId"))
                    || !expected.session().optString("pendingRequestId").equals(current.session().optString("pendingRequestId"))) return false;
            if (op == Operation.RESUME_QUEUE)
                return current.paused() && !expected.runs().isEmpty() && !current.runs().isEmpty()
                        && sameEntry(expected.runs().get(0), current.runs().get(0));
        }
        Entry row = entry(current, run);
        return sameEntry(entry(expected, run), row) && !SessionSendMenu.shellDraft(row.text())
                && (row.offline() || !current.cached())
                && (before.isEmpty() || sameEntry(entry(expected, before), entry(current, before)));
    }

    static JSONObject request(String session, String machine, Operation op, String run, String before, String text,
            JSONArray attachments) throws JSONException {
        JSONObject body = target(session, machine).put("commandId", UUID.randomUUID().toString())
                .put("operation", "QUEUE_OPERATION_" + op.name());
        if (!run.isEmpty()) body.put("runId", run);
        if (!before.isEmpty()) body.put("beforeRunId", before);
        if (text != null) body.put("text", text);
        if (attachments != null && attachments.length() != 0) body.put("attachments", attachments);
        return body;
    }

    static Snapshot read(JSONObject projection, JSONArray outbox, String sessionId, boolean cached) {
        return read(projection, rows(projection, "runs"), outbox, sessionId, cached);
    }

    static Snapshot readInline(JSONObject projection, String sessionId) {
        return read(projection, rows(projection, "queuedRuns"), null, sessionId, false);
    }

    private static Snapshot read(JSONObject projection, JSONArray runs, JSONArray outbox, String sessionId, boolean cached) {
        JSONObject session = projection == null ? null : projection.optJSONObject("session");
        Map<String, JSONObject> incoming = new HashMap<>();
        Set<String> displayed = new HashSet<>();
        JSONArray items = rows(projection, "items");
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            String id = item.optString("runId");
            if (id.isEmpty()) continue;
            String kind = item.optString("kind");
            if ("TURN_ITEM_KIND_USER_MESSAGE".equals(kind)) displayed.add(id);
            else if ("TURN_ITEM_KIND_MESSAGE_RECEIVED".equals(kind)) incoming.putIfAbsent(id, item);
        }
        List<Entry> queued = new ArrayList<>();
        Set<String> matched = new HashSet<>();
        for (int i = 0; i < runs.length(); i++) {
            JSONObject run = runs.optJSONObject(i);
            if (run == null || !isQueued(run)) continue;
            String id = run.optString("runId");
            if (id.isEmpty()) continue;
            matched.add(id);
            if (displayed.contains(id)) continue;
            JSONObject mail = incoming.get(id);
            JSONObject actor = run.optJSONObject("author");
            String kind = actor == null ? "" : actor.optString("kind");
            boolean own = mail == null && (kind.isEmpty() || "ACTOR_KIND_OWNER".equals(kind)
                    || "ACTOR_KIND_UNSPECIFIED".equals(kind));
            String sender = first(mail, "mailName", actor, "label", mail, "mailAddress", actor, "id");
            String raw = first(mail, "text", run, "prompt");
            String options = run.optString("intent") + "\n" + run.optString("modelSelection") + "\n"
                    + run.optString("runtimeMode") + "\n" + run.optString("interactionMode");
            queued.add(new Entry(id, raw, rows(run, "attachments"), rows(run, "quotes"), sender, own,
                    id.startsWith(OFFLINE), run.optDouble("queueOrder", 0), options));
        }
        queued.sort(Comparator.comparingDouble(Entry::order));
        List<Pending> pending = new ArrayList<>();
        for (int i = 0; outbox != null && i < outbox.length(); i++) {
            JSONObject item = outbox.optJSONObject(i);
            if (item == null || !sessionId.equals(item.optString("sessionId"))) continue;
            String op = item.optString("method");
            String id = OFFLINE + item.optString("commandId");
            String summary = item.optString("summary");
            if ("DispatchMessage".equals(op) && matched.contains(id)) continue;
            if (!"DispatchMessage".equals(op) && !"StartSession".equals(op)) summary = "";
            pending.add(new Pending(op, summary, item.optString("lastError")));
        }
        return new Snapshot(session == null ? new JSONObject() : session, queued, pending, items,
                cached || session == null);
    }

    static Snapshot reconcile(Snapshot previous, JSONObject response, String sessionId) {
        if (response == null || response.optJSONObject("session") == null) return previous;
        try {
            JSONObject current = new JSONObject().put("session", response.optJSONObject("session"))
                    .put("runs", rows(response, "queuedRuns")).put("items", previous.items());
            Snapshot queue = read(current, null, sessionId, previous.cached());
            return new Snapshot(queue.session(), queue.runs(), previous.pending(), queue.items(), queue.cached());
        } catch (JSONException e) {
            return previous; // Try the authoritative projection on the next refresh.
        }
    }

    private static boolean isQueued(JSONObject r) { return "RUN_STATUS_QUEUED".equals(r.optString("status")); }
    private static boolean sameQueue(Entry a, Entry b) { return a.offline() == b.offline(); }

    private static String first(Object... sources) {
        for (int i = 0; i < sources.length; i += 2) {
            JSONObject object = (JSONObject) sources[i];
            if (object == null) continue;
            String value = object.optString((String) sources[i + 1]);
            if (!value.trim().isEmpty()) return value;
        }
        return "";
    }

    private static JSONObject target(String session, String machine) throws JSONException {
        return new JSONObject().put("sessionId", session).put("machineId", machine);
    }

    private static JSONArray rows(JSONObject object, String key) {
        JSONArray values = object == null ? null : object.optJSONArray(key);
        return values == null ? new JSONArray() : values;
    }

    private static JSONObject rpc(String method, JSONObject body, int timeout) throws Exception {
        byte[] value = NativeCore.unary(SERVICE + method, body.toString().getBytes(StandardCharsets.UTF_8), timeout);
        return new JSONObject(new String(value, StandardCharsets.UTF_8));
    }

    private String pendingLabel(String method) {
        return switch (method) {
            case "StartSession" -> t("New session", "新建会话");
            case "DispatchMessage" -> t("Message", "消息");
            case "ManageQueue" -> t("Queue change", "队列修改");
            case "RespondRuntimeRequest" -> t("Response to request", "请求回复");
            case "UpdateSession" -> t("Session change", "会话修改");
            default -> t("Pending change", "待同步修改");
        };
    }

    private String message(Throwable error) {
        String text = error.getMessage();
        return text == null || text.isEmpty() ? t("Could not update the session queue.", "无法更新会话队列。") : text;
    }

    private String t(String en, String zh) { return ui.t(en, zh); }
}
