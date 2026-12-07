package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static ai.hermesh.android.HerModelKeyInstrumentation.await;
import static ai.hermesh.android.HerModelKeyInstrumentation.window;
import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.click;
import static ai.hermesh.android.SessionModelInstrumentation.clickSingleChoice;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Exercises the new coding session's working copy choices with isolated host responses. */
final class CodingStartWorkspaceInstrumentation {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa", OTHER_OWNER = "o_bbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String DEVICE = "a".repeat(52), OTHER_DEVICE = "b".repeat(52);
    private static final String ALPHA = "m_aaaaaaaaaaaaaaaaaaaaaaaa", BETA = "m_bbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String ALPHA_LABEL = "Alpha fixture", BETA_LABEL = "Beta fixture";
    private static final String PROJECT = "coding-workspace-fixture", OTHER_PROJECT = "other-workspace-fixture";
    private static final String PATH_ALPHA = "/fixture/alpha", PATH_OTHER = "/fixture/alpha-other", PATH_BETA = "/fixture/beta";
    private static final String DEFAULT = "main", NEW_DEFAULT = "upstream-default";
    private static final String SAVED = "review-this-branch", REPLACEMENT = "review-renamed";
    private static final String WORKTREE = "WORKSPACE_WORKTREE", CHECKOUT = "WORKSPACE_IN_PLACE";
    private static final String PROMPT = "Inspect the synthetic project layout.";

    private record Profile(String owner, String device) {
        JSONObject status() { return fields("ownerId", owner, "deviceKeyId", device, "relayConnected", true); }
    }

    private record Start(Profile profile, JSONObject request) {}

