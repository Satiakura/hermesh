package ai.hermesh.android;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Set;
import java.util.regex.Pattern;

/** Restrict manual cleanup to one exact, host-verified worktree. */
final class WorktreeRelease {
    private static final Pattern SESSION_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}");
    private static final Set<String> SETTLED = Set.of("SESSION_STATUS_IDLE", "SESSION_STATUS_CRASHED", "SESSION_STATUS_ARCHIVED");
    private static final String UNBLOCKED = "WORKSPACE_BLOCK_UNSPECIFIED";

    record Target(String sessionId, String projectId, String path, String title) {
        String label() { return title.isBlank() ? sessionId : title; }
    }

    record Outcome(boolean released, String block, String error) {}

    static boolean supported(JSONObject status) {
        JSONArray methods = status == null ? null : status.optJSONArray("methods");
        for (int i = 0; methods != null && i < methods.length(); i++) {
            if ("ReleaseWorkspaces".equals(methods.opt(i))) return true;
        }
        return false;
    }

    static Target target(JSONObject row) {
        if (row == null || !SETTLED.contains(row.optString("status")) || !unblocked(row)) return null;
        String id = row.optString("sessionId");
        String project = row.optString("projectId");
        String path = row.optString("path");
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        if (!SESSION_ID.matcher(id).matches() || project.isBlank() || "scratch".equals(project)
                || !(path.startsWith("/") || path.startsWith("\\\\") || path.matches("^[A-Za-z]:[\\\\/].*"))
                || !path.substring(slash + 1).equals(id)) return null;
        return new Target(id, project, path, row.optString("title"));
    }

    static JSONObject find(JSONObject snapshot, String id) {
        JSONArray rows = snapshot == null ? null : snapshot.optJSONArray("workspaces");
        JSONObject result = null;
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null || !id.equals(row.optString("sessionId"))) continue;
            if (result != null) return null;
            result = row;
        }
        return result;
    }

    static Outcome outcome(JSONObject response, String id) {
        JSONArray results = response == null ? null : response.optJSONArray("results");
        JSONObject row = results != null && results.length() == 1 ? results.optJSONObject(0) : null;
        if (row == null || !id.equals(row.optString("sessionId"))) return null;
        Object flag = row.opt("released");
        if (flag != null && !(flag instanceof Boolean)) return null;
        String block = row.optString("block");
        String error = row.optString("error");
        if (Boolean.TRUE.equals(flag)) return unblocked(row) && error.isEmpty() ? new Outcome(true, "", "") : null;
        return unblocked(row) && error.isBlank() ? null : new Outcome(false, block, error);
    }

    private static boolean unblocked(JSONObject row) {
        return !row.has("block") || UNBLOCKED.equals(row.opt("block"));
    }
}
