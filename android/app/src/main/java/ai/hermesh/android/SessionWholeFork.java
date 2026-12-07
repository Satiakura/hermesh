package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.widget.Button;

import org.json.JSONObject;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Copies the current conversation without starting work or seeding a draft. */
final class SessionWholeFork {
    static final String METHOD = "AndroidForkWholeSession";
    private static final String IDLE = "SESSION_STATUS_IDLE";
    private static final String IN_PLACE = "WORKSPACE_IN_PLACE", WORKTREE = "WORKSPACE_WORKTREE";

    record Scope(String owner, String device, String machine, String session) {}
    private record Target(Scope scope, String project, String mode) {}
    private record Attempt(Target target, String command, String locale) {}
    interface Result { void complete(JSONObject response, String error); }
    interface Rpc { void invoke(JSONObject request, Result completion); }

    private final Activity activity;
    private final HermeshUi ui;
    private final Supplier<Scope> scope;
    private final Supplier<JSONObject> source;
    private final Rpc rpc;
    private final Consumer<JSONObject> open;
    private AlertDialog dialog;
    private Attempt attempt;

    SessionWholeFork(Activity activity, HermeshUi ui, Supplier<Scope> scope, Supplier<JSONObject> source,
                     Rpc rpc, Consumer<JSONObject> open) {
        this.activity = activity;
        this.ui = ui;
        this.scope = scope;
        this.source = source;
        this.rpc = rpc;
        this.open = open;
    }

    static boolean eligible(JSONObject row) {
        return row != null && !row.optString("sessionId").isEmpty() && !row.optString("machineId").isEmpty()
                && !row.optBoolean("offlineQueued")
                && !"her".equalsIgnoreCase(row.optString("agent"))
                && !"her".equalsIgnoreCase(value(row.optJSONObject("modelSelection"), "instanceId"))
                && object(row, "progress").optLong("turnCount") > 0;
    }

    static boolean reachable(JSONObject machine) {
        return machine == null || machine.optBoolean("online") || machine.optBoolean("local");
    }

    void show() {
        Target target = current();
        if (target == null || dialog != null) return;
        String history = ui.t("Create a new session with the current conversation history, including any response still in progress. The original session and its draft stay as they are.",
                "用当前的会话历史创建新会话，其中可能包含仍在生成的回复。原会话和草稿会保留。");
        String workspace = switch (target.mode()) {
            case IN_PLACE -> ui.t("Both sessions will use the same project files and current branch.",
                    "两个会话将共用项目文件和当前分支。");
            case WORKTREE -> ui.t("The machine creates a new worktree and restores the latest available checkpoint if one exists. Later file changes may not be included.",
                    "机器会创建新工作树，并在有检查点时恢复最近的可用检查点。之后的文件改动可能不会包含在内。");
            default -> ui.t("The new session follows the source session’s workspace mode.",
                    "新会话沿用源会话的工作区模式。");
        };
        AlertDialog shown = new AlertDialog.Builder(activity)
                .setTitle(ui.t("Fork session?", "分叉会话？"))
                .setMessage(history + "\n\n" + workspace)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(ui.t("Create fork", "创建分叉"), null)
                .create();
        dialog = shown;
        shown.setOnDismissListener(ignored -> { if (dialog == shown) dialog = null; });
        shown.show();
        shown.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> submit(shown, target));
    }

    void dismiss() {
        AlertDialog current = dialog;
        dialog = null;
        if (current != null) current.dismiss();
    }

    private void submit(AlertDialog shown, Target target) {
        Button submit = shown.getButton(AlertDialog.BUTTON_POSITIVE);
        if (dialog != shown || !submit.isEnabled()) return;
        if (!target.equals(current())) {
            dismiss();
            return;
        }
        if (attempt == null || !target.equals(attempt.target())) {
            attempt = new Attempt(target, UUID.randomUUID().toString(), Locale.getDefault().toLanguageTag());
        }
        Attempt sent = attempt;
        Scope selected = target.scope();
        JSONObject body = new JSONObject(Map.of("owner", selected.owner(), "device", selected.device(),
                "machine", selected.machine(), "session", selected.session(), "commandId", sent.command(),
                "locale", sent.locale()));
        submit.setEnabled(false);
        shown.setCancelable(false);
        shown.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(false);
        shown.setMessage(ui.t("Creating the fork…", "正在创建分叉…"));
        rpc.invoke(body, (reply, error) -> {
            if (dialog != shown || attempt != sent) return;
            if (!selected.equals(scope.get())) {
                dismiss();
                return;
            }
            JSONObject fork = verified(target, reply);
            if (error == null && fork != null) {
                attempt = null;
                dismiss();
                open.accept(fork);
            } else {
                shown.setMessage(ui.t("The machine did not confirm a new session. Check Sessions or retry the same request.",
                        "机器未确认新会话。可先查看会话列表，或重试同一请求。"));
                shown.setCancelable(true);
                shown.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(true);
                submit.setText(ui.t("Retry request", "重试请求"));
                submit.setEnabled(true);
            }
        });
    }

    private Target current() {
        Scope selected = scope.get();
        JSONObject row = source.get();
        if (selected == null || !eligible(row) || !selected.machine().equals(row.optString("machineId"))
                || !selected.session().equals(row.optString("sessionId"))) return null;
        return new Target(selected, row.optString("projectId"), value(row.optJSONObject("workspaceStrategy"), "mode"));
    }

    private static JSONObject verified(Target target, JSONObject reply) {
        JSONObject fork = reply == null ? null : reply.optJSONObject("session");
        if (fork == null) return null;
        Scope source = target.scope();
        JSONObject lineage = object(fork, "lineage");
        String id = fork.optString("sessionId");
        return !id.isEmpty() && !id.equals(source.session()) && source.machine().equals(fork.optString("machineId"))
                && target.project().equals(fork.optString("projectId")) && IDLE.equals(fork.optString("status"))
                && fork.optString("activeRunId").isEmpty() && fork.optString("pendingRequestId").isEmpty()
                && fork.optInt("queuedRunCount") == 0 && !fork.optBoolean("offlineQueued")
                && (target.mode().isEmpty() || target.mode().equals(value(fork.optJSONObject("workspaceStrategy"), "mode")))
                && source.session().equals(lineage.optString("parentSessionId"))
                && "fork".equals(lineage.optString("relationship")) && lineage.optLong("forkedFromRunOrdinal") > 0
                ? fork : null;
    }

    private static JSONObject object(JSONObject row, String key) {
        JSONObject field = row.optJSONObject(key);
        return field == null ? new JSONObject() : field;
    }

    private static String value(JSONObject row, String key) { return row == null ? "" : row.optString(key); }
}
