package ai.hermesh.android;

import static ai.hermesh.android.EnvironmentSettings.ScreenState.*;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.atomic.AtomicReference;

final class ScreenEntryCases {
    private static final String MACHINE = "m_abcdefghijklmnopqrstuvwx";

    private record Launch(String machineId, boolean interactive) {}
    private record PolicyChange(String machineId, boolean enabled, EnvironmentSettings.Result result) {}

    static void verify() throws Exception {
        JSONObject picture = new JSONObject().put("available", true).put("way", "darwin").put("canControl", false);
        check(READY, machine(true, false, picture), "Screen Recording is enough for a view-only connection");
        check(OFFLINE, machine(false, false, picture), "Offline cannot launch");
        check(HIDDEN, machine(true, true, picture), "This device is not a remote target");
        check(HIDDEN, machine(true, false, picture).put("machineId", "https://example.invalid/"), "Not a trusted MachineID");
        check(HIDDEN, machine(true, false, null), "No desktop advertised");
        check(DISABLED, machine(true, false, screen("available", false).put("off", true)), "Respect machine's off policy");
        check(LOCKED, machine(true, false, screen("error", "locked")), "Unlock on the machine");
        check(SCREEN_PERMISSION, machine(true, false, screen("error", "screen_recording")), "No screen permission");
        check(CONSENT, machine(true, false, screen("error", "consent")), "No host consent");
        check(BUSY, machine(true, false, screen("viewer", "Another device")), "Do not take over another viewer");
        check(UNAVAILABLE, machine(true, false, screen("error", "new_error")), "An unknown viewer error must fail closed");
        check(UNAVAILABLE, machine(true, false, screen("available", false)), "Advertised but unavailable");
        require(!EnvironmentSettings.canControlScreen(machine(true, false, picture)), "Viewing does not imply control");
        require(!EnvironmentSettings.canControlScreen(machine(true, false, screen("canControl", "true"))),
                "A non-boolean capability must not enable control");
        JSONObject interactive = screen("canControl", true);
        require(EnvironmentSettings.canControlScreen(machine(true, false, interactive)), "A ready host can allow control");
        require(!EnvironmentSettings.canControlScreen(machine(false, false, interactive)), "Cannot control offline machines");
        require(!EnvironmentSettings.canControlScreen(machine(true, true, interactive)), "Cannot control the local device");
        require(!EnvironmentSettings.canControlScreen(machine(true, false, interactive.put("viewer", "Fixture viewer"))),
                "Capability does not allow taking over an occupied screen");
        require(Boolean.TRUE.equals(EnvironmentSettings.screenPolicyEnabled(machine(true, false, picture))),
                "A host advertising a screen with the default off flag reports an enabled policy");
        require(Boolean.FALSE.equals(EnvironmentSettings.screenPolicyEnabled(machine(true, false, screen("off", true)))),
                "A host may show Remote Desktop as disabled");
        require(Boolean.TRUE.equals(EnvironmentSettings.screenPolicyEnabled(machine(true, false, screen("error", "locked")))),
                "A temporarily locked screen does not change the policy");
        require(EnvironmentSettings.screenPolicyEnabled(machine(true, false, screen("off", "false"))) == null
                        && EnvironmentSettings.screenPolicyEnabled(machine(true, true, picture)) == null
                        && EnvironmentSettings.screenPolicyEnabled(machine(true, false, null)) == null,
                "Do not interpret malformed, local or absent status as an editable setting");
        JSONObject selected = machine(true, false, picture);
        JSONObject namesake = machine(true, false, interactive).put("machineId", "m_bcdefghijklmnopqrstuvwxy");
        require(MainActivity.screenShortcutTarget(list(namesake, selected), MACHINE) == selected,
                "A session shortcut must use its own exact reachable machine");
        require(MainActivity.screenShortcutTarget(list(namesake), MACHINE) == null
                        && MainActivity.screenShortcutTarget(list(namesake, machine(false, false, picture)), MACHINE) == null,
                "A missing or offline shortcut target may not select a different machine");
    }

