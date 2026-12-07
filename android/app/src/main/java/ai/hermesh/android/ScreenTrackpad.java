package ai.hermesh.android;

import android.content.Context;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.function.Consumer;

/** Relative touch for the foreground remote desktop. The viewer routes gestures and draws the cursor. */
final class ScreenTrackpad implements View.OnTouchListener {
    record Cursor(double x, double y) { }

    private enum Gesture { NONE, ONE, TWO, SCROLL, IGNORE }
    private record Finger(double x, double y) {
        double distance(Finger p) { return Math.hypot(x - p.x, y - p.y); }
    }

    private static final String LEFT = "MOUSE_BUTTON_LEFT", RIGHT = "MOUSE_BUTTON_RIGHT";
    private static final long TWO_TAP_TIMEOUT = 350;
    private static final double PINCH_SLOP = 1.6;
    private final Consumer<JSONObject> send;
    private final Consumer<Cursor> cursorChanged;
    private final int slop, doubleSlop;
    private final double density;
    private Cursor cursor = new Cursor(.5, .5);
    private Gesture gesture = Gesture.NONE;
    private Finger start, last, pastTap;
    private long began, lastMove, pastTapTime;
    private double spread;
    private int videoWidth, videoHeight;
    private float renderedWidth, renderedHeight;
    private boolean enabled, moved, held;

    ScreenTrackpad(Context context, Consumer<JSONObject> send, Consumer<Cursor> cursorChanged) {
        this.send = send;
        this.cursorChanged = cursorChanged;
        ViewConfiguration configuration = ViewConfiguration.get(context);
        density = Math.max(1, context.getResources().getDisplayMetrics().density);
        slop = configuration.getScaledTouchSlop();
        doubleSlop = Math.min(configuration.getScaledDoubleTapSlop(), Math.max(slop, (int) (28 * density)));
    }

    Cursor cursor() { return cursor; }

    /** Moves only the local pointer; no host input follows geometry, resize, or mode changes. */
    void setCursor(double x, double y) {
        if (Double.isFinite(x) && Double.isFinite(y)) moveCursor(x, y, false);
    }

    void setGeometry(int width, int height, float shownWidth, float shownHeight) {
        if (videoWidth != width || videoHeight != height) reset();
        videoWidth = Math.max(0, width);
        videoHeight = Math.max(0, height);
        renderedWidth = Float.isFinite(shownWidth) ? Math.max(0, shownWidth) : 0;
        renderedHeight = Float.isFinite(shownHeight) ? Math.max(0, shownHeight) : 0;
        if (!ready()) reset();
        setCursor(cursor.x, cursor.y);
    }

    void setEnabled(boolean allowed) {
        if (enabled == allowed) return;
        enabled = allowed;
        held = false;
        reset();
        if (enabled) cursorChanged.accept(cursor);
    }

    /** Releases a held drag only while permission still holds; keeps the pointer position. */
    void reset() {
        finish();
        pastTap = null;
    }

