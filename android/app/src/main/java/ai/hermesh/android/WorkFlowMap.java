package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.LongFunction;

/** Live sender-to-machine links and session drill-down from the current workspace snapshot. */
final class WorkFlowMap {
    private static final int NODES = 6;
    private static final int PAGE = 24;
    private static final String OWNER = "owner";

    enum Phase { WAITING, FAILED, RUNNING, FINISHED, OMIT }
    record Key(boolean sender, String id) {}
    record Node(Key key, String name, boolean local, boolean online) {}
    record Edge(Key from, Key to, int count, int active) {}
    private record Scope(String owner, String device) {}
    private record Target(String session, String machine) {}
    private record Row(Target target, String sender, String title, String agent, String project, Phase phase,
                       Instant updated, Instant created, boolean her, String parent) {
        boolean through(Key key) { return key.sender ? key.id.equals(sender) : key.id.equals(target.machine); }
        boolean unsettled() { return phase != Phase.FINISHED && phase != Phase.OMIT; }
        Row withPhase(Phase next) { return new Row(target, sender, title, agent, project, next, updated, created, her, parent); }
    }
    private record Data(List<Node> senders, List<Node> machines, List<Edge> edges, List<Row> sessions,
                        boolean hasEarlierSessions) {
        Node node(Key key) {
            if (key == null) return null;
            for (Node node : key.sender ? senders : machines) if (node.key.equals(key)) return node;
            return null;
        }
        int count(Key key) {
            int out = 0;
            for (Edge edge : edges) if (edge.from.equals(key) || edge.to.equals(key)) out += edge.count;
            return out;
        }
    }
    private record Pair(Key from, Key to) {}

    private final Activity activity;
    private final HermeshUi ui;
    private final LongFunction<String> number;
    private final Consumer<JSONObject> openSession;
    private LinearLayout host;
    private JSONObject latest;
    private Scope scope;
    private Data data;
    private Key selected;
    private int limit = PAGE;
    private AlertDialog more;

    WorkFlowMap(Activity activity, HermeshUi ui, LongFunction<String> number, Consumer<JSONObject> openSession) {
        this.activity = activity;
        this.ui = ui;
        this.number = number;
        this.openSession = openSession;
    }

    void update(LinearLayout container, JSONObject world) {
        Scope nextScope = scope(world);
        if (!Objects.equals(nextScope, scope)) resetSelection();
        Data next = nextScope == null ? null : read(world);
        if (next == null || selected != null && next.node(selected) == null) resetSelection();
        boolean changed = host != container || !Objects.equals(data, next) || !Objects.equals(scope, nextScope);
        if (changed) dismissMore();
        latest = world;
        host = container;
        scope = nextScope;
        data = next;
        if (changed) render();
    }

    void detach() {
        resetSelection();
        host = null;
        latest = null;
        scope = null;
        data = null;
    }

    private void resetSelection() {
        selected = null;
        limit = PAGE;
        dismissMore();
    }

    private void dismissMore() {
        if (more != null) more.dismiss();
        more = null;
    }

    private void render() {
        host.removeAllViews();
        if (data == null || data.senders.isEmpty() && data.machines.isEmpty()) return;
        ui.space(host, 10);
        LinearLayout panel = ui.card(SURFACE, FAINT, 14);
        ui.add(host, panel, MATCH, WRAP);
        ui.add(panel, ui.title(t("Activity links", "工作链路"), 19), MATCH, WRAP);
        ui.space(panel, 5);
        line(panel, data.edges.isEmpty() ? t("No unsettled sessions are linked right now.", "当前没有未结束会话的链路。")
                : t("Thicker links carry more unsettled sessions. Select a sender or machine to see its sessions.",
                    "连线越粗，经过它的未结束会话越多。选择请求来源或机器可查看对应会话。"));
        ui.space(panel, 8);
        LinearLayout headings = ui.row();
        ui.flex(headings, ui.title(t("Requested by", "请求来源"), 13));
        ui.space(headings, 18);
        ui.flex(headings, ui.title(t("Execution machines", "执行机器"), 13));
        ui.add(panel, headings, MATCH, WRAP);
        ui.space(panel, 5);
        ui.add(panel, new Board(), MATCH, WRAP);
        Node picked = data.node(selected);
        if (picked != null) details(panel, picked);
    }

