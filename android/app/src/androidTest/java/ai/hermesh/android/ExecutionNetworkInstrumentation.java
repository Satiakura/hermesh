package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.EditText;
import android.widget.RadioButton;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import static ai.hermesh.android.HerModelKeyInstrumentation.action;
import static ai.hermesh.android.HerModelKeyInstrumentation.await;
import static ai.hermesh.android.HerModelKeyInstrumentation.click;
import static ai.hermesh.android.HerModelKeyInstrumentation.require;
import static ai.hermesh.android.HerModelKeyInstrumentation.window;
import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Drives the actual execution-network settings with isolated redacted machine receipts. */
final class ExecutionNetworkInstrumentation {
    private static final String SELECTED = "m_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String OTHER = "m_bbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String NAME = "Same name execution network fixture";
    private static final String SYSTEM = "PROXY_MODE_SYSTEM";
    private static final String DIRECT = "PROXY_MODE_DIRECT";
    private static final String CUSTOM = "PROXY_MODE_CUSTOM";
    private static final String INHERIT = "PROXY_MODE_UNSPECIFIED";
    private static final String PROXY = "socks5://selected-proxy.invalid:1080";
    private static final String OTHER_PROXY = "https://other-private-proxy.invalid:443";
    private static final String USER = "fixture-user";
    private static final String DIAGNOSTIC = "fixture-private-network-password-in-a-probe-detail";

    private record Call(String method, JSONObject request, EnvironmentSettings.Result done) {
        void reply(JSONObject value) { done.complete(value, null); }
    }

    private static final class Fixture {
        final List<Call> calls = new ArrayList<>();
        boolean current = true;

        void rpc(String method, JSONObject request, EnvironmentSettings.Result done) {
            require(SELECTED.equals(request.opt("machineId")) && !request.toString().contains(OTHER),
                    "Every network settings request must name just the selected machine.");
            calls.add(new Call(method, request, done));
        }

