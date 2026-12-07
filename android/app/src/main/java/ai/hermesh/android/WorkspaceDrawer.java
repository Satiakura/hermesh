package ai.hermesh.android;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.view.DragEvent;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static ai.hermesh.android.HermeshUi.*;

/** The sidebar only presents destinations; the activity resolves workspace and session identity. */
final class WorkspaceDrawer {
    enum Destination { NEW_SESSION, HER, OVERVIEW, SESSIONS, MACHINES, SETTINGS, SEARCH }

    record Shortcut(String machineId, String sessionId, String title, String detail, boolean selected, boolean priority,
                    List<Shortcut> children) {
        Shortcut {
            children = children == null ? List.of()
                    : List.copyOf(children.stream().filter(row -> row != null).collect(Collectors.toList()));
        }
        Shortcut(String machineId, String sessionId, String title, String detail, boolean selected, boolean priority) {
            this(machineId, sessionId, title, detail, selected, priority, List.of());
        }
        Shortcut(String machineId, String sessionId, String title, String detail, boolean selected) {
            this(machineId, sessionId, title, detail, selected, false);
        }
        Shortcut(String machineId, String sessionId, String title, String detail) {
            this(machineId, sessionId, title, detail, false, false);
        }
    }

    record ShortcutMove(String groupId, Shortcut source, Shortcut target, boolean after) {}

    record SessionGroup(String id, String title, List<Shortcut> rows) {
        boolean foldsRows() {
            return id.startsWith("project:") || id.startsWith("provider:") || id.startsWith("machine:");
        }
    }

    private static final int MAX_SHORTCUTS = 6;
    private static final int INITIAL_GROUP_ROWS = 5, MORE_GROUP_ROWS = 10;
    private static final int INITIAL_FAMILY_ROWS = 5;
    static final int MOVE_UP_ACTION = 0x00f22031, MOVE_DOWN_ACTION = 0x00f22032;
    private final Activity activity;
    private final HermeshUi ui;
    private final Set<String> collapsed = new HashSet<>();
    private final Set<String> localCollapsedFamilies = new HashSet<>();
    private String groupWorkspace = "";
    private Dialog dialog;
    private DrawerRows showingRows;
    private Dragged drag;

    private record DrawerRows(Dialog window, Set<String> collapsedFamilies, Set<String> expandedFamilies,
                              Consumer<Shortcut> onToggle, Consumer<ShortcutMove> onMove, Map<String, ShownGroup> groups) {}
    private static final class ShownGroup {
        SessionGroup group;
        Runnable render;
        ShownGroup(SessionGroup group) { this.group = group; }
    }
    private record Dragged(DrawerRows drawer, String group, Shortcut source, View origin) {}
    private record Reorder(DrawerRows drawer, String group, Shortcut source, Shortcut up, Shortcut down) {}

    WorkspaceDrawer(Activity activity, HermeshUi ui) {
        this.activity = activity;
        this.ui = ui;
    }

    void show(String workspaceName, String workspaceDetail, Destination selected, List<Shortcut> recent,
              Consumer<Destination> onChoose, Consumer<Shortcut> onShortcut) {
        show(workspaceName, workspaceDetail, selected, "", recent, List.of(), onChoose, onShortcut);
    }

    void show(String workspaceName, String workspaceDetail, Destination selected, String workspaceScope,
              List<Shortcut> recent, List<SessionGroup> groups, Consumer<Destination> onChoose,
              Consumer<Shortcut> onShortcut) {
        show(workspaceName, workspaceDetail, selected, workspaceScope, recent, groups, onChoose, onShortcut, null);
    }

    void show(String workspaceName, String workspaceDetail, Destination selected, String workspaceScope,
              List<Shortcut> recent, List<SessionGroup> groups, Consumer<Destination> onChoose,
              Consumer<Shortcut> onShortcut, Consumer<ShortcutMove> onMove) {
        show(workspaceName, workspaceDetail, selected, workspaceScope, recent, groups, onChoose, onShortcut,
                onMove, null, null);
    }

