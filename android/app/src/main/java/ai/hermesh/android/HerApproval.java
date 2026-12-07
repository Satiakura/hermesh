package ai.hermesh.android;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.regex.Pattern;

/** A specific live tool request, never permission for future calls. */
record HerApproval(String task, String agent, String agentName, String call, String tool,
                   String summary, String reason, String details, String scope, int waiting, String browserTab) {
    private static final int MAX_DETAILS = 8_000;
    private static final Pattern BUILTIN_TAB = Pattern.compile("[1-9][0-9]{0,9}");

    enum Decision {
        ALLOW_ONCE("approve"), DENY("deny");
        final String wire;
        Decision(String wire) { this.wire = wire; }
    }

    static HerApproval pending(JSONObject snapshot) {
        if (snapshot == null) return null;
        JSONObject task = snapshot.optJSONObject("active_task");
        if (hasRequests(task)) return from(task, "", "");
        JSONArray agents = snapshot.optJSONArray("agents");
        for (int i = 0; agents != null && i < agents.length(); i++) {
            JSONObject agent = agents.optJSONObject(i);
            if (agent == null || !"running".equals(agent.opt("status"))) continue;
            task = agent.optJSONObject("active_task");
            if (!hasRequests(task)) continue;
            String id = text(agent, "agent_id");
            String description = text(agent, "description");
            return identifier(id) ? from(task, id, description.isEmpty() ? text(agent, "name") : description) : null;
        }
        return null;
    }

    private static boolean hasRequests(JSONObject task) {
        JSONArray requests = task == null ? null : task.optJSONArray("approvals");
        return requests != null && requests.length() > 0;
    }

    private static HerApproval from(JSONObject task, String agent, String agentName) {
        JSONArray requests = task.optJSONArray("approvals");
        JSONObject request = requests.optJSONObject(0);
        String taskId = text(task, "task_id"), call = text(request, "call_id");
        if (!identifier(taskId) || !identifier(call)) return null;
        String tool = text(request, "name");
        JSONObject args = request.optJSONObject("args");
        if ("call_tool".equals(tool)) {
            tool = text(args, "name");
            args = args == null ? null : args.optJSONObject("arguments");
        }
        String scope = "", details = preview(args);
        Object grants = request.opt("proposed_grants");
        if (grants instanceof JSONArray choices && choices.length() > 0) {
            JSONObject first = choices.optJSONObject(0);
            // The first offer names the specific site/app, not the broader alternatives.
            scope = text(first, "origin");
            if (scope.isEmpty() || scope.length() > 1_000) details = "";
        } else if (grants != null && grants != JSONObject.NULL && !(grants instanceof JSONArray)) {
            details = "";
        }
        if (!identifier(tool) || "browser_wait".equals(tool)) details = "";
        String tab = "browser_wait".equals(tool) && !Boolean.TRUE.equals(request.opt("own_browser")) ? handoffTab(args) : null;
        return new HerApproval(taskId, agent, label(agentName, 300), call, label(tool, 200),
                label(text(request, "summary"), 1_000), label(text(request, "reason"), 1_000),
                details, label(scope, 1_000), requests.length(), tab);
    }

    boolean canAllow() { return !details.isEmpty(); }

    // Empty means the host will attest the tab captured when it issued the request.
    private static String handoffTab(JSONObject args) {
        if (args == null || text(args, "user").isBlank()) return null;
        if (args.isNull("tab")) return "";
        String tab = text(args, "tab");
        return BUILTIN_TAB.matcher(tab).matches() && Long.parseLong(tab) <= 0xffff_ffffL ? tab : null;
    }

    private static String preview(JSONObject value) {
        if (value == null) return "";
        try {
            String raw = value.toString(2);
            if (raw.length() > MAX_DETAILS) return "";
            String visible = revealFormatting(raw);
            return visible.length() <= MAX_DETAILS ? visible : "";
        } catch (JSONException invalid) {
            return "";
        }
    }

    private static String label(String value, int limit) {
        String prefix = value.length() <= limit ? value : value.substring(0, limit) + "…";
        return revealFormatting(prefix);
    }

    private static String revealFormatting(String value) {
        StringBuilder result = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.getType(c) == Character.FORMAT || Character.isISOControl(c) && c != '\n' && c != '\t') {
                String hex = Integer.toHexString(c);
                result.append("\\u").append("0000", 0, 4 - hex.length()).append(hex);
            } else {
                result.append(c);
            }
        }
        return result.toString();
    }

    private static boolean identifier(String value) {
        return !value.isEmpty() && value.length() <= 512 && value.equals(value.trim())
                && value.codePoints().noneMatch(code -> Character.isISOControl(code) || Character.getType(code) == Character.FORMAT);
    }

    private static String text(JSONObject node, String field) {
        return node != null && node.opt(field) instanceof String value ? value : "";
    }
}
