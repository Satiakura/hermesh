package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

final class SessionPullRefreshInstrumentation {
    private SessionPullRefreshInstrumentation() {}

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        AlertDialog[] dialog = {null};
        SessionPullRefresh[] panel = {null};
        int[] requests = {0};
        try {
            onMain(test, () -> {
                LinearLayout body = ui.column();
                ui.add(body, ui.text("Fixture session rows", 18, INK, true), MATCH, 900);
                panel[0] = new SessionPullRefresh(activity, ui, body, () -> requests[0]++);
                LinearLayout root = ui.column();
                ui.add(root, panel[0], MATCH, 316);
                ui.add(root, ui.action("Refresh fixture", false, panel[0]::refresh), MATCH, WRAP);
                dialog[0] = new AlertDialog.Builder(activity).setTitle("Pull refresh fixture")
                        .setView(root).create();
                dialog[0].show();
            });
            test.waitForIdleSync();
            onMain(test, () -> {
                SessionPullRefresh pull = panel[0];
                int x = pull.getWidth() / 3, y = ui.dp(30), distance = ui.dp(94);
                String busy = ui.t("Refreshing Git status", "正在刷新 Git 状态");
                require(pull.isShown() && pull.getWidth() > 0 && pull.scroll().canScrollVertically(1),
                        "Session pull fixture did not lay out.");
                gesture(pull, x, y, 0, ui.dp(28), MotionEvent.ACTION_UP);
                gesture(pull, x, y, ui.dp(105), ui.dp(8), MotionEvent.ACTION_UP);
                gesture(pull, x, y, 0, distance, MotionEvent.ACTION_CANCEL);
                require(requests[0] == 0 && !visible(pull, busy), "An incomplete, horizontal, or canceled pull refreshed.");

                int offset = ui.dp(215);
                pull.scroll().scrollTo(0, offset);
                require(pull.scroll().canScrollVertically(-1), "Fixture did not scroll away from the top.");
                long scrollDown = SystemClock.uptimeMillis();
                event(pull, scrollDown, MotionEvent.ACTION_DOWN, x, y);
                event(pull, scrollDown, MotionEvent.ACTION_MOVE, x, y + distance / 2);
                event(pull, scrollDown, MotionEvent.ACTION_MOVE, x, y + distance);
                event(pull, scrollDown, MotionEvent.ACTION_CANCEL, x, y + distance);
                require(requests[0] == 0 && pull.scroll().getScrollY() < offset,
                        "Refreshing intercepted ordinary list scrolling away from the top.");

                pull.scroll().scrollTo(0, 0);
                long down = SystemClock.uptimeMillis();
                event(pull, down, MotionEvent.ACTION_DOWN, x, y);
                event(pull, down, MotionEvent.ACTION_MOVE, x, y + distance);
                require(visible(pull, ui.t("Release to refresh", "松开刷新")) && requests[0] == 0,
                        "A deliberate pull did not arm, or ran without release.");
                event(pull, down, MotionEvent.ACTION_UP, x, y + distance);
                require(requests[0] == 1 && visible(pull, busy), "Releasing the pull did not start one refresh.");
                gesture(pull, x, y, 0, distance, MotionEvent.ACTION_UP);
                require(requests[0] == 1, "A second gesture duplicated the in-flight refresh.");
                pull.finish();
                require(!visible(pull, busy), "Finishing the refresh left a progress indicator.");
                TextView button = find(dialog[0].getWindow().getDecorView(), "Refresh fixture");
                require(button != null && button.performClick() && requests[0] == 2 && visible(pull, busy),
                        "The accessible button did not use the same refresh path.");
                pull.finish();
            });
        } finally {
            onMain(test, () -> { if (dialog[0] != null) dialog[0].dismiss(); });
        }
    }

    private static void gesture(View view, int x, int y, int dx, int dy, int finish) {
        long down = SystemClock.uptimeMillis();
        event(view, down, MotionEvent.ACTION_DOWN, x, y);
        event(view, down, MotionEvent.ACTION_MOVE, x + dx, y + dy);
        event(view, down, finish, x + dx, y + dy);
    }

    private static void event(View view, long down, int action, int x, int y) {
        long time = down + (action == MotionEvent.ACTION_DOWN ? 0 : action == MotionEvent.ACTION_MOVE ? 25 : 50);
        MotionEvent event = MotionEvent.obtain(down, time, action, x, y, 0);
        try { view.dispatchTouchEvent(event); } finally { event.recycle(); }
    }

    private static boolean visible(View view, String description) {
        if (view.getVisibility() != View.VISIBLE) return false;
        if (description.contentEquals(view.getContentDescription() == null ? "" : view.getContentDescription())
                || view instanceof TextView text && description.contentEquals(text.getText())) return true;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                if (visible(group.getChildAt(i), description)) return true;
            }
        }
        return false;
    }

    private static TextView find(View view, String label) {
        if (view instanceof TextView text && label.contentEquals(text.getText())) return text;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                TextView result = find(group.getChildAt(i), label);
                if (result != null) return result;
            }
        }
        return null;
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
