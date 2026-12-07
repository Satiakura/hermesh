package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

final class SessionPickerSearchTests {
    private SessionPickerSearchTests() {}

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        StartSessionDialog.Branches branches = new StartSessionDialog.Branches("main", "release",
                List.of("topic/Review-Spec", "held/feature", "hermesh/private"), List.of("held/feature"));
        List<SessionPickerSearch.Row<String>> rows = StartSessionDialog.branchSearchRows(ui, branches, false, "main");
        AtomicReference<AlertDialog> dialog = new AtomicReference<>();
        AtomicReference<String> picked = new AtomicReference<>();
        Runnable show = () -> dialog.set(SessionPickerSearch.show(activity, ui, ui.t("Branch", "分支"),
                SessionPickerSearch.Kind.BRANCH, rows, "main", picked::set));
        try {
            SessionModelInstrumentation.onMain(test, show);
            setQuery(test, dialog, " held/FEATURE ");
            SessionModelInstrumentation.onMain(test, () -> {
                ListView list = list(dialog);
                require(list.getCount() == 1 && !list.getAdapter().isEnabled(0),
                        "A filtered branch checked out elsewhere was selectable.");
                clickFirst(list);
                require(picked.get() == null && dialog.get().isShowing(), "The blocked branch left the picker.");
            });
            setQuery(test, dialog, "hermesh/private");
            SessionModelInstrumentation.onMain(test, () -> {
                require(list(dialog).getCount() == 0 && findText(content(dialog),
                        ui.t("No matching branches", "没有匹配的分支")),
                        "An excluded branch reappeared or the empty state was missing.");
            });
            setQuery(test, dialog, "");
            SessionModelInstrumentation.onMain(test, () -> {
                ListView list = list(dialog);
                require(list.getCount() == 5 && list.getCheckedItemPosition() == 1,
                        "Clearing search did not retain the current branch and original choices.");
                dialog.get().getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
            });
            test.waitForIdleSync();
            require(picked.get() == null && !dialog.get().isShowing(), "Cancelling selected a branch.");

            SessionModelInstrumentation.onMain(test, show);
            setQuery(test, dialog, " review-spec ");
            SessionModelInstrumentation.onMain(test, () -> {
                ListView list = list(dialog);
                require(list.getCount() == 1 && list.getAdapter().isEnabled(0),
                        "A case-insensitive branch filter did not expose exactly one row.");
                clickFirst(list);
            });
            require("topic/Review-Spec".equals(picked.get()), "The picker changed the raw Git branch name.");

            JSONObject provider = new JSONObject(Map.of("displayName", "Fixture Agent", "instanceId", "fixture-instance"));
            JSONObject first = new JSONObject(Map.of("name", "Fast Model", "shortName", "compact",
                    "slug", "vendor/Fast-v2", "description", "fixture-recital-secret"));
            JSONObject next = new JSONObject(Map.of("name", "Fast Model", "shortName", "accurate", "slug", "vendor/pro"));
            List<SessionPickerSearch.Row<JSONObject>> models = SessionPickerSearch.rows(List.of(first, next),
                    model -> model.optString("name"), model -> SessionPickerSearch.modelKeys(model, provider));
            AtomicReference<JSONObject> chosen = new AtomicReference<>();
            SessionModelInstrumentation.onMain(test, () -> dialog.set(SessionPickerSearch.show(activity, ui,
                    ui.t("Model", "模型"), SessionPickerSearch.Kind.MODEL, models, first, chosen::set)));
            setQuery(test, dialog, "fixture agent");
            SessionModelInstrumentation.onMain(test, () -> require(list(dialog).getCount() == 2,
                    "The provider display name should match its models."));
            setQuery(test, dialog, "fixture-recital-secret");
            SessionModelInstrumentation.onMain(test, () -> require(list(dialog).getCount() == 0,
                    "Search indexed an unrelated catalog field."));
            setQuery(test, dialog, " ACcuRATE ");
            SessionModelInstrumentation.onMain(test, () -> {
                ListView list = list(dialog);
                require(list.getCount() == 1, "Model short name did not distinguish duplicate display labels.");
                clickFirst(list);
            });
            require(chosen.get() == next, "Filtered selection lost the exact model catalog entry.");
        } finally {
            SessionModelInstrumentation.onMain(test, () -> {
                if (dialog.get() != null) dialog.get().dismiss();
            });
        }
    }

    private static void setQuery(Instrumentation test, AtomicReference<AlertDialog> dialog, String query) {
        SessionModelInstrumentation.onMain(test, () -> find(content(dialog), EditText.class).setText(query));
        test.waitForIdleSync();
    }

    private static View content(AtomicReference<AlertDialog> dialog) { return dialog.get().getWindow().getDecorView(); }
    private static ListView list(AtomicReference<AlertDialog> dialog) { return find(content(dialog), ListView.class); }

    private static void clickFirst(ListView list) {
        View row = list.getChildAt(0);
        require(row != null, "The expected picker row is not rendered.");
        list.performItemClick(row, 0, list.getItemIdAtPosition(0));
    }

    private static <T extends View> T find(View root, Class<T> type) {
        if (type.isInstance(root)) return type.cast(root);
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                T found = find(group.getChildAt(i), type);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static boolean findText(View view, String expected) {
        if (view.getVisibility() != View.VISIBLE) return false;
        if (view instanceof TextView text && expected.contentEquals(text.getText())) return true;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) if (findText(group.getChildAt(i), expected)) return true;
        }
        return false;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