    static void run(Instrumentation test, Activity activity) throws Exception {
        Profile original = new Profile(OWNER, DEVICE);
        AtomicReference<Profile> profile = new AtomicReference<>(original);
        AtomicReference<JSONObject> alphaBranches = new AtomicReference<>(refs(SAVED));
        AtomicBoolean alphaOffline = new AtomicBoolean();
        List<Start> starts = new CopyOnWriteArrayList<>();
        List<JSONObject> accepted = new CopyOnWriteArrayList<>();
        AtomicReference<String> unexpected = new AtomicReference<>();
        String seed = "coding-start-workspace-fixture-" + UUID.randomUUID();
        File recoveryPath = new File(activity.getCacheDir(), seed);
        SessionStartRecovery recovery = new SessionStartRecovery(recoveryPath);
        StartSessionDialog.Rpc rpc = (method, request, timeout) -> {
            Profile live = profile.get();
            if (method.endsWith("/GetStatus")) return live.status();
            if (method.endsWith("/ListMachineFolders")) {
                String machine = request.optString("machineId"), path = request.optString("path");
                if (ALPHA.equals(machine) && PATH_ALPHA.equals(path) && !alphaOffline.get()) return alphaBranches.get();
                if (ALPHA.equals(machine) && PATH_OTHER.equals(path) || BETA.equals(machine) && PATH_BETA.equals(path)) {
                    return refs(SAVED); // Both are plausible wrong destinations, with the same branch name.
                }
            }
            JSONObject body = request.optJSONObject("request");
            if (live.owner().equals(request.optString("ownerId")) && live.device().equals(request.optString("deviceKeyId"))
                    && body != null && knownTarget(body.optString("machineId"), body.optString("projectId"))) {
                if (method.endsWith("/ListProvidersScoped") && !(ALPHA.equals(body.optString("machineId")) && alphaOffline.get())) {
                    return fields("maxRuntimeMode", "RUNTIME_MODE_SUPERVISED", "providers", new JSONArray().put(
                            fields("instanceId", "codex", "displayName", "Fixture agent", "enabled", true,
                                    "installed", true, "authenticated", true)));
                }
                if (method.endsWith("/StartSessionScoped")) {
                    starts.add(new Start(live, body));
                    JSONObject workspace = body.optJSONObject("workspace");
                    return fields("session", fields("machineId", body.optString("machineId"), "projectId", body.optString("projectId"),
                            "sessionId", "s_workspace_fixture_" + starts.size(),
                            "workspace", workspace == null ? CHECKOUT : workspace.optString("mode")),
                            "queuedOffline", alphaOffline.get());
                }
            }
            unexpected.compareAndSet(null, method + " " + request);
            throw new IllegalStateException("Unexpected fixture RPC: " + method);
        };
        StartSessionDialog first = dialog(activity, seed, recovery, accepted, unexpected, rpc);
        StartSessionDialog dialog = dialog(activity, seed, recovery, accepted, unexpected, rpc);
        HermeshUi ui = new HermeshUi(activity);
        String title = ui.t("New coding session", "新建编码会话");
        String cancel = activity.getString(android.R.string.cancel);
        String projectDefault = ui.t("Project default", "项目默认设置");
        String tree = ui.t("Separate Git worktree", "独立 Git 工作树");
        String checkout = ui.t("Use project folder directly", "直接在项目目录工作");
        String origin = ui.t("Fetch the latest commits from origin", "先从 origin 获取最新提交");
        String local = ui.t("Use the branch on this machine", "使用此机器上的分支");
        String fromRemote = ui.t("Start from remote", "从远程分支开始");
        String branchPicker = ui.t("Branch", "分支"), basePicker = ui.t("Start branch", "起始分支");
        try {
            onMain(test, () -> first.show(world(original)));
            see(test, title, DEFAULT);
            see(test, title, projectDefault);
            chooseWorkspace(test, ui, title, projectDefault, tree);
            see(test, title, tree);
            click(test, title, DEFAULT);
            click(test, basePicker, SAVED);
            click(test, title, local);
            clickSingleChoice(test, fromRemote, origin);
            see(test, title, origin);
            click(test, title, cancel);
            require(starts.isEmpty(), "Editing a workspace choice must not start a session.");
            onMain(test, first::close);

            onMain(test, () -> dialog.show(world(original)));
            see(test, title, tree);
            see(test, title, SAVED);
            see(test, title, origin);
            start(test, ui, title);
            verify(test, starts, accepted, 1, original, WORKTREE, SAVED, true, "");

            alphaOffline.set(true);
            String queue = ui.t("Queue session", "排队创建");
            String offlineReview = ui.t("Saved branch · offline", "已保存的分支 · 离线");
            onMain(test, () -> dialog.show(world(original, false)));
            see(test, title, tree);
            setPrompt(test, title);
            click(test, title, queue);
            await(test, () -> find(window(offlineReview), view -> view instanceof TextView text
                    && text.getText().toString().contains(SAVED)) != null, "the last known branch in the offline review");
            require(starts.size() == 1, "Opening the offline review sent a session.");
            click(test, offlineReview, cancel);
            onMain(test, () -> {
                EditText editor = (EditText) find(window(title), view -> view instanceof EditText);
                require(editor != null && PROMPT.contentEquals(editor.getText()), "Cancel must keep the offline draft.");
            });
            click(test, title, queue);
            click(test, offlineReview, ui.t("Queue with saved branch", "使用已保存的分支排队"));
            verify(test, starts, accepted, 2, original, WORKTREE, SAVED, true, "");
            require(accepted.get(1).optBoolean("queuedOffline"), "Expected an offline queue acknowledgment.");

            onMain(test, () -> dialog.show(world(original, false)));
            setPrompt(test, title);
            click(test, title, queue);
            click(test, offlineReview, ui.t("Queue without branch override", "不指定分支并排队"));
            verify(test, starts, accepted, 3, original, WORKTREE, "", false, "");
            alphaOffline.set(false);

            onMain(test, () -> dialog.show(world(original)));
            see(test, title, tree);
            see(test, title, SAVED);
            see(test, title, origin);
            click(test, title, PROJECT);
            clickSingleChoice(test, ui.t("Project", "项目"), OTHER_PROJECT);
            see(test, title, projectDefault);
            see(test, title, DEFAULT);
            click(test, title, ALPHA_LABEL);
            clickSingleChoice(test, ui.t("Execution machine", "执行机器"), BETA_LABEL);
            see(test, title, PROJECT);
            see(test, title, projectDefault);
            see(test, title, DEFAULT);
            click(test, title, cancel);

            for (Profile isolated : List.of(new Profile(OWNER, OTHER_DEVICE), new Profile(OTHER_OWNER, DEVICE))) {
                profile.set(isolated);
                onMain(test, () -> dialog.show(world(isolated)));
                see(test, title, projectDefault);
                see(test, title, DEFAULT);
                click(test, title, cancel);
            }
            require(starts.size() == 3, "Changing an execution target or profile sent a start.");

            profile.set(original);
            alphaBranches.set(refs(REPLACEMENT));
            onMain(test, () -> dialog.show(world(original)));
            see(test, title, tree);
            see(test, title, DEFAULT);
            see(test, title, local);
            see(test, title, ui.t("The saved base is no longer available. Using the project default.",
                    "已保存的基点不可用，改用项目默认基点。"));
            start(test, ui, title);
            verify(test, starts, accepted, 4, original, WORKTREE, DEFAULT, false, "");

            onMain(test, () -> dialog.show(world(original)));
            see(test, title, tree);
            see(test, title, DEFAULT);
            click(test, title, local);
            clickSingleChoice(test, fromRemote, origin);
            see(test, title, origin);
            click(test, title, cancel);

            alphaBranches.set(refs(REPLACEMENT, NEW_DEFAULT));
            onMain(test, () -> dialog.show(world(original)));
            see(test, title, NEW_DEFAULT);
            see(test, title, local);
            chooseWorkspace(test, ui, title, tree, checkout);
            see(test, title, checkout);
            click(test, title, DEFAULT);
            click(test, branchPicker, REPLACEMENT);
            see(test, title, ui.t("This switches the project folder to the selected branch. Uncommitted changes may block it.",
                    "项目目录会切换到所选分支。未提交的更改可能阻止切换。"));
            click(test, title, cancel);
            onMain(test, () -> dialog.show(world(original)));
            see(test, title, REPLACEMENT);
            start(test, ui, title);
            verify(test, starts, accepted, 5, original, CHECKOUT, "", false, REPLACEMENT);

            // The fixture still reports main checked out. The previous one-shot request must never be repeated.
            onMain(test, () -> dialog.show(world(original)));
            see(test, title, checkout);
            see(test, title, DEFAULT);
            start(test, ui, title);
            verify(test, starts, accepted, 6, original, CHECKOUT, "", false, "");
            require(unexpected.get() == null, "An unscoped or unrelated RPC was attempted: " + unexpected.get());
        } finally {
            onMain(test, () -> {
                first.close();
                dialog.close();
            });
            recovery.eraseWorkspace(OWNER);
            recovery.eraseWorkspace(OTHER_OWNER);
            if (recoveryPath.isDirectory()) recoveryPath.delete();
            activity.deleteSharedPreferences(seed);
            activity.deleteSharedPreferences(seed + "-catalog");
        }
    }

