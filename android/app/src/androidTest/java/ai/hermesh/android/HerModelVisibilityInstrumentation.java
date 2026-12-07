package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.SearchView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static ai.hermesh.android.SessionModelInstrumentation.click;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Drives the actual dialogs over a local fixture, without changing any real Her machine. */
final class HerModelVisibilityInstrumentation {
    private static final String REF = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String OTHER = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String PROVIDER = "Model visibility fixture";
    private static final String MODEL = "Optional fixture model";

    private record Change(String ref, boolean expected, boolean shown, HerService.SettingsResult result) {}

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        String page = ui.t("Model providers", "模型服务");
        String done = ui.t("Done", "完成");
        String cancel = activity.getString(android.R.string.cancel);
        String hide = ui.t("Hide in model menu", "从模型菜单隐藏");
        String show = ui.t("Show in model menu", "在模型菜单中显示");
        String hideTitle = ui.t("Hide this model?", "隐藏此模型？");
        String showTitle = ui.t("Show this model?", "显示此模型？");
        String visible = MODEL + "\n" + ui.t("Available · Shown in menu", "可用 · 在模型菜单中显示");
        String hidden = MODEL + "\n" + ui.t("Available · Hidden from menu", "可用 · 已从菜单隐藏");
        String success = ui.t("Model menu visibility saved.", "已保存模型菜单显示设置。");
        String failure = ui.t("Could not confirm the change. Check the current model menu status before trying again.",
                "无法确认更改。重试前请检查当前模型菜单状态。");
        AtomicReference<JSONObject> response = new AtomicReference<>(catalog(true));
        AtomicInteger reads = new AtomicInteger(), changed = new AtomicInteger();
        List<Change> writes = new ArrayList<>();
        AtomicReference<HerModelProviders> fixture = new AtomicReference<>();
        onMain(test, () -> fixture.set(new HerModelProviders(activity, ui, "Her fixture computer",
                true, true, false, result -> {
                    reads.incrementAndGet();
                    result.complete(response.get(), null);
                }, (ref, expected, shown, result) -> writes.add(new Change(ref, expected, shown, result)),
                changed::incrementAndGet)));
        HerModelProviders panel = fixture.get();
        try {
            onMain(test, panel::show);
            click(test, page, PROVIDER);
            see(test, PROVIDER, visible);
            absent(test, PROVIDER, visible + "\n" + hide);
            check(writes.isEmpty(), "An unsupported host exposed a mutation.");
            click(test, PROVIDER, done);

            onMain(test, () -> panel.update(true, true, true));
            click(test, page, PROVIDER);
            see(test, PROVIDER, visible + "\n" + hide);
            String fixed = "Default fixture model\n"
                    + ui.t("Available · Shown in menu · Environment default", "可用 · 在模型菜单中显示 · 环境默认");
            see(test, PROVIDER, fixed);
            absent(test, PROVIDER, fixed + "\n" + hide);
            search(test, "  oPtIoNaL  ");
            see(test, PROVIDER, visible + "\n" + hide);
            absent(test, PROVIDER, fixed);
            search(test, "no matching entry");
            see(test, PROVIDER, ui.t("No matching models.", "没有匹配的模型。"));
            absent(test, PROVIDER, visible + "\n" + hide);
            search(test, "");
            see(test, PROVIDER, fixed);
            click(test, PROVIDER, visible + "\n" + hide);
            see(test, hideTitle, MODEL + " · Her fixture computer\n\n" + ui.t(
                    "This changes Her’s model menu on this computer and can affect automatic model choices for new conversations. It does not change the model in the current conversation.",
                    "这会更改此电脑上的 Her 模型菜单，并可能影响新对话的自动模型选择。当前对话的模型不会更改。"));
            press(test, hideTitle, cancel, android.R.id.button2);
            check(writes.isEmpty(), "Cancelling visibility confirmation still submitted.");

            click(test, PROVIDER, visible + "\n" + hide);
            see(test, hideTitle, hide);
            onMain(test, () -> panel.update(false, true, true));
            see(test, page, ui.t("Connect to this computer to read its model providers.", "连接这台电脑后可查看模型服务。"));
            absent(test, page, hide);
            check(writes.isEmpty(), "The offline transition submitted a stale confirmation.");
            onMain(test, () -> panel.update(true, true, true));
            click(test, page, PROVIDER);
            see(test, PROVIDER, visible + "\n" + hide);
            search(test, "optional");
            click(test, PROVIDER, visible + "\n" + hide);
            press(test, hideTitle, hide, android.R.id.button1);
            see(test, page, ui.t("Saving model menu visibility…", "正在保存模型菜单显示设置…"));
            check(writes.size() == 1 && REF.equals(writes.get(0).ref())
                    && writes.get(0).expected() && !writes.get(0).shown() && changed.get() == 0,
                    "The model changed optimistically or an incorrect row/state was written.");
            int readsBeforeReceipt = reads.get();
            response.set(catalog(false));
            onMain(test, () -> writes.get(0).result().complete(new JSONObject(Map.of("visibilityRef", REF, "shown", false)), null));
            see(test, PROVIDER, success);
            see(test, PROVIDER, hidden + "\n" + show);
            absent(test, PROVIDER, fixed);
            check(changed.get() == 1 && reads.get() == readsBeforeReceipt + 1,
                    "The confirmed receipt did not refresh both catalogs.");

            click(test, PROVIDER, hidden + "\n" + show);
            press(test, showTitle, show, android.R.id.button1);
            see(test, page, ui.t("Saving model menu visibility…", "正在保存模型菜单显示设置…"));
            check(writes.size() == 2 && !writes.get(1).expected() && writes.get(1).shown(),
                    "Showing used an incorrect precondition.");
            onMain(test, () -> writes.get(1).result().complete(new JSONObject(Map.of("visibilityRef", OTHER, "shown", true)), null));
            see(test, PROVIDER, failure);
            see(test, PROVIDER, hidden + "\n" + show);
            check(changed.get() == 1, "A receipt for another reference was treated as a successful update.");
        } finally {
            onMain(test, panel::dismiss);
        }
    }

    private static JSONObject catalog(boolean shown) {
        JSONArray models = new JSONArray()
                .put(new JSONObject(Map.of("name", "Default fixture model", "available", true, "shown", true,
                        "default", true, "visibilityRef", OTHER)))
                .put(new JSONObject(Map.of("name", MODEL, "available", true, "shown", shown, "visibilityRef", REF)));
        JSONObject provider = new JSONObject(Map.of("name", PROVIDER, "credential", "stored", "models", models,
                "shown", shown ? 2 : 1, "total", 2));
        return new JSONObject(Map.of("subscription", "connected", "providers", new JSONArray().put(provider)));
    }

    private static void see(Instrumentation test, String title, String label) {
        long deadline = SystemClock.uptimeMillis() + 4_000;
        while (!hasText(test, title, label)) {
            if (SystemClock.uptimeMillis() >= deadline) {
                List<String> visible = new ArrayList<>();
                onMain(test, () -> WindowInspector.getGlobalWindowViews().stream()
                        .filter(View::hasWindowFocus).filter(window -> hasText(window, title))
                        .forEach(window -> labels(window, visible)));
                throw new AssertionError("Her model visibility: Could not see “" + label + "” in “" + title
                        + "”. Visible fixture controls: " + visible);
            }
            SystemClock.sleep(35);
        }
    }

    private static void press(Instrumentation test, String title, String label, int buttonId) {
        long deadline = SystemClock.uptimeMillis() + 4_000;
        do {
            boolean[] pressed = {false};
            onMain(test, () -> {
                List<View> windows = WindowInspector.getGlobalWindowViews();
                for (int i = windows.size() - 1; i >= 0; i--) {
                    View window = windows.get(i);
                    if (!window.isAttachedToWindow() || !window.isShown() || !hasText(window, title)) continue;
                    View button = window.findViewById(buttonId);
                    if (button instanceof TextView text && button.isShown() && button.isEnabled()
                            && label.contentEquals(text.getText())) {
                        pressed[0] = button.performClick();
                        return;
                    }
                }
            });
            if (pressed[0]) { test.waitForIdleSync(); return; }
            SystemClock.sleep(35);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Her model visibility: button “" + label + "” not available in “" + title + "”.");
    }

    private static void labels(View view, List<String> visible) {
        if (view.getVisibility() != View.VISIBLE) return;
        if (view instanceof TextView text && text.length() > 0) visible.add(text.getText().toString());
        if (view instanceof ViewGroup group)
            for (int i = 0; i < group.getChildCount(); i++) labels(group.getChildAt(i), visible);
    }

    private static void search(Instrumentation test, String query) {
        onMain(test, () -> {
            SearchView search = WindowInspector.getGlobalWindowViews().stream()
                    .filter(window -> window.hasWindowFocus() && hasText(window, PROVIDER))
                    .map(HerModelVisibilityInstrumentation::search).filter(view -> view != null).findFirst().orElse(null);
            check(search != null, "Model search field is missing.");
            search.setQuery(query, false);
        });
    }

    private static SearchView search(View view) {
        if (view instanceof SearchView search) return search;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                SearchView search = search(group.getChildAt(i));
                if (search != null) return search;
            }
        }
        return null;
    }

    private static void absent(Instrumentation test, String title, String label) {
        check(!hasText(test, title, label), "Unexpected control “" + label + "” in “" + title + "”.");
    }

    private static boolean hasText(Instrumentation test, String title, String label) {
        boolean[] visible = {false};
        onMain(test, () -> visible[0] = WindowInspector.getGlobalWindowViews().stream()
                .filter(window -> window.hasWindowFocus() && hasText(window, title))
                .anyMatch(window -> hasText(window, label)));
        return visible[0];
    }

    private static boolean hasText(View view, String label) {
        if (view.getVisibility() != View.VISIBLE) return false;
        if (view instanceof TextView text && label.contentEquals(text.getText())) return true;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                if (hasText(group.getChildAt(i), label)) return true;
            }
        }
        return false;
    }

    private static void check(boolean valid, String message) {
        if (!valid) throw new AssertionError("Her model visibility: " + message);
    }
}
