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

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

final class ProviderMaintenanceCases {
    private static final String MACHINE = "m_abcdefghijklmnopqrstuvwx";
    private static final String OTHER = "m_bcdefghijklmnopqrstuvwxy";
    private static final String VERSION = "0.172.0";
    private static final String NAME = "Coding fixture";

    private record Read(String method, JSONObject request, EnvironmentSettings.Result result) {}
    private record Write(String machine, String name, JSONObject operation, EnvironmentSettings.Result result) {}

    static void verifyPlans() throws Exception {
        JSONObject machine = machine(MACHINE, VERSION, "", false, false, null);
        ProviderMaintenancePage.Plan install = ProviderMaintenancePage.plan(machine, "codex");
        require(install != null && "install".equals(install.action()) && install.targetVersion().equals(VERSION),
                "An advertised exact Codex package and new install should generate an install plan");
        require(ProviderMaintenancePage.plan(machine(MACHINE, VERSION, "", true, false, null), "codex") == null,
                "An externally installed CLI must not be replaced");
        require(ProviderMaintenancePage.plan(machine(MACHINE, VERSION, "", false, false, null).put("online", false), "codex") == null
                        && ProviderMaintenancePage.plan(machine(MACHINE, VERSION, "", false, false, null).put("local", true), "codex") == null,
                "Offline and local targets must not offer a maintenance plan");
        require(ProviderMaintenancePage.plan(machine, "custom") == null, "An unknown provider cannot be maintained");
        JSONObject altered = machine(MACHINE, VERSION, "", false, false, null);
        altered.getJSONObject("status").getJSONArray("providerMaintenance").getJSONObject(0).put("package", "unknown");
        require(ProviderMaintenancePage.plan(altered, "codex") == null, "A substituted npm package must not be offered");
        JSONObject update = machine(MACHINE, "1.10.0", "1.9.0", true, true, null);
        require("update".equals(ProviderMaintenancePage.plan(update, "codex").action())
                        && ProviderMaintenancePage.hasUpgrade("1.2", "1.2.1")
                        && !ProviderMaintenancePage.hasUpgrade("1.2.3+one", "1.2.3+two")
                        && !ProviderMaintenancePage.hasUpgrade("1.9.1", "2.0.0")
                        && !ProviderMaintenancePage.hasUpgrade("1.9.1", "1.10.0-preview.1"),
                "Managed updates require an increase on the current stable major version");
        JSONObject first = install.operation("request_fixture");
        ProviderMaintenancePage.Plan pending = ProviderMaintenancePage.plan(
                machine(MACHINE, VERSION, "", false, false, receipt(first, "waiting")), "codex");
        require(pending != null && "cancel".equals(pending.action())
                        && "request_fixture".equals(pending.operation("unused_new_request").optString("requestId")),
                "Cancellation must keep the pending host request ID");
        require(ProviderMaintenancePage.plan(machine(MACHINE, VERSION, "", false, false, receipt(first, "installing")),
                        "codex") == null,
                "Installation cannot be cancelled once package work has started");
        JSONObject interrupted = machine(MACHINE, VERSION, VERSION, true, false, receipt(first, "interrupted"));
        require("verify".equals(ProviderMaintenancePage.plan(interrupted, "codex").action()),
                "An interrupted task can verify an existing CLI");
        JSONObject managed = autoMachine(false, true, null);
        require("enable_auto".equals(ProviderMaintenancePage.autoPlan(managed, "codex").action())
                        && "disable_auto".equals(ProviderMaintenancePage.autoPlan(autoMachine(true, true, null), "codex").action())
                        && ProviderMaintenancePage.autoPlan(machine, "codex") == null
                        && ProviderMaintenancePage.autoPlan(autoMachine(true, true, receipt(first, "waiting")), "codex") == null,
                "Only installed managed providers with no active job offer the exact next auto-update action");
        require(ProviderMaintenancePage.canTest(managed, "codex")
                        && !ProviderMaintenancePage.canTest(autoMachine(false, false, null), "codex")
                        && !ProviderMaintenancePage.canTest(update, "codex")
                        && !ProviderMaintenancePage.canTest(autoMachine(false, true, receipt(first, "preflight")), "codex"),
                "One-turn testing requires both sign-in and an idle provider on a host with TestAgent");
    }