    private void details(LinearLayout panel, Node picked) {
        Scope offered = scope;
        ui.space(panel, 10);
        ui.add(panel, ui.title(t("Sessions through ", "经过此节点的会话：") + picked.name, 17), MATCH, WRAP);
        ui.space(panel, 5);
        ui.add(panel, ui.action(t("Show all links", "显示全部链路"), false, () -> select(offered, null)), MATCH, WRAP);
        if (data.hasEarlierSessions) line(panel,
                t("Showing sessions already loaded on this device.", "仅显示此设备已加载的会话。"));
        for (Edge edge : data.edges) {
            if (!edge.from.equals(picked.key) && !edge.to.equals(picked.key)) continue;
            Node other = data.node(picked.key.sender ? edge.to : edge.from);
            if (other == null) continue;
            line(panel, other.name + " · " + count(edge.count) + (edge.active > 0
                    ? " · " + number.apply(edge.active) + t(" in progress", " 个进行中") : ""));
        }
        List<Row> matches = new ArrayList<>();
        for (Row row : data.sessions) if (row.through(picked.key)) matches.add(row);
        if (matches.isEmpty()) {
            line(panel, t("No sessions yet.", "暂无会话。"));
            return;
        }
        for (int i = 0; i < Math.min(limit, matches.size()); i++) {
            Row row = matches.get(i);
            ui.space(panel, 5);
            String state = switch (row.phase) {
                case WAITING -> t("Waiting for you", "等你处理");
                case FAILED -> t("Failed", "失败");
                case RUNNING -> t("In progress", "进行中");
                default -> t("Finished", "已结束");
            };
            TextView action = ui.action(row.title, false, () -> open(offered, picked.key, row.target));
            action.setContentDescription(row.title + " · " + state);
            ui.add(panel, action, MATCH, WRAP);
            line(panel, state + (row.project.isEmpty() ? "" : " · " + row.project)
                    + (row.agent.isEmpty() ? "" : " · " + row.agent));
        }
        if (limit < matches.size()) ui.add(panel, ui.action(t("Show more sessions", "显示更多会话"), false, () -> {
            if (Objects.equals(scope, offered) && picked.key.equals(selected)) {
                limit += PAGE;
                render();
            }
        }), MATCH, WRAP);
    }

    private void select(Scope offered, Key key) {
        if (data == null || !Objects.equals(scope, offered) || key != null && data.node(key) == null) return;
        selected = Objects.equals(selected, key) ? null : key;
        limit = PAGE;
        render();
    }

