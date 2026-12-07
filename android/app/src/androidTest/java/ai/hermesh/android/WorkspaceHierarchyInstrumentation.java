package ai.hermesh.android;

import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inspector.WindowInspector;
import android.widget.AdapterView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Exercises the real Drawer with a synchronized Her conversation and work summaries. */
final class WorkspaceHierarchyInstrumentation {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String OTHER_OWNER = "o_eeeeeeeeeeeeeeeeeeeeeeee";
    private static final String MAC = "m_bbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String PC = "m_cccccccccccccccccccccccc";
    private static final String FIRST = "Her hierarchy fixture A";
    private static final String SECOND = "Her hierarchy fixture B";
    private static final String CROSS_MACHINE_TITLE = "Hierarchy child 5";
    private static final String PANEL = "Hierarchy workspace fixture";
    private static final String PARENT_A = id('a'), PARENT_B = id('b'), CROSS_ID = id('5');

    static void verify(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        String scope = OWNER + "/fixture-device";
        String prefsName = "fixture-hierarchy-" + UUID.randomUUID();
        SharedPreferences prefs = activity.getSharedPreferences(prefsName, Context.MODE_PRIVATE);
        SharedPreferences orderPrefs = activity.getSharedPreferences(prefsName + "-order", Context.MODE_PRIVATE);
        SessionLibrary[] library = {null};
        WorkspaceDrawer drawer = new WorkspaceDrawer(activity, ui);
        List<JSONObject> rows = fixture();
        List<JSONObject> machines = List.of(fields("machineId", MAC, "machineName", "Fixture Mac"),
                fields("machineId", PC, "machineName", "Fixture PC"));
        List<WorkspaceDrawer.Shortcut> routed = new ArrayList<>();
        List<WorkspaceDrawer.ShortcutMove> moves = new ArrayList<>();
        Dialog[] options = {null};
        Runnable show = () -> show(drawer, library[0], scope, rows, machines, routed, moves);
        try {
            onMain(test, () -> {
                library[0] = new SessionLibrary(activity, ui, prefs, new SessionManualOrder(orderPrefs));
                library[0].setWorkspace(OWNER);
                show.run();
            });
            View pane = awaitPanel(test);
            onMain(test, () -> {
                View family = family(pane, MAC, PARENT_A);
                require(family != null && ui.t("Expanded", "已展开").contentEquals(family.getStateDescription()),
                        "A Her family starts expanded and is accessible as such");
                require(child(pane, MAC, id('0')) != null && child(pane, MAC, id('2')) != null
                                && child(pane, MAC, id('3')) == null && child(pane, PC, CROSS_ID) == null
                                && child(pane, MAC, id('6')) != null && child(pane, MAC, id('7')) != null,
                        "The first five work rows retain the active and selected siblings without showing old children");
                require(child(pane, MAC, id('7')).isSelected(), "The exact selected child is highlighted");
                require(more(pane) != null, "The folded family offers its remaining work");
                click(more(pane), "Expand the rest of the Her family");
                require(more(pane) == null && child(pane, PC, CROSS_ID) != null,
                        "Show more reveals the cross-machine child");
                click(family(pane, MAC, PARENT_A), "Collapse this Her family");
                require(child(pane, MAC, id('0')) == null && text(pane, FIRST) != null && routed.isEmpty()
                                && library[0].familyCollapsed(rows.get(0)),
                        "Collapsing hides children, does not open the parent, and persists the family key");
                drawer.dismiss();
            });

            onMain(test, () -> {
                library[0] = new SessionLibrary(activity, ui, prefs, new SessionManualOrder(orderPrefs));
                library[0].setWorkspace(OWNER);
                show.run();
            });
            View reopened = awaitPanel(test);
            onMain(test, () -> {
                require(child(reopened, MAC, id('0')) == null && library[0].familyCollapsed(rows.get(0)),
                        "Reopening with a fresh library restores this workspace’s collapsed family");
                click(family(reopened, MAC, PARENT_A), "Reopen this Her family");
                require(more(reopened) != null && child(reopened, PC, CROSS_ID) == null,
                        "Reopening resets the older-child fold");
                View parent = button(text(reopened, FIRST));
                View work = child(reopened, MAC, id('0'));
                require(hasAction(parent, WorkspaceDrawer.MOVE_DOWN_ACTION)
                                && !hasAction(work, WorkspaceDrawer.MOVE_DOWN_ACTION),
                        "Accessibility can move a top-level family but cannot drag an individual child");
                click(more(reopened), "Reveal older children before moving the complete family");
                require(parent.performAccessibilityAction(WorkspaceDrawer.MOVE_DOWN_ACTION, null),
                        "Move the first active family after its neighbor");
                require(moves.size() == 1 && moves.get(0).groupId().equals("active")
                                && moves.get(0).source().sessionId().equals(PARENT_A)
                                && moves.get(0).target().sessionId().equals(PARENT_B) && moves.get(0).after(),
                        "The UI submits one move between the exact top-level Her conversations");
                require(order(reopened, SECOND, FIRST) && child(reopened, PC, CROSS_ID) != null && more(reopened) == null,
                        "Moving a family updates the mounted rows without losing its expanded child slice");
                drawer.dismiss();
            });

            onMain(test, () -> {
                library[0] = new SessionLibrary(activity, ui, prefs, new SessionManualOrder(orderPrefs));
                library[0].setWorkspace(OWNER);
                show.run();
            });
            View ordered = awaitPanel(test);
            onMain(test, () -> {
                require(order(ordered, SECOND, FIRST) && child(ordered, MAC, id('0')) != null,
                        "Manual order survives rebuilding the library and moves the complete family");
                click(more(ordered), "Reveal the older cross-machine coding task");
                View remote = child(ordered, PC, CROSS_ID);
                require(countText(ordered, CROSS_MACHINE_TITLE) == 2 && remote != null,
                        "An independent same-name task and a cross-machine child remain distinct");
                click(remote, "Open only the selected cross-machine task");
                remote.performClick();
                require(routed.size() == 1 && CROSS_ID.equals(routed.get(0).sessionId()) && PC.equals(routed.get(0).machineId())
                                && !drawer.isShowing(),
                        "Tapping a child routes by machine and session once, never by session ID alone");
            });

            onMain(test, show);
            View again = awaitPanel(test);
            onMain(test, () -> {
                click(family(again, MAC, PARENT_A), "Collapse the original workspace’s family before switching");
                require(library[0].familyCollapsed(rows.get(0)), "The first workspace now has a persisted collapsed family");
                drawer.dismiss();
                library[0].setWorkspace(OTHER_OWNER);
                show(drawer, library[0], OTHER_OWNER + "/fixture-device", rows, machines, routed, moves);
            });
            View other = awaitPanel(test);
            onMain(test, () -> {
                require(order(other, FIRST, SECOND) && child(other, MAC, id('0')) != null,
                        "Another workspace does not inherit the fixture owner’s manual ordering or collapse flags");
                drawer.dismiss();
                library[0].setWorkspace(OWNER);
                options[0] = new Dialog(activity);
                LinearLayout controls = ui.column();
                library[0].addSearchControls(controls, "", ignored -> {}, () -> {});
                options[0].setContentView(controls);
                options[0].show();
                click(button(text(controls, ui.t("View options", "显示选项"))), "Open real session view options");
            });
            String separate = ui.t("Show delegated sessions separately", "平铺委派任务");
            View viewOptions = await(test, () -> window(root -> text(root, separate) != null), "the view option to flatten Her work");
            onMain(test, () -> {
                chooseOption(text(viewOptions, separate));
                options[0].dismiss();
                library[0] = new SessionLibrary(activity, ui, prefs, new SessionManualOrder(orderPrefs));
                library[0].setWorkspace(OWNER);
                show.run();
            });
            View flat = awaitPanel(test);
            onMain(test, () -> require(family(flat, MAC, PARENT_A) == null && child(flat, PC, CROSS_ID) == null
                            && text(flat, "Hierarchy child 0") != null && countText(flat, CROSS_MACHINE_TITLE) == 2,
                    "The stored flat view lists delegated sessions once at top level, without disclosure or child indentation"));
        } finally {
            onMain(test, () -> {
                if (options[0] != null) options[0].dismiss();
                drawer.dismiss();
            });
            activity.deleteSharedPreferences(prefsName);
            activity.deleteSharedPreferences(prefsName + "-order");
        }
    }

