package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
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

final class HerBrowserSitesInstrumentation {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String DEVICE = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String MACHINE = "m_cccccccccccccccccccccccc";
    private static final String FIRST = "https://alpha.example", SECOND = "https://beta.example:8443";
    private static final String BEFORE = "1111111111111111", AFTER = "2222222222222222";

    private record Write(String origin, String level, String version, HerService.SettingsResult complete) {}

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        String browser = ui.t("Browser", "浏览器");
        String savedSites = ui.t("Saved site permissions", "已保存的站点权限");
        String review = ui.t("Review saved site permissions", "查看已保存的站点权限");
        String restoreFirst = ui.t("Restore Ask for ", "恢复先询问：") + FIRST;
        String restoreSecond = ui.t("Restore Ask for ", "恢复先询问：") + SECOND;
        String title = ui.t("Restore Ask for this site?", "此站点恢复先询问？");
        String refresh = ui.t("Refresh", "刷新");
        String success = ui.t("Site permission changed to Ask first.", "站点权限已改为先询问。");
        String uncertain = ui.t("Could not confirm the site change. Check the refreshed permissions.",
                "无法确认站点权限变更。请查看刷新后的权限。");
        List<HerService.SettingsResult> reads = new ArrayList<>();
        List<Write> writes = new ArrayList<>();
        HerBrowserStatus.Access reachable = new HerBrowserStatus.Access(true, true, true, false);
        AtomicReference<HerBrowserStatus> panel = new AtomicReference<>();
        onMain(test, () -> {
            HerBrowserSites sites = new HerBrowserSites(activity, ui, "Fixture computer",
                    new HerService.ModelProviderScope(OWNER, DEVICE, MACHINE, 1, 2),
                    new HerBrowserSites.Calls() {
                        @Override public void list(HerService.SettingsResult result) { reads.add(result); }
                        @Override public void revoke(String origin, String level, String version, HerService.SettingsResult result) {
                            writes.add(new Write(origin, level, version, result));
                        }
                    });
            HerBrowserStatus value = new HerBrowserStatus(activity, ui, "Fixture computer", reachable,
                    done -> done.complete(fields("control", "on", "default", "builtin", "extension", "connected",
                            "program", "chrome", "sitePolicy", "act", "settingsWritable", true), null),
                    null, null, sites);
            panel.set(value);
            value.show();
        });
        try {
            JSONObject original = listing(BEFORE, row(FIRST, "act"), row(SECOND, "navigate"));
            inWindow(test, browser, root -> {
                require(reads.isEmpty() && writes.isEmpty(), "Opening Browser must not read sites or change them");
                click(find(root, text(review)));
            });
            inWindow(test, savedSites, root -> {
                read(reads, listing(BEFORE, row(FIRST + "/hidden", "act")), "opening saved sites");
                require(find(root, text(FIRST + "/hidden")) == null && find(root, description(restoreFirst)) == null,
                        "Reject malformed origins before exposing actions");
                click(find(root, text(refresh)));
                read(reads, original, "explicit saved-sites refresh");
                require(find(root, text(FIRST)) != null && find(root, text(SECOND)) != null,
                        "List both verified saved origins");
                click(find(root, description(restoreFirst)));
            });
            inWindow(test, title, root -> {
                View stale = root.findViewById(android.R.id.button1);
                require(stale != null && writes.isEmpty() && find(root, view -> view instanceof TextView label
                        && label.getText().toString().contains(FIRST) && label.getText().toString().contains("Fixture computer")) != null,
                        "Confirmation identifies this site and computer before submitting");
                panel.get().update(new HerBrowserStatus.Access(false, true, true, false));
                stale.performClick();
            });
            inWindow(test, browser, root -> {
                require(writes.isEmpty() && find(root, text(review)) == null,
                        "Lost scope dismisses the site panel and its old confirmation");
                panel.get().update(reachable);
                click(find(root, text(review)));
            });
            inWindow(test, savedSites, root -> {
                read(reads, original, "reopening after reconnect");
                click(find(root, description(restoreFirst)));
            });
            inWindow(test, title, root -> click(root.findViewById(android.R.id.button2)));
            inWindow(test, savedSites, root -> {
                require(writes.isEmpty(), "Cancel leaves all allowances unchanged");
                click(find(root, description(restoreFirst)));
            });
            inWindow(test, title, root -> click(root.findViewById(android.R.id.button1)));
            inWindow(test, savedSites, root -> {
                Write selected = take(writes);
                require(find(root, text(success)) == null && find(root, description(restoreFirst)) == null,
                        "Await confirmation without making the old allowance actionable");
                selected.complete.complete(receipt(SECOND, AFTER), null);
                read(reads, original, "mismatched receipt");
                require(find(root, text(uncertain)) != null && find(root, text(success)) == null
                        && find(root, description(restoreFirst)) != null, "Mismatched receipt cannot claim success");
                click(find(root, description(restoreFirst)));
            });
            inWindow(test, title, root -> click(root.findViewById(android.R.id.button1)));
            inWindow(test, savedSites, root -> {
                take(writes).complete.complete(null, "failed_precondition");
                read(reads, original, "stale precondition");
                require(find(root, text(uncertain)) != null && writes.isEmpty(), "CAS failure refreshes once without replay");
                click(find(root, description(restoreFirst)));
            });
            inWindow(test, title, root -> click(root.findViewById(android.R.id.button1)));
            inWindow(test, savedSites, root -> {
                take(writes).complete.complete(receipt(FIRST, AFTER), null);
                read(reads, original, "valid receipt, stale readback");
                require(find(root, text(uncertain)) != null && find(root, text(success)) == null
                                && find(root, description(restoreFirst)) != null,
                        "A receipt with stale readback cannot claim the site rule changed");
                click(find(root, description(restoreFirst)));
            });
            inWindow(test, title, root -> click(root.findViewById(android.R.id.button1)));
            inWindow(test, savedSites, root -> {
                take(writes).complete.complete(receipt(FIRST, AFTER), null);
                require(find(root, text(success)) == null, "Even a valid receipt is checked against a fresh site list");
                read(reads, listing(AFTER, row(SECOND, "navigate")), "valid readback");
                require(find(root, text(success)) != null && find(root, text(FIRST)) == null
                                && find(root, description(restoreSecond)) != null,
                        "Verified Ask removes only the selected allowance");
            });
        } finally {
            onMain(test, () -> panel.get().dismiss());
        }
    }

    private static void inWindow(Instrumentation test, String title, Consumer<View> operation) {
        long deadline = SystemClock.uptimeMillis() + 4000;
        boolean[] ready = {false};
        do {
            onMain(test, () -> {
                for (View root : WindowInspector.getGlobalWindowViews()) {
                    if (!root.isAttachedToWindow() || !root.hasWindowFocus() || find(root, text(title)) == null) continue;
                    operation.accept(root);
                    ready[0] = true;
                    return;
                }
            });
            if (ready[0]) return;
            SystemClock.sleep(24);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Could not focus dialog: " + title);
    }

    private static JSONObject row(String origin, String level) { return fields("origin", origin, "level", level); }

    private static JSONObject listing(String version, JSONObject... rows) {
        return fields("owner", OWNER, "device", DEVICE, "machine", MACHINE, "version", version, "sites", new JSONArray(List.of(rows)));
    }

    private static JSONObject receipt(String origin, String version) {
        return fields("owner", OWNER, "device", DEVICE, "machine", MACHINE, "origin", origin, "level", "ask", "version", version);
    }

    private static Write take(List<Write> writes) {
        require(writes.size() == 1, "Exactly one explicit confirmed write");
        Write write = writes.remove(0);
        require(FIRST.equals(write.origin) && "act".equals(write.level) && BEFORE.equals(write.version),
                "Write must use the exact reviewed origin, prior level, and version");
        return write;
    }

    private static void read(List<HerService.SettingsResult> reads, JSONObject reply, String stage) {
        require(reads.size() == 1, "Expected one site read after " + stage + ", found " + reads.size());
        reads.remove(0).complete(reply, null);
    }

    private static Predicate<View> text(String value) {
        return view -> view instanceof TextView label && value.contentEquals(label.getText());
    }

    private static Predicate<View> description(String value) {
        return view -> view.getContentDescription() != null && value.contentEquals(view.getContentDescription());
    }

    private static View find(View root, Predicate<View> match) {
        if (root.isShown() && match.test(root)) return root;
        if (root instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View found = find(group.getChildAt(i), match);
            if (found != null) return found;
        }
        return null;
    }

    private static void click(View view) { require(view != null && view.performClick(), "Expected clickable control"); }
    private static void require(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
