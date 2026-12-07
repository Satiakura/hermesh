package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.widget.LinearLayout;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import org.json.JSONArray;
import org.json.JSONObject;

final class SessionHistoryPagingInstrumentation {
    private SessionHistoryPagingInstrumentation() {}

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        AlertDialog[] sheet = {null};
        SessionLatest[] pane = {null};
        LinearLayout[] messages = {null};
        View[] anchor = {null};
        int[] relativeY = {0};
        List<Long> reads = new ArrayList<>();
        try {
            onMain(test, () -> {
                messages[0] = ui.column();
                for (int i = 0; i < 34; i++) ui.add(messages[0], ui.text("Fixture " + i, 14, INK, false), MATCH, 60);
                anchor[0] = messages[0].getChildAt(5);
                pane[0] = new SessionLatest(activity, ui, messages[0], reads::add);
                pane[0].earlierPage(51, true);
                pane[0].restoreAfterChange(0, true, null, 0);
                LinearLayout body = ui.column();
                ui.add(body, pane[0], MATCH, 340);
                ui.add(body, ui.action("Retry older messages", false, pane[0]::readEarlier), MATCH, WRAP);
                sheet[0] = new AlertDialog.Builder(activity).setTitle("History pagination fixture").setView(body).show();
            });
            await(test, () -> pane[0].scroll().getScrollY() > 0 && pane[0].nearEnd());
            onMain(test, () -> {
                SessionLatest p = pane[0];
                require(reads.isEmpty(), "A tall initial transcript preloaded without scrolling.");
                p.scroll().scrollTo(0, ui.dp(370));
                p.requestLayout();
                drag(p, p.getWidth() / 3, ui.dp(24), ui.dp(95), ui.dp(5));
                require(reads.isEmpty(), "Programmatic, layout, or horizontal movement requested older messages.");
                drag(p, p.getWidth() / 3, ui.dp(24), 0, ui.dp(114));
                drag(p, p.getWidth() / 3, ui.dp(24), 0, ui.dp(114));
                require(reads.equals(List.of(51L)), "Repeated top scrolling requested the same automatic page more than once.");
                p.scroll().scrollTo(0, ui.dp(275));
                relativeY[0] = anchor[0].getTop() - p.scroll().getScrollY();
                int prior = p.scroll().getScrollY();
                ui.add(messages[0], ui.text("Live update before paging returns", 13, INK, false), MATCH, 80);
                p.restoreAfterChange(prior, false, null, 0);
            });
            await(test, () -> !messages[0].isLayoutRequested());
            onMain(test, () -> {
                SessionLatest p = pane[0];
                require(anchor[0].getTop() - p.scroll().getScrollY() == relativeY[0],
                        "Live output changed the reading anchor before the older response arrived.");
                int before = p.scroll().getScrollY(), top = anchor[0].getTop();
                messages[0].addView(ui.text("Older page row", 13, INK, false), 0,
                        new LinearLayout.LayoutParams(MATCH, ui.dp(118)));
                ui.add(messages[0], ui.text("Concurrent live output", 13, INK, false), MATCH, 80);
                p.earlierPage(27, true);
                p.restoreAfterChange(before, false, anchor[0], top);
            });
            await(test, () -> !messages[0].isLayoutRequested());
            onMain(test, () -> {
                SessionLatest p = pane[0];
                require(anchor[0].getTop() - p.scroll().getScrollY() == relativeY[0],
                        "The older page and concurrent live output did not preserve the exact visible row.");
                require(reads.equals(List.of(51L)), "Laying out the older page loaded another page.");
                p.scroll().scrollTo(0, ui.dp(170));
                drag(p, p.getWidth() / 3, ui.dp(24), 0, ui.dp(114));
                require(reads.equals(List.of(51L, 27L)), "A new cursor was not eligible after another top gesture.");
                verifyExactProjection();
            });
            SessionModelInstrumentation.click(test, "History pagination fixture", "Retry older messages");
            onMain(test, () -> require(reads.equals(List.of(51L, 27L, 27L)),
                    "The deliberate retry did not bypass the automatic cursor limit."));
        } finally {
            onMain(test, () -> { if (sheet[0] != null) sheet[0].dismiss(); });
        }
    }

    private static void verifyExactProjection() {
        String machine = "fixture-machine", id = "fixture-session";
        JSONObject session = new JSONObject(Map.of("machineId", machine, "sessionId", id));
        JSONObject old = new JSONObject(Map.of("sessionId", id, "itemId", "earlier", "seq", "28"));
        JSONObject current = new JSONObject(Map.of("sessionId", id, "itemId", "current", "seq", "51"));
        JSONObject good = new JSONObject(Map.of("session", session, "items", new JSONArray().put(old)));
        JSONObject wrongPage = new JSONObject(Map.of("session", session, "items", new JSONArray().put(current)));
        require(HermeshClient.matchesEarlierPage(good, machine, id, 51)
                        && !HermeshClient.matchesEarlierPage(good, machine, "foreign-session", 51)
                        && !HermeshClient.matchesEarlierPage(good, "foreign-machine", id, 51)
                        && !HermeshClient.matchesEarlierPage(wrongPage, machine, id, 51),
                "A mismatched workspace projection or non-older row could have been accepted.");
    }

    private static void drag(View panel, int x, int y, int dx, int dy) {
        long down = SystemClock.uptimeMillis();
        event(panel, down, 0, MotionEvent.ACTION_DOWN, x, y);
        event(panel, down, 20, MotionEvent.ACTION_MOVE, x + dx / 2, y + dy / 2);
        event(panel, down, 40, MotionEvent.ACTION_MOVE, x + dx, y + dy);
        event(panel, down, 45, MotionEvent.ACTION_CANCEL, x + dx, y + dy);
    }

    private static void event(View panel, long down, int delay, int action, int x, int y) {
        MotionEvent motion = MotionEvent.obtain(down, down + delay, action, x, y, 0);
        try { panel.dispatchTouchEvent(motion); } finally { motion.recycle(); }
    }

    private static void await(Instrumentation test, BooleanSupplier ready) {
        long deadline = SystemClock.uptimeMillis() + 3000;
        boolean[] done = {false};
        do {
            onMain(test, () -> done[0] = ready.getAsBoolean());
            if (done[0]) return;
            SystemClock.sleep(20);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("The history fixture did not settle.");
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
