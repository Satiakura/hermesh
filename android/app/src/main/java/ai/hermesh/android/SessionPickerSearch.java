package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;

/** Searches the current picker rows without changing the catalog or the form. */
final class SessionPickerSearch {
    enum Kind { BRANCH, MODEL }

    record Group(String id, String label) {}

    record Row<T>(T value, String label, List<String> keys, boolean enabled, Group group) {
        Row(T value, String label, List<String> keys, boolean enabled) {
            this(value, label, keys, enabled, null);
        }
        @Override public String toString() { return label; }
    }

    private SessionPickerSearch() {}

    static <T> List<Row<T>> rows(List<T> values, Function<T, String> name, Function<T, List<String>> keys) {
        List<Row<T>> rows = new ArrayList<>();
        for (T value : values) rows.add(new Row<>(value, name.apply(value), keys.apply(value), true));
        return rows;
    }

    static List<String> agentKeys(JSONObject provider) {
        return List.of(provider.optString("displayName"), provider.optString("instanceId"));
    }

    static List<String> modelKeys(JSONObject model, JSONObject provider) {
        return List.of(model.optString("name"), model.optString("shortName"), model.optString("slug"),
                provider.optString("displayName"));
    }

    static <T> AlertDialog show(Activity activity, HermeshUi ui, String title, Kind kind,
                                List<Row<T>> choices, T current, Consumer<T> picked) {
        boolean branches = kind == Kind.BRANCH;
        LinearLayout body = ui.column();
        body.setFocusableInTouchMode(true);
        ui.pad(body, 20, 4, 20, 8);
        EditText query = ui.input(branches ? ui.t("Search branches", "搜索分支")
                : ui.t("Search models or agents", "搜索模型或代理"), false);
        query.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        query.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        query.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        ui.add(body, query, HermeshUi.MATCH, HermeshUi.WRAP);
        ui.space(body, 6);

        ListView list = new ListView(activity);
        list.setChoiceMode(ListView.CHOICE_MODE_SINGLE);
        TextView empty = ui.text(branches ? ui.t("No matching branches", "没有匹配的分支")
                : ui.t("No matching models or agents", "没有匹配的模型或代理"), 14, HermeshUi.MUTED, false);
        empty.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.pad(empty, 12, 14, 12, 0);
        FrameLayout results = new FrameLayout(activity);
        results.addView(list, new FrameLayout.LayoutParams(HermeshUi.MATCH, HermeshUi.MATCH));
        results.addView(empty, new FrameLayout.LayoutParams(HermeshUi.MATCH, HermeshUi.WRAP));
        int height = Math.max(108, Math.min(300, activity.getResources().getConfiguration().screenHeightDp / 3));
        ui.add(body, results, HermeshUi.MATCH, height);

        ArrayAdapter<Row<T>> adapter = new ArrayAdapter<>(activity, android.R.layout.simple_list_item_single_choice,
                new ArrayList<>()) {
            @Override public int getViewTypeCount() { return 2; }
            @Override public int getItemViewType(int position) {
                Row<T> row = getItem(position);
                return row != null && row.group() != null && row.value() == null ? 1 : 0;
            }
            @Override public boolean areAllItemsEnabled() { return false; }
            @Override public boolean isEnabled(int position) {
                Row<T> row = getItem(position);
                return row != null && row.enabled();
            }
            @Override public View getView(int position, View convertView, ViewGroup parent) {
                if (getItemViewType(position) == 1) {
                    TextView heading = convertView instanceof TextView text
                            ? text : ui.text("", 13, HermeshUi.MUTED, true);
                    heading.setText(getItem(position).label());
                    heading.setAccessibilityHeading(true);
                    ui.pad(heading, 12, 10, 12, 4);
                    return heading;
                }
                View row = super.getView(position, convertView, parent);
                row.setEnabled(isEnabled(position));
                return row;
            }
        };
        list.setAdapter(adapter);
        list.setEmptyView(empty);
        Consumer<String> filter = input -> {
            String term = input.trim().toLowerCase(Locale.ROOT);
            adapter.setNotifyOnChange(false);
            adapter.clear();
            list.clearChoices();
            int checked = -1;
            Group previous = null;
            for (Row<T> row : choices) {
                if (!term.isEmpty() && row.keys().stream()
                        .noneMatch(key -> key.toLowerCase(Locale.ROOT).contains(term))) continue;
                Group group = row.group();
                if (group != null && !group.equals(previous)) {
                    adapter.add(new Row<>(null, group.label(), List.of(), false, group));
                }
                previous = group;
                if (Objects.equals(row.value(), current)) checked = adapter.getCount();
                adapter.add(row);
            }
            adapter.notifyDataSetChanged();
            if (checked >= 0) list.setItemChecked(checked, true);
            list.setSelection(0);
        };
        query.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) {
                filter.accept(text.toString());
            }
            @Override public void afterTextChanged(Editable text) {}
        });
        filter.accept("");

        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(title).setView(body)
                .setNegativeButton(android.R.string.cancel, null).create();
        list.setOnItemClickListener((parent, view, position, id) -> {
            Row<T> row = adapter.getItem(position);
            if (row == null || !row.enabled() || !dialog.isShowing()) return;
            dialog.dismiss();
            picked.accept(row.value());
        });
        dialog.show();
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        body.requestFocus();
        return dialog;
    }
}
