package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Typeface;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static ai.hermesh.android.HermeshUi.*;

/** Reviews and restores the selected session through typed owner RPCs. */
final class SessionCheckpoints {
    private static final String WORKTREE = "WORKSPACE_WORKTREE";
    private static final String IN_PLACE = "WORKSPACE_IN_PLACE";
    private static final int MAX_DIFF_TEXT = 40_000;

    interface Result { void complete(JSONObject result, String error); }
    interface Rpc { void call(String ownerId, String method, JSONObject request, Result completion); }
    interface Listener {
        default void onCheckpointRestored(JSONObject session) {}
        default void onCheckpointForked(JSONObject session) {}
    }

    private final Activity activity;
    private final HermeshUi ui;
    private final Rpc rpc;
    private final Listener listener;
    private AlertDialog dialog;
    private int generation;

    SessionCheckpoints(Activity activity, HermeshUi ui, Rpc rpc, Listener listener) {
        this.activity = activity;
        this.ui = ui;
        this.rpc = rpc;
        this.listener = listener;
    }

    void show(String ownerId, JSONObject session) {
        Target target = new Target(ownerId, session.optString("machineId"), session.optString("sessionId"));
        if (target.owner.isEmpty() || target.machine.isEmpty() || target.session.isEmpty()) return;
        read(target, t("Reading checkpoints…", "正在读取检查点…"), this::history);
    }

    void dismiss() {
        ++generation;
        if (dialog != null) dialog.dismiss();
        dialog = null;
    }

    private void read(Target target, String label, java.util.function.Consumer<Snapshot> then) {
        int ticket = loading(label);
        fetch(target, (response, error) -> {
            if (!active(ticket)) return;
            Snapshot snapshot = Snapshot.from(target, response);
            if (error != null || snapshot == null) fail(error, null);
            else then.accept(snapshot);
        });
    }

    private void fetch(Target target, Result result) {
        call(target, "GetSession", target.with("compact", true, "itemLimit", 40), result);
    }

    private void history(Snapshot snapshot) {
        LinearLayout panel = body();
        JSONObject workspace = object(snapshot.session, "workspaceStrategy");
        JSONObject git = object(snapshot.session, "gitStatus");
        metadata(panel, t("Session", "会话"), snapshot.session.optString("title", snapshot.target.session));
        line(panel, workspaceText(snapshot), INK);
        metadata(panel, t("Tracked branch", "跟踪的分支"), trackedBranch(snapshot.session));
        metadata(panel, t("Base ref", "基准引用"), workspace.optString("baseRef"));
        metadata(panel, t("Git branch in the last status", "最近状态中的 Git 分支"), git.optString("branch"));
        metadata(panel, t("Target ref", "目标引用"), git.optString("targetRef"));
        if (git.has("commitsAhead")) metadata(panel, t("Commits ahead", "领先的提交数"),
                Integer.toString(git.optInt("commitsAhead")));
        if (workspace.optBoolean("archiveCleanupPending")) line(panel,
                t("Worktree release is pending.", "工作树正在等待释放。"), MUTED);
        if (workspace.optBoolean("worktreeKept")) line(panel,
                t("The worktree was retained.", "工作树已保留。"), MUTED);
        if (!snapshot.fresh) line(panel,
                t("Showing saved history. Connect to the machine to change it.", "正在显示已保存的历史。修改前请连接机器。"), MUTED);
        else if (!canRestore(snapshot)) line(panel,
                t("Stop active or queued work before restoring this session. Archived sessions are read-only.",
                        "恢复会话前请停止运行或排队中的工作。已归档会话为只读。"), MUTED);

        BranchRecovery branch = branchRecovery(snapshot);
        if (branch != null && canRestore(snapshot)) {
            action(panel, t("Track ", "跟踪 ") + display(branch.previous), () -> confirmBranch(snapshot, branch));
        }
        heading(panel, t("Checkpoints", "检查点"));
        List<JSONObject> checkpoints = rows(snapshot.projection, "checkpoints");
        checkpoints.removeIf(row -> snapshot.checkpoint(row.optString("checkpointId")) == null);
        checkpoints.sort(Comparator.comparingInt((JSONObject row) -> row.optInt("runOrdinal")).reversed());
        if (checkpoints.isEmpty()) line(panel, t("This session has no file checkpoints.", "此会话没有文件检查点。"), MUTED);
        for (JSONObject checkpoint : checkpoints) {
            action(panel, checkpointLabel(checkpoint), () -> details(snapshot, checkpoint));
        }

        if (canRestore(snapshot)) {
            List<JSONObject> turns = rows(snapshot.projection, "runs");
            turns.removeIf(row -> !eligibleTurn(snapshot.target, row));
            turns.sort(Comparator.comparingInt((JSONObject row) -> row.optInt("ordinal")).reversed());
            if (!turns.isEmpty()) heading(panel, t("Rewind before a turn", "回退至某轮开始前"));
            for (JSONObject turn : turns) {
                String prompt = excerpt(display(turn.optString("prompt")), 72);
                action(panel, t("Before turn ", "第 ") + turn.optInt("ordinal") + t("", " 轮开始前")
                        + (prompt.isEmpty() ? "" : " · " + prompt),
                        () -> confirmRestore(snapshot, Restore.CONVERSATION, null, turn));
            }
        }
        replace(new AlertDialog.Builder(activity).setTitle(t("Workspace and checkpoints", "工作区和检查点"))
                .setView(ui.scroll(panel)).setPositiveButton(android.R.string.ok, null).create());
    }

