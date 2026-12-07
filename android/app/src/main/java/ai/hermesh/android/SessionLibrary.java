package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

/** The session library searches the synchronized summaries; it never sends a query to an agent. */
final class SessionLibrary {
    enum GroupBy { STATUS, DATE, PROJECT, PROVIDER, MACHINE, NONE }
    enum SortBy { DEFAULT, CREATED, ACTIVE }
    enum State { ALL, WAITING, RUNNING, FAILED, DONE }
    enum Scope { PROJECT, PROVIDER, MACHINE }
    record Group(String id, String title, List<JSONObject> rows, boolean collapsed, SessionFamily family, boolean nested) {
        List<JSONObject> children(JSONObject row) { return nested ? family.children(row) : List.of(); }
    }
    record Criterion(Scope scope, String value, String label) {}
    private record Label(String english, String chinese) {}

    private final Activity activity;
    private final HermeshUi ui;
    private final SharedPreferences preferences;
    private final SessionManualOrder manualOrder;
    private final HashSet<String> collapsed;
    private final HashSet<String> expandedFamilies = new HashSet<>();
    private final Map<Scope, Criterion> filters = new HashMap<>();
    private List<JSONObject> sessions = Collections.emptyList();
    private Map<String, String> machineNames = Collections.emptyMap();
    private List<String> recent = Collections.emptyList();
    private String workspace = "";
    private GroupBy group;
    private SortBy sort;
    private State state = State.ALL;
    private boolean newest;
    private boolean metadata;
    private boolean preview;
    private boolean searching;
    private boolean nested = true;

    SessionLibrary(Activity activity, HermeshUi ui) {
        this(activity, ui, activity.getSharedPreferences("session-library", Context.MODE_PRIVATE), new SessionManualOrder(activity));
    }

    SessionLibrary(Activity activity, HermeshUi ui, SharedPreferences preferences, SessionManualOrder manualOrder) {
        this.activity = activity;
        this.ui = ui;
        this.preferences = preferences;
        this.manualOrder = manualOrder;
        collapsed = new HashSet<>(preferences.getStringSet("collapsed", Collections.emptySet()));
        group = stored("group", GroupBy.STATUS);
        sort = stored("sort", SortBy.DEFAULT);
        newest = preferences.getBoolean("newest", true);
        metadata = preferences.getBoolean("metadata", false);
        preview = preferences.getBoolean("preview", false);
    }

    void setWorkspace(String ownerId) {
        if (workspace.equals(ownerId)) return;
        workspace = ownerId;
        filters.clear();
        state = State.ALL;
        recent = readRecent();
        nested = preferences.getBoolean("nested." + workspace, true);
        expandedFamilies.clear();
    }

    EditText addSearchControls(LinearLayout body, String query, Consumer<String> change, Runnable updateSessions) {
        EditText search = ui.input(t("Search sessions", "搜索会话"), false);
        search.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        search.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        search.setText(query);
        ui.add(body, search, MATCH, WRAP);
        ui.space(body, 7);
        LinearLayout row = ui.row();
        TextView filter = ui.action(filterLabel(), false, null);
        filter.setOnClickListener(ignored -> filterMenu(() -> {
            filter.setText(filterLabel());
            updateSessions.run();
        }));
        ui.flex(row, filter);
        ui.space(row, 5);
        ui.flex(row, ui.action(t("View options", "显示选项"), false, () -> viewMenu(updateSessions)));
        ui.space(row, 5);
        ui.flex(row, ui.action(t("Recent searches", "最近搜索"), false, () -> showRecent(search)));
        ui.add(body, row, MATCH, WRAP);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                change.accept(s.toString());
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        search.setOnEditorActionListener((view, action, key) -> {
            if (action != EditorInfo.IME_ACTION_SEARCH) return false;
            remember(search.getText().toString());
            InputMethodManager keyboard = activity.getSystemService(InputMethodManager.class);
            if (keyboard != null) keyboard.hideSoftInputFromWindow(search.getWindowToken(), 0);
            search.clearFocus();
            return true;
        });
        return search;
    }

