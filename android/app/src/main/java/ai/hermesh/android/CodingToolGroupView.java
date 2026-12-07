package ai.hermesh.android;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.LruCache;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.util.List;
import java.util.function.Supplier;

import static ai.hermesh.android.HermeshUi.*;

/** Compact transcript fold. The transcript owns group membership and which groups are open. */
@SuppressLint("ViewConstructor") // Constructed solely by the native transcript renderer.
final class CodingToolGroupView extends FrameLayout {
    record Step(String id, String revision, Supplier<View> row) {}
    private record Key(String id, String revision) {}
    private record Anchor(String id, int top) {}

    private final TextView summary;
    private final Caret caret;
    private final Drawable runningDot;
    private final int quietInk, activeInk;
    private final FrameLayout card;
    private final StepList list;
    private final View topFade, bottomFade, latest;
    private final String expandedLabel, collapsedLabel, runningLabel;
    private final BaseAdapter adapter = new StepAdapter();
    private final LruCache<Key, View> rowViews = new LruCache<>(24);
    private List<Step> steps = List.of();
    private Runnable toggleExpanded;
    private Anchor detachedAnchor, pendingAnchor;
    private int viewportVersion;
    private boolean expanded, running, following, moving, pinEnd, pausedForDetail;

    CodingToolGroupView(Context context, HermeshUi ui) {
        super(context);
        LinearLayout content = ui.column();
        addView(content, new LayoutParams(MATCH, WRAP));
        summary = ui.text("", 14, MUTED, false);
        summary.setTag("tool-steps-summary");
        summary.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        summary.setMinHeight(ui.dp(48));
        summary.setFocusable(true);
        ui.limit(summary, 1);
        ui.pad(summary, 6, 3, 6, 3);
        summary.setBackground(ui.ripple(BG, 10, 0, 0x153d5bff));
        quietInk = ui.color(MUTED);
        activeInk = ui.color(BLUE_INK);
        caret = new Caret(quietInk);
        caret.setBounds(0, 0, ui.dp(12), ui.dp(12));
        runningDot = ui.shape(BLUE_INK, 3, 0);
        runningDot.setBounds(0, 0, ui.dp(6), ui.dp(6));
        summary.setCompoundDrawablesRelative(null, null, caret, null);
        summary.setCompoundDrawablePadding(ui.dp(6));
        summary.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(Button.class.getName());
            }
        });
        summary.setOnClickListener(view -> { if (toggleExpanded != null) toggleExpanded.run(); });
        ui.add(content, summary, WRAP, WRAP);

        card = new FrameLayout(context);
        card.setBackground(ui.shape(SURFACE, 10, 0));
        card.setForeground(ui.shape(Color.TRANSPARENT, 10, FAINT));
        card.setClipToOutline(true);
        card.setVisibility(GONE);
        ui.add(content, card, MATCH, WRAP);
        list = new StepList(context, ui.dp(238 * Math.max(1f, context.getResources().getConfiguration().fontScale)));
        list.setTag("tool-steps");
        list.setNestedScrollingEnabled(true);
        list.setStackFromBottom(true);
        list.setItemsCanFocus(true);
        list.setDescendantFocusability(FOCUS_AFTER_DESCENDANTS);
        list.setDivider(new ColorDrawable(ui.color(FAINT)));
        list.setDividerHeight(ui.dp(1));
        list.setSelector(new ColorDrawable(Color.TRANSPARENT));
        list.setCacheColorHint(Color.TRANSPARENT);
        list.setOverScrollMode(OVER_SCROLL_NEVER);
        list.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override public void onScrollStateChanged(AbsListView view, int state) {
                moving = state != SCROLL_STATE_IDLE;
                if (moving) {
                    pausedForDetail = false;
                    if (list.canScrollList(1)) following = false;
                }
                updateHints();
            }
            @Override public void onScroll(AbsListView view, int first, int visible, int total) { updateHints(); }
        });
        card.addView(list, new LayoutParams(MATCH, WRAP));
        topFade = fade(context, ui, Gravity.TOP, 20);
        bottomFade = fade(context, ui, Gravity.BOTTOM, 26);
        String latestLabel = ui.t("Back to the Bottom", "回到底部");
        latest = ui.icon("send", latestLabel, BLUE_INK, SURFACE, this::newest);
        latest.setTag("steps-to-end");
        latest.setRotation(90);
        latest.setBackground(ui.ripple(SURFACE, 24, FAINT, 0x153d5bff));
        latest.setTooltipText(latestLabel);
        LayoutParams place = new LayoutParams(ui.dp(48), ui.dp(48), Gravity.BOTTOM | Gravity.END);
        place.setMarginEnd(ui.dp(7));
        place.bottomMargin = ui.dp(7);
        card.addView(latest, place);
        latest.setVisibility(GONE);
        expandedLabel = ui.t("Expanded", "已展开");
        collapsedLabel = ui.t("Collapsed", "已收起");
        runningLabel = ui.t("In progress", "进行中");
        summary.setStateDescription(collapsedLabel);
    }

    void bind(String text, boolean running, boolean expanded, List<Step> steps, Runnable toggleExpanded) {
        boolean wasExpanded = this.expanded;
        boolean changed = !sameRows(this.steps, steps);
        Anchor anchor = wasExpanded && changed ? (detachedAnchor != null ? detachedAnchor : anchor()) : null;
        boolean activityChanged = this.running != running;
        this.running = running;
        this.expanded = expanded;
        this.steps = List.copyOf(steps);
        this.toggleExpanded = toggleExpanded;
        boolean textChanged = !text.contentEquals(summary.getText());
        if (textChanged) summary.setText(text);
        if (activityChanged) {
            summary.setTextColor(running ? activeInk : quietInk);
            summary.setCompoundDrawablesRelative(running ? runningDot : null, null, caret, null);
        }
        if (textChanged || activityChanged) summary.setContentDescription(running ? text + " · " + runningLabel : null);
        if (expanded != wasExpanded) {
            caret.open = expanded;
            caret.invalidateSelf();
            summary.setStateDescription(expanded ? expandedLabel : collapsedLabel);
            card.setVisibility(expanded ? VISIBLE : GONE);
        }
        if (!expanded) {
            if (wasExpanded) {
                moving = pinEnd = false;
                detachedAnchor = null;
                clearRestore();
                list.setAdapter(null);
                rowViews.evictAll();
            }
            return;
        }
        if (!wasExpanded) {
            list.setAdapter(adapter);
            newest();
        } else if (changed) {
            adapter.notifyDataSetChanged();
            if (pinEnd || running && following) newest();
            else restore(anchor);
        }
        updateHints();
    }

    void reveal(String stepId) {
        if (!expanded) return;
        int index = position(stepId);
        if (index < 0) return;
        following = moving = pinEnd = false;
        pausedForDetail = true;
        clearRestore();
        list.setSelectionFromTop(index, 0);
        updateHints();
    }

    private static boolean sameRows(List<Step> first, List<Step> second) {
        if (first.size() != second.size()) return false;
        for (int i = 0; i < first.size(); i++) {
            Step a = first.get(i), b = second.get(i);
            if (!a.id().equals(b.id()) || !a.revision().equals(b.revision())) return false;
        }
        return true;
    }

    private Anchor anchor() {
        int index = list.getFirstVisiblePosition();
        View first = list.getChildAt(0);
        return first != null && index >= 0 && index < steps.size()
                ? new Anchor(steps.get(index).id(), first.getTop() - list.getPaddingTop()) : null;
    }

    void preserveViewport() {
        if (expanded && (!running || !following) && !pinEnd && detachedAnchor == null) detachedAnchor = anchor();
    }

    @Override protected void onDetachedFromWindow() {
        preserveViewport();
        moving = false;
        super.onDetachedFromWindow();
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        Anchor saved = detachedAnchor;
        detachedAnchor = null;
        if (expanded && (!running || !following) && !pinEnd) restore(saved);
    }

    private void restore(Anchor saved) {
        if (saved == null) return;
        viewportVersion++;
        pendingAnchor = saved;
        list.requestLayout();
    }

    private void clearRestore() {
        viewportVersion++;
        pendingAnchor = null;
    }

    private int position(String id) {
        for (int i = 0; i < steps.size(); i++) if (id.equals(steps.get(i).id())) return i;
        return -1;
    }

    private void newest() {
        if (steps.isEmpty()) return;
        following = pinEnd = true;
        moving = pausedForDetail = false;
        clearRestore();
        list.setSelection(steps.size() - 1);
        list.requestLayout();
        updateHints();
    }

    private void updateHints() {
        if (latest == null || !expanded) return;
        boolean above = list.getChildCount() > 0 && list.canScrollList(-1);
        boolean below = list.getChildCount() > 0 && list.canScrollList(1);
        if (!pinEnd) {
            if (!below && list.getChildCount() > 0 && !pausedForDetail) following = true;
            else if (below && moving) following = false;
        }
        topFade.setVisibility(above ? VISIBLE : GONE);
        bottomFade.setVisibility(below ? VISIBLE : GONE);
        latest.setVisibility(running && !following && below ? VISIBLE : GONE);
    }

    private View fade(Context context, HermeshUi ui, int gravity, int height) {
        View edge = new View(context);
        int surface = ui.fill(SURFACE);
        edge.setBackground(new GradientDrawable(gravity == Gravity.TOP ? GradientDrawable.Orientation.TOP_BOTTOM
                : GradientDrawable.Orientation.BOTTOM_TOP, new int[] {surface, surface & 0x00ffffff}));
        edge.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        edge.setVisibility(GONE);
        card.addView(edge, new LayoutParams(MATCH, ui.dp(height), gravity));
        return edge;
    }

    private final class StepAdapter extends BaseAdapter {
        @Override public int getCount() { return steps.size(); }
        @Override public Step getItem(int position) { return steps.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override public View getView(int position, View convertView, ViewGroup parent) {
            StepRow hold = convertView instanceof StepRow recycled ? recycled : new StepRow(parent.getContext());
            Step step = getItem(position);
            Key key = new Key(step.id(), step.revision());
            if (key.equals(hold.key)) return hold;
            hold.removeAllViews();
            View view = rowViews.get(key);
            if (view == null) {
                view = step.row().get();
                if (view != null) rowViews.put(key, view);
            }
            if (view != null) {
                if (view.getParent() instanceof ViewGroup previous) {
                    previous.removeView(view);
                    if (previous instanceof StepRow previousRow) previousRow.key = null;
                }
                hold.addView(view, new LayoutParams(MATCH, WRAP));
            }
            hold.key = key;
            return hold;
        }
    }

    private static final class StepRow extends FrameLayout {
        Key key;

        StepRow(Context context) { super(context); }
    }

    @SuppressLint("ViewConstructor")
    private final class StepList extends ListView {
        private final int cap, slop;
        private float downX, downY;

        StepList(Context context, int cap) {
            super(context);
            this.cap = cap;
            slop = ViewConfiguration.get(context).getScaledTouchSlop();
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int limit = MeasureSpec.getMode(heightSpec) == MeasureSpec.UNSPECIFIED
                    ? cap : Math.min(cap, MeasureSpec.getSize(heightSpec));
            super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST));
        }

        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            super.onLayout(changed, l, t, r, b);
            Anchor saved = pendingAnchor;
            if (saved != null) {
                pendingAnchor = null;
                int version = viewportVersion;
                // The platform reconciles positions on the first layout after reattaching the adapter.
                // Restore after it has seen the new data, using the old visible step's identity.
                post(() -> {
                    if (!expanded || version != viewportVersion || !isAttachedToWindow()) return;
                    int index = position(saved.id());
                    if (index < 0 || saved.equals(anchor())) return;
                    View visible = getChildAt(index - getFirstVisiblePosition());
                    if (visible != null) {
                        scrollListBy(visible.getTop() - getPaddingTop() - saved.top());
                    } else {
                        setSelectionFromTop(index, saved.top());
                    }
                });
            }
            if (pinEnd && getChildCount() > 0) {
                pinEnd = false;
                if (getLastVisiblePosition() == steps.size() - 1) {
                    int overhang = getChildAt(getChildCount() - 1).getBottom() - getHeight() + getPaddingBottom();
                    if (overhang > 0 && overhang < getHeight()) scrollListBy(overhang);
                    else if (overhang > 0) {
                        String end = steps.get(steps.size() - 1).id();
                        post(() -> bottomOfLongStep(end));
                    }
                }
            }
            updateHints();
        }

        private void bottomOfLongStep(String end) {
            int index = steps.size() - 1;
            if (!expanded || !following || index < 0 || !end.equals(steps.get(index).id())
                    || getLastVisiblePosition() != index || getChildCount() == 0) return;
            int height = getChildAt(getChildCount() - 1).getHeight();
            setSelectionFromTop(index, getHeight() - getPaddingTop() - getPaddingBottom() - height);
        }

        @Override public boolean dispatchTouchEvent(MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    clearRestore();
                    downX = event.getX();
                    downY = event.getY();
                    getParent().requestDisallowInterceptTouchEvent(canScrollList(-1) || canScrollList(1));
                }
                case MotionEvent.ACTION_MOVE -> {
                    float dy = event.getY() - downY, dx = Math.abs(event.getX() - downX);
                    if (Math.abs(dy) > slop && Math.abs(dy) > dx) {
                        boolean canScroll = canScrollList(dy > 0 ? -1 : 1);
                        if (canScroll) {
                            pausedForDetail = false;
                            if (dy > 0) following = pinEnd = false;
                        }
                        getParent().requestDisallowInterceptTouchEvent(canScroll);
                    }
                }
                default -> { }
            }
            return super.dispatchTouchEvent(event);
        }

        @Override public boolean onInterceptTouchEvent(MotionEvent event) {
            float dx = Math.abs(event.getX() - downX);
            if (event.getActionMasked() == MotionEvent.ACTION_MOVE && dx > slop
                    && dx > Math.abs(event.getY() - downY)) return false;
            return super.onInterceptTouchEvent(event);
        }

        @Override public boolean performAccessibilityAction(int action, Bundle arguments) {
            if (action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    || action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) {
                clearRestore();
                pausedForDetail = false;
            }
            if (action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) following = pinEnd = false;
            return super.performAccessibilityAction(action, arguments);
        }

        @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_PAGE_UP
                    || keyCode == KeyEvent.KEYCODE_MOVE_HOME) following = pinEnd = false;
            return super.onKeyDown(keyCode, event);
        }

        @Override public boolean onGenericMotionEvent(MotionEvent event) {
            if (event.getActionMasked() == MotionEvent.ACTION_SCROLL && event.getAxisValue(MotionEvent.AXIS_VSCROLL) > 0)
                following = pinEnd = false;
            return super.onGenericMotionEvent(event);
        }
    }

    private static final class Caret extends Drawable {
        private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        boolean open;

        Caret(int color) {
            ink.setColor(color);
            ink.setStyle(Paint.Style.STROKE);
            ink.setStrokeCap(Paint.Cap.ROUND);
            ink.setStrokeJoin(Paint.Join.ROUND);
        }

        @Override public void draw(Canvas canvas) {
            float x = getBounds().exactCenterX(), y = getBounds().exactCenterY(), unit = getBounds().width() / 12f;
            ink.setStrokeWidth(1.4f * unit);
            path.reset();
            if (open) {
                path.moveTo(x - 3.5f * unit, y - 2 * unit);
                path.lineTo(x, y + 1.5f * unit);
                path.lineTo(x + 3.5f * unit, y - 2 * unit);
            } else {
                path.moveTo(x - 2 * unit, y - 3.5f * unit);
                path.lineTo(x + 1.5f * unit, y);
                path.lineTo(x - 2 * unit, y + 3.5f * unit);
            }
            canvas.drawPath(path, ink);
        }

        @Override public void setAlpha(int alpha) { ink.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter filter) { ink.setColorFilter(filter); }
        @SuppressWarnings("deprecation")
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
