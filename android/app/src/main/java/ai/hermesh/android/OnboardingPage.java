package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;

import android.app.Activity;
import android.view.WindowInsets;
import android.widget.LinearLayout;

final class OnboardingPage {
    private OnboardingPage() {}

    static LinearLayout mount(Activity activity, HermeshUi ui, String title) {
        return mount(activity, ui, title, null);
    }

    static LinearLayout mount(Activity activity, HermeshUi ui, String title, Runnable menu) {
        activity.getWindow().setDecorFitsSystemWindows(false);
        LinearLayout root = ui.column();
        root.setBackgroundColor(ui.fill(BG));
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets safe = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return WindowInsets.CONSUMED;
        });
        LinearLayout header = ui.row();
        ui.pad(header, 18, 8, 18, 10);
        ui.add(header, menu == null ? ui.icon("back", ui.t("Back", "返回"), INK, SURFACE, activity::finish)
                : ui.icon("sidebar", ui.t("Open menu", "打开菜单"), INK, SURFACE, menu), 48, 48);
        ui.space(header, 12);
        ui.flex(header, ui.title(title, 20));
        ui.add(root, header, MATCH, WRAP);
        activity.setContentView(root);
        Appearance.systemBars(activity);
        root.requestApplyInsets();
        return root;
    }
}
