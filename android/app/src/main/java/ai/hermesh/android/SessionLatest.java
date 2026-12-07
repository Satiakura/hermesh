package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Color;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;
import android.widget.ScrollView;

import java.util.function.LongPredicate;

/** Keeps the reading position and provides a local return-to-latest control. */
@SuppressLint("ViewConstructor") // Built from the selected transcript in code, never inflated from XML.
final class SessionLatest extends FrameLayout {
    private final View content;
    private final ScrollView scroll;
    private final View latest;
    private final String latestLabel, questionLabel, planLabel;
    private final int followThreshold, buttonThreshold, shortSlack, touchSlop;
    private final LongPredicate loadEarlier;
    private Restore pending;
    private View question;
    private boolean followQuestion, plan;
    private long earlierCursor, attemptedCursor;
    private boolean autoEarlier, initialLayoutChecked, trackingTouch, childOwnsTouch, checkOnFocus;
    private boolean showLatest = true;
    private float downX, downY;

    private record Restore(int previousY, boolean toEnd, View anchor, int oldTop) {}

    SessionLatest(Context context, HermeshUi ui, View content) {
        this(context, ui, content, cursor -> false);
    }

    SessionLatest(Context context, HermeshUi ui, View content, LongPredicate loadEarlier) {
        super(context);
        this.content = content;
        this.loadEarlier = loadEarlier;
        followThreshold = ui.dp(100);
        buttonThreshold = ui.dp(240);
        shortSlack = ui.dp(48);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        scroll = new ScrollView(context) {
            @Override public void requestDisallowInterceptTouchEvent(boolean disallowIntercept) {
                childOwnsTouch = disallowIntercept;
                super.requestDisallowInterceptTouchEvent(disallowIntercept);
            }
        };
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(content, new ScrollView.LayoutParams(MATCH, WRAP));
        addView(scroll, new LayoutParams(MATCH, MATCH));
        latestLabel = ui.t("Back to latest messages", "返回最新消息");
        questionLabel = ui.t("Back to Question", "返回提问");
        planLabel = ui.t("Back to Plan Review", "返回计划审阅");
        latest = ui.icon("send", latestLabel, Color.WHITE, BLUE, this::jump);
        latest.setRotation(90);
        latest.setBackground(ui.ripple(BLUE, 24, 0, 0x20000000));
        latest.setElevation(ui.dp(4));
        latest.setTooltipText(latestLabel);
        LayoutParams place = new LayoutParams(ui.dp(48), ui.dp(48), Gravity.BOTTOM | Gravity.END);
        place.setMarginEnd(ui.dp(14));
        place.bottomMargin = ui.dp(10);
        addView(latest, place);
        latest.setVisibility(GONE);
        scroll.setOnScrollChangeListener((view, x, y, previousX, previousY) -> update());
    }

    ScrollView scroll() { return scroll; }

    boolean nearEnd() { return remaining() < followThreshold; }

    void question(View next, boolean follow) {
        request(next, follow, false);
    }

    void plan(View next, boolean follow) {
        request(next, follow, true);
    }

    private void request(View next, boolean follow, boolean plan) {
        if (question == next && this.plan == plan) return;
        question = next;
        this.plan = plan;
        followQuestion = next != null && follow;
        String label = next == null ? latestLabel : plan ? planLabel : questionLabel;
        latest.setContentDescription(label);
        latest.setTooltipText(label);
        requestLayout();
    }

    void earlierPage(long cursor, boolean auto) {
        earlierCursor = cursor;
        autoEarlier = auto && cursor > 0;
        if (autoEarlier && !initialLayoutChecked) requestLayout();
    }

    void checkShortPageAgain() {
        checkOnFocus = true;
        initialLayoutChecked = false;
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused && checkOnFocus && autoEarlier && earlierCursor != attemptedCursor) {
            initialLayoutChecked = false;
            requestLayout();
        }
    }

    void showLatest(boolean show) {
        if (showLatest == show) return;
        showLatest = show;
        update();
    }

    void readEarlier() {
        if (earlierCursor > 0 && isAttachedToWindow() && isShown()) loadEarlier.test(earlierCursor);
    }

    void restoreAfterChange(int previousY, boolean toEnd, View anchor, int oldTop) {
        if (pending == null || topOf(pending.anchor()) == -1
                || toEnd || anchor != null) {
            pending = new Restore(previousY, toEnd, anchor, oldTop);
        }
        requestLayout();
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            downX = event.getX();
            downY = event.getY();
            childOwnsTouch = false;
            trackingTouch = true;
        } else if (action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_CANCEL
                || action == MotionEvent.ACTION_UP) {
            trackingTouch = false;
        }
        int before = scroll.getScrollY();
        boolean handled = super.dispatchTouchEvent(event);
        if (trackingTouch && !childOwnsTouch && action == MotionEvent.ACTION_MOVE) {
            float dx = Math.abs(event.getX() - downX);
            float dy = event.getY() - downY;
            if (dx > touchSlop && dx >= Math.abs(dy)) trackingTouch = false;
            else if (dy > touchSlop && !nearEnd() && scroll.getHeight() > 0
                    && scroll.getScrollY() <= 2 * scroll.getHeight()
                    && (scroll.getScrollY() < before || before == 0)) maybeEarlier();
        }
        return handled;
    }

    @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        Restore next = pending;
        pending = null;
        int questionTop = followQuestion ? requestY() : -1;
        followQuestion = false;
        if (questionTop >= 0) {
            scroll.scrollTo(0, questionTop);
        } else if (next != null) {
            int anchorTop = topOf(next.anchor());
            int offset = anchorTop < 0 ? 0 : anchorTop - next.oldTop();
            scroll.scrollTo(0, next.toEnd() ? content.getHeight() : next.previousY() + offset);
        }
        update();
        if (!initialLayoutChecked && autoEarlier && content.getHeight() > 0 && scroll.getHeight() > 0) {
            initialLayoutChecked = true;
            if (content.getHeight() <= scroll.getHeight() + shortSlack) {
                long cursor = earlierCursor;
                post(() -> { if (cursor == earlierCursor) maybeEarlier(); });
            }
        }
    }

    private void jump() {
        int questionTop = requestY();
        if (pending != null) {
            followQuestion = questionTop >= 0;
            pending = new Restore(0, true, null, 0);
        }
        scroll.scrollTo(0, questionTop >= 0 ? questionTop : content.getHeight());
        update();
    }

    private int remaining() {
        return content.getHeight() - scroll.getScrollY() - scroll.getHeight();
    }

    private void update() {
        int questionTop = topOf(question);
        boolean away = questionTop >= 0
                ? plan ? questionTop + question.getHeight() > scroll.getScrollY() + scroll.getHeight()
                    : questionTop > scroll.getScrollY() + scroll.getHeight() - shortSlack
                : remaining() > buttonThreshold;
        latest.setVisibility(showLatest && away ? VISIBLE : GONE);
    }

    private int requestY() {
        int top = topOf(question);
        return !plan || top < 0 ? top : Math.max(top, top + question.getHeight() - scroll.getHeight());
    }

    int topOf(View child) {
        int top = 0;
        for (View cursor = child; cursor != null; ) {
            if (cursor == content) return top;
            top += cursor.getTop();
            cursor = cursor.getParent() instanceof View parent ? parent : null;
        }
        return -1;
    }

    private void maybeEarlier() {
        if (!autoEarlier || earlierCursor == attemptedCursor || !isAttachedToWindow() || !isShown()) return;
        long cursor = earlierCursor;
        if (loadEarlier.test(cursor)) attemptedCursor = cursor;
    }
}
