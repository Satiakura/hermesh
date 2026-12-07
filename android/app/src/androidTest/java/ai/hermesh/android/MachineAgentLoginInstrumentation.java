package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.view.View;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

import static ai.hermesh.android.HerModelKeyInstrumentation.action;
import static ai.hermesh.android.HerModelKeyInstrumentation.await;
import static ai.hermesh.android.HerModelKeyInstrumentation.showing;
import static ai.hermesh.android.HerModelKeyInstrumentation.window;
import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Uses the real coding agent settings panel and guide, with two same-named computers. */
final class MachineAgentLoginInstrumentation {
    private static final String SELECTED = "m_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String OTHER = "m_bbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String NAME = "Fixture computer";

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        String settings = ui.t("Coding agents", "编码智能体");
        String guide = ui.t("Sign in to Codex", "登录 Codex");
        String stillSignedOut = ui.t("Still signed out. Finish signing in on this computer, then check again.",
                "仍未登录。请先在这台电脑上完成登录，再重新检查。");
        String unverified = ui.t("Could not verify sign-in on this computer. Try again when it is connected.",
                "无法核实这台电脑的登录状态。请确认连接后重试。");
        List<EnvironmentSettings.Result> probes = new ArrayList<>();
        int[] reads = {0};
        boolean[] selectedSignedIn = {false};
        EnvironmentSettings.Rpc rpc = (method, request, done) -> {
            if ("ListMachines".equals(method)) {
                require(request.length() == 0, "Lists machines through the read-only settings route.");
                reads[0]++;
                done.complete(fields("machines", new JSONArray()
                        .put(machine(OTHER, true)).put(machine(SELECTED, selectedSignedIn[0]))), null);
            } else {
                require("CheckAgents".equals(method) && request.length() == 2
                                && SELECTED.equals(request.opt("machineId")) && Boolean.FALSE.equals(request.opt("limits")),
                        "Checks only the selected same-named machine and omits quota probing.");
                probes.add(done);
            }
        };
        try {
            onMain(test, () -> MachineAgents.show(activity, machine(SELECTED, false), rpc));
            enter(test, settings, guide);
            onMain(test, () -> {
                View sheet = window(guide);
                View check = sheet.findViewById(android.R.id.button1);
                require(showing("codex login"), "Shows the same fixed Codex command as the new session guide.");
                check.performClick();
                check.performClick();
                require(!check.isEnabled() && probes.size() == 1 && reads[0] == 1,
                        "Keeps recheck single-flight and waits for its receipt before reading.");
                sheet.findViewById(android.R.id.button2).performClick();
            });
            await(test, () -> window(guide) == null, "dismiss closed settings guide");
            onMain(test, () -> {
                probes.get(0).complete(new JSONObject(), null);
                require(reads[0] == 1, "A dismissed guide does not read back its old response.");
            });

            enter(test, settings, guide);
            onMain(test, () -> {
                window(guide).findViewById(android.R.id.button1).performClick();
                probes.get(1).complete(fields("machineId", OTHER), null);
                require(reads[0] == 1 && showing(unverified), "Rejects an invalid check receipt without reading back.");
                window(guide).findViewById(android.R.id.button1).performClick();
                probes.get(2).complete(new JSONObject(), null);
                require(reads[0] == 2 && showing(stillSignedOut),
                        "The sign-in on another same-named computer cannot finish this guide.");
            });
            onMain(test, () -> {
                selectedSignedIn[0] = true;
                window(guide).findViewById(android.R.id.button1).performClick();
                probes.get(3).complete(new JSONObject(), null);
            });
            await(test, () -> window(guide) == null && window(settings) != null && action(window(settings), guide) == null,
                    "fresh selected machine is signed in and the parent settings stay open");
            onMain(test, () -> require(reads[0] == 3 && probes.size() == 4, "Reads after both live check receipts."));
        } finally {
            onMain(test, () -> {
                View login = window(guide);
                if (login != null) login.findViewById(android.R.id.button2).performClick();
                View parent = window(settings);
                if (parent != null) parent.findViewById(android.R.id.button1).performClick();
            });
        }
    }

    private static void enter(Instrumentation test, String settings, String guide) {
        View signIn = await(test, () -> action(window(settings), guide), "the settings sign-in action");
        onMain(test, signIn::performClick);
        await(test, () -> window(guide), "the shared sign-in guide");
    }

    private static JSONObject machine(String id, boolean signedIn) {
        return fields("machineId", id, "machineName", NAME, "online", true, "status",
                fields("agents", new JSONArray().put(fields("name", "codex", "available", true, "loggedIn", signedIn))));
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError("Coding agent Settings login: " + message);
    }
}
