package ai.hermesh.android;

import android.view.Gravity;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import static ai.hermesh.android.HermeshUi.*;

/** Agent and Her emblems above a new-session form. The owning form controls the role. */
final class NewSessionRolePicker {
    private final LinearLayout row;

    NewSessionRolePicker(HermeshUi ui, boolean her, boolean showOther, Runnable chooseCoding, Runnable chooseHer) {
        row = ui.row();
        row.setGravity(Gravity.CENTER);
        row.setTag("presence");
        ui.pad(row, 0, 2, 0, 8);
        if (!showOther) {
            ui.add(row, role(ui, her, true, null), WRAP, WRAP);
            return;
        }
        if (!her) evenly(new View(row.getContext()));
        evenly(role(ui, false, !her, her ? chooseCoding : null));
        evenly(role(ui, true, her, her ? null : chooseHer));
        if (her) evenly(new View(row.getContext()));
    }

    View view() { return row; }

    private void evenly(View view) {
        row.addView(view, new LinearLayout.LayoutParams(0, WRAP, 1));
    }

    private static View role(HermeshUi ui, boolean her, boolean selected, Runnable choose) {
        String name = her ? "Her" : "Agent";
        LinearLayout button = ui.column();
        button.setGravity(Gravity.CENTER);
        button.setMinimumHeight(ui.dp(80));
        button.setTag(her ? "presence-her" : "presence-agent");
        button.setContentDescription(name);
        button.setSelected(selected);
        button.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        int color = selected ? BLUE_INK : MUTED;
        int fill = selected ? BLUE_LIGHT : LIGHT;
        View icon = ui.icon(her ? "her" : "computer", null, color, fill, null);
        icon.setBackground(ui.shape(fill, 32, selected ? 0 : FAINT));
        ui.add(button, icon, selected ? 54 : 38, selected ? 54 : 38);
        ui.space(button, 4);
        TextView text = ui.text(name, 13, color, selected);
        text.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        ui.add(button, text, WRAP, WRAP);
        if (choose != null) {
            button.setFocusable(true);
            button.setBackground(ui.ripple(BG, 14, 0, 0x153d5bff));
            button.setOnClickListener(view -> { if (view.isAttachedToWindow() && view.isShown()) choose.run(); });
        }
        button.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                if (choose != null || selected) info.setClassName(Button.class.getName());
            }
        });
        return button;
    }
}