        Call exact(int index, String method, String agent) {
            require(calls.size() == index + 1, "Expected one " + method + " call.");
            Call call = calls.get(index);
            require(method.equals(call.method()) && agent.equals(call.request().opt("agent")),
                    "Network operation did not preserve the selected default or agent exception.");
            return call;
        }
    }

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        Fixture fixture = new Fixture();
        String page = ui.t("Network", "网络");
        String defaults = ui.t("Default Connection", "默认连接");
        String coder = ui.t("Network · Codex", "网络 · Codex");
        String direct = ui.t("Direct", "直连");
        String follow = ui.t("Follow Default", "跟随默认连接");
        String testConnection = ui.t("Test Connection", "测试连接");
        String connected = ui.t("Connection worked", "连接成功") + " · 43 ms";
        String refresh = ui.t("Refresh Settings", "刷新设置");
        String saved = ui.t("Saved on this computer.", "已保存到这台电脑。");
        JSONObject original = machine(SELECTED, SYSTEM, false);
        try {
            onMain(test, () -> ExecutionNetworkPage.show(activity, original, fixture::rpc, () -> fixture.current));
            await(test, () -> window(page) != null && fixture.calls.size() == 1, "the selected machine's initial read");
            onMain(test, () -> fixture.exact(0, "ListMachines", "").reply(machines(original)));
            press(test, page, defaults);
            press(test, defaults, direct);
            press(test, defaults, testConnection);
            Call probe = pending(test, fixture, 1, "TestNetworkProxy", "");
            onMain(test, () -> {
                checkMode(probe, SYSTEM, DIRECT);
                require(!probe.request().has("url"), "The draft test offers no request destination or scan target.");
                probe.reply(fields("machineId", SELECTED, "agent", "", "ok", true, "millis", 43, "detail", DIAGNOSTIC));
            });
            await(test, () -> action(window(defaults), testConnection) != null && visible(connected),
                    "the completed read-only connection test");
            onMain(test, () -> {
                require(fixture.calls.size() == 2, "Testing a draft must not save settings.");
                require(!visible(OTHER_PROXY) && !visible(DIAGNOSTIC), "No raw diagnostics or other machine values are shown.");
            });

            View save = button(test, defaults, android.R.id.button1);
            onMain(test, () -> {
                click(save, "Save the requested machine default.");
                save.performClick();
            });
            Call ambiguous = pending(test, fixture, 2, "SetNetworkProxy", "");
            onMain(test, () -> {
                checkMode(ambiguous, SYSTEM, DIRECT);
                // The other same-named computer already has DIRECT; it cannot verify this write.
                ambiguous.reply(machines(original));
            });
            await(test, () -> action(window(defaults), refresh) != null, "retryable readback mismatch in the same editor");
            onMain(test, () -> require(!visible(saved), "A same-name other machine cannot make an unverified save succeed."));
            press(test, defaults, refresh);
            Call reread = pending(test, fixture, 3, "ListMachines", "");
            onMain(test, () -> reread.reply(machines(original)));
            press(test, defaults, direct);
            onMain(test, () -> click(window(defaults).findViewById(android.R.id.button1), "Save against a fresh machine read."));
            Call defaultWrite = pending(test, fixture, 4, "SetNetworkProxy", "");
            JSONObject directMachine = machine(SELECTED, DIRECT, false);
            onMain(test, () -> {
                checkMode(defaultWrite, SYSTEM, DIRECT);
                defaultWrite.reply(machines(directMachine));
            });
            await(test, () -> window(defaults) == null && window(page) != null && visible(saved),
                    "verified success on the selected computer");

            press(test, page, "Codex");
            await(test, () -> window(coder) != null && field(window(coder), ui.t("Bypass list", "不走代理的地址")) != null,
                    "the selected Codex custom proxy");
            onMain(test, () -> {
                EditText pass = field(window(coder), ui.t("Password (saved, leave blank to keep)", "密码（留空可保留已保存的密码）"));
                require(pass != null && pass.getText().length() == 0
                                && (pass.getInputType() & InputType.TYPE_MASK_VARIATION) == InputType.TYPE_TEXT_VARIATION_PASSWORD,
                        "The stored password is never filled into the masked credential input.");
                EditText address = field(window(coder), ui.t("Proxy address", "代理地址"));
                require(address != null && PROXY.contentEquals(address.getText()) && !visible(OTHER_PROXY),
                        "The editor chooses the credential-free address for Codex on the selected machine.");
                field(window(coder), ui.t("Bypass list", "不走代理的地址")).setText("*.internal\nbuild.internal");
                click(window(coder).findViewById(android.R.id.button1), "Save just the Codex exception.");
            });
            Call exception = pending(test, fixture, 5, "SetNetworkProxy", "codex");
            JSONObject bothSaved = machine(SELECTED, DIRECT, true);
            onMain(test, () -> {
                checkMode(exception, CUSTOM, CUSTOM);
                JSONObject config = exception.request().optJSONObject("config");
                JSONObject previous = exception.request().optJSONObject("expected");
                JSONArray bypass = config.optJSONArray("bypassList");
                require(PROXY.equals(config.opt("url")) && USER.equals(config.opt("username"))
                                && config.optString("password").isEmpty() && config.optBoolean("keepPassword")
                                && previous.optBoolean("hasPassword") && !previous.has("password")
                                && bypass != null && bypass.length() == 2 && "*.internal".equals(bypass.opt(0))
                                && "build.internal".equals(bypass.opt(1)),
                        "Changing bypass keeps the stored credential by reference in the exact Codex scope.");
                exception.reply(machines(bothSaved));
            });
            await(test, () -> window(coder) == null && window(page) != null, "the verified Codex readback");

            press(test, page, "Codex");
            press(test, coder, follow);
            onMain(test, () -> click(window(coder).findViewById(android.R.id.button1), "Remove only the Codex exception."));
            Call inherit = pending(test, fixture, 6, "SetNetworkProxy", "codex");
            onMain(test, () -> {
                checkMode(inherit, CUSTOM, INHERIT);
                require(inherit.request().optJSONObject("config").length() == 1,
                        "Following the machine default cannot send stale proxy address or credentials.");
                inherit.reply(machines(machine(SELECTED, DIRECT, true, false)));
            });
            await(test, () -> window(coder) == null && action(window(page), "Codex") == null && visible(saved),
                    "the exact agent exception was removed without touching the machine default");

            press(test, page, defaults);
            press(test, defaults, ui.t("System", "系统"));
            View staleSave = button(test, defaults, android.R.id.button1);
            onMain(test, () -> {
                fixture.current = false;
                click(staleSave, "Use the old edit after leaving its trusted workspace.");
                require(fixture.calls.size() == 7, "A stale settings editor may not save to either computer.");
            });
            onMain(test, () -> require(!visible(DIAGNOSTIC), "Injected private network detail was never rendered."));
        } finally {
            onMain(test, () -> {
                close(coder, android.R.id.button2);
                close(defaults, android.R.id.button2);
                close(page, android.R.id.button1);
            });
        }
    }

    private static void checkMode(Call call, String prior, String requested) {
        JSONObject previous = call.request().optJSONObject("expected"), config = call.request().optJSONObject("config");
        require(previous != null && prior.equals(previous.opt("mode")) && config != null && requested.equals(config.opt("mode")),
                "The operation carries both the reviewed settings and the correct draft.");
    }

    private static Call pending(Instrumentation test, Fixture fixture, int index, String method, String agent) {
        return await(test, () -> fixture.calls.size() <= index ? null : fixture.exact(index, method, agent),
                "one exact " + method + " operation");
    }

    private static JSONObject machines(JSONObject selected) {
        // Put the decoy first so a name lookup or first-row fallback cannot pass.
        return fields("machines", new JSONArray().put(machine(OTHER, DIRECT, true)).put(selected));
    }

    private static JSONObject machine(String id, String mode, boolean modified) {
        return machine(id, mode, modified, true);
    }

    private static JSONObject machine(String id, String mode, boolean modified, boolean overridden) {
        JSONArray bypass = new JSONArray().put("*.internal");
        if (modified) bypass.put("build.internal");
        JSONObject codex = overridden ? fields("name", "codex", "available", true,
                "networkProxy", fields("mode", CUSTOM, "url", SELECTED.equals(id) ? PROXY : OTHER_PROXY,
                        "username", USER, "hasPassword", true, "bypassList", bypass))
                : fields("name", "codex", "available", true);
        return fields("machineId", id, "machineName", NAME, "online", true,
                "status", fields("methods", new JSONArray().put("TestNetworkProxy").put("ApplyAdminCommand"),
                        "networkProxy", fields("mode", mode), "agents", new JSONArray().put(codex)));
    }

    private static void press(Instrumentation test, String title, String label) {
        View view = await(test, () -> action(window(title), label), "the in-window " + label + " action");
        onMain(test, () -> {
            if (view instanceof RadioButton mode) {
                // CompoundButton toggles without an OnClickListener; performClick may still return false.
                require(mode.isEnabled(), "The " + label + " mode is selectable.");
                mode.performClick();
                require(mode.isChecked(), "Select the " + label + " mode.");
            } else {
                click(view, "Tap the in-window " + label + " action.");
            }
        });
    }

    private static View button(Instrumentation test, String title, int id) {
        return await(test, () -> {
            View root = window(title), view = root == null ? null : root.findViewById(id);
            return view != null && view.isEnabled() ? view : null;
        }, "the enabled dialog button in " + title);
    }

    private static void close(String title, int id) {
        View root = window(title), button = root == null ? null : root.findViewById(id);
        if (button != null && button.isEnabled()) button.performClick();
    }

    private static EditText field(View root, String hint) {
        return (EditText) find(root, view -> view instanceof EditText input && input.getHint() != null
                && hint.contentEquals(input.getHint()));
    }

    private static boolean visible(String fragment) {
        for (View root : WindowInspector.getGlobalWindowViews()) {
            if (root.isAttachedToWindow() && find(root, view -> (view instanceof TextView text
                    && text.getText().toString().contains(fragment))
                    || view.getContentDescription() != null && view.getContentDescription().toString().contains(fragment)) != null)
                return true;
        }
        return false;
    }

    private static View find(View view, Predicate<View> test) {
        if (view == null || !view.isShown()) return null;
        if (test.test(view)) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View result = find(group.getChildAt(i), test);
                if (result != null) return result;
            }
        }
        return null;
    }
}