    @Override public boolean onTouch(View view, MotionEvent event) {
        if (!enabled || !ready()) return false;
        long now = event.getEventTime();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                finish();
                Finger p = finger(event, 0);
                if (!valid(p) || p.x < 0 || p.y < 0 || p.x >= view.getWidth() || p.y >= view.getHeight()) return false;
                start = last = p;
                began = lastMove = now;
                gesture = Gesture.ONE;
            }
            case MotionEvent.ACTION_POINTER_DOWN -> {
                if (gesture == Gesture.ONE && event.getPointerCount() == 2) {
                    release();
                    pastTap = null;
                    Finger a = finger(event, 0), b = finger(event, 1);
                    if (!valid(a) || !valid(b)) {
                        gesture = Gesture.IGNORE;
                        break;
                    }
                    gesture = Gesture.TWO;
                    start = last = center(a, b);
                    spread = a.distance(b);
                    began = now;
                } else {
                    reset();
                    gesture = Gesture.IGNORE;
                }
            }
            case MotionEvent.ACTION_MOVE -> {
                if (gesture == Gesture.ONE && event.getPointerCount() == 1) moveOne(finger(event, 0), now);
                else if ((gesture == Gesture.TWO || gesture == Gesture.SCROLL) && event.getPointerCount() == 2) {
                    moveTwo(finger(event, 0), finger(event, 1));
                }
            }
            case MotionEvent.ACTION_POINTER_UP -> {
                if (gesture == Gesture.TWO && now - began < TWO_TAP_TIMEOUT && event.getPointerCount() == 2) {
                    Finger a = finger(event, 0), b = finger(event, 1);
                    if (valid(a) && valid(b) && center(a, b).distance(start) < slop
                            && Math.abs(a.distance(b) - spread) < slop * PINCH_SLOP) click(RIGHT, 1);
                }
                release();
                gesture = Gesture.IGNORE;
            }
            case MotionEvent.ACTION_UP -> {
                if (gesture == Gesture.ONE) liftOne(view, finger(event, 0), now);
                finish();
            }
            case MotionEvent.ACTION_CANCEL -> reset();
            default -> { }
        }
        return true;
    }

    private void moveOne(Finger p, long now) {
        if (!valid(p)) return;
        if (!moved) {
            if (p.distance(start) < slop) return;
            moved = true;
            pastTap = null;
            if (now - began >= ViewConfiguration.getLongPressTimeout()) {
                held = true;
                button(LEFT, true, 1);
            }
        }
        if (!enabled || last == null) return;
        double gain = 1 + Math.min(2, p.distance(last) / Math.max(1, now - lastMove) / density * 1.4);
        double x = cursor.x + (p.x - last.x) * gain / renderedWidth;
        double y = cursor.y + (p.y - last.y) * gain / renderedHeight;
        last = p;
        lastMove = now;
        moveCursor(x, y, true);
    }

    private void moveTwo(Finger a, Finger b) {
        if (!valid(a) || !valid(b)) return;
        Finger next = center(a, b);
        if (gesture == Gesture.TWO) {
            if (Math.abs(a.distance(b) - spread) >= slop * PINCH_SLOP) gesture = Gesture.IGNORE;
            else if (next.distance(start) >= slop) gesture = Gesture.SCROLL;
            else return;
        }
        if (gesture != Gesture.SCROLL) return;
        double dx = wheelDelta(last.x - next.x, renderedWidth, videoWidth);
        double dy = wheelDelta(last.y - next.y, renderedHeight, videoHeight);
        last = next;
        if (dx != 0 || dy != 0) emit("wheel", "dx", dx, "dy", dy);
    }

    private void liftOne(View view, Finger p, long now) {
        if (!valid(p) || moved || p.distance(start) >= slop) return;
        if (now - began >= ViewConfiguration.getLongPressTimeout()) {
            pastTap = null;
            click(RIGHT, 1);
            return;
        }
        boolean twice = pastTap != null && now >= pastTapTime
                && now - pastTapTime < ViewConfiguration.getDoubleTapTimeout() && pastTap.distance(start) < doubleSlop;
        pastTap = twice ? null : start;
        pastTapTime = now;
        click(LEFT, twice ? 2 : 1);
        view.performClick();
    }

    private void finish() {
        release();
        gesture = Gesture.NONE;
        start = last = null;
        moved = false;
    }

    private void release() {
        if (!held) return;
        held = false;
        button(LEFT, false, 1);
    }

    private void click(String which, int count) {
        button(which, true, count);
        button(which, false, count);
    }

    private void button(String which, boolean down, int count) {
        emit("button", "button", which, "down", down, "clicks", count);
    }

    private void moveCursor(double x, double y, boolean sendMove) {
        Cursor next = new Cursor(limit(x, videoWidth), limit(y, videoHeight));
        if (cursor.equals(next)) return;
        cursor = next;
        if (sendMove) emit("move");
        cursorChanged.accept(cursor);
    }

    private void emit(String kind, Object... fields) {
        if (!enabled) return;
        try {
            JSONObject value = new JSONObject().put("x", cursor.x).put("y", cursor.y);
            for (int i = 0; i < fields.length; i += 2) value.put((String) fields[i], fields[i + 1]);
            send.accept(new JSONObject().put(kind, value));
        } catch (JSONException ignored) {
            // Skip malformed coordinates rather than sending a partial input.
        }
    }

    private boolean ready() { return videoWidth > 0 && videoHeight > 0 && renderedWidth >= 1 && renderedHeight >= 1; }
    private static double wheelDelta(double delta, float shown, int pixels) {
        return Math.max(-pixels, Math.min(pixels, delta / shown * pixels));
    }
    private static double limit(double v, int pixels) { return Math.max(0, Math.min(pixels > 0 ? 1 - 1.0 / pixels : 1, v)); }
    private static Finger finger(MotionEvent event, int i) { return new Finger(event.getX(i), event.getY(i)); }
    private static Finger center(Finger a, Finger b) { return new Finger((a.x + b.x) / 2, (a.y + b.y) / 2); }
    private static boolean valid(Finger p) { return Double.isFinite(p.x) && Double.isFinite(p.y); }
}