    private void open(Scope offered, Key key, Target target) {
        if (data == null || !Objects.equals(scope, offered) || !key.equals(selected)
                || data.sessions.stream().noneMatch(row -> row.target.equals(target) && row.through(key))) return;
        JSONArray rows = rows(latest, "sessions");
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row != null && target.session.equals(row.optString("sessionId")) && target.machine.equals(row.optString("machineId"))) {
                openSession.accept(row);
                return;
            }
        }
    }

    private void more(List<Node> offeredNodes) {
        Scope offered = scope;
        String[] labels = offeredNodes.stream().map(node -> node.name + "\n" + count(data.count(node.key))).toArray(String[]::new);
        more = new AlertDialog.Builder(activity).setTitle(t("More links", "更多链路"))
                .setItems(labels, (dialog, position) -> select(offered, offeredNodes.get(position).key))
                .setNegativeButton(android.R.string.cancel, null).create();
        AlertDialog shown = more;
        shown.setOnDismissListener(d -> { if (more == shown) more = null; });
        shown.show();
    }

    private String count(int value) {
        return number.apply(value) + t(value == 1 ? " unsettled session" : " unsettled sessions", " 个未结束会话");
    }
    private String t(String en, String zh) { return ui.t(en, zh); }
    private void line(LinearLayout panel, String text) {
        ui.add(panel, ui.text(text, 13, MUTED, false), MATCH, WRAP);
        ui.space(panel, 4);
    }

    /** Real focusable controls form the endpoints; the drawing is just their connecting lines. */
    private final class Board extends FrameLayout {
        final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Path path = new Path();
        final Rect a = new Rect(), b = new Rect();
        final Map<Key, View> shown = new HashMap<>();
        final List<Edge> edges = data.edges;
        final Key pickedKey = selected;

        Board() {
            super(activity);
            setWillNotDraw(false);
            LinearLayout sides = ui.row();
            sides.setBaselineAligned(false);
            ui.flex(sides, column(data.senders, true));
            ui.space(sides, 26);
            ui.flex(sides, column(data.machines, false));
            addView(sides, new FrameLayout.LayoutParams(MATCH, WRAP));
            ink.setStyle(Paint.Style.STROKE);
            ink.setStrokeCap(Paint.Cap.ROUND);
        }

        private LinearLayout column(List<Node> nodes, boolean sender) {
            LinearLayout out = ui.column();
            int visible = nodes.size() > NODES ? NODES - 1 : nodes.size();
            List<Node> shownNodes = new ArrayList<>(nodes.subList(0, visible));
            Node picked = data.node(selected);
            if (picked != null && picked.key.sender == sender && !shownNodes.contains(picked)) {
                shownNodes.set(visible - 1, picked);
            }
            Scope offered = scope;
            for (Node node : shownNodes) {
                int count = data.count(node.key);
                TextView button = ui.action(node.name, node.key.equals(selected), () -> select(offered, node.key));
                button.setSelected(node.key.equals(selected));
                ui.pad(button, 6, 6, 6, 6);
                ui.limit(button, 2);
                button.setContentDescription(node.name + " · " + (sender ? t("Sender", "请求来源") : t("Machine", "机器"))
                        + (!sender && !node.online ? " · " + t("Offline", "离线") : "") + " · " + count(count));
                shown.put(node.key, button);
                ui.add(out, button, MATCH, WRAP);
                ui.space(out, 4);
            }
            if (visible < nodes.size()) {
                List<Node> hidden = new ArrayList<>(nodes);
                hidden.removeAll(shownNodes);
                ui.add(out, ui.action(number.apply(hidden.size()) + (sender ? t(" more senders", " 个其他来源")
                        : t(" more machines", " 台其他机器")), false, () -> {
                    if (Objects.equals(scope, offered)) more(hidden);
                }), MATCH, WRAP);
            }
            return out;
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            for (Edge edge : edges) {
                View from = shown.get(edge.from), to = shown.get(edge.to);
                if (from == null || to == null) continue;
                a.set(0, 0, from.getWidth(), from.getHeight());
                b.set(0, 0, to.getWidth(), to.getHeight());
                offsetDescendantRectToMyCoords(from, a);
                offsetDescendantRectToMyCoords(to, b);
                float x = (a.right + b.left) * 0.5f;
                path.reset();
                path.moveTo(a.right, a.exactCenterY());
                path.cubicTo(x, a.exactCenterY(), x, b.exactCenterY(), b.left, b.exactCenterY());
                ink.setColor(ui.color(edge.active > 0 ? BLUE_INK : MUTED));
                ink.setAlpha(pickedKey != null && !pickedKey.equals(edge.from) && !pickedKey.equals(edge.to) ? 38 : 210);
                float density = getResources().getDisplayMetrics().density;
                ink.setStrokeWidth(density * (float) Math.min(2.8, 1.5 + 0.55 * Math.log(edge.count) / Math.log(2)));
                canvas.drawPath(path, ink);
            }
        }
    }

    private Scope scope(JSONObject world) {
        JSONObject status = world.optJSONObject("status");
        if (status == null || status.optBoolean("signedOut") || status.optBoolean("removed")) return null;
        String owner = status.optString("ownerId"), device = status.optString("deviceKeyId");
        return owner.isEmpty() || device.isEmpty() ? null : new Scope(owner, device);
    }

    private Data read(JSONObject world) {
        Map<Key, Node> senders = new LinkedHashMap<>(), machines = new LinkedHashMap<>();
        JSONArray clients = rows(world, "clients");
        for (int i = 0; i < clients.length(); i++) {
            JSONObject grant = clients.optJSONObject(i);
            if (grant == null || grant.optBoolean("revoked") || grant.optString("clientId").isEmpty()) continue;
            Key key = new Key(true, grant.optString("clientId"));
            senders.putIfAbsent(key, new Node(key, name(grant, "label", key.id), false, true));
        }
        JSONArray computers = rows(world, "machines");
        for (int i = 0; i < computers.length(); i++) {
            JSONObject computer = computers.optJSONObject(i);
            if (computer == null || computer.optString("machineId").isEmpty()) continue;
            Key key = new Key(false, computer.optString("machineId"));
            boolean local = computer.optBoolean("local");
            machines.putIfAbsent(key, new Node(key, name(computer, "machineName", key.id), local, local || computer.optBoolean("online")));
        }
        List<Row> sessions = sessions(world);
        Key owner = new Key(true, OWNER);
        if (sessions.stream().anyMatch(row -> row.unsettled() && OWNER.equals(row.sender))) {
            senders.putIfAbsent(owner, new Node(owner, t("You", "你"), false, true));
        }
        Map<Pair, int[]> paths = new LinkedHashMap<>();
        Map<Key, Integer> busy = new HashMap<>();
        for (Row row : sessions) {
            if (!row.unsettled()) continue;
            Key from = new Key(true, row.sender), to = new Key(false, row.target.machine);
            busy.merge(from, 1, Integer::sum);
            if (!senders.containsKey(from) || !machines.containsKey(to)) continue;
            int[] weight = paths.computeIfAbsent(new Pair(from, to), k -> new int[2]);
            weight[0]++;
            if (row.phase == Phase.RUNNING) weight[1]++;
        }
        List<Edge> edges = new ArrayList<>();
        paths.forEach((pair, weight) -> edges.add(new Edge(pair.from, pair.to, weight[0], weight[1])));
        List<Node> left = new ArrayList<>(senders.values()), right = new ArrayList<>(machines.values());
        left.sort(Comparator.comparingInt(node -> -busy.getOrDefault(node.key, 0)));
        right.sort(Comparator.comparing((Node node) -> !node.local).thenComparing(node -> !node.online));
        return new Data(left, right, edges, sessions, world.optBoolean("hasEarlierSessions"));
    }

    private List<Row> sessions(JSONObject world) {
        Map<Target, Row> visible = new LinkedHashMap<>();
        JSONArray rows = rows(world, "sessions");
        for (int i = 0; i < rows.length(); i++) {
            JSONObject session = rows.optJSONObject(i);
            if (session == null || session.optString("sessionId").isEmpty() || session.optString("machineId").isEmpty()
                    || "SESSION_STATUS_ARCHIVED".equals(session.optString("status"))) continue;
            Target target = new Target(session.optString("sessionId"), session.optString("machineId"));
            String project = session.optString("projectId"), agent = session.optString("agent");
            JSONObject lineage = session.optJSONObject("lineage"), model = session.optJSONObject("modelSelection");
            String parent = lineage != null && "her".equals(lineage.optString("relationship"))
                    ? lineage.optString("parentSessionId") : "";
            boolean her = "her".equals(agent) || model != null && "her".equals(model.optString("instanceId"));
            Instant updated = date(session.optString("updatedAt"));
            visible.putIfAbsent(target, new Row(target, session.optString("createdBy"),
                    name(session, "title", project.isEmpty() ? t("Untitled session", "未命名会话") : project), agent, project,
                    phase(session), updated, session.optString("createdAt").isEmpty() ? updated : date(session.optString("createdAt")),
                    her, parent));
        }
        Map<Target, Phase> children = new HashMap<>();
        for (Row row : visible.values()) {
            if (!row.parent.isEmpty() && (row.phase == Phase.RUNNING || row.phase == Phase.WAITING)) {
                Target parent = new Target(row.parent, row.target.machine);
                children.merge(parent, row.phase, (previous, next) -> previous == Phase.RUNNING ? previous : next);
            }
        }
        List<Row> out = new ArrayList<>();
        for (Row row : visible.values()) {
            if (row.her && row.phase == Phase.FINISHED) {
                Phase child = children.get(row.target);
                if (child == Phase.RUNNING) row = row.withPhase(Phase.RUNNING);
                else if (child == Phase.WAITING) continue;
            }
            if (row.phase != Phase.OMIT) out.add(row);
        }
        out.sort(Comparator.comparing(Row::phase).thenComparing(
                row -> row.phase == Phase.RUNNING ? row.created : row.updated, Comparator.reverseOrder()));
        return out;
    }

    private static Phase phase(JSONObject session) {
        String status = session.optString("status");
        if ("SESSION_STATUS_WAITING_INPUT".equals(status)) return Phase.WAITING;
        JSONObject progress = session.optJSONObject("progress");
        JSONObject failure = progress == null ? null : progress.optJSONObject("lastFailure");
        boolean idle = "SESSION_STATUS_IDLE".equals(status);
        if ("SESSION_STATUS_CRASHED".equals(status) || idle && failure != null
                && !"FAILURE_KIND_INTERRUPTED".equals(failure.optString("kind"))) return Phase.FAILED;
        if ("SESSION_STATUS_QUEUED".equals(status) && session.optBoolean("queueHeld")) return Phase.OMIT;
        if ("SESSION_STATUS_RUNNING".equals(status) || "SESSION_STATUS_PREPARING".equals(status)
                || "SESSION_STATUS_QUEUED".equals(status) || idle && session.optLong("activeBackgroundCount") > 0) {
            return Phase.RUNNING;
        }
        return Phase.FINISHED;
    }

    private static JSONArray rows(JSONObject object, String field) {
        JSONArray rows = object.optJSONArray(field);
        return rows == null ? new JSONArray() : rows;
    }

    private static String name(JSONObject object, String field, String fallback) {
        String label = object.optString(field);
        return label.isBlank() ? fallback : label;
    }

    private static Instant date(String value) {
        try { return Instant.parse(value); }
        catch (DateTimeParseException invalid) { return Instant.EPOCH; }
    }
}
