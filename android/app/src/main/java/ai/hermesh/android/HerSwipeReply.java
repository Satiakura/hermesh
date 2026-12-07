package ai.hermesh.android;

import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.accessibility.AccessibilityManager;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.TextView;

import java.util.Objects;
import java.util.function.Supplier;

import static ai.hermesh.android.HermeshUi.*;

/** Optional left swipe. The selectable text's native action menu offers the same reply. */
final class HerSwipeReply extends FrameLayout {
    private final View bubble;
    private final ReplyArrow arrow;
    private final Supplier<?> availableScope;
    private final Runnable reply;
    private final float slop, threshold, reach;
    private Object startScope;
    private float startX, startY;
    private boolean claimed, armed;

    HerSwipeReply(HermeshUi ui, View bubble, Supplier<?> availableScope, Runnable reply) {
        super(bubble.getContext());
        this.bubble = bubble;
        this.availableScope = availableScope;
        this.reply = reply;
        slop = Math.max(ui.dp(5), ViewConfiguration.get(getContext()).getScaledTouchSlop());
        threshold = ui.dp(72);
        reach = ui.dp(64);
        setClipChildren(false);
        addView(bubble, new LayoutParams(MATCH, WRAP));
        arrow = new ReplyArrow(ui);
        addView(arrow, arrow.getLayoutParams());
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            finish(false);
            AccessibilityManager accessibility = getContext().getSystemService(AccessibilityManager.class);
            int tool = event.getToolType(0);
            if ((tool == MotionEvent.TOOL_TYPE_FINGER || tool == MotionEvent.TOOL_TYPE_UNKNOWN)
                    && (accessibility == null || !accessibility.isTouchExplorationEnabled())
                    && !scrollsHorizontally(bubble, event.getX() - bubble.getX(), event.getY() - bubble.getY())) {
                startScope = scope();
            }
            startX = event.getX();
            startY = event.getY();
            return super.dispatchTouchEvent(event) || startScope != null;
        }
        if (claimed) {
            boolean end = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL;
            if (event.getPointerCount() != 1 || !Objects.equals(startScope, scope())) {
                startScope = null;
                reveal(0);
            }
            if (end) {
                boolean shouldReply = action == MotionEvent.ACTION_UP && startScope != null
                        && left(event) >= threshold && leftDominant(event);
                finish(true);
                if (shouldReply) reply.run();
            } else if (action == MotionEvent.ACTION_MOVE && startScope != null) {
                reveal(left(event));
            }
            return true;
        }
        if (startScope != null) {
            if (action == MotionEvent.ACTION_MOVE && event.getPointerCount() == 1
                    && event.getEventTime() - event.getDownTime() < ViewConfiguration.getLongPressTimeout()
                    && Objects.equals(startScope, scope())) {
                if (Math.max(Math.abs(left(event)), Math.abs(event.getY() - startY)) >= slop) {
                    if (leftDominant(event)) {
                        claimed = true;
                        // Cancel any pending text press before taking the remainder of the drag.
                        MotionEvent cancel = MotionEvent.obtain(event);
                        cancel.setAction(MotionEvent.ACTION_CANCEL);
                        try { super.dispatchTouchEvent(cancel); }
                        finally { cancel.recycle(); }
                        ViewParent parent = getParent();
                        if (parent != null) parent.requestDisallowInterceptTouchEvent(true);
                        reveal(left(event));
                        return true;
                    }
                    startScope = null;
                }
            } else {
                startScope = null;
            }
        }
        return super.dispatchTouchEvent(event) || startScope != null;
    }

    private float left(MotionEvent event) { return startX - event.getX(); }

    private Object scope() {
        Object current = availableScope.get();
        return current != null && !hasSelection(bubble) ? current : null;
    }

    private static boolean hasSelection(View view) {
        if (view instanceof TextView words && words.hasSelection()) return true;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                if (hasSelection(group.getChildAt(i))) return true;
            }
        }
        return false;
    }

    private static boolean scrollsHorizontally(View view, float x, float y) {
        if (view.getVisibility() != VISIBLE || x < 0 || x >= view.getWidth() || y < 0 || y >= view.getHeight()) {
            return false;
        }
        if (view instanceof HorizontalScrollView && (view.canScrollHorizontally(-1) || view.canScrollHorizontally(1))) {
            return true;
        }
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = group.getChildAt(i);
                if (scrollsHorizontally(child, x + group.getScrollX() - child.getX(),
                        y + group.getScrollY() - child.getY())) return true;
            }
        }
        return false;
    }

    private boolean leftDominant(MotionEvent event) {
        return left(event) > 1.5f * Math.abs(event.getY() - startY);
    }

    private void reveal(float left) {
        float pull = Math.min(Math.max(left, 0) * 0.62f, reach);
        boolean ready = left >= threshold;
        if (ready && !armed) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        armed = ready;
        bubble.setTranslationX(-pull);
        arrow.setVisibility(pull > 0 ? VISIBLE : INVISIBLE);
        arrow.setAlpha(Math.min(pull / (reach * 0.6f), 1));
        float scale = 0.6f + 0.4f * pull / reach;
        arrow.setScaleX(scale);
        arrow.setScaleY(scale);
        arrow.invalidate();
    }

    private void finish(boolean animate) {
        if (claimed && getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
        claimed = armed = false;
        startScope = null;
        arrow.setVisibility(INVISIBLE);
        bubble.animate().cancel();
        if (animate && bubble.getTranslationX() != 0 && ValueAnimator.areAnimatorsEnabled()) {
            bubble.animate().translationX(0).setDuration(180).start();
        } else {
            bubble.setTranslationX(0);
        }
    }

    @Override protected void onDetachedFromWindow() {
        finish(false);
        super.onDetachedFromWindow();
    }

    private final class ReplyArrow extends View {
        private final HermeshUi ui;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        ReplyArrow(HermeshUi ui) {
            super(bubble.getContext());
            this.ui = ui;
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            setVisibility(INVISIBLE);
            int size = ui.dp(30);
            LayoutParams params = new LayoutParams(size, size, Gravity.RIGHT | Gravity.CENTER_VERTICAL);
            params.rightMargin = ui.dp(6);
            setLayoutParams(params);
            path.moveTo(15, 7);
            path.lineTo(8, 13);
            path.lineTo(15, 19);
            path.lineTo(15, 15.5f);
            path.cubicTo(19, 15.5f, 21, 17, 23, 20);
            path.cubicTo(23, 14.5f, 20, 11, 15, 11);
            path.close();
        }

        @Override protected void onDraw(Canvas canvas) {
            canvas.save();
            canvas.scale(getWidth() / 30f, getHeight() / 30f);
            paint.setColor(ui.color(armed ? BLUE : LIGHT));
            canvas.drawCircle(15, 15, 15, paint);
            paint.setColor(armed ? Color.WHITE : ui.color(MUTED));
            canvas.drawPath(path, paint);
            canvas.restore();
        }
    }
}
