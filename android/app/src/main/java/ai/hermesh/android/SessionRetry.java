package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.view.View;
import android.widget.Button;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Explicit continuation of the latest failed owner coding turn, in its existing context. */
final class SessionRetry {
    private static final Set<String> RETRYABLE = Set.of(
            "FAILURE_KIND_NETWORK", "FAILURE_KIND_PROVIDER_ERROR", "FAILURE_KIND_RATE_LIMIT",
            "FAILURE_KIND_TIMEOUT", "FAILURE_KIND_STALLED", "FAILURE_KIND_AGENT_CRASHED");
    private final Activity activity;
    private final HermeshUi ui;
    private final SessionModelSettings.Rpc rpc;
    private final SessionModelSettings.Applied applied;
    private AlertDialog active;
    private Target dialogTarget, actionTarget;
    private View retryAction;

    private record Target(String owner, String device, String machine, String session, String run) {}

    SessionRetry(Activity activity, HermeshUi ui, SessionModelSettings.Rpc rpc, SessionModelSettings.Applied applied) {
        this.activity = activity;
        this.ui = ui;
        this.rpc = rpc;
        this.applied = applied;
    }

    static boolean supported(JSONObject machine) {
        if (machine == null || !StartSessionDialog.reachable(machine)) return false;
        JSONArray capabilities = object(machine, "status").optJSONArray("abilities");
        for (int i = 0; capabilities != null && i < capabilities.length(); i++) {
            if ("session_coding_retry".equals(capabilities.optString(i))) return true;
        }
        return false;
    }

    View action(String owner, String device, JSONObject session, JSONObject projection, boolean connected) {
        JSONObject run = eligibleRun(owner, session, projection);
        Target next = !connected || device.isEmpty() || run == null ? null : new Target(owner, device,
                session.optString("machineId"), session.optString("sessionId"), run.optString("runId"));
        if (active != null && !Objects.equals(dialogTarget, next)) dismiss();
        if (!Objects.equals(actionTarget, next)) {
            actionTarget = next;
            retryAction = next == null ? null : ui.action(t("Retry failed turn", "重试失败轮次"), false,
                    () -> show(next, session, run));
        }
        return retryAction;
    }

    private void show(Target target, JSONObject session, JSONObject run) {
        if (active != null || !target.equals(actionTarget) || activity.isFinishing() || activity.isDestroyed()) return;
        JSONObject request = new JSONObject(Map.of("machineId", target.machine(),
                "sessionId", target.session(), "runId", target.run(),
                "locale", t("en", "zh-CN")));
        String note = t(
                "Ask the same coding agent to continue the interrupted task in this session. Your draft is kept.",
                "让同一个编码代理在此会话中继续中断的任务。你的草稿会保留。");
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(t("Retry failed turn", "重试失败轮次"))
                .setMessage(note)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Retry", "重试"), null).create();
        active = dialog;
        dialogTarget = target;
        dialog.setOnDismissListener(d -> {
            if (active == dialog) {
                active = null;
                dialogTarget = null;
            }
        });
        dialog.show();
        dialog.setCanceledOnTouchOutside(false);
        Button retry = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        Button cancel = dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
        retry.setOnClickListener(v -> {
            retry.setEnabled(false);
            cancel.setEnabled(false);
            dialog.setCancelable(false);
            dialog.setMessage(note + "\n\n" + t("Waiting for the execution machine…", "正在等待执行机器…"));
            rpc.call(target.owner(), target.device(), "AndroidRetrySessionTurn", request, (reply, error) -> {
                if (active != dialog || !dialog.isShowing() || activity.isFinishing() || activity.isDestroyed()) return;
                if (error != null || !confirmed(session, run, reply)) {
                    dialog.setMessage(note + "\n\n" + (error != null ? error
                            : t("The execution machine did not confirm the retry.", "执行机器未确认重试。")));
                    retry.setEnabled(true);
                    cancel.setEnabled(true);
                    dialog.setCancelable(true);
                    return;
                }
                dismiss();
                applied.accept(session.optString("sessionId"), reply);
                if ("RUN_STATUS_QUEUED".equals(object(reply, "run").optString("status"))) {
                    Toast.makeText(activity, t("Retry queued behind the current turn.", "重试已排在当前轮次之后。"),
                            Toast.LENGTH_LONG).show();
                }
            });
        });
    }

