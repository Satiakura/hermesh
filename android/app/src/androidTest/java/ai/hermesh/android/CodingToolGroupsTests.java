package ai.hermesh.android;

import static ai.hermesh.android.CodingToolGroups.Verb.*;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Tests the pure reducer used by the coding timeline and its scroll anchors. */
final class CodingToolGroupsTests {
    private static final String SESSION = "s_coding";

    static void verify() throws Exception {
        JSONObject read = step("read", "run-a", "10", "TOOL_CALL").put("toolName", "Read");
        JSONObject shell = step("shell", "run-a", "12", "COMMAND_EXECUTION").put("status", "running");
        JSONObject edit = step("edit", "run-a", "14", "FILE_CHANGE").put("status", "completed");
        JSONObject search = step("find", "run-a", "16", "TOOL_CALL").put("toolName", "Glob");
        JSONObject readAgain = step("read2", "run-a", "18", "TOOL_CALL").put("toolName", "read_file");
        JSONObject network = step("net", "run-a", "20", "TOOL_CALL").put("toolName", "WebFetch");
        JSONObject mcp = step("connector", "run-a", "22", "TOOL_CALL").put("toolName", "mcp__fixture__library");
        JSONObject other = step("other", "run-a", "24", "TOOL_CALL").put("toolName", "local_fixture");

        List<CodingToolGroups.Row> base = rows(read, shell);
        CodingToolGroups.Row group = rows(read, shell, edit, search, readAgain, network, mcp, other).get(0);
        require(base.size() == 1 && group.grouped() && group.key().equals(base.get(0).key()),
                "appending more steps lost the group identity");
        require(group.summary().running() && group.summary().buckets().equals(List.of(
                new CodingToolGroups.Bucket(READ, 2), new CodingToolGroups.Bucket(SHELL, 1),
                new CodingToolGroups.Bucket(EDIT, 1), new CodingToolGroups.Bucket(SEARCH, 1),
                new CodingToolGroups.Bucket(NETWORK, 1), new CodingToolGroups.Bucket(MCP, 1),
                new CodingToolGroups.Bucket(OTHER, 1))), "summary did not use the Swift verb order");
        require(group.items().get(5) == network && group.itemKeys().get(5).item().equals("net"),
                "folding lost the original item or its exact index");

        JSONObject older = step("old", "run-a", "8", "TOOL_CALL").put("toolName", "Read");
        require(rows(older).get(0).items().size() == 1 && base.get(0).items().size() == 2,
                "independently loaded pages were merged");
        List<CodingToolGroups.Row> contiguous = rows(older, read, shell);
        require(contiguous.size() == 1 && contiguous.get(0).itemKeys().contains(base.get(0).key()),
                "a validated prepend could not resolve the old first visible member");
        require(rows(older, read, step("start", "run-a", "11", "USER_MESSAGE"), shell).size() == 3,
                "group crossed a user message");

        for (JSONObject barrier : List.of(
                step("approval", "run-a", "11", "RUNTIME_REQUEST").put("requestId", "req-current"),
                step("plan", "run-a", "11", "PROPOSED_PLAN"),
                step("error", "run-a", "11", "ERROR"),
                step("todo", "run-a", "11", "TODO_LIST"),
                step("denied", "run-a", "11", "TOOL_CALL").put("status", "denied"),
                step("failed", "run-a", "11", "TOOL_CALL").put("status", "failed"),
                step("exit", "run-a", "11", "COMMAND_EXECUTION").put("exitCode", 1),
                step("question", "run-a", "11", "TOOL_CALL").put("toolName", "Run mcp__agent__ask_question"),
                step("progress", "run-a", "11", "TOOL_CALL").put("toolName", "Tool: ctl/Update_Plan"),
                step("bound", "run-a", "11", "TOOL_CALL").put("requestId", "req-other"),
                step("unknown", "run-a", "11", "FUTURE_ITEM"),
                step("bad-seq", "run-a", "0", "TOOL_CALL"),
                step("sibling", "run-a", "11", "TOOL_CALL").put("sessionId", "s_sibling"),
                step("next-turn", "run-b", "11", "TOOL_CALL"))) {
            List<CodingToolGroups.Row> split = rows(read, barrier, shell);
            require(split.size() == 3 && split.stream().noneMatch(CodingToolGroups.Row::grouped)
                    && split.get(1).items().get(0) == barrier, "group hid barrier: " + barrier);
        }
        require(rows(read, JSONObject.NULL, shell).size() == 2, "an omitted item joined disjoint groups");
        require(rows(shell, read).size() == 2, "group joined out-of-order sequences");
        JSONObject sameID = step("read", "run-a", "11", "TOOL_CALL");
        JSONObject sameSeq = step("read2", "run-a", "10", "TOOL_CALL");
        for (JSONObject duplicate : List.of(read, sameID, sameSeq)) {
            List<CodingToolGroups.Row> rows = rows(read, duplicate, shell);
            Set<CodingToolGroups.Key> keys = new HashSet<>();
            require(rows.size() == 3 && rows.stream().allMatch(row -> !row.grouped() && keys.add(row.key())),
                    "an ambiguous identity hid a row or reused its anchor");
        }
        require(rows(read, step("read", "run-b", "15", "TOOL_CALL")).stream().map(CodingToolGroups.Row::key)
                        .distinct().count() == 2, "bare item IDs collided across runs");
    }

    private static JSONObject step(String id, String run, String seq, String kind) throws Exception {
        return new JSONObject().put("itemId", id).put("sessionId", SESSION).put("runId", run)
                .put("seq", seq).put("kind", "TURN_ITEM_KIND_" + kind);
    }

    private static List<CodingToolGroups.Row> rows(Object... items) {
        return CodingToolGroups.rows(new JSONArray(List.of(items)), SESSION);
    }

    private static void require(boolean ok, String reason) {
        if (!ok) throw new AssertionError("Coding tool groups: " + reason);
    }
}