    List<Group> groups(List<JSONObject> sessions, List<JSONObject> machines, String query, boolean showArchived) {
        this.sessions = sessions;
        machineNames = namesOf(machines);
        searching = !query.trim().isEmpty() || hasFilter();
        LocalDate today = LocalDate.now();
        SessionFamily family = SessionFamily.build(sessions);
        boolean showNested = nested && !searching;
        Map<String, List<JSONObject>> result = sections(sessions, machineNames, query, showArchived, group, sort, newest,
                state, filters, today, ZoneId.systemDefault(), family, showNested);
        if (!searching) applyManualOrder(result, family);
        List<Group> out = new ArrayList<>();
        for (Map.Entry<String, List<JSONObject>> section : result.entrySet()) {
            String id = section.getKey();
            out.add(new Group(id, heading(id).replace('\n', ' '),
                    Collections.unmodifiableList(section.getValue()), !searching && collapsed.contains(id), family, showNested));
        }
        return out;
    }

    /** Uses the library's layout without applying or changing its active search and filters. */
    List<Group> drawerGroups(List<JSONObject> sessions, List<JSONObject> machines) {
        Map<String, String> names = namesOf(machines);
        SessionFamily family = SessionFamily.build(sessions);
        Map<String, List<JSONObject>> sections = sections(sessions, names, "", false, group, sort, newest,
                State.ALL, Map.of(), LocalDate.now(), ZoneId.systemDefault(), family, nested);
        applyManualOrder(sections, family);
        List<Group> groups = new ArrayList<>();
        boolean addActive = group == GroupBy.STATUS && !sections.isEmpty() && !sections.containsKey("active");
        for (Map.Entry<String, List<JSONObject>> section : sections.entrySet()) {
            String id = section.getKey();
            if (addActive && "done".equals(id)) {
                groups.add(new Group("active", heading("active", names), List.of(), false, family, nested));
                addActive = false;
            }
            groups.add(new Group(id, heading(id, names).replace('\n', ' '), section.getValue(), false, family, nested));
        }
        if (addActive) groups.add(new Group("active", heading("active", names), List.of(), false, family, nested));
        return groups;
    }

    private void applyManualOrder(Map<String, List<JSONObject>> sections, SessionFamily family) {
        List<JSONObject> pinned = sections.get("pinned");
        if (pinned != null) SessionManualOrder.apply(pinned, manualOrder.load(workspace, SessionManualOrder.Group.PINNED),
                row -> row.optString("sessionId"), row -> true);
        List<String> active = manualOrder.load(workspace, SessionManualOrder.Group.ACTIVE);
        sections.forEach((id, rows) -> {
            if (!"pinned".equals(id) && !"archived".equals(id)) SessionManualOrder.apply(rows, active,
                    row -> row.optString("sessionId"), row -> family.summary(row).phase() == SessionFamily.Phase.ACTIVE);
        });
    }

    private static SessionManualOrder.Group orderGroup(String id) {
        return switch (id) {
            case "pinned" -> SessionManualOrder.Group.PINNED;
            case "active" -> SessionManualOrder.Group.ACTIVE;
            default -> null;
        };
    }

    boolean move(List<JSONObject> sessions, List<JSONObject> machines, WorkspaceDrawer.ShortcutMove move) {
        SessionManualOrder.Group scope = orderGroup(move.groupId());
        if (scope == null) return false;
        for (Group section : drawerGroups(sessions, machines)) {
            if (!section.id().equals(move.groupId())) continue;
            WorkspaceDrawer.Shortcut from = move.source(), to = move.target();
            if (!containsExact(section.rows(), from) || !containsExact(section.rows(), to)) return false;
            return manualOrder.move(workspace, scope, ids(section.rows()), from.sessionId(), to.sessionId(), move.after());
        }
        return false;
    }

    private static boolean containsExact(List<JSONObject> rows, WorkspaceDrawer.Shortcut wanted) {
        return rows.stream().filter(row -> wanted.sessionId().equals(row.optString("sessionId")))
                .count() == 1 && rows.stream().anyMatch(row -> wanted.sessionId().equals(row.optString("sessionId"))
                        && wanted.machineId().equals(row.optString("machineId")));
    }

    private static List<String> ids(List<JSONObject> rows) {
        List<String> ids = new ArrayList<>();
        for (JSONObject row : rows) ids.add(row.optString("sessionId"));
        return ids;
    }