    private static JSONObject refs(String topic) {
        return refs(topic, DEFAULT);
    }

    private static JSONObject refs(String topic, String defaultBranch) {
        return fields("repo", true, "branch", DEFAULT, "defaultBranch", defaultBranch,
                "branches", new JSONArray().put(DEFAULT).put(defaultBranch).put(topic), "worktreeBranches", new JSONArray());
    }

    private static JSONObject world(Profile profile) {
        return world(profile, true);
    }

    private static JSONObject world(Profile profile, boolean alphaOnline) {
        return fields("status", profile.status(), "machines", new JSONArray()
                        .put(machine(ALPHA, ALPHA_LABEL, alphaOnline)).put(machine(BETA, BETA_LABEL, true)),
                "projects", new JSONArray().put(project(ALPHA, PROJECT, PATH_ALPHA))
                        .put(project(ALPHA, OTHER_PROJECT, PATH_OTHER)).put(project(BETA, PROJECT, PATH_BETA)));
    }

    private static JSONObject machine(String id, String label, boolean online) {
        return fields("machineId", id, "machineName", label, "online", online);
    }

    private static JSONObject project(String machine, String id, String path) {
        return fields("machineId", machine, "projectId", id, "path", path, "repo", true, "workspace", CHECKOUT);
    }

    private static boolean knownTarget(String machine, String project) {
        return PROJECT.equals(project) && (ALPHA.equals(machine) || BETA.equals(machine))
                || ALPHA.equals(machine) && OTHER_PROJECT.equals(project);
    }

    private static StartSessionDialog dialog(Activity activity, String seed, SessionStartRecovery recovery,
                                             List<JSONObject> accepted, AtomicReference<String> unexpected,
                                             StartSessionDialog.Rpc rpc) {
        return new StartSessionDialog(activity, (operation, error) -> unexpected.compareAndSet(null, error),
                accepted::add, new StartProviderCache(activity.getSharedPreferences(seed + "-catalog", Context.MODE_PRIVATE)),
                recovery, new StartSessionDefaults(activity.getSharedPreferences(seed, Context.MODE_PRIVATE)), rpc);
    }

    private static void setPrompt(Instrumentation test, String title) {
        EditText editor = await(test, () -> (EditText) find(window(title), view -> view instanceof EditText), "the coding prompt");
        onMain(test, () -> editor.setText(PROMPT));
    }

    private static void start(Instrumentation test, HermeshUi ui, String title) {
        setPrompt(test, title);
        click(test, title, ui.t("Start", "开始"));
    }

    private static void chooseWorkspace(Instrumentation test, HermeshUi ui, String form, String old, String next) {
        click(test, form, old);
        clickSingleChoice(test, ui.t("Workspace", "工作区"), next);
    }

    private static void verify(Instrumentation test, List<Start> starts, List<JSONObject> accepted, int count,
                               Profile profile, String mode, String base, boolean fetch, String branch) {
        await(test, () -> accepted.size() == count, "acceptance of the exact scoped start");
        require(starts.size() == count, "One deliberate Start must issue exactly one write.");
        Start start = starts.get(count - 1);
        JSONObject body = start.request(), options = body.optJSONObject("workspace");
        require(profile.equals(start.profile()) && ALPHA.equals(body.optString("machineId"))
                        && PROJECT.equals(body.optString("projectId")) && PROMPT.equals(body.optString("initialPrompt"))
                        && options != null && mode.equals(options.optString("mode"))
                        && base.equals(options.optString("baseRef")) && fetch == options.optBoolean("fromRemote")
                        && branch.equals(options.optString("branch")) && !options.has("worktreePath")
                        && (fetch || !options.has("fromRemote"))
                        && (WORKTREE.equals(mode) ? !options.has("branch") : !options.has("baseRef") && !options.has("fromRemote")),
                "The request did not match the selected strategy and verified branch: " + body);
    }

    private static void see(Instrumentation test, String title, String label) {
        await(test, () -> find(window(title), view -> view instanceof TextView text && label.contentEquals(text.getText())) != null,
                "visible workspace control " + label);
    }

    private static View find(View root, Predicate<View> match) {
        if (root == null || !root.isShown()) return null;
        if (match.test(root)) return root;
        if (root instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View result = find(group.getChildAt(i), match);
            if (result != null) return result;
        }
        return null;
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
