package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.view.View;
import android.widget.Button;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import org.json.JSONArray;
import org.json.JSONObject;

/** One user-confirmed continuation of the exact failed coding turn. */
final class SessionFailureRecovery {
    static final String APPLY = "AndroidRecoverCodingTurn";
    private static final String QUOTA = "FAILURE_KIND_QUOTA";
    private static final Set<String> FAILURES = Set.of(QUOTA, "FAILURE_KIND_NETWORK", "FAILURE_KIND_RATE_LIMIT",
            "FAILURE_KIND_PROVIDER_ERROR", "FAILURE_KIND_TIMEOUT", "FAILURE_KIND_STALLED",
            "FAILURE_KIND_MODEL_UNAVAILABLE", "FAILURE_KIND_CONTEXT_OVERFLOW");
    private static final Pattern INVISIBLE = Pattern.compile("[\\p{Cc}\\p{Cf}]");

    interface Rpc {
        void call(String owner, String device, String method, JSONObject request,
                  BooleanSupplier current, SessionModelSettings.Result complete);
    }

    record Target(String owner, String device, String machine, String session, String run, String project,
                  String failure, String instance, String model, String runtime, String interaction, String agents) {}
    private record Model(String instance, String model, String agentLabel, String modelLabel) {}

    private final Activity activity;
    private final HermeshUi ui;
    private final Rpc rpc;
    private final Supplier<Target> current;
    private final SessionModelSettings.Applied applied;
    private Target actionTarget;
    private View action;
    private Flow flow;

    private static final class Flow {
        final Target target;
        final AtomicBoolean active = new AtomicBoolean(true);
        AlertDialog dialog;

        Flow(Target target) { this.target = target; }
    }

    SessionFailureRecovery(Activity activity, HermeshUi ui, Rpc rpc, Supplier<Target> current,
                           SessionModelSettings.Applied applied) {
        this.activity = activity;
        this.ui = ui;
        this.rpc = rpc;
        this.current = current;
        this.applied = applied;
    }

    View action(JSONObject project) {
        Target target = current.get();
        if (flow != null && !flow.target.equals(target)) dismiss();
        if (!Objects.equals(actionTarget, target)) {
            actionTarget = target;
            action = target == null ? null : ui.action(QUOTA.equals(target.failure())
                    ? t("Try another agent", "试用其他编码代理") : t("Try another model", "试用其他模型"),
                    false, () -> open(target, project));
        }
        return action;
    }

    void dismiss() {
        Flow old = flow;
        flow = null;
        if (old != null) {
            old.active.set(false);
            if (old.dialog != null) old.dialog.dismiss();
        }
    }

    private void open(Target target, JSONObject project) {
        if (flow != null || !target.equals(current.get()) || activity.isFinishing() || activity.isDestroyed()) return;
        Flow chosen = new Flow(target);
        flow = chosen;
        AlertDialog loading = new AlertDialog.Builder(activity).setTitle(t("Continue the failed turn", "继续失败轮次"))
                .setMessage(t("Reading available models on the execution machine…", "正在读取执行机器上的可用模型…"))
                .setNegativeButton(android.R.string.cancel, null).show();
        attach(chosen, loading);
        JSONObject request = new JSONObject(Map.of("machineId", target.machine(), "projectId", target.project(),
                "refresh", true));
        rpc.call(target.owner(), target.device(), "ListProviders", request, chosen.active::get, (reply, error) -> {
            if (!valid(chosen)) return;
            List<Model> models = error == null ? alternatives(target, project, reply) : List.of();
            if (models.isEmpty()) {
                loading.setMessage(error == null
                        ? t("No other suitable model is available on this machine.", "这台机器没有其他适用的模型。")
                        : t("Could not refresh this machine’s models.", "无法刷新这台机器的模型。"));
                return;
            }
            List<SessionPickerSearch.Row<Model>> rows = SessionPickerSearch.rows(models,
                    model -> model.agentLabel() + " · " + model.modelLabel(),
                    model -> List.of(model.agentLabel(), model.modelLabel(), model.instance(), model.model()));
            detachDialog(chosen);
            attach(chosen, SessionPickerSearch.show(activity, ui, t("Choose a recovery model", "选择继续任务的模型"),
                    SessionPickerSearch.Kind.MODEL, rows, null, next -> {
                        if (valid(chosen)) confirm(chosen, next);
                    }));
        });
    }

