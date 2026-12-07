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

final class WorktreeReleaseCases {
    private static final String MACHINE = "m_abcdefghijklmnopqrstuvwx";
    private static final String SESSION = "th_legacy-fixture";
    private static final String PATH = "/storage/worktrees/" + SESSION;

    private record Request(String method, JSONObject body, EnvironmentSettings.Result result) {}

    static void verifyContract() throws Exception {
        JSONObject clean = row(SESSION, PATH, "");
        require(WorktreeRelease.target(clean) != null && WorktreeRelease.target(row("previous-style", "/mnt/previous-style", "")) != null
                        && WorktreeRelease.target(row(SESSION, "/storage/worktrees/wrong-id", "")) == null
                        && WorktreeRelease.target(row("../bad", "/storage/bad", "")) == null
                        && WorktreeRelease.target(row(SESSION, PATH, "WORKSPACE_BLOCK_LOCAL_FILES")) == null
                        && WorktreeRelease.target(row(SESSION, PATH, "WORKSPACE_BLOCK_NEW_VALUE")) == null
                        && WorktreeRelease.target(row(SESSION, PATH, "").put("status", "SESSION_STATUS_RUNNING")) == null,
                "Only the exact reported, settled and unblocked managed worktree can be offered");
        require(!WorktreeRelease.supported(new JSONObject())
                        && !WorktreeRelease.supported(new JSONObject().put("methods", new JSONArray().put("ListWorkspaces"))),
                "The host must explicitly advertise release");
        require(WorktreeRelease.find(snapshot(clean, clean), SESSION) == null, "Duplicate command targets are ambiguous");
        require(WorktreeRelease.outcome(reply("other", true, ""), SESSION) == null
                        && WorktreeRelease.outcome(reply(SESSION, true, "WORKSPACE_BLOCK_CHANGES"), SESSION) == null
                        && WorktreeRelease.outcome(reply(SESSION, true, ""), SESSION).released()
                        && !WorktreeRelease.outcome(reply(SESSION, false, "WORKSPACE_BLOCK_LOCAL_FILES"), SESSION).released(),
                "Only a successful exact response without blockers is evidence of release");
    }

    static void verify(Instrumentation test, Activity activity) throws Exception {
        verifyContract();
        HermeshUi ui = new HermeshUi(activity);
        String storage = ui.t("Worktree storage", "工作树存储");
        String release = ui.t("Release clean worktree", "释放干净的工作树");
        String proceed = ui.t("Release", "释放");
        String refresh = ui.t("Refresh storage", "刷新存储");
        String review = ui.t("Release this clean worktree?", "释放这个干净的工作树？");
        String cancel = activity.getString(android.R.string.cancel);
        String ok = activity.getString(android.R.string.ok);
        int titleId = activity.getResources().getIdentifier("alertTitle", "id", "android");
        require(titleId != 0, "The platform alert title could not be identified");
        String environment = "Storage fixture";
        JSONObject methods = new JSONObject().put("methods", new JSONArray().put("ListWorkspaces").put("ReleaseWorkspaces"));
        JSONObject machine = new JSONObject().put("machineId", MACHINE).put("machineName", environment)
                .put("online", true).put("status", methods);
        JSONObject unchanged = snapshot(row(SESSION, PATH, ""), row("busy", "/storage/worktrees/busy", "WORKSPACE_BLOCK_BUSY"));
        JSONObject redirected = snapshot(row(SESSION, "/redirect/worktrees/" + SESSION, ""));
        JSONObject kept = reply(SESSION, false, "WORKSPACE_BLOCK_LOCAL_FILES");
        JSONObject removed = reply(SESSION, true, "");
        JSONObject empty = snapshot();
        AtomicReference<Request> request = new AtomicReference<>();
        EnvironmentSettings.Rpc rpc = (method, body, result) -> require(request.compareAndSet(null, new Request(method, body, result)),
                "The storage UI issued " + method + " while another request was pending");

        onMain(test, () -> EnvironmentSettings.show(activity, machine, null, rpc));
        click(test, titleId, environment, storage, 0);
        onMain(test, () -> require(find(dialog(titleId, storage), release, false) == null,
                "Wait for a fresh host scan before showing release"));
        answer(test, request, "open storage", "ListWorkspaces", unchanged);
        onMain(test, () -> require(find(dialog(titleId, storage), release, false) != null,
                "The clean checked-out copy can be released"));
        click(test, titleId, storage, release, 0);
        onMain(test, () -> {
            View window = dialog(titleId, review);
            require(find(window, PATH, true) != null && find(window, MACHINE, true) != null && request.get() == null,
                    "Show the exact selected path and host before confirming");
        });
        click(test, titleId, review, cancel, android.R.id.button2);
        onMain(test, () -> require(request.get() == null, "Dismissing the confirmation must not release"));

        click(test, titleId, storage, release, 0);
        click(test, titleId, review, proceed, android.R.id.button1);
        answer(test, request, "confirm before path changes", "ListWorkspaces", redirected);
        onMain(test, () -> {
            View window = dialog(titleId, storage);
            require(request.get() == null && find(window, ui.t("Nothing was released.", "没有执行释放。"), true) != null,
                    "A different path for the same ID invalidates the confirmation");
        });
        click(test, titleId, storage, refresh, 0);
        answer(test, request, "refresh after path changes", "ListWorkspaces", unchanged);
        click(test, titleId, storage, release, 0);
        click(test, titleId, review, proceed, android.R.id.button1);
        answer(test, request, "confirm with unchanged path", "ListWorkspaces", unchanged);
        answer(test, request, "release blocked by host", "ReleaseWorkspaces", kept);
        answer(test, request, "read after host blocker", "ListWorkspaces", unchanged);
        onMain(test, () -> {
            View window = dialog(titleId, storage);
            require(find(window, ui.t("The machine kept this worktree.", "主机保留了此工作树。"), true) != null
                            && find(window, ui.t("Has local files that must be kept", "存在须保留的本地文件"), true) != null
                            && request.get() == null,
                    "A per-worktree blocker is reported without automatically retrying");
        });
        click(test, titleId, storage, release, 0);
        click(test, titleId, review, proceed, android.R.id.button1);
        answer(test, request, "confirm explicit retry", "ListWorkspaces", unchanged);
        answer(test, request, "release accepted by host", "ReleaseWorkspaces", removed);
        answer(test, request, "read after verified release", "ListWorkspaces", unchanged);
        onMain(test, () -> {
            View window = dialog(titleId, storage);
            require(find(window, ui.t("Worktree released: ", "已释放工作树："), true) != null
                            && find(window, release, false) == null && request.get() == null,
                    "Show the host acknowledgement but suppress the same action while its list is stale");
        });
        click(test, titleId, storage, refresh, 0);
        answer(test, request, "read removal from host list", "ListWorkspaces", empty);
        onMain(test, () -> require(find(dialog(titleId, storage), PATH, true) == null,
                "Use the host's updated storage list after release"));
        click(test, titleId, storage, ok, android.R.id.button1);
        click(test, titleId, environment, ok, android.R.id.button1);
    }

