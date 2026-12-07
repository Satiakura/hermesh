package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.widget.Button;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import org.json.JSONObject;

/** An explicit conversation fork which never dispatches the copied draft. */
final class SessionForkFromMessage {
    private static final String OWNER = "ACTOR_KIND_OWNER";
    private static final String SUPERVISED = "RUNTIME_MODE_SUPERVISED";
    private static final String WORKTREE = "WORKSPACE_WORKTREE";
    private static final String IDLE = "SESSION_STATUS_IDLE";
    private static final int MAX_DRAFT_BYTES = 32 << 10;

    interface Result { void complete(JSONObject result, String error); }
    interface Rpc { void invoke(String owner, String device, JSONObject request, Result result); }
    interface Listener {
        void forked(String owner, String device, String source, JSONObject fork, String draft);
        default void failed(String message) {}
    }

    private final Activity activity;
    private final HermeshUi ui;
    private final Supplier<JSONObject> status;
    private final Rpc rpc;
    private final Listener listener;
    private AlertDialog dialog;
    private Target lastTarget;
    private String lastCommand;

    SessionForkFromMessage(Activity activity, HermeshUi ui, Supplier<JSONObject> status, Rpc rpc, Listener listener) {
        this.activity = activity;
        this.ui = ui;
        this.status = status;
        this.rpc = rpc;
        this.listener = listener;
    }

    static boolean messageCandidate(JSONObject item) {
        return item != null && "TURN_ITEM_KIND_USER_MESSAGE".equals(item.optString("kind"))
                && OWNER.equals(value(item.optJSONObject("actor"), "kind"))
                && "completed".equals(item.optString("status")) && !item.optBoolean("streaming")
                && !item.optString("itemId").isEmpty() && !item.optString("runId").isEmpty()
                && sequence(item) > 0;
    }

    static boolean eligible(JSONObject session, JSONObject item) {
        if (session == null || !messageCandidate(item)) return false;
        String source = session.optString("sessionId");
        String model = value(session.optJSONObject("modelSelection"), "instanceId");
        String state = session.optString("status");
        String text = item.optString("text");
        return !source.isEmpty() && source.equals(item.optString("sessionId")) && !session.optString("machineId").isEmpty()
                && "owner".equals(session.optString("createdBy"))
                && OWNER.equals(value(session.optJSONObject("actor"), "kind"))
                && !model.isEmpty() && !"her".equals(model) && !"her".equals(session.optString("agent"))
                && WORKTREE.equals(value(session.optJSONObject("workspaceStrategy"), "mode"))
                && SUPERVISED.equals(session.optString("runtimeMode")) && SUPERVISED.equals(session.optString("effectiveRuntimeMode"))
                && (IDLE.equals(state) || "SESSION_STATUS_ARCHIVED".equals(state))
                && !session.optBoolean("offlineQueued")
                && session.optString("activeRunId").isEmpty() && session.optString("pendingRequestId").isEmpty()
                && session.optInt("queuedRunCount") == 0 && session.optInt("activeBackgroundCount") == 0
                && session.optInt("activeDaemonCount") == 0
                && !text.isBlank() && text.length() <= MAX_DRAFT_BYTES
                && text.getBytes(StandardCharsets.UTF_8).length <= MAX_DRAFT_BYTES;
    }