    private List<Model> alternatives(Target target, JSONObject project, JSONObject reply) {
        List<Model> models = new ArrayList<>();
        Set<List<String>> seen = new HashSet<>();
        for (JSONObject provider : StartSessionDialog.readyProviders(reply, project)) {
            String instance = provider.optString("instanceId");
            String compatibility = provider.optString("compatibility");
            if (QUOTA.equals(target.failure()) && target.instance().equals(instance)
                    || "COMPATIBILITY_STATUS_UNSUPPORTED".equals(compatibility)
                    || "COMPATIBILITY_STATUS_BROKEN".equals(compatibility)
                    || !supportsRuntime(provider, target.runtime())) continue;
            String agent = label(provider, "displayName", instance);
            for (JSONObject entry : StartSessionDialog.rows(provider, "models")) {
                String model = entry.optString("slug");
                if (model.isEmpty() || target.instance().equals(instance) && target.model().equals(model)
                        || !seen.add(List.of(instance, model))) continue;
                models.add(new Model(instance, model, agent, label(entry, "name", model)));
            }
        }
        return models;
    }

    private void confirm(Flow chosen, Model next) {
        Target target = chosen.target;
        String destination = next.agentLabel() + " · " + next.modelLabel();
        String notice = t("Continue with ", "将继续使用：") + destination + "\n\n"
                + t("A summary of this session may be sent to the selected provider so it can continue the task. "
                                + "The task continues in the existing workspace. Your draft is kept; "
                                + "this action does not attach the draft, quotes, or files.",
                        "为继续任务，会话摘要可能会发送给所选服务商。任务将在原工作区继续。你的草稿会保留；此次操作不会附带草稿、引用或文件。");
        detachDialog(chosen);
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(t("Continue the failed turn?", "继续失败轮次？")).setMessage(notice)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Continue task", "继续任务"), null).show();
        attach(chosen, dialog);
        Button confirm = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        Button cancel = dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
        String description = notice;
        confirm.setOnClickListener(view -> {
            if (!valid(chosen) || chosen.dialog != dialog || !confirm.isEnabled()) return;
            confirm.setEnabled(false);
            cancel.setEnabled(false);
            dialog.setCancelable(false);
            dialog.setMessage(description + "\n\n" + t("Waiting for the execution machine…", "正在等待执行机器…"));
            JSONObject request = new JSONObject(Map.of("machineId", target.machine(), "sessionId", target.session(),
                    "failedRunId", target.run(), "expectedFailureKind", target.failure(), "locale", t("en", "zh-CN"),
                    "modelSelection", new JSONObject(Map.of("instanceId", next.instance(), "model", next.model()))));
            rpc.call(target.owner(), target.device(), APPLY, request, chosen.active::get, (reply, error) -> {
                if (!valid(chosen) || chosen.dialog != dialog) return;
                if (error == null && confirmed(target, next, reply)) {
                    dismiss();
                    applied.accept(target.session(), reply);
                    return;
                }
                dialog.setCancelable(true);
                cancel.setText(t("Close", "关闭"));
                cancel.setEnabled(true);
                dialog.setMessage(description + "\n\n" + t(
                        "The machine did not confirm the continuation. Check this conversation before trying again.",
                        "执行机器未确认继续任务。请先查看会话，再决定是否重试。"));
            });
        });
    }

    private void attach(Flow selected, AlertDialog dialog) {
        selected.dialog = dialog;
        dialog.setOnDismissListener(ignored -> { if (flow == selected && selected.dialog == dialog) dismiss(); });
    }

    private void detachDialog(Flow selected) {
        AlertDialog old = selected.dialog;
        selected.dialog = null;
        if (old != null) old.dismiss();
    }

    private boolean valid(Flow selected) {
        return flow == selected && selected.active.get() && selected.target.equals(current.get())
                && !activity.isFinishing() && !activity.isDestroyed();
    }

    static boolean supported(JSONObject machine) {
        if (machine == null || !StartSessionDialog.reachable(machine)) return false;
        JSONArray abilities = object(machine, "status").optJSONArray("abilities");
        for (int i = 0; abilities != null && i < abilities.length(); i++) {
            if ("session_coding_recovery".equals(abilities.optString(i))) return true;
        }
        return false;
    }

