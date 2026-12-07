package ai.hermesh.android;

import org.json.JSONObject;

final class SessionCheckpointCases {
    private SessionCheckpointCases() {}

    static void check() throws Exception {
        var target = new SessionCheckpoints.Target("o_owner", "m_machine", "s_session");
        var other = new SessionCheckpoints.Target("o_owner", "m_other", "s_session");
        JSONObject reply = new JSONObject("""
                {"projection":{"session":{"sessionId":"s_session","machineId":"m_machine",
                  "status":"SESSION_STATUS_CRASHED","workspaceStrategy":{"mode":"WORKSPACE_IN_PLACE","branch":"topic"}},
                  "runs":[{"sessionId":"s_session","runId":"run-2","ordinal":2,"status":"RUN_STATUS_FAILED","errorCode":"workspace_error"}],
                  "items":[{"sessionId":"s_session","runId":"run-2","kind":"TURN_ITEM_KIND_WORKSPACE","status":"failed",
                    "workspace":{"action":"WORKSPACE_ACTION_SWITCH","branch":"topic","previousBranch":"main"}}]}}
                """);
        var session = SessionCheckpoints.Snapshot.from(target, reply);
        require(session != null && session.fresh(), "live scoped projection");
        require(SessionCheckpoints.Snapshot.from(other, reply) == null, "reject scope mismatch");
        var recovery = SessionCheckpoints.branchRecovery(session);
        require(recovery != null && "main".equals(recovery.previous()), "adopt exact previous branch");
        session.projection().getJSONArray("items").getJSONObject(0).getJSONObject("workspace")
                .put("previousBranch", "--help");
        require(SessionCheckpoints.branchRecovery(session) == null, "reject invalid branch");
        session.projection().getJSONArray("items").getJSONObject(0).getJSONObject("workspace")
                .put("previousBranch", "main");
        session.projection().getJSONArray("runs").put(new JSONObject()
                .put("sessionId", "s_session").put("runId", "run-3").put("ordinal", 3).put("status", "RUN_STATUS_QUEUED"));
        require(SessionCheckpoints.branchRecovery(session) == null, "do not adopt previous branch after a newer turn");

        var fork = SessionCheckpoints.forkRequest(target, 0, "1111111111111111111111111111111111111111");
        require(fork.getString("sourceSessionId").equals("s_session") && fork.getInt("beforeRunOrdinal") == 1
                        && !fork.has("upToRunOrdinal") && !fork.has("sessionId")
                        && fork.getJSONObject("workspace").getString("mode").equals("WORKSPACE_WORKTREE"),
                "baseline fork selects turn zero and an isolated worktree");
        var rewind = SessionCheckpoints.recoveryRequest(target, SessionCheckpoints.Restore.CONVERSATION, "", 2);
        require(rewind.getString("sessionId").equals("s_session") && rewind.getInt("beforeRunOrdinal") == 2
                        && "REWIND_MODE_CONVERSATION_ONLY".equals(rewind.getString("mode"))
                        && !rewind.getBoolean("restoreFiles") && !rewind.getBoolean("interruptActive"),
                "conversation rewind keeps files and cannot force an interrupt");
    }

    private static void require(boolean check, String message) {
        if (!check) throw new AssertionError("Session checkpoints: " + message);
    }
}
