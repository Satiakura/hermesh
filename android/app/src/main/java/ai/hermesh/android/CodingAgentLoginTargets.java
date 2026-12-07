package ai.hermesh.android;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Sign-in guidance for installed, enabled providers from the selected target's live catalog. */
final class CodingAgentLoginTargets {
    enum State { READY, SIGNED_OUT, UNAVAILABLE }

    record Target(String machineId, String projectId, String instanceId, String displayName, String driver, String flavor) {
        boolean allowedOn(JSONObject project) {
            return project != null && projectAllows(project, instanceId, driver, flavor);
        }

        String driverId() {
            return switch (driver) {
                case "claude", "codex" -> instanceId.equals(driver) ? driver : "";
                case "acp" -> instanceId.equals(flavor) && ORDER.contains(flavor)
                        && !"claude".equals(flavor) && !"codex".equals(flavor) ? flavor : "";
                default -> "";
            };
        }
    }

    private static final List<String> ORDER = List.of("claude", "codex", "gemini", "antigravity", "cursor",
            "copilot", "opencode", "qwen", "goose", "auggie", "kimi", "kiro", "qoder", "qoder-cn",
            "deepseek", "codebuddy", "grok");

    private record Row(Target target, State state) {}

    private CodingAgentLoginTargets() {}

    /** The caller must pass a fresh response from a request scoped to this exact machine and project. */
    static List<Target> signedOut(JSONObject liveReply, JSONObject machine, JSONObject project) {
        List<Target> result = new ArrayList<>();
        for (Row row : reviewed(liveReply, machine, project)) {
            if (row.state() == State.SIGNED_OUT) result.add(row.target());
        }
        result.sort(Comparator.comparingInt(CodingAgentLoginTargets::order));
        return List.copyOf(result);
    }

    static State current(JSONObject liveReply, JSONObject machine, JSONObject project, Target expected) {
        if (expected == null) return State.UNAVAILABLE;
        for (Row row : reviewed(liveReply, machine, project)) {
            if (row.target().equals(expected)) return row.state();
        }
        return State.UNAVAILABLE;
    }

    private static List<Row> reviewed(JSONObject reply, JSONObject machine, JSONObject project) {
        if (reply == null || machine == null || project == null || !StartSessionDialog.reachable(machine)) {
            return List.of();
        }
        String machineId = machine.optString("machineId");
        String chosenProject = project.optString("projectId");
        if (!chosenProject.isEmpty() && !machineId.equals(project.opt("machineId"))) return List.of();
        String projectId = chosenProject.isEmpty() ? "scratch" : chosenProject;
        List<JSONObject> providers = StartSessionDialog.rows(reply, "providers");
        Map<String, Integer> occurrences = new HashMap<>();
        for (JSONObject provider : providers) {
            if (provider.opt("instanceId") instanceof String id) occurrences.merge(id, 1, Integer::sum);
        }
        List<Row> result = new ArrayList<>();
        for (JSONObject provider : providers) {
            String id = validId(provider.opt("instanceId"));
            String driver = validId(provider.opt("driver"));
            String flavor = validId(provider.opt("acpFlavor"));
            if (id.isEmpty() || driver.isEmpty() || "her".equals(id) || "her".equals(driver)
                    || "her".equals(flavor) || occurrences.getOrDefault(id, 0) != 1
                    || "acp".equals(driver) != !flavor.isEmpty()
                    || !Boolean.TRUE.equals(provider.opt("enabled")) || !Boolean.TRUE.equals(provider.opt("installed"))
                    || !projectAllows(project, id, driver, flavor)) continue;
            Object compatibility = provider.opt("compatibility");
            if (compatibility != null && !"COMPATIBILITY_STATUS_UNSPECIFIED".equals(compatibility)
                    && !"COMPATIBILITY_STATUS_SUPPORTED".equals(compatibility)
                    && !"COMPATIBILITY_STATUS_GRACEFUL".equals(compatibility)) continue;
            Object auth = provider.opt("authenticated");
            if (auth != null && !(auth instanceof Boolean)) continue;
            // On the native protobuf JSON boundary, false scalar fields may be omitted.
            State state = Boolean.TRUE.equals(auth) ? State.READY : State.SIGNED_OUT;
            String name = provider.opt("displayName") instanceof String display && !display.trim().isEmpty()
                    && display.length() <= 128 && display.codePoints().noneMatch(code -> Character.isISOControl(code)
                            || Character.getType(code) == Character.FORMAT)
                    ? display : id;
            result.add(new Row(new Target(machineId, projectId, id, name, driver, flavor), state));
        }
        return result;
    }

    private static boolean projectAllows(JSONObject project, String id, String driver, String flavor) {
        JSONArray allowed = project.optJSONArray("agents");
        if (allowed == null) return !project.has("agents");
        if (allowed.length() == 0) return true;
        for (int i = 0; i < allowed.length(); i++) {
            Object candidate = allowed.opt(i);
            if (id.equals(candidate) || driver.equals(candidate) || !flavor.isEmpty() && flavor.equals(candidate)) return true;
        }
        return false;
    }

    private static String validId(Object candidate) {
        return candidate instanceof String id && id.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}") ? id : "";
    }

    private static int order(Target target) {
        int rank = ORDER.indexOf(target.instanceId());
        return rank == -1 ? ORDER.size() : rank;
    }
}
