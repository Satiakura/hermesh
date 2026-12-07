package ai.hermesh.android;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

final class WorkOverviewCases {
    static void verify() throws Exception {
        ZoneId ny = ZoneId.of("America/New_York");
        WorkFilters.Filter filter = new WorkFilters.Filter("codex", "removed-machine", "same-name", "owner");
        WorkOverview.Range fall = new WorkOverview.Range("fixture", ny, LocalDate.of(2026, 11, 1), 1, filter, "v");
        require(fall.bucketCount() == 25 && fall.presentBucket(Instant.parse("2026-11-01T06:30:00Z")) == 2,
                "repeated local hour must remain a separate bucket");
        WorkOverview.Range spring = new WorkOverview.Range("fixture", ny, LocalDate.of(2026, 3, 8), 1, filter, "v");
        require(spring.bucketCount() == 23 && spring.presentBucket(Instant.parse("2026-03-08T07:30:00Z")) == 2,
                "skipped local hour must not create an empty extra bucket");
        JSONObject page = fall.parameters();
        JSONObject where = page.getJSONObject("filter");
        require("America/New_York".equals(page.getString("timeZone")) && "WORK_BUCKET_HOUR".equals(page.getString("bucket"))
                        && where.getString("agent").equals("codex") && where.getString("machineId").equals("removed-machine")
                        && where.getString("projectId").equals("same-name") && where.getString("client").equals("owner")
                        && page.getBoolean("previous"),
                "the page must send one combined filter and ask for the comparable period");
        JSONObject menus = fall.menuKey().menuParameters();
        require(menus.getString("bucket").equals("WORK_BUCKET_NONE") && menus.getJSONArray("groupBy").length() == 4
                        && !menus.has("filter") && !menus.has("previous"),
                "the menus must use unfiltered totals grouped by all four dimensions");

        JSONObject removed = group("codex", "removed-machine", "same-name", "owner");
        JSONObject otherMachine = group("codex", "current-machine", "same-name", "owner");
        JSONObject otherAgent = group("claude", "removed-machine", "same-name", "owner");
        JSONObject otherClient = group("codex", "removed-machine", "same-name", "automation");
        JSONObject response = new JSONObject().put("rangeSessions", new JSONArray()
                .put(session(removed, 1, 7, 2)).put(session(otherMachine, 1, 2, 1))
                .put(session(otherAgent, 1, 3, 2)).put(session(otherClient, 1, 4, 1)))
                .put("rangeTurns", new JSONArray().put(turn(removed, 1, 6, 1, 52, 14, 120)));
        WorkFilters.Choices choices = WorkFilters.choices(response, filter);
        require(choices.agents().size() == 2 && choices.agents().get(0).sessions() == 7
                        && choices.agents().get(0).tokens() == 66,
                "choosing an agent must preserve the other two filters");
        require(choices.clients().size() == 2 && choices.clients().get(0).sessions() == 7,
                "choosing a client must preserve the agent and place");
        require(choices.machines().size() == 2 && choices.machines().get(0).id().equals("removed-machine")
                        && choices.machines().get(0).projects().get(0).sessions() == 7
                        && choices.machines().get(1).projects().get(0).sessions() == 2,
                "old and current machines must have independent counts for projects with the same ID");
        require(WorkFilters.choices(null, filter).machines().get(0).projects().get(0).id().equals("same-name"),
                "the selected historical project must remain clearable while its history is missing");

        WorkTimeline.Window window = new WorkTimeline.Window(ny, LocalDate.of(2026, 12, 4), filter);
        int today = window.days() - 1;
        JSONObject timeline = window.parameters();
        require(window.first().getDayOfWeek().getValue() == 7 && window.days() == 125
                        && timeline.getString("bucket").equals("WORK_BUCKET_DAY") && timeline.getBoolean("turnsOnly")
                        && timeline.getJSONObject("filter").getString("machineId").equals("removed-machine"),
                "weekly timeline should cover Sunday-first weeks through the current local day");
        JSONObject series = new JSONObject().put("turns", new JSONArray()
                .put(turn(removed, today - 2, 1, 0, 4, 6, 30))
                .put(turn(removed, today - 1, 1, 0, 5, 15, 70))
                .put(turn(otherAgent, today - 1, 2, 0, 20, 30, 60))
                .put(turn(removed, today + 1, 1, 0, 9, 9, 9)));
        WorkTimeline.Timeline cells = WorkTimeline.read(window, series);
        require(cells.days().size() == 125 && cells.active() == 2 && cells.streak() == 2
                        && cells.days().get(today).level() == 0 && cells.days().get(today - 1).tokens() == 70
                        && cells.days().get(today - 1).turns() == 3 && cells.days().get(today - 1).busySeconds() == 130
                        && cells.days().get(today - 1).level() > cells.days().get(today - 2).level(),
                "heatmap must combine rows but skip future dates and preserve yesterday's streak before today's first turn");

        JSONObject measurements = new JSONObject()
                .put("rangeSessions", new JSONArray().put(session(removed, 0, 2, 1)))
                .put("sessions", new JSONArray().put(session(removed, 1, 2, 1)).put(session(removed, 2, 2, 1)))
                .put("rangeTurns", new JSONArray().put(turn(removed, 0, 3, 1, 24, 6, 100)))
                .put("turns", new JSONArray().put(turn(removed, 2, 2, 1, 14, 6, 55))
                        .put(turn(otherAgent, 2, 1, 0, 10, 0, 45)));
        WorkOverview.Result result = new WorkOverview.Result(measurements);
        WorkOverview.Bucket detail = result.bucket(2);
        require(result.sessionTotal == 2 && result.buckets(fall, false)[1] == 2 && result.buckets(fall, true)[2] == 30
                        && result.busySeconds == 100 && detail.sessions == 2 && detail.done == 1 && detail.turns == 3
                        && detail.failed == 1 && detail.input == 24 && detail.output == 6 && detail.busySeconds == 100,
                "time drilldown must use its bucket while the range counts each session only once");
    }

    private static JSONObject group(String agent, String machine, String project, String client) throws Exception {
        return new JSONObject().put("agent", agent).put("machineId", machine).put("projectId", project).put("client", client);
    }

    private static JSONObject session(JSONObject group, int bucket, int sessions, int done) throws Exception {
        return new JSONObject().put("group", group).put("bucket", bucket).put("sessions", sessions).put("done", done);
    }

    private static JSONObject turn(JSONObject group, int bucket, int turns, int failed, int input, int output, int busy) throws Exception {
        return new JSONObject().put("group", group).put("bucket", bucket).put("turns", turns).put("failedTurns", failed)
                .put("inputTokens", Integer.toString(input)).put("outputTokens", Integer.toString(output))
                .put("busySeconds", Integer.toString(busy));
    }

    private static void require(boolean result, String message) {
        if (!result) throw new AssertionError(message);
    }
}