    private void details(Snapshot snapshot, JSONObject checkpoint) {
        LinearLayout panel = body();
        metadata(panel, t("Checkpoint", "检查点"), checkpoint.optString("checkpointId"));
        metadata(panel, t("Created at", "创建时间"), checkpoint.optString("createdAt"));
        metadata(panel, t("Commit", "提交"), checkpoint.optString("headOid"));
        List<JSONObject> changed = rows(checkpoint, "files");
        if (!changed.isEmpty()) {
            heading(panel, t("Files changed at this checkpoint", "此检查点记录的文件变动"));
            for (JSONObject row : changed) {
                line(panel, display(row.optString("path")) + "  +" + row.optInt("additions")
                        + " −" + row.optInt("deletions"), MUTED);
            }
        }
        boolean files = !checkpoint.optString("gitTreeOid").isEmpty();
        if (files) action(panel, t("View changes since this checkpoint", "查看此检查点之后的变动"),
                () -> diff(snapshot, checkpoint));
        if (canRestore(snapshot) && hasLaterTurn(snapshot, checkpoint.optInt("runOrdinal"))) {
            action(panel, t("Rewind conversation only", "仅回退对话"),
                    () -> confirmRestore(snapshot, Restore.CONVERSATION, checkpoint, null));
            if (files && WORKTREE.equals(snapshot.mode())) {
                action(panel, t("Restore files and rewind conversation", "恢复文件并回退对话"),
                        () -> confirmRestore(snapshot, Restore.BOTH, checkpoint, null));
            }
        }
        if (canRestore(snapshot) && files && WORKTREE.equals(snapshot.mode())) {
            action(panel, t("Restore files only", "仅恢复文件"),
                    () -> confirmRestore(snapshot, Restore.FILES, checkpoint, null));
        }
        if (forkableCheckpoint(snapshot, checkpoint)) {
            action(panel, t("Fork into a new worktree", "从此处分叉到新工作树"),
                    () -> confirmFork(snapshot, checkpoint));
        }
        if (files && IN_PLACE.equals(snapshot.mode())) line(panel,
                t("Files here are shared with the project. This screen only previews them.",
                        "这里的文件与项目共用，此页面仅提供预览。"), MUTED);
        replace(new AlertDialog.Builder(activity).setTitle(checkpointLabel(checkpoint)).setView(ui.scroll(panel))
                .setNegativeButton(t("Back", "返回"), (d, which) -> history(snapshot)).create());
    }