    static void verifyUi(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        String button = ui.t("View remote screen", "查看远程屏幕");
        String control = ui.t("Control remote desktop", "控制远程桌面");
        String revoked = ui.t("This machine no longer allows remote control. You can still view its screen.",
                "这台机器已不允许远程控制。你仍可以查看它的屏幕。");
        String busy = ui.t("Another trusted device is already viewing this screen.", "另一台受信设备正在查看此屏幕。");
        String ok = activity.getString(android.R.string.ok);
        JSONObject ready = machine(true, false, screen("canControl", false)).put("machineName", "Screen fixture");
        JSONObject interactive = machine(true, false, screen("canControl", true)).put("machineName", "Screen fixture");
        JSONObject another = machine(true, false, screen("canControl", true))
                .put("machineId", "m_bcdefghijklmnopqrstuvwxy").put("machineName", "Screen fixture");
        JSONObject taken = machine(true, false, screen("viewer", "Fixture viewer")).put("machineName", "Screen fixture");
        JSONObject busyList = list(another, taken);
        JSONObject readyList = list(another, ready);
        JSONObject interactiveList = list(another, interactive);
        AtomicReference<EnvironmentSettings.Result> reply = new AtomicReference<>();
        AtomicReference<Launch> opened = new AtomicReference<>();
        EnvironmentSettings.Rpc rpc = (method, request, callback) -> {
            require("ListMachines".equals(method) && request.length() == 0 && reply.compareAndSet(null, callback),
                    "The screen entry must only read the machine list");
        };
        EnvironmentSettings.ScreenLaunch launch = (id, mode) -> require(opened.compareAndSet(null, new Launch(id, mode)),
                "One tap must open at most one screen");
        Runnable show = () -> EnvironmentSettings.show(activity, ready, null, rpc, launch);
        onMain(test, show);
        awaitButton(test, button);
        onMain(test, () -> {
            require(find(control) == null, "Do not offer control with Screen Recording permission alone");
            click(button);
            require(opened.get() == null, "Do not open before the workspace responds");
            complete(reply, busyList);
            require(opened.get() == null && find(busy) != null && find(button) == null,
                    "A newly occupied machine must be blocked even with another available namesake");
            click(ok);
        });
        onMain(test, show);
        awaitButton(test, button);
        onMain(test, () -> {
            click(button);
            click(ok);
        });
        onMain(test, () -> {
            complete(reply, readyList);
            require(opened.get() == null, "Closing the sheet must cancel a pending launch");
        });
        onMain(test, show);
        awaitButton(test, button);
        onMain(test, () -> {
            click(button);
            complete(reply, interactiveList);
            require(new Launch(MACHINE, false).equals(opened.getAndSet(null)),
                    "Tapping View stays read-only even if fresh status now allows control");
        });

        Runnable showInteractive = () -> EnvironmentSettings.show(activity, interactive, null, rpc, launch);
        onMain(test, showInteractive);
        awaitButton(test, control);
        onMain(test, () -> {
            require(find(button) != null, "An interactive machine must still offer read-only viewing");
            click(control);
            require(opened.get() == null, "Do not control before the workspace responds");
            complete(reply, readyList);
            require(opened.get() == null && find(revoked) != null && find(button) != null && find(control) == null,
                    "Revocation must block control without opening a different mode or using a namesake");
            click(ok);
        });
        onMain(test, showInteractive);
        awaitButton(test, control);
        onMain(test, () -> {
            click(control);
            complete(reply, interactiveList);
            require(new Launch(MACHINE, true).equals(opened.get()),
                    "Only the explicit Control action can open the selected machine in interactive mode");
        });
        verifyPolicyUi(test, activity, rpc, reply, another);
    }