    void notePin(List<JSONObject> sessions, List<JSONObject> machines, JSONObject receipt) {
        String id = receipt.optString("sessionId"), machine = receipt.optString("machineId");
        if (id.isEmpty() || machine.isEmpty() || receipt.has("pinned") && !(receipt.opt("pinned") instanceof Boolean)) return;
        boolean pinned = receipt.optBoolean("pinned");
        List<JSONObject> updated = new ArrayList<>(sessions);
        updated.removeIf(row -> id.equals(row.optString("sessionId")) && machine.equals(row.optString("machineId")));
        updated.add(receipt);
        List<String> parents = List.of();
        for (Group section : drawerGroups(updated, machines)) {
            if ("pinned".equals(section.id())) {
                parents = ids(section.rows());
                break;
            }
        }
        if (!pinned || parents.contains(id)) manualOrder.setPinned(workspace, parents, id, pinned);
    }

    Set<String> collapsedFamilies() {
        return new HashSet<>(preferences.getStringSet("collapsedFamilies." + workspace, Set.of()));
    }

    void toggleFamily(String machine, String session) {
        if (workspace.isEmpty()) return;
        String key = WorkspaceDrawer.familyKey(machine, session);
        Set<String> values = collapsedFamilies();
        if (!values.remove(key)) values.add(key);
        preferences.edit().putStringSet("collapsedFamilies." + workspace, values).apply();
        expandedFamilies.remove(key);
    }

    boolean familyCollapsed(JSONObject row) { return collapsedFamilies().contains(familyKey(row)); }

    SessionFamily.Slice visibleChildren(Group group, JSONObject row, String selectedSession) {
        return group.family().slice(row, expandedFamilies.contains(familyKey(row)), selectedSession);
    }

    void expandFamily(JSONObject row) { expandedFamilies.add(familyKey(row)); }

    private static String familyKey(JSONObject row) {
        return WorkspaceDrawer.familyKey(row.optString("machineId"), row.optString("sessionId"));
    }

    static boolean drawerPriority(JSONObject session) { return attention(session) || running(session); }

    private static Map<String, String> namesOf(List<JSONObject> machines) {
        Map<String, String> names = new LinkedHashMap<>();
        for (JSONObject machine : machines) {
            String id = machine.optString("machineId");
            if (!id.isEmpty()) names.put(id, nonempty(machine.optString("machineName"), id));
        }
        return names;
    }

    boolean hasFilter() { return state != State.ALL || !filters.isEmpty(); }
    boolean showMetadata() { return metadata || searching; }
    boolean showPreview() { return preview || searching; }

    View rowBadge(JSONObject session) {
        if (attention(session) || running(session) || !status(session, "IDLE") && !archived(session)) return null;
        SessionGitStatus.Label badge = new SessionGitStatus(session).badge(ui);
        return badge == null ? null : ui.pill(badge.text(), badge.color(), badge.background());
    }

    View gitPreview(JSONObject session) {
        if (!showPreview()) return null;
        SessionGitStatus git = new SessionGitStatus(session);
        SessionGitStatus.Label summary = git.summary(ui, false);
        if (summary == null && git.branch.isEmpty()) return null;
        LinearLayout card = ui.column();
        ui.pad(card, 8, 6, 8, 6);
        card.setBackground(ui.shape(summary == null ? LIGHT : summary.background(), 8, 0));
        if (summary != null) {
            TextView headline = ui.text(summary.text(), 12, summary.color(), true);
            ui.limit(headline, 2);
            ui.add(card, headline, MATCH, WRAP);
        }
        if (!git.branch.isEmpty()) {
            if (summary != null) ui.space(card, 3);
            TextView branch = ui.text(git.branchPath(), 11, MUTED, false);
            ui.limit(branch, 2);
            ui.add(card, branch, MATCH, WRAP);
        }
        if (!git.commit.isEmpty()) {
            ui.space(card, 3);
            TextView latest = ui.text(git.commit, 11, MUTED, false);
            ui.limit(latest, 1);
            ui.add(card, latest, MATCH, WRAP);
        }
        return card;
    }

    void toggle(String id) {
        if (searching || id.equals("none") || id.equals("results")) return;
        if (!collapsed.remove(id)) collapsed.add(id);
        preferences.edit().putStringSet("collapsed", new HashSet<>(collapsed)).apply();
    }

