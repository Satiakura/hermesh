package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.ListView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/** Exercises the real grant screens with a synthetic signed update and relay readback. */
final class GrantScopeEditInstrumentation {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String DEVICE = "device-fixture-primary";
    private static final String MACHINE = "m_bbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String SECOND = "m_cccccccccccccccccccccccc";
    private static final String GRANT = "g_scope_fixture";
    private static final String CLIENT = "c_dddddddddddddddddddddddd";
    private static final String LABEL = "Scoped Agent fixture";

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        String row = LABEL + " · " + ui.t("Offline", "离线");
        String edit = ui.t("Change What It Can Use…", "修改授权范围…");
        String projects = ui.t("Project IDs", "项目 ID");
        String date = Instant.now().plusSeconds(8 * 86400L).toString();
        JSONObject original = grant(date, 18, List.of("alpha"));
        JSONObject returned = grant(date, 19, List.of("alpha", "beta"));
        JSONObject world = world(DEVICE, original);
        AtomicReference<JSONObject> active = new AtomicReference<>(world);
        AtomicReference<JSONObject> relay = new AtomicReference<>(original);
        AtomicReference<Runnable> dismiss = new AtomicReference<>();
        AtomicInteger writes = new AtomicInteger();
        GrantsPage.Rpc rpc = (method, request, reply) -> {
            switch (method) {
                case "ListMachines" -> reply.complete(HerService.fields("machines",
                        new JSONArray().put(machine(MACHINE)).put(machine(SECOND))), null);
                case "ListProjects" -> reply.complete(HerService.fields("projects", new JSONArray()
                        .put(HerService.fields("machineId", MACHINE, "projectId", "alpha"))
                        .put(HerService.fields("machineId", SECOND, "projectId", "beta"))), null);
                case "ListClients" -> reply.complete(HerService.fields("clients", new JSONArray().put(relay.get())), null);
                case GrantsPage.UPDATE_SCOPE -> {
                    require(writes.incrementAndGet() == 1 && request.length() == 8
                            && OWNER.equals(request.opt("owner")) && DEVICE.equals(request.opt("device"))
                            && GRANT.equals(request.opt("grantId")) && CLIENT.equals(request.opt("clientId"))
                            && "18".equals(request.opt("expectedVersion"))
                            && exact(request.optJSONArray("machineIds"), MACHINE, SECOND)
                            && exact(request.optJSONArray("projectIds"), "alpha", "beta")
                            && exact(request.optJSONArray("agents"), "codex"),
                            "signs only the reviewed three scopes on the exact prior client revision");
                    relay.set(returned);
                    reply.complete(HerService.fields("grantVersion", "19", "acks", new JSONArray()), null);
                }
                default -> throw new AssertionError("Unexpected grant fixture call " + method);
            }
        };
        try {
            onMain(test, () -> dismiss.set(GrantsPage.show(activity, world, rpc, active::get, ignored -> {})));
            openProjects(test, row, edit, projects);
            onMain(test, () -> {
                ListView list = choices();
                require(list != null && list.isItemChecked(1), "the existing project stays selected");
                item(list, 1);
                require(!latest().findViewById(android.R.id.button1).isEnabled(),
                        "clearing the last selected project never silently changes it to All");
                item(list, 1);
                item(list, 2);
                press(android.R.id.button1);
            });
            onMain(test, () -> {
                require(findText(projects + ": alpha, beta") != null, "the actual project IDs are visible before signing");
                relay.set(grant(date, 20, List.of("alpha")));
                press(android.R.id.button1);
                require(writes.get() == 0 && findText(ui.t("This grant changed. Open it again before editing.",
                        "此授权已更改，请重新打开再编辑。")) != null, "the old review cannot submit a changed grant");
                dismiss.get().run();
                relay.set(original);
                dismiss.set(GrantsPage.show(activity, world, rpc, active::get, ignored -> {}));
            });
            openProjects(test, row, edit, projects);
            onMain(test, () -> {
                item(choices(), 2);
                press(android.R.id.button1);
            });
            onMain(test, () -> {
                require(findText(projects + ": alpha, beta") != null, "both projects are explicitly reviewed");
                View old = latest().findViewById(android.R.id.button1);
                active.set(world("different-fixture-device", original));
                old.performClick();
                require(writes.get() == 0, "an old dialog cannot sign for a different trusted device");
                active.set(world);
                old.performClick();
                require(writes.get() == 0, "a form already invalidated by another device cannot be reused");
            });
            openProjects(test, row, edit, projects);
            onMain(test, () -> {
                item(choices(), 2);
                press(android.R.id.button1);
            });
            onMain(test, () -> {
                press(android.R.id.button1);
                require(writes.get() == 1 && findText(ui.t("Grant access updated.", "授权范围已更新。")) != null,
                        "the exact local receipt and post-sign readback confirm the new scope");
            });
        } finally {
            if (dismiss.get() != null) onMain(test, dismiss.get());
        }
    }

    private static void openProjects(Instrumentation test, String row, String edit, String projects) {
        onMain(test, () -> click(row));
        onMain(test, () -> click(edit));
        onMain(test, () -> click(projects + ": alpha"));
    }

    private static JSONObject world(String device, JSONObject grant) {
        return HerService.fields("status", HerService.fields("ownerId", OWNER, "deviceKeyId", device, "relayConnected", true),
                "clients", new JSONArray().put(grant),
                "machines", new JSONArray().put(machine(MACHINE)).put(machine(SECOND)));
    }

    private static JSONObject machine(String id) {
        return HerService.fields("machineId", id, "machineName", "Test computer", "online", true,
                "status", HerService.fields("agents", new JSONArray().put(
                        HerService.fields("name", "codex", "loggedIn", true, "available", true))));
    }

    private static JSONObject grant(String expiry, long version, List<String> projects) {
        return HerService.fields("grantId", GRANT, "clientId", CLIENT, "label", LABEL,
                "grantVersion", Long.toString(version), "expiresAt", expiry, "spec",
                HerService.fields("label", LABEL, "machineIds", new JSONArray(List.of(MACHINE, SECOND)),
                        "projectIds", new JSONArray(projects), "agents", new JSONArray().put("codex"),
                        "taskVisibility", "TASK_VISIBILITY_ALL", "maxRuntimeMode", "RUNTIME_MODE_AUTO_EDITS",
                        "maxConcurrentSessions", 3));
    }

    private static boolean exact(JSONArray actual, String... expected) {
        if (actual == null || actual.length() != expected.length) return false;
        for (int i = 0; i < expected.length; i++) if (!expected[i].equals(actual.opt(i))) return false;
        return true;
    }

    private static void click(String label) {
        View view = findText(label);
        require(view != null && view.performClick(), "opens " + label);
    }

    private static void press(int id) {
        View button = latest().findViewById(id);
        require(button != null && button.isEnabled() && button.performClick(), "presses the dialog button");
    }

    private static void item(ListView list, int position) {
        View row = list.getChildAt(position - list.getFirstVisiblePosition());
        require(row != null && list.performItemClick(row, position, list.getAdapter().getItemId(position)),
                "toggles an exact visible scope choice");
    }

    private static View findText(String label) {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int i = windows.size() - 1; i >= 0; i--) {
            View found = find(windows.get(i), view -> view instanceof TextView text && label.contentEquals(text.getText()));
            if (found != null) return found;
        }
        return null;
    }

    private static View find(View view, Predicate<View> matches) {
        if (view == null || !view.isShown()) return null;
        if (matches.test(view)) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View result = find(group.getChildAt(i), matches);
                if (result != null) return result;
            }
        }
        return null;
    }

    private static View latest() {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int i = windows.size() - 1; i >= 0; i--) {
            View found = windows.get(i);
            if (found.isShown()) return found;
        }
        throw new AssertionError("No visible grant window");
    }

    private static ListView choices() { return (ListView) find(latest(), view -> view instanceof ListView); }

    private static void onMain(Instrumentation test, Runnable action) {
        test.runOnMainSync(action);
        test.waitForIdleSync();
    }

    private static void require(boolean result, String detail) {
        if (!result) throw new AssertionError("Grant scope editor: " + detail);
    }
}
