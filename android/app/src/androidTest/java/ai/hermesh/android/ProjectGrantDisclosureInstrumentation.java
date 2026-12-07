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

import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/** Drives the production folder browser and Add project confirmation without an account or network. */
final class ProjectGrantDisclosureInstrumentation {
    private static final String MACHINE = "m_abcdefghijklmnopqrstuvwx";
    private static final String ALPHA = "alpha-sample", BETA = "beta-sample", GAMMA = "gamma-sample";
    private static final String WILDCARD = "Everywhere Agent", NAMED = "Named Agent";
    private static final String SETTINGS = "Grant disclosure fixture";

    private ProjectGrantDisclosureInstrumentation() {}

    static void run(Instrumentation test, Activity activity) {
        Fixture f = new Fixture(test, activity);
        main(test, f::show);
        Read alpha = f.select(ALPHA);
        main(test, () -> {
            f.checkWaiting();
            alpha.result.complete(grants(WILDCARD, NAMED), null);
            require(f.addButton().isEnabled(), "a verified result should enable explicit Add");
            require(f.hasText(f.ui.t(WILDCARD + " may use every project on this computer, including this one once added.",
                    WILDCARD + " 获准访问这台电脑上的所有项目，包括添加后的这个项目。")),
                    "the actual confirmation must show the agent authorized for every project");
            require(f.hasText(f.ui.t(NAMED + " may use a project called “" + ALPHA + "”, including this folder once added.",
                    NAMED + " 获准访问名为「" + ALPHA + "」的项目，包括添加后的这个目录。")),
                    "the actual confirmation must disclose the explicitly named project and agent");
            require(f.writes == 0, "completing the disclosure must not add a project");
        });
        f.cancelReview("Cancel verified disclosure");
        main(test, () -> require(f.writes == 0, "Cancel after verified grants must not add a project"));

        Read late = f.select(ALPHA);
        main(test, f::checkWaiting);
        f.cancelReview("Cancel pending disclosure");
        Read current = f.select(BETA);
        main(test, () -> {
            f.checkWaiting();
            late.result.complete(grants("Stale wildcard", "Stale named"), null);
            f.checkWaiting();
            require(!f.hasText(value -> value.contains("Stale wildcard") || value.contains("Stale named")),
                    "a late Alpha result must not appear on Beta or unlock confirmation");
            current.result.complete(grants(null, null), null);
            require(f.addButton().isEnabled() && !f.hasText(f.pending) && !f.hasText(f.unavailable),
                    "a verified empty result is distinct from an unavailable check");
            require(!f.hasText(value -> value.contains(WILDCARD) || value.contains(NAMED)
                    || value.contains("Stale wildcard") || value.contains("Stale named")),
                    "a verified empty result must not keep grants from a different selection");
            require(f.writes == 0, "only the explicit Add button may send a write");
        });
        f.press(f.add, f.fullPath(BETA), button(android.R.id.button1, f.add), "Confirm Beta");
        main(test, () -> {
            Rpc add = f.take("AddProject");
            require(f.writes == 1 && BETA.equals(add.fields.opt("projectId"))
                            && f.fullPath(BETA).equals(add.fields.opt("path"))
                            && "WORKSPACE_IN_PLACE".equals(add.fields.opt("workspace")),
                    "confirming Beta must add exactly the selected verified folder on the chosen machine");
            add.result.complete(new JSONObject(), null);
        });

        Read gamma = f.select(GAMMA);
        main(test, () -> {
            f.checkWaiting();
            gamma.result.complete(null, "Untrusted backend details");
            require(f.addButton().isEnabled() && f.hasText(f.unavailable) && !f.hasText(f.pending)
                            && !f.hasText("Untrusted backend details"),
                    "an unavailable result must show the uncertainty rather than report empty grants or backend details");
        });
        f.cancelReview("Cancel unavailable disclosure");
        main(test, () -> require(f.writes == 1 && f.operations.isEmpty() && f.reads.isEmpty(),
                "only explicitly confirmed Beta should have written; no pending operations remain (writes=" + f.writes
                        + ", pending RPCs=" + f.operations.stream().map(call -> call.method + " " + call.fields)
                                .collect(java.util.stream.Collectors.toList())
                        + ", pending grant reads=" + f.reads.stream().map(read -> read.machine + "/" + read.project)
                                .collect(java.util.stream.Collectors.toList()) + ")"));
        f.press(SETTINGS, null, button(android.R.id.button1, f.ok), "Close environment settings");
    }