    void remember(String query) {
        String text = query.trim();
        if (workspace.isEmpty() || text.isEmpty()) return;
        List<String> kept = new ArrayList<>();
        kept.add(text);
        for (String old : recent) {
            if (kept.size() == 8) break;
            if (!old.equalsIgnoreCase(text)) kept.add(old);
        }
        recent = kept;
        saveRecent();
    }

    private void showRecent(EditText search) {
        if (recent.isEmpty()) {
            new AlertDialog.Builder(activity).setTitle(t("Recent searches", "最近搜索"))
                    .setMessage(t("When you submit a search, it will appear here.", "提交过的搜索会显示在这里。"))
                    .setPositiveButton(android.R.string.ok, null).show();
            return;
        }
        String[] choices = recent.toArray(new String[0]);
        new AlertDialog.Builder(activity).setTitle(t("Recent searches", "最近搜索"))
                .setItems(choices, (dialog, index) -> {
                    search.setText(choices[index]);
                    search.setSelection(choices[index].length());
                    remember(choices[index]);
                })
                .setNeutralButton(t("Clear history", "清除历史"), (dialog, which) -> {
                    recent = Collections.emptyList();
                    saveRecent();
                })
                .setNegativeButton(android.R.string.cancel, null).show();
    }

    private String filterLabel() {
        int count = filters.size() + (state == State.ALL ? 0 : 1);
        return t("Filters", "筛选") + (count == 0 ? "" : " (" + count + ")");
    }

    private void filterMenu(Runnable changed) {
        String[] options = {
                t("Status", "状态") + " · " + stateName(state),
                scopeOption(Scope.PROJECT),
                scopeOption(Scope.PROVIDER),
                scopeOption(Scope.MACHINE)
        };
        AlertDialog.Builder menu = new AlertDialog.Builder(activity).setTitle(t("Filter sessions", "筛选会话"))
                .setItems(options, (dialog, index) -> {
                    switch (index) {
                        case 0 -> pickEnum(t("Status", "状态"), State.values(), state, this::stateName, selected -> {
                            state = selected;
                            changed.run();
                        });
                        case 1 -> pickScope(Scope.PROJECT, changed);
                        case 2 -> pickScope(Scope.PROVIDER, changed);
                        case 3 -> pickScope(Scope.MACHINE, changed);
                    }
                }).setNegativeButton(android.R.string.cancel, null);
        if (hasFilter()) menu.setNeutralButton(t("Reset filters", "重置筛选"), (d, w) -> {
            filters.clear();
            state = State.ALL;
            changed.run();
        });
        menu.show();
    }

    private String scopeOption(Scope scope) {
        Criterion item = filters.get(scope);
        return scopeName(scope) + (item == null ? "" : " · " + item.label());
    }

    private void pickScope(Scope scope, Runnable changed) {
        String key = field(scope);
        Map<String, String> names = new HashMap<>();
        for (JSONObject s : sessions) {
            String value = s.optString(key);
            if (!value.isEmpty()) names.put(value, scope == Scope.MACHINE ? machineNames.getOrDefault(value, value) : value);
        }
        List<String> keys = new ArrayList<>(names.keySet());
        keys.sort(Comparator.comparing((String id) -> names.get(id), String.CASE_INSENSITIVE_ORDER)
                .thenComparing(Function.identity()));
        List<String> labels = new ArrayList<>();
        labels.add(t("Any", "不限"));
        for (String id : keys) labels.add(names.get(id));
        Criterion previous = filters.get(scope);
        int selected = previous == null ? 0 : keys.indexOf(previous.value()) + 1;
        new AlertDialog.Builder(activity).setTitle(scopeName(scope)).setSingleChoiceItems(labels.toArray(new String[0]),
                selected, (d, index) -> {
                    d.dismiss();
                    if (index == 0) filters.remove(scope);
                    else filters.put(scope, new Criterion(scope, keys.get(index - 1), labels.get(index)));
                    changed.run();
                }).setNegativeButton(android.R.string.cancel, null).show();
    }

