package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import ai.hermesh.android.HerConnectors.Entry;
import ai.hermesh.android.HerConnectors.Group;

import static ai.hermesh.android.HermeshUi.*;

/** An environment's configured connectors and the tools last advertised by them. */
final class HerConnectorPanel {
    private static final Group OTHER = new Group("other", "Other", "其他", List.of());
    private static final List<Group> GROUPS = Stream.concat(HerConnectors.groups().stream(), Stream.of(OTHER))
            .collect(Collectors.toList());

    private final Activity activity;
    private final HermeshUi ui;
    private final HerConnectors calls;
    private final HerConnectorAuth auth;
    private final String machine;
    private final BooleanSupplier selectionCurrent;
    private final LinearLayout body;
    private final EditText search;
    private final ScrollView scroll;
    private final AlertDialog dialog;
    private final HerConnectorAdd addConnector;
    private AlertDialog confirmation;
    private List<Connector> connectors;
    private final Map<String, List<Tool>> tools = new LinkedHashMap<>();
    private String selected = "", catalog = "", notice = "";
    private boolean reachable, quick, loading, failed, toolPage, toolLoading, toolFailed, changing;
    private int generation, listRequest, toolRequest;

    HerConnectorPanel(Activity activity, HermeshUi ui, HerConnectors calls, String machine, boolean reachable,
                      HerConnectorAuth auth) {
        this(activity, ui, calls, machine, reachable, auth, () -> true);
    }