    private static JSONObject row(String id, String path, String block) throws Exception {
        JSONObject row = new JSONObject().put("sessionId", id).put("path", path).put("projectId", "sample-project")
                .put("title", "Storage session").put("status", "SESSION_STATUS_IDLE");
        return block.isEmpty() ? row : row.put("block", block);
    }

    private static JSONObject snapshot(JSONObject... rows) throws Exception {
        JSONArray entries = new JSONArray();
        for (JSONObject row : rows) entries.put(row);
        return new JSONObject().put("workspaces", entries);
    }

    private static JSONObject reply(String id, boolean released, String block) throws Exception {
        JSONObject row = new JSONObject().put("sessionId", id).put("released", released);
        if (!block.isEmpty()) row.put("block", block);
        return new JSONObject().put("results", new JSONArray().put(row));
    }

    private static void answer(Instrumentation test, AtomicReference<Request> pending, String step,
                               String method, JSONObject response) {
        long deadline = SystemClock.uptimeMillis() + 4000;
        while (pending.get() == null && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(30);
        onMain(test, () -> {
            Request actual = pending.getAndSet(null);
            String context = step + ": expected " + method + " on " + MACHINE + ", got "
                    + (actual == null ? "no request" : actual.method + " " + actual.body);
            require(actual != null && method.equals(actual.method) && MACHINE.equals(actual.body.optString("machineId")),
                    context);
            if ("ListWorkspaces".equals(method)) {
                require(actual.body.length() == 2 && Boolean.FALSE.equals(actual.body.opt("cached")),
                        context + " (scan must be fresh)");
            } else {
                JSONArray ids = actual.body.optJSONArray("sessionIds");
                require(actual.body.length() == 3 && ids != null && ids.length() == 1 && SESSION.equals(ids.optString(0))
                                && Boolean.FALSE.equals(actual.body.opt("force")),
                        context + " (release must target exactly the selected session and never be forced)");
            }
            actual.result.complete(response, null);
        });
    }

    private static View dialog(int titleId, String title) {
        View root = window(titleId, title);
        require(root != null, "Missing dialog: " + title);
        return root;
    }

    private static View window(int titleId, String title) {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int i = windows.size() - 1; i >= 0; i--) {
            View root = windows.get(i);
            if (root.isAttachedToWindow() && root.isShown() && root.findViewById(titleId) instanceof TextView heading
                    && heading.isShown() && title.contentEquals(heading.getText())) return root;
        }
        return null;
    }

    private static View find(View view, String label, boolean contains) {
        if (view instanceof TextView text && (contains ? text.getText().toString().contains(label)
                : label.contentEquals(text.getText()))) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = find(group.getChildAt(i), label, contains);
                if (child != null) return child;
            }
        }
        return null;
    }

    private static void click(Instrumentation test, int titleId, String title, String label, int buttonId) {
        long deadline = SystemClock.uptimeMillis() + 4000;
        do {
            boolean[] clicked = {false};
            onMain(test, () -> {
                View root = window(titleId, title);
                if (root == null || !root.hasWindowFocus()) return;
                View view = buttonId == 0 ? find(root, label, false) : root.findViewById(buttonId);
                if (!(view instanceof TextView action) || !view.isShown() || !view.isEnabled()
                        || !label.contentEquals(action.getText())) return;
                require(view.performClick(), "Action did not handle the click: " + label + " in " + title);
                clicked[0] = true;
            });
            if (clicked[0]) return;
            SystemClock.sleep(30);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Missing focused action: " + label + " in " + title + " (button " + buttonId + ")");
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
        if (error.get() != null) throw new AssertionError("Worktree release smoke failed", error.get());
        test.waitForIdleSync();
    }

    private static void require(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }
}