    void show(JSONObject session, JSONObject item) {
        if (!eligible(session, item) || dialog != null) return;
        JSONObject workspace = status.get();
        Target target = new Target(value(workspace, "ownerId"), value(workspace, "deviceKeyId"),
                session.optString("machineId"), session.optString("sessionId"),
                item.optString("itemId"), item.optString("runId"), sequence(item), item.optString("text"));
        if (!current(target)) return;
        String text = target.text();
        int previewLength = text.offsetByCodePoints(0, Math.min(180, text.codePointCount(0, text.length())));
        String preview = text.substring(0, previewLength) + (previewLength < text.length() ? "…" : "");
        AlertDialog shown = new AlertDialog.Builder(activity)
                .setTitle(ui.t("Fork from here?", "从这里分叉？"))
                .setMessage(ui.t("Create a separate worktree with the conversation and files from before this message. The message text goes into an unsent draft; its attachments and quotes are not copied.",
                        "在独立工作树中保留此消息之前的会话和文件。仅将消息正文放入未发送的草稿，不复制其附件和引用。")
                        + "\n\n" + preview)
                .setNegativeButton(ui.t("Cancel", "取消"), null)
                .setPositiveButton(ui.t("Create fork", "创建分叉"), null)
                .create();
        dialog = shown;
        shown.setOnDismissListener(ignored -> { if (dialog == shown) dialog = null; });
        shown.show();
        shown.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> submit(shown, target));
    }

    void dismiss() {
        AlertDialog shown = dialog;
        dialog = null;
        if (shown != null) shown.dismiss();
    }

    private void submit(AlertDialog shown, Target target) {
        Button submit = shown.getButton(AlertDialog.BUTTON_POSITIVE);
        if (dialog != shown || !submit.isEnabled()) return;
        if (!current(target)) {
            dismiss();
            return;
        }
        if (!target.equals(lastTarget)) {
            lastTarget = target;
            lastCommand = UUID.randomUUID().toString();
        }
        submit.setEnabled(false);
        JSONObject request = new JSONObject(Map.of("machineId", target.machine(), "sessionId", target.session(),
                "itemId", target.item(), "runId", target.run(), "itemSeq", target.seq(), "commandId", lastCommand));
        rpc.invoke(target.owner(), target.device(), request, (reply, error) -> {
            if (dialog != shown) return;
            if (!current(target)) {
                dismiss();
                return;
            }
            JSONObject fork = confirmedFork(target, reply);
            if (error != null || fork == null) {
                submit.setEnabled(true);
                listener.failed(error != null ? error : ui.t("The execution machine did not confirm this fork.", "执行环境未确认此次分叉。"));
                return;
            }
            lastTarget = null;
            lastCommand = null;
            dismiss();
            listener.forked(target.owner(), target.device(), target.session(), fork, target.text());
        });
    }

    private boolean current(Target target) {
        JSONObject now = status.get();
        return now != null && !target.owner().isEmpty() && !target.device().isEmpty()
                && target.owner().equals(now.optString("ownerId")) && target.device().equals(now.optString("deviceKeyId"))
                && !now.optBoolean("removed") && !now.optBoolean("signedOut") && now.optBoolean("relayConnected");
    }

    private static JSONObject confirmedFork(Target target, JSONObject reply) {
        if (reply == null || !target.item().equals(reply.optString("sourceItemId"))
                || !target.text().equals(reply.optString("draftText")) || reply.optLong("beforeRunOrdinal") < 1) return null;
        JSONObject session = reply.optJSONObject("session");
        if (session == null) return null;
        JSONObject lineage = session.optJSONObject("lineage");
        String destination = session.optString("sessionId");
        return !destination.isEmpty() && !destination.equals(target.session()) && target.machine().equals(session.optString("machineId"))
                && IDLE.equals(session.optString("status")) && session.optString("activeRunId").isEmpty()
                && SUPERVISED.equals(session.optString("runtimeMode")) && SUPERVISED.equals(session.optString("effectiveRuntimeMode"))
                && WORKTREE.equals(value(session.optJSONObject("workspaceStrategy"), "mode"))
                && target.session().equals(value(lineage, "parentSessionId")) && "fork".equals(value(lineage, "relationship"))
                && lineage.optLong("forkedFromRunOrdinal") + 1 == reply.optLong("beforeRunOrdinal") ? session : null;
    }

    private static String value(JSONObject object, String key) { return object == null ? "" : object.optString(key); }

    private static long sequence(JSONObject item) {
        try {
            // ProtoJSON sends the uint64 sequence as a string. Avoid JSONObject's double coercion.
            long value = Long.parseLong(item.optString("seq"));
            return value == Long.MAX_VALUE ? 0 : value;
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private record Target(String owner, String device, String machine, String session, String item, String run, long seq, String text) {}
}
