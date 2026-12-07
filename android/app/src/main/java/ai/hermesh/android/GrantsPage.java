package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static ai.hermesh.android.HermeshUi.*;

/** Reviews owner-signed agent grants. Approval never sends implicit scopes to the core. */
final class GrantsPage {
    static final String UPDATE_SCOPE = "AndroidUpdateClientGrantScope";
    static final String LIST_WAKES = "AndroidListAgentWakes";
    static final String STOP_WAKE = "AndroidStopAgentWake";
    static final String CHECK_WAKE = "AndroidCheckAgentWake";
    interface Rpc {
        void call(String method, JSONObject request, Result result);
    }

    interface Result {
        void complete(JSONObject response, String error);
    }

    static Runnable show(Activity activity, JSONObject world, Rpc rpc, Supplier<JSONObject> currentWorld,
                         Consumer<AgentFirstTask.Approved> approved) {
        return open(activity, world, rpc, currentWorld, approved)::dismiss;
    }

    static GrantsPage open(Activity activity, JSONObject world, Rpc rpc, Supplier<JSONObject> currentWorld,
                           Consumer<AgentFirstTask.Approved> approved) {
        return open(activity, world, rpc, currentWorld, approved, null, null);
    }

    static GrantsPage open(Activity activity, JSONObject world, Rpc rpc, Supplier<JSONObject> currentWorld,
                           Consumer<AgentFirstTask.Approved> approved, PairingDeferrals deferrals,
                           BiPredicate<PairingApprovalScan.Scope, JSONObject> putOff) {
        GrantsPage grants = new GrantsPage(activity, world, rpc, currentWorld, approved, deferrals, putOff);
        grants.show();
        return grants;
    }

    static void review(Activity activity, JSONObject world, JSONObject pairing, Rpc rpc, Supplier<JSONObject> currentWorld,
                       Consumer<AgentFirstTask.Approved> approved) {
        review(activity, world, pairing, rpc, currentWorld, approved, null, null);
    }

    static GrantsPage review(Activity activity, JSONObject world, JSONObject pairing, Rpc rpc,
                             Supplier<JSONObject> currentWorld, Consumer<AgentFirstTask.Approved> approved,
                             PairingDeferrals deferrals, BiPredicate<PairingApprovalScan.Scope, JSONObject> putOff) {
        GrantsPage grants = new GrantsPage(activity, world, rpc, currentWorld, approved, deferrals, putOff);
        grants.approve(pairing);
        return grants;
    }

    private static final String CLIENT_PAIRING = "PAIRING_KIND_CLIENT";
    private static final int[] DAYS = {7, 30, 90};
    private static final String[] SCOPE_FIELDS = {"machineIds", "projectIds", "agents"};

    private final Activity activity;
    private final Rpc rpc;
    private final Supplier<JSONObject> currentWorld;
    private final Consumer<AgentFirstTask.Approved> approved;
    private final PairingApprovalScan.Scope pairingScope;
    private final PairingDeferrals deferrals;
    private final BiPredicate<PairingApprovalScan.Scope, JSONObject> putOff;
    private final HermeshUi ui;
    private final LinearLayout content;
    private final Map<String, JSONObject> machines = new LinkedHashMap<>();
    private final String owner;
    private final String device;
    private boolean connected, mcpSupported;
    private List<JSONObject> clients, pairings;
    private boolean mcpAllowed, busy;
    private AlertDialog page, detailDialog, pairingGuide, scopeEditor, scopePicker;
    private AlertDialog pairingReview, pairingConfirmation;
    private int pairingReviewVersion;
    private GrantWakeHistory wakeHistory;

    private GrantsPage(Activity activity, JSONObject world, Rpc rpc, Supplier<JSONObject> currentWorld,
                       Consumer<AgentFirstTask.Approved> approved, PairingDeferrals deferrals,
                       BiPredicate<PairingApprovalScan.Scope, JSONObject> putOff) {
        this.activity = activity;
        this.rpc = rpc;
        this.currentWorld = currentWorld;
        this.approved = approved;
        this.deferrals = deferrals;
        this.putOff = putOff;
        ui = new HermeshUi(activity);
        content = body();
        JSONObject status = object(world, "status");
        pairingScope = PairingApprovalScan.Scope.from(status);
        owner = status.optString("ownerId");
        device = status.optString("deviceKeyId");
        setStatus(status);
        clients = rows(world, "clients");
        pairings = rows(world, "pairings");
        for (JSONObject machine : rows(world, "machines")) machines.put(machine.optString("machineId"), machine);
    }

