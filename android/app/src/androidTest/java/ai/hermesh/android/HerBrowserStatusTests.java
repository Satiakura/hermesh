package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

final class HerBrowserStatusTests {
    static void run(Instrumentation instrumentation, Activity activity) {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            try {
                check(activity);
            } catch (Throwable error) {
                failure.set(error);
            }
        });
        if (failure.get() != null) throw new AssertionError("Her browser status", failure.get());
        verifySettings(instrumentation, activity);
    }

    private static void check(Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        JSONObject reply = new JSONObject("""
                {"control":"on","default":"extension","extension":"in_use","program":"chromium","window":false,
                 "sitePolicy":"navigate","exceptions":{"deny":2},"install":{"received":10485760,"total":20971520}}
                """);
        int[] reads = {0};
        HerBrowserStatus panel = new HerBrowserStatus(activity, ui, "Fixture computer", true, true, result -> {
            reads[0]++;
            result.complete(reply, null);
        });
        AlertDialog dialog = panel.show();
        try {
            View root = dialog.getWindow().getDecorView();
            for (String[] label : new String[][] {
                    {"Browser control", "浏览器控制"}, {"Default browser", "默认浏览器"}, {"Browser extension", "浏览器扩展"},
                    {"Connected and in use", "已连接并在使用"}, {"Built-in browser", "内置浏览器"},
                    {"All sites: Open only", "所有站点：仅打开"}, {"Site exceptions: Deny (2)", "站点例外：不允许 (2)"}}) {
                require(find(root, ui.t(label[0], label[1])) != null, "Missing read-only status row " + label[0]);
            }
            View refresh = find(root, ui.t("Refresh", "刷新"));
            require(reads[0] == 1 && refresh != null && refresh.performClick() && reads[0] == 2,
                    "Refresh should read again");
            TextView done = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            require(visible(done) && ui.t("Done", "完成").contentEquals(done.getText()),
                    "Browser dialog must show Done");
            require(!visible(dialog.getButton(AlertDialog.BUTTON_NEGATIVE))
                            && !visible(dialog.getButton(AlertDialog.BUTTON_NEUTRAL)),
                    "Browser dialog must not show additional footer actions");
            panel.update(false, true);
            require(reads[0] == 2 && find(root, ui.t("Last read on this computer", "上次从这台电脑读取的状态")) != null
                            && find(root, ui.t("Refresh", "刷新")) == null,
                    "Offline status must be clearly marked and cannot issue a new request");
        } finally {
            panel.dismiss();
        }
    }

    private record Write(String action, String expected, String value, HerService.SettingsResult done) {}

    private static void verifySettings(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        HerBrowserStatus.Access usable = new HerBrowserStatus.Access(true, true, true, true);
        List<HerService.SettingsResult> reads = new ArrayList<>(), installs = new ArrayList<>();
        List<Write> writes = new ArrayList<>();
        AtomicInteger readCount = new AtomicInteger();
        AtomicReference<View> root = new AtomicReference<>();
        AtomicReference<HerBrowserStatus> fixture = new AtomicReference<>();
        onMain(test, () -> fixture.set(new HerBrowserStatus(activity, ui, "Fixture computer", usable, result -> {
            reads.add(result);
            readCount.incrementAndGet();
        }, (action, expected, value, result) -> writes.add(new Write(action, expected, value, result)), installs::add)));
        HerBrowserStatus panel = fixture.get();

        JSONObject before = browser("on", "extension", "act", "missing");
        JSONObject builtin = browser("on", "builtin", "act", "missing");
        JSONObject ask = browser("on", "builtin", "ask", "missing");
        JSONObject progress = fields("control", "on", "savedControl", "on", "default", "builtin", "savedDefault", "builtin",
                "extension", "in_use", "program", "missing", "settingsWritable", true, "sitePolicy", "ask",
                "install", fields("received", 10_000, "total", 20_000));
        JSONObject ready = browser("on", "builtin", "ask", "chrome");
        JSONObject off = browser("off", "builtin", "ask", "chrome");
        String master = ui.t("Allow Her to control browsers", "允许 Her 控制浏览器");
        String useBuiltin = ui.t("Use built-in by default", "默认使用内置浏览器");
        String askFirst = ui.t("Ask first for all sites", "所有站点先询问"), change = ui.t("Change", "更改");
        String install = ui.t("Install Browser", "安装浏览器"), confirmInstall = ui.t("Install", "安装");
        String turnOff = ui.t("Turn off", "关闭"), saved = ui.t("Browser setting saved.", "浏览器设置已保存。");
        String installed = ui.t("Built-in browser installed.", "内置浏览器已安装。");
        try {
            onMain(test, () -> {
                root.set(panel.show().getWindow().getDecorView());
                read(reads, before);
                assertOn(root.get(), master);
                click(root.get(), master);
                View stale = find(null, turnOff);
                require(stale != null && find(null, ui.t("Her will stop controlling browsers on Fixture computer. Your browser and site settings are kept.",
                        "Her 将停止控制 Fixture computer 上的浏览器。浏览器和站点设置会保留。")) != null,
                        "Turning off names the selected computer and explains the effect.");
                assertOn(root.get(), master);
                panel.update(new HerBrowserStatus.Access(false, true, true, true));
                stale.performClick();
            });
            test.waitForIdleSync();
            onMain(test, () -> {
                require(writes.isEmpty(), "The confirmation cannot survive loss of reachability.");
                panel.update(usable);
                read(reads, before);
                click(root.get(), useBuiltin);
                click(null, activity.getString(android.R.string.cancel));
            });
            test.waitForIdleSync();
            onMain(test, () -> {
                require(writes.isEmpty() && find(root.get(), useBuiltin) != null, "Cancel preserves the default browser.");
                click(root.get(), useBuiltin);
                View button = find(null, change);
                require(button != null && button.performClick(), "Explicitly confirm the default browser.");
                button.performClick();
            });
            test.waitForIdleSync();
            onMain(test, () -> {
                Write initial = write(writes, "default", "extension", "builtin");
                require(find(root.get(), saved) == null, "Do not claim success before Host readback.");
                initial.done.complete(before, null);
                read(reads, before);
                require(find(root.get(), saved) == null && find(root.get(), useBuiltin) != null,
                        "An unchanged saved default does not count as success.");
                click(root.get(), useBuiltin);
                click(null, change);
            });
            test.waitForIdleSync();
            onMain(test, () -> {
                write(writes, "default", "extension", "builtin").done.complete(builtin, null);
                require(find(root.get(), saved) != null && find(root.get(), useBuiltin) == null,
                        "Only the verified built-in setting replaces the old selection.");
                click(root.get(), askFirst);
                require(find(null, ui.t("On Fixture computer, Her will ask before first using a site unless it has its own rule. Existing site rules stay the same.",
                            "在 Fixture computer 上，Her 首次使用没有单独规则的站点前会询问。现有站点规则会保留。")) != null,
                        "The confirmation preserves named exceptions.");
                click(null, change);
            });
            test.waitForIdleSync();
            onMain(test, () -> {
                write(writes, "sitePolicy", "act", "ask").done.complete(ask, null);
                require(find(root.get(), ui.t("All sites: Ask first", "所有站点：先询问")) != null
                                && find(root.get(), ui.t("Site exceptions: Deny (2)", "站点例外：不允许 (2)")) != null,
                        "Show the verified Ask-first default and existing exceptions.");
                click(root.get(), install);
                require(installs.isEmpty() && find(null, ui.t("Install the built-in browser?", "安装内置浏览器？")) != null
                                && find(null, ui.t("Her will download and install its own browser on Fixture computer. It will be separate from your personal browser.",
                                    "Her 会在 Fixture computer 上下载并安装自己的浏览器。它与个人浏览器分开。")) != null,
                        "Installation needs confirmation for this computer.");
                click(null, confirmInstall);
            });
            int until = readCount.get() + 1;
            long deadline = SystemClock.elapsedRealtime() + 8_000;
            while (readCount.get() < until && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(30);
            test.waitForIdleSync();
            onMain(test, () -> {
                require(installs.size() == 1 && find(root.get(), installed) == null,
                        "Submit one installation and await the host.");
                read(reads, progress);
                require(hasPrefix(root.get(), ui.t("Installing on this computer: ", "正在这台电脑上安装：")),
                        "The panel polls actual installation progress from the machine.");
                installs.remove(0).complete(ready, null);
                require(find(root.get(), installed) != null && find(root.get(), install) == null,
                        "An installed browser is shown only after receipt readback.");
                click(root.get(), master);
                click(null, turnOff);
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                write(writes, "control", "on", "off").done.complete(off, null);
                require(find(root.get(), ui.t("Off", "已关闭")) != null && find(root.get(), master) == null
                                && find(root.get(), install) == null,
                        "Confirmed Off leaves the phone without any enable or install action.");
            });
        } finally {
            onMain(test, panel::dismiss);
        }
    }

    private static JSONObject browser(String control, String defaultBrowser, String sitePolicy, String program) {
        return fields("control", control, "savedControl", control, "default", defaultBrowser, "savedDefault", defaultBrowser,
                "extension", "in_use", "settingsWritable", true, "sitePolicy", sitePolicy,
                "canAskFirst", !"ask".equals(sitePolicy), "exceptions", fields("deny", 2),
                "program", program, "canInstall", "missing".equals(program), "window", false);
    }

    private static void assertOn(View root, String label) {
        require(find(root, label) instanceof Switch toggle && toggle.isChecked(), "The switch reflects the live On state.");
    }

    private static void read(List<HerService.SettingsResult> reads, JSONObject value) {
        require(reads.size() == 1, "Expected one readback from this computer.");
        reads.remove(0).complete(value, null);
    }

    private static Write write(List<Write> writes, String action, String expected, String value) {
        require(writes.size() == 1, "Submit exactly one setting.");
        Write result = writes.remove(0);
        require(action.equals(result.action) && expected.equals(result.expected) && value.equals(result.value),
                "Mismatched setting or compare-and-set arguments.");
        return result;
    }

    private static void click(View root, String label) {
        View view = find(root, label);
        require(view != null && view.performClick(), "Could not find action " + label);
    }

    private static View find(View root, String label) {
        if (root == null) {
            List<View> windows = WindowInspector.getGlobalWindowViews();
            for (int i = windows.size() - 1; i >= 0; i--) {
                View view = find(windows.get(i), label);
                if (view != null) return view;
            }
            return null;
        }
        if (root instanceof TextView text && label.contentEquals(text.getText())) return text;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = find(group.getChildAt(i), label);
                if (child != null) return child;
            }
        }
        return null;
    }

    private static boolean hasPrefix(View view, String prefix) {
        if (view instanceof TextView text && text.getText().toString().startsWith(prefix)) return true;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            if (hasPrefix(group.getChildAt(i), prefix)) return true;
        }
        return false;
    }

    private static boolean visible(View view) {
        return view != null && view.isShown();
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
