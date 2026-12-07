package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.CheckBox;
import android.widget.Spinner;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Exercises the real grant form without reading a workspace or signing a credential. */
final class GrantApprovalScopeTests {
    private static final String A = "m_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String B = "m_bbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String CLIENT = "c_aaaaaaaaaaaaaaaaaaaaaaaa", OTHER = "c_bbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String GRANT = "g_01jyp8a0t6xt0j6857jvehb9dy";

    static void check(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        JSONObject world = new JSONObject("""
                {"status":{"ownerId":"isolated-fixture","deviceKeyId":"fixture-device","relayConnected":true,
                           "initialized":true,"relayUrl":"https://relay.fixture.invalid"},
                 "machines":[{"machineId":"*","machineName":"Stale snapshot"}],
                 "projects":[{"projectId":"stale-project"}]}
                """);
        JSONObject request = new JSONObject("""
                {"kind":"PAIRING_KIND_CLIENT","code":"test-only","verificationCode":"554433","label":"Grant fixture"}
                """).put("subjectId", CLIENT);
        JSONObject machines = new JSONObject(String.format(Locale.ROOT, """
                {"machines":[
                  {"machineId":"%s","machineName":"Fixture A","online":true,"status":{"agents":[
                    {"name":"codex","available":true,"loggedIn":true},{"name":"claude","available":true,"loggedIn":true},
                    {"name":"*","available":true,"loggedIn":true},{"name":"disabled-agent","available":true,"loggedIn":true,"disabled":true},
                    {"name":"signed-out","available":true}]}},
                  {"machineId":"%s","machineName":"Fixture B","online":true,"status":{"agents":[
                    {"name":"gemini","available":true,"loggedIn":true}]}},
                  {"machineId":"*","machineName":"All machines","online":true,"status":{"agents":[
                    {"name":"codex","available":true,"loggedIn":true}]}}]}
                """, A, B));
        JSONObject projectsA = new JSONObject(String.format(Locale.ROOT, """
                {"projects":[
                  {"machineId":"%1$s","projectId":"alpha"},{"machineId":"%1$s","projectId":"beta"},
                  {"machineId":"%1$s","projectId":"alpha"},{"machineId":"%1$s","projectId":"scratch"},
                  {"machineId":"%1$s","projectId":"*"},{"machineId":"%2$s","projectId":"foreign-project"}]}
                """, A, B));
        JSONObject projectsB = new JSONObject(String.format(Locale.ROOT, """
                {"projects":[{"machineId":"%s","projectId":"bravo"}]}
                """, B));
        List<ProjectRead> reads = new ArrayList<>();
        Semaphore readIssued = new Semaphore(0);
        AtomicReference<JSONObject> approve = new AtomicReference<>();
        AtomicReference<GrantsPage.Result> signed = new AtomicReference<>();
        AtomicReference<AgentFirstTask.Approved> attached = new AtomicReference<>();
        AtomicReference<JSONObject> current = new AtomicReference<>(world);
        List<String> copied = new ArrayList<>(), shared = new ArrayList<>(), opened = new ArrayList<>();
        AgentFirstTask first = new AgentFirstTask(activity, ui, current::get, scope -> true,
                copied::add, shared::add, (session, machine) -> opened.add(session + ":" + machine));
        GrantsPage.Rpc rpc = (method, body, completion) -> {
            switch (method) {
                case "ListMachines" -> completion.complete(machines, null);
                case "ListProjects" -> {
                    reads.add(new ProjectRead(body.optString("machineId"), completion));
                    readIssued.release();
                }
                case "ApproveClientPairing" -> {
                    require(approve.compareAndSet(null, body), "only one write");
                    signed.set(completion);
                }
                default -> throw new AssertionError("unexpected grant RPC: " + method);
            }
        };
        String machineHint = ui.t("Choose a machine", "选择一台机器");
        String signLabel = ui.t("Review and sign", "审查并签名");
        String verifyLabel = ui.t("I checked the requesting agent shows code ", "我确认请求方显示的验证码为 ") + "554433";
        String reviewTitle = ui.t("Approve ", "批准 ") + request.optString("label");
        onMain(test, () -> GrantsPage.review(activity, world, request, rpc, current::get, receipt -> {
            attached.set(receipt);
            first.show(receipt);
        }));
        View review = awaitReview(test, reviewTitle, machineHint, verifyLabel, signLabel);
        reviewStep(test, review, "initial machine selection", () -> {
            Spinner machine = machinePicker(review, machineHint);
            require(machine.getCount() == 3 && !signButton(review, signLabel).isEnabled(),
                    "only explicit online machines are listed and none is preselected");
            machine.setSelection(1);
        });
        require(readIssued.tryAcquire(5, TimeUnit.SECONDS), "the first project read is requested");
        reviewStep(test, review, "change from Fixture A to Fixture B", () -> {
            expectRead(reads, 0, A);
            machinePicker(review, machineHint).setSelection(2);
        });
        require(readIssued.tryAcquire(5, TimeUnit.SECONDS), "the second machine requests its projects");
        reviewStep(test, review, "deliver out-of-order Fixture A and current Fixture B projects", () -> {
            expectRead(reads, 1, B);
            reads.get(0).reply.complete(projectsA, null);
            require(text(review, "alpha") == null, "an old response cannot show another machine's projects");
            reads.get(1).reply.complete(projectsB, null);
            require(text(review, "bravo") instanceof CheckBox && text(review, "gemini") instanceof CheckBox
                    && text(review, "codex") == null, "the second machine has its own options");
            select(review, "bravo");
            select(review, "gemini");
            require(!signButton(review, signLabel).isEnabled(), "the verification code must still be checked");
            machinePicker(review, machineHint).setSelection(1);
        });
        require(readIssued.tryAcquire(5, TimeUnit.SECONDS), "switching back requests projects again");
        reviewStep(test, review, "deliver fresh Fixture A projects and sign", () -> {
            expectRead(reads, 2, A);
            reads.get(2).reply.complete(projectsA, null);
            require(text(review, "scratch") == null && text(review, "*") == null && text(review, "foreign-project") == null
                    && text(review, "stale-project") == null && text(review, "disabled-agent") == null
                    && text(review, "signed-out") == null && text(review, "bravo") == null && text(review, "gemini") == null,
                    "unregistered, stale, wildcard, unavailable and cross-machine options are excluded");
            select(review, verifyLabel);
            require(!signButton(review, signLabel).isEnabled(), "switching machines clears both selections");
            select(review, "alpha");
            select(review, "beta");
            require(!signButton(review, signLabel).isEnabled(), "choosing projects alone is insufficient");
            select(review, "claude");
            select(review, "codex");
            View sign = signButton(review, signLabel);
            require(sign.isEnabled() && sign.performClick(), "two projects and agents can be submitted after verification");
        });
        JSONObject body = approve.get();
        require(body != null && "test-only".equals(body.optString("code")), "write uses the reviewed request code");
        JSONObject spec = body.getJSONObject("spec");
        require(List.of(A).equals(values(spec, "machineIds"))
                        && List.of("alpha", "beta").equals(values(spec, "projectIds"))
                        && List.of("claude", "codex").equals(values(spec, "agents"))
                        && spec.getInt("ttlDays") == 7 && spec.getInt("maxConcurrentSessions") == 1
                        && spec.getString("taskVisibility").equals("TASK_VISIBILITY_OWN")
                        && spec.getString("maxRuntimeMode").equals("RUNTIME_MODE_SUPERVISED"),
                "the exact selected scope and existing permission limits are sent");
        require(attached.get() == null && opened.isEmpty(), "an unconfirmed grant did not open anything");
        try {
            onMain(test, () -> {
                GrantsPage.Result pending = signed.get();
                require(pending != null, "the reviewed approval did not reach the signer");
                pending.complete(new JSONObject(Map.of("clientId", CLIENT, "grantId", GRANT)), null);
            });
            AgentFirstTask.Approved receipt = attached.get();
            require(receipt != null && A.equals(receipt.machine()) && receipt.projects().equals(List.of("alpha", "beta")),
                    "the first-task card is bound to the approved receipt and exact grant scope");
            require(AgentFirstTask.Approved.from(receipt.scope(), request, new JSONObject(Map.of("clientId", OTHER,
                    "grantId", GRANT)), A, receipt.projects(), receipt.agents(), receipt.submitted()) == null,
                    "a different approval receipt cannot open the first-task card");
            String title = ui.t("First task", "首次任务");
            SessionModelInstrumentation.click(test, title, ui.t("Copy task", "复制任务"));
            SessionModelInstrumentation.click(test, title, ui.t("Share…", "分享…"));
            require(copied.size() == 1 && shared.equals(copied) && copied.get(0).contains("alpha")
                    && copied.get(0).contains("claude") && opened.isEmpty(),
                    "only the explicitly selected copy/share actions offer a task in the approved scope");
            JSONObject status = world.getJSONObject("status");
            Instant then = receipt.submitted();
            JSONObject old = started("s_old", CLIENT, A, "alpha", then.minusSeconds(2));
            JSONObject other = started("s_other_agent", OTHER, A, "alpha", then.plusSeconds(1));
            JSONObject elsewhere = started("s_wrong_machine", CLIENT, B, "alpha", then.plusSeconds(1));
            JSONObject outside = started("s_wrong_project", CLIENT, A, "outside", then.plusSeconds(1));
            JSONObject exact = started("s_first", CLIENT, A, "alpha", then.plusSeconds(2));
            JSONObject later = started("s_later", CLIENT, A, "alpha", then.plusSeconds(3));
            JSONObject disconnected = new JSONObject(status.toString()).put("relayConnected", false);
            JSONObject switched = new JSONObject(status.toString()).put("deviceKeyId", "different-device");
            onMain(test, () -> {
                current.set(world(status, old, other, elsewhere, outside));
                first.update();
                require(opened.isEmpty(), "old, foreign, and out-of-scope sessions did not replace the card");
                current.set(world(disconnected, exact));
                first.update();
                require(opened.isEmpty(), "an offline projection did not open a session");
                current.set(world(status, old, other, later, exact));
                first.update();
                first.update();
                require(opened.equals(List.of("s_first:" + A)), "only the earliest new session from the exact agent opens once");
                current.set(world(status));
                first.show(receipt);
                current.set(world(switched, exact));
                first.update();
                require(dialog(title, false) == null && opened.size() == 1,
                        "switching trusted devices dismisses the pairing card");
            });
        } finally {
            onMain(test, first::dismiss);
        }
    }