    static void verify(Instrumentation test, Activity activity) throws Exception {
        verifyPlans();
        HermeshUi ui = new HermeshUi(activity);
        String entry = ui.t("Install or sign in to coding agents", "安装或登录编码智能体");
        String install = ui.t("Install", "安装") + " · Codex";
        String cancelMaintenance = ui.t("Cancel maintenance", "取消维护") + " · Codex";
        String cancelExplanation = ui.t("Cancel the pending request if the host has not begun installing.",
                "如果主机尚未开始安装，则取消待处理请求。");
        String proceed = ui.t("Continue", "继续");
        String cancel = activity.getString(android.R.string.cancel);
        String ok = activity.getString(android.R.string.ok);
        String refresh = ui.t("Refresh provider status", "刷新代理状态");
        String check = ui.t("Check again", "重新检查");
        String login = ui.t("Sign-in instructions", "登录说明") + " · Codex";
        String signedIn = ui.t("Signed in", "已登录");

        JSONObject original = machine(MACHINE, VERSION, "", false, false, null);
        JSONObject namesake = machine(OTHER, VERSION, "", false, false, null);
        JSONObject baseline = list(namesake, original);
        JSONObject changed = list(namesake, machine(MACHINE, "0.180.0", "", false, false, null));
        JSONObject loggedOut = list(namesake, machine(MACHINE, "", "", true, false, null));
        JSONObject loggedIn = list(namesake, machine(MACHINE, "", "", true, true, null));
        AtomicReference<Read> read = new AtomicReference<>();
        AtomicReference<Write> write = new AtomicReference<>();
        AtomicReference<JSONObject> firstOperation = new AtomicReference<>();
        EnvironmentSettings.Rpc rpc = (method, request, callback) ->
                require(read.compareAndSet(null, new Read(method, request, callback)), "Unexpected duplicate read");
        ProviderMaintenancePage.Submit submit = (id, name, operation, result) ->
                require(write.compareAndSet(null, new Write(id, name, operation, result)), "Unexpected duplicate signed request");

        onMain(test, () -> EnvironmentSettings.show(activity, original, null, rpc, null, null, submit));
        onMain(test, () -> {
            click(entry);
            require(find(install, false) == null, "Do not offer installation from the cached machine");
            respond(read, "ListMachines", baseline);
            click(install);
            require(find(MACHINE, true) != null && find("@openai/codex @ " + VERSION, true) != null,
                    "Show the exact machine and package version before asking for confirmation");
            click(cancel);
        });
        onMain(test, () -> {
            require(read.get() == null && write.get() == null, "Backing out must have no effect");
            click(install);
            click(proceed);
        });
        onMain(test, () -> {
            require(write.get() == null, "Confirmation must wait for fresh data");
            respond(read, "ListMachines", changed);
            require(write.get() == null, "A changed target version must be reviewed, even if a namesake has the old one");
            click(refresh);
            respond(read, "ListMachines", baseline);
            click(install);
            click(proceed);
        });
        onMain(test, () -> {
            respond(read, "ListMachines", baseline);
            Write submitted = write.getAndSet(null);
            require(submitted != null && MACHINE.equals(submitted.machine) && NAME.equals(submitted.name),
                    "Dispatch only to the exact selected machine");
            JSONObject operation = submitted.operation;
            require(operation.length() == 5 && "install".equals(operation.optString("action"))
                            && "codex".equals(operation.optString("provider"))
                            && operation.optString("expectedVersion", "-").isEmpty()
                            && VERSION.equals(operation.optString("targetVersion"))
                            && operation.optString("requestId").matches("[A-Za-z0-9_-]{8,80}"),
                    "Pass only the exact five protocol fields to the signer");
            firstOperation.set(operation);
            submitted.result.complete(new JSONObject(), null);
            respond(read, "ListMachines", baseline);
            require(find(install, false) == null, "A delayed host status must not offer a duplicate install");
        });
        JSONObject waiting = list(namesake, machine(MACHINE, VERSION, "", false, false, receipt(firstOperation.get(), "waiting")));
        onMain(test, () -> {
            click(refresh);
            respond(read, "ListMachines", waiting);
            click(cancelMaintenance);
            require(read.get() == null && write.get() == null, "Opening the cancellation review must not dispatch");
        });
        pressConfirmedCancellation(test, cancelMaintenance, cancelExplanation, proceed);
        onMain(test, () -> {
            respond(read, "ListMachines", waiting);
            Write submitted = write.getAndSet(null);
            require(submitted != null && MACHINE.equals(submitted.machine)
                            && "cancel".equals(submitted.operation.optString("action"))
                            && firstOperation.get().optString("requestId").equals(submitted.operation.optString("requestId")),
                    "Cancellation must reference the exact pending request");
            submitted.result.complete(new JSONObject(), null);
            respond(read, "ListMachines", loggedOut);
            click(login);
        });
        inFocusedDialog(test, login, "codex login", window -> {
            View command = find(window, "codex login", false);
            require(command instanceof TextView text && text.isTextSelectable() && write.get() == null && read.get() == null,
                    "Login exposes a selectable fixed command without running it");
            pressPositive(window, ok);
        });
        inFocusedDialog(test, entry, check, window -> {
            View action = find(window, check, false);
            require(action != null && action.isEnabled() && action.performClick(), "Missing action: " + check);
        });
        onMain(test, () -> {
            respond(read, "ListMachines", loggedOut);
            Read requested = read.get();
            require(requested != null && "CheckAgents".equals(requested.method)
                            && requested.request.length() == 2 && MACHINE.equals(requested.request.optString("machineId"))
                            && Boolean.FALSE.equals(requested.request.opt("limits")) && write.get() == null,
                    "Check again checks only the chosen machine, without fetching limits or signing an operation");
            respond(read, "CheckAgents", new JSONObject());
            respond(read, "ListMachines", loggedIn);
        });
        inFocusedDialog(test, entry, signedIn, window -> {
            require(find(window, login, false) == null,
                    "Show sign-in only after receiving host state");
            pressPositive(window, ok);
        });
        inFocusedDialog(test, NAME, ui.t("Online", "在线"), window -> pressPositive(window, ok));
        verifyAutomaticUpdatesAndTest(test, activity, rpc, submit, read, write);
    }