    private void viewMenu(Runnable changed) {
        String owner = workspace;
        String[] options = { t("Group: ", "分组：") + groupName(group), t("Sort: ", "排序：") + sortName(sort),
                newest ? t("Order: newest first", "顺序：从新到旧") : t("Order: oldest first", "顺序：从旧到新"),
                metadata ? t("Hide row details", "隐藏条目详情") : t("Show row details", "显示条目详情"),
                preview ? t("Hide message previews", "隐藏消息预览") : t("Show message previews", "显示消息预览"),
                nested ? t("Show delegated sessions separately", "平铺委派任务") : t("Nest delegated sessions under Her", "折叠显示 Her 委派任务"),
                t("Reset manual order", "重置手动排序") };
        new AlertDialog.Builder(activity).setTitle(t("View options", "显示选项")).setItems(options, (d, option) -> {
            if (!owner.equals(workspace)) return;
            if (option == 0) {
                pickEnum(t("Group sessions", "分组会话"), GroupBy.values(), group, this::groupName,
                        value -> { group = value; saveLayout(changed); });
            } else if (option == 1) {
                pickEnum(t("Sort sessions", "排序会话"), SortBy.values(), sort, this::sortName,
                        value -> { sort = value; saveLayout(changed); });
            } else {
                if (option == 2) newest = !newest;
                else if (option == 3) metadata = !metadata;
                else if (option == 4) preview = !preview;
                else if (option == 5) {
                    nested = !nested;
                    if (!workspace.isEmpty()) preferences.edit().putBoolean("nested." + workspace, nested).apply();
                } else if (option == 6) {
                    manualOrder.reset(workspace, SessionManualOrder.Group.PINNED);
                    manualOrder.reset(workspace, SessionManualOrder.Group.ACTIVE);
                }
                saveLayout(changed);
            }
        }).setNegativeButton(android.R.string.cancel, null).show();
    }

    private <E extends Enum<E>> void pickEnum(String title, E[] options, E current, Function<E, String> names,
            Consumer<E> selected) {
        String[] labels = new String[options.length];
        for (int i = 0; i < options.length; i++) labels[i] = names.apply(options[i]);
        new AlertDialog.Builder(activity).setTitle(title).setSingleChoiceItems(labels, current.ordinal(), (d, index) -> {
            d.dismiss();
            selected.accept(options[index]);
        }).setNegativeButton(android.R.string.cancel, null).show();
    }

    private void saveLayout(Runnable changed) {
        preferences.edit().putString("group", group.name()).putString("sort", sort.name())
                .putBoolean("newest", newest).putBoolean("metadata", metadata).putBoolean("preview", preview).apply();
        changed.run();
    }

    private <E extends Enum<E>> E stored(String key, E fallback) {
        try { return Enum.valueOf(fallback.getDeclaringClass(), preferences.getString(key, fallback.name())); }
        catch (IllegalArgumentException e) { return fallback; }
    }

