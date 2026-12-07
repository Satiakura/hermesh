package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static android.view.MotionEvent.*;

/** Uses local Android motion events; the fixture never opens a remote session. */
final class ScreenTrackpadInstrumentation {
    private ScreenTrackpadInstrumentation() { }

    static void run(Instrumentation instrumentation, Activity activity) {
        AtomicReference<Throwable> error = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            try {
                verify(activity);
            } catch (Throwable failure) {
                error.set(failure);
            }
        });
        if (error.get() != null) throw new AssertionError("Screen trackpad smoke failed", error.get());
    }

    private static void verify(Activity activity) throws Exception {
        View frame = new View(activity);
        frame.layout(30, 50, 430, 450);
        List<JSONObject> events = new ArrayList<>();
        List<ScreenTrackpad.Cursor> positions = new ArrayList<>();
        ScreenTrackpad pad = new ScreenTrackpad(activity, events::add, positions::add);
        frame.setOnTouchListener(pad);
        pad.setGeometry(1600, 800, 400, 200);
        long time = SystemClock.uptimeMillis();
        long held = ViewConfiguration.getLongPressTimeout() + 20L;

        tap(frame, time, 25, 90, 100);
        require(events.isEmpty(), "Read-only screen sent a trackpad click.");
        pad.setEnabled(true);
        require(pad.cursor().equals(new ScreenTrackpad.Cursor(.5, .5)), "The first pointer should be centered.");
        time += 100;
        send(frame, time, 0, ACTION_DOWN, 80, 50);
        send(frame, time, 40, ACTION_MOVE, 180, 90);
        send(frame, time, 70, ACTION_UP, 180, 90);
        require(events.size() == 1, "Relative movement generated a click.");
        ScreenTrackpad.Cursor cursor = pad.cursor();
        at(events.get(0).getJSONObject("move"), cursor);
        require(cursor.x() > .5 && cursor.y() > .5 && cursor.equals(positions.get(positions.size() - 1)),
                "Relative motion did not move and report the same cursor.");
        events.clear();

        time += 200;
        tap(frame, time, 25, 12, 360);
        tap(frame, time + 65, 25, 12, 360);
        require(events.size() == 4, "Double tap did not send two click pairs.");
        button(events.get(0), cursor, "LEFT", true, 1);
        button(events.get(3), cursor, "LEFT", false, 2);
        events.clear();

        time += 350;
        tap(frame, time, held, 15, 360);
        require(events.size() == 2, "Long tap did not emit one right click.");
        button(events.get(0), cursor, "RIGHT", true, 1);
        events.clear();

        time += held + 100;
        send(frame, time, 0, ACTION_DOWN, 130, 150);
        send(frame, time, held, ACTION_MOVE, 20, 60);
        send(frame, time, held + 15, ACTION_CANCEL, 20, 60);
        require(events.size() == 3, "A held move followed by cancel did not release the drag.");
        button(events.get(0), cursor, "LEFT", true, 1);
        cursor = pad.cursor();
        at(events.get(1).getJSONObject("move"), cursor);
        button(events.get(2), cursor, "LEFT", false, 1);
        events.clear();

        time += held + 100;
        send(frame, time, 0, ACTION_DOWN, 80, 60);
        send(frame, time, 30, pointer(ACTION_POINTER_DOWN), 80, 60, 180, 60);
        send(frame, time, 65, pointer(ACTION_POINTER_UP), 80, 60, 180, 60);
        send(frame, time, 90, ACTION_UP, 80, 60);
        require(events.size() == 2, "Two-finger tap triggered an extra action on the remaining touch.");
        button(events.get(1), cursor, "RIGHT", false, 1);
        events.clear();

        time += 250;
        send(frame, time, 0, ACTION_DOWN, 80, 60);
        send(frame, time, 30, pointer(ACTION_POINTER_DOWN), 80, 60, 180, 60);
        send(frame, time, 65, ACTION_MOVE, 140, 130, 240, 130);
        send(frame, time, 90, pointer(ACTION_POINTER_UP), 140, 130, 240, 130);
        send(frame, time, 100, ACTION_UP, 140, 130);
        require(events.size() == 1, "Two-finger scroll did not emit just one wheel event.");
        JSONObject wheel = events.get(0).getJSONObject("wheel");
        at(wheel, cursor);
        require(near(wheel.getDouble("dx"), -240) && near(wheel.getDouble("dy"), -280),
                "Wheel offsets do not follow the fingers in remote display units.");
        events.clear();

        time += 250;
        send(frame, time, 0, ACTION_DOWN, 130, 60);
        send(frame, time, 25, pointer(ACTION_POINTER_DOWN), 130, 60, 230, 60);
        send(frame, time, 40, ACTION_MOVE, 30, 60, 330, 60);
        send(frame, time, 60, pointer(ACTION_POINTER_UP), 30, 60, 330, 60);
        send(frame, time, 75, ACTION_UP, 30, 60);
        require(events.isEmpty(), "A pinch became remote wheel or button input.");

        time += 250;
        send(frame, time, 0, ACTION_DOWN, 80, 50);
        send(frame, time, held, ACTION_MOVE, 180, 90);
        require(events.size() == 2, "Expected a held drag before revoking control.");
        ScreenTrackpad.Cursor previous = pad.cursor();
        pad.setEnabled(false);
        pad.setEnabled(true);
        send(frame, time, held + 10, ACTION_MOVE, 240, 100);
        send(frame, time, held + 20, ACTION_UP, 240, 100);
        require(events.size() == 2 && previous.equals(pad.cursor()),
                "Revocation sent a release, retained a gesture, or moved the persistent cursor.");
        events.clear();
        pad.setCursor(10, -2);
        require(events.isEmpty() && pad.cursor().x() < 1 && near(pad.cursor().x(), 1 - 1.0 / 1600)
                && pad.cursor().y() == 0, "Local recentering changed the remote pointer or exceeded the last pixel.");
    }

    private static int pointer(int action) { return action | (1 << ACTION_POINTER_INDEX_SHIFT); }

    private static void tap(View view, long down, long duration, float x, float y) {
        send(view, down, 0, ACTION_DOWN, x, y);
        send(view, down, duration, ACTION_UP, x, y);
    }

    private static void send(View view, long down, long elapsed, int action, float... xy) {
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

    private static void button(JSONObject event, ScreenTrackpad.Cursor cursor, String type, boolean down, int count)
            throws Exception {
        JSONObject button = event.getJSONObject("button");
        at(button, cursor);
        require(("MOUSE_BUTTON_" + type).equals(button.getString("button")) && button.getBoolean("down") == down
                && button.getInt("clicks") == count, "Unexpected remote button event: " + button);
    }

    private static void at(JSONObject event, ScreenTrackpad.Cursor cursor) throws Exception {
        require(near(event.getDouble("x"), cursor.x()) && near(event.getDouble("y"), cursor.y()),
                "Input was aimed at the finger instead of the local cursor: " + event);
    }

    private static boolean near(double value, double expected) { return Math.abs(value - expected) < 0.00001; }

    private static void require(boolean yes, String message) {
        if (!yes) throw new AssertionError(message);
    }
}