    private static void show(WorkspaceDrawer drawer, SessionLibrary library, String scope, List<JSONObject> rows,
                             List<JSONObject> machines, List<WorkspaceDrawer.Shortcut> routed,
                             List<WorkspaceDrawer.ShortcutMove> moves) {
        List<WorkspaceDrawer.SessionGroup> groups = new ArrayList<>();
        Set<String> collapsed = new HashSet<>();
        for (SessionLibrary.Group group : library.drawerGroups(rows, machines)) {
            List<WorkspaceDrawer.Shortcut> shortcuts = new ArrayList<>();
            for (JSONObject row : group.rows()) {
                shortcuts.add(shortcut(row, group.children(row).stream().map(child -> shortcut(child, List.of()))
                        .collect(java.util.stream.Collectors.toList())));
                if (library.familyCollapsed(row)) {
                    collapsed.add(WorkspaceDrawer.familyKey(row.optString("machineId"), row.optString("sessionId")));
                }
            }
            groups.add(new WorkspaceDrawer.SessionGroup(group.id(), group.title(), shortcuts));
        }
        drawer.show(PANEL, "", WorkspaceDrawer.Destination.SESSIONS, scope, List.of(), groups,
                ignored -> { throw new AssertionError("Unexpected workspace navigation"); }, routed::add,
                move -> {
                    require(library.move(rows, machines, move), "SessionLibrary accepts the exact mounted family move");
                    moves.add(move);
                    require(drawer.refreshAfterMove(move), "WorkspaceDrawer renders an accepted move in place");
                }, collapsed, parent -> library.toggleFamily(parent.machineId(), parent.sessionId()));
    }