    private record Rpc(String method, JSONObject fields, EnvironmentSettings.Result result) {}
    private record Read(String machine, String project, EnvironmentSettings.Result result) {}

    private static final class Fixture {
        final Instrumentation test;
        final Activity activity;
        final HermeshUi ui;
        final String add, browse, choose, cancel, ok, pending, unavailable;
        final ArrayDeque<Rpc> operations = new ArrayDeque<>();
        final ArrayDeque<Read> reads = new ArrayDeque<>();
        String selectedProject;
        int writes;

        Fixture(Instrumentation test, Activity activity) {
            this.test = test;
            this.activity = activity;
            ui = new HermeshUi(activity);
            add = ui.t("Add project", "添加项目");
            browse = ui.t("Browse folders", "浏览目录");
            choose = ui.t("Choose this folder", "选择此目录");
            cancel = activity.getString(android.R.string.cancel);
            ok = activity.getString(android.R.string.ok);
            pending = ui.t("Checking existing agent grants…", "正在核验现有智能体授权…");
            unavailable = ui.t("Could not check existing agent grants. This project may already be covered.",
                    "无法核验现有智能体授权。此项目可能已在授权范围内。");
        }

        void show() {
            JSONObject machine = HerService.fields("machineId", MACHINE, "machineName", SETTINGS,
                    "online", true, "status", HerService.fields("platform", "linux"));
            EnvironmentSettings.show(activity, machine, new JSONArray(), (method, fields, result) -> {
                require("ListMachineFolders".equals(method) || "AddProject".equals(method),
                        "Unexpected RPC during grant disclosure: " + method);
                operations.add(new Rpc(method, fields, result));
                if ("AddProject".equals(method)) writes++;
            }, null, null, null, (machineId, project, result) -> reads.add(new Read(machineId, project, result)));
        }

        Read select(String project) {
            press(SETTINGS, null, view -> view.isClickable() && text(add).test(view),
                    "Open folder browser from environment settings");
            String home = "/home/fixture";
            String childPath = "~/" + project;
            selectedProject = project;
            main(test, () -> {
                Rpc root = take("ListMachineFolders");
                require("~".equals(root.fields.opt("path")), "the browser should start at the machine's home folder");
                root.result.complete(HerService.fields("path", "~", "fullPath", home,
                        "folders", new JSONArray().put(HerService.fields("name", project, "path", childPath))), null);
            });
            press(browse, home, view -> view.isClickable() && text(project + " ›").test(view), "Open " + project);
            main(test, () -> {
                Rpc child = take("ListMachineFolders");
                require(childPath.equals(child.fields.opt("path")), "the browser must select the exact folder");
                require(reads.isEmpty(), "the grant disclosure should start after choosing a folder");
                child.result.complete(HerService.fields("path", childPath, "fullPath", fullPath(project)), null);
            });
            press(browse, fullPath(project), view -> view.isClickable() && text(choose).test(view), "Choose " + project);
            AtomicReference<Read> selected = new AtomicReference<>();
            main(test, () -> {
                Read read = reads.poll();
                require(read != null && MACHINE.equals(read.machine) && project.equals(read.project) && reads.isEmpty(),
                        "the read must use the selected computer and calculated project ID exactly");
                selected.set(read);
            });
            return selected.get();
        }

