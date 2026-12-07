package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;

import android.content.Context;
import android.content.res.ColorStateList;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

/** The session hub owns the top-edge gesture; its scroll view still handles all other scrolling. */
final class SessionPullRefresh extends FrameLayout {
    private final ScrollView scroll;
    private final TextView prompt;
    private final ProgressBar progress;
    private final float slop;
    private final float threshold;
    private final String pullLabel;
    private final String releaseLabel;
    private final Runnable request;
    private float startX, startY;
    private boolean possible, dragging, refreshing;

    SessionPullRefresh(Context context, HermeshUi ui, View body, Runnable request) {
        super(context);
        this.request = request;
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
        threshold = ui.dp(64);
        pullLabel = ui.t("Pull to refresh", "下拉刷新");
        releaseLabel = ui.t("Release to refresh", "松开刷新");
        scroll = ui.scroll(body);
        addView(scroll, new LayoutParams(MATCH, MATCH));
        prompt = ui.pill(pullLabel, INK, LIGHT);
        prompt.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        LayoutParams hint = new LayoutParams(WRAP, WRAP, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        hint.topMargin = ui.dp(8);
        addView(prompt, hint);
        prompt.setVisibility(GONE);
        progress = new ProgressBar(context);
        progress.setIndeterminateTintList(ColorStateList.valueOf(ui.color(BLUE_INK)));
        progress.setContentDescription(ui.t("Refreshing Git status", "正在刷新 Git 状态"));
        LayoutParams indicator = new LayoutParams(ui.dp(36), ui.dp(36), Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        indicator.topMargin = ui.dp(8);
        addView(progress, indicator);
        progress.setVisibility(GONE);
    }

    ScrollView scroll() { return scroll; }

    void refresh() {
        if (refreshing) return;
        resetGesture();
        refreshing = true;
        progress.setVisibility(VISIBLE);
        request.run();
    }

    void finish() {
        refreshing = false;
        progress.setVisibility(GONE);
        resetGesture();
    }

    @Override public boolean onInterceptTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                resetGesture();
                possible = !refreshing && !scroll.canScrollVertically(-1);
                startX = event.getX();
                startY = event.getY();
            }
            case MotionEvent.ACTION_MOVE -> {
                if (!possible) break;
                float dx = Math.abs(event.getX() - startX);
                float dy = event.getY() - startY;
                if (dy < -slop || dx > slop && dx >= dy || scroll.canScrollVertically(-1)) {
                    resetGesture();
                } else if (dy > slop) {
                    dragging = true;
                    showPull(dy);
                    return true;
                }
            }
            case MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> resetGesture();
            default -> { }
        }
        return false;
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (!dragging) return super.onTouchEvent(event);
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_MOVE -> showPull(event.getY() - startY);
            case MotionEvent.ACTION_UP -> {
                if (event.getY() - startY >= threshold) refresh();
                else resetGesture();
            }
            case MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> resetGesture();
            default -> { }
        }
        return true;
    }

    private void showPull(float distance) {
        prompt.setText(distance >= threshold ? releaseLabel : pullLabel);
        prompt.setVisibility(distance > 0 ? VISIBLE : GONE);
    }

    private void resetGesture() {
        possible = dragging = false;
        prompt.setVisibility(GONE);
    }
}
