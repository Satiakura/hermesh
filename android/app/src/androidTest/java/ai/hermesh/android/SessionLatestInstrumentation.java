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

import java.util.function.BooleanSupplier;

final class SessionLatestInstrumentation {
    private SessionLatestInstrumentation() {}

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        AlertDialog[] dialog = {null};
        SessionLatest[] pane = {null};
        LinearLayout[] messages = {null};
        TextView[] newest = {null};
        TextView[] question = {null};
        LinearLayout[] plan = {null};
        View[] approve = {null};
        int[] oldOffset = {0};
        String label = ui.t("Back to latest messages", "返回最新消息");
        String questionLabel = ui.t("Back to Question", "返回提问");
        String planLabel = ui.t("Back to Plan Review", "返回计划审阅");
        try {
            onMain(test, () -> {
                messages[0] = ui.column();
                for (int i = 0; i < 28; i++) ui.add(messages[0], ui.text("Fixture message " + i, 14, INK, false), MATCH, 56);
                pane[0] = new SessionLatest(activity, ui, messages[0]);
                LinearLayout body = ui.column();
                ui.add(body, pane[0], MATCH, 320);
                dialog[0] = new AlertDialog.Builder(activity).setTitle("Latest transcript fixture").setView(body).show();
                pane[0].restoreAfterChange(0, true, null, 0);
            });
            await(test, () -> pane[0].scroll().getScrollY() > 0 && pane[0].nearEnd(),
                    "The coding transcript did not open at the newest message.");
            onMain(test, () -> {
                SessionLatest view = pane[0];
                View button = find(view, label);
                require(button != null && button.getVisibility() == View.GONE, "Return control is visible at the end.");
                for (int i = 0; i < 2; i++) {
                    int x = view.getWidth() / 3, start = view.getHeight() / 10, end = view.getHeight() * 8 / 10;
                    long down = SystemClock.uptimeMillis();
                    event(view, down, 0, MotionEvent.ACTION_DOWN, x, start);
                    event(view, down, 20, MotionEvent.ACTION_MOVE, x, (start + end) / 2);
                    event(view, down, 40, MotionEvent.ACTION_MOVE, x, end);
                    event(view, down, 45, MotionEvent.ACTION_CANCEL, x, end);
                }
                require(button.isShown() && !view.nearEnd(), "Scrolling through history did not show the return control.");
                oldOffset[0] = view.scroll().getScrollY();
                ui.add(messages[0], ui.text("Incoming while reading", 14, INK, false), MATCH, 100);
                view.restoreAfterChange(oldOffset[0], view.nearEnd(), null, 0);
            });
            await(test, () -> !messages[0].isLayoutRequested(), "The incoming message did not lay out.");
            onMain(test, () -> {
                SessionLatest view = pane[0];
                View button = find(view, label);
                require(oldOffset[0] == view.scroll().getScrollY() && button.isShown(),
                        "Incoming content moved the reader or hid the return control.");
                int x = button.getLeft() + button.getWidth() / 2, y = button.getTop() + button.getHeight() / 2;
                long down = SystemClock.uptimeMillis();
                event(view, down, 0, MotionEvent.ACTION_DOWN, x, y);
                event(view, down, 25, MotionEvent.ACTION_UP, x, y);
            });
            await(test, () -> pane[0].nearEnd() && !find(pane[0], label).isShown(),
                    "A real button tap did not return to the latest message.");
            onMain(test, () -> {
                SessionLatest view = pane[0];
                newest[0] = ui.text("Newest streamed message", 14, INK, false);
                ui.add(messages[0], newest[0], MATCH, 220);
                view.restoreAfterChange(view.scroll().getScrollY(), view.nearEnd(), null, 0);
            });
            await(test, () -> newest[0].getHeight() > 0 && pane[0].nearEnd()
                            && newest[0].getGlobalVisibleRect(new android.graphics.Rect()),
                    "After returning, the transcript did not keep following newer messages.");
            onMain(test, () -> {
                pane[0].scroll().scrollTo(0, 0);
                question[0] = ui.text("Pending coding question", 14, INK, false);
                ui.add(messages[0], question[0], MATCH, 520);
                pane[0].question(question[0], false);
            });
            await(test, () -> find(pane[0], questionLabel).isShown(), "Reading history hid the return to question control.");
            onMain(test, () -> {
                require(pane[0].scroll().getScrollY() == 0, "A new question unexpectedly interrupted reading history.");
                require(find(pane[0], questionLabel).performClick(), "The return to question control did not respond.");
                require(pane[0].scroll().getScrollY() == pane[0].topOf(question[0]),
                        "Return to question skipped the start of the form.");
                messages[0].removeView(question[0]);
                pane[0].question(null, false);
                require(find(pane[0], label) != null, "A resolved question did not restore the normal return control.");
                plan[0] = ui.column();
                ui.add(plan[0], ui.text("A tall plan ready for review", 14, INK, false), MATCH, 650);
                approve[0] = ui.action("Approve fixture plan", true, () -> {});
                ui.add(plan[0], approve[0], MATCH, 48);
                ui.add(messages[0], plan[0], MATCH, WRAP);
                pane[0].plan(plan[0], false);
            });
            await(test, () -> approve[0].getHeight() > 0 && find(pane[0], planLabel).isShown(),
                    "The plan return control did not appear.");
            onMain(test, () -> {
                // The plan heading can already be on screen while its controls remain below the viewport.
                pane[0].scroll().scrollTo(0, pane[0].topOf(plan[0]));
                View back = find(pane[0], planLabel);
                require(back.isShown() && !approve[0].getGlobalVisibleRect(new android.graphics.Rect()),
                        "Seeing the top of a long plan must not hide its return control.");
                require(back.performClick(), "The plan return control did not respond.");
            });
            await(test, () -> approve[0].getGlobalVisibleRect(new android.graphics.Rect()) && !find(pane[0], planLabel).isShown(),
                    "Return to plan did not reach the end of the plan and its controls.");
            onMain(test, () -> {
                messages[0].removeView(plan[0]);
                pane[0].question(null, false);
                require(find(pane[0], label) != null, "A settled plan did not restore the normal return control.");
            });
        } finally {
            onMain(test, () -> { if (dialog[0] != null) dialog[0].dismiss(); });
        }
    }

    private static void await(Instrumentation test, BooleanSupplier condition, String message) {
        long deadline = SystemClock.uptimeMillis() + 3000;
        boolean[] done = {false};
        do {
            onMain(test, () -> done[0] = condition.getAsBoolean());
            if (done[0]) return;
            SystemClock.sleep(20);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError(message);
    }

    private static void event(View target, long down, int delay, int action, int x, int y) {
        MotionEvent event = MotionEvent.obtain(down, down + delay, action, x, y, 0);
        try { target.dispatchTouchEvent(event); } finally { event.recycle(); }
    }

    private static View find(View root, String label) {
        if (root.getContentDescription() != null && label.contentEquals(root.getContentDescription())) return root;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = find(group.getChildAt(i), label);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