        String fullPath(String project) { return "/home/fixture/" + project; }

        View addButton() {
            View found = find(confirmWindow(), button(android.R.id.button1, add));
            require(found != null, "The confirmation Add button should stay visible");
            return found;
        }

        View confirmWindow() {
            View root = dialog(add, fullPath(selectedProject), false);
            require(root != null, "Missing confirmation for " + selectedProject);
            return root;
        }

        boolean hasText(String label) { return hasText(label::equals); }

        boolean hasText(Predicate<String> match) {
            return find(confirmWindow(), view -> view instanceof TextView text
                    && match.test(text.getText().toString())) != null;
        }

        void cancelReview(String phase) {
            String path = fullPath(selectedProject);
            press(add, path, button(android.R.id.button2, cancel), phase);
            await(test, phase + ": confirmation did not dismiss for " + path, () -> dialog(add, path, false) == null);
        }

        void press(String title, String body, Predicate<View> target, String phase) {
            await(test, phase + ": no focused action in " + title + (body == null ? "" : " for " + body), () -> {
                View view = find(dialog(title, body, true), target);
                if (view == null || !view.isEnabled() || !view.isLaidOut()) return false;
                require(view.performClick(), phase + ": action did not handle the click");
                return true;
            });
        }

        void checkWaiting() {
            require(hasText(pending) && !addButton().isEnabled() && !hasText(unavailable),
                    "Add must be disabled until the selected project's disclosure finishes");
            require(operations.isEmpty(), "checking disclosure must not send the Add mutation");
        }

        Rpc take(String method) {
            Rpc call = operations.poll();
            require(call != null && method.equals(call.method) && MACHINE.equals(call.fields.opt("machineId")),
                    "Expected " + method + " scoped to the selected machine; got " + call);
            return call;
        }
    }

    private static JSONObject grants(String wildcard, String named) {
        JSONArray all = new JSONArray(), direct = new JSONArray();
        if (wildcard != null) all.put(wildcard);
        if (named != null) direct.put(named);
        return HerService.fields("allProjects", all, "namedProject", direct);
    }

    private static Predicate<View> button(int id, String label) {
        return view -> view.getId() == id && text(label).test(view);
    }

    private static Predicate<View> text(String value) {
        return view -> view instanceof TextView text && value.contentEquals(text.getText());
    }

    private static View dialog(String title, String body, boolean focused) {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int i = windows.size() - 1; i >= 0; i--) {
            View root = windows.get(i);
            if (!root.isAttachedToWindow() || !root.isShown() || focused && !root.hasWindowFocus()) continue;
            int titleId = root.getResources().getIdentifier("alertTitle", "id", "android");
            View heading = titleId == 0 ? null : root.findViewById(titleId);
            if (heading == null) heading = root.findViewById(android.R.id.title);
            if (text(title).test(heading) && (body == null || find(root, text(body)) != null)) return root;
        }
        return null;
    }

    private static void await(Instrumentation test, String phase, BooleanSupplier action) {
        long deadline = SystemClock.uptimeMillis() + 4000;
        do {
            boolean[] ready = {false};
            main(test, () -> ready[0] = action.getAsBoolean());
            if (ready[0]) return;
            SystemClock.sleep(30);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Project grant disclosure fixture: " + phase);
    }

    private static View find(View view, Predicate<View> match) {
        if (view == null || !view.isShown()) return null;
        if (match.test(view)) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = find(group.getChildAt(i), match);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void main(Instrumentation test, Runnable work) {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        test.runOnMainSync(() -> {
            try { work.run(); }
            catch (Throwable error) { failure.set(error); }
        });
        test.waitForIdleSync();
        if (failure.get() != null) throw new AssertionError("Project grant disclosure fixture failed", failure.get());
    }

    private static void require(boolean ok, String error) { if (!ok) throw new AssertionError(error); }
}