    private static void verifyPolicyUi(Instrumentation test, Activity activity, EnvironmentSettings.Rpc rpc,
                                       AtomicReference<EnvironmentSettings.Result> reply, JSONObject another) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        String turnOff = ui.t("Turn off remote desktop", "关闭远程桌面");
        String turnOn = ui.t("Turn on remote desktop", "开启远程桌面");
        String confirmOff = ui.t("Turn off", "关闭");
        String confirmOn = ui.t("Turn on", "开启");
        String policyOn = ui.t("Remote desktop is on", "远程桌面已开启");
        String policyOff = ui.t("Remote desktop is off", "远程桌面已关闭");
        String refresh = ui.t("Refresh remote desktop status", "刷新远程桌面状态");
        String stopEffect = ui.t("This ends any active remote desktop session and blocks new ones until Remote Desktop is turned back on.",
                "这会结束当前的远程桌面会话。重新开启前，无法开始新的远程桌面会话。");
        String enableEffect = ui.t("Trusted devices can view this machine’s screen and control it if the host permits. This does not grant system permissions or start a session.",
                "受信任的设备可以查看这台电脑，并在主机允许时操作它。开启后不会授予系统权限，也不会启动会话。");
        String cancel = activity.getString(android.R.string.cancel);
        String ok = activity.getString(android.R.string.ok);
        JSONObject occupied = machine(true, false, screen("viewer", "Fixture viewer")).put("machineName", "Screen fixture");
        JSONObject disabled = machine(true, false, screen("off", true).put("available", false))
                .put("machineName", "Screen fixture");
        JSONObject occupiedList = list(another, occupied);
        JSONObject disabledList = list(another, disabled);
        JSONObject enabledList = list(another, machine(true, false, screen("canControl", true)));
        AtomicReference<PolicyChange> applied = new AtomicReference<>();
        EnvironmentSettings.ScreenPolicyChange apply = (id, enabled, done) ->
                require(applied.compareAndSet(null, new PolicyChange(id, enabled, done)), "Duplicate policy write");
        onMain(test, () -> EnvironmentSettings.show(activity, occupied, null, rpc, null, apply));
        awaitButton(test, turnOff);
        onMain(test, () -> {
            require(find(policyOn) != null, "Show reported enabled policy even during an active session");
            click(turnOff);
        });
        awaitButton(test, confirmOff);
        onMain(test, () -> {
            require(find(stopEffect) != null && applied.get() == null && reply.get() == null,
                    "Explain the active-session impact before requesting a change");
            click(cancel);
        });
        onMain(test, () -> require(applied.get() == null && reply.get() == null, "Cancel must not send a request"));

        confirmPolicy(test, turnOff, confirmOff);
        onMain(test, () -> {
            require(applied.get() == null, "Confirmation must wait for the exact machine's fresh status");
            complete(reply, occupiedList);
            completePolicy(applied, false);
            require(find(policyOff) == null, "A successful RPC alone must not be reported as verified");
            complete(reply, disabledList);
            require(find(policyOff) != null && find(turnOn) != null, "Display the confirmed OFF policy and the next action");
        });

        onMain(test, () -> click(turnOn));
        awaitButton(test, confirmOn);
        onMain(test, () -> {
            require(find(enableEffect) != null, "Explain which access enabling permits");
            click(confirmOn);
        });
        onMain(test, () -> {
            complete(reply, enabledList);
            require(applied.get() == null && find(policyOn) != null, "An already matching exact target needs no write");
            click(ok);
        });

        onMain(test, () -> EnvironmentSettings.show(activity, disabled, null, rpc, null, apply));
        confirmPolicy(test, turnOn, confirmOn);
        onMain(test, () -> {
            complete(reply, disabledList);
            completePolicy(applied, true);
            complete(reply, disabledList);
            require(find(policyOn) == null && find(policyOff) == null && find(turnOn) == null && find(refresh) != null,
                    "A stale readback must leave the policy unverified and hide stale controls");
            click(refresh);
            complete(reply, enabledList);
            require(find(policyOn) != null && find(turnOff) != null, "A fresh host result verifies the policy");
            click(ok);
        });

