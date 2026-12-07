package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** The setup guide belongs only to the local device that created the workspace. */
final class FirstOwnerGuide {
    interface Actions {
        void connectComputer();
        Runnable addProject(PairingApprovalScan.Scope scope, JSONObject machine, BooleanSupplier current, Runnable closed);
        void configureCodingAgents(JSONObject machine);
        void checkAgents(AgentDiscovery selected, BooleanSupplier current, EnvironmentSettings.Result result);
        void connectAgent();
        void readFirstAnswer(TaskPreview selected, BooleanSupplier current, EnvironmentSettings.Result result);
        void openSession(String session, String machine);
    }

    enum Step { SYNC, COMPUTER, WAIT_COMPUTER, CODING_AGENTS, PROJECT, AGENT, TRY, TASK, DONE }
    record State(PairingApprovalScan.Scope scope, Step step, String machine, String machineName,
                 String client, String agent, String project, String session) {}
    record AgentDiscovery(PairingApprovalScan.Scope scope, String machine, int worldGeneration) {}
    record TaskPreview(PairingApprovalScan.Scope scope, String machine, String session, String client, String agent,
                       String project, int worldGeneration, long revision) {
        boolean sameTask(TaskPreview other) {
            return other != null && scope.equals(other.scope) && machine.equals(other.machine)
                    && session.equals(other.session) && client.equals(other.client) && agent.equals(other.agent)
                    && project.equals(other.project) && worldGeneration == other.worldGeneration;
        }
    }
    private record ReplyRead(TaskPreview selected, AtomicBoolean current) {}
    private record Reply(long revision, String text) {}
    private record CodingAgent(String name, boolean available, boolean signedIn, boolean disabled, boolean checking) {
        boolean ready() { return available && signedIn && !disabled && !checking; }
    }
    private record AgentStatus(AgentDiscovery target, List<CodingAgent> agents) {
        boolean checking() { return agents.stream().anyMatch(CodingAgent::checking); }
    }
    private record AgentProbe(AgentDiscovery target, AtomicBoolean current) {}
    private static final class ProjectPicker {
        final State selection;
        final int generation;
        final AtomicBoolean current = new AtomicBoolean(true);
        Runnable dismiss = () -> {};

        ProjectPicker(State selection, int generation) {
            this.selection = selection;
            this.generation = generation;
        }
    }

    static final String PREFERENCES = "first_owner_guide";
    private static final String NEW = "new:", LATER = "later:", FINISHED = "done";
    private final Activity activity;
    private final HermeshUi ui;
    private final Supplier<JSONObject> world;
    private final Actions actions;
    private final SharedPreferences prefs;
    private AlertDialog dialog;
    private LinearLayout content, overview;
    private State drawing;
    private AgentStatus drawnAgents;
    private AgentProbe probe;
    private ProjectPicker picker;
    private String scanMessage = "";
    private TextView replyHeading, replyBody;
    private TaskPreview replyTarget;
    private ReplyRead reading;
    private long readThrough;
    private String replyText = "";