    private static JSONObject world(JSONObject status, JSONObject... sessions) {
        return new JSONObject(Map.of("status", status, "sessions", new JSONArray(List.of(sessions))));
    }

    private static JSONObject started(String id, String by, String machine, String project, Instant date) {
        return new JSONObject(Map.of("sessionId", id, "createdBy", by, "machineId", machine,
                "projectId", project, "agent", "claude", "createdAt", date.toString()));
    }

    private static void expectRead(List<ProjectRead> reads, int index, String id) {
        require(reads.size() == index + 1 && reads.get(index).machine.equals(id),
                "project read is bound to the current machine");
    }

    private static List<String> values(JSONObject json, String key) throws Exception {
        JSONArray array = json.getJSONArray(key);
        List<String> values = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) values.add(array.getString(i));
        return values;
    }

    private static Spinner machinePicker(View root, String hint) {
        Spinner picker = (Spinner) find(root, view -> view instanceof Spinner spinner && spinner.getCount() > 0
                && hint.equals(spinner.getItemAtPosition(0)));
        require(picker != null, "machine picker is visible in the exact approval dialog");
        return picker;
    }

    private static View signButton(View root, String label) {
        View control = root.findViewById(android.R.id.button1);
        require(control instanceof TextView button && button.isShown() && label.contentEquals(button.getText()),
                "the native Review and sign button is visible in the exact approval dialog");
        return control;
    }

    private static void select(View root, String label) {
        TextView control = text(root, label);
        require(control instanceof CheckBox && control.isAttachedToWindow() && control.isEnabled(),
                "missing selectable “" + label + "” in the exact approval dialog");
        CheckBox checkbox = (CheckBox) control;
        require(!checkbox.isChecked(), "“" + label + "” was already selected");
        checkbox.performClick();
        require(checkbox.isChecked(), "failed to select “" + label + "”");
    }

    private static View awaitReview(Instrumentation test, String title, String hint, String verification, String sign) {
        long deadline = SystemClock.uptimeMillis() + 4_000;
        AtomicReference<View> mounted = new AtomicReference<>();
        do {
            onMain(test, () -> {
                View root = dialog(title, true);
                if (root == null || !root.isLaidOut() || !(text(root, verification) instanceof CheckBox)) return;
                if (!machinePicker(root, hint).isLaidOut() || !signButton(root, sign).isLaidOut()) return;
                mounted.set(root);
            });
            if (mounted.get() != null) return mounted.get();
            SystemClock.sleep(30);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("The exact approval dialog did not mount: “" + title + "”");
    }

    private static void reviewStep(Instrumentation test, View root, String step, Runnable action) {
        onMain(test, () -> {
            require(root.isAttachedToWindow() && root.isShown() && root.hasWindowFocus(),
                    "The approval dialog is not active during " + step + " (attached=" + root.isAttachedToWindow()
                            + ", shown=" + root.isShown() + ", focused=" + root.hasWindowFocus() + ")");
            action.run();
        });
    }

    private static View dialog(String title, boolean focused) {
        for (View root : WindowInspector.getGlobalWindowViews()) {
            if (!root.isAttachedToWindow() || !root.isShown() || focused && !root.hasWindowFocus()) continue;
            int titleId = root.getResources().getIdentifier("alertTitle", "id", "android");
            View candidate = titleId == 0 ? null : root.findViewById(titleId);
            if (candidate == null) candidate = root.findViewById(android.R.id.title);
            if (candidate instanceof TextView label && label.isShown() && title.contentEquals(label.getText())) return root;
        }
        return null;
    }

    private static TextView text(View root, String exact) {
        return (TextView) find(root, view -> view instanceof TextView label && exact.contentEquals(label.getText()));
    }

    private static View find(View root, Predicate<View> predicate) {
        if (root == null || !root.isShown()) return null;
        if (predicate.test(root)) return root;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View result = find(group.getChildAt(i), predicate);
                if (result != null) return result;
            }
        }
        return null;
    }

    private static void require(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    private record ProjectRead(String machine, GrantsPage.Result reply) {}
}