    static Target target(String owner, String device, JSONObject session, JSONObject projection, JSONObject project) {
        if (owner.isEmpty() || device.isEmpty() || !SessionModelSettings.eligible(session) || projection == null
                || !SessionModelSettings.matchesTarget(session, object(projection, "session"))) return null;
        String status = session.optString("status"), machine = session.optString("machineId");
        String projectId = session.optString("projectId");
        if (projectId.isEmpty()) projectId = "scratch";
        if (!"scratch".equals(projectId) && (!projectId.equals(project.optString("projectId"))
                || !machine.equals(project.optString("machineId")))) return null;
        if (!("SESSION_STATUS_IDLE".equals(status) || "SESSION_STATUS_CRASHED".equals(status))
                || !session.optString("activeRunId").isEmpty() || !session.optString("pendingRequestId").isEmpty()
                || session.optBoolean("queueHeld") || session.optLong("queuedRunCount") != 0
                || session.optLong("activeBackgroundCount") != 0 || session.optLong("activeDaemonCount") != 0) return null;
        JSONObject run = SessionRetry.latestCodingRun(projection);
        if (run == null || !session.optString("sessionId").equals(run.optString("sessionId"))
                || !"RUN_STATUS_FAILED".equals(run.optString("status")) || run.optString("runId").isEmpty()
                || SessionRetry.shellShortcut(run)) return null;
        JSONObject author = object(run, "author");
        String authorId = author.optString("id");
        String failure = object(run, "failure").optString("kind");
        if (!"ACTOR_KIND_OWNER".equals(author.optString("kind")) || !("owner".equals(authorId) || owner.equals(authorId))
                || !FAILURES.contains(failure)
                || !failure.equals(object(object(session, "progress"), "lastFailure").optString("kind"))) return null;
        JSONObject original = object(run, "modelSelection");
        String instance = original.optString("instanceId"), model = original.optString("model");
        if (instance.isEmpty() || !SessionModelSettings.sameSelection(original,
                object(session, "modelSelection"))) return null;
        String runtime = session.optString("effectiveRuntimeMode", session.optString("runtimeMode"));
        String interaction = session.optString("interactionMode");
        int mode = SessionRetry.permissionRank(runtime), oldMode = SessionRetry.permissionRank(run.optString("runtimeMode"));
        if (mode == 0 || oldMode == 0 || mode > oldMode || !interaction.equals(run.optString("interactionMode"))) return null;
        return new Target(owner, device, machine, session.optString("sessionId"), run.optString("runId"), projectId,
                failure, instance, model, runtime, interaction, project.optString("agents"));
    }

    private static boolean supportsRuntime(JSONObject provider, String runtime) {
        JSONArray modes = object(provider, "capabilities").optJSONArray("supportedRuntimeModes");
        for (int i = 0; modes != null && i < modes.length(); i++) if (runtime.equals(modes.optString(i))) return true;
        return false;
    }

    private static boolean confirmed(Target target, Model next, JSONObject reply) {
        JSONObject session = object(reply, "session"), run = object(reply, "run");
        JSONObject model = object(run, "modelSelection");
        String id = run.optString("runId");
        return reply != null && !reply.optBoolean("queuedOffline") && !reply.optBoolean("steeredActiveRun")
                && target.machine().equals(session.optString("machineId"))
                && target.session().equals(session.optString("sessionId"))
                && target.session().equals(run.optString("sessionId")) && !id.isEmpty() && !id.equals(target.run())
                && target.run().equals(run.optString("recoveryOfRunId"))
                && next.instance().equals(model.optString("instanceId")) && next.model().equals(model.optString("model"));
    }

    private static String label(JSONObject row, String key, String fallback) {
        String text = INVISIBLE.matcher(row.optString(key)).replaceAll(" ").trim();
        if (text.isEmpty()) text = INVISIBLE.matcher(fallback).replaceAll(" ").trim();
        return text.length() <= 90 ? text : text.substring(0, 89) + "…";
    }

    private static JSONObject object(JSONObject from, String key) {
        JSONObject value = from == null ? null : from.optJSONObject(key);
        return value == null ? new JSONObject() : value;
    }

    private String t(String en, String zh) { return ui.t(en, zh); }
}
