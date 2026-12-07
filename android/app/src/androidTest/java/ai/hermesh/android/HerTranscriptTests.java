package ai.hermesh.android;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

final class HerTranscriptTests {
    private HerTranscriptTests() {}

    static void check() throws Exception {
        JSONObject state = new JSONObject("""
                {"snapshot":{"transcript":{"items":[
                  {"type":"message","message_id":"hw_owner","message":{"role":"user","content":[
                    {"type":"text","text":"Where is the project?"}]}},
                  {"type":"message","message_id":"hidden","mail":{"kind":"report"},
                    "message":{"role":"user","content":[{"type":"text","text":"internal agent report"}]}},
                  {"type":"message","message_id":"answer","message":{"role":"assistant","content":[
                    {"type":"thinking","text":"private reasoning"},
                    {"type":"text","text":"draft answer"},
                    {"type":"tool_call","name":"internal_tool","id":"hidden_tool","arguments":{"text":"private arguments"}},
                    {"type":"tool_call","name":"send_to_user","id":"failed_send","arguments":{"text":"unsent words"}},
                    {"type":"tool_call","name":"send_to_user","id":"reply","arguments":{"text":"It is in the Documents folder."}},
                    {"type":"tool_call","name":"send_to_user","id":"question","arguments":{
                      "type":"question","text":"Which project?","options":[{"label":"Work"}]}},
                    {"type":"tool_call","name":"send_to_user","id":"card","arguments":{"type":"card","text":"Please review this"}},
                    {"type":"tool_call","name":"send_to_user","id":"unready","arguments":{"type":"card","text":"undelivered card"}}]}},
                  {"type":"tool_result","call_id":"reply","result":{}},
                  {"type":"tool_result","call_id":"failed_send","result":{"is_error":true}},
                  {"type":"tool_result","call_id":"card","result":{"details":{"card":{"ignored":"private card payload"}}}}
                ]},
                "active_task":{"tools":[{"call_id":"question"},{"call_id":"unready"}],
                  "approvals":[{"summary":"private approval details"}]},
                "queued":[{"id":"hw_next","message":{"content":[{"type":"text","text":"One more thing"}]}}]},
                "waiting":[{"id":"hw_owner","text":"Where is the project?"},{"id":"hw_next","text":"One more thing"},
                  {"id":"hw_outbox","text":"Offline message"},{"id":"hw_failed","text":"Try again","sendFailed":true}]}
                """);
        List<HerPage.Line> rows = HerPage.transcriptRows(state);
        require(rows.equals(List.of(
                new HerPage.Line("hw_owner", "owner", "Where is the project?", "", List.of(), List.of(), null,
                        new HerReplyDraft.Message("hw_owner", "Where is the project?", true), List.of()),
                new HerPage.Line("reply", "her", "It is in the Documents folder."),
                new HerPage.Line("question", "her", "Which project?\n• Work", "question"),
                new HerPage.Line("card", "her", "Please review this", "card"),
                new HerPage.Line("approval", "", "", "approval"),
                new HerPage.Line("hw_next", "owner", "One more thing", "queued"),
                new HerPage.Line("hw_outbox", "owner", "Offline message", "waiting"),
                new HerPage.Line("hw_failed", "owner", "Try again", "failed"))), "unexpected rendered transcript: " + rows);
        verifyConfirmedQuestion();
        verifyWaitingDiscard();
    }

    private static void verifyWaitingDiscard() throws Exception {
        JSONObject durable = new JSONObject("""
                {"id":"hw_outbox","machineId":"machine","botId":"her","text":"Offline message","error":"offline"}
                """);
        require(HerService.waitingBelongs(durable, "machine", "her", "", "hw_outbox"),
                "a durable main outbox row may be discarded without a live connection");
        require(!HerService.waitingBelongs(durable, "other", "her", "", "hw_outbox")
                && !HerService.waitingBelongs(durable, "machine", "other", "", "hw_outbox")
                && !HerService.waitingBelongs(durable, "machine", "her", "named", "hw_outbox")
                && !HerService.waitingBelongs(durable, "machine", "her", "", "not_selected"),
                "a different machine, bot, conversation or id cannot supply the row");
        for (String status : List.of("sending", "sendFailed", "delivered")) {
            require(!HerService.waitingBelongs(new JSONObject(durable.toString()).put(status, true),
                    "machine", "her", "", "hw_outbox"), "exclude " + status + " rows");
        }
        HerService.WaitingDiscard main = new HerService.WaitingDiscard("owner", "device", "machine", "her", "", "hw_outbox", 1, 2);
        JSONObject request = HerService.waitingDiscardRequest(main);
        require(request.length() == 6 && "owner".equals(request.opt("owner")) && "device".equals(request.opt("device"))
                        && "machine".equals(request.opt("machine")) && "her".equals(request.opt("bot"))
                        && "".equals(request.opt("conversation")) && "hw_outbox".equals(request.opt("id")),
                "the mutation carries only the exact selected scope and explicit main marker");
        require(HerService.waitingBelongs(durable.put("conversation", "named"), "machine", "her", "named", "hw_outbox")
                && !HerService.waitingBelongs(durable, "machine", "her", "", "hw_outbox"),
                "a named outbox row cannot be removed from the main view");
        require(HerService.waitingDiscarded("hw_outbox", new JSONObject("""
                {"id":"hw_outbox","discarded":true}
                """)) && !HerService.waitingDiscarded("hw_outbox", new JSONObject("""
                {"id":"another","discarded":true}
                """)) && !HerService.waitingDiscarded("hw_outbox", new JSONObject("""
                {"id":"hw_outbox","discarded":"true"}
                """)), "the receipt must acknowledge the same id with a real boolean");
    }