    private void show() {
        page = new AlertDialog.Builder(activity).setTitle(t("Agent grants", "智能体授权"))
                .setView(ui.scroll(content))
                .setNeutralButton(t("Refresh", "刷新"), null)
                .setPositiveButton(android.R.string.ok, null).create();
        page.setOnDismissListener(ignored -> {
            dismissDetails();
            dismissPairingReview();
        });
        page.show();
        page.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> refresh(""));
        render("");
    }

    void dismiss() {
        dismissPairingReview();
        dismissDetails();
        if (pairingGuide != null) pairingGuide.dismiss();
        if (page != null) page.dismiss();
    }

    void update() {
        if (wakeHistory != null) wakeHistory.update();
        if (deferrals != null && !samePairingScope()) dismissPairingReview();
    }

    void dismissPairingReview() {
        ++pairingReviewVersion;
        if (pairingConfirmation != null) pairingConfirmation.dismiss();
        pairingConfirmation = null;
        if (pairingReview != null) pairingReview.dismiss();
        pairingReview = null;
    }

    private void dismissDetails() {
        dismissScope();
        closeWakeHistory();
        if (detailDialog != null) detailDialog.dismiss();
        detailDialog = null;
    }

    private void closeWakeHistory() {
        if (wakeHistory != null) wakeHistory.close();
        wakeHistory = null;
    }

    private void render(String message) {
        if (page == null || !page.isShowing()) return;
        content.removeAllViews();
        if (!message.isEmpty()) line(content, message, MUTED);
        if (!connected) line(content, t("Showing last known grants. Changes require a relay connection.",
                "显示上次同步的授权。修改授权需要连接中继。"), MUTED);
        if (busy) line(content, t("Working…", "正在处理…"), MUTED);
        if (boundStatus(currentWorld.get()) != null) {
            action(content, t("Connect an agent", "连接智能体"), this::showPairingGuide);
        }
        List<JSONObject> pending = pairings.stream()
                .filter(p -> CLIENT_PAIRING.equals(p.optString("kind"))
                        && (deferrals == null || !deferrals.hidden(pairingScope, p))).collect(Collectors.toList());
        if (!pending.isEmpty()) {
            section(t("Requests to connect", "连接请求"));
            for (JSONObject p : pending) {
                action(content, t("Review ", "审查 ") + label(p), () -> approve(p));
            }
        }
        section(t("CLI connections", "CLI 连接"));
        grantRows(false);
        section(t("MCP connections", "MCP 连接"));
        line(content, mcpAllowed ? t("Enabled. The MCP server holds these agents’ keys.",
                "已启用。MCP 服务器持有这些智能体的密钥。")
                : t("MCP connections are off.", "MCP 连接已关闭。"), MUTED);
        grantRows(true);
        if (connected && mcpSupported && !busy) {
            action(content, mcpAllowed ? t("Turn off MCP connections", "关闭 MCP 连接")
                            : t("Allow MCP connections…", "允许 MCP 连接…"), this::confirmMcp);
        }
    }

    private void grantRows(boolean mcp) {
        boolean any = false;
        for (JSONObject c : clients) {
            if (c.optBoolean("revoked") || mcp != !c.optString("custodian").isEmpty()) continue;
            any = true;
            action(content, label(c) + " · " + state(c), () -> detail(c));
        }
        if (!any) line(content, t("No grants.", "暂无授权。"), MUTED);
    }

    private void detail(JSONObject c) {
        closeWakeHistory();
        LinearLayout details = body();
        line(details, state(c), INK);
        line(details, expiry(c), MUTED);
        line(details, scope(object(c, "spec")), MUTED);
        String custodian = c.optString("custodian");
        if (!custodian.isEmpty()) line(details, t("Key held by: ", "密钥托管方：") + custodian, AMBER);
        String fingerprint = c.optString("fingerprint");
        if (!fingerprint.isEmpty()) line(details, t("Fingerprint: ", "指纹：") + fingerprint, MUTED);
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(label(c))
                .setView(ui.scroll(details)).setPositiveButton(android.R.string.ok, null).create();
        if (c.optString("herMachineId").isEmpty()) showActivitySummary(details, c);
        String id = c.optString("grantId");
        if (connected && !busy && !id.isEmpty()) {
            action(details, t("Rename…", "重命名…"), () -> {
                dialog.dismiss();
                rename(c);
            });
            if (editableGrant(c)) {
                action(details, t("Change What It Can Use…", "修改授权范围…"), () -> {
                    if (detailDialog != dialog || !dialog.isShowing()) return;
                    dialog.dismiss();
                    changeScope(c);
                });
            }
            if (c.optString("herMachineId").isEmpty() && completeScope(object(c, "spec"))) {
                action(details, t("Renew with the same access…", "保留现有访问范围并续期…"), () -> {
                    dialog.dismiss();
                    renew(c);
                });
            }
            if (c.optString("herMachineId").isEmpty()) {
                action(details, t("Disconnect and revoke…", "断开并撤销授权…"), () -> {
                    dialog.dismiss();
                    confirmRevoke(c);
                });
            }
        }
        detailDialog = dialog;
        dialog.setOnDismissListener(d -> {
            if (detailDialog == dialog) {
                detailDialog = null;
                closeWakeHistory();
            }
        });
        dialog.show();
        String clientId = c.optString("clientId");
        if (validWakeTarget(owner, device, id, clientId) && currentWakeGrant(id, clientId)) {
            BigInteger version = grantVersion(c);
            GrantWakeHistory.Checker checker = version.signum() == 0 ? null
                    : (name, revision, result) -> wakeRpc(CHECK_WAKE, id, clientId,
                            json("owner", owner, "device", device, "grantId", id, "clientId", clientId,
                                    "name", name, "revision", revision, "grantVersion", version.toString()), result);
            wakeHistory = GrantWakeHistory.mount(activity, details, label(c), clientId, id,
                    () -> page.isShowing() && detailDialog == dialog && dialog.isShowing()
                            && currentWakeGrant(id, clientId, version),
                    result -> wakeRpc(LIST_WAKES, id, clientId,
                            json("owner", owner, "device", device, "grantId", id, "clientId", clientId), result),
                    (name, revision, result) -> wakeRpc(STOP_WAKE, id, clientId,
                            json("owner", owner, "device", device, "grantId", id, "clientId", clientId,
                                    "name", name, "revision", revision), result), checker);
        }
    }

    private void wakeRpc(String method, String grant, String client, JSONObject request, GrantWakeHistory.Result result) {
        if (!currentWakeGrant(grant, client, CHECK_WAKE.equals(method) ? grantVersion(request) : BigInteger.ZERO)) {
            result.complete(null, "The selected grant changed.");
            return;
        }
        rpc.call(method, request, (reply, error) -> {
            boolean valid = error == null && reply != null && grant.equals(reply.opt("grantId"))
                    && client.equals(reply.opt("clientId")) && reply.optJSONArray("wakes") != null;
            result.complete(valid ? reply : null, valid ? null : "Wake status unavailable.");
        });
    }

    static boolean validWakeTarget(String owner, String device, String grant, String client) {
        return owner.matches("o_[a-z2-7]{24}") && device.matches("[a-z2-7]{52}")
                && grant.matches("g_[0-7][0-9a-hjkmnp-tv-z]{25}") && client.matches("c_[a-z2-7]{24}");
    }

    private boolean currentWakeGrant(String grant, String client) {
        return currentWakeGrant(grant, client, BigInteger.ZERO);
    }

    private boolean currentWakeGrant(String grant, String client, BigInteger version) {
        JSONObject snapshot = currentWorld.get();
        JSONObject status = boundStatus(snapshot);
        if (status == null || pairingScope == null || !pairingScope.matches(status)
                || !status.optBoolean("relayConnected")) return false;
        JSONObject row = exactGrant(rows(snapshot, "clients"), grant);
        if (row == null || !client.equals(row.opt("clientId")) || row.optBoolean("revoked")
                || version.signum() != 0 && !version.equals(grantVersion(row))) return false;
        String expiry = row.optString("expiresAt");
        Instant until = instant(expiry);
        return expiry.isEmpty() || until != null && until.isAfter(Instant.now());
    }

    private JSONObject boundStatus(JSONObject snapshot) {
        JSONObject status = object(snapshot, "status");
        if (owner.isEmpty() || device.isEmpty() || !owner.equals(status.optString("ownerId"))
                || !device.equals(status.optString("deviceKeyId")) || status.optBoolean("signedOut")
                || status.optBoolean("removed")) return null;
        return status;
    }

    private void showPairingGuide() {
        if (pairingGuide != null && pairingGuide.isShowing()) return;
        AlertDialog guide = AgentPairingGuide.show(activity, () -> boundStatus(currentWorld.get()));
        if (guide == null) return;
        pairingGuide = guide;
        guide.setOnDismissListener(c -> {
            if (pairingGuide == guide) pairingGuide = null;
        });
    }

    private void showActivitySummary(LinearLayout details, JSONObject selected) {
        JSONObject snapshot = currentWorld.get();
        JSONObject status = boundStatus(snapshot);
        if (status == null) return;
        String grantId = selected.optString("grantId");
        String clientId = selected.optString("clientId");
        if (grantId.isEmpty() || clientId.isEmpty()) return;
        JSONObject grant = rows(snapshot, "clients").stream().filter(c -> grantId.equals(c.optString("grantId"))
                && clientId.equals(c.optString("clientId")) && !c.optBoolean("revoked")
                && c.optString("herMachineId").isEmpty()).findFirst().orElse(null);
        if (grant == null) return;

        GrantActivity.Summary usage = GrantActivity.summarize(grant, rows(snapshot, "sessions"),
                Instant.now(), ZoneId.systemDefault());
        line(details, t("Grant activity", "授权活动"), INK);
        line(details, t("Last online: ", "上次在线：") + (status.optBoolean("relayConnected")
                && grant.optBoolean("online") ? t("Now", "现在") : dateTime(usage.lastOnline())), MUTED);
        line(details, t("Last known use: ", "上次已知使用：") + dateTime(usage.lastUsed()), MUTED);
        line(details, t("Synced sessions: ", "已同步会话：") + usage.today() + t(" updated today · ", " 个今日更新 · ")
                + usage.total() + t(" loaded", " 个已加载"), MUTED);
        if (snapshot.optBoolean("hasEarlierSessions") || !status.optBoolean("relayConnected")
                || rows(snapshot, "machines").stream().anyMatch(machine -> !machine.optBoolean("online")
                        || machine.optBoolean("syncing") || !machine.optString("unreachable").isEmpty())) {
            line(details, t("Older or offline sessions may be missing.", "较早的会话或离线机器上的会话可能尚未同步。"), MUTED);
        }
        if (usage.recent().isEmpty()) {
            line(details, t("No synced sessions from this agent.", "还没有同步到该智能体发起的会话。"), MUTED);
            return;
        }
        line(details, t("Recently synced sessions", "最近同步的会话"), INK);
        for (GrantActivity.Session session : usage.recent()) {
            line(details, session.title().isBlank() ? t("Untitled session", "未命名会话") : session.title(), INK);
            String target = machineName(session.machine()) + (session.project().isBlank() ? "" : " / " + session.project());
            line(details, target + " · " + dateTime(session.updated()), MUTED);
        }
    }

    private void approve(JSONObject p) {
        if (!CLIENT_PAIRING.equals(p.optString("kind")) || p.optString("code").isEmpty()) return;
        if (deferrals != null && (!samePairingScope() || deferrals.hidden(pairingScope, p))) return;
        Instant expires = instant(p.optString("expiresAt"));
        if (expires != null && !expires.isAfter(Instant.now())) {
            notify(t("This request has expired.", "此请求已过期。"));
            return;
        }
        if (busy) return;
        dismissPairingReview();
        if (!connected) {
            pairingUnavailable(p, t("A relay connection is required to approve a grant.", "批准授权需要连接中继。"));
            return;
        }
        boolean held = !p.optString("custodian").isEmpty();
        if (held && !mcpAllowed) {
            pairingUnavailable(p, t("MCP connections are off. Review the separate MCP setting first.",
                    "MCP 连接已关闭。请先检查独立的 MCP 设置。"));
            return;
        }
        String code = p.optString("verificationCode");
        if (!p.optBoolean("confirmed") && code.isEmpty()) {
            pairingUnavailable(p, t("This request does not provide a code to compare.", "此请求未提供可核对的验证码。"));
            return;
        }
        int version = pairingReviewVersion;
        busy = true;
        render("");
        read("ListMachines", (response, error) -> {
            busy = false;
            if (activity.isFinishing() || activity.isDestroyed() || (page != null && !page.isShowing())) return;
            render("");
            if (version != pairingReviewVersion || deferrals != null && !samePairingScope()) return;
            if (response == null || error != null) {
                pairingUnavailable(p, t("Could not load machines.", "无法加载机器。"));
                return;
            }
            List<String> eligible = new ArrayList<>();
            for (JSONObject machine : rows(response, "machines")) {
                String id = machine.optString("machineId");
                if (validMachine(id) && !providers(machine).isEmpty() && !eligible.contains(id)) {
                    machines.put(id, machine);
                    eligible.add(id);
                }
            }
            if (eligible.isEmpty()) {
                pairingUnavailable(p, t("No online machines have an available coding agent.", "在线机器上没有可用的编码智能体。"));
                return;
            }
            reviewScope(p, held, code, eligible);
        });
    }

    private boolean samePairingScope() {
        return pairingScope != null && pairingScope.matches(object(currentWorld.get(), "status"));
    }

    private boolean canPutOff(JSONObject p) {
        return deferrals != null && putOff != null && samePairingScope() && deferrals.eligible(pairingScope, p)
                && !deferrals.hidden(pairingScope, p);
    }

    private void pairingUnavailable(JSONObject p, String reason) {
        if (!canPutOff(p)) {
            notify(reason);
            return;
        }
        LinearLayout form = body();
        line(form, reason, MUTED);
        line(form, p.optString("hostname"), MUTED);
        line(form, p.optString("platform"), MUTED);
        line(form, p.optString("fingerprint"), MUTED);
        showPairingReview(p, new AlertDialog.Builder(activity).setTitle(t("Approve ", "批准 ") + label(p))
                .setView(ui.scroll(form)).setNegativeButton(android.R.string.cancel, null));
    }

    private AlertDialog showPairingReview(JSONObject p, AlertDialog.Builder builder) {
        if (canPutOff(p)) builder.setNeutralButton(PairingDeferrals.action(ui), null);
        AlertDialog prompt = builder.create();
        pairingReview = prompt;
        prompt.show();
        if (prompt.getButton(AlertDialog.BUTTON_NEUTRAL) != null) {
            prompt.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view -> {
                if (!canPutOff(p) || pairingReview != prompt || !prompt.isShowing()) return;
                if (pairingConfirmation != null && pairingConfirmation.isShowing()) return;
                pairingConfirmation = PairingDeferrals.confirm(activity, ui, () -> {
                    if (pairingReview != prompt || !prompt.isShowing() || !canPutOff(p)) return;
                    // A list row may have changed while the confirmation was open. A lookup can arrive before list sync.
                    List<JSONObject> current = rows(currentWorld.get(), "pairings").stream()
                            .filter(row -> p.optString("code").equals(row.optString("code")))
                            .collect(Collectors.toList());
                    if (current.isEmpty() ? page != null
                            : current.size() != 1 || !deferrals.sameRequest(pairingScope, p, current.get(0))) return;
                    if (putOff.test(pairingScope, p)) {
                        dismissPairingReview();
                        render("");
                    }
                });
            });
        }
        prompt.setOnDismissListener(ignored -> {
            if (pairingReview == prompt) dismissPairingReview();
        });
        return prompt;
    }

    private void reviewScope(JSONObject p, boolean held, String code, List<String> eligible) {
        LinearLayout form = body();
        line(form, t("Check who is connecting before granting access.", "授权前，请核对连接方的身份。"), INK);
        line(form, p.optString("hostname"), MUTED);
        line(form, p.optString("platform"), MUTED);
        line(form, p.optString("fingerprint"), MUTED);
        if (held) line(form, t("Server holding this agent’s key: ", "持有此智能体密钥的服务器：")
                + p.optString("custodian"), AMBER);
        CheckBox verified = new CheckBox(activity);
        verified.setText(p.optBoolean("confirmed")
                ? t("I recognize this account-confirmed request", "我认识这条已通过账号确认的请求")
                : t("I checked the requesting agent shows code ", "我确认请求方显示的验证码为 ") + code);
        ui.add(form, verified, MATCH, WRAP);
        line(form, t("Machine", "机器"), INK);
        List<String> machineLabels = new ArrayList<>();
        machineLabels.add(t("Choose a machine", "选择一台机器"));
        List<String> names = eligible.stream().map(this::machineName).collect(Collectors.toList());
        for (int i = 0; i < eligible.size(); i++) {
            String name = names.get(i);
            machineLabels.add(names.indexOf(name) == names.lastIndexOf(name)
                    ? name : name + " · " + eligible.get(i));
        }
        Spinner machineChoice = spinner(form, machineLabels);
        line(form, t("Projects", "项目"), INK);
        LinearLayout projectOptions = ui.column();
        ui.add(form, projectOptions, MATCH, WRAP);
        line(form, t("Coding agents", "编码智能体"), INK);
        LinearLayout agentOptions = ui.column();
        ui.add(form, agentOptions, MATCH, WRAP);
        line(form, t("Select at least one project and one coding agent. The grant covers the selected coding agents in the selected projects.",
                "请至少选择一个项目和一个编码智能体。授权仅适用于选中项目中的选中智能体。"), MUTED);
        line(form, t("Valid for", "有效期"), INK);
        Spinner lifetime = lifetime(form);
        line(form, t("One concurrent session, with supervised permissions. Edits and commands follow the machine’s approval rules. The agent sees only its own sessions.",
                "最多同时进行一个会话，权限上限为受监督模式。修改文件和运行命令遵循机器上的审批规则。智能体只能查看自己的会话。"), MUTED);
        AlertDialog prompt = showPairingReview(p, new AlertDialog.Builder(activity).setTitle(t("Approve ", "批准 ") + label(p))
                .setView(ui.scroll(form)).setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Review and sign", "审查并签名"), null));
        Map<String, CheckBox> projectChecks = new LinkedHashMap<>();
        Map<String, CheckBox> agentChecks = new LinkedHashMap<>();
        // Discard responses from earlier choices, including switching away and back.
        int[] selectionVersion = {0};
        String[] loadedMachine = {""};
        Runnable check = () -> prompt.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(
                verified.isChecked() && !loadedMachine[0].isEmpty()
                        && loadedMachine[0].equals(selectedMachine(machineChoice, eligible))
                        && projectChecks.values().stream().anyMatch(CheckBox::isChecked)
                        && agentChecks.values().stream().anyMatch(CheckBox::isChecked));
        verified.setOnCheckedChangeListener((view, checked) -> check.run());
        selection(machineChoice, () -> {
            int version = ++selectionVersion[0];
            loadedMachine[0] = "";
            projectOptions.removeAllViews();
            agentOptions.removeAllViews();
            projectChecks.clear();
            agentChecks.clear();
            check.run();
            String machine = selectedMachine(machineChoice, eligible);
            if (machine.isEmpty()) return;
            line(projectOptions, t("Loading projects…", "正在加载项目…"), MUTED);
            read("ListProjects", json("machineId", machine), (response, error) -> {
                if (!prompt.isShowing() || version != selectionVersion[0]
                        || !machine.equals(selectedMachine(machineChoice, eligible))) return;
                projectOptions.removeAllViews();
                if (response == null || error != null || rows(response, "unreachable").stream()
                        .anyMatch(row -> machine.equals(row.optString("machineId")))) {
                    line(projectOptions, error == null
                            ? t("This machine’s projects are unavailable. Reopen the approval to retry.",
                                    "无法加载这台机器的项目。请重新打开授权后重试。") : error, AMBER);
                    return;
                }
                List<String> ids = rows(response, "projects").stream()
                        .filter(row -> machine.equals(row.optString("machineId")))
                        .map(row -> row.optString("projectId"))
                        .filter(id -> id.matches("[a-z0-9][a-z0-9._-]{0,63}") && !"scratch".equals(id))
                        .distinct().sorted().collect(Collectors.toList());
                if (ids.isEmpty()) {
                    line(projectOptions, t("This machine has no registered projects.", "这台机器没有已注册的项目。"), MUTED);
                    return;
                }
                choices(projectOptions, projectChecks, ids, check);
                choices(agentOptions, agentChecks, providers(machines.get(machine)), check);
                loadedMachine[0] = machine;
                check.run();
            });
        });
        check.run();
        prompt.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (pairingReview != prompt || deferrals != null && !samePairingScope()) return;
            String machine = selectedMachine(machineChoice, eligible);
            List<String> projects = checked(projectChecks);
            List<String> agents = checked(agentChecks);
            if (!verified.isChecked() || !validMachine(machine) || !machine.equals(loadedMachine[0])
                    || projects.isEmpty() || agents.isEmpty()) return;
            JSONObject spec = json("label", p.optString("label"),
                    "machineIds", new JSONArray(List.of(machine)),
                    "projectIds", new JSONArray(projects),
                    "agents", new JSONArray(agents),
                    "ttlDays", DAYS[Math.max(0, lifetime.getSelectedItemPosition())],
                    "taskVisibility", "TASK_VISIBILITY_OWN", "maxConcurrentSessions", 1,
                    "maxRuntimeMode", "RUNTIME_MODE_SUPERVISED");
            prompt.dismiss();
            String requestCode = p.optString("code");
            Instant submitted = Instant.now();
            write("ApproveClientPairing", json("code", requestCode, "spec", spec), response -> {
                pairings.removeIf(row -> requestCode.equals(row.optString("code")));
                refresh(t("Grant approved.", "授权已批准。"));
                AgentFirstTask.Approved first = AgentFirstTask.Approved.from(pairingScope, p, response,
                        machine, projects, agents, submitted);
                if (first != null) approved.accept(first);
            });
        });
    }

    private void rename(JSONObject c) {
        LinearLayout form = body();
        EditText name = ui.input(t("Name", "名称"), false);
        name.setText(c.optString("label"));
        ui.add(form, name, MATCH, WRAP);
        AlertDialog prompt = new AlertDialog.Builder(activity).setTitle(t("Rename agent", "重命名智能体"))
                .setView(form).setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Rename", "重命名"), null).create();
        prompt.show();
        prompt.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String label = name.getText().toString().replaceAll("[\\p{Z}\\s\\p{Cc}]+", " ").strip();
            if (label.isEmpty() || label.getBytes(StandardCharsets.UTF_8).length > 64) {
                name.setError(t("Enter a name of up to 64 UTF-8 bytes.", "名称不得超过 64 个 UTF-8 字节。"));
                return;
            }
            prompt.dismiss();
            write("RenameClient", json("grantId", c.optString("grantId"), "label", label),
                    response -> refresh(t("Agent renamed.", "智能体已重命名。")));
        });
    }

    private void changeScope(JSONObject selected) {
        if (!scopeCurrent() || busy || !editableGrant(selected)) return;
        dismissScope();
        GrantScope before = GrantScope.from(selected.optJSONObject("spec"));
        GrantScope[] chosen = {before};
        LinearLayout form = body();
        line(form, t("Every selected agent can use every selected project ID on every selected computer. “All” includes future additions.",
                "每个选中的智能体可在所有选中电脑上使用每个选中项目 ID。「全部」包括以后新增的项。"), INK);
        TextView selection = ui.text("", 14, INK, false);
        TextView status = ui.text(t("Reading workspace access…", "正在读取工作台范围…"), 14, MUTED, false);
        TextView[] pickers = new TextView[SCOPE_FIELDS.length];
        List<Set<String>> choices = List.of(new TreeSet<>(), new TreeSet<>(), new TreeSet<>());
        boolean[] loaded = {false};
        AlertDialog prompt = new AlertDialog.Builder(activity)
                .setTitle(t("What “" + label(selected) + "” can use", "「" + label(selected) + "」的授权范围"))
                .setView(ui.scroll(form)).setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Review and sign", "审查并签名"), null).create();
        scopeEditor = prompt;
        prompt.setOnDismissListener(ignored -> { if (scopeEditor == prompt) dismissScope(); });
        Runnable render = () -> {
            for (int i = 0; i < pickers.length; i++) {
                pickers[i].setText(scopeTitle(i) + ": " + access(chosen[0].fields().get(i)));
                pickers[i].setEnabled(loaded[0]);
            }
            JSONObject spec = scopeSpec(selected, chosen[0]);
            selection.setText(scope(spec, true) + "\n" + expiry(selected));
            prompt.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(loaded[0] && !chosen[0].equals(before));
        };
        for (int i = 0; i < pickers.length; i++) {
            int field = i;
            addScopeCandidates(choices.get(i), before.fields().get(i));
            pickers[i] = ui.action(scopeTitle(i), false, () -> {
                if (!currentScopeEditor(prompt) || !loaded[0]) return;
                pickScope(prompt, field, choices.get(field), chosen[0].fields().get(field), items -> {
                    chosen[0] = chosen[0].with(field, items);
                    render.run();
                });
            });
            ui.add(form, pickers[i], MATCH, WRAP);
            ui.space(form, 7);
        }
        ui.add(form, selection, MATCH, WRAP);
        ui.space(form, 7);
        ui.add(form, status, MATCH, WRAP);
        prompt.show();
        render.run();
        prompt.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            if (!currentScopeEditor(prompt)) {
                if (scopeEditor == prompt) dismissScope();
                return;
            }
            if (busy || !loaded[0] || chosen[0].equals(before)) return;
            GrantScope change = chosen[0];
            dismissScope();
            verifyScopeChange(selected, change);
        });
        read("ListMachines", (response, error) -> {
            if (!currentScopeEditor(prompt)) return;
            if (error != null || response == null || response.has("machines") && !(response.opt("machines") instanceof JSONArray)) {
                scopeLoadFailed(status);
                return;
            }
            Set<String> machinesRead = new TreeSet<>();
            for (JSONObject machine : rows(response, "machines")) {
                String id = machine.optString("machineId");
                if (!validMachine(id) || !machinesRead.add(id)) continue;
                choices.get(0).add(id);
                machines.put(id, machine);
                choices.get(2).addAll(providers(machine));
            }
            read("ListProjects", (projects, projectsError) -> {
                if (!currentScopeEditor(prompt)) return;
                if (projectsError != null || projects == null || projects.has("projects")
                        && !(projects.opt("projects") instanceof JSONArray)) {
                    scopeLoadFailed(status);
                    return;
                }
                for (JSONObject project : rows(projects, "projects")) {
                    String id = project.optString("projectId");
                    if (machinesRead.contains(project.optString("machineId")) && validScopeID(1, id)) choices.get(1).add(id);
                }
                loaded[0] = true;
                status.setText(t("Continuing opens Android’s signing review for the exact new grant.",
                        "继续后，在 Android 签名审核中核对这份新授权。"));
                render.run();
            });
        });
    }

    private void pickScope(AlertDialog parent, int field, Set<String> candidates, List<String> initial,
                           Consumer<List<String>> apply) {
        if (scopePicker != null) return;
        List<String> ids = new ArrayList<>();
        ids.add("*");
        ids.addAll(candidates);
        String[] names = ids.stream().map(id -> "*".equals(id)
                ? t("All, including future additions", "全部，包括以后新增的项") : scopeChoiceLabel(field, id))
                .toArray(String[]::new);
        boolean[] checked = new boolean[ids.size()];
        for (int i = 0; i < ids.size(); i++) checked[i] = initial.contains(ids.get(i));
        AlertDialog picker = new AlertDialog.Builder(activity).setTitle(scopeTitle(field))
                .setMultiChoiceItems(names, checked, (dialog, index, enabled) -> {
                    if (scopePicker != dialog || !currentScopeEditor(parent)) return;
                    checked[index] = enabled;
                    if (enabled) {
                        if (index == 0) {
                            for (int i = 1; i < checked.length; i++) checked[i] = false;
                        } else checked[0] = false;
                    }
                    AlertDialog list = (AlertDialog) dialog;
                    for (int i = 0; i < checked.length; i++) list.getListView().setItemChecked(i, checked[i]);
                    list.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(hasScopeSelection(checked));
                }).setNegativeButton(android.R.string.cancel, null).setPositiveButton(t("Use selection", "使用所选范围"), null)
                .create();
        scopePicker = picker;
        picker.setOnDismissListener(ignored -> { if (scopePicker == picker) scopePicker = null; });
        picker.show();
        picker.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            if (scopePicker != picker || !currentScopeEditor(parent) || !hasScopeSelection(checked)) return;
            List<String> values = new ArrayList<>();
            for (int i = 0; i < ids.size(); i++) if (checked[i]) values.add(ids.get(i));
            scopePicker = null;
            picker.dismiss();
            apply.accept(List.copyOf(values));
        });
    }

    private void verifyScopeChange(JSONObject reviewed, GrantScope chosen) {
        if (!scopeCurrent() || busy) return;
        busy = true;
        render("");
        read("ListClients", (response, error) -> {
            busy = false;
            if (!scopeCurrent()) return;
            if (response == null || error != null) {
                render(t("Could not verify the current grant. Reopen it to try again.", "无法核对当前授权，请重新打开再试。"));
                return;
            }
            clients = rows(response, "clients");
            JSONObject current = exactGrant(clients, reviewed.optString("grantId"));
            if (!editableGrant(current) || !sameGrantRevision(reviewed, current)) {
                render(t("This grant changed. Open it again before editing.", "此授权已更改，请重新打开再编辑。"));
                return;
            }
            JSONObject spec = scopeSpec(current, chosen);
            write(UPDATE_SCOPE, json("owner", owner, "device", device,
                            "grantId", current.optString("grantId"), "clientId", current.optString("clientId"),
                            "expectedVersion", grantVersion(current).toString(),
                            "machineIds", spec.optJSONArray("machineIds"), "projectIds", spec.optJSONArray("projectIds"),
                            "agents", spec.optJSONArray("agents")),
                    receipt -> verifyScopeReceipt(current, spec, receipt));
        });
    }

    private void verifyScopeReceipt(JSONObject previous, JSONObject expected, JSONObject receipt) {
        if (!scopeCurrent()) return;
        BigInteger next = grantVersion(previous).add(BigInteger.ONE);
        if (!next.equals(grantVersion(receipt))) {
            refresh(t("Could not confirm the grant update. Check the latest access before retrying.",
                    "无法确认授权已更新，请先查看最新授权范围再试。"));
            return;
        }
        busy = true;
        String success = withAcks(t("Grant access updated.", "授权范围已更新。"), receipt);
        read("ListClients", (response, error) -> {
            busy = false;
            if (!scopeCurrent()) return;
            if (response != null && error == null) clients = rows(response, "clients");
            JSONObject result = exactGrant(clients, previous.optString("grantId"));
            JSONObject spec = result == null ? null : result.optJSONObject("spec");
            if (result != null && !result.optBoolean("revoked") && next.equals(grantVersion(result))
                    && previous.optString("clientId").equals(result.optString("clientId"))
                    && previous.optString("expiresAt").equals(result.optString("expiresAt")) && sameSpec(expected, spec)) {
                render(success);
            } else {
                // The native success already verified the signed grant at the relay.
                render(join(success, t("Refresh to load the latest grant in this list.", "刷新列表可查看最新授权。")));
            }
        });
    }

    private boolean scopeCurrent() {
        JSONObject status = boundStatus(currentWorld.get());
        return connected && page != null && page.isShowing() && !activity.isFinishing() && !activity.isDestroyed()
                && status != null && status.optBoolean("relayConnected");
    }

    private boolean currentScopeEditor(AlertDialog prompt) {
        return scopeEditor == prompt && prompt.isShowing() && scopeCurrent();
    }

    private void dismissScope() {
        AlertDialog picker = scopePicker, editor = scopeEditor;
        scopePicker = scopeEditor = null;
        if (picker != null) picker.dismiss();
        if (editor != null) editor.dismiss();
    }

    private String scopeTitle(int index) {
        return switch (index) {
            case 0 -> t("Machines", "机器");
            case 1 -> t("Project IDs", "项目 ID");
            default -> t("Coding agents", "编码智能体");
        };
    }

    private String scopeChoiceLabel(int index, String id) {
        String name = index == 0 ? machineName(id) : id;
        return id.equals(name) ? id : name + " · " + id;
    }

    private void scopeLoadFailed(TextView status) {
        status.setText(t("Could not read the workspace’s access options. Close and try again.",
                "无法读取工作台的授权选项，请关闭后重试。"));
    }

    private static boolean hasScopeSelection(boolean[] flags) {
        for (boolean flag : flags) if (flag) return true;
        return false;
    }

    private static void addScopeCandidates(Set<String> choices, List<String> old) {
        for (String id : old) if (!"*".equals(id)) choices.add(id);
    }

    private static boolean validScopeID(int field, String id) {
        return switch (field) {
            case 0 -> validMachine(id);
            case 1 -> id.matches("[a-z0-9][a-z0-9._-]{0,63}");
            default -> id.matches("[a-z][a-z0-9-]{0,63}");
        };
    }

    private static BigInteger grantVersion(JSONObject item) {
        String value = item == null ? "" : item.optString("grantVersion");
        return value.matches("[1-9][0-9]{0,19}") ? new BigInteger(value) : BigInteger.ZERO;
    }

    private static boolean editableGrant(JSONObject row) {
        if (row == null || row.optBoolean("revoked") || row.optString("grantId").isEmpty()
                || row.optString("clientId").isEmpty() || !row.optString("herMachineId").isEmpty()
                || grantVersion(row).signum() == 0) return false;
        JSONObject spec = row.optJSONObject("spec");
        if (GrantScope.from(spec) == null || !validGrantSettings(spec)) return false;
        Instant expires = instant(row.optString("expiresAt"));
        return expires != null && expires.isAfter(Instant.now());
    }

    private static JSONObject exactGrant(List<JSONObject> values, String id) {
        JSONObject result = null;
        for (JSONObject row : values) {
            if (!id.equals(row.optString("grantId"))) continue;
            if (result != null) return null;
            result = row;
        }
        return result;
    }

    private static boolean sameGrantRevision(JSONObject reviewed, JSONObject current) {
        return grantVersion(reviewed).equals(grantVersion(current))
                && reviewed.optString("clientId").equals(current.optString("clientId"))
                && reviewed.optString("label").equals(current.optString("label"))
                && reviewed.optString("expiresAt").equals(current.optString("expiresAt"))
                && sameSpec(reviewed.optJSONObject("spec"), current.optJSONObject("spec"));
    }

    private static JSONObject scopeSpec(JSONObject grant, GrantScope scope) {
        JSONObject original = grant.optJSONObject("spec");
        return json("label", original.optString("label", grant.optString("label")),
                "machineIds", new JSONArray(scope.fields().get(0)), "projectIds", new JSONArray(scope.fields().get(1)),
                "agents", new JSONArray(scope.fields().get(2)),
                "taskVisibility", visibility(original), "maxRuntimeMode", runtimeCeiling(original),
                "maxConcurrentSessions", original.optLong("maxConcurrentSessions"));
    }

    private static boolean sameSpec(JSONObject a, JSONObject b) {
        if (a == null || b == null || !validGrantSettings(a) || !validGrantSettings(b)) return false;
        GrantScope before = GrantScope.from(a), after = GrantScope.from(b);
        return before != null && before.equals(after) && a.optString("label").equals(b.optString("label"))
                && visibility(a).equals(visibility(b)) && runtimeCeiling(a).equals(runtimeCeiling(b))
                && a.optLong("maxConcurrentSessions") == b.optLong("maxConcurrentSessions");
    }

    private static String visibility(JSONObject spec) {
        String value = spec.optString("taskVisibility", "TASK_VISIBILITY_OWN");
        return "TASK_VISIBILITY_UNSPECIFIED".equals(value) ? "TASK_VISIBILITY_OWN" : value;
    }

    private static String runtimeCeiling(JSONObject spec) {
        return spec.optString("maxRuntimeMode", "RUNTIME_MODE_UNSPECIFIED");
    }

    private static boolean validGrantSettings(JSONObject spec) {
        Object concurrency = spec.opt("maxConcurrentSessions");
        return (!spec.has("label") || spec.opt("label") instanceof String)
                && (!spec.has("taskVisibility") || spec.opt("taskVisibility") instanceof String)
                && Set.of("TASK_VISIBILITY_OWN", "TASK_VISIBILITY_ALL").contains(visibility(spec))
                && (!spec.has("maxRuntimeMode") || spec.opt("maxRuntimeMode") instanceof String)
                && Set.of("RUNTIME_MODE_UNSPECIFIED", "RUNTIME_MODE_SUPERVISED", "RUNTIME_MODE_AUTO_EDITS",
                        "RUNTIME_MODE_AUTO", "RUNTIME_MODE_FULL_ACCESS").contains(runtimeCeiling(spec))
                && (!spec.has("maxConcurrentSessions") || (concurrency instanceof Integer || concurrency instanceof Long)
                        && spec.optLong("maxConcurrentSessions") >= 0 && spec.optLong("maxConcurrentSessions") <= 0xffff_ffffL);
    }

    private record GrantScope(List<List<String>> fields) {
        static GrantScope from(JSONObject spec) {
            if (spec == null) return null;
            List<List<String>> result = new ArrayList<>();
            for (int i = 0; i < SCOPE_FIELDS.length; i++) {
                String field = SCOPE_FIELDS[i];
                JSONArray values = spec.optJSONArray(field);
                if (spec.has(field) && values == null) return null;
                Set<String> ids = new TreeSet<>();
                for (int k = 0; values != null && k < values.length(); k++) {
                    if (!(values.opt(k) instanceof String id) || !("*".equals(id) || validScopeID(i, id))) return null;
                    ids.add(id);
                }
                result.add(ids.isEmpty() || ids.contains("*") ? List.of("*") : List.copyOf(ids));
            }
            return new GrantScope(List.copyOf(result));
        }

        GrantScope with(int index, List<String> selected) {
            List<List<String>> changed = new ArrayList<>(fields);
            changed.set(index, selected);
            return new GrantScope(List.copyOf(changed));
        }
    }

    private void renew(JSONObject c) {
        JSONObject current = object(c, "spec");
        if (!completeScope(current)) return;
        LinearLayout form = body();
        line(form, t("The following access will be renewed:", "以下访问权限将续期："), INK);
        line(form, scope(current), MUTED);
        line(form, t("Valid for", "有效期"), INK);
        Spinner lifetime = lifetime(form);
        new AlertDialog.Builder(activity).setTitle(t("Renew ", "续期 ") + label(c))
                .setView(ui.scroll(form)).setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Review and sign", "审查并签名"), (dialog, which) -> {
                    JSONObject spec = json("label", c.optString("label"),
                            "machineIds", current.optJSONArray("machineIds"),
                            "projectIds", current.optJSONArray("projectIds"),
                            "agents", current.optJSONArray("agents"),
                            "taskVisibility", current.optString("taskVisibility", "TASK_VISIBILITY_OWN"),
                            "maxRuntimeMode", current.optString("maxRuntimeMode", "RUNTIME_MODE_UNSPECIFIED"),
                            "maxConcurrentSessions", current.optLong("maxConcurrentSessions"),
                            "ttlDays", DAYS[Math.max(0, lifetime.getSelectedItemPosition())]);
                    renewCurrent(c, spec);
                }).show();
    }

    private void renewCurrent(JSONObject selected, JSONObject spec) {
        if (!connected || busy) return;
        busy = true;
        render("");
        read("ListClients", (response, error) -> {
            busy = false;
            if (error != null) {
                render(error);
                return;
            }
            clients = rows(response, "clients");
            String id = selected.optString("grantId");
            JSONObject current = clients.stream().filter(c -> id.equals(c.optString("grantId")))
                    .findFirst().orElse(null);
            if (current == null || current.optBoolean("revoked")
                    || !selected.optString("grantVersion").equals(current.optString("grantVersion"))) {
                render(t("This grant changed. Open it again before renewing.", "该授权已更改，请重新打开后再续期。"));
                return;
            }
            write("UpdateClient", json("grantId", id, "spec", spec),
                    result -> refresh(withAcks(t("Grant renewed.", "授权已续期。"), result)));
        });
    }

    private void confirmRevoke(JSONObject c) {
        new AlertDialog.Builder(activity).setTitle(t("Disconnect ", "断开 ") + label(c))
                .setMessage(t("This revokes access and stops its running sessions. Past session history is kept. The agent must pair again to reconnect.",
                        "这会撤销授权并停止其运行中的会话。历史记录会保留，重新连接需要再次配对。"))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Disconnect and revoke", "断开并撤销"), (d, which) ->
                        write("RevokeClient", json("grantId", c.optString("grantId")),
                                result -> refresh(withAcks(t("Grant revoked.", "授权已撤销。"), result))))
                .show();
    }

    private void confirmMcp() {
        if (!mcpSupported || !connected || busy) return;
        boolean enable = !mcpAllowed;
        LinearLayout form = body();
        line(form, enable
                ? t("The MCP server holds these agents’ keys and can act as them within each approved scope. Turning this on does not approve any grants.",
                    "MCP 服务器持有这些智能体的密钥，可以在获批的范围内代其行动。启用此设置不会批准任何授权。")
                : t("This revokes all MCP grants and stops their running sessions. CLI connections are unaffected.",
                    "这会撤销所有 MCP 授权并停止其运行中的会话。CLI 连接不会受影响。"), AMBER);
        CheckBox understood = new CheckBox(activity);
        understood.setText(t("I understand", "我已了解"));
        ui.add(form, understood, MATCH, WRAP);
        AlertDialog prompt = new AlertDialog.Builder(activity)
                .setTitle(enable ? t("Allow MCP connections?", "允许 MCP 连接？")
                        : t("Turn off MCP connections?", "关闭 MCP 连接？"))
                .setView(form).setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Review and sign", "审查并签名"), null).create();
        prompt.show();
        prompt.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
        understood.setOnCheckedChangeListener((view, checked) ->
                prompt.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(checked));
        prompt.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (!understood.isChecked() || busy) return;
            prompt.dismiss();
            busy = true;
            render("");
            read("GetStatus", (status, error) -> {
                busy = false;
                if (error != null || status == null) {
                    render(error == null ? t("Could not verify the current workspace.", "无法验证当前工作台。") : error);
                    return;
                }
                setStatus(status);
                if (!connected || !mcpSupported || mcpAllowed == enable) {
                    render(t("The MCP setting or connection changed. Review it again.", "MCP 设置或连接已变更，请重新检查。"));
                    return;
                }
                write("SetMCPAllowed", json("allowed", enable), response -> {
                    mcpAllowed = enable;
                    refresh(withAcks(t("MCP setting updated.", "MCP 设置已更新。"), response));
                });
            });
        });
    }

    private void refresh(String message) {
        if (page == null) {
            notify(message);
            return;
        }
        if (busy || !page.isShowing()) return;
        busy = true;
        render(message);
        read("GetStatus", (status, statusError) -> {
            if (status == null || statusError != null) {
                busy = false;
                render(join(message, statusError));
                return;
            }
            setStatus(status);
            if (!owner.equals(status.optString("ownerId"))) {
                clients.clear();
                pairings.clear();
                busy = false;
                render(t("The workspace changed. Reopen grants.", "工作台已更改，请重新打开授权。"));
                return;
            }
            read("ListClients", (res, error) -> {
                if (error == null && res != null) clients = rows(res, "clients");
                read("ListPairingRequests", (requests, requestError) -> {
                    if (requestError == null && requests != null) pairings = rows(requests, "pairings");
                    busy = false;
                    render(join(message, error, requestError));
                });
            });
        });
    }

    private void setStatus(JSONObject status) {
        connected = !owner.isEmpty() && owner.equals(status.optString("ownerId"))
                && status.optBoolean("relayConnected") && !status.optBoolean("signedOut");
        mcpSupported = strings(status, "abilities").contains("mcp_switch");
        mcpAllowed = status.optBoolean("mcpAllowed");
    }

    private void write(String method, JSONObject body, Consumer<JSONObject> applied) {
        if (busy || !connected) return;
        busy = true;
        render("");
        rpc.call(method, body, (response, error) -> activity.runOnUiThread(() -> {
            busy = false;
            if (error == null && response != null) applied.accept(response);
            else if (page != null && page.isShowing()) render(error == null ? t("Request failed.", "请求失败。") : error);
            else notify(error == null ? t("Request failed.", "请求失败。") : error);
        }));
    }

    private void read(String method, Result result) {
        read(method, new JSONObject(), result);
    }

    private void read(String method, JSONObject request, Result result) {
        rpc.call(method, request, (response, error) ->
                activity.runOnUiThread(() -> result.complete(response, error)));
    }

    private String scope(JSONObject spec) {
        return scope(spec, false);
    }

    private String scope(JSONObject spec, boolean exactMachines) {
        return t("Machines: ", "机器：") + access(strings(spec, "machineIds").stream()
                .map(id -> exactMachines ? scopeChoiceLabel(0, id) : machineName(id)).collect(Collectors.toList()))
                + "\n" + t("Projects: ", "项目：") + access(strings(spec, "projectIds"))
                + "\n" + t("Coding agents: ", "编码智能体：") + access(strings(spec, "agents"))
                + "\n" + ("TASK_VISIBILITY_ALL".equals(spec.optString("taskVisibility"))
                        ? t("Can read every scoped session", "可读取范围内的所有会话")
                        : t("Can read its own sessions", "可读取自己的会话"))
                + "\n" + t("Runtime ceiling: ", "运行权限上限：") + runtime(spec.optString("maxRuntimeMode"))
                + "\n" + t("Concurrent sessions: ", "并发会话：") + (spec.optLong("maxConcurrentSessions") == 0
                        ? t("No grant limit", "授权未限制") : Long.toString(spec.optLong("maxConcurrentSessions")));
    }

    private String runtime(String value) {
        return switch (value) {
            case "RUNTIME_MODE_SUPERVISED" -> t("Supervised", "受监督");
            case "RUNTIME_MODE_AUTO_EDITS" -> t("Auto edits", "自动修改");
            case "RUNTIME_MODE_AUTO" -> t("Auto", "自动");
            case "RUNTIME_MODE_FULL_ACCESS" -> t("Full access", "完整访问");
            default -> t("No additional ceiling", "无额外上限");
        };
    }

    private static boolean completeScope(JSONObject p) {
        return !strings(p, "machineIds").isEmpty() && !strings(p, "projectIds").isEmpty()
                && !strings(p, "agents").isEmpty();
    }

    private String access(List<String> values) {
        if (values.isEmpty()) return t("Unspecified (legacy: all)", "未指定（旧版视为全部）");
        if (values.contains("*")) return t("All, including future additions", "全部，包括以后新增的项");
        return String.join(", ", values);
    }

    private static List<String> providers(JSONObject machine) {
        if (!machine.optBoolean("online")) return List.of();
        return rows(object(machine, "status"), "agents").stream()
                .filter(agent -> agent.optBoolean("available") && agent.optBoolean("loggedIn")
                        && !agent.optBoolean("disabled"))
                .map(agent -> agent.optString("name")).filter(name -> name.matches("[a-z][a-z0-9-]{0,63}"))
                .distinct().sorted().collect(Collectors.toList());
    }

    private static boolean validMachine(String id) {
        return id.matches("m_[a-z2-7]{24}");
    }

    private static String selectedMachine(Spinner spinner, List<String> machines) {
        int index = spinner.getSelectedItemPosition() - 1;
        return index >= 0 && index < machines.size() ? machines.get(index) : "";
    }

    private void choices(LinearLayout form, Map<String, CheckBox> checks, List<String> ids, Runnable changed) {
        for (String id : ids) {
            CheckBox option = new CheckBox(activity);
            option.setText(id);
            option.setOnCheckedChangeListener((view, selected) -> changed.run());
            checks.put(id, option);
            ui.add(form, option, MATCH, WRAP);
        }
    }

    private static List<String> checked(Map<String, CheckBox> options) {
        return options.entrySet().stream().filter(option -> option.getValue().isChecked())
                .map(Map.Entry::getKey).collect(Collectors.toList());
    }

    private String state(JSONObject client) {
        Instant expires = instant(client.optString("expiresAt"));
        if (expires != null && !expires.isAfter(Instant.now())) return t("Expired", "已过期");
        return client.optBoolean("online") ? t("Online", "在线") : t("Offline", "离线");
    }

    private String expiry(JSONObject client) {
        if (!client.optString("herMachineId").isEmpty()) return t("Her grants do not expire.", "Her 的授权不会过期。");
        Instant expires = instant(client.optString("expiresAt"));
        return expires == null ? t("Expiry unknown", "有效期未知") : t("Expires: ", "到期时间：") + dateTime(expires);
    }

    private String dateTime(Instant date) {
        if (date == null) return t("Unknown", "未知");
        Date value = Date.from(date);
        return android.text.format.DateFormat.getMediumDateFormat(activity).format(value) + " "
                + android.text.format.DateFormat.getTimeFormat(activity).format(value);
    }

    private String machineName(String id) {
        JSONObject machine = machines.get(id);
        if (machine == null) return id;
        String name = machine.optString("machineName");
        return name.isBlank() ? id : name;
    }

    private String label(JSONObject item) {
        String name = item.optString("label");
        return name.isBlank() ? t("Unnamed agent", "未命名智能体") : name;
    }

    private String withAcks(String message, JSONObject result) {
        List<String> missed = new ArrayList<>();
        for (JSONObject ack : rows(result, "acks")) {
            if (!ack.optBoolean("ok")) missed.add(ack.optString("machineName", ack.optString("machineId")));
        }
        return missed.isEmpty() ? message : join(message,
                t("Not yet confirmed by: ", "尚未由以下机器确认：") + String.join(", ", missed));
    }

    private Spinner lifetime(LinearLayout form) {
        return spinner(form, List.of(t("7 days", "7 天"), t("30 days", "30 天"), t("90 days", "90 天")));
    }

    private Spinner spinner(LinearLayout form, List<String> values) {
        Spinner spinner = new Spinner(activity);
        options(spinner, values);
        ui.add(form, spinner, MATCH, 48);
        return spinner;
    }

    private void options(Spinner spinner, List<String> values) {
        ArrayAdapter<String> adapter = new ArrayAdapter<>(activity, android.R.layout.simple_spinner_item, values);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
    }

    private static void selection(Spinner spinner, Runnable changed) {
        spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) { changed.run(); }
            @Override public void onNothingSelected(AdapterView<?> parent) { changed.run(); }
        });
    }

    private LinearLayout body() {
        LinearLayout view = ui.column();
        ui.pad(view, 20, 8, 20, 12);
        return view;
    }

    private void section(String text) {
        ui.space(content, 12);
        ui.add(content, ui.title(text, 17), MATCH, WRAP);
    }

    private void line(LinearLayout view, String text, int color) {
        if (text.isBlank()) return;
        ui.space(view, 5);
        ui.add(view, ui.text(text, 14, color, false), MATCH, WRAP);
    }

    private void action(LinearLayout view, String text, Runnable click) {
        ui.space(view, 7);
        ui.add(view, ui.action(text, false, click), MATCH, WRAP);
    }

    private String t(String english, String chinese) { return ui.t(english, chinese); }

    private void notify(String message) {
        if (!message.isBlank()) Toast.makeText(activity, message, Toast.LENGTH_LONG).show();
    }

    private static Instant instant(String value) {
        try { return Instant.parse(value); }
        catch (DateTimeParseException ignored) { return null; }
    }

    private static String join(String... values) {
        List<String> lines = new ArrayList<>();
        for (String value : values) if (value != null && !value.isBlank()) lines.add(value);
        return String.join("\n", lines);
    }

    private static JSONObject object(JSONObject parent, String key) {
        JSONObject child = parent == null ? null : parent.optJSONObject(key);
        return child == null ? new JSONObject() : child;
    }

    private static List<JSONObject> rows(JSONObject parent, String key) {
        List<JSONObject> values = new ArrayList<>();
        JSONArray array = parent == null ? null : parent.optJSONArray(key);
        for (int i = 0; array != null && i < array.length(); i++) {
            JSONObject row = array.optJSONObject(i);
            if (row != null) values.add(row);
        }
        return values;
    }

    private static List<String> strings(JSONObject parent, String key) {
        JSONArray array = parent.optJSONArray(key);
        List<String> values = new ArrayList<>();
        for (int i = 0; array != null && i < array.length(); i++) {
            String value = array.optString(i);
            if (!value.isBlank()) values.add(value);
        }
        return values;
    }

    private static JSONObject json(Object... fields) {
        JSONObject json = new JSONObject();
        try {
            for (int i = 0; i < fields.length; i += 2) json.put((String) fields[i], fields[i + 1]);
        } catch (JSONException error) {
            throw new AssertionError(error);
        }
        return json;
    }
}
