package ai.hermesh.android;

import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.function.Consumer;

/** Direct gestures over the fitted video surface of a user-authorized control session. */
final class ScreenTouch implements View.OnTouchListener, AutoCloseable {
    private static final String LEFT = "MOUSE_BUTTON_LEFT", RIGHT = "MOUSE_BUTTON_RIGHT";
    private static final long TWO_TAP_TIMEOUT = 350;
    private static final double PINCH_SLOP = 1.6;
    private enum Gesture { NONE, ONE, TWO, IGNORE }
    private enum Two { UNDECIDED, SCROLL, PINCH }
    private record Point(float x, float y) {
        double distance(Point other) { return Math.hypot((double) x - other.x, (double) y - other.y); }
    }
    private record Position(double x, double y) { }

    private final View surface;
    private final Consumer<JSONObject> send;
    private final boolean attachListener;
    private final int slop, doubleSlop;
    private final View.OnLayoutChangeListener layout;
    private Gesture gesture = Gesture.NONE;
    private Two two = Two.UNDECIDED;
    private Point start, last, tap;
    private Position pressed;
    private double distance;
    private long began, tapTime;
    private int videoWidth, videoHeight;
    private float gestureSlop, gestureDoubleSlop;
    private boolean enabled, moved, closed;

    ScreenTouch(View fittedSurface, Consumer<JSONObject> send) {
        this(fittedSurface, send, true);
    }

    ScreenTouch(View fittedSurface, Consumer<JSONObject> send, boolean attachListener) {
        surface = fittedSurface;
        this.send = send;
        this.attachListener = attachListener;
        ViewConfiguration config = ViewConfiguration.get(surface.getContext());
        slop = config.getScaledTouchSlop();
        doubleSlop = Math.min(config.getScaledDoubleTapSlop(),
                Math.max(slop, Math.round(28 * surface.getResources().getDisplayMetrics().density)));
        layout = (v, l, t, r, b, oldL, oldT, oldR, oldB) -> {
            if (l != oldL || t != oldT || r != oldR || b != oldB) reset();
        };
        surface.addOnLayoutChangeListener(layout);
        if (attachListener) surface.setOnTouchListener(this);
    }

    void setVideoSize(int width, int height) {
        if (videoWidth == width && videoHeight == height) return;
        reset();
        videoWidth = Math.max(0, width);
        videoHeight = Math.max(0, height);
    }

    void setEnabled(boolean allowed) {
        if (closed || enabled == allowed) return;
        enabled = allowed;
        clear();
    }

    /** While still permitted, release a drag before changing the view or ending the gesture. */
    void reset() {
        release();
        clear();
    }

    @Override public void close() {
        if (closed) return;
        setEnabled(false);
        closed = true;
        if (attachListener) surface.setOnTouchListener(null);
        surface.removeOnLayoutChangeListener(layout);
    }

    @Override public boolean onTouch(View view, MotionEvent event) {
        return onTouch(view, event, 1f);
    }

