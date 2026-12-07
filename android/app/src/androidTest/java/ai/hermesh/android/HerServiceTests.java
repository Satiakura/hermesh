package ai.hermesh.android;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;

/** A Her snapshot plus replay/history frames in the same shapes used by a real Her server. */
final class HerServiceTests {
    private HerServiceTests() {}

    static void check() throws Exception {
        JSONObject snapshot = new JSONObject("""
                {"session":{"session_id":"her-main"},"last_seq":14,
                 "transcript":{"before":"i1","items":[
                   {"type":"message","message_id":"earlier-draft","message":{"role":"user","content":[{"type":"text","text":"Hello"}]}}]}}
                """);
        JSONObject reply = new JSONObject("""
                {"seq":19,"type":"message_completed","message_id":"reply-1",
                 "message":{"role":"assistant","content":[{"type":"tool_call","id":"send-1",
                   "name":"send_to_user","arguments":{"type":"text","text":"Hi!"}}]}}
                """);
        HerService.reduce(snapshot, new JSONObject("""
                {"seq":15,"type":"task_started","task_id":"t1"}
                """));
        HerService.reduce(snapshot, new JSONObject("""
                {"seq":18,"type":"queue_changed","queued":[{"id":"hw_exact_id",
                    "message":{"role":"user","content":[{"type":"text","text":"Next"}]}}]}
                """));
        HerService.reduce(snapshot, reply);
        HerService.reduce(snapshot, reply);
        require(snapshot.getJSONArray("queued").getJSONObject(0).getString("id").equals("hw_exact_id"),
                "server retains the owner's message ID in its queue");
        require(items(snapshot).length() == 3
                        && "reply-1".equals(items(snapshot).getJSONObject(2).getString("message_id")),
                "replayed event does not duplicate the reply");
        HerService.prepend(snapshot, new JSONObject("""
                {"items":[{"type":"message","message_id":"first-message",
                 "message":{"role":"user","content":[{"type":"text","text":"Older"}]}}]}
                """));
        require(items(snapshot).length() == 4
                        && "first-message".equals(items(snapshot).getJSONObject(0).getString("message_id"))
                        && !snapshot.getJSONObject("transcript").has("before"),
                "history is prepended and final cursor removed");
        HerService.reduce(snapshot, new JSONObject("""
                {"seq":20,"type":"task_failed","error":{"message":"Example failure"}}
                """));
        require(!snapshot.has("active_task") && !snapshot.has("queued")
                        && "failed".equals(items(snapshot).getJSONObject(4).getString("outcome")),
                "a failed turn settles the conversation");
        checkAttachments();
    }

    private static void checkAttachments() throws Exception {
        HerReplyDraft.Target target = new HerReplyDraft.Target("owner", "device", "machine", "", "her", "", "real-main");
        require("d654833463d267b758d7ee49397a06cb8d35f9458023e0cd9239b6fa75ee339b"
                        .equals(HerService.attachmentScope(target)),
                "the draft folder uses the exact paired identity, bot and actual conversation");
        HerService.Attachment file = new HerService.Attachment("f".repeat(32), "notes.txt", "file", 6, "d".repeat(64));
        JSONObject request = HerService.attachedRequest(target, "live", "en", List.of(), "", "hw_bound", List.of(file));
        JSONObject spec = request.getJSONArray("attachments").getJSONObject(0);
        require("real-main".equals(request.opt("session")) && "live".equals(request.opt("connection"))
                        && file.stageId().equals(spec.opt("stageId")) && file.size() == spec.getLong("size")
                        && !request.has("localPaths") && !spec.has("path") && !spec.has("data") && !request.has("quotes"),
                "an attachment-only send carries a bounded stage selector and no bytes or raw path");
        JSONObject waiting = new JSONObject("""
                {"id":"hw_bound","machine":"machine","bot":"her","session":"real-main","attachmentCount":1,
                 "waiting":{"id":"hw_bound","machineId":"machine","botId":"her","conversation":"real-main"}}
                """);
        require(HerService.attachedReceipt(target, List.of(), "", "hw_bound", 1, waiting), "exact queued receipt");
        JSONObject row = waiting.getJSONObject("waiting");
        row.put("attachmentCount", 1);
        require("real-main".equals(HerService.waitingConversation(row, "", "real-main"))
                        && "".equals(HerService.waitingConversation(row, "", "new-main")),
                "the waiting file does not follow a replacement main conversation");
        row.put("conversation", "new-main");
        require(!HerService.attachedReceipt(target, List.of(), "", "hw_bound", 1, waiting), "wrong queued route");
        waiting.remove("waiting");
        waiting.put("delivered", true);
        require(HerService.attachedReceipt(target, List.of(), "", "hw_bound", 1, waiting), "exact delivered receipt");
        waiting.put("attachmentCount", 0);
        require(!HerService.attachedReceipt(target, List.of(), "", "hw_bound", 1, waiting), "missing attachment receipt");
    }

    private static JSONArray items(JSONObject snapshot) throws Exception {
        return snapshot.getJSONObject("transcript").getJSONArray("items");
    }

    private static void require(boolean ok, String description) {
        if (!ok) throw new AssertionError("Her conversation: " + description);
    }
}