    FirstOwnerGuide(Activity activity, HermeshUi ui, Supplier<JSONObject> world, Actions actions) {
        this(activity, ui, world, actions, activity.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE));
    }

    FirstOwnerGuide(Activity activity, HermeshUi ui, Supplier<JSONObject> world, Actions actions, SharedPreferences prefs) {
        this.activity = activity;
        this.ui = ui;
        this.world = world;
        this.actions = actions;
        this.prefs = prefs;
    }

    void recordCreatedOwner(JSONObject setupStatus) {
        PairingApprovalScan.Scope scope = scope(setupStatus);
        if (scope != null && !prefs.contains(key(scope))) prefs.edit().putString(key(scope), NEW).apply();
    }

    static boolean clearErased(Context context, String owner) {
        if (owner == null || !owner.matches("o_[a-z2-7]{24}")) return false;
        SharedPreferences progress = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
        SharedPreferences.Editor edit = progress.edit();
        for (String key : progress.getAll().keySet()) {
            if (key.startsWith(owner + ".")) edit.remove(key);
        }
        return edit.commit();
    }

    void maybeShow() {
        State state = current();
        if (state != null && state.step() != Step.SYNC && saved(state.scope()).startsWith(NEW)) show();
    }

    void render(LinearLayout parent) {
        State state = current();
        if (state == null) return;
        overview = ui.column();
        LinearLayout card = ui.card(SURFACE, FAINT, 14);
        ui.add(card, ui.title(t("Get Started", "入门指引"), 18), MATCH, WRAP);
        ui.space(card, 6);
        line(card, description(state));
        ui.space(card, 8);
        ui.add(card, ui.action(t("Continue setup", "继续设置"), true, () -> {
            State now = current();
            if (now != null && state.scope().equals(now.scope())) show();
        }), MATCH, WRAP);
        ui.add(overview, card, MATCH, WRAP);
        ui.space(overview, 10);
        ui.add(parent, overview, MATCH, WRAP);
    }

    void update() {
        if (dialog == null) return;
        State state = current();
        if (state == null || drawing != null && !state.scope().equals(drawing.scope())) {
            dismiss();
            return;
        }
        if (picker != null && (!picker.selection.equals(state) || picker.generation != world.get().optInt("worldGeneration"))) {
            closePicker();
        }
        AgentStatus agents = discovery(state);
        if (drawnAgents != null && (agents == null || !drawnAgents.target().equals(agents.target()))) {
            cancelProbe();
            scanMessage = "";
        } else if (agents != null && !agents.equals(drawnAgents)) {
            scanMessage = "";
        }
        if (!state.equals(drawing) || !Objects.equals(agents, drawnAgents)) draw(state);
        updateReply(state);
    }

    void dismiss() {
        AlertDialog previous = dialog;
        dialog = null;
        drawing = null;
        drawnAgents = null;
        content = null;
        cancelProbe();
        closePicker();
        scanMessage = "";
        clearReply(null);
        replyHeading = replyBody = null;
        if (previous != null) previous.dismiss();
    }

    AlertDialog show() {
        State state = current();
        if (state == null || dialog != null || activity.isFinishing() || activity.isDestroyed()) return dialog;
        String progress = saved(state.scope());
        if (progress.startsWith(NEW)) save(state.scope(), LATER + pinned(progress));
        content = ui.column();
        ui.pad(content, 20, 8, 20, 16);
        AlertDialog showing = new AlertDialog.Builder(activity).setTitle(t("Get Started", "入门指引"))
                .setView(ui.scroll(content)).setNegativeButton(t("Set Up Later", "稍后设置"), null).create();
        dialog = showing;
        showing.setOnDismissListener(ignored -> { if (dialog == showing) dismiss(); });
        showing.show();
        draw(state);
        updateReply(state);
        return showing;
    }

    private void draw(State state) {
        drawing = state;
        drawnAgents = discovery(state);
        replyHeading = replyBody = null;
        content.removeAllViews();
        ui.add(content, ui.title(title(state.step()), 20), MATCH, WRAP);
        ui.space(content, 7);
        line(content, description(state));
        ui.space(content, 12);
        switch (state.step()) {
            case COMPUTER -> action(state, t("Add a machine", "添加机器"), () -> {
                save(state.scope(), LATER);
                dismiss();
                actions.connectComputer();
            });
            case CODING_AGENTS -> drawDiscovery(state);
            case PROJECT -> action(state, t("Add a project", "添加项目"), () -> addProject(state));
            case AGENT -> action(state, t("Open agent access", "打开智能体授权"), () -> {
                dismiss();
                actions.connectAgent();
            });
            case TRY -> {
                String example = t("Use Hermesh to have " + state.agent() + " say hello in the " + state.project() + " project.",
                        "请用 Hermesh 让 " + state.agent() + " 在 " + state.project() + " 项目里打个招呼。");
                TextView words = ui.text(example, 15, INK, false);
                ui.pad(words, 12, 10, 12, 10);
                words.setBackground(ui.shape(LIGHT, 12, 0));
                words.setTextIsSelectable(true);
                ui.add(content, words, MATCH, WRAP);
                action(state, t("Copy task", "复制任务"), () -> {
                    ClipboardManager clipboard = activity.getSystemService(ClipboardManager.class);
                    if (clipboard != null) clipboard.setPrimaryClip(ClipData.newPlainText("Hermesh", example));
                });
            }
            case TASK, DONE -> {
                replyHeading = ui.title(t("Latest reply", "最新回复"), 16);
                replyBody = ui.text("", 15, INK, false);
                ui.pad(replyBody, 12, 8, 12, 8);
                ui.add(content, replyHeading, MATCH, WRAP);
                ui.add(content, replyBody, MATCH, WRAP);
                action(state, t("Open first task", "打开首次任务"), () -> {
                    dismiss();
                    actions.openSession(state.session(), state.machine());
                });
                if (state.step() == Step.DONE) action(state, t("Done", "完成"), () -> {
                    save(state.scope(), FINISHED);
                    dismiss();
                    if (overview != null && overview.getParent() instanceof LinearLayout parent) parent.removeView(overview);
                    overview = null;
                });
            }
            default -> { }
        }
    }

    private void updateReply(State state) {
        TaskPreview next = taskPreview(state);
        if (next == null || !next.sameTask(replyTarget)
                || Long.compareUnsigned(next.revision(), replyTarget.revision()) < 0) clearReply(next);
        else replyTarget = next;
        renderReply();
        if (next == null || reading != null || Long.compareUnsigned(next.revision(), readThrough) <= 0) return;
        ReplyRead started = new ReplyRead(next, new AtomicBoolean(true));
        reading = started;
        actions.readFirstAnswer(next, started.current()::get, (result, error) -> {
            if (reading != started || !started.current().get()) return;
            reading = null;
            started.current().set(false);
            TaskPreview live = dialog == null || !dialog.isShowing() ? null : taskPreview(current());
            if (!next.sameTask(live)) {
                clearReply(null);
                renderReply();
                return;
            }
            readThrough = next.revision();
            Reply reply = error == null ? firstAnswer(live, result) : null;
            replyText = "";
            if (reply != null) {
                readThrough = reply.revision();
                replyText = reply.text();
            }
            updateReply(current());
        });
    }

    private void clearReply(TaskPreview target) {
        if (reading != null) reading.current().set(false);
        reading = null;
        replyTarget = target;
        readThrough = 0;
        replyText = "";
    }

    private void renderReply() {
        if (replyBody == null) return;
        boolean fresh = replyTarget != null && Long.compareUnsigned(readThrough, replyTarget.revision()) >= 0;
        int visibility = !fresh || replyText.isEmpty() ? View.GONE : View.VISIBLE;
        replyHeading.setVisibility(visibility);
        replyBody.setText(fresh ? replyText : "");
        replyBody.setVisibility(visibility);
    }

    private TaskPreview taskPreview(State state) {
        if (state == null || state.step() != Step.TASK && state.step() != Step.DONE) return null;
        JSONObject snapshot = world.get();
        int generation = snapshot.optInt("worldGeneration");
        if (generation <= 0) return null;
        for (JSONObject row : rows(snapshot, "sessions")) {
            if (!matchesTask(row, state.machine(), state.session(), state.client(), state.agent(), state.project())) continue;
            long revision = positiveSeq(row.optJSONObject("progress"), "lastEventSeq");
            if (revision != 0) return new TaskPreview(state.scope(), state.machine(), state.session(), state.client(),
                    state.agent(), state.project(), generation, revision);
        }
        return null;
    }

    private static Reply firstAnswer(TaskPreview selected, JSONObject receipt) {
        if (receipt == null || receipt.has("fromCache") && !Boolean.FALSE.equals(receipt.opt("fromCache"))) return null;
        JSONObject projection = receipt.optJSONObject("projection");
        JSONObject session = projection == null ? null : projection.optJSONObject("session");
        if (!matchesTask(session, selected.machine(), selected.session(), selected.client(), selected.agent(),
                selected.project())) return null;
        long revision = positiveSeq(session.optJSONObject("progress"), "lastEventSeq");
        if (Long.compareUnsigned(revision, selected.revision()) < 0) return null;
        JSONArray items = projection.optJSONArray("items");
        if (items != null && items.length() > 64) return null;
        long newest = 0;
        String text = "";
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null || !selected.session().equals(item.opt("sessionId"))
                    || !"TURN_ITEM_KIND_ASSISTANT_MESSAGE".equals(item.opt("kind"))
                    || item.optString("itemId").isEmpty() || item.optString("runId").isEmpty()
                    || !(item.opt("text") instanceof String raw) || raw.isBlank()) continue;
            long seq = positiveSeq(item, "seq");
            if (Long.compareUnsigned(seq, newest) <= 0) continue;
            newest = seq;
            text = snippet(raw);
        }
        return new Reply(revision, text);
    }

    private static boolean matchesTask(JSONObject row, String machine, String session, String client, String agent, String project) {
        return row != null && machine.equals(row.opt("machineId")) && session.equals(row.opt("sessionId"))
                && client.equals(row.opt("createdBy")) && agent.equals(row.opt("agent")) && project.equals(row.opt("projectId"))
                && (!row.has("offlineQueued") || Boolean.FALSE.equals(row.opt("offlineQueued"))) && row.isNull("importedFrom");
    }

    private static long positiveSeq(JSONObject row, String key) {
        if (row == null || !(row.opt(key) instanceof String value) || !value.matches("[1-9][0-9]{0,19}")) return 0;
        try { return Long.parseUnsignedLong(value); }
        catch (NumberFormatException ignored) { return 0; }
    }

    private static String snippet(String raw) {
        StringBuilder text = new StringBuilder();
        int length = 0;
        for (int i = 0; i < raw.length();) {
            int c = raw.codePointAt(i);
            i += Character.charCount(c);
            int type = Character.getType(c);
            if (Character.isWhitespace(c) || Character.isSpaceChar(c)) {
                if (length == 0 || text.charAt(text.length() - 1) == ' ') continue;
                c = ' ';
            } else if (type == Character.CONTROL || type == Character.FORMAT || type == Character.SURROGATE) continue;
            if (++length > 480) return text.toString().stripTrailing() + "…";
            text.appendCodePoint(c);
        }
        return text.toString().stripTrailing();
    }

    private void drawDiscovery(State state) {
        AgentStatus status = drawnAgents;
        if (status == null) return;
        boolean checking = probe != null || status.checking();
        if (checking) line(content, t("Checking coding agents…", "正在检查编码智能体…"));
        else if (status.agents().stream().noneMatch(CodingAgent::available)) {
            line(content, t("No coding agents found yet.", "尚未发现编码智能体。"));
        }
        for (CodingAgent agent : status.agents()) {
            if (!agent.available()) continue;
            String label = switch (agent.name()) {
                case "claude" -> "Claude Code";
                case "codex" -> "Codex";
                case "copilot" -> "GitHub Copilot";
                case "opencode" -> "OpenCode";
                default -> agent.name();
            };
            line(content, label + " · " + (agent.checking() ? t("Checking", "正在检查")
                    : agent.disabled() ? t("Disabled", "已停用")
                    : agent.signedIn() ? t("Signed in", "已登录") : t("Not signed in", "未登录")));
        }
        if (!scanMessage.isEmpty()) line(content, scanMessage);
        if (!checking) action(state, t("Check coding agents", "检查编码智能体"), () -> scan(state, status.target()));
        action(state, t("Open coding agent settings", "打开编码智能体设置"), () -> {
            AgentStatus latest = discovery(current());
            if (latest == null || !status.target().equals(latest.target())) return;
            JSONObject machine = liveMachine(world.get(), state.machine());
            if (machine == null || !ready(machine)) return;
            dismiss();
            actions.configureCodingAgents(machine);
        });
    }

    private AgentStatus discovery(State state) {
        if (state == null || state.step() != Step.CODING_AGENTS) return null;
        JSONObject snapshot = world.get();
        JSONObject machine = liveMachine(snapshot, state.machine());
        if (machine == null || !ready(machine)) return null;
        return new AgentStatus(new AgentDiscovery(state.scope(), state.machine(), snapshot.optInt("worldGeneration")),
                codingAgents(machine));
    }

    private void scan(State state, AgentDiscovery target) {
        AgentStatus latest = discovery(current());
        if (probe != null || latest == null || latest.checking() || !target.equals(latest.target())) return;
        AgentProbe started = new AgentProbe(target, new AtomicBoolean(true));
        probe = started;
        scanMessage = "";
        draw(state);
        actions.checkAgents(target, started.current()::get, (reply, error) -> {
            if (probe != started || !started.current().get()) return;
            AgentStatus after = discovery(current());
            boolean same = after != null && started.target().equals(after.target());
            cancelProbe();
            if (same) scanMessage = reply != null && error == null
                    ? t("Check finished. Waiting for the latest results from this computer.", "检查已结束，正在等待这台电脑的最新结果。")
                    : t("Could not check this computer. Try again when it is connected.", "无法检查这台电脑。请在连接后重试。");
            update();
            if (same && dialog != null && drawnAgents != null) draw(drawing);
        });
    }

    private void cancelProbe() {
        if (probe != null) probe.current().set(false);
        probe = null;
    }

    private void addProject(State state) {
        if (picker != null) return;
        JSONObject snapshot = world.get();
        JSONObject machine = liveMachine(snapshot, state.machine());
        if (machine == null || !ready(machine)) return;
        ProjectPicker opened = new ProjectPicker(state, snapshot.optInt("worldGeneration"));
        picker = opened;
        opened.dismiss = actions.addProject(state.scope(), machine, opened.current::get, () -> {
            if (picker == opened) closePicker();
        });
        if (!opened.current.get()) opened.dismiss.run();
    }

    private void closePicker() {
        ProjectPicker old = picker;
        picker = null;
        if (old != null) {
            old.current.set(false);
            old.dismiss.run();
        }
    }

    private void action(State selected, String label, Runnable action) {
        ui.space(content, 8);
        ui.add(content, ui.action(label, true, () -> {
            if (dialog != null && dialog.isShowing() && selected.equals(current())) action.run();
        }), MATCH, WRAP);
    }

    private void line(LinearLayout parent, String text) { ui.add(parent, ui.text(text, 14, MUTED, false), MATCH, WRAP); }

    private String title(Step step) {
        return switch (step) {
            case SYNC -> t("Waiting for the workspace", "正在等待工作台连接");
            case COMPUTER, WAIT_COMPUTER -> t("Connect a computer", "连接电脑");
            case CODING_AGENTS -> t("Coding agents", "编码智能体");
            case PROJECT -> t("Set up a project", "设置项目");
            case AGENT -> t("Connect your agent", "连接智能体");
            case TRY, TASK, DONE -> t("First task", "首次任务");
        };
    }

    private String description(State state) {
        return switch (state.step()) {
            case SYNC -> t("Reconnect to check your setup progress.", "重新连接后查看设置进度。");
            case COMPUTER -> t("Add the computer where your code and coding agents run.", "添加存放代码并运行编码智能体的电脑。");
            case WAIT_COMPUTER -> t("Waiting for " + state.machineName() + " to finish connecting.",
                    "正在等待 " + state.machineName() + " 完成连接。");
            case CODING_AGENTS -> t("Install and sign in to a coding agent on " + state.machineName() + ", then check again here.",
                    "在 " + state.machineName() + " 上安装并登录编码智能体，然后回到这里重新检查。");
            case PROJECT -> t("Set up a project on " + state.machineName() + " that can use a ready coding agent.",
                    "在 " + state.machineName() + " 上设置一个能使用已就绪编码智能体的项目。");
            case AGENT -> t("Follow the connection guide and review the agent’s request.", "按连接指引操作，再核对智能体的请求。");
            case TRY -> t("Send this task to your connected agent to try it.", "把这条任务发给已连接的智能体试用。");
            case TASK -> t("Your agent started a task. Open it to follow its progress.", "智能体已启动任务，打开后可查看进度。");
            case DONE -> t("Your first task has ended and is ready to view.", "首次任务已结束，可以查看。");
        };
    }

    private State current() {
        JSONObject snapshot = world.get(), status = snapshot.optJSONObject("status");
        PairingApprovalScan.Scope scope = scope(status);
        if (scope == null) return null;
        String progress = saved(scope);
        if (progress.isEmpty() || FINISHED.equals(progress)) return null;
        String pinned = pinned(progress);
        State state = resolve(scope, snapshot, pinned, Instant.now());
        if (pinned.isEmpty() && !state.machine().isEmpty() && state.step() != Step.WAIT_COMPUTER) {
            save(scope, (progress.startsWith(NEW) ? NEW : LATER) + state.machine());
        }
        return state;
    }

    static State resolve(PairingApprovalScan.Scope scope, JSONObject world, String pinned, Instant now) {
        JSONObject status = world.optJSONObject("status");
        if (status == null || !scope.equals(scope(status)) || !status.optBoolean("relayConnected")
                || world.optInt("worldGeneration") <= 0 || world.optJSONArray("machines") == null
                || world.optJSONArray("projects") == null || world.optJSONArray("clients") == null
                || world.optJSONArray("sessions") == null) return state(scope, Step.SYNC, "", "");
        JSONObject machine = liveMachine(world, pinned);
        if (pinned.isEmpty()) {
            for (JSONObject row : rows(world, "machines")) {
                if (!machineId(row)) continue;
                if (machine == null || !ready(machine) && ready(row)) machine = row;
            }
        }
        if (machine == null) return state(scope, Step.COMPUTER, "", "");
        String id = machine.optString("machineId");
        String name = label(machine.optString("machineName"), id);
        if (!ready(machine)) return state(scope, Step.WAIT_COMPUTER, id, name);
        List<String> agents = codingAgents(machine).stream().filter(CodingAgent::ready)
                .map(CodingAgent::name).collect(Collectors.toList());
        if (agents.isEmpty()) return state(scope, Step.CODING_AGENTS, id, name);
        State next = state(scope, Step.PROJECT, id, name);
        List<JSONObject> grants = rows(world, "clients");
        for (JSONObject project : rows(world, "projects")) {
            String projectId = project.optString("projectId");
            if (!id.equals(project.optString("machineId")) || !projectId.matches("[a-z0-9][a-z0-9._-]{0,63}")
                    || "scratch".equals(projectId)) continue;
            for (String agent : agents) {
                JSONArray projectAgents = project.optJSONArray("agents");
                if (projectAgents != null && projectAgents.length() > 0 && !allows(projectAgents, agent)) continue;
                if (next.step() == Step.PROJECT) next = state(scope, Step.AGENT, id, name);
                for (JSONObject grant : grants) {
                    String client = grant.optString("clientId");
                    JSONObject spec = grant.optJSONObject("spec");
                    Instant expires = instant(grant.optString("expiresAt"));
                    if (!client.matches("c_[a-z2-7]{24}") || !grant.optString("grantId").matches("g_[0-9a-hjkmnp-tv-z]{26}")
                            || grant.optBoolean("revoked") || !grant.optString("custodian").isEmpty()
                            || !grant.optString("herMachineId").isEmpty() || spec == null || expires == null || !expires.isAfter(now)
                            || !allows(spec.optJSONArray("machineIds"), id) || !allows(spec.optJSONArray("projectIds"), projectId)
                            || !allows(spec.optJSONArray("agents"), agent)) continue;
                    return firstTask(world, new State(scope, Step.TRY, id, name, client, agent, projectId, ""));
                }
            }
        }
        return next;
    }

    private static State firstTask(JSONObject world, State target) {
        State found = target;
        Instant earliest = null;
        for (JSONObject session : rows(world, "sessions")) {
            String sessionId = session.optString("sessionId");
            Instant created = instant(session.optString("createdAt"));
            if (!sessionId.matches("[A-Za-z0-9_-]{1,128}") || !target.machine().equals(session.optString("machineId"))
                    || !target.client().equals(session.optString("createdBy")) || !target.project().equals(session.optString("projectId"))
                    || !target.agent().equals(session.optString("agent")) || session.optBoolean("offlineQueued")
                    || !session.isNull("importedFrom") || created == null || earliest != null && !created.isBefore(earliest)) continue;
            String status = session.optString("status");
            JSONObject progress = session.optJSONObject("progress");
            boolean complete = ("SESSION_STATUS_IDLE".equals(status) || "SESSION_STATUS_ARCHIVED".equals(status)
                    || "SESSION_STATUS_CRASHED".equals(status))
                    && session.optString("activeRunId").isEmpty() && session.optString("pendingRequestId").isEmpty()
                    && session.optLong("queuedRunCount") == 0 && progress != null && progress.optLong("turnCount") > 0;
            earliest = created;
            found = new State(target.scope(), complete ? Step.DONE : Step.TASK,
                    target.machine(), target.machineName(), target.client(), target.agent(), target.project(), sessionId);
        }
        return found;
    }

    private static State state(PairingApprovalScan.Scope scope, Step step, String machine, String name) {
        return new State(scope, step, machine, name, "", "", "", "");
    }

    private static PairingApprovalScan.Scope scope(JSONObject status) {
        if (status == null || status.optBoolean("machineOnly")) return null;
        PairingApprovalScan.Scope selected = PairingApprovalScan.Scope.from(status);
        return selected != null && selected.owner().matches("o_[a-z2-7]{24}") && selected.device().matches("[a-z2-7]{52}")
                ? selected : null;
    }

    private static JSONObject liveMachine(JSONObject world, String machine) {
        if (machine.isEmpty()) return null;
        for (JSONObject row : rows(world, "machines")) if (machineId(row) && machine.equals(row.optString("machineId"))) return row;
        return null;
    }

    private static boolean machineId(JSONObject row) { return row.optString("machineId").matches("m_[a-z2-7]{24}"); }

    private static boolean ready(JSONObject machine) {
        return StartSessionDialog.reachable(machine) && !machine.optBoolean("syncing") && machine.optJSONObject("status") != null;
    }

    private static List<CodingAgent> codingAgents(JSONObject machine) {
        List<CodingAgent> found = new ArrayList<>();
        for (JSONObject agent : rows(machine.optJSONObject("status"), "agents")) {
            String name = agent.optString("name");
            if (name.matches("[A-Za-z0-9_.-]{1,128}") && !"her".equalsIgnoreCase(name)) {
                found.add(new CodingAgent(name, agent.optBoolean("available"), agent.optBoolean("loggedIn"),
                        agent.optBoolean("disabled"), agent.optBoolean("checking")));
            }
        }
        return List.copyOf(found);
    }

    private static List<JSONObject> rows(JSONObject parent, String name) {
        JSONArray entries = parent == null ? null : parent.optJSONArray(name);
        ArrayList<JSONObject> result = new ArrayList<>();
        for (int i = 0; entries != null && i < entries.length(); i++) if (entries.optJSONObject(i) != null) result.add(entries.optJSONObject(i));
        return result;
    }

    private static boolean allows(JSONArray entries, String value) {
        for (int i = 0; entries != null && i < entries.length(); i++) {
            if (value.equals(entries.opt(i)) || "*".equals(entries.opt(i))) return true;
        }
        return false;
    }

    private static String label(String text, String fallback) {
        String safe = text.replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]+", " ").trim();
        return safe.isEmpty() || safe.length() > 120 ? fallback : safe;
    }

    private static Instant instant(String value) {
        try { return Instant.parse(value); }
        catch (DateTimeParseException invalid) { return null; }
    }

    private static String key(PairingApprovalScan.Scope scope) { return scope.owner() + "." + scope.device(); }
    private String saved(PairingApprovalScan.Scope scope) { return prefs.getString(key(scope), ""); }
    private void save(PairingApprovalScan.Scope scope, String value) { prefs.edit().putString(key(scope), value).apply(); }
    private static String pinned(String value) { return value.substring(value.indexOf(':') + 1); }
    private String t(String en, String zh) { return ui.t(en, zh); }
}
