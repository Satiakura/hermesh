package ai.hermesh.android;

import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;

/** Keeps one conversation mounted while the session list appears on wide windows. */
final class AdaptiveSessionLayout extends LinearLayout {
    static final int EXPANDED_DP = 840;
    private final View list, divider, detail;
    private final boolean selected;
    private final float density;
    private boolean expanded;
    private Runnable changed;

    AdaptiveSessionLayout(Context context, View list, View detail, boolean selected) {
        super(context);
        this.list = list;
        this.detail = detail;
        this.selected = selected;
        density = getResources().getDisplayMetrics().density;
        setOrientation(HORIZONTAL);
        divider = new View(context);
        divider.setBackgroundColor(new HermeshUi(context).fill(HermeshUi.FAINT));
        divider.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        addView(list, flex());
        addView(divider, new LayoutParams(Math.max(1, dp(1)), LayoutParams.MATCH_PARENT));
        addView(detail, flex());
        applyMode(false, 0);
    }

    void onExpandedChanged(Runnable changed) { this.changed = changed; }

    boolean isExpanded() { return expanded; }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        boolean wide = MeasureSpec.getMode(widthSpec) != MeasureSpec.UNSPECIFIED && width >= dp(EXPANDED_DP);
        int side = wide ? Math.max(dp(300), Math.min(dp(386), width / 3)) : 0;
        boolean resized = wide != expanded;
        if (resized || ((LayoutParams) list.getLayoutParams()).width != side) applyMode(wide, side);
        super.onMeasure(widthSpec, heightSpec);
        if (resized && changed != null) post(changed);
    }

    private void applyMode(boolean wide, int leftWidth) {
        expanded = wide;
        LayoutParams left = (LayoutParams) list.getLayoutParams();
        left.width = leftWidth;
        left.weight = wide ? 0f : 1f;
        list.setVisibility(wide || !selected ? VISIBLE : GONE);
        divider.setVisibility(wide ? VISIBLE : GONE);
        detail.setVisibility(wide || selected ? VISIBLE : GONE);
    }

    private int dp(int dp) { return Math.round(dp * density); }

    private static LayoutParams flex() { return new LayoutParams(0, LayoutParams.MATCH_PARENT, 1f); }
}
