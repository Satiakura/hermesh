package ai.hermesh.android;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

final class HerApprovalTests {
    public static void main(String[] args) throws Exception { run(); }

    static void run() throws Exception {
        JSONObject snapshot = new JSONObject("""
                {"session":{"session_id":"conv-b1"},"active_task":{"task_id":"main","approvals":[
                  {"call_id":"main-call","name":"read_file","args":{"path":"notes.txt"},"summary":"Read the notes"}
                ]},"agents":[{"agent_id":"a1","status":"running","name":"Research",
                  "active_task":{"task_id":"child","approvals":[
                    {"call_id":"agent-call","name":"call_tool","args":{"name":"list_folder","arguments":{"path":"docs"}}}
                  ]}}]}
                """);
        HerApproval own = HerApproval.pending(snapshot);
        require(own.canAllow() && own.agent().isEmpty() && own.details().contains("notes.txt"),
                "Her's own request takes priority and displays the actual arguments");
        checkCall(own, HerApproval.Decision.ALLOW_ONCE, "approval", "approve", "main-call", "");

        HerService.reduce(snapshot, new JSONObject("""
                {"type":"approval_resolved","seq":1,"call_id":"main-call","decision":{"type":"approve"}}
                """));
        HerApproval child = HerApproval.pending(snapshot);
        require(child.canAllow() && "Research".equals(child.agentName()) && "list_folder".equals(child.tool())
                        && child.details().contains("docs"),
                "a live child request keeps its named agent and the exact wrapped tool");
        checkCall(child, HerApproval.Decision.DENY, "agent_approval", "deny", "agent-call", "a1");
        HerService.reduce(snapshot, new JSONObject("""
                {"type":"agent_event","seq":2,"agent_id":"a1","event":
                  {"type":"approval_resolved","seq":1,"call_id":"agent-call","decision":{"type":"deny"}}}
                """));
        require(HerApproval.pending(snapshot) == null, "a child approval resolution retires the request");
        HerService.reduce(snapshot, new JSONObject("""
                {"type":"agent_event","seq":3,"agent_id":"a1","event":
                  {"type":"approval_requested","seq":2,"call_id":"second-call","name":"read_file","args":{"path":"today"}}}
                """));
        require("second-call".equals(HerApproval.pending(snapshot).call()), "new child approvals arrive from live events");
        HerService.reduce(snapshot, new JSONObject("""
                {"type":"agent_status","seq":4,"agent_id":"a1","status":"completed"}
                """));
        require(HerApproval.pending(snapshot) == null, "finished children cannot leave an active approval card");

        JSONObject unsupported = new JSONObject("""
                {"active_task":{"task_id":"private","approvals":[
                  {"call_id":"unsafe","name":"call_tool","args":{"name":"read_file","arguments":"not an object"}}
                ]}}
                """);
        HerApproval denyOnly = HerApproval.pending(unsupported);
        require(!denyOnly.canAllow(), "incomplete parameters cannot be approved");
        checkCall(denyOnly, HerApproval.Decision.DENY, "approval", "deny", "unsafe", "");
        try {
            HerService.approvalCall("m_1", "live", "conv-b1", denyOnly, HerApproval.Decision.ALLOW_ONCE, "en");
            throw new AssertionError("the typed wire builder accepted incomplete parameters");
        } catch (IllegalArgumentException expected) { }
        try {
            HerService.approvalCall("m_1", "", "conv-b1", own, HerApproval.Decision.ALLOW_ONCE, "en");
            throw new AssertionError("the typed wire builder permitted a replacement connection");
        } catch (IllegalArgumentException expected) { }
    }

    private static void checkCall(HerApproval approval, HerApproval.Decision choice, String opType, String decision,
                                  String callId, String agent) throws Exception {
        JSONObject body = HerService.approvalCall("m_1", "live", "conv-b1", approval, choice, "zh-CN");
        JSONObject call = body.getJSONObject("call"), request = call.getJSONObject("request");
        require("m_1".equals(body.getString("machineId")) && "live".equals(call.getString("connectionId"))
                        && "zh-CN".equals(call.getString("locale")) && "session/op".equals(request.getString("method")),
                "approval binds the current machine, live connection, and typed Her method");
        JSONObject params = new JSONObject(new String(Base64.getDecoder().decode(request.getString("params")),
                StandardCharsets.UTF_8));
        JSONObject op = params.getJSONObject("op"), response = op.getJSONObject("decision");
        require("conv-b1".equals(params.getString("session_id")) && opType.equals(op.getString("type"))
                        && callId.equals(op.getString("call_id")) && agent.equals(op.optString("agent"))
                        && op.length() == (agent.isEmpty() ? 3 : 4)
                        && decision.equals(response.getString("type")) && response.length() == 1,
                "wire has no prompt, future grant, or fallback operation");
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
