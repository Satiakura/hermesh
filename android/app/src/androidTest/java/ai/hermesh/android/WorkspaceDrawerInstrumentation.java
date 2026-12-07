package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static ai.hermesh.android.SessionModelInstrumentation.onMain;

final class WorkspaceDrawerInstrumentation {
    private static final String NAME = "Workspace drawer fixture", DETAIL = "Paired workspace @ local relay";

    static void verify(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        WorkspaceDrawer drawer = new WorkspaceDrawer(activity, ui);
        String pane = ui.t("Workspace menu", "工作台菜单");
        String sessions = ui.t("Sessions", "会话"), overview = ui.t("Overview", "概览");
        String search = ui.t("Search", "搜索"), close = ui.t("Close workspace menu", "关闭工作台菜单");
        var picked = new WorkspaceDrawer.Shortcut("remote-2", "session-1", "Review changes", "Codex · Laptop", true);
        var recent = List.of(picked,
                new WorkspaceDrawer.Shortcut("remote-1", "session-1", "Same ID on a second machine", "Codex · Desktop"),
                new WorkspaceDrawer.Shortcut("remote-3", "session-3", "Recent 3", ""),
                new WorkspaceDrawer.Shortcut("remote-4", "session-4", "Recent 4", ""),
                new WorkspaceDrawer.Shortcut("remote-5", "session-5", "Recent 5", ""),
                new WorkspaceDrawer.Shortcut("remote-6", "session-6", "Recent 6", ""),
                new WorkspaceDrawer.Shortcut("remote-7", "session-7", "Hidden seventh recent session", ""));
        List<Object> routes = new ArrayList<>();
        Runnable show = () -> drawer.show(NAME, DETAIL, WorkspaceDrawer.Destination.SESSIONS, recent, destination -> {
            require(!drawer.isShowing(), "Drawer closes before routing");
            routes.add(destination);
        }, shortcut -> {
            require(!drawer.isShowing(), "Drawer closes before opening a session");
            routes.add(shortcut);
        });
        try {
            test.runOnMainSync(show);
            View firstPanel = awaitFocus(test, pane, NAME);
            onMain(test, () -> {
                View panel = firstPanel;
                Rect display = activity.getWindowManager().getCurrentWindowMetrics().getBounds();
                int[] location = new int[2];
                panel.getLocationOnScreen(location);
                require(location[0] == display.left && panel.getWidth() < display.width()
                                && find(panel, NAME) != null && find(panel, DETAIL) != null,
                        "The workspace identity appears in a drawer anchored to the left edge");
                require(find(panel, "Hidden seventh recent session") == null
                                && !button(find(panel, sessions)).createAccessibilityNodeInfo().isSelected(),
                        "Shortcuts are bounded and the selected session takes precedence over Sessions");
                assertOrder(panel, ui.t("New session", "新建会话"), "Her", overview, sessions, picked.title(),
                        ui.t("Machines", "机器"), ui.t("Settings", "设置"));
                View shortcut = button(find(panel, picked.title()));
                require(shortcut.createAccessibilityNodeInfo().isSelected()
                                && shortcut.createAccessibilityNodeInfo().getText().toString().contains(picked.detail()),
                        "The selected shortcut exposes both selection and detail for accessibility");
                require(shortcut.performClick(), "Open the selected session");
                shortcut.performClick();
                require(routes.equals(List.of(picked)), "Keep the selected session and its exact machine; route only once");
            });
            awaitClosed(test, drawer, firstPanel, "Session shortcut");

            test.runOnMainSync(show);
            View searchPanel = awaitFocus(test, pane, NAME);
            onMain(test, () -> click(searchPanel, search));
            awaitClosed(test, drawer, searchPanel, "Search");
            test.runOnMainSync(show);
            View overviewPanel = awaitFocus(test, pane, NAME);
            onMain(test, () -> click(overviewPanel, overview));
            awaitClosed(test, drawer, overviewPanel, "Overview");
            test.runOnMainSync(show);
            View closePanel = awaitFocus(test, pane, NAME);
            onMain(test, () -> {
                click(closePanel, close);
                require(!drawer.isShowing()
                                && routes.equals(List.of(picked, WorkspaceDrawer.Destination.SEARCH, WorkspaceDrawer.Destination.OVERVIEW)),
                        "Search and Overview route separately; closing does not navigate");
            });
            awaitClosed(test, drawer, closePanel, "Close");

            List<Object> expectedRoutes = List.of(picked, WorkspaceDrawer.Destination.SEARCH,
                    WorkspaceDrawer.Destination.OVERVIEW);
            test.runOnMainSync(show);
            View backPanel = awaitFocus(test, pane, NAME);
            test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
            awaitClosed(test, drawer, backPanel, "Back");
            onMain(test, () -> require(routes.equals(expectedRoutes), "Back routed unexpectedly: " + routes));

            test.runOnMainSync(show);
            View outsidePanel = awaitFocus(test, pane, NAME);
            tapOutside(test, activity, outsidePanel);
            awaitClosed(test, drawer, outsidePanel, "Outside tap");
            onMain(test, () -> require(routes.equals(expectedRoutes), "Outside tap routed unexpectedly: " + routes));
            verifyGroups(test, ui, drawer, pane);
        } finally {
            test.runOnMainSync(drawer::dismiss);
        }
    }