    private static WorkspaceDrawer.Shortcut shortcut(JSONObject item, List<WorkspaceDrawer.Shortcut> children) {
        String id = item.optString("sessionId");
        return new WorkspaceDrawer.Shortcut(item.optString("machineId"), id, item.optString("title"), "",
                id.equals(id('7')), SessionLibrary.drawerPriority(item), children);
    }

    private static List<JSONObject> fixture() {
        List<JSONObject> rows = new ArrayList<>(List.of(
                session(MAC, PARENT_A, FIRST, "her", "IDLE", 29, ""),
                session(MAC, PARENT_B, SECOND, "her", "RUNNING", 10, ""),
                session(MAC, id('c'), CROSS_MACHINE_TITLE, "codex", "IDLE", 9, "")));
        for (int i = 0; i < 8; i++) {
            rows.add(session(i == 5 ? PC : MAC, id((char) ('0' + i)), "Hierarchy child " + i, "codex",
                    i == 6 ? "RUNNING" : "IDLE", 28 - i, PARENT_A));
        }
        return rows;
    }

    private static JSONObject session(String machine, String id, String title, String agent, String status, int minute,
                                      String parent) {
        String when = String.format(Locale.ROOT, "2026-12-07T07:%02d:00Z", minute);
        return fields("sessionId", id, "machineId", machine, "projectId", "scratch", "agent", agent, "title", title,
                "status", "SESSION_STATUS_" + status, "createdAt", when, "updatedAt", when,
                "lineage", parent.isEmpty() ? new JSONObject() : fields("relationship", "her", "parentSessionId", parent));
    }

    private static String id(char last) { return "s_01arz3ndektsv4rrffq69g5fa" + last; }

    private static View family(View pane, String machine, String session) {
        return tag(pane, "drawer-family:" + machine + ":" + session);
    }

    private static View child(View pane, String machine, String session) {
        return tag(pane, "drawer-child:" + machine + ":" + session);
    }

    private static View more(View pane) { return tag(pane, "drawer-more-kids:" + MAC + ":" + PARENT_A); }

    private static boolean hasAction(View view, int id) {
        if (view == null) return false;
        return view.createAccessibilityNodeInfo().getActionList().stream()
                .mapToInt(AccessibilityNodeInfo.AccessibilityAction::getId).anyMatch(action -> action == id);
    }

    private static boolean order(View pane, String earlier, String later) {
        int first = index(pane, earlier, new int[1]), second = index(pane, later, new int[1]);
        return first >= 0 && first < second;
    }

    private static int index(View view, String label, int[] next) {
        if (view instanceof TextView words && label.contentEquals(words.getText())) return next[0];
        next[0]++;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            int match = index(group.getChildAt(i), label, next);
            if (match >= 0) return match;
        }
        return -1;
    }

    private static View awaitPanel(Instrumentation test) {
        return await(test, () -> window(root -> text(root, PANEL) != null), "the mounted hierarchy drawer");
    }

    private static View window(Predicate<View> content) {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int i = windows.size() - 1; i >= 0; i--) {
            View root = windows.get(i);
            if (root.isAttachedToWindow() && root.hasWindowFocus() && root.getWidth() > 0 && content.test(root)) return root;
        }
        return null;
    }

    private static View await(Instrumentation test, Supplier<View> read, String phase) {
        View[] result = new View[1];
        long deadline = SystemClock.uptimeMillis() + 4_000;
        do {
            onMain(test, () -> result[0] = read.get());
            if (result[0] != null) return result[0];
            SystemClock.sleep(30);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Hierarchy fixture timed out awaiting " + phase);
    }

    private static View tag(View root, String tag) { return find(root, view -> tag.equals(view.getTag())); }

    private static View text(View root, String text) {
        return find(root, view -> view instanceof TextView words && text.contentEquals(words.getText()));
    }

    private static int countText(View view, String label) {
        if (view == null || !view.isShown()) return 0;
        int count = view instanceof TextView words && label.contentEquals(words.getText()) ? 1 : 0;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            count += countText(group.getChildAt(i), label);
        }
        return count;
    }

    private static void chooseOption(View item) {
        for (View current = item; current != null; current = current.getParent() instanceof View parent ? parent : null) {
            if (current instanceof ListView list) {
                int position = list.getPositionForView(item);
                require(position != AdapterView.INVALID_POSITION
                                && list.performItemClick(item, position, list.getItemIdAtPosition(position)),
                        "Select the real flat view option");
                return;
            }
        }
        throw new AssertionError("Workspace hierarchy: missing view options list");
    }

    private static View find(View view, Predicate<View> match) {
        if (view == null || !view.isShown()) return null;
        if (match.test(view)) return view;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View found = find(group.getChildAt(i), match);
            if (found != null) return found;
        }
        return null;
    }

    private static View button(View view) {
        while (view != null && !view.isClickable()) view = view.getParent() instanceof View parent ? parent : null;
        return view;
    }

    private static void click(View view, String phase) {
        require(view != null && view.isEnabled() && view.performClick(), phase);
    }

    private static void require(boolean valid, String phase) {
        if (!valid) throw new AssertionError("Workspace hierarchy: " + phase);
    }
}
