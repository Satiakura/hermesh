package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;

import android.app.Activity;
import android.app.AlertDialog;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Suggest a first task for the approved agent, then follow that agent's first new session. */
final class AgentFirstTask {
    record Approved(PairingApprovalScan.Scope scope, String client, String grant, String name, String machine,
                    List<String> projects, List<String> agents, Instant submitted) {
        static Approved from(PairingApprovalScan.Scope scope, JSONObject request, JSONObject receipt,
                             String machine, List<String> projects, List<String> agents, Instant submitted) {
            String client = receipt == null ? "" : receipt.optString("clientId");
            String grant = receipt == null ? "" : receipt.optString("grantId");
            if (scope == null || !client.matches("c_[a-z2-7]{24}") || !client.equals(request.optString("subjectId"))
                    || !grant.matches("g_[0-9a-hjkmnp-tv-z]{26}")) return null;
            String name = request.optString("label").replaceAll("[\\p{Cc}\\p{Cf}\\s]+", " ").trim();
            int end = name.offsetByCodePoints(0, Math.min(48, name.codePointCount(0, name.length())));
            return new Approved(scope, client, grant, name.substring(0, end), machine,
                    List.copyOf(projects), List.copyOf(agents), submitted);
        }
    }

    private final Activity activity;
    private final HermeshUi ui;
    private final Supplier<JSONObject> world;
    private final Predicate<PairingApprovalScan.Scope> canFollow;
    private final Consumer<String> copy, share;
    private final BiConsumer<String, String> openSession;
    private Approved approved;
    private AlertDialog dialog;

    AgentFirstTask(Activity activity, HermeshUi ui, Supplier<JSONObject> world,
                   Predicate<PairingApprovalScan.Scope> canFollow, Consumer<String> copy, Consumer<String> share,
                   BiConsumer<String, String> openSession) {
        this.activity = activity;
        this.ui = ui;
        this.world = world;
        this.canFollow = canFollow;
        this.copy = copy;
        this.share = share;
        this.openSession = openSession;
    }

    void show(Approved result) {
        if (activity.isFinishing() || activity.isDestroyed() || !matches(result, world.get())) return;
        dismiss();
        approved = result;
        LinearLayout body = ui.column();
        body.setGravity(Gravity.CENTER_HORIZONTAL);
        ui.pad(body, 24, 18, 24, 10);
        ui.add(body, ui.pill(ui.t("✓ Connected", "✓ 已连接"), GREEN, GREEN_LIGHT), WRAP, WRAP);
        ui.space(body, 12);
        String name = result.name().isEmpty() ? ui.t("Agent", "智能体") : result.name();
        TextView title = ui.title(ui.t("“" + name + "” is connected", "“" + name + "”已连接"), 20);
        title.setGravity(Gravity.CENTER);
        ui.add(body, title, MATCH, WRAP);
        ui.space(body, 8);
        ui.add(body, ui.text(ui.t("Send it this to try it:", "可发送这条试用任务："), 14, MUTED, false), MATCH, WRAP);
        String prompt = suggestion(result);
        TextView words = ui.text(prompt, 16, INK, false);
        ui.pad(words, 14, 12, 14, 12);
        words.setTextIsSelectable(true);
        words.setBackground(ui.shape(LIGHT, 14, 0));
        ui.space(body, 10);
        ui.add(body, words, MATCH, WRAP);
        ui.space(body, 15);
        LinearLayout watching = ui.row();
        watching.setGravity(Gravity.CENTER_VERTICAL);
        ui.add(watching, new ProgressBar(activity, null, android.R.attr.progressBarStyleSmall), 18, 18);
        ui.space(watching, 8);
        ui.flex(watching, ui.text(ui.t("Its first new session opens here when it starts.",
                "它开始工作后，此处会打开它的新会话。"), 13, MUTED, false));
        ui.add(body, watching, MATCH, WRAP);
        ui.space(body, 16);
        ui.add(body, ui.action(ui.t("Copy task", "复制任务"), true, () -> {
            if (approved == result && matches(result, world.get())) copy.accept(prompt);
        }), MATCH, WRAP);
        ui.space(body, 6);
        ui.add(body, ui.action(ui.t("Share…", "分享…"), false, () -> {
            if (approved == result && matches(result, world.get())) share.accept(prompt);
        }), MATCH, WRAP);
        AlertDialog shown = new AlertDialog.Builder(activity).setTitle(ui.t("First task", "首次任务"))
                .setView(ui.scroll(body)).setPositiveButton(ui.t("Done", "完成"), null).create();
        dialog = shown;
        shown.setOnDismissListener(ignored -> { if (dialog == shown) dismiss(); });
        shown.show();
        update();
    }

    void update() {
        Approved picked = approved;
        if (picked == null) return;
        JSONObject snapshot = world.get();
        if (!matches(picked, snapshot)) {
            dismiss();
            return;
        }
        if (!snapshot.optJSONObject("status").optBoolean("relayConnected") || !canFollow.test(picked.scope())) return;
        JSONObject first = null;
        Instant earliest = null;
        JSONArray sessions = snapshot.optJSONArray("sessions");
        for (int i = 0; sessions != null && i < sessions.length(); i++) {
            JSONObject row = sessions.optJSONObject(i);
            if (row == null || row.optString("sessionId").isEmpty() || row.optBoolean("offlineQueued")
                    || !picked.client().equals(row.optString("createdBy")) || !picked.machine().equals(row.optString("machineId"))
                    || !picked.projects().contains(row.optString("projectId")) || !picked.agents().contains(row.optString("agent"))) continue;
            Instant created = timestamp(row.optString("createdAt"));
            if (created == null || created.isBefore(picked.submitted())) continue;
            if (earliest == null || created.isBefore(earliest)) {
                earliest = created;
                first = row;
            }
        }
        if (first == null) return;
        dismiss();
        openSession.accept(first.optString("sessionId"), picked.machine());
    }

    void dismiss() {
        AlertDialog old = dialog;
        dialog = null;
        approved = null;
        if (old != null) old.dismiss();
    }

    private String suggestion(Approved picked) {
        String agent = picked.agents().get(0);
        String project = picked.projects().get(0);
        return ui.t("Use Hermesh to have " + agent + " say hello to me in the " + project + " project.",
                "请用 Hermesh 让 " + agent + " 在 " + project + " 项目里向我打个招呼。");
    }

    private static boolean matches(Approved picked, JSONObject snapshot) {
        JSONObject status = snapshot.optJSONObject("status");
        if (status == null || !picked.scope().matches(status)) return false;
        JSONArray clients = snapshot.optJSONArray("clients");
        for (int i = 0; clients != null && i < clients.length(); i++) {
            JSONObject row = clients.optJSONObject(i);
            if (row != null && picked.grant().equals(row.optString("grantId"))) {
                Instant expires = timestamp(row.optString("expiresAt"));
                return picked.client().equals(row.optString("clientId")) && !row.optBoolean("revoked")
                        && (expires == null || expires.isAfter(Instant.now()));
            }
        }
        // The approved grant may not have appeared in Watch yet.
        return true;
    }

    private static Instant timestamp(String value) {
        try { return Instant.parse(value); }
        catch (DateTimeParseException invalid) { return null; }
    }
}
