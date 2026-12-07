package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.TypedValue;
import android.view.ContextThemeWrapper;
import android.widget.TextView;

import static ai.hermesh.android.HermeshUi.*;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Verifies normal and native-dialog themes without changing the app's preferred appearance. */
final class ThemeParityInstrumentation {
    static void run(Instrumentation test, Activity activity) {
        onMain(test, () -> {
            checkTheme(activity, R.style.HermeshLightTheme, 0xfff9f9f9, Color.WHITE, 0xff3d5bff, 0xff2b45c6);
            checkTheme(activity, R.style.HermeshDarkTheme, Color.BLACK, 0xff1c1c1e, 0xff4a66ff, 0xffafbcff);
            systemTheme(activity, Configuration.UI_MODE_NIGHT_NO, 0xfff9f9f9, 0xff3d5bff);
            systemTheme(activity, Configuration.UI_MODE_NIGHT_YES, Color.BLACK, 0xff4a66ff);
        });
    }

    private static void systemTheme(Activity activity, int night, int page, int accent) {
        Configuration configuration = new Configuration(activity.getResources().getConfiguration());
        configuration.uiMode = configuration.uiMode & ~Configuration.UI_MODE_NIGHT_MASK | night;
        Context context = new ContextThemeWrapper(activity.createConfigurationContext(configuration), R.style.Theme_Hermesh);
        check(new HermeshUi(context).fill(BG) == page && attribute(context, android.R.attr.colorAccent) == accent,
                "system configuration resolves the same platform and app palettes");
    }

    private static void checkTheme(Activity activity, int theme, int page, int surface, int fill, int ink) {
        Context context = new ContextThemeWrapper(activity, theme);
        HermeshUi ui = new HermeshUi(context);
        check(ui.fill(BG) == page && ui.fill(SURFACE) == surface && ui.color(INK) != surface,
                "page and card are distinct neutral tones with readable ink");
        check(ui.color(BLUE) == fill && attribute(context, android.R.attr.colorAccent) == fill
                        && attribute(context, android.R.attr.colorBackground) == page,
                "app palette and native theme use the same page and exact brand blue");
        TextView primary = ui.action("Theme primary", true, () -> {});
        TextView secondary = ui.action("Theme secondary", false, () -> {});
        RippleDrawable ripple = (RippleDrawable) primary.getBackground();
        GradientDrawable background = (GradientDrawable) ripple.getDrawable(0);
        check(background.getColor().getDefaultColor() == fill && primary.getCurrentTextColor() == Color.WHITE
                        && secondary.getCurrentTextColor() == ink,
                "filled CTA and accent label use distinct colors");
        check(contrast(Color.WHITE, fill) >= 4.5 && contrast(ink, ui.fill(BLUE_LIGHT)) >= 4.5
                        && contrast(ui.color(MUTED), surface) >= 4.5,
                "buttons and secondary text meet text contrast");
        for (int[] semantic : new int[][]{{GREEN, GREEN_LIGHT}, {AMBER, AMBER_LIGHT}, {RED, RED_LIGHT}}) {
            check(contrast(ui.color(semantic[0]), ui.fill(semantic[1])) >= 4.5, "status text remains readable on its tint");
        }
        check(ui.color(0xfffafafa) == 0xfffafafa && ui.fill(0xfffafafa) == 0xfffafafa
                        && ui.fill(0xff09090b) == 0xff09090b,
                "fixed Ink welcome colors do not alias adaptive theme roles");

        AlertDialog dialog = new AlertDialog.Builder(context).setTitle("Theme fixture")
                .setMessage("Native dialog").setPositiveButton(android.R.string.ok, null).show();
        try {
            check(attribute(dialog.getContext(), android.R.attr.colorBackground) == surface
                            && attribute(dialog.getContext(), android.R.attr.colorControlActivated) == fill
                            && dialog.getButton(AlertDialog.BUTTON_POSITIVE).getCurrentTextColor() == ink,
                    "native dialog inherits the neutral card, brand control and readable action colors");
        } finally {
            dialog.dismiss();
        }
    }

    private static int attribute(Context context, int attr) {
        TypedValue value = new TypedValue();
        check(context.getTheme().resolveAttribute(attr, value, true), "missing theme attribute " + attr);
        return value.data;
    }

    private static double contrast(int a, int b) {
        double first = luminance(a), second = luminance(b);
        return (Math.max(first, second) + .05) / (Math.min(first, second) + .05);
    }

    private static double luminance(int argb) {
        return .2126 * linear(Color.red(argb)) + .7152 * linear(Color.green(argb)) + .0722 * linear(Color.blue(argb));
    }

    private static double linear(int channel) {
        double value = channel / 255.0;
        return value <= .04045 ? value / 12.92 : Math.pow((value + .055) / 1.055, 2.4);
    }

    private static void check(boolean ok, String issue) {
        if (!ok) throw new AssertionError("Theme parity: " + issue);
    }
}