    private static void verifyAutomaticUpdatesAndTest(Instrumentation test, Activity activity, EnvironmentSettings.Rpc rpc,
                                                       ProviderMaintenancePage.Submit submit, AtomicReference<Read> read,
                                                       AtomicReference<Write> write) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        String entry = ui.t("Install or sign in to coding agents", "安装或登录编码智能体");
        String enable = ui.t("Enable automatic updates", "开启自动更新") + " · Codex";
        String disable = ui.t("Disable automatic updates", "关闭自动更新") + " · Codex";
        String on = ui.t("Automatic updates: On", "自动更新：开启");
        String off = ui.t("Automatic updates: Off", "自动更新：关闭");
        String agentTest = ui.t("Test agent", "测试智能体") + " · Codex";
        String run = ui.t("Run test", "运行测试");
        String proceed = ui.t("Continue", "继续");
        String refresh = ui.t("Refresh provider status", "刷新代理状态");
        String cancel = activity.getString(android.R.string.cancel);
        String ok = activity.getString(android.R.string.ok);
        String disableEffect = ui.t("Stop new automatic updates", "停止为此代理安排新的自动更新");
        JSONObject initial = autoMachine(false, true, null);
        JSONObject ready = list(initial);
        JSONObject signedOut = list(autoMachine(true, false, null));
        AtomicReference<JSONObject> first = new AtomicReference<>();
        onMain(test, () -> EnvironmentSettings.show(activity, initial, null, rpc, null, null, submit));
        onMain(test, () -> {
            click(entry);
            respond(read, "ListMachines", ready);
            require(find(off, false) != null && find(disable, false) == null, "The current off state offers enabling");
            click(enable);
            require(find(ui.t("Allow this machine to install approved updates", "允许这台机器"), true) != null,
                    "Enabling explains automatic operation on the selected computer");
            click(proceed);
        });
        onMain(test, () -> {
            respond(read, "ListMachines", ready);
            Write attempt = write.getAndSet(null);
            require(attempt != null && "enable_auto".equals(attempt.operation.optString("action"))
                            && VERSION.equals(attempt.operation.optString("targetVersion"))
                            && VERSION.equals(attempt.operation.optString("expectedVersion")),
                    "Enable sends a signed, version-bound operation");
            first.set(attempt.operation);
            attempt.result.complete(null, "Fixture response lost");
            respond(read, "ListMachines", ready);
            require(read.get() == null && write.get() == null, "A lost response must not automatically retry");
            click(enable);
            click(proceed);
        });
        onMain(test, () -> {
            respond(read, "ListMachines", ready);
            Write attempt = write.getAndSet(null);
            require(attempt != null && first.get().optString("requestId").equals(attempt.operation.optString("requestId")),
                    "An explicit retry of the same pending action must use the same receipt ID");
            attempt.result.complete(new JSONObject(), null);
            respond(read, "ListMachines", ready);
            require(find(off, false) != null && find(on, false) == null && find(enable, false) == null,
                    "A successful RPC without updated host status does not change the setting or offer a duplicate");
        });
        JSONObject enabled = list(autoMachine(true, true, receipt(first.get(), "succeeded")));
        onMain(test, () -> {
            click(refresh);
            respond(read, "ListMachines", enabled);
            requireIdle(read, write, "Before opening the disable confirmation");
        });
        inFocusedDialog(test, entry, on, window -> {
            View action = find(window, disable, false);
            require(action != null && find(window, enable, false) == null,
                    "The host-reported enabled state offers disabling");
            require(action.isEnabled() && action.performClick(), "Missing action: " + disable);
        });
        AtomicReference<View> reviewed = new AtomicReference<>();
        inFocusedDialog(test, disable, MACHINE, true, window -> {
            View message = window.findViewById(android.R.id.message);
            require(message instanceof TextView detail && detail.getText().toString().contains(disableEffect),
                    "Disabling has its own confirmation and effect on the selected computer");
            requireIdle(read, write, "Opening the disable confirmation");
            View negative = window.findViewById(android.R.id.button2);
            require(negative instanceof TextView text && cancel.contentEquals(text.getText())
                            && negative.isEnabled() && negative.isShown() && negative.isLaidOut()
                            && negative.performClick(),
                    "Missing native Cancel in “" + disable + "” on " + MACHINE);
            reviewed.set(window);
        });
        awaitDismissed(test, reviewed.get(), disable);
        onMain(test, () -> {
            requireIdle(read, write, "Dismissing “" + disable + "” on " + MACHINE);
            click(agentTest);
            require(find(ui.t("Send one fixed prompt", "将在临时目录中发送一条固定提示词"), true) != null
                            && read.get() == null && write.get() == null,
                    "The user must approve the fixed one-turn probe");
            click(run);
        });
        onMain(test, () -> {
            respond(read, "ListMachines", signedOut);
            require(read.get() == null && write.get() == null && find(agentTest, false) == null,
                    "A provider signed out while confirmation was open must not receive a test");
            click(refresh);
            respond(read, "ListMachines", enabled);
            click(agentTest);
            click(run);
        });
        JSONObject testReply = new JSONObject().put("ok", true).put("reply", "ready").put("millis", 321);
        onMain(test, () -> {
            respond(read, "ListMachines", enabled);
            Read request = read.get();
            require(request != null && "TestMachineAgent".equals(request.method) && request.request.length() == 2
                            && MACHINE.equals(request.request.optString("machineId"))
                            && "codex".equals(request.request.optString("agent")) && write.get() == null,
                    "The test RPC must have only the selected machine and provider");
            respond(read, "TestMachineAgent", testReply);
            require(find(ui.t("Test passed in", "测试通过，用时"), true) != null && find("ready", false) != null
                            && read.get() == null && write.get() == null,
                    "Display the host result without issuing other calls");
            click(ok);
        });
        onMain(test, () -> click(ok));
    }

    private static JSONObject autoMachine(boolean enabled, boolean loggedIn, JSONObject receipt) throws Exception {
        JSONObject row = machine(MACHINE, VERSION, VERSION, true, loggedIn, receipt);
        JSONObject status = row.getJSONObject("status");
        status.getJSONArray("providerMaintenance").getJSONObject(0).put("autoUpdate", enabled);
        status.getJSONArray("methods").put("TestAgent");
        return row;
    }

    private static JSONObject machine(String id, String target, String managed, boolean available, boolean loggedIn,
                                      JSONObject receipt) throws Exception {
        JSONObject agent = new JSONObject().put("name", "codex").put("available", available).put("loggedIn", loggedIn);
        if (!available) agent.put("problem", "AGENT_PROBLEM_NOT_FOUND");
        JSONObject cap = new JSONObject().put("provider", "codex").put("package", target.isEmpty() ? "" : "@openai/codex")
                .put("targetVersion", target).put("managedVersion", managed).put("account", "fixture-user");
        JSONObject status = new JSONObject().put("agents", new JSONArray().put(agent))
                .put("providerMaintenance", new JSONArray().put(cap)).put("methods", new JSONArray().put("ListWorkspaces"));
        if (receipt != null) status.put("providerOperations", new JSONArray().put(receipt));
        return new JSONObject().put("machineId", id).put("machineName", NAME).put("online", true).put("status", status);
    }

    private static JSONObject list(JSONObject... machines) throws Exception {
        JSONArray rows = new JSONArray();
        for (JSONObject machine : machines) rows.put(machine);
        return new JSONObject().put("machines", rows);
    }

    private static JSONObject receipt(JSONObject operation, String phase) throws Exception {
        return new JSONObject().put("request", operation).put("phase", phase);
    }

    private static void respond(AtomicReference<Read> read, String expected, JSONObject response) {
        Read request = read.getAndSet(null);
        require(request != null && expected.equals(request.method), "Expected RPC " + expected);
        request.result.complete(response, null);
    }

    private static View find(String label, boolean substring) {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int i = windows.size() - 1; i >= 0; i--) {
            View view = find(windows.get(i), label, substring);
            if (view != null) return view;
        }
        return null;
    }

    private static View find(View view, String label, boolean substring) {
        if (view instanceof TextView text && (substring ? text.getText().toString().contains(label)
                : label.contentEquals(text.getText()))) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = find(group.getChildAt(i), label, substring);
                if (child != null) return child;
            }
        }
        return null;
    }

    private static void click(String label) {
        View view = find(label, false);
        require(view != null && view.performClick(), "Missing action: " + label);
    }

    private static void pressPositive(View window, String label) {
        View button = window.findViewById(android.R.id.button1);
        require(button instanceof TextView text && label.contentEquals(text.getText())
                && button.isEnabled() && button.performClick(), "Missing confirmation: " + label);
    }

    private static void pressConfirmedCancellation(Instrumentation test, String title, String explanation, String label) {
        long deadline = SystemClock.uptimeMillis() + 4_000;
        do {
            boolean[] pressed = {false};
            onMain(test, () -> {
                List<View> windows = WindowInspector.getGlobalWindowViews();
                View matching = null;
                for (int i = windows.size() - 1; i >= 0; i--) {
                    View window = windows.get(i);
                    if (!window.isAttachedToWindow() || !window.isShown()
                            || find(window, title, false) == null || find(window, explanation, true) == null) continue;
                    View positive = window.findViewById(android.R.id.button1);
                    if (!(positive instanceof TextView text) || !text.isShown() || !text.isEnabled()
                            || !label.contentEquals(text.getText())) continue;
                    if (matching == null || window.hasWindowFocus()) matching = window;
                    if (window.hasWindowFocus()) break;
                }
                if (matching != null) {
                    pressPositive(matching, label);
                    pressed[0] = true;
                }
            });
            if (pressed[0]) return;
            SystemClock.sleep(35);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Could not open the exact pending-maintenance cancellation confirmation.");
    }

    private static void inFocusedDialog(Instrumentation test, String title, String marker, Consumer<View> action) {
        inFocusedDialog(test, title, marker, false, action);
    }

    private static void inFocusedDialog(Instrumentation test, String title, String marker, boolean markerSubstring,
                                        Consumer<View> action) {
        // A parent can contain a row with the dialog’s title and its own OK button.
        // Wait for WindowManager to focus the window with both that title and its matching content.
        long deadline = SystemClock.uptimeMillis() + 4_000;
        do {
            boolean[] ran = {false};
            onMain(test, () -> {
                for (View window : WindowInspector.getGlobalWindowViews()) {
                    if (!window.isAttachedToWindow() || !window.isShown() || !window.hasWindowFocus()
                            || !titled(window, title) || find(window, marker, markerSubstring) == null) continue;
                    action.accept(window);
                    ran[0] = true;
                    break;
                }
            });
            if (ran[0]) return;
            SystemClock.sleep(35);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Could not see “" + marker + "” in “" + title + "”");
    }

    private static boolean titled(View window, String title) {
        int id = window.getResources().getIdentifier("alertTitle", "id", "android");
        View heading = id == 0 ? null : window.findViewById(id);
        if (heading == null) heading = window.findViewById(android.R.id.title);
        return heading instanceof TextView text && text.isShown() && title.contentEquals(text.getText());
    }

    private static void awaitDismissed(Instrumentation test, View window, String title) {
        long deadline = SystemClock.uptimeMillis() + 4_000;
        do {
            boolean[] detached = {false};
            onMain(test, () -> detached[0] = !window.isAttachedToWindow());
            if (detached[0]) return;
            SystemClock.sleep(35);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Native Cancel did not dismiss “" + title + "” on " + MACHINE);
    }

    private static void requireIdle(AtomicReference<Read> read, AtomicReference<Write> write, String phase) {
        Read pendingRead = read.get();
        Write pendingWrite = write.get();
        require(pendingRead == null && pendingWrite == null, phase + " must make no request; pending read="
                + (pendingRead == null ? "<none>" : pendingRead.method + " " + pendingRead.request)
                + ", pending signed operation=" + (pendingWrite == null ? "<none>"
                        : pendingWrite.machine + " " + pendingWrite.operation));
    }

    private static void onMain(Instrumentation test, Runnable check) {
        AtomicReference<Throwable> error = new AtomicReference<>();
        test.runOnMainSync(() -> {
            try {
                check.run();
            } catch (Throwable failure) {
                error.set(failure);
            }
        });
        if (error.get() != null) throw new AssertionError("Provider maintenance smoke failed", error.get());
        test.waitForIdleSync();
    }

    private static void require(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }
}