    void show(String workspaceName, String workspaceDetail, Destination selected, String workspaceScope,
              List<Shortcut> recent, List<SessionGroup> groups, Consumer<Destination> onChoose,
              Consumer<Shortcut> onShortcut, Consumer<ShortcutMove> onMove, Set<String> collapsedFamilies,
              Consumer<Shortcut> onToggleFamily) {
        if (isShowing() || activity.isFinishing() || activity.isDestroyed()) return;
        if (!groupWorkspace.equals(workspaceScope)) {
            groupWorkspace = workspaceScope;
            collapsed.clear();
            localCollapsedFamilies.clear();
        }
        View focused = activity.getCurrentFocus();
        InputMethodManager ime = activity.getSystemService(InputMethodManager.class);
        if (focused != null && ime != null) ime.hideSoftInputFromWindow(focused.getWindowToken(), 0);

        Dialog window = new Dialog(activity);
        dialog = window;
        DrawerRows drawer = new DrawerRows(window, collapsedFamilies == null ? localCollapsedFamilies
                : new HashSet<>(collapsedFamilies), new HashSet<>(), onToggleFamily, onMove, new HashMap<>());
        showingRows = drawer;
        window.requestWindowFeature(Window.FEATURE_NO_TITLE);
        window.setCancelable(true);
        window.setCanceledOnTouchOutside(true);
        window.setOnDismissListener(ignored -> {
            if (drag != null && drag.drawer().window() == window) drag = null;
            if (dialog == window) {
                dialog = null;
                showingRows = null;
            }
        });
        window.setOnKeyListener((ignored, key, event) -> {
            if (key != KeyEvent.KEYCODE_ESCAPE) return false;
            if (event.getAction() == KeyEvent.ACTION_UP) window.cancel();
            return true;
        });
        Consumer<Destination> route = action -> choose(window, () -> onChoose.accept(action));

        LinearLayout panel = ui.column();
        panel.setAccessibilityPaneTitle(ui.t("Workspace menu", "工作台菜单"));
        panel.setBackgroundColor(ui.fill(SURFACE));
        ui.pad(panel, 12, 8, 12, 0);
        LinearLayout header = ui.row();
        TextView title = ui.title(present(workspaceName) ? workspaceName : "Hermesh", 22);
        ui.pad(title, 10, 0, 0, 0);
        ui.limit(title, 2);
        ui.flex(header, title);
        ui.add(header, ui.icon("search", ui.t("Search", "搜索"), INK, SURFACE,
                () -> route.accept(Destination.SEARCH)), 48, 48);
        ui.add(header, ui.icon("close", ui.t("Close workspace menu", "关闭工作台菜单"), MUTED, SURFACE,
                window::cancel), 48, 48);
        ui.add(panel, header, MATCH, WRAP);
        if (present(workspaceDetail)) {
            TextView subtitle = ui.text(workspaceDetail, 13, MUTED, false);
            ui.limit(subtitle, 2);
            ui.pad(subtitle, 10, 0, 10, 4);
            ui.add(panel, subtitle, MATCH, WRAP);
        }
        ui.space(panel, 8);

        LinearLayout content = ui.column();
        ui.pad(content, 0, 0, 0, 12);
        ui.flex(panel, ui.scroll(content));
        List<SessionGroup> sections = visibleGroups(groups);
        List<Shortcut> shortcuts = sections.isEmpty() ? visibleShortcuts(recent) : List.of();
        boolean active = sections.isEmpty() ? shortcuts.stream().anyMatch(WorkspaceDrawer::familySelected)
                : sections.stream().anyMatch(section -> section.rows().stream().anyMatch(WorkspaceDrawer::familySelected));
        Consumer<Shortcut> openSession = shortcut -> choose(window, () -> onShortcut.accept(shortcut));
        action(content, "add", ui.t("New session", "新建会话"), Destination.NEW_SESSION, selected, route);
        action(content, "her", "Her", Destination.HER, selected, route);
        action(content, "overview", ui.t("Overview", "概览"), Destination.OVERVIEW, selected, route);
        ui.space(content, 6);
        action(content, "chat", ui.t("Sessions", "会话"), Destination.SESSIONS, active ? null : selected, route);
        if (sections.isEmpty()) {
            for (Shortcut shortcut : shortcuts) addFamily(content, drawer, shortcut, null, openSession);
        } else {
            for (SessionGroup section : sections) addGroup(content, drawer, section, openSession);
        }
        ui.space(content, 6);
        View divider = new View(activity);
        divider.setBackgroundColor(ui.color(FAINT));
        ui.add(content, divider, MATCH, 1);
        ui.space(content, 6);
        action(content, "computer", ui.t("Machines", "机器"), Destination.MACHINES, selected, route);
        action(content, "gear", ui.t("Settings", "设置"), Destination.SETTINGS, selected, route);

        window.setContentView(panel);
        Window frame = window.getWindow();
        frame.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        frame.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND | WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
        frame.setDimAmount(.34f);
        frame.setGravity(Gravity.LEFT | Gravity.TOP);
        frame.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING);
        int width = activity.getWindowManager().getCurrentWindowMetrics().getBounds().width();
        frame.setLayout(Math.min(ui.dp(322), Math.max(1, width * 86 / 100)), MATCH);
        window.show();
    }

    boolean isShowing() { return dialog != null && dialog.isShowing(); }

    void dismiss() {
        Dialog current = dialog;
        dialog = null;
        showingRows = null;
        drag = null;
        if (current != null) current.dismiss();
    }

    private void choose(Dialog source, Runnable callback) {
        if (dialog != source || !source.isShowing()) return;
        dismiss();
        callback.run();
    }

    private void action(LinearLayout container, String glyph, String label, Destination action,
                        Destination selected, Consumer<Destination> route) {
        row(container, glyph, label, null, action == selected, () -> route.accept(action));
    }

    private void addGroup(LinearLayout content, DrawerRows drawer, SessionGroup group, Consumer<Shortcut> openSession) {
        ShownGroup shown = new ShownGroup(group);
        drawer.groups().put(group.id(), shown);
        if (!present(group.title())) {
            LinearLayout rows = ui.column();
            ui.add(content, rows, MATCH, WRAP);
            shown.render = () -> {
                rows.removeAllViews();
                addGroupFamilies(rows, drawer, group.id(), shown.group.rows(), openSession);
            };
            shown.render.run();
            return;
        }
        LinearLayout heading = ui.row();
        heading.setGravity(Gravity.CENTER_VERTICAL);
        ui.pad(heading, 20, 0, 12, 0);
        heading.setMinimumHeight(ui.dp(48));
        heading.setBackground(ui.ripple(SURFACE, 10, 0, 0x183d5bff));
        heading.setAccessibilityHeading(true);
        heading.setFocusable(true);
        heading.setContentDescription(group.title());
        heading.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo node) {
                super.onInitializeAccessibilityNodeInfo(host, node);
                node.setClassName(Button.class.getName());
            }
        });
        TextView title = ui.text(group.title(), 13, MUTED, true);
        TextView arrow = ui.text("", 13, MUTED, true);
        title.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        arrow.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        ui.limit(title, 2);
        ui.flex(heading, title);
        ui.add(heading, arrow, 20, WRAP);
        ui.add(content, heading, MATCH, WRAP);

        LinearLayout rows = ui.column();
        ui.add(content, rows, MATCH, WRAP);
        int[] limit = {INITIAL_GROUP_ROWS};
        shown.render = () -> {
            rows.removeAllViews();
            boolean open = !collapsed.contains(group.id());
            heading.setStateDescription(open ? ui.t("Expanded", "已展开") : ui.t("Collapsed", "已折叠"));
            heading.setSelected(!open && shown.group.rows().stream().anyMatch(WorkspaceDrawer::familySelected));
            arrow.setText(open ? "▾" : "▸");
            if (open) renderGroupRows(rows, drawer, shown.group, limit, openSession);
        };
        heading.setOnClickListener(view -> {
            if (!current(drawer, view)) return;
            if (!collapsed.remove(group.id())) {
                collapsed.add(group.id());
                limit[0] = INITIAL_GROUP_ROWS;
            }
            shown.render.run();
        });
        shown.render.run();
    }

    boolean refreshAfterMove(ShortcutMove move) {
        DrawerRows drawer = showingRows;
        if (drawer == null || !isShowing() || collapsed.contains(move.groupId())) return false;
        ShownGroup shown = drawer.groups().get(move.groupId());
        if (shown == null || shown.render == null || move.source() == move.target()) return false;
        List<Shortcut> rows = new ArrayList<>(shown.group.rows());
        if (!rows.removeIf(row -> row == move.source())) return false;
        for (int i = 0; i < rows.size(); i++) {
            if (rows.get(i) != move.target()) continue;
            rows.add(move.after() ? i + 1 : i, move.source());
            shown.group = new SessionGroup(shown.group.id(), shown.group.title(), rows);
            drag = null;
            shown.render.run();
            return true;
        }
        return false;
    }

    private void renderGroupRows(LinearLayout rows, DrawerRows drawer, SessionGroup group, int[] limit,
                                 Consumer<Shortcut> openSession) {
        if (group.rows().isEmpty()) {
            TextView empty = ui.text(ui.t("None right now", "目前没有"), 13, MUTED, false);
            ui.pad(empty, 44, 4, 12, 10);
            ui.add(rows, empty, MATCH, WRAP);
            return;
        }
        boolean fold = group.foldsRows() && group.rows().size() > limit[0] + 1;
        int hidden = 0;
        if (fold) {
            for (int i = limit[0]; i < group.rows().size(); i++) {
                Shortcut shortcut = group.rows().get(i);
                if (!familySelected(shortcut) && !familyPriority(shortcut)) hidden++;
            }
        }
        List<Shortcut> visible = new ArrayList<>();
        for (int i = 0; i < group.rows().size(); i++) {
            Shortcut shortcut = group.rows().get(i);
            if (hidden > 1 && i >= limit[0] && !familySelected(shortcut) && !familyPriority(shortcut)) continue;
            visible.add(shortcut);
        }
        addGroupFamilies(rows, drawer, group.id(), visible, selected -> {
            if (!collapsed.contains(group.id())) openSession.accept(selected);
        });
        if (hidden > 1) {
            row(rows, null, ui.t("Show more", "显示更多"), ui.t(hidden + " more sessions", "还有 " + hidden + " 个会话"),
                    false, () -> {
                        if (dialog != drawer.window() || !drawer.window().isShowing() || collapsed.contains(group.id())) return;
                        limit[0] += MORE_GROUP_ROWS;
                        rows.removeAllViews();
                        renderGroupRows(rows, drawer, group, limit, openSession);
                    });
        }
    }

    private void addGroupFamilies(LinearLayout rows, DrawerRows drawer, String group, List<Shortcut> starters,
                                  Consumer<Shortcut> openSession) {
        boolean movable = drawer.onMove() != null && starters.size() > 1 && ("pinned".equals(group) || "active".equals(group));
        for (int i = 0; i < starters.size(); i++) {
            Shortcut shortcut = starters.get(i);
            Reorder reorder = !movable ? null
                    : new Reorder(drawer, group, shortcut, i == 0 ? null : starters.get(i - 1),
                    i == starters.size() - 1 ? null : starters.get(i + 1));
            addFamily(rows, drawer, shortcut, reorder, openSession);
        }
    }

    private void addFamily(LinearLayout container, DrawerRows drawer, Shortcut parent, Reorder reorder,
                           Consumer<Shortcut> openSession) {
        if (parent.children().isEmpty()) {
            LinearLayout body = makeRow(null, title(parent), parent.detail(), parent.selected(), 44,
                    () -> openSession.accept(parent), reorder);
            body.setTag("drawer-session:" + parent.machineId() + ":" + parent.sessionId());
            ui.add(container, body, MATCH, WRAP);
            if (reorder != null) dropOn(body, body, reorder);
            return;
        }
        String key = familyKey(parent.machineId(), parent.sessionId());
        String tag = parent.machineId() + ":" + parent.sessionId();
        LinearLayout family = ui.column();
        LinearLayout line = ui.row();
        TextView twist = ui.action("", MUTED, SURFACE, 0, null);
        ui.pad(twist, 0, 0, 0, 0);
        twist.setTag("drawer-family:" + tag);
        ui.add(line, twist, 44, 48);
        LinearLayout body = makeRow("her", title(parent), parent.detail(), parent.selected(), 0,
                () -> openSession.accept(parent), reorder);
        body.setTag("drawer-session:" + tag);
        ui.flex(line, body);
        ui.add(family, line, MATCH, WRAP);
        LinearLayout rows = ui.column();
        ui.add(family, rows, MATCH, WRAP);
        ui.add(container, family, MATCH, WRAP);
        if (reorder != null) dropOn(family, line, reorder);

        Runnable render = () -> {
            boolean open = !drawer.collapsedFamilies().contains(key);
            twist.setText(open ? "▾" : "▸");
            twist.setContentDescription((open ? ui.t("Collapse ", "折叠") : ui.t("Expand ", "展开")) + title(parent));
            twist.setStateDescription(open ? ui.t("Expanded", "已展开") : ui.t("Collapsed", "已折叠"));
            boolean selected = parent.selected() || !open && familySelected(parent);
            body.setSelected(selected);
            body.setBackground(ui.ripple(selected ? BLUE_LIGHT : SURFACE, 10, 0, 0x183d5bff));
            rows.removeAllViews();
            if (open) renderFamilyChildren(rows, drawer, parent, key, tag, openSession);
        };
        twist.setOnClickListener(view -> {
            if (!current(drawer, view)) return;
            if (!drawer.collapsedFamilies().remove(key)) {
                drawer.collapsedFamilies().add(key);
                drawer.expandedFamilies().remove(key);
            }
            render.run();
            if (drawer.onToggle() != null) drawer.onToggle().accept(parent);
        });
        render.run();
    }

    private void renderFamilyChildren(LinearLayout rows, DrawerRows drawer, Shortcut parent, String key, String tag,
                                      Consumer<Shortcut> openSession) {
        List<Shortcut> shown = familySlice(parent.children(), drawer.expandedFamilies().contains(key));
        for (Shortcut child : shown) {
            LinearLayout row = makeRow(null, title(child), child.detail(), child.selected(), 20,
                    () -> openSession.accept(child), null);
            row.setTag("drawer-child:" + child.machineId() + ":" + child.sessionId());
            addChildLine(rows, row);
        }
        int hidden = parent.children().size() - shown.size();
        if (hidden == 0) return;
        LinearLayout more = makeRow(null, ui.t("Show more (" + hidden + ")", "显示更多（" + hidden + "）"),
                null, false, 20, () -> {
            if (dialog != drawer.window() || !drawer.window().isShowing() || drawer.collapsedFamilies().contains(key)) return;
            drawer.expandedFamilies().add(key);
            rows.removeAllViews();
            renderFamilyChildren(rows, drawer, parent, key, tag, openSession);
        }, null);
        more.setTag("drawer-more-kids:" + tag);
        addChildLine(rows, more);
    }

    private void addChildLine(LinearLayout rows, LinearLayout child) {
        LinearLayout line = ui.row();
        ui.space(line, 24);
        View rail = new View(activity);
        rail.setBackgroundColor(ui.color(FAINT));
        ui.add(line, rail, 1, MATCH);
        ui.flex(line, child);
        ui.add(rows, line, MATCH, WRAP);
    }

    private static List<Shortcut> familySlice(List<Shortcut> children, boolean expanded) {
        if (expanded || children.size() <= INITIAL_FAMILY_ROWS) return children;
        Set<SessionKey> chosen = new HashSet<>();
        for (Shortcut child : children) {
            if (child.selected() || child.priority()) chosen.add(sessionKey(child));
        }
        for (Shortcut child : children) {
            if (chosen.size() >= INITIAL_FAMILY_ROWS) break;
            chosen.add(sessionKey(child));
        }
        return children.stream().filter(child -> chosen.contains(sessionKey(child))).collect(Collectors.toList());
    }

    private String title(Shortcut shortcut) {
        return present(shortcut.title()) ? shortcut.title() : ui.t("Untitled session", "未命名会话");
    }

    private void row(LinearLayout container, String glyph, String label, String detail, boolean selected, Runnable click) {
        ui.add(container, makeRow(glyph, label, detail, selected, glyph == null ? 44 : 10, click, null), MATCH, WRAP);
    }

    private LinearLayout makeRow(String glyph, String label, String detail, boolean selected, int inset, Runnable click,
                                 Reorder reorder) {
        LinearLayout row = ui.row();
        row.setMinimumHeight(ui.dp(48));
        ui.pad(row, inset, 6, 10, 6);
        int foreground = selected ? BLUE_INK : INK;
        int background = selected ? BLUE_LIGHT : SURFACE;
        row.setBackground(ui.ripple(background, 10, 0, 0x183d5bff));
        row.setSelected(selected);
        row.setFocusable(true);
        row.setOnClickListener(view -> {
            if (view.isAttachedToWindow() && view.isShown()) click.run();
        });
        if (glyph != null) {
            ui.add(row, ui.icon(glyph, null, foreground, background, null), 22, 22);
            ui.space(row, 12);
        }
        LinearLayout labels = ui.column();
        labels.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        TextView name = ui.text(label, glyph == null ? 14 : 16, foreground, glyph != null || selected);
        ui.limit(name, 2);
        ui.add(labels, name, MATCH, WRAP);
        if (present(detail)) {
            TextView secondary = ui.text(detail, 12, MUTED, false);
            ui.limit(secondary, 1);
            ui.space(labels, 3);
            ui.add(labels, secondary, MATCH, WRAP);
        }
        ui.flex(row, labels);
        row.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo node) {
                super.onInitializeAccessibilityNodeInfo(host, node);
                node.setClassName(Button.class.getName());
                node.setText(present(detail) ? label + ", " + detail : label);
                if (reorder != null) {
                    if (reorder.up() != null) node.addAction(new AccessibilityNodeInfo.AccessibilityAction(
                            MOVE_UP_ACTION, ui.t("Move up", "上移")));
                    if (reorder.down() != null) node.addAction(new AccessibilityNodeInfo.AccessibilityAction(
                            MOVE_DOWN_ACTION, ui.t("Move down", "下移")));
                }
            }

            @Override public boolean performAccessibilityAction(View host, int action, Bundle arguments) {
                if (reorder != null && (action == MOVE_UP_ACTION || action == MOVE_DOWN_ACTION)) {
                    Shortcut target = action == MOVE_UP_ACTION ? reorder.up() : reorder.down();
                    if (target == null || !current(reorder.drawer(), host)) return false;
                    reorder.drawer().onMove().accept(new ShortcutMove(reorder.group(), reorder.source(), target,
                            action == MOVE_DOWN_ACTION));
                    return true;
                }
                return super.performAccessibilityAction(host, action, arguments);
            }
        });
        if (reorder != null) dragFrom(row, reorder);
        return row;
    }

    private boolean current(DrawerRows drawer, View view) {
        return dialog == drawer.window() && drawer.window().isShowing() && view.isAttachedToWindow() && view.isShown();
    }

    private void dragFrom(LinearLayout row, Reorder reorder) {
        DrawerRows drawer = reorder.drawer();
        row.setOnLongClickListener(view -> {
            if (!current(drawer, view) || drag != null) return false;
            Dragged moving = new Dragged(drawer, reorder.group(), reorder.source(), view);
            drag = moving;
            boolean started = view.startDragAndDrop(ClipData.newPlainText("", ""), new View.DragShadowBuilder(view),
                    moving, 0);
            if (!started) drag = null;
            return started;
        });
    }

    private void dropOn(View area, View heading, Reorder reorder) {
        DrawerRows drawer = reorder.drawer();
        area.setOnDragListener((target, event) -> {
            int action = event.getAction();
            if (action == DragEvent.ACTION_DRAG_ENDED) {
                target.setForeground(null);
                if (event.getLocalState() == drag) drag = null;
                return true;
            }
            Dragged moving = drag;
            if (moving == null || event.getLocalState() != moving || moving.drawer() != drawer
                    || !moving.group().equals(reorder.group())
                    || !current(drawer, moving.origin()) || !current(drawer, target)) return false;
            if (action == DragEvent.ACTION_DRAG_STARTED) return true;
            if (moving.source() == reorder.source()) return false;
            switch (action) {
                case DragEvent.ACTION_DRAG_ENTERED -> target.setForeground(new ColorDrawable(0x223d5bff));
                case DragEvent.ACTION_DRAG_EXITED -> target.setForeground(null);
                case DragEvent.ACTION_DROP -> {
                    target.setForeground(null);
                    drawer.onMove().accept(new ShortcutMove(reorder.group(), moving.source(), reorder.source(),
                            event.getY() >= heading.getHeight() / 2f));
                }
                default -> { /* Only a verified drop changes the order. */ }
            }
            return true;
        });
    }

    private static List<Shortcut> visibleShortcuts(List<Shortcut> recent) {
        List<Shortcut> visible = new ArrayList<>(MAX_SHORTCUTS);
        if (recent != null) {
            Set<SessionKey> sessions = new HashSet<>();
            for (Shortcut entry : recent) {
                if (!valid(entry) || !sessions.add(sessionKey(entry))) continue;
                visible.add(validFamily(entry, sessions));
                if (visible.size() == MAX_SHORTCUTS) break;
            }
        }
        return visible;
    }

    private record SessionKey(String machine, String session) {}

    static String familyKey(String machine, String session) {
        return machine.length() + ":" + machine + session;
    }

    private static SessionKey sessionKey(Shortcut row) { return new SessionKey(row.machineId(), row.sessionId()); }

    private static boolean valid(Shortcut row) {
        return row != null && present(row.machineId()) && present(row.sessionId());
    }

    private static boolean familySelected(Shortcut row) {
        return row.selected() || row.children().stream().anyMatch(Shortcut::selected);
    }

    private static boolean familyPriority(Shortcut row) {
        return row.priority() || row.children().stream().anyMatch(Shortcut::priority);
    }

    private static Shortcut validFamily(Shortcut row, Set<SessionKey> sessions) {
        if (row.children().isEmpty()) return row;
        List<Shortcut> children = row.children().stream()
                .filter(child -> valid(child) && sessions.add(sessionKey(child))).collect(Collectors.toList());
        return new Shortcut(row.machineId(), row.sessionId(), row.title(), row.detail(), row.selected(), row.priority(), children);
    }

    private static List<SessionGroup> visibleGroups(List<SessionGroup> groups) {
        List<SessionGroup> visible = new ArrayList<>();
        Set<SessionKey> sessions = new HashSet<>();
        Set<String> groupIds = new HashSet<>();
        if (groups != null) for (SessionGroup group : groups) {
            if (group == null || !present(group.id()) || !groupIds.add(group.id()) || group.rows() == null) continue;
            List<Shortcut> rows = new ArrayList<>();
            for (Shortcut entry : group.rows()) {
                if (valid(entry) && sessions.add(sessionKey(entry))) rows.add(validFamily(entry, sessions));
            }
            if (!rows.isEmpty() || "active".equals(group.id())) {
                visible.add(new SessionGroup(group.id(), group.title(), rows));
            }
        }
        return sessions.isEmpty() ? List.of() : visible;
    }

    private static boolean present(String value) { return value != null && !value.trim().isEmpty(); }
}