    HerConnectorPanel(Activity activity, HermeshUi ui, HerConnectors calls, String machine, boolean reachable,
                      HerConnectorAuth auth, BooleanSupplier selectionCurrent) {
        this.activity = activity;
        this.ui = ui;
        this.calls = calls;
        this.auth = auth;
        this.machine = machine;
        this.reachable = reachable;
        this.selectionCurrent = selectionCurrent;
        addConnector = new HerConnectorAdd(activity, ui, calls);
        LinearLayout content = ui.column();
        ui.pad(content, 20, 8, 20, 12);
        search = ui.input(t("Search connectors", "搜索连接器"), false);
        search.setSingleLine(true);
        ui.add(content, search, MATCH, WRAP);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) { render(); }
            @Override public void afterTextChanged(Editable text) { }
        });
        body = ui.column();
        scroll = ui.scroll(body);
        scroll.setFocusableInTouchMode(true);
        ui.add(content, scroll, MATCH, WRAP);
        dialog = new AlertDialog.Builder(activity).setTitle(t("Connectors", "连接器"))
                .setView(content).setPositiveButton(t("Done", "完成"), null).create();
        dialog.setOnDismissListener(ignored -> { if (!dialog.isShowing()) invalidatePending(); });
        dialog.setOnShowListener(ignored -> scroll.requestFocus());
    }

    void show() { show(false); }
    void showQuick() { show(true); }
    boolean showing() { return dialog.isShowing(); }
    void refresh() { load(); }

    private void show(boolean quick) {
        if (!selectionCurrent.getAsBoolean() || dialog.isShowing() || activity.isFinishing() || activity.isDestroyed()) return;
        invalidatePending();
        this.quick = quick;
        selected = catalog = notice = "";
        toolPage = false;
        search.setVisibility(quick ? View.GONE : View.VISIBLE);
        scroll.scrollTo(0, 0);
        dialog.show();
        load();
    }

    void dismiss() {
        invalidatePending();
        dialog.dismiss();
    }

    private void invalidatePending() {
        generation++;
        addConnector.dismiss();
        closeConfirmation();
        loading = toolLoading = changing = false;
    }

    void update(boolean nextReachable) {
        if (dialog.isShowing() && !selectionCurrent.getAsBoolean()) { dismiss(); return; }
        if (reachable == nextReachable) return;
        reachable = nextReachable;
        if (!dialog.isShowing()) return;
        if (reachable) {
            load();
            if (toolPage) loadTools();
            return;
        }
        invalidatePending();
        render();
    }

    private void load() {
        if (!current(generation) || changing) return;
        failed = false;
        loading = reachable;
        render();
        if (!reachable) return;
        int request = generation, sequence = ++listRequest;
        calls.list(machine, (reply, error) -> {
            if (!current(request) || sequence != listRequest) return;
            loading = false;
            failed = error != null || reply == null || reply.optJSONArray("servers") == null;
            if (!failed) connectors = readConnectors(reply);
            render();
        });
    }

    private void loadTools() {
        if (!toolPage || selected.isEmpty() || !reachable || !current(generation)) return;
        String name = selected;
        int request = generation, sequence = ++toolRequest;
        toolLoading = true;
        toolFailed = false;
        render();
        calls.tools(machine, name, (reply, error) -> {
            if (!current(request) || sequence != toolRequest || !name.equals(selected) || !toolPage) return;
            toolLoading = false;
            toolFailed = error != null || reply == null || reply.optJSONArray("tools") == null;
            if (!toolFailed) tools.put(name, readTools(reply));
            render();
        });
    }

    private void render() {
        if (!dialog.isShowing()) return;
        if (!selectionCurrent.getAsBoolean()) { dismiss(); return; }
        body.removeAllViews();
        search.setVisibility(!quick && selected.isEmpty() && catalog.isEmpty() ? View.VISIBLE : View.GONE);
        if (!reachable) line(t("Connect to this machine to read or change its connectors.",
                "连接到此机器后可读取或更改连接器。"));
        if (quick) renderQuick();
        else if (toolPage) renderTools();
        else if (!selected.isEmpty()) renderConnector();
        else if (!catalog.isEmpty()) renderCatalogGroup();
        else renderList();
    }

    private void renderQuick() {
        renderListStatus();
        if (connectors != null && connectors.isEmpty()) line(t("No connectors yet.", "还没有连接器。"));
        if (connectors != null) {
            for (Connector connector : connectors) {
                LinearLayout row = ui.card(SURFACE, FAINT, 9);
                Switch enabled = enableSwitch(connector, connector.title);
                enabled.setTag("connector-switch-" + connector.name);
                ui.add(row, enabled, MATCH, WRAP);
                ui.add(row, ui.text(status(connector), 13, MUTED, false), MATCH, WRAP);
                ui.add(body, row, MATCH, WRAP);
                ui.space(body, 6);
            }
        }
        line(t("Her stops using a connector turned off from her next step.",
                "关掉的连接器，Her 从下一步起就不用了。"));
        action(t("Manage Connectors", "管理连接器"), () -> {
            if (!quick || !current(generation)) return;
            closeConfirmation();
            quick = false;
            transition();
        });
        TextView add = ui.action(t("Add a Custom Connector…", "添加自定义连接器…"), false, this::addCustomConnector);
        add.setEnabled(reachable && !loading && !changing);
        add.setAlpha(add.isEnabled() ? 1 : .45f);
        ui.add(body, add, MATCH, WRAP);
    }

    private void renderListStatus() {
        if (loading) line(t("Reading connectors…", "正在读取连接器…"));
        if (changing) line(t("Saving connector settings…", "正在保存连接器设置…"));
        if (!notice.isEmpty()) line(notice);
        if (failed && reachable) {
            line(t("Could not read this machine’s connectors.", "无法读取此机器的连接器。"));
            action(t("Retry", "重试"), this::load);
        }
    }

    private void renderList() {
        String query = search.getText().toString().trim().toLowerCase(Locale.ROOT);
        heading(t("Connected", "已连接"));
        renderListStatus();
        if (connectors != null && connectors.isEmpty()) line(t("No connectors yet.", "暂无连接器。"));
        boolean found = false;
        for (Group group : GROUPS) {
            List<Connector> rows = connectors == null ? List.of() : connectors.stream()
                    .filter(c -> c.group.equals(group.id()) && (match(c.name, query) || match(c.title, query)))
                    .collect(Collectors.toList());
            if (rows.isEmpty()) continue;
            found = true;
            heading(t(group.titleEn(), group.titleZh()));
            for (Connector connector : rows) {
                action(connector.title, () -> {
                    selected = connector.name;
                    notice = "";
                    transition();
                });
                line(status(connector));
            }
        }
        if (!query.isEmpty() && !found && connectors != null && !connectors.isEmpty()) {
            line(t("No connected connectors match.", "没有匹配的已连接连接器。"));
        }
        heading(t("Connector catalog", "连接器目录"));
        TextView add = ui.action(t("Add a custom connector", "添加自定义连接器"), false, this::addCustomConnector);
        add.setEnabled(reachable && !loading && !changing);
        add.setAlpha(add.isEnabled() ? 1 : .45f);
        ui.add(body, add, MATCH, WRAP);
        line(t("Use a trusted HTTPS MCP address. Connectors that run programs are set up on the host machine.",
                "请输入可信的 HTTPS MCP 地址。需要运行程序的连接器请在主机上配置。"));
        for (Group group : GROUPS) {
            List<Entry> entries = catalogEntries(group, query);
            if (entries.isEmpty()) continue;
            heading(t(group.titleEn(), group.titleZh()));
            for (Entry entry : entries.subList(0, query.isEmpty() ? Math.min(4, entries.size()) : entries.size())) {
                line(entry.title());
            }
            if (query.isEmpty() && entries.size() > 4) {
                action(t("See all · ", "查看全部 · ") + t(group.titleEn(), group.titleZh()), () -> {
                    catalog = group.id();
                    transition();
                });
            }
        }
    }

    private void addCustomConnector() {
        if (!reachable || loading || changing || !current(generation)) return;
        int request = generation;
        Set<String> names = connectors == null ? Set.of()
                : connectors.stream().map(Connector::name).collect(Collectors.toSet());
        addConnector.show(machine, names, () -> reachable && current(request), (name, reply) -> {
            if (!current(request)) return;
            if (name.isEmpty() || reply == null) {
                load();
            } else {
                connectors = readConnectors(reply);
                notice = "";
                if (quick) render();
                else {
                    selected = name;
                    transition();
                }
            }
        });
    }

    private void renderCatalogGroup() {
        action(t("Back to connectors", "返回连接器"), this::showList);
        Group group = group(catalog);
        heading(t(group.titleEn(), group.titleZh()));
        for (Entry entry : catalogEntries(group, "")) line(entry.title());
    }

    private List<Entry> catalogEntries(Group group, String query) {
        return group.entries().stream().filter(e -> (match(e.id(), query) || match(e.title(), query))
                && (connectors == null || connectors.stream().noneMatch(c -> e.id().equalsIgnoreCase(c.name))))
                .collect(Collectors.toList());
    }

    private void renderConnector() {
        action(t("Back to connectors", "返回连接器"), this::showList);
        Connector connector = connector();
        if (connector == null) {
            line(t("This connector is no longer listed.", "此连接器已不在列表中。"));
            return;
        }
        heading(connector.title);
        line(status(connector));
        if (connector.command) line(t("Local connector · Managed on the host", "本地连接器 · 在主机上管理"));
        else {
            HerConnectorAuth.Action authAction = HerConnectorAuth.action(connector.wire);
            boolean authorizing = auth.busy(machine, connector.wire);
            String origin = connector.wire.optString("summary");
            if (!origin.isEmpty()) line(t("Host: ", "主机：") + origin);
            if (connector.partial) line(t("Signed in with limited permissions.", "已登录，权限有限。"));
            else if ("logged_in".equals(connector.authState)) line(t("Signed in", "已登录"));
            else if (authAction == HerConnectorAuth.Action.NONE
                    && ("needs_login".equals(connector.authState) || "missing".equals(connector.authState))) {
                line(t("Finish signing in from Her on the host machine.", "请在主机的 Her 中完成登录。"));
            }
            if (authorizing) {
                line(t("Waiting for connector authorization…", "正在等待连接器授权…"));
                action(t("Cancel authorization", "取消授权"), auth::cancel);
            } else if (reachable && !changing && authAction != HerConnectorAuth.Action.NONE) {
                action(authAction == HerConnectorAuth.Action.SIGN_IN
                                ? t("Sign in with browser", "在浏览器登录") : t("Sign out", "退出登录"),
                        () -> auth.confirm(machine, connector.wire, connector.title, () -> {
                            if (!dialog.isShowing()) return;
                            if (auth.busy(machine, connector.wire)) render();
                            else load();
                        }));
            }
        }
        if (!notice.isEmpty()) line(notice);
        Switch enabled = enableSwitch(connector, t("Let Her use it", "允许 Her 使用"));
        ui.add(body, enabled, MATCH, WRAP);
        line(connector.canToggle ? t("Changes apply to all assistants on this machine from their next step.",
                "此更改从这台机器上各助手的下一步开始生效。")
                : t("This connection is managed on the host machine.", "此连接在主机上管理。"));
        if (changing) line(t("Saving connector settings…", "正在保存连接器设置…"));
        action(t("Tools", "工具"), () -> {
            toolPage = true;
            toolFailed = false;
            transition();
            loadTools();
        });
    }

    private Switch enableSwitch(Connector connector, String label) {
        Switch enabled = new Switch(activity);
        enabled.setText(label);
        enabled.setChecked(connector.enabled);
        enabled.setMinHeight(ui.dp(48));
        enabled.setEnabled(reachable && connector.canToggle && !loading && !changing);
        enabled.setOnClickListener(v -> {
            enabled.setChecked(connector.enabled);
            confirm(connector);
        });
        return enabled;
    }

    private void renderTools() {
        action(t("Back to connector", "返回连接器详情"), () -> {
            toolPage = toolLoading = false;
            toolRequest++;
            transition();
        });
        heading(t("Tools", "工具"));
        line(t("By default, Her can use tools marked read-only without asking. Other tools require approval.",
                "默认情况下，Her 可直接使用标记为只读的工具。其他工具需要批准。"));
        if (toolLoading) line(t("Reading tools…", "正在读取工具…"));
        if (toolFailed) {
            line(t("Could not read this connector’s tools.", "无法读取此连接器的工具。"));
            action(t("Retry", "重试"), this::loadTools);
        }
        List<Tool> rows = tools.get(selected);
        if (rows == null) return;
        if (rows.isEmpty()) line(t("No tools are recorded from its last connection.", "没有上次连接的工具记录。"));
        for (Tool tool : rows) {
            heading(tool.name);
            if (!tool.description.isEmpty()) line(tool.description);
        }
    }

    private void confirm(Connector connector) {
        if (confirmation != null && !confirmation.isShowing()) confirmation = null;
        int request = generation;
        if (!canChange(connector, request) || confirmation != null) return;
        String verb = connector.enabled ? t("Turn off", "关闭") : t("Turn on", "开启");
        AlertDialog shown = new AlertDialog.Builder(activity)
                .setTitle(t("Change connector access?", "更改连接器访问权限？"))
                .setMessage(connector.title + "\n\n" + t("This applies to all assistants on this machine.",
                        "此更改会应用到这台机器上的所有助手。"))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(verb, (d, which) -> { if (d == confirmation) apply(connector, request); }).create();
        confirmation = shown;
        shown.setOnDismissListener(ignored -> { if (confirmation == shown) confirmation = null; });
        shown.show();
    }

    private boolean canChange(Connector connector, int request) {
        return current(request) && reachable && !loading && !changing && connector.canToggle
                && (quick || !toolPage && connector.name.equals(selected))
                && connector.equals(connector(connector.name));
    }

    private void apply(Connector connector, int request) {
        if (!canChange(connector, request)) return;
        changing = true;
        notice = "";
        render();
        calls.setEnabled(machine, connector.wire, !connector.enabled, () -> reachable && current(request), (reply, error) -> {
            if (!current(request)) return;
            changing = false;
            if (error != null || reply == null || reply.optJSONArray("servers") == null) {
                notice = t("Could not confirm the change. Refreshing connector settings.",
                        "无法确认是否已更改，正在刷新连接器设置。");
                load();
                return;
            }
            connectors = readConnectors(reply);
            render();
        });
    }

    private void showList() {
        selected = catalog = notice = "";
        toolPage = toolLoading = false;
        toolRequest++;
        transition();
    }

    private void transition() {
        if (search.hasFocus() && (!selected.isEmpty() || !catalog.isEmpty())) {
            InputMethodManager keyboard = activity.getSystemService(InputMethodManager.class);
            if (keyboard != null) keyboard.hideSoftInputFromWindow(search.getWindowToken(), 0);
            search.clearFocus();
        }
        render();
        scroll.scrollTo(0, 0);
    }

    private Connector connector() { return connector(selected); }

    private Connector connector(String name) {
        if (connectors == null) return null;
        for (Connector connector : connectors) if (connector.name.equals(name)) return connector;
        return null;
    }

    private boolean current(int request) {
        return dialog.isShowing() && generation == request && selectionCurrent.getAsBoolean();
    }

    private void closeConfirmation() {
        if (confirmation != null) confirmation.dismiss();
        confirmation = null;
    }

    private String status(Connector c) {
        if (!c.enabled) return t("Turned off", "已关闭");
        return switch (c.state) {
            case "ok" -> t("Available · ", "可用 · ") + c.tools + t(" tools", " 个工具");
            case "failed" -> t("Could not connect", "无法连接");
            case "needs_login" -> t("Needs sign-in", "需要登录");
            case "untrusted" -> t("Trust required on the host", "需要在主机上授予信任");
            default -> t("Not checked yet", "尚未检查");
        };
    }

    private void action(String text, Runnable run) {
        ui.add(body, ui.action(text, false, run), MATCH, WRAP);
        ui.space(body, 5);
    }

    private void heading(String text) {
        ui.space(body, 10);
        TextView label = ui.title(text, 16);
        label.setAccessibilityHeading(true);
        ui.add(body, label, MATCH, WRAP);
    }

    private void line(String text) {
        ui.add(body, ui.text(text, 14, MUTED, false), MATCH, WRAP);
        ui.space(body, 5);
    }

    private String t(String en, String zh) { return ui.t(en, zh); }

    private static Group group(String id) {
        for (Group group : GROUPS) if (group.id().equals(id)) return group;
        return OTHER;
    }

    private static boolean match(String value, String query) {
        return value.toLowerCase(Locale.ROOT).contains(query);
    }

    static List<Connector> readConnectors(JSONObject reply) {
        Map<String, Connector> rows = new LinkedHashMap<>();
        JSONArray servers = reply.optJSONArray("servers");
        for (int i = 0; servers != null && i < servers.length(); i++) {
            JSONObject row = servers.optJSONObject(i);
            if (row == null || !(row.opt("name") instanceof String name) || name.isBlank()) continue;
            Group group = group(row.optString("group"));
            String title = clean(name, 80);
            for (Group known : GROUPS) for (Entry entry : known.entries()) {
                if (entry.id().equalsIgnoreCase(name)) {
                    title = entry.title();
                    group = known;
                }
            }
            if (title.isEmpty()) continue;
            JSONObject status = row.optJSONObject("status");
            String state = status == null ? "" : status.optString("state");
            int tools = status == null ? 0 : Math.max(0, status.optInt("tools"));
            String transport = row.optString("transport");
            boolean enabled = row.optBoolean("enabled", true), command = "stdio".equals(transport);
            boolean canToggle = row.optBoolean("canToggle") && row.optBoolean("editable") && "user".equals(row.optString("layer"))
                    && ("http".equals(transport) || "sse".equals(transport));
            rows.putIfAbsent(name, new Connector(name, title, group.id(), enabled, command, canToggle, state,
                    row.optString("auth_state"), row.optBoolean("auth_partial"), tools, row));
        }
        List<Connector> sorted = new ArrayList<>(rows.values());
        sorted.sort(Comparator.comparing((Connector c) -> !c.enabled || !("needs_login".equals(c.state) || "failed".equals(c.state)))
                .thenComparing(Connector::command).thenComparing(Connector::title, String.CASE_INSENSITIVE_ORDER));
        return List.copyOf(sorted);
    }

    static List<Tool> readTools(JSONObject reply) {
        Map<String, Tool> result = new LinkedHashMap<>();
        JSONArray rows = reply.optJSONArray("tools");
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            String name = clean(row.optString("name"), 120);
            String detail = clean(row.optString("title"), 200);
            if (detail.isEmpty()) detail = clean(row.optString("description"), 200);
            if (!name.isEmpty()) result.putIfAbsent(name, new Tool(name, detail));
        }
        return List.copyOf(result.values());
    }

    private static String clean(String text, int max) {
        String value = text.replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]+", " ").trim();
        return value.codePointCount(0, value.length()) > max ? value.substring(0, value.offsetByCodePoints(0, max)) : value;
    }

    record Connector(String name, String title, String group, boolean enabled, boolean command, boolean canToggle,
                     String state, String authState, boolean partial, int tools, JSONObject wire) { }
    record Tool(String name, String description) { }
}