    private static void verifyConfirmedQuestion() throws Exception {
        JSONObject state = new JSONObject("""
                {"online":true,"snapshot":{"session":{"session_id":"her-conversation"},"transcript":{"items":[
                  {"type":"message","message_id":"question","message":{"role":"assistant","content":[
                    {"type":"tool_call","name":"send_to_user","id":"ask","arguments":{
                      "type":"question","text":"Which draft?","options":[{"label":"  中文版  "},{"label":"English"},
                      {"label":"English"},{"label":false},{"label":"/context"}]}},
                    {"type":"tool_call","name":"send_to_user","id":"secure","arguments":{
                      "type":"card","text":"Approval on another device","options":[{"label":"Approve"}]}}]}},
                  {"type":"tool_result","call_id":"ask","result":{}},
                  {"type":"tool_result","call_id":"secure","result":{"details":{"card":{
                      "id":"c_1","kind":"connect","expires_at":"2999-01-01T00:00:00Z",
                      "ops":[{"method":"private-op"}],"body":{"private":"never render"}}}}}
                ]}}}
                """);
        List<HerPage.Line> rows = HerPage.transcriptRows(state);
        HerPage.Line question = HerPage.openQuestion(state, rows);
        require(question != null && "ask".equals(question.id())
                && question.choices().equals(List.of("中文版", "English")), "only distinct plain labels are actionable");
        require(rows.get(1).choices().isEmpty() && rows.get(1).note().equals("card"), "secure card is always read-only");
        JSONObject request = HerService.questionCall("host", "live", "her-conversation", "hw_once",
                question.choices().get(0), "zh-CN");
        JSONObject call = request.getJSONObject("call");
        JSONObject wrapped = call.getJSONObject("request");
        JSONObject params = new JSONObject(new String(Base64.getDecoder().decode(wrapped.getString("params")),
                StandardCharsets.UTF_8));
        JSONObject prompt = params.getJSONObject("op");
        require("host".equals(request.getString("machineId")) && "live".equals(call.getString("connectionId"))
                && "session/op".equals(wrapped.getString("method"))
                && "her-conversation".equals(params.getString("session_id"))
                && "prompt".equals(prompt.getString("type")) && "hw_once".equals(prompt.getString("id"))
                && prompt.getJSONArray("input").length() == 1
                && "中文版".equals(prompt.getJSONArray("input").getJSONObject(0).getString("text")),
                "confirmed text reply uses one connection-bound prompt");

        state.put("online", false);
        require(HerPage.openQuestion(state, rows) == null, "offline questions cannot be answered");
        state.put("online", true);
        HerService.reduce(state.getJSONObject("snapshot"),
                new JSONObject("""
                        {"seq":1,"type":"card_changed","card_id":"c_1","state":"done","note":"private detail"}
                        """));
        rows = HerPage.transcriptRows(state);
        require(rows.get(1).note().equals("card-done"), "terminal state follows the server");
        HerService.reduce(state.getJSONObject("snapshot"), new JSONObject("""
                {"seq":2,"type":"message_completed","message_id":"hw_once","message":{
                  "role":"user","content":[{"type":"text","text":"中文版"}]}}
                """));
        require(HerPage.openQuestion(state, HerPage.transcriptRows(state)) == null,
                "an owner reply closes the question even after reconnect");
    }

    public static void main(String[] args) throws Exception {
        check();
    }

    private static void require(boolean result, String description) {
        if (!result) throw new AssertionError("Her transcript: " + description);
    }
}