    private void diff(Snapshot snapshot, JSONObject checkpoint) {
        int ticket = loading(t("Reading changes…", "正在读取改动…"));
        call(snapshot.target, "GetDiff", snapshot.target.with("checkpointId", checkpoint.optString("checkpointId")),
                (response, error) -> {
                    if (!active(ticket)) return;
                    if (error != null || response == null) {
                        fail(error, () -> details(snapshot, checkpoint));
                        return;
                    }
                    LinearLayout panel = body();
                    JSONObject stat = object(response, "stat");
                    line(panel, stat.optInt("filesChanged") + t(" changed files", " 个变动文件")
                            + "  +" + stat.optInt("insertions") + " −" + stat.optInt("deletions"), MUTED);
                    String diff = response.optString("diff");
                    if (response.optBoolean("truncated") || diff.length() > MAX_DIFF_TEXT) {
                        line(panel, t("Preview shortened.", "预览已截短。"), MUTED);
                    }
                    if (diff.isEmpty()) line(panel, t("No text changes to show.", "无文本变动可显示。"), MUTED);
                    else {
                        TextView source = ui.text(excerpt(diff, MAX_DIFF_TEXT), 13, INK, false);
                        source.setTypeface(Typeface.MONOSPACE);
                        source.setTextIsSelectable(true);
                        ui.add(panel, source, MATCH, WRAP);
                    }
                    replace(new AlertDialog.Builder(activity).setTitle(t("Changes since checkpoint", "检查点之后的改动"))
                            .setView(ui.scroll(panel)).setNegativeButton(t("Back", "返回"),
                                    (d, which) -> details(snapshot, checkpoint)).create());
                });
    }

    private void confirmRestore(Snapshot snapshot, Restore mode, JSONObject checkpoint, JSONObject turn) {
        boolean changesFiles = mode != Restore.CONVERSATION;
        String checkpointId = checkpoint == null ? "" : checkpoint.optString("checkpointId");
        int turnOrdinal = turn == null ? 0 : turn.optInt("ordinal");
        String summary = (checkpoint == null ? t("Before turn ", "第 ") + turnOrdinal + t("", " 轮开始前")
                : checkpointLabel(checkpoint)) + ".\n\n" + switch (mode) {
            case CONVERSATION -> t("Remove later turns from the conversation. Current files and your Android draft stay as they are.",
                    "移除之后的对话轮次，保留当前文件和 Android 草稿。");
            case BOTH -> t("Replace this session’s worktree files and remove later conversation turns. Uncommitted file changes may be lost.",
                    "覆盖此会话的工作树文件并移除之后的对话，未提交的文件改动可能丢失。");
            case FILES -> t("Replace this session’s worktree files. Uncommitted file changes may be lost. Keep the conversation.",
                    "覆盖此会话的工作树文件。未提交的文件改动可能丢失，对话会保留。");
        };
        confirm(t("Restore session?", "恢复此会话？"), summary, t("Restore", "恢复"), () ->
                verifiedWrite(snapshot, fresh -> {
                    if (!canRestore(fresh) || !sameCheckpoint(fresh, checkpoint)
                            || changesFiles && (!WORKTREE.equals(fresh.mode()) || checkpointId.isEmpty())) return null;
                    if (turn != null && !sameTurn(fresh, turn)) return null;
                    if (turn == null && mode != Restore.FILES && !hasLaterTurn(fresh, checkpoint.optInt("runOrdinal"))) return null;
                    return recoveryRequest(fresh.target, mode, checkpointId, turnOrdinal);
                }, "RollbackCheckpoint", listener::onCheckpointRestored));
    }

