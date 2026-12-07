package ai.hermesh.android;

import android.graphics.PointF;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.SurfaceView;
import android.view.ViewGroup;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;

/** Local, clipped view of the remote desktop. This class never sends input to the host. */
final class ScreenViewport {
    private enum Gesture { IDLE, ONE, TWO, PAN, PINCH, REMOTE, DONE }

    private final FrameLayout frame;
    private final SurfaceView picture;
    private final Runnable changed;
    private final Geometry geometry = new Geometry();
    private final float slop, followMargin;
    private boolean direct = true, panMode, owned;
    private Gesture gesture = Gesture.IDLE;
    private float startX, startY, lastX, lastY, startSpan, lastSpan;
    private long started;

    ScreenViewport(FrameLayout frame, SurfaceView picture, Runnable changed) {
        this.frame = frame;
        this.picture = picture;
        this.changed = changed;
        slop = ViewConfiguration.get(frame.getContext()).getScaledTouchSlop();
        followMargin = 36 * frame.getResources().getDisplayMetrics().density;
        frame.setClipChildren(true);
        picture.setPivotX(0);
        picture.setPivotY(0);
        frame.addOnLayoutChangeListener((view, l, t, r, b, oldL, oldT, oldR, oldB) -> {
            if (geometry.layout(r - l, b - t)) {
                cancelGesture();
                update();
            }
        });
        picture.addOnLayoutChangeListener((view, l, t, r, b, oldL, oldT, oldR, oldB) -> place());
        geometry.layout(frame.getWidth(), frame.getHeight());
    }

    void setVideoSize(int width, int height) {
        if (geometry.content(width, height)) {
            cancelGesture();
            update();
        }
    }

    void setDirectMode(boolean direct) {
        if (this.direct == direct) return;
        this.direct = direct;
        cancelGesture();
    }

    void setPanMode(boolean enabled) {
        if (panMode == enabled) return;
        panMode = enabled;
        cancelGesture();
    }

    boolean isPanMode() { return panMode; }
    boolean isTransformed() { return geometry.ready() && !geometry.fitted; }
    boolean hasVideo() { return geometry.ready() && frame.getWidth() > 0 && frame.getHeight() > 0; }

    void reset() {
        panMode = false;
        cancelGesture();
        geometry.reset();
        update();
    }

    void cancelGesture() {
        if (gesture != Gesture.IDLE) {
            gesture = Gesture.DONE;
            owned = true; // Keep the interrupted sequence local until every finger is up.
        }
    }

    RectF videoRect() {
        return geometry.ready() ? new RectF(geometry.x, geometry.y, geometry.right(), geometry.bottom()) : new RectF();
    }

    PointF toVideo(float x, float y) { return geometry.hit(x, y) ? clampedVideo(x, y) : null; }

    PointF clampedVideo(float x, float y) {
        if (!geometry.ready() || !Float.isFinite(x) || !Float.isFinite(y)) return null;
        return new PointF(geometry.videoX(x), geometry.videoY(y));
    }

    PointF toFrame(float x, float y) {
        return geometry.ready() && Float.isFinite(x) && Float.isFinite(y)
                ? new PointF(geometry.frameX(x), geometry.frameY(y)) : null;
    }

    PointF visibleCenter() { return clampedVideo(geometry.viewW * .5f, geometry.viewH * .5f); }

    void follow(float x, float y) {
        if (geometry.follow(x, y, followMargin)) update();
    }