    private List<String> readRecent() {
        if (workspace.isEmpty()) return Collections.emptyList();
        List<String> out = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(preferences.getString("recent." + workspace, "[]"));
            for (int i = 0; i < array.length() && out.size() < 8; i++) {
                String value = array.optString(i);
                if (!value.isEmpty()) out.add(value);
            }
        } catch (JSONException ignored) {}
        return out;
    }

    private void saveRecent() {
        if (!workspace.isEmpty()) preferences.edit().putString("recent." + workspace, new JSONArray(recent).toString()).apply();
    }

    private String heading(String id) { return heading(id, machineNames); }

    private String heading(String id, Map<String, String> names) {
        switch (id) {
            case "results": return t("Search results", "搜索结果");
            case "none": return "";
            case "pinned": return t("Pinned", "已置顶");
            case "archived": return t("Archived", "已归档");
            case "attention": return t("Needs you", "待处理");
            case "active": return t("In progress", "进行中");
            case "done": return t("Done", "已完成");
            case "today": return t("Today", "今天");
            case "yesterday": return t("Yesterday", "昨天");
            case "week": return t("Last 7 days", "最近 7 天");
            case "earlier": return t("Earlier", "更早");
            default:
                String value = id.substring(id.indexOf(':') + 1);
                return switch (group) {
                    case PROJECT -> nonempty(value, t("No project", "无项目"));
                    case PROVIDER -> nonempty(value, t("Unknown provider", "未知服务商"));
                    case MACHINE -> nonempty(names.getOrDefault(value, value), t("Unknown machine", "未知机器"));
                    default -> value;
                };
        }
    }

    private String groupName(GroupBy value) {
        return t(switch (value) {
            case STATUS -> new Label("Status", "状态");
            case DATE -> new Label("Date", "日期");
            case PROJECT -> new Label("Project", "项目");
            case PROVIDER -> new Label("Coding agent", "编码智能体");
            case MACHINE -> new Label("Machine", "机器");
            case NONE -> new Label("No grouping", "不分组");
        });
    }

    private String sortName(SortBy value) {
        return t(switch (value) {
            case DEFAULT -> new Label("Workspace default", "工作台默认");
            case CREATED -> new Label("Created", "创建时间");
            case ACTIVE -> new Label("Last active", "最后活动");
        });
    }

    private String stateName(State value) {
        return t(switch (value) {
            case ALL -> new Label("Any", "不限");
            case WAITING -> new Label("Needs you", "待处理");
            case RUNNING -> new Label("In progress", "进行中");
            case FAILED -> new Label("Failed", "运行失败");
            case DONE -> new Label("Done", "已完成");
        });
    }

    private String scopeName(Scope scope) {
        return switch (scope) {
            case PROJECT -> groupName(GroupBy.PROJECT);
            case PROVIDER -> groupName(GroupBy.PROVIDER);
            case MACHINE -> groupName(GroupBy.MACHINE);
        };
    }

    private String t(Label label) { return t(label.english(), label.chinese()); }
    private String t(String en, String zh) { return ui.t(en, zh); }

    static Map<String, List<JSONObject>> sections(List<JSONObject> sessions, Map<String, String> machines,
            String query, boolean showArchived, GroupBy grouping, SortBy sort, boolean newest, State state,
            Map<Scope, Criterion> filters, LocalDate today, ZoneId zone) {
        return sections(sessions, machines, query, showArchived, grouping, sort, newest, state,
                filters, today, zone, SessionFamily.build(sessions), true);
    }

    private static Map<String, List<JSONObject>> sections(List<JSONObject> sessions, Map<String, String> machines,
            String query, boolean showArchived, GroupBy grouping, SortBy sort, boolean newest, State state,
            Map<Scope, Criterion> filters, LocalDate today, ZoneId zone, SessionFamily family, boolean nested) {
        String text = query.trim().toLowerCase(Locale.ROOT);
        boolean search = !text.isEmpty() || state != State.ALL || !filters.isEmpty();
        Map<String, List<JSONObject>> groups = new HashMap<>();
        for (JSONObject s : sessions) {
            if (s.optString("sessionId").isEmpty() || archived(s) && !showArchived || !matches(s, state)) continue;
            if (!filters.values().stream().allMatch(f -> f.value().equals(s.optString(field(f.scope()))))) continue;
            if (!text.isEmpty() && !searchText(s, machines).toLowerCase(Locale.ROOT).contains(text)) continue;
            if (!search && nested && family.parent(s) != null) continue;
            String key;
            if (search) key = "results";
            else if (archived(s)) key = "archived";
            else if (s.optBoolean("pinned")) key = "pinned";
            else key = switch (grouping) {
                case STATUS -> switch (family.summary(s).phase()) {
                    case ATTENTION -> "attention";
                    case ACTIVE -> "active";
                    case DONE -> "done";
                };
                case DATE -> dateGroup(family.summary(s).updated(), today, zone);
                case PROJECT -> "project:" + (HerStartTargets.her(s) ? "Her" : s.optString("projectId"));
                case PROVIDER -> "provider:" + s.optString("agent");
                case MACHINE -> "machine:" + s.optString("machineId");
                case NONE -> "none";
            };
            groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(s);
        }
        List<String> ordered = new ArrayList<>(groups.keySet());
        ordered.sort(Comparator.comparingInt((String key) -> groupRank(key, newest))
                .thenComparing(key -> key.startsWith("machine:")
                        ? machines.getOrDefault(key.substring(8), key.substring(8)) : key,
                        String.CASE_INSENSITIVE_ORDER).thenComparing(Function.identity()));
        Map<String, List<JSONObject>> out = new LinkedHashMap<>();
        for (String key : ordered) {
            Comparator<JSONObject> clock;
            if (search) {
                clock = Comparator.comparingInt((JSONObject s) -> family.summary(s).phase().ordinal())
                        .thenComparing(s -> family.summary(s).updated(), Comparator.reverseOrder());
            } else {
                clock = Comparator.comparing(s -> time(s, sort, key.equals("pinned"), family.summary(s)));
                if (newest) clock = clock.reversed();
            }
            List<JSONObject> values = groups.get(key);
            values.sort(clock.thenComparing(s -> s.optString("sessionId")));
            out.put(key, values);
        }
        return out;
    }

    private static String field(Scope scope) {
        return switch (scope) {
            case PROJECT -> "projectId";
            case PROVIDER -> "agent";
            case MACHINE -> "machineId";
        };
    }

    private static String searchText(JSONObject s, Map<String, String> machines) {
        String machine = s.optString("machineId");
        return String.join("\n", s.optString("title"), s.optString("projectId"), s.optString("agent"),
                s.optString("branch"), machines.getOrDefault(machine, machine), s.optString("createdBy"),
                progress(s).optString("lastMessageExcerpt"));
    }

    private static int groupRank(String key, boolean newest) {
        return switch (key) {
            case "pinned" -> 0;
            case "attention" -> 1;
            case "active" -> 2;
            case "done" -> 3;
            case "today" -> newest ? 1 : 4;
            case "yesterday" -> newest ? 2 : 3;
            case "week" -> newest ? 3 : 2;
            case "earlier" -> newest ? 4 : 1;
            case "archived" -> 10;
            case "project:Her", "provider:her" -> 4;
            default -> 5;
        };
    }

    private static String dateGroup(Instant updated, LocalDate today, ZoneId zone) {
        LocalDate date = updated.atZone(zone).toLocalDate();
        if (date.equals(today)) return "today";
        if (date.equals(today.minusDays(1))) return "yesterday";
        if (!date.isBefore(today.minusDays(6))) return "week";
        return "earlier";
    }

    private static Instant time(JSONObject s, SortBy sort, boolean pinned, SessionFamily.Summary family) {
        Instant updated = family.updated();
        Instant created = timestamp(s.optString("createdAt"), updated);
        if (sort == SortBy.CREATED || pinned && sort == SortBy.DEFAULT) return created;
        if (family.count() > 0) return updated;
        if (!running(s) || attention(s)) return updated;
        return sort == SortBy.DEFAULT ? created : timestamp(progress(s).optString("turnStartedAt"), created);
    }

    private static boolean matches(JSONObject s, State state) {
        return switch (state) {
            case ALL -> true;
            case WAITING -> status(s, "WAITING_INPUT");
            case RUNNING -> running(s);
            case FAILED -> failed(s);
            case DONE -> status(s, "IDLE") && !failed(s);
        };
    }

    private static boolean archived(JSONObject s) { return status(s, "ARCHIVED"); }
    private static boolean attention(JSONObject s) {
        return status(s, "WAITING_INPUT") || failed(s) || status(s, "QUEUED") && s.optBoolean("queueHeld");
    }

    private static boolean failed(JSONObject s) {
        JSONObject failure = progress(s).optJSONObject("lastFailure");
        return status(s, "CRASHED") || status(s, "IDLE") && failure != null
                && !"FAILURE_KIND_INTERRUPTED".equals(failure.optString("kind"));
    }

    private static boolean running(JSONObject s) {
        return status(s, "RUNNING") || status(s, "PREPARING") || status(s, "QUEUED") && !s.optBoolean("queueHeld")
                || status(s, "IDLE") && s.optLong("activeBackgroundCount") > 0;
    }

    private static boolean status(JSONObject s, String state) {
        return s.optString("status").equals("SESSION_STATUS_" + state);
    }

    private static JSONObject progress(JSONObject s) {
        JSONObject progress = s.optJSONObject("progress");
        return progress == null ? new JSONObject() : progress;
    }

    private static Instant timestamp(String value) { return timestamp(value, Instant.EPOCH); }
    private static Instant timestamp(String value, Instant fallback) {
        if (value.isEmpty()) return fallback;
        try { return Instant.parse(value); }
        catch (DateTimeParseException ignored) { return fallback; }
    }

    private static String nonempty(String text, String fallback) { return text.isEmpty() ? fallback : text; }
}