    private void confirmFork(Snapshot snapshot, JSONObject checkpoint) {
        confirm(t("Fork into a new worktree?", "分叉到新工作树？"), checkpointLabel(checkpoint) + ".\n\n"
                + t("Create a separate session and Git worktree at this point. Leave the original session untouched.",
                    "从此处创建独立会话和 Git 工作树，原会话保持原样。"), t("Create fork", "创建分叉"),
                () -> verifiedWrite(snapshot, current -> {
                    if (!sameCheckpoint(current, checkpoint) || !forkableCheckpoint(current, checkpoint)) return null;
                    return forkRequest(current.target, checkpoint.optInt("runOrdinal"), checkpoint.optString("headOid"));
                }, "ForkSession", listener::onCheckpointForked));
    }

    private void confirmBranch(Snapshot snapshot, BranchRecovery branch) {
        confirm(t("Change the tracked branch?", "更改跟踪的分支？"),
                t("Use the branch reported by the last failed switch: ", "采用上一次切换失败时报告的分支：")
                        + display(branch.previous) + "\n\n" + t("This changes tracking for this session. It does not check out a branch or start a turn now.",
                            "仅更新此会话的跟踪分支，不会立即切换分支或开始新一轮。"), t("Track branch", "跟踪分支"),
                () -> verifiedWrite(snapshot, current -> {
                    if (!canRestore(current) || !branch.equals(branchRecovery(current))) return null;
                    return current.target.with("commandId", command(), "workspaceBranch", branch.previous);
                }, "UpdateSession", listener::onCheckpointRestored));
    }

    private void verifiedWrite(Snapshot snapshot, java.util.function.Function<Snapshot, JSONObject> request,
                               String method, java.util.function.Consumer<JSONObject> success) {
        int ticket = loading(t("Checking the current session…", "正在核对当前会话…"));
        fetch(snapshot.target, (response, error) -> {
            if (!active(ticket)) return;
            Snapshot live = Snapshot.from(snapshot.target, response);
            JSONObject body = error == null && live != null ? request.apply(live) : null;
            if (body == null) {
                fail(error != null ? error : t("The session changed or is unavailable. Open its checkpoints and review again.",
                        "会话已变更或暂不可用，请重新打开检查点并确认。"), null);
                return;
            }
            int operation = loading(t("Applying change…", "正在应用变更…"), false);
            call(snapshot.target, method, body, (result, failure) -> {
                JSONObject updated = result == null ? null : result.optJSONObject("session");
                boolean fork = method.equals("ForkSession");
                if (failure == null && updated != null && snapshot.target.machine.equals(updated.optString("machineId"))
                        && (fork ? !updated.optString("sessionId").isEmpty()
                                && !snapshot.target.session.equals(updated.optString("sessionId"))
                                : snapshot.target.session.equals(updated.optString("sessionId")))) {
                    if (active(operation)) {
                        dismiss();
                        success.accept(updated);
                    }
                } else if (active(operation)) {
                    fail(failure, null);
                }
            });
        });
    }

    private void call(Target target, String method, JSONObject request, Result callback) {
        rpc.call(target.owner, method, request,
                (result, error) -> activity.runOnUiThread(() -> callback.complete(result, error)));
    }

