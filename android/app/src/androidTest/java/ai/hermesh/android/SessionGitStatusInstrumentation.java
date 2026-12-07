package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;
import static ai.hermesh.android.SessionModelInstrumentation.click;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class SessionGitStatusInstrumentation {
    private static final String MACHINE = "m_abcd2345efgh2345ijkl2345";
    private static final String SESSION = "s_abcd2345_01arnz3ndektsv4rrffq69g5fa";
    private static final String URL = "https://github.com/Fixture/Project/pull/28";
    private static final String ROWS = "Session Git status fixture";

    private SessionGitStatusInstrumentation() {}

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        SessionLibrary library = new SessionLibrary(activity, ui);
        SessionInfoPage info = new SessionInfoPage(activity, ui);
        JSONObject dirty = session(git("DIRTY", "OPEN").putSafe("dirtyFiles", 2));
        JSONObject unpushed = session(git("UNPUSHED", "").putSafe("commitsAhead", 1));
        JSONObject pushed = session(git("PUSHED", ""));
        JSONObject draft = session(git("PUSHED", "DRAFT"));
        JSONObject open = session(git("PUSHED", "OPEN"));
        JSONObject merged = session(git("MERGED", "MERGED"));
        JSONObject closed = session(git("PUSHED", "CLOSED"));
        List<SessionGitStatus.PullRequest> opened = new ArrayList<>();
        String dialogTitle = ui.t("Session info", "会话信息");
        String action = ui.t("Open pull request in browser", "在浏览器中打开拉取请求");

        AlertDialog[] fixture = {null};
        try {
            onMain(test, () -> {
                library.groups(List.of(dirty), List.of(), "Fixture", false);
                LinearLayout content = ui.column();
                for (JSONObject row : List.of(dirty, unpushed, pushed, draft, open, merged, closed)) {
                    View preview = library.gitPreview(row);
                    require(preview != null, "Git row preview absent.");
                    ui.add(content, preview, MATCH, WRAP);
                    View badge = library.rowBadge(row);
                    if (badge != null) ui.add(content, badge, WRAP, WRAP);
                }
                assertText(content, ui.t("2 uncommitted files", "2 个未提交的文件"));
                assertText(content, ui.t("1 local commit unpushed", "1 个未推送的提交"));
                assertText(content, ui.t("Committed & pushed", "已提交并推送"));
                assertText(content, "PR #28 · " + ui.t("Draft", "草稿"));
                assertText(content, "PR #28 · " + ui.t("Open", "待合并"));
                assertText(content, "PR #28 · " + ui.t("Merged into ", "已合并至 ") + "main");
                assertText(content, "PR #28 · " + ui.t("Closed", "已关闭"));
                assertText(content, "feature/docs → main");
                assertText(content, "0123abcd · Update documentation");
                assertText(content, ui.t("Pushed", "已推送"));
                assertText(content, ui.t("Draft PR", "PR 草稿"));
                assertText(content, ui.t("Open PR", "PR 待合并"));
                assertText(content, ui.t("Merged", "已合并"));
                JSONObject shared = new FixtureJson().putSafe("workspace", "WORKSPACE_IN_PLACE")
                        .putSafe("gitStatus", new FixtureJson().putSafe("state", "GIT_STATE_CLEAN"));
                View sharedInfo = info.content(shared, "Fixture machine", "", null, null, null);
                assertText(sharedInfo, ui.t("Shared project directory", "共享项目目录"));
                require(library.gitPreview(shared) == null && find(sharedInfo, "Git") == null,
                        "Empty CLEAN projection claimed a Git workspace.");
                require(library.rowBadge(dirty) == null && library.rowBadge(unpushed) == null
                                && library.rowBadge(closed) == null
                                && library.rowBadge(session(git("PUSHED", "OPEN"))
                                        .putSafe("status", "SESSION_STATUS_WAITING_INPUT")) == null
                                && library.rowBadge(session(git("PUSHED", "OPEN"))
                                        .putSafe("activeBackgroundCount", 1)) == null,
                        "A delivery badge replaced an active or urgent state.");
                fixture[0] = new AlertDialog.Builder(activity).setTitle(ROWS).setView(ui.scroll(content))
                        .setPositiveButton(ui.t("Close", "关闭"), null).show();
            });
            click(test, ROWS, ui.t("Close", "关闭"));

            onMain(test, () -> {
                View view = info.content(dirty, "Fixture machine", "", null, null, opened::add);
                assertText(view, "Fixture machine / documentation");
                assertText(view, ui.t("Dedicated Git worktree", "独立 Git 工作树"));
                assertText(view, ui.t("Remote base branch", "远程基准分支"));
                assertText(view, "release/base");
                assertText(view, "feature/docs");
                assertText(view, "main");
                assertText(view, ui.t("2 uncommitted files", "2 个未提交的文件"));
                assertText(view, "PR #28 · " + ui.t("Open", "待合并") + " · Fix spelling");
                require(find(view, "/private/worktree") == null, "Raw machine path appeared in session info.");
                View bad = info.content(session(git("PUSHED", "OPEN")
                                .putSafe("prUrl", "https://github.com/Fixture/Project/pull/29")),
                        "", "", null, null, opened::add);
                require(find(bad, action) == null && find(bad, "PR #28 · " + ui.t("Open", "待合并")) != null,
                        "Missing canonical HTTPS identity should hide only the browser action.");
                info.show(open, "Fixture machine", "", null, null, opened::add);
                require(opened.isEmpty(), "The browser action ran automatically.");
            });
            click(test, dialogTitle, action);
            onMain(test, () -> {
                SessionGitStatus.PullRequest expected = new SessionGitStatus.PullRequest(
                        "github.com", "fixture", "project", 28);
                require(opened.equals(List.of(expected)), "Browser action left the exact configured PR.");
                require(expected.ref().optLong("number") == 28, "Wrong number sent for resolution.");
                FixtureJson row = new FixtureJson().putSafe("host", "github.com").putSafe("owner", "fixture")
                        .putSafe("repo", "project").putSafe("number", 28).putSafe("found", true).putSafe("url", URL);
                require(URL.equals(expected.resolvedUrl(response(new JSONArray().put(row)))),
                        "A canonical matched resolver reply did not survive.");
                for (String bad : List.of(
                        "http://github.com/Fixture/Project/pull/28", URL + "?redirect=https://example.com",
                        URL + "#fragment", "https://user@github.com/Fixture/Project/pull/28",
                        "https://github.com:443/Fixture/Project/pull/28", "https://github.com/%46ixture/Project/pull/28",
                        "https://github.com/Fixture/Other/pull/28", "https://example.com/Fixture/Project/pull/28")) {
                    row.putSafe("url", bad);
                    require(expected.resolvedUrl(response(new JSONArray().put(row))).isEmpty(),
                            "Resolver accepted a different or unsafe PR URL: " + bad);
                }
                row.putSafe("url", URL).putSafe("found", false);
                require(expected.resolvedUrl(response(new JSONArray().put(row))).isEmpty(),
                        "Resolver accepted a not-found PR.");
                row.putSafe("found", true);
                require(expected.resolvedUrl(response(new JSONArray().put(row).put(row))).isEmpty(),
                        "Resolver accepted an ambiguous reply.");
                row.putSafe("host", "example.com");
                require(expected.resolvedUrl(response(new JSONArray().put(row))).isEmpty(),
                        "Resolver accepted a different host echo.");
            });
        } finally {
            onMain(test, () -> {
                info.dismiss();
                if (fixture[0] != null) fixture[0].dismiss();
            });
        }
    }

    private static FixtureJson session(JSONObject git) {
        return new FixtureJson().putSafe("sessionId", SESSION).putSafe("machineId", MACHINE)
                .putSafe("title", "Fixture session").putSafe("projectId", "documentation")
                .putSafe("status", "SESSION_STATUS_IDLE").putSafe("branch", "old-launch-branch")
                .putSafe("workspaceStrategy", new FixtureJson().putSafe("mode", "WORKSPACE_WORKTREE")
                        .putSafe("branch", "worktree-branch").putSafe("baseRef", "release/base")
                        .putSafe("fromRemote", true).putSafe("worktreePath", "/private/worktree"))
                .putSafe("gitStatus", git);
    }

    private static FixtureJson git(String state, String review) {
        FixtureJson row = new FixtureJson().putSafe("state", "GIT_STATE_" + state)
                .putSafe("branch", "feature/docs").putSafe("targetRef", "main")
                .putSafe("headCommit", "0123abcd892deaf").putSafe("headSubject", "Update documentation");
        return review.isEmpty() ? row : row.putSafe("prState", "PULL_REQUEST_STATE_" + review)
                .putSafe("prUrl", URL).putSafe("prNumber", 28).putSafe("prTitle", "Fix spelling");
    }

    private static JSONObject response(JSONArray rows) {
        return new FixtureJson().putSafe("pullRequests", rows);
    }

    private static final class FixtureJson extends JSONObject {
        FixtureJson putSafe(String key, Object value) {
            try {
                put(key, value);
                return this;
            } catch (JSONException impossible) {
                throw new AssertionError(impossible);
            }
        }
    }

    private static void assertText(View root, String label) {
        require(find(root, label) != null, "Missing Git label: " + label);
    }

    private static TextView find(View root, String label) {
        if (root instanceof TextView text && label.contentEquals(text.getText())) return text;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                TextView match = find(group.getChildAt(i), label);
                if (match != null) return match;
            }
        }
        return null;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
