package ai.hermesh.android;

import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

final class OnboardingOtherWaysTests {
    private OnboardingOtherWaysTests() {}

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        AtomicReference<Dialog> shown = new AtomicReference<>();
        List<String> routed = new ArrayList<>();
        Function<String, Runnable> route = destination -> () -> {
            require(!shown.get().isShowing(), "A fallback opened before dismissing the sheet.");
            routed.add(destination);
        };
        OnboardingOtherWays.Actions actions = new OnboardingOtherWays.Actions(
                route.apply("install"), route.apply("profiles"), route.apply("join"),
                route.apply("server"), route.apply("appearance"));
        String more = ui.t("More options", "更多选项");
        String close = ui.t("Close", "关闭");
        String install = ui.t("Not installed on a computer yet", "还没在电脑上安装");
        String profiles = ui.t("Workspaces on this device", "此设备上的工作台");
        String join = ui.t("Join an existing workspace", "加入现有工作台");
        String server = ui.t("Use your own server…", "使用自己的服务器…");
        String appearance = ui.t("Appearance", "外观");
        String switchAccount = ui.t("Switch Hermesh account", "切换 Hermesh 账号");
        try {
            SessionModelInstrumentation.onMain(test, () -> {
                shown.set(OnboardingOtherWays.show(activity, ui, false, actions));
                Dialog sheet = shown.get();
                require(sheet != null && sheet.isShowing() && (sheet.getWindow().getAttributes().gravity
                        & Gravity.VERTICAL_GRAVITY_MASK) == Gravity.BOTTOM, "Expected a separate native sheet at the bottom.");
                for (String label : List.of(more, install, server, join, profiles, appearance)) {
                    require(find(sheet.getWindow().getDecorView(), label) != null, "Fresh onboarding lost option " + label);
                }
                click(sheet, close);
                require(!sheet.isShowing() && routed.isEmpty(), "Closing a sheet must not route.");

                for (String label : List.of(install, server, join, profiles, appearance)) {
                    shown.set(OnboardingOtherWays.show(activity, ui, false, actions));
                    click(shown.get(), label);
                }
                require(routed.equals(List.of("install", "server", "join", "profiles", "appearance")),
                        "Fresh onboarding did not activate each existing destination exactly once.");

                OnboardingOtherWays.Actions withoutJoin = new OnboardingOtherWays.Actions(
                        actions.install(), actions.workspaces(), null, actions.setupRelay(), actions.appearance());
                shown.set(OnboardingOtherWays.show(activity, ui, true, withoutJoin));
                View signedOut = shown.get().getWindow().getDecorView();
                require(find(signedOut, switchAccount) != null && find(signedOut, install) == null
                        && find(signedOut, profiles) == null && find(signedOut, join) == null,
                        "Signed-out sheet showed the fresh-account row or duplicate shortcuts.");
                require(find(signedOut, ui.t("Add another account to set up a self-hosted relay",
                        "添加其他账号后设置自托管中继")) != null, "Signed-out relay option did not explain its prerequisite.");
                click(shown.get(), switchAccount);
                require(routed.size() == 6 && "profiles".equals(routed.get(5)),
                        "Switch account must route through the workspace picker.");
            });
        } finally {
            SessionModelInstrumentation.onMain(test, () -> {
                if (shown.get() != null) shown.get().dismiss();
            });
        }
    }

    private static void click(Dialog sheet, String label) {
        View view = find(sheet.getWindow().getDecorView(), label);
        while (view != null && !view.isClickable() && view.getParent() instanceof View parent) view = parent;
        require(view != null && view.performClick(), "Could not activate " + label);
    }

    private static View find(View root, String label) {
        if (root instanceof TextView text && label.contentEquals(text.getText())) return root;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View result = find(group.getChildAt(i), label);
                if (result != null) return result;
            }
        }
        return null;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