    private void confirm(String title, String message, String button, Runnable run) {
        replace(new AlertDialog.Builder(activity).setTitle(title).setMessage(message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(button, (d, which) -> run.run()).create());
    }

    private int loading(String label) { return loading(label, true); }

    private int loading(String label, boolean cancelable) {
        replace(new AlertDialog.Builder(activity).setMessage(label).setCancelable(cancelable)
                .setOnCancelListener(d -> dismiss()).create());
        return generation;
    }

    private void fail(String error, Runnable back) {
        AlertDialog.Builder alert = new AlertDialog.Builder(activity)
                .setTitle(t("Checkpoint request failed", "检查点请求失败"))
                .setMessage(error == null || error.isBlank() ? t("The machine did not return this session.",
                        "机器没有返回此会话。") : error);
        if (back == null) alert.setPositiveButton(android.R.string.ok, null);
        else alert.setPositiveButton(t("Back", "返回"), (d, which) -> back.run());
        replace(alert.create());
    }

    private void replace(AlertDialog next) {
        dismiss();
        if (activity.isFinishing() || activity.isDestroyed()) return;
        dialog = next;
        dialog.show();
    }

    private boolean active(int ticket) {
        return ticket == generation && !activity.isFinishing() && !activity.isDestroyed();
    }

    private LinearLayout body() {
        LinearLayout panel = ui.column();
        ui.pad(panel, 18, 8, 18, 10);
        return panel;
    }

    private void line(LinearLayout panel, String text, int color) {
        TextView view = ui.text(text, 14, color, false);
        ui.pad(view, 0, 3, 0, 5);
        ui.add(panel, view, MATCH, WRAP);
    }

    private void metadata(LinearLayout panel, String label, String value) {
        if (!value.isEmpty()) line(panel, label + ": " + display(value), MUTED);
    }

    private void heading(LinearLayout panel, String label) {
        ui.space(panel, 10);
        ui.add(panel, ui.text(label, 15, INK, true), MATCH, WRAP);
    }

    private void action(LinearLayout panel, String label, Runnable click) {
        ui.add(panel, ui.action(label, false, click), MATCH, WRAP);
        ui.space(panel, 4);
    }

    private static String workspaceText(Snapshot snapshot) {
        return switch (snapshot.mode()) {
            case WORKTREE -> t("Isolated Git worktree", "独立 Git 工作树");
            case IN_PLACE -> t("Shared project folder", "共用项目目录");
            default -> t("Workspace mode unknown", "未知工作区模式");
        };
    }

    private static String checkpointLabel(JSONObject checkpoint) {
        int turn = checkpoint.optInt("runOrdinal");
        return turn == 0 ? t("Before the first turn", "首轮开始前")
                : t("After turn ", "第 ") + turn + t("", " 轮之后");
    }

    private static boolean sameCheckpoint(Snapshot updated, JSONObject old) {
        if (old == null) return true;
        JSONObject now = updated.checkpoint(old.optString("checkpointId"));
        return now != null && old.optInt("runOrdinal") == now.optInt("runOrdinal")
                && old.optString("gitTreeOid").equals(now.optString("gitTreeOid"))
                && old.optString("headOid").equals(now.optString("headOid"));
    }

    private static boolean sameTurn(Snapshot snapshot, JSONObject expected) {
        for (JSONObject run : rows(snapshot.projection, "runs")) {
            if (eligibleTurn(snapshot.target, run) && expected.optString("runId").equals(run.optString("runId"))
                    && expected.optInt("ordinal") == run.optInt("ordinal")) return true;
        }
        return false;
    }

    private static boolean hasLaterTurn(Snapshot snapshot, int ordinal) {
        for (JSONObject run : rows(snapshot.projection, "runs")) {
            if (eligibleTurn(snapshot.target, run) && run.optInt("ordinal") > ordinal) return true;
        }
        return false;
    }

    private static boolean eligibleTurn(Target target, JSONObject run) {
        return target.session.equals(run.optString("sessionId")) && !run.optString("runId").isEmpty()
                && run.optInt("ordinal") > 0 && switch (run.optString("status")) {
            case "RUN_STATUS_COMPLETED", "RUN_STATUS_INTERRUPTED", "RUN_STATUS_FAILED" -> true;
            default -> false;
        };
    }

    static BranchRecovery branchRecovery(Snapshot snapshot) {
        if (!IN_PLACE.equals(snapshot.mode()) || !"SESSION_STATUS_CRASHED".equals(snapshot.session.optString("status"))) return null;
        JSONObject lastRun = null;
        for (JSONObject run : rows(snapshot.projection, "runs")) {
            if (!snapshot.target.session.equals(run.optString("sessionId"))) continue;
            if (lastRun == null || run.optInt("ordinal") > lastRun.optInt("ordinal")) lastRun = run;
        }
        if (lastRun == null || !"workspace_error".equals(lastRun.optString("errorCode"))
                || !"RUN_STATUS_FAILED".equals(lastRun.optString("status"))) return null;
        String runId = lastRun.optString("runId");
        List<JSONObject> items = rows(snapshot.projection, "items");
        for (int i = items.size() - 1; i >= 0; i--) {
            JSONObject item = items.get(i);
            JSONObject step = item.optJSONObject("workspace");
            if (step == null || !snapshot.target.session.equals(item.optString("sessionId"))
                    || !runId.equals(item.optString("runId")) || !"failed".equals(item.optString("status"))
                    || !"TURN_ITEM_KIND_WORKSPACE".equals(item.optString("kind"))
                    || !"WORKSPACE_ACTION_SWITCH".equals(step.optString("action"))) continue;
            String previous = step.optString("previousBranch");
            if (usableBranch(previous) && trackedBranch(snapshot.session).equals(step.optString("branch"))
                    && !previous.equals(step.optString("branch"))) return new BranchRecovery(runId, previous);
        }
        return null;
    }

    private static String trackedBranch(JSONObject session) {
        return object(session, "workspaceStrategy").optString("branch", session.optString("branch"));
    }

    private static boolean usableBranch(String branch) {
        // Only a concrete previous branch from a failed workspace event is displayed and accepted.
        return !branch.isEmpty() && !branch.startsWith("-") && !branch.equals("HEAD")
                && branch.length() <= 255 && branch.chars().noneMatch(c -> c <= ' ' || c == 127
                        || "~^:?*[\\\u2028\u2029".indexOf(c) >= 0);
    }

    private static boolean isIdle(Snapshot snapshot) {
        return !snapshot.session.optBoolean("offlineQueued")
                && snapshot.session.optString("activeRunId").isEmpty()
                && snapshot.session.optString("pendingRequestId").isEmpty()
                && snapshot.session.optInt("activeBackgroundCount") == 0
                && snapshot.session.optInt("activeDaemonCount") == 0
                && snapshot.session.optInt("queuedRunCount") == 0;
    }

    private static boolean canRestore(Snapshot snapshot) {
        String state = snapshot.session.optString("status");
        return snapshot.fresh && snapshot.coding() && isIdle(snapshot)
                && ("SESSION_STATUS_IDLE".equals(state) || "SESSION_STATUS_CRASHED".equals(state));
    }

    private static boolean canFork(Snapshot snapshot) {
        return snapshot.fresh && snapshot.coding() && isIdle(snapshot) && WORKTREE.equals(snapshot.mode())
                && (canRestore(snapshot) || "SESSION_STATUS_ARCHIVED".equals(snapshot.session.optString("status")));
    }

    private static boolean forkableCheckpoint(Snapshot snapshot, JSONObject checkpoint) {
        if (!canFork(snapshot) || checkpoint.optString("gitTreeOid").isEmpty()
                || !gitOid(checkpoint.optString("headOid"))) return false;
        int ordinal = checkpoint.optInt("runOrdinal");
        if (ordinal == 0) return true;
        for (JSONObject run : rows(snapshot.projection, "runs")) {
            if (eligibleTurn(snapshot.target, run) && run.optInt("ordinal") == ordinal
                    && run.optString("runId").equals(checkpoint.optString("runId"))) return true;
        }
        return false;
    }

    private static boolean gitOid(String oid) {
        return oid.matches("[a-f0-9]{40}|[a-f0-9]{64}");
    }

    static JSONObject recoveryRequest(Target target, Restore mode, String checkpoint, int before) {
        JSONObject request = target.with("commandId", command(), "checkpointId", checkpoint,
                "mode", mode.wire, "restoreFiles", mode != Restore.CONVERSATION, "interruptActive", false);
        if (before > 0) put(request, "beforeRunOrdinal", before);
        return request;
    }

    static JSONObject forkRequest(Target target, int ordinal, String headOid) {
        if (!gitOid(headOid)) throw new IllegalArgumentException("Missing checkpoint commit");
        JSONObject request = json("commandId", command(), "machineId", target.machine,
                "sourceSessionId", target.session, "locale", Locale.getDefault().toLanguageTag(),
                "workspace", json("mode", WORKTREE, "baseRef", headOid));
        // Wire value upToRunOrdinal=0 means "latest", not the initial state.
        if (ordinal == 0) put(request, "beforeRunOrdinal", 1);
        else put(request, "upToRunOrdinal", ordinal);
        return request;
    }

    private static String command() { return UUID.randomUUID().toString(); }

    private static String display(String value) {
        return value.replaceAll("[\\p{Cc}\\p{Cf}\\u2028\\u2029]", " ");
    }

    private static String excerpt(String value, int max) {
        if (value.length() <= max) return value;
        int end = Character.isHighSurrogate(value.charAt(max - 1)) ? max - 1 : max;
        return value.substring(0, end) + "…";
    }

    private static List<JSONObject> rows(JSONObject source, String key) {
        JSONArray list = source.optJSONArray(key);
        List<JSONObject> rows = new ArrayList<>();
        for (int i = 0; list != null && i < list.length(); i++) {
            JSONObject row = list.optJSONObject(i);
            if (row != null) rows.add(row);
        }
        return rows;
    }

    private static JSONObject object(JSONObject source, String key) {
        JSONObject result = source.optJSONObject(key);
        return result == null ? new JSONObject() : result;
    }

    private static JSONObject json(Object... pairs) {
        JSONObject object = new JSONObject();
        for (int i = 0; i < pairs.length; i += 2) put(object, (String) pairs[i], pairs[i + 1]);
        return object;
    }

    private static void put(JSONObject json, String key, Object value) {
        try {
            json.put(key, value);
        } catch (JSONException e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static String t(String en, String zh) {
        return Locale.getDefault().getLanguage().equals("zh") ? zh : en;
    }

    enum Restore {
        CONVERSATION("REWIND_MODE_CONVERSATION_ONLY"),
        FILES("REWIND_MODE_CODE_ONLY"),
        BOTH("REWIND_MODE_CONVERSATION_AND_CODE");
        final String wire;
        Restore(String wire) { this.wire = wire; }
    }

    record Target(String owner, String machine, String session) {
        JSONObject with(Object... pairs) {
            JSONObject object = json(pairs);
            put(object, "machineId", machine);
            put(object, "sessionId", session);
            return object;
        }
    }

    record BranchRecovery(String run, String previous) {}

    record Snapshot(Target target, JSONObject projection, JSONObject session, boolean fresh) {
        static Snapshot from(Target target, JSONObject response) {
            JSONObject projection = response == null ? null : response.optJSONObject("projection");
            JSONObject session = projection == null ? null : projection.optJSONObject("session");
            if (session == null || !target.machine.equals(session.optString("machineId"))
                    || !target.session.equals(session.optString("sessionId"))) return null;
            return new Snapshot(target, projection, session, !response.optBoolean("fromCache"));
        }

        boolean coding() {
            return !"her".equals(session.optString("agent"))
                    && !"her".equals(object(session, "modelSelection").optString("instanceId"));
        }

        String mode() {
            return object(session, "workspaceStrategy").optString("mode", session.optString("workspace"));
        }

        JSONObject checkpoint(String id) {
            if (id.isEmpty()) return null;
            for (JSONObject checkpoint : rows(projection, "checkpoints")) {
                if (target.session.equals(checkpoint.optString("sessionId"))
                        && id.equals(checkpoint.optString("checkpointId"))) return checkpoint;
            }
            return null;
        }
    }
}