    /** When a fitted video is zoomed, touch points are mapped back to base-view coordinates. */
    boolean onTouch(View view, MotionEvent event, float renderedScale) {
        if (!enabled || view != surface) return false;
        if (!Float.isFinite(renderedScale) || renderedScale <= 0f) return false;
        gestureSlop = slop / renderedScale;
        gestureDoubleSlop = doubleSlop / renderedScale;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                finish();
                Point point = point(event, 0);
                if (!inside(point)) return false;
                start = last = point;
                began = event.getEventTime();
                gesture = Gesture.ONE;
            }
            case MotionEvent.ACTION_POINTER_DOWN -> {
                if (gesture == Gesture.ONE && event.getPointerCount() == 2) {
                    release();
                    tap = null;
                    Point a = point(event, 0), b = point(event, 1);
                    if (!inside(a) || !inside(b)) {
                        gesture = Gesture.IGNORE;
                        break;
                    }
                    start = last = center(a, b);
                    distance = a.distance(b);
                    began = event.getEventTime();
                    gesture = Gesture.TWO;
                    two = Two.UNDECIDED;
                } else {
                    reset();
                    gesture = Gesture.IGNORE;
                }
            }
            case MotionEvent.ACTION_MOVE -> {
                if (gesture == Gesture.ONE && event.getPointerCount() == 1) moveOne(event);
                else if (gesture == Gesture.TWO && event.getPointerCount() == 2) moveTwo(event);
            }
            case MotionEvent.ACTION_POINTER_UP -> {
                if (gesture == Gesture.TWO && event.getPointerCount() == 2 && two == Two.UNDECIDED
                        && event.getEventTime() - began < TWO_TAP_TIMEOUT) {
                    Point a = point(event, 0), b = point(event, 1);
                    if (inside(a) && inside(b) && center(a, b).distance(start) < gestureSlop
                            && Math.abs(a.distance(b) - distance) < gestureSlop * PINCH_SLOP) {
                        click(position(start), RIGHT, 1);
                    }
                }
                release();
                gesture = Gesture.IGNORE;
            }
            case MotionEvent.ACTION_UP -> {
                if (gesture == Gesture.ONE) liftOne(event);
                finish();
            }
            case MotionEvent.ACTION_CANCEL -> reset();
            default -> { }
        }
        return true;
    }

    private void moveOne(MotionEvent event) {
        Point point = point(event, 0);
        if (!finite(point)) return;
        if (!moved) {
            if (point.distance(start) < gestureSlop) return;
            moved = true;
            tap = null;
            if (event.getEventTime() - began >= ViewConfiguration.getLongPressTimeout() && inside(start)) {
                pressed = position(start);
                button(pressed, LEFT, true, 1);
            }
        }
        if (pressed != null) {
            pressed = position(point);
            send("move", pressed);
        }
    }

    private void moveTwo(MotionEvent event) {
        Point a = point(event, 0), b = point(event, 1);
        if (!finite(a) || !finite(b)) return;
        Point next = center(a, b);
        if (two == Two.UNDECIDED) {
            if (Math.abs(a.distance(b) - distance) >= gestureSlop * PINCH_SLOP) two = Two.PINCH;
            else if (next.distance(start) >= gestureSlop) two = Two.SCROLL;
        }
        if (two != Two.SCROLL || videoWidth == 0 || videoHeight == 0) return;
        Position before = position(last), after = position(next);
        last = next;
        double dx = (before.x - after.x) * videoWidth, dy = (before.y - after.y) * videoHeight;
        if (dx != 0 || dy != 0) send("wheel", position(start), "dx", dx, "dy", dy);
    }

    private void liftOne(MotionEvent event) {
        Point point = point(event, 0);
        if (pressed != null) {
            if (finite(point)) pressed = position(point);
            release();
            return;
        }
        if (moved || !inside(point) || point.distance(start) >= gestureSlop) return;
        long now = event.getEventTime();
        if (now - began >= ViewConfiguration.getLongPressTimeout()) {
            tap = null;
            click(position(start), RIGHT, 1);
            return;
        }
        boolean twice = tap != null && now >= tapTime && now - tapTime < ViewConfiguration.getDoubleTapTimeout()
                && tap.distance(start) < gestureDoubleSlop;
        tap = twice ? null : start;
        tapTime = now;
        click(position(start), LEFT, twice ? 2 : 1);
        surface.performClick();
    }

    private void click(Position point, String button, int count) {
        button(point, button, true, count);
        button(point, button, false, count);
    }

    private void button(Position point, String button, boolean down, int count) {
        send("button", point, "button", button, "down", down, "clicks", count);
    }

    private void release() {
        if (pressed == null) return;
        Position point = pressed;
        pressed = null;
        button(point, LEFT, false, 1);
    }

    private void finish() {
        release();
        gesture = Gesture.NONE;
        start = last = null;
        moved = false;
    }

    private void clear() {
        pressed = null;
        finish();
        tap = null;
    }

    private boolean inside(Point p) {
        int width = surface.getWidth(), height = surface.getHeight();
        return finite(p) && p.x >= 0 && p.x < width && p.y >= 0 && p.y < height
                && videoWidth > 0 && videoHeight > 0
                && Math.abs((long) width * videoHeight - (long) height * videoWidth) <= Math.max(videoWidth, videoHeight);
    }

    private Position position(Point point) {
        return new Position(clamp(point.x / (double) Math.max(1, surface.getWidth())),
                clamp(point.y / (double) Math.max(1, surface.getHeight())));
    }

    private static Point point(MotionEvent event, int i) { return new Point(event.getX(i), event.getY(i)); }
    private static Point center(Point a, Point b) { return new Point(a.x / 2 + b.x / 2, a.y / 2 + b.y / 2); }
    private static boolean finite(Point p) { return Float.isFinite(p.x) && Float.isFinite(p.y); }
    private static double clamp(double x) { return Math.max(0, Math.min(1, x)); }

    private void send(String kind, Position point, Object... fields) {
        if (!enabled) return;
        try {
            JSONObject data = new JSONObject().put("x", point.x).put("y", point.y);
            for (int i = 0; i < fields.length; i += 2) data.put((String) fields[i], fields[i + 1]);
            send.accept(new JSONObject().put(kind, data));
        } catch (JSONException ignored) {
            // Never transmit malformed coordinates.
        }
    }
}
