package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.res.Configuration;
import android.util.TypedValue;
import android.view.WindowInsetsController;

import java.util.function.Consumer;

/** Local theme preference; the demo uses its own Activity state. */
final class Appearance {
    private static final String PREFERENCES = "appearance";
    private static final String MODE = "mode";

    enum Mode {
        SYSTEM, LIGHT, DARK;

        String title(HermeshUi ui) {
            return switch (this) {
                case SYSTEM -> ui.t("System", "跟随系统");
                case LIGHT -> ui.t("Light", "浅色");
                case DARK -> ui.t("Dark", "深色");
            };
        }
    }

    private Appearance() {}

    static Mode read(String value) {
        for (Mode mode : Mode.values()) if (mode.name().equals(value)) return mode;
        return Mode.SYSTEM;
    }

    static Mode saved(Context context) {
        return read(context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getString(MODE, ""));
    }

    static void set(Context context, Mode mode) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().putString(MODE, mode.name()).apply();
    }

    static void apply(Activity activity, Mode mode) {
        if (mode != Mode.SYSTEM) {
            activity.setTheme(mode == Mode.DARK ? R.style.HermeshDarkTheme : R.style.HermeshLightTheme);
        }
    }

    static boolean dark(Context context) {
        TypedValue value = new TypedValue();
        if (context.getTheme().resolveAttribute(R.attr.hermeshDark, value, true)) return value.data != 0;
        return (context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
    }

    static void systemBars(Activity activity) {
        systemBars(activity, false);
    }

    static void systemBars(Activity activity, boolean ink) {
        int lightBars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        WindowInsetsController controller = activity.getWindow().getDecorView().getWindowInsetsController();
        if (controller != null) controller.setSystemBarsAppearance(ink || dark(activity) ? 0 : lightBars, lightBars);
    }

    static void show(Activity activity, HermeshUi ui, Mode current, Consumer<Mode> selected) {
        Mode[] modes = Mode.values();
        CharSequence[] labels = new CharSequence[modes.length];
        for (int i = 0; i < modes.length; i++) labels[i] = modes[i].title(ui);
        new AlertDialog.Builder(activity)
                .setTitle(ui.t("Appearance", "外观"))
                .setSingleChoiceItems(labels, current.ordinal(), (dialog, index) -> {
                    dialog.dismiss();
                    if (modes[index] != current) selected.accept(modes[index]);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }
}