    /**
     * The frame router calls this before direct touch or trackpad. True claims the whole
     * remainder of this gesture; the caller cancels any host gesture and sends no new input.
     */
    boolean onTouch(MotionEvent event, boolean inputAllowed) {
        if (!hasVideo()) return false;
        int action = event.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN -> {
                gesture = Gesture.ONE;
                owned = panMode;
                started = event.getEventTime();
                startX = lastX = event.getX();
                startY = lastY = event.getY();
            }
            case MotionEvent.ACTION_POINTER_DOWN -> {
                if (gesture == Gesture.DONE || gesture == Gesture.IDLE) return owned;
                if (event.getPointerCount() == 2) {
                    gesture = Gesture.TWO;
                    startX = lastX = center(event, -1, true);
                    startY = lastY = center(event, -1, false);
                    startSpan = lastSpan = span(event);
                } else {
                    gesture = Gesture.PAN;
                    owned = true;
                    lastX = center(event, -1, true);
                    lastY = center(event, -1, false);
                }
            }
            case MotionEvent.ACTION_MOVE -> move(event, inputAllowed);
            case MotionEvent.ACTION_POINTER_UP -> {
                if (owned && gesture != Gesture.DONE && (direct || panMode || !inputAllowed)) {
                    gesture = Gesture.PAN;
                    lastX = center(event, event.getActionIndex(), true);
                    lastY = center(event, event.getActionIndex(), false);
                } else {
                    gesture = Gesture.DONE;
                }
            }
            case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                boolean handled = owned;
                owned = false;
                gesture = Gesture.IDLE;
                return handled;
            }
            default -> { }
        }
        return owned;
    }

    private void move(MotionEvent event, boolean inputAllowed) {
        float x = center(event, -1, true), y = center(event, -1, false);
        if (!Float.isFinite(x) || !Float.isFinite(y)) return;
        if (gesture == Gesture.ONE && Math.hypot(x - startX, y - startY) >= slop) {
            boolean remoteDrag = inputAllowed && event.getEventTime() - started >= ViewConfiguration.getLongPressTimeout()
                    && geometry.hit(startX, startY);
            if (panMode || !inputAllowed || direct && !remoteDrag) {
                gesture = Gesture.PAN;
                owned = true;
            } else {
                gesture = Gesture.REMOTE;
            }
        }
        if (gesture == Gesture.TWO && event.getPointerCount() == 2) {
            float spread = span(event);
            if (spread > 0 && Math.abs(spread - startSpan) >= slop * 1.6f) {
                gesture = Gesture.PINCH;
                owned = true;
            } else if (Math.hypot(x - startX, y - startY) >= slop) {
                if (owned || panMode || !inputAllowed) {
                    gesture = Gesture.PAN;
                    owned = true;
                } else {
                    gesture = Gesture.REMOTE;
                }
            }
        }
        if (gesture == Gesture.PINCH && event.getPointerCount() == 2) {
            float spread = span(event);
            geometry.pinch(lastX, lastY, x, y, spread / Math.max(1, lastSpan));
            lastSpan = spread;
        } else if (gesture == Gesture.PAN) {
            geometry.pan(x - lastX, y - lastY);
        } else {
            return;
        }
        lastX = x;
        lastY = y;
        update();
    }

    private static float center(MotionEvent event, int excluded, boolean x) {
        float sum = 0;
        for (int i = 0; i < event.getPointerCount(); i++) {
            if (i != excluded) sum += x ? event.getX(i) : event.getY(i);
        }
        return sum / (event.getPointerCount() - (excluded >= 0 ? 1 : 0));
    }

    private static float span(MotionEvent event) {
        return (float) Math.hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1));
    }

    private void update() {
        int width = geometry.ready() ? Math.max(1, Math.round(geometry.videoW * geometry.minScale))
                : ViewGroup.LayoutParams.MATCH_PARENT;
        int height = geometry.ready() ? Math.max(1, Math.round(geometry.videoH * geometry.minScale))
                : ViewGroup.LayoutParams.MATCH_PARENT;
        if (picture.getLayoutParams() instanceof FrameLayout.LayoutParams params
                && (params.width != width || params.height != height)) {
            params.width = width;
            params.height = height;
            picture.setLayoutParams(params);
        }
        place();
        changed.run();
    }

    private void place() {
        if (!geometry.ready()) {
            picture.setTranslationX(0);
            picture.setTranslationY(0);
            picture.setScaleX(1);
            picture.setScaleY(1);
        } else if (picture.getWidth() > 0 && picture.getHeight() > 0) {
            // Transform the fitted Android SurfaceView, retaining its decoder surface as the viewport moves.
            picture.setTranslationX(geometry.x - picture.getLeft());
            picture.setTranslationY(geometry.y - picture.getTop());
            picture.setScaleX(geometry.scaledW() / picture.getWidth());
            picture.setScaleY(geometry.scaledH() / picture.getHeight());
        }
    }

    /** Geometry contains no UI state, so the Apple viewport cases can run without a device. */
    static final class Geometry {
        int videoW, videoH, viewW, viewH;
        float scale = 1, minScale = 1, x, y;
        boolean fitted = true;

        boolean ready() { return videoW > 0 && videoH > 0 && viewW > 0 && viewH > 0; }
        float scaledW() { return videoW * scale; }
        float scaledH() { return videoH * scale; }
        float right() { return x + scaledW(); }
        float bottom() { return y + scaledH(); }
        float frameX(float normalized) { return x + normalized * scaledW(); }
        float frameY(float normalized) { return y + normalized * scaledH(); }

        boolean content(int width, int height) {
            if (videoW == width && videoH == height) return false;
            videoW = width;
            videoH = height;
            reset();
            return true;
        }

        boolean layout(int width, int height) {
            if (width <= 0 || height <= 0 || viewW == width && viewH == height) return false;
            float focusX = ready() ? (viewW * .5f - x) / scaledW() : .5f;
            float focusY = ready() ? (viewH * .5f - y) / scaledH() : .5f;
            viewW = width;
            viewH = height;
            if (!ready()) return true;
            if (fitted) {
                reset();
            } else {
                minScale = fitScale();
                scale = boundedScale(scale);
                x = viewW * .5f - focusX * scaledW();
                y = viewH * .5f - focusY * scaledH();
                clampPosition();
            }
            return true;
        }

        void reset() {
            fitted = true;
            if (!ready()) return;
            scale = minScale = fitScale();
            x = (viewW - scaledW()) * .5f;
            y = (viewH - scaledH()) * .5f;
        }

        void pan(float dx, float dy) {
            if (!ready() || dx == 0 && dy == 0) return;
            x += dx;
            y += dy;
            fitted = false;
            clampPosition();
        }

        void pinch(float fromX, float fromY, float toX, float toY, float factor) {
            if (!ready() || !Float.isFinite(factor) || factor <= 0) return;
            float next = boundedScale(scale * factor);
            float ratio = next / scale;
            x = toX - (fromX - x) * ratio;
            y = toY - (fromY - y) * ratio;
            scale = next;
            fitted = false;
            clampPosition();
        }

        boolean hit(float touchX, float touchY) {
            return ready() && touchX >= 0 && touchX < viewW && touchY >= 0 && touchY < viewH
                    && touchX >= x && touchX < right() && touchY >= y && touchY < bottom();
        }

        float videoX(float point) { return clamp((point - x) / scaledW(), 0, (videoW - 1f) / videoW); }
        float videoY(float point) { return clamp((point - y) / scaledH(), 0, (videoH - 1f) / videoH); }

        boolean follow(float normalizedX, float normalizedY, float margin) {
            if (!ready() || fitted || !Float.isFinite(normalizedX) || !Float.isFinite(normalizedY)) return false;
            float movedX = followAxis(frameX(normalizedX), x, scaledW(), viewW, Math.min(margin, viewW / 3f));
            float movedY = followAxis(frameY(normalizedY), y, scaledH(), viewH, Math.min(margin, viewH / 3f));
            if (movedX == x && movedY == y) return false;
            x = movedX;
            y = movedY;
            clampPosition();
            return true;
        }

        private static float followAxis(float point, float offset, float size, float view, float margin) {
            if (point < margin && offset < 0) return Math.min(0, offset + margin - point);
            if (point > view - margin && offset + size > view) return Math.max(view - size, offset + view - margin - point);
            return offset;
        }

        private float fitScale() { return Math.min((float) viewW / videoW, (float) viewH / videoH); }
        private float boundedScale(float requested) { return clamp(requested, minScale, Math.max(minScale * 6, 1.5f)); }
        private void clampPosition() {
            x = clamp(x, viewW * .5f - scaledW(), viewW * .5f);
            y = clamp(y, viewH * .5f - scaledH(), viewH * .5f);
        }

        private static float clamp(float value, float min, float max) { return Math.min(max, Math.max(min, value)); }
    }
}