    void dismiss() {
        AlertDialog previous = active;
        active = null;
        dialogTarget = null;
        if (previous != null) previous.dismiss();
    }

    static JSONObject eligibleRun(String owner, JSONObject session, JSONObject projection) {
        if (owner.isEmpty() || !SessionModelSettings.eligible(session)
                || !SessionModelSettings.matchesTarget(session, object(projection, "session"))) return null;
        String status = session.optString("status");
        if (!("SESSION_STATUS_IDLE".equals(status) || "SESSION_STATUS_CRASHED".equals(status))
                || !session.optString("activeRunId").isEmpty() || !session.optString("pendingRequestId").isEmpty()
                || session.optBoolean("queueHeld") || session.optLong("queuedRunCount") > 0) return null;
        JSONObject latest = latestCodingRun(projection);
        if (latest == null || latest.optString("runId").isEmpty()
                || !session.optString("sessionId").equals(latest.optString("sessionId"))
                || !"RUN_STATUS_FAILED".equals(latest.optString("status"))
                || latest.optString("providerSessionId").isEmpty() || shellShortcut(latest)) return null;
        JSONObject author = object(latest, "author");
        JSONObject failure = object(latest, "failure");
        String kind = failure.optString("kind");
        String authorId = author.optString("id");
        if (!"ACTOR_KIND_OWNER".equals(author.optString("kind")) || (!"owner".equals(authorId) && !owner.equals(authorId))
                || (!failure.optBoolean("retryable") && !"FAILURE_KIND_TIMEOUT".equals(kind)) || !RETRYABLE.contains(kind)
                || !kind.equals(object(object(session, "progress"), "lastFailure").optString("kind"))) return null;
        JSONObject current = object(session, "modelSelection");
        if (current.optString("instanceId").isEmpty()
                || !SessionModelSettings.sameSelection(current, object(latest, "modelSelection"))) return null;
        int currentRank = permissionRank(session.optString("effectiveRuntimeMode", session.optString("runtimeMode")));
        int previousRank = permissionRank(latest.optString("runtimeMode"));
        if (currentRank == 0 || previousRank == 0 || currentRank > previousRank
                || ("INTERACTION_MODE_PLAN".equals(latest.optString("interactionMode"))
                    && !"INTERACTION_MODE_PLAN".equals(session.optString("interactionMode")))) return null;
        return latest;
    }

    static JSONObject latestCodingRun(JSONObject projection) {
        if (projection == null) return null;
        JSONObject latest = projection.optJSONObject("codingFailureRun");
        if (latest != null) return latest.optLong("ordinal") > 0 ? latest : null;
        JSONArray runs = projection.optJSONArray("runs");
        for (int i = 0; runs != null && i < runs.length(); i++) {
            JSONObject run = runs.optJSONObject(i);
            if (run == null || run.optLong("ordinal") <= 0 || "RUN_STATUS_ROLLED_BACK".equals(run.optString("status"))) continue;
            if (latest == null || run.optLong("ordinal") >= latest.optLong("ordinal")) latest = run;
        }
        return latest;
    }

    static boolean shellShortcut(JSONObject run) {
        return run.optBoolean("shellShortcut") || run.optString("prompt").trim().startsWith("!");
    }

    static int permissionRank(String mode) {
        return switch (mode) {
            case "RUNTIME_MODE_SUPERVISED" -> 1;
            case "RUNTIME_MODE_AUTO_EDITS" -> 2;
            case "RUNTIME_MODE_AUTO" -> 3;
            case "RUNTIME_MODE_FULL_ACCESS" -> 4;
            default -> 0;
        };
    }

    static boolean confirmed(JSONObject session, JSONObject failed, JSONObject reply) {
        if (reply == null || reply.optBoolean("queuedOffline") || reply.optBoolean("steeredActiveRun")
                || !SessionModelSettings.matchesTarget(session, object(reply, "session"))) return false;
        JSONObject run = object(reply, "run");
        String id = run.optString("runId");
        return !id.isEmpty() && !id.equals(failed.optString("runId"))
                && session.optString("sessionId").equals(run.optString("sessionId"));
    }

    private static JSONObject object(JSONObject from, String key) {
        JSONObject value = from == null ? null : from.optJSONObject(key);
        return value == null ? new JSONObject() : value;
    }

    private String t(String en, String zh) { return ui.t(en, zh); }
}
