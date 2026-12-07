package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.SurfaceView;
import android.view.ViewConfiguration;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static android.view.MotionEvent.*;

/** Dispatches local Android motion events with no account, screen session or network. */
final class ScreenTouchInstrumentation {
    private ScreenTouchInstrumentation() { }

    static void run(Instrumentation instrumentation, Activity activity) {
        AtomicReference<Throwable> error = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            try {
                verify(activity);
            } catch (Throwable failure) {
                error.set(failure);
            }
        });
        if (error.get() != null) throw new AssertionError("Screen touch smoke failed", error.get());
    }

    private static void verify(Activity activity) throws Exception {
        SurfaceView fitted = new SurfaceView(activity);
        fitted.layout(100, 80, 500, 280);
        List<JSONObject> events = new ArrayList<>();
        try (ScreenTouch touch = new ScreenTouch(fitted, events::add)) {
            touch.setVideoSize(1600, 800);
            long time = SystemClock.uptimeMillis();
            long held = ViewConfiguration.getLongPressTimeout() + 20L;
            tap(fitted, time, 30, 100, 60);
            require(events.isEmpty(), "Read-only screen emitted a click.");

            touch.setEnabled(true);
            touch.setVideoSize(800, 800);
            tap(fitted, time, 30, 100, 60);
            require(events.isEmpty(), "A still-unfitted surface emitted a click.");
            touch.setVideoSize(1600, 800);
            tap(fitted, time, 30, -2, 60);
            require(events.isEmpty(), "A gesture starting outside the fitted video emitted a click.");
            time += 50;
            tap(fitted, time, 35, 100, 60);
            tap(fitted, time + 75, 35, 100, 60);
            require(events.size() == 4, "A double tap did not emit two click pairs.");
            button(events.get(0), "LEFT", true, 1, .25, .30);
            button(events.get(1), "LEFT", false, 1, .25, .30);
            button(events.get(2), "LEFT", true, 2, .25, .30);
            button(events.get(3), "LEFT", false, 2, .25, .30);
            events.clear();

            time += 500;
            tap(fitted, time, held, 120, 80);
            require(events.size() == 2, "A long tap did not emit one secondary click.");
            button(events.get(0), "RIGHT", true, 1, .30, .40);
            button(events.get(1), "RIGHT", false, 1, .30, .40);
            events.clear();

            time += held + 100;
            send(fitted, time, 0, ACTION_DOWN, 50, 50);
            send(fitted, time, 20, ACTION_MOVE, 310, 130);
            send(fitted, time, 35, ACTION_UP, 310, 130);
            require(events.isEmpty(), "An unheld one-finger swipe became a remote click or drag.");
            time += 100;
            send(fitted, time, 0, ACTION_DOWN, 100, 80);
            send(fitted, time, held, ACTION_MOVE, 300, 140);
            send(fitted, time, held + 15, ACTION_MOVE, 440, -30);
            send(fitted, time, held + 30, ACTION_UP, 440, -30);
            require(events.size() == 4, "Drag did not emit one down, two moves, and one release.");
            button(events.get(0), "LEFT", true, 1, .25, .40);
            at(events.get(1).getJSONObject("move"), .75, .70);
            at(events.get(2).getJSONObject("move"), 1, 0);
            button(events.get(3), "LEFT", false, 1, 1, 0);
            events.clear();

            time += held + 100;
            send(fitted, time, 0, ACTION_DOWN, 80, 60);
            send(fitted, time, 35, ACTION_POINTER_DOWN | (1 << ACTION_POINTER_INDEX_SHIFT), 80, 60, 180, 60);
            send(fitted, time, 65, ACTION_POINTER_UP | (1 << ACTION_POINTER_INDEX_SHIFT), 80, 60, 180, 60);
            send(fitted, time, 80, ACTION_UP, 80, 60);
            require(events.size() == 2, "Two-finger tap triggered an extra click on the remaining finger.");
            button(events.get(0), "RIGHT", true, 1, .325, .30);
            button(events.get(1), "RIGHT", false, 1, .325, .30);
            events.clear();

            time += 300;
            send(fitted, time, 0, ACTION_DOWN, 80, 60);
            send(fitted, time, 30, ACTION_POINTER_DOWN | (1 << ACTION_POINTER_INDEX_SHIFT), 80, 60, 180, 60);
            send(fitted, time, 80, ACTION_MOVE, 135, 135, 235, 135);
            send(fitted, time, 100, ACTION_POINTER_UP | (1 << ACTION_POINTER_INDEX_SHIFT), 135, 135, 235, 135);
            send(fitted, time, 130, ACTION_UP, 135, 135);
            require(events.size() == 1, "Two-finger scrolling emitted an unrelated click.");
            JSONObject wheel = events.get(0).getJSONObject("wheel");
            at(wheel, .325, .30);
            require(near(wheel.getDouble("dx"), -220) && near(wheel.getDouble("dy"), -300),
                    "Scroll distances were not converted to display units.");
            events.clear();

            time += 250;
            send(fitted, time, 0, ACTION_DOWN, 130, 60);
            send(fitted, time, 25, ACTION_POINTER_DOWN | (1 << ACTION_POINTER_INDEX_SHIFT), 130, 60, 230, 60);
            send(fitted, time, 40, ACTION_MOVE, 30, 60, 330, 60);
            send(fitted, time, 60, ACTION_POINTER_UP | (1 << ACTION_POINTER_INDEX_SHIFT), 30, 60, 330, 60);
            send(fitted, time, 70, ACTION_UP, 30, 60);
            require(events.isEmpty(), "A pinch triggered remote input.");

            time += 300;
            send(fitted, time, 0, ACTION_DOWN, 100, 80);
            send(fitted, time, held, ACTION_MOVE, 300, 140);
            send(fitted, time, held + 15, ACTION_CANCEL, 300, 140);
            require(events.size() == 3, "A cancelled drag was not released while still authorized.");
            button(events.get(2), "LEFT", false, 1, .75, .70);
            events.clear();

            time += held + 100;
            send(fitted, time, 0, ACTION_DOWN, 100, 80);
            send(fitted, time, held, ACTION_MOVE, 300, 140);
            require(events.size() == 2, "Expected a drag before disabling control.");
            touch.setEnabled(false);
            send(fitted, time, held + 10, ACTION_MOVE, 320, 145);
            touch.setEnabled(true);
            send(fitted, time, held + 20, ACTION_MOVE, 330, 150);
            send(fitted, time, held + 40, ACTION_UP, 330, 150);
            require(events.size() == 2, "Disabling control sent a release or resumed a previous gesture.");
            events.clear();
            tap(fitted, time + held + 70, 30, 100, 60);
            require(events.size() == 2, "A new gesture did not resume after control was granted again.");
            button(events.get(0), "LEFT", true, 1, .25, .30);
        }
    }

    private static void tap(SurfaceView view, long down, long duration, float x, float y) {
        send(view, down, 0, ACTION_DOWN, x, y);
        send(view, down, duration, ACTION_UP, x, y);
    }

    private static void send(SurfaceView view, long down, long elapsed, int action, float... xy) {
        int count = xy.length / 2;
        MotionEvent.PointerProperties[] properties = new MotionEvent.PointerProperties[count];
        MotionEvent.PointerCoords[] positions = new MotionEvent.PointerCoords[count];
        for (int i = 0; i < count; i++) {
            properties[i] = new MotionEvent.PointerProperties();
            properties[i].id = i;
            properties[i].toolType = TOOL_TYPE_FINGER;
            MotionEvent.PointerCoords p = positions[i] = new MotionEvent.PointerCoords();
            p.x = xy[2 * i];
            p.y = xy[2 * i + 1];
            p.pressure = p.size = 1;
        }
        MotionEvent event = MotionEvent.obtain(down, down + elapsed, action, count, properties, positions,
                0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        try {
            view.dispatchTouchEvent(event);
        } finally {
            event.recycle();
        }
    }

    private static void button(JSONObject event, String type, boolean down, int clicks, double x, double y) throws Exception {
        JSONObject button = event.getJSONObject("button");
        at(button, x, y);
        require(("MOUSE_BUTTON_" + type).equals(button.getString("button")) && button.getBoolean("down") == down
                && button.getInt("clicks") == clicks, "Incorrect button event: " + button);
    }

    private static void at(JSONObject event, double x, double y) throws Exception {
        require(near(event.getDouble("x"), x) && near(event.getDouble("y"), y), "Unfitted gesture coordinates: " + event);
    }

    private static boolean near(double value, double expected) { return Math.abs(value - expected) < 0.001; }

    private static void require(boolean result, String message) {
        if (!result) throw new AssertionError(message);
    }
}
