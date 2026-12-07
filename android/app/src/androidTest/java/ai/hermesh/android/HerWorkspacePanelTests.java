package ai.hermesh.android;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;

import static ai.hermesh.android.HerService.WorkspaceRead.*;

final class HerWorkspacePanelTests {
    static void check() throws Exception {
        JSONObject memory = request("bots/memory", MEMORY, "", "");
        require(memory.length() == 1 && memory.getString("bot_id").equals("her-fixture"), "Memory bot scope");
        JSONObject routine = request("bots/routine", ROUTINE, "task-1", "");
        require(routine.length() == 2 && routine.getString("routine_id").equals("task-1"), "Routine detail scope");
        JSONObject runs = request("bots/routine_runs", RUNS, "task-1", "run-2");
        require(runs.getInt("limit") == 20 && runs.getString("before").equals("run-2"), "Earlier runs cursor");
        JSONObject run = request("bots/routine_run", RUN, "task-1", "run-1");
        require(run.length() == 3 && run.getString("run_id").equals("run-1"), "One routine run scope");
        JSONObject attached = HerService.routineRunCall("machine-fixture", "her-fixture", "task-1", "run-1", "live", "zh-CN");
        JSONObject attachedCall = attached.getJSONObject("call");
        require("machine-fixture".equals(attached.getString("machineId"))
                && "live".equals(attachedCall.getString("connectionId"))
                && "bots/routine_run".equals(attachedCall.getJSONObject("request").getString("method"))
                && new JSONObject(new String(Base64.getDecoder().decode(attachedCall.getJSONObject("request").getString("params")),
                        StandardCharsets.UTF_8)).toString().equals(run.toString()), "Open only the exact task and run on its attached Her connection");
        checkRunDetails();
        JSONObject files = request("deliveries/list", DELIVERIES, "", "260");
        require(files.get("before") instanceof Number && files.getLong("before") == 260, "Typed file cursor");
        require(!request("deliveries/list", DELIVERIES, "", "").has("before"), "Keep the first file page");

        JSONObject snapshot = new JSONObject();
        HerService.reduce(snapshot, new JSONObject("{\"type\":\"agent_started\",\"seq\":7,\"agent_id\":\"agent-1\","
                + "\"name\":\"Assistant\",\"description\":\"Review notes\",\"session_file\":\"private\"}"));
        HerService.reduce(snapshot, new JSONObject("{\"type\":\"agent_status\",\"seq\":8,\"agent_id\":\"agent-1\","
                + "\"status\":\"completed\",\"summary\":\"Review finished\"}"));
        JSONArray agents = snapshot.getJSONArray("agents");
        JSONObject agent = agents.getJSONObject(0);
        require(agents.length() == 1 && agent.getString("description").equals("Review notes")
                && agent.getString("status").equals("completed")
                && agent.getString("summary").equals("Review finished") && !agent.has("session_file"), "Scoped agent progress");

        JSONArray first = new JSONArray("[{\"id\":\"newer\"},{\"id\":\"overlap\"}]");
        HerWorkspacePanel.merge(first, new JSONArray("[{\"id\":\"overlap\"},{\"id\":\"older\"},{}]"), "id");
        require(first.length() == 3 && first.getJSONObject(2).getString("id").equals("older"), "Page overlap");
    }

    private static void checkRunDetails() throws Exception {
        JSONObject wire = new JSONObject("""
                {"run":{"id":"run-1","outcome":"reported","report":"Notes sent.",
                  "scheduled":"2026-12-04T10:00:00Z","started":"2026-12-04T10:02:30Z",
                  "ended":"2026-12-04T10:03:10Z","delivered":"2026-12-04T10:03:12Z","late":true,
                  "usage":{"per_model":{"one":{"input":10,"output":15,"cache_read":20},"two":{"cache_write":30}}},
                  "workspace_path":"private"}, "transcript":[{"type":"message","message_id":"private"}]}
                """);
        JSONObject projected = HerRoutineRunDetails.project(wire, "run-1");
        JSONObject run = projected.getJSONObject("run");
        require(run.optLong("tokens") == 75
                && HerRoutineRunDetails.lateSeconds(run) == 150
                && Long.valueOf(40).equals(HerRoutineRunDetails.durationSeconds(run, Instant.parse("2026-12-04T10:04:00Z")))
                && "2026-12-04T10:03:12Z".equals(run.optString("delivered"))
                && "Notes sent.".equals(run.optString("report")), "Display the selected run's elapsed time, delivery, delay, and total usage");
        require(projected.length() == 1 && !run.has("workspace_path") && !run.has("usage") && !projected.has("transcript"),
                "Do not retain transcript, files or per-model payload in Android run detail");
        boolean wrong = false;
        try { HerRoutineRunDetails.project(wire, "different-run"); }
        catch (org.json.JSONException expected) { wrong = true; }
        require(wrong, "Reject another run instead of showing its report");
        JSONObject skipped = HerRoutineRunDetails.project(new JSONObject("""
                {"run":{"id":"skipped","outcome":"skipped","started":null,"ended":"not-a-timestamp",
                  "usage":{"per_model":{"one":{"input":-1,"output":"invalid"}}}}}
                """), "skipped").getJSONObject("run");
        require(!skipped.has("ended") && !skipped.has("tokens")
                && HerRoutineRunDetails.durationSeconds(skipped, Instant.now()) == null,
                "Missing usage or start time is not a zero-length run");
        JSONObject running = HerRoutineRunDetails.project(new JSONObject("""
                {"run":{"id":"running","started":"2026-12-04T10:02:30Z","outcome":null}}
                """), "running").getJSONObject("run");
        require(Long.valueOf(25).equals(HerRoutineRunDetails.durationSeconds(running, Instant.parse("2026-12-04T10:02:55Z"))),
                "A run that hasn't finished shows its elapsed duration");
    }

    private static JSONObject request(String method, HerService.WorkspaceRead read, String routine, String cursor)
            throws Exception {
        JSONObject body = HerService.workspaceReadCall("machine-fixture", "her-fixture", read, routine, cursor, "zh-CN");
        JSONObject call = body.getJSONObject("call");
        JSONObject request = call.getJSONObject("request");
        require(body.getString("machineId").equals("machine-fixture") && !call.has("connectionId")
                && call.getString("locale").equals("zh-CN") && request.getString("method").equals(method), "Exact read route");
        return new JSONObject(new String(Base64.getDecoder().decode(request.getString("params")), StandardCharsets.UTF_8));
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
