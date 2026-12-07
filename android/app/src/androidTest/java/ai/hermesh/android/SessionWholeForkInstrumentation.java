package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/** Drives the real confirmation and callback UI with a local transport. */
final class SessionWholeForkInstrumentation {
    private record Call(JSONObject request, SessionWholeFork.Result completion) {}

    static void run(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        SessionWholeFork.Scope scope = new SessionWholeFork.Scope("owner", "device", "machine", "original");
        AtomicReference<SessionWholeFork.Scope> current = new AtomicReference<>(scope);
        JSONObject original = new JSONObject(Map.of("machineId", "machine", "sessionId", "original",
                "projectId", "project", "agent", "codex", "status", "SESSION_STATUS_RUNNING",
                "progress", new JSONObject(Map.of("turnCount", 2)), "activeRunId", "run",
                "workspaceStrategy", new JSONObject(Map.of("mode", "WORKSPACE_IN_PLACE"))));
        JSONObject empty = new JSONObject(original.toString()).put("progress", new JSONObject());
        JSONObject her = new JSONObject(original.toString()).put("modelSelection", new JSONObject(Map.of("instanceId", "her")));
        JSONObject offline = new JSONObject(original.toString()).put("offlineQueued", true);
        require(SessionWholeFork.eligible(original) && !SessionWholeFork.eligible(empty)
                        && !SessionWholeFork.eligible(her) && !SessionWholeFork.eligible(offline),
                "Only a coding session with existing history is eligible; an active run may be present.");
        require(SessionWholeFork.reachable(null) && SessionWholeFork.reachable(new JSONObject(Map.of("local", true)))
                        && !SessionWholeFork.reachable(new JSONObject(Map.of("online", false))),
                "An unknown or local machine should not be treated as a known offline machine.");
        JSONObject forked = new JSONObject(Map.of("sessionId", "destination", "machineId", "machine",
                "projectId", "project", "status", "SESSION_STATUS_IDLE",
                "workspaceStrategy", new JSONObject(Map.of("mode", "WORKSPACE_WORKTREE")),
                "lineage", new JSONObject(Map.of("parentSessionId", "original", "relationship", "fork",
                        "forkedFromRunOrdinal", 2))));
        JSONObject wrong = new JSONObject(forked.toString()).put("projectId", "other-project");
        JSONObject worktree = new JSONObject(original.toString())
                .put("workspaceStrategy", new JSONObject(Map.of("mode", "WORKSPACE_WORKTREE")));
        AtomicReference<JSONObject> source = new AtomicReference<>(original);
        List<Call> sent = new ArrayList<>();
        List<JSONObject> opened = new ArrayList<>();
        SessionWholeFork flow = new SessionWholeFork(activity, ui, current::get, source::get,
                (body, result) -> sent.add(new Call(body, result)), opened::add);
        String title = ui.t("Fork session?", "分叉会话？"), create = ui.t("Create fork", "创建分叉");
        String retry = ui.t("Retry request", "重试请求");
        try {
            onMain(test, flow::show);
            View shared = awaitDialog(test, title);
            onMain(test, () -> require(text(shared, ui.t("same project files and current branch",
                    "共用项目文件和当前分支"), false) != null, "Shared workspace behavior was not explained."));
            SessionModelInstrumentation.click(test, title, activity.getString(android.R.string.cancel));
            onMain(test, () -> {
                require(sent.isEmpty() && opened.isEmpty(), "Cancel sent a fork.");
                source.set(worktree);
                flow.show();
            });
            View isolated = awaitDialog(test, title);
            onMain(test, () -> {
                require(text(isolated, ui.t("latest available checkpoint", "最近的可用检查点"), false) != null,
                        "Worktree checkpoint behavior was not explained.");
                View submit = text(isolated, create, true);
                require(submit != null, "No confirm button.");
                submit.performClick();
                submit.performClick();
                require(sent.size() == 1 && opened.isEmpty(), "Repeated tapping submitted twice or opened early.");
                JSONObject request = sent.get(0).request();
                require(request.length() == 6 && "owner".equals(request.optString("owner"))
                                && "device".equals(request.optString("device"))
                                && "machine".equals(request.optString("machine"))
                                && "original".equals(request.optString("session"))
                                && !request.optString("commandId").isEmpty() && !request.optString("locale").isEmpty(),
                        "A fork must include only the scoped identity, source, command and locale.");
                sent.get(0).completion().complete(new JSONObject(Map.of("session", wrong)), null);
                require(opened.isEmpty(), "A fork from a different project was opened.");
            });
            SessionModelInstrumentation.click(test, title, retry);
            onMain(test, () -> {
                require(sent.size() == 2, "An explicit retry did not submit.");
                JSONObject first = sent.get(0).request(), repeated = sent.get(1).request();
                require(first.length() == repeated.length(), "An explicit retry changed the original request fields.");
                for (var keys = first.keys(); keys.hasNext();) {
                    String key = keys.next();
                    require(repeated.has(key) && first.optString(key).equals(repeated.optString(key)),
                            "An explicit retry changed the original request.");
                }
                sent.get(1).completion().complete(new JSONObject(Map.of("session", forked)), null);
                require(opened.equals(List.of(forked)), "A confirmed fork should open only that idle session.");
                flow.show();
            });
            View stale = awaitDialog(test, title);
            onMain(test, () -> {
                View submit = text(stale, create, true);
                require(submit != null, "No submit button for the stale-scope case.");
                submit.performClick();
                require(sent.size() == 3, "The stale-scope check did not start a request.");
                current.set(new SessionWholeFork.Scope("owner", "device", "machine", "different"));
                sent.get(2).completion().complete(new JSONObject(Map.of("session", forked)), null);
                require(opened.size() == 1, "A late result navigated away from the active conversation.");
            });
        } finally {
            test.runOnMainSync(flow::dismiss);
        }
    }

    private static View awaitDialog(Instrumentation test, String title) {
        long deadline = SystemClock.uptimeMillis() + 5_000;
        do {
            AtomicReference<View> result = new AtomicReference<>();
            test.runOnMainSync(() -> result.set(WindowInspector.getGlobalWindowViews().stream()
                    .filter(view -> view.hasWindowFocus() && text(view, title, true) != null).findFirst().orElse(null)));
            if (result.get() != null) return result.get();
            SystemClock.sleep(35);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("No whole-session fork confirmation.");
    }

    private static View text(View view, String label, boolean exact) {
        if (view instanceof TextView tv && (exact ? label.contentEquals(tv.getText()) : tv.getText().toString().contains(label)))
            return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = text(group.getChildAt(i), label, exact);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void onMain(Instrumentation test, Runnable work) {
        AtomicReference<Throwable> error = new AtomicReference<>();
        test.runOnMainSync(() -> {
            try { work.run(); } catch (Throwable e) { error.set(e); }
        });
        if (error.get() != null) throw new AssertionError("Whole-session fork fixture failed.", error.get());
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