    private static void verifyGroups(Instrumentation test, HermeshUi ui, WorkspaceDrawer drawer, String pane) {
        String pinned = ui.t("Pinned", "已置顶"), active = ui.t("In progress", "进行中");
        String project = "Fixture project", more = ui.t("Show more", "显示更多");
        String expanded = ui.t("Expanded", "已展开"), collapsed = ui.t("Collapsed", "已折叠");
        List<WorkspaceDrawer.Shortcut> pins = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            pins.add(new WorkspaceDrawer.Shortcut("remote-1", "pin-" + i, "Pinned fixture " + i, ""));
        }
        List<WorkspaceDrawer.Shortcut> projects = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            projects.add(new WorkspaceDrawer.Shortcut("remote-2", "project-" + i,
                    "Project fixture " + i, "", i == 8, i == 7));
        }
        projects.add(new WorkspaceDrawer.Shortcut("remote-1", "pin-0", "Duplicate pinned session", ""));
        List<WorkspaceDrawer.SessionGroup> groups = List.of(new WorkspaceDrawer.SessionGroup("pinned", pinned, pins),
                new WorkspaceDrawer.SessionGroup("active", active, List.of()),
                new WorkspaceDrawer.SessionGroup("project:fixture", project, projects));
        List<Object> routes = new ArrayList<>();
        String firstScope = "owner/device", otherScope = "other-owner/device";
        String firstName = NAME + " · " + firstScope, otherName = NAME + " · " + otherScope;
        java.util.function.Consumer<String> show = scope -> drawer.show(NAME + " · " + scope, DETAIL, WorkspaceDrawer.Destination.SESSIONS,
                scope, List.of(new WorkspaceDrawer.Shortcut("remote-1", "recent", "Fallback recent title", "")),
                groups, routes::add, routes::add);
        test.runOnMainSync(() -> show.accept(firstScope));
        View first = awaitFocus(test, pane, firstName);
        onMain(test, () -> {
            View panel = first;
            View pinnedHeading = button(find(panel, pinned));
            var pinnedNode = pinnedHeading.createAccessibilityNodeInfo();
            require(pinnedNode.isHeading() && expanded.contentEquals(pinnedNode.getStateDescription()),
                    "Group is an accessible, initially expanded heading");
            require(find(panel, "Pinned fixture 7") != null && find(panel, "Fallback recent title") == null
                            && find(panel, "Duplicate pinned session") == null,
                    "The grouped drawer shows every loaded pinned row without duplicating the fallback or other groups");
            require(find(panel, ui.t("None right now", "目前没有")) != null, "In progress remains visible when empty");
            View selected = button(find(panel, "Project fixture 8"));
            require(selected.createAccessibilityNodeInfo().isSelected()
                            && find(panel, "Project fixture 7") != null && find(panel, "Project fixture 5") == null,
                    "Busy and selected project rows remain visible past the initial fold");
            click(panel, more);
            require(find(panel, "Project fixture 5") != null && find(panel, more) == null,
                    "Show more opens the remaining loaded sessions");
            click(panel, project);
            require(collapsed.contentEquals(button(find(panel, project)).getStateDescription())
                            && find(panel, "Project fixture 8") == null && routes.isEmpty(),
                    "Collapsing removes session actions without navigating");
            click(panel, project);
            require(find(panel, "Project fixture 5") == null && find(panel, more) != null,
                    "Reopening resets the entity fold");
            click(panel, pinned);
            require(find(panel, "Pinned fixture 0") == null, "Pinned also collapses");
            drawer.dismiss();
        });
        awaitClosed(test, drawer, first, "Group close");
        test.runOnMainSync(() -> show.accept(firstScope));
        View same = awaitFocus(test, pane, firstName);
        onMain(test, () -> {
            require(find(same, "Pinned fixture 0") == null,
                    "The same workspace remembers its collapsed groups");
            drawer.dismiss();
        });
        awaitClosed(test, drawer, same, "Workspace close");
        test.runOnMainSync(() -> show.accept(otherScope));
        View other = awaitFocus(test, pane, otherName);
        onMain(test, () -> {
            require(find(other, "Pinned fixture 0") != null, "Another workspace does not inherit collapsed groups");
            WorkspaceDrawer.Shortcut expected = projects.get(8);
            click(other, expected.title());
            require(routes.equals(List.of(expected)),
                    "A grouped row opens only the exact selected machine and session: expected " + expected
                            + ", got " + routes + " (drawer showing=" + drawer.isShowing() + ")");
            require(!drawer.isShowing(), "The grouped row closes the drawer before routing");
        });
        awaitClosed(test, drawer, other, "Grouped session shortcut");
    }

    private static void assertOrder(View panel, String... titles) {
        int last = -1;
        for (String title : titles) {
            int[] location = new int[2];
            button(find(panel, title)).getLocationOnScreen(location);
            require(location[1] > last, "iPhone sidebar order: " + title);
            last = location[1];
        }
    }

    private static void tapOutside(Instrumentation test, Activity activity, View panel) {
        int[] tap = new int[2];
        onMain(test, () -> {
            require(panel.isAttachedToWindow() && panel.hasWindowFocus(), "Expected the newly shown drawer before tapping");
            View decor = panel.getRootView();
            int[] location = new int[2];
            decor.getLocationOnScreen(location);
            int right = location[0] + decor.getWidth();
            Rect bounds = activity.getWindowManager().getCurrentWindowMetrics().getBounds();
            require(right + 1 < bounds.right && decor.getHeight() > 0, "No tappable area to the right of the drawer window");
            tap[0] = right + (bounds.right - right) / 2;
            tap[1] = Math.max(bounds.top, Math.min(bounds.bottom - 1, location[1] + decor.getHeight() / 2));
        });
        long time = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(time, time, MotionEvent.ACTION_DOWN, tap[0], tap[1], 0);
        try {
            test.sendPointerSync(down);
        } finally {
            down.recycle();
        }
        MotionEvent up = MotionEvent.obtain(time, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, tap[0], tap[1], 0);
        try {
            test.sendPointerSync(up);
        } finally {
            up.recycle();
        }
    }

    private static View awaitFocus(Instrumentation test, String pane, String workspace) {
        View[] focused = new View[1];
        long deadline = SystemClock.uptimeMillis() + 3000;
        do {
            test.runOnMainSync(() -> {
                View panel = panel(pane, workspace);
                if (panel != null && panel.getWidth() > 0 && panel.getHeight() > 0) {
                    focused[0] = panel;
                }
            });
            if (focused[0] != null) return focused[0];
            SystemClock.sleep(30);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("The drawer did not get window focus for " + workspace);
    }

    private static void awaitClosed(Instrumentation test, WorkspaceDrawer drawer, View panel, String input) {
        AtomicBoolean gone = new AtomicBoolean();
        long deadline = SystemClock.uptimeMillis() + 3000;
        do {
            test.runOnMainSync(() -> gone.set(!drawer.isShowing() && !panel.isAttachedToWindow()));
            if (gone.get()) {
                test.waitForIdleSync();
                return;
            }
            SystemClock.sleep(30);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError(input + " did not dismiss the drawer");
    }

    private static View panel(String title, String workspace) {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int i = windows.size() - 1; i >= 0; i--) {
            View root = windows.get(i);
            if (!root.isAttachedToWindow() || !root.isShown() || !root.hasWindowFocus()) continue;
            View result = find(root, title);
            if (result != null && title.equals(result.getAccessibilityPaneTitle()) && find(result, workspace) != null) return result;
        }
        return null;
    }

    private static View find(View view, String value) {
        if (value.equals(view.getAccessibilityPaneTitle()) || value.equals(view.getContentDescription())
                || (view instanceof TextView text && value.contentEquals(text.getText()))) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = find(group.getChildAt(i), value);
                if (child != null) return child;
            }
        }
        return null;
    }

    private static void click(View panel, String title) {
        require(button(find(panel, title)).performClick(), "Click: " + title);
    }

    private static View button(View view) {
        while (view != null && !view.isClickable()) view = view.getParent() instanceof View parent ? parent : null;
        require(view != null, "Clickable drawer action");
        return view;
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
