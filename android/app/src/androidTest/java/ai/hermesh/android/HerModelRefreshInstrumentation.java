package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.ListView;
import android.widget.SearchView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

final class HerModelRefreshInstrumentation {
    private static final String FIRST = "Refresh fixture provider", OTHER = "Read-only fixture provider";
    private static final String REF = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String WRONG = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private record Check(String ref, HerService.SettingsResult result) {}

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        String list = ui.t("Model providers", "模型服务");
        String refresh = ui.t("Refresh the List", "刷新列表"), busy = ui.t("Refreshing…", "正在刷新…");
        String checked = ui.t("Model catalog checked.", "已核验模型目录。");
        String failed = ui.t("Could not confirm the model catalog check.", "无法确认模型目录核验结果。");
        String offline = ui.t("Connect to this computer to read its model providers.", "连接这台电脑后可查看模型服务。");
        AtomicReference<JSONObject> data = new AtomicReference<>(catalog("Before catalog"));
        List<Check> checks = new ArrayList<>();
        int[] reads = {0}, changes = {0};
        HerModelProviders[] panel = {null};
        try {
            onMain(test, () -> {
                panel[0] = new HerModelProviders(activity, ui, "Her fixture machine", true, true, false,
                        doneReading -> {
                            reads[0]++;
                            doneReading.complete(data.get(), null);
                        }, null, () -> changes[0]++);
                panel[0].setProviderRefresh(false, (ref, completion) -> checks.add(new Check(ref, completion)));
                panel[0].show();
            });
            inWindow(test, list, "initial list", action(FIRST), null, root -> click(root, FIRST));
            inWindow(test, FIRST, "unannounced provider", HerModelRefreshInstrumentation::canClose, null, root -> {
                require(find(root, text(refresh)) == null && checks.isEmpty(), "Unannounced refresh appeared.");
                close(root);
            });
            test.waitForIdleSync();
            inWindow(test, list, "after closing first provider", action(OTHER), FIRST,
                    root -> panel[0].update(true, true, false, false, true));
            inWindow(test, list, "supported list", action(OTHER), null, root -> click(root, OTHER));
            inWindow(test, OTHER, "ineligible provider", HerModelRefreshInstrumentation::canClose, null, root -> {
                require(find(root, text(refresh)) == null, "Ineligible provider offered a refresh.");
                close(root);
            });
            // AlertDialog posts its dismiss callback after removing the detail window.
            test.waitForIdleSync();
            inWindow(test, list, "after closing other provider", action(FIRST), OTHER, root -> click(root, FIRST));
            inWindow(test, FIRST, "refresh eligible provider", action(refresh), null, root -> {
                SearchView search = (SearchView) find(root, view -> view instanceof SearchView);
                require(search != null, "Missing model search.");
                search.setQuery("catalog", false);
                View button = click(root, refresh);
                require(!button.isEnabled() && text(busy).test(button) && checks.size() == 1
                                && REF.equals(checks.get(0).ref) && changes[0] == 0,
                        "Refresh did not bind exactly the selected provider or showed optimistic success.");
                button.performClick();
                require(checks.size() == 1, "Repeated click queued another refresh.");
                int beforeReadback = reads[0];
                data.set(catalog("After catalog"));
                checks.get(0).result.complete(fields("refreshRef", REF, "refresh", "known"), null);
                require(reads[0] == beforeReadback + 1 && changes[0] == 1, "Exact receipt did not trigger catalog readback.");
            });
            inWindow(test, FIRST, "after confirmed readback", statusAndAction(checked, refresh), null, root -> {
                SearchView search = (SearchView) find(root, view -> view instanceof SearchView);
                require(search != null && "catalog".contentEquals(search.getQuery()) && find(root, text(checked)) != null,
                        "Selected detail or search was lost after the checked list returned.");
                click(root, refresh);
                checks.get(1).result.complete(fields("refreshRef", WRONG, "refresh", "known"), null);
            });
            inWindow(test, FIRST, "after wrong receipt", statusAndAction(failed, refresh), null, root -> {
                require(find(root, text(failed)) != null && find(root, text(checked)) == null && changes[0] == 1,
                        "Wrong-provider receipt was treated as success.");
                click(root, refresh);
                panel[0].update(false, true, false, false, true);
            });
            inWindow(test, list, "disconnected list", root -> find(root, text(offline)) != null, FIRST, root -> {
                int beforeLate = reads[0];
                checks.get(2).result.complete(fields("refreshRef", REF, "refresh", "known"), null);
                require(reads[0] == beforeLate && changes[0] == 1 && find(root, text(checked)) == null,
                        "Late completion reopened a disconnected provider or reported success.");
            });
        } finally {
            onMain(test, () -> { if (panel[0] != null) panel[0].dismiss(); });
        }
    }

    private static JSONObject catalog(String name) {
        JSONArray models = new JSONArray().put(fields("name", name, "available", true, "shown", true));
        return fields("subscription", "unsupported", "providers", new JSONArray()
                .put(fields("name", FIRST, "credential", "stored", "models", models, "refreshRef", REF, "refresh", "known"))
                .put(fields("name", OTHER, "credential", "stored", "models", new JSONArray(), "refresh", "known")));
    }

    private static Predicate<View> action(String label) {
        return root -> find(root, clickableLabel(label)) != null;
    }

    private static Predicate<View> statusAndAction(String status, String label) {
        return root -> find(root, text(status)) != null && action(label).test(root);
    }

    private static void inWindow(Instrumentation test, String title, String phase, Predicate<View> ready,
                                 String closing, Consumer<View> use) {
        long deadline = SystemClock.uptimeMillis() + 4000;
        boolean[] mounted = {false};
        int[] matches = {0};
        do {
            onMain(test, () -> {
                View target = null;
                matches[0] = 0;
                for (View window : WindowInspector.getGlobalWindowViews()) {
                    if (!window.isAttachedToWindow() || !window.isShown()) continue;
                    if (closing != null && titled(window, closing)) return;
                    if (titled(window, title) && ready.test(window)) {
                        matches[0]++;
                        target = window;
                    }
                }
                if (matches[0] == 1) {
                    use.accept(target);
                    mounted[0] = true;
                }
            });
            if (mounted[0]) return;
            SystemClock.sleep(25);
        } while (SystemClock.uptimeMillis() < deadline);
        List<String> visible = new ArrayList<>();
        onMain(test, () -> {
            for (View window : WindowInspector.getGlobalWindowViews()) {
                if (!window.isAttachedToWindow() || !window.isShown()) continue;
                View nativeTitle = nativeTitle(window);
                if ((nativeTitle == null || !text(title).test(nativeTitle))
                        && find(window, text(FIRST)) == null && find(window, text(OTHER)) == null) continue;
                List<String> labels = new ArrayList<>();
                visibleLabels(window, labels);
                visible.add(labels.toString());
            }
        });
        throw new AssertionError("Could not mount “" + title + "” during " + phase + "; ready windows: " + matches[0]
                + "; mounted dialog controls: " + visible);
    }

    private static Predicate<View> text(String value) {
        return view -> view instanceof TextView words && value.contentEquals(words.getText());
    }

    private static boolean titled(View root, String title) {
        // A provider row in the parent has the same label as its detail dialog title.
        boolean providerDetail = FIRST.equals(title) || OTHER.equals(title);
        if ((find(root, view -> view instanceof ListView) != null) != providerDetail) return false;
        if (FIRST.equals(title) && find(root, view -> view instanceof SearchView) == null) return false;
        if (OTHER.equals(title) && find(root, view -> view instanceof SearchView) != null) return false;
        View nativeTitle = nativeTitle(root);
        if (nativeTitle instanceof TextView) return nativeTitle.isShown() && text(title).test(nativeTitle);
        // Some customized AlertDialog themes replace the framework title resource.
        return find(root, view -> !view.isClickable() && text(title).test(view)) != null;
    }

    private static View nativeTitle(View root) {
        int titleId = root.getResources().getIdentifier("alertTitle", "id", "android");
        View nativeTitle = titleId == 0 ? null : root.findViewById(titleId);
        return nativeTitle == null ? root.findViewById(android.R.id.title) : nativeTitle;
    }

    private static void visibleLabels(View root, List<String> labels) {
        if (!root.isShown() || labels.size() >= 24) return;
        if (root instanceof TextView text && text.length() != 0) {
            labels.add(text.getText() + " [enabled=" + root.isEnabled() + ", clickable=" + root.isClickable()
                    + ", laidOut=" + root.isLaidOut() + "]");
        }
        if (root instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            visibleLabels(group.getChildAt(i), labels);
        }
    }

    private static boolean canClose(View root) {
        View done = root.findViewById(android.R.id.button1);
        return done != null && done.isShown() && done.isLaidOut() && done.isEnabled();
    }

    private static void close(View root) {
        require(canClose(root) && root.findViewById(android.R.id.button1).performClick(),
                "Missing native Done action in provider details.");
    }

    private static View click(View root, String label) {
        View view = find(root, clickableLabel(label));
        require(view != null && view.performClick(), "Missing action: " + label);
        return view;
    }

    private static Predicate<View> clickableLabel(String label) {
        return candidate -> candidate.isLaidOut() && candidate.isClickable() && candidate.isEnabled() && text(label).test(candidate);
    }

    private static View find(View root, Predicate<View> match) {
        if (!root.isShown()) return null;
        if (match.test(root)) return root;
        if (root instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View found = find(group.getChildAt(i), match);
            if (found != null) return found;
        }
        return null;
    }

    private static void require(boolean valid, String message) { if (!valid) throw new AssertionError(message); }
}
