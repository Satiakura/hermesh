package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Git metadata in the authenticated session projection. */
final class SessionGitStatus {
    private static final String GIT = "GIT_STATE_";
    private static final String PR = "PULL_REQUEST_STATE_";
    private static final Pattern PR_PATH = Pattern.compile(
            "/([A-Za-z0-9_-][A-Za-z0-9_.-]{0,99})/([A-Za-z0-9_.-]{1,100})/pull/([1-9][0-9]{0,9})");
    private static final Pattern PR_HOST = Pattern.compile(
            "(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\\.)+[A-Za-z][A-Za-z0-9-]{0,62}");
    private static final Pattern HASH = Pattern.compile("[0-9a-fA-F]{7,64}");
    private static final Pattern INVISIBLE = Pattern.compile("[\\p{Cc}\\p{Cf}]");
    private static final long MAX_PR = 0xffff_ffffL;

    record Label(String text, int color, int background) {}

    record PullRequest(String host, String owner, String repo, long number) {
        static PullRequest parse(String url, long number) {
            if (url == null || url.length() > 560 || number <= 0 || number > MAX_PR) return null;
            try {
                URI uri = new URI(url);
                String host = uri.getHost();
                if (!"https".equals(uri.getScheme()) || host == null || host.length() > 253
                        || !PR_HOST.matcher(host).matches() || uri.getRawUserInfo() != null
                        || !host.equalsIgnoreCase(uri.getRawAuthority())
                        || uri.getRawQuery() != null || uri.getRawFragment() != null) return null;
                String path = uri.getRawPath();
                if (path == null) return null;
                Matcher match = PR_PATH.matcher(path);
                if (!match.matches() || match.group(2).equals(".") || match.group(2).equals("..")
                        || Long.parseLong(match.group(3)) != number) return null;
                return new PullRequest(host.toLowerCase(Locale.ROOT), match.group(1).toLowerCase(Locale.ROOT),
                        match.group(2).toLowerCase(Locale.ROOT), number);
            } catch (URISyntaxException | NumberFormatException invalid) {
                return null;
            }
        }

        JSONObject ref() {
            try {
                return new JSONObject().put("host", host).put("owner", owner)
                        .put("repo", repo).put("number", number);
            } catch (JSONException impossible) {
                throw new IllegalStateException(impossible);
            }
        }

        /** Open only the unique same-project HTTPS target returned by the scoped resolver. */
        String resolvedUrl(JSONObject response) {
            JSONArray matches = response == null ? null : response.optJSONArray("pullRequests");
            if (matches == null || matches.length() != 1) return "";
            JSONObject row = matches.optJSONObject(0);
            if (row == null || !Boolean.TRUE.equals(row.opt("found"))
                    || !host.equalsIgnoreCase(row.optString("host"))
                    || !owner.equalsIgnoreCase(row.optString("owner"))
                    || !repo.equalsIgnoreCase(row.optString("repo"))
                    || number != positiveUint32(row, "number")) return "";
            String url = row.optString("url");
            return equals(parse(url, number)) ? url : "";
        }
    }

    final String branch;
    final String target;
    final String commit;
    final String title;
    final PullRequest pullRequest;
    private final long number;
    private final String state;
    private final String prState;
    private final long dirtyFiles;
    private final long commitsAhead;

    SessionGitStatus(JSONObject session) {
        JSONObject git = session.optJSONObject("gitStatus");
        JSONObject workspace = session.optJSONObject("workspaceStrategy");
        branch = first(plain(git, "branch", 160), plain(workspace, "branch", 160),
                plain(session, "branch", 160));
        target = plain(git, "targetRef", 160);
        String hash = plain(git, "headCommit", 64);
        String subject = plain(git, "headSubject", 200);
        commit = HASH.matcher(hash).matches() ? hash.substring(0, Math.min(8, hash.length()))
                + (subject.isEmpty() ? "" : " · " + subject) : "";
        title = plain(git, "prTitle", 200);
        state = plain(git, "state", 48);
        prState = plain(git, "prState", 48);
        number = positiveUint32(git, "prNumber");
        pullRequest = git == null ? null : PullRequest.parse(git.optString("prUrl"), number);
        dirtyFiles = positiveUint32(git, "dirtyFiles");
        commitsAhead = positiveUint32(git, "commitsAhead");
    }