        onMain(test, () -> EnvironmentSettings.show(activity, occupied, null, rpc, null, apply));
        confirmPolicy(test, turnOff, confirmOff);
        onMain(test, () -> {
            complete(reply, occupiedList);
            String denied = "Fixture: the machine rejected the signed policy change.";
            takePolicy(applied, false).result().complete(null, denied);
            require(find(denied) != null && find(policyOn) != null && find(policyOff) == null && reply.get() == null,
                    "A rejected mutation reports the error and keeps the verified policy without implying success");
            click(ok);
        });
    }

    private static void confirmPolicy(Instrumentation test, String action, String confirm) {
        awaitButton(test, action);
        onMain(test, () -> click(action));
        awaitButton(test, confirm);
        onMain(test, () -> click(confirm));
    }

    private static void completePolicy(AtomicReference<PolicyChange> applied, boolean expected) {
        takePolicy(applied, expected).result().complete(new JSONObject(), null);
    }

    private static PolicyChange takePolicy(AtomicReference<PolicyChange> applied, boolean expected) {
        PolicyChange change = applied.getAndSet(null);
        require(change != null && MACHINE.equals(change.machineId()) && expected == change.enabled(),
                "Apply the verified policy change only to the selected machine ID");
        return change;
    }

    private static void awaitButton(Instrumentation test, String text) {
        AtomicReference<View> view = new AtomicReference<>();
        long deadline = SystemClock.uptimeMillis() + 4000;
        do {
            test.runOnMainSync(() -> view.set(find(text)));
            if (view.get() != null) return;
            SystemClock.sleep(40);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("The dialog did not display " + text);
    }

    private static void complete(AtomicReference<EnvironmentSettings.Result> reply, JSONObject rows) {
        EnvironmentSettings.Result callback = reply.getAndSet(null);
        require(callback != null, "Expected a request for the current machine status");
        callback.complete(rows, null);
    }

    private static JSONObject list(JSONObject... machines) throws Exception {
        JSONArray rows = new JSONArray();
        for (JSONObject machine : machines) rows.put(machine);
        return new JSONObject().put("machines", rows);
    }

    private static void onMain(Instrumentation test, Runnable action) {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        test.runOnMainSync(() -> {
            try {
                action.run();
            } catch (Throwable error) {
                failure.set(error);
            }
        });
        if (failure.get() != null) throw new AssertionError(failure.get().getMessage(), failure.get());
        test.waitForIdleSync();
    }

    private static void click(String text) {
        View view = find(text);
        require(view != null && view.performClick(), "Could not click " + text);
    }

    private static View find(String text) {
        var windows = WindowInspector.getGlobalWindowViews();
        for (int i = windows.size() - 1; i >= 0; i--) {
            View view = find(windows.get(i), text);
            if (view != null) return view;
        }
        return null;
    }

    private static View find(View view, String text) {
        if (view instanceof TextView label && view.isShown() && text.contentEquals(label.getText())) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View match = find(group.getChildAt(i), text);
                if (match != null) return match;
            }
        }
        return null;
    }

    private static JSONObject screen(String key, Object value) throws Exception {
        return new JSONObject().put("available", true).put("way", "darwin").put(key, value);
    }

    private static JSONObject machine(boolean online, boolean local, JSONObject screen) throws Exception {
        JSONObject status = new JSONObject();
        if (screen != null) status.put("screen", screen);
        return new JSONObject().put("machineId", MACHINE).put("online", online)
                .put("local", local).put("status", status);
    }

    private static void check(EnvironmentSettings.ScreenState expected, JSONObject machine, String description) {
        EnvironmentSettings.ScreenState actual = EnvironmentSettings.screenState(machine);
        require(expected == actual, description + " (" + actual + ")");
    }

    private static void require(boolean condition, String note) {
        if (!condition) throw new AssertionError(note);
    }
}