    static PullRequest pullRequest(JSONObject session) {
        JSONObject git = session == null ? null : session.optJSONObject("gitStatus");
        return git == null ? null : PullRequest.parse(git.optString("prUrl"), positiveUint32(git, "prNumber"));
    }

    Label badge(HermeshUi ui) {
        if ((PR + "CLOSED").equals(prState)) return null;
        if ((PR + "MERGED").equals(prState) || (GIT + "MERGED").equals(state)) {
            return label(ui.t("Merged", "已合并"), GREEN, GREEN_LIGHT);
        }
        if (!(GIT + "PUSHED").equals(state)) return null;
        return switch (prState) {
            case PR + "DRAFT" -> label(ui.t("Draft PR", "PR 草稿"), MUTED, LIGHT);
            case PR + "OPEN" -> label(ui.t("Open PR", "PR 待合并"), BLUE_INK, BLUE_LIGHT);
            default -> label(ui.t("Pushed", "已推送"), GREEN, GREEN_LIGHT);
        };
    }

    Label summary(HermeshUi ui, boolean showClean) {
        if ((GIT + "DIRTY").equals(state)) {
            return label(dirtyFiles <= 0 ? ui.t("Uncommitted changes", "有未提交的变更")
                    : ui.t(dirtyFiles + (dirtyFiles == 1 ? " uncommitted file" : " uncommitted files"),
                            dirtyFiles + " 个未提交的文件"), AMBER, AMBER_LIGHT);
        }
        if ((GIT + "UNPUSHED").equals(state)) {
            return label(commitsAhead <= 0 ? ui.t("Unpushed commits", "有未推送的提交")
                    : ui.t(commitsAhead + (commitsAhead == 1 ? " local commit unpushed" : " local commits unpushed"),
                            commitsAhead + " 个未推送的提交"), AMBER, AMBER_LIGHT);
        }
        Label pr = review(ui);
        if (pr != null) return pr;
        return switch (state) {
            case GIT + "CLEAN" -> showClean && (!commit.isEmpty() || !target.isEmpty())
                    ? label(ui.t("Working tree clean", "工作树无未提交变更"), MUTED, LIGHT) : null;
            case GIT + "PUSHED" -> label(ui.t("Committed & pushed", "已提交并推送"), GREEN, GREEN_LIGHT);
            case GIT + "MERGED" -> label(merged(ui), GREEN, GREEN_LIGHT);
            default -> null;
        };
    }

    Label review(HermeshUi ui) {
        if (number == 0) return null;
        String prefix = "PR #" + number;
        return switch (prState) {
            case PR + "CLOSED" -> label(prefix + " · " + ui.t("Closed", "已关闭"), MUTED, LIGHT);
            case PR + "MERGED" -> label(prefix + " · " + merged(ui), GREEN, GREEN_LIGHT);
            case PR + "DRAFT" -> label(prefix + " · " + ui.t("Draft", "草稿"), MUTED, LIGHT);
            case PR + "OPEN" -> label(prefix + " · " + ui.t("Open", "待合并"), BLUE_INK, BLUE_LIGHT);
            default -> label(prefix, MUTED, LIGHT);
        };
    }

    private String merged(HermeshUi ui) {
        return target.isEmpty() ? ui.t("Merged", "已合并") : ui.t("Merged into ", "已合并至 ") + target;
    }

    String branchPath() {
        return branch.isEmpty() || target.isEmpty() || target.equals(branch) ? branch : branch + " → " + target;
    }

    private static Label label(String text, int color, int background) {
        return new Label(text, color, background);
    }

    static String plain(JSONObject row, String key, int limit) {
        Object raw = row == null ? null : row.opt(key);
        if (!(raw instanceof String value)) return "";
        value = INVISIBLE.matcher(value).replaceAll(" ").trim();
        return value.length() <= limit ? value : value.substring(0, limit - 1) + "…";
    }

    private static long positiveUint32(JSONObject row, String key) {
        Object value = row == null ? null : row.opt(key);
        if (!(value instanceof Integer || value instanceof Long)) return 0;
        long n = ((Number) value).longValue();
        return n > 0 && n <= MAX_PR ? n : 0;
    }

    private static String first(String... values) {
        for (String value : values) if (!value.isEmpty()) return value;
        return "";
    }
}
