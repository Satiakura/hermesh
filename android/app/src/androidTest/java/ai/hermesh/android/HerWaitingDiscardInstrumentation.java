package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

import static ai.hermesh.android.HermeshUi.*;

final class HerWaitingDiscardInstrumentation {
    private static final String ID = "hw_pending", MESSAGE = "Fixture message still on this phone";
    private static final String QUEUED = "Fixture queued on the machine", SENDING = "Fixture sending";
    private static final String FAILED = "Fixture send error", SENT = "Fixture already delivered";

    static void verify(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        String discard = ui.t("Discard", "丢弃"), title = ui.t("Discard this message?", "丢弃这条消息？");
        JSONObject before = state(true), after = state(false);
        String nativeSession = "main-without-loaded-history", attachmentId = "hw_offline_attachment";
        JSONObject attachment = new JSONObject().put("id", attachmentId).put("machineId", "machine").put("botId", "her")
                .put("conversation", nativeSession).put("attachmentCount", 1);
        JSONObject retained = new JSONObject().put("waiting", new JSONArray().put(attachment));
        HerReplyDraft.Target target = new HerReplyDraft.Target("owner", "second-device", "machine", "", "her", "", nativeSession);
        HerService.AttachmentScope binding = new HerService.AttachmentScope(target, false);
        ArrayList<JSONObject> requests = new ArrayList<>();
        HerWaitingDiscard[] action = new HerWaitingDiscard[1];
        AlertDialog[] container = new AlertDialog[1];
        LinearLayout[] rows = new LinearLayout[1];
        try {
            test.runOnMainSync(() -> {
                rows[0] = ui.column();
                action[0] = new HerWaitingDiscard(activity, ui, offer -> requests.add(HerService.waitingDiscardRequest(offer)));
                render(rows[0], ui, action[0], before, "first-device", 1);
                container[0] = new AlertDialog.Builder(activity).setTitle("Her outbox fixture")
                        .setView(rows[0]).setPositiveButton(android.R.string.ok, null).show();
                require(find(rows[0], MESSAGE) != null && find(rows[0], QUEUED) != null && find(rows[0], SENT) != null
                        && find(rows[0], FAILED) != null && find(rows[0], SENDING) != null,
                        "Waiting, queued, sending, failed and acknowledged rows are visible.");
                require(count(rows[0], discard) == 1, "Only the durable pending row offers Discard.");
                click(find(rows[0], discard));
                require(find(title) != null && requests.isEmpty(), "Discard opens a confirmation before any request.");
                click(find(activity.getString(android.R.string.cancel)));
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(requests.isEmpty() && find(rows[0], MESSAGE) != null && count(rows[0], discard) == 1,
                        "Cancel leaves the waiting row in place.");
                click(find(rows[0], discard));
                require(find(title) != null, "Show confirmation before changing workspaces.");
                View obsolete = find(discard);
                require(obsolete != null && obsolete != find(rows[0], discard), "Capture the old confirmation button.");
                render(rows[0], ui, action[0], before, "second-device", 2);
                obsolete.performClick();
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(requests.isEmpty() && find(title) == null, "The obsolete confirmation cannot affect the new workspace.");
                click(find(rows[0], discard));
                require(find(title) != null && requests.isEmpty(), "The current row requires a new explicit confirmation.");
                View confirm = find(discard);
                click(confirm);
                confirm.performClick();
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                JSONObject request = requests.size() == 1 ? requests.get(0) : new JSONObject();
                require(request.length() == 6 && "owner".equals(request.opt("owner"))
                                && "second-device".equals(request.opt("device")) && "machine".equals(request.opt("machine"))
                                && "her".equals(request.opt("bot")) && "".equals(request.opt("conversation"))
                                && ID.equals(request.opt("id")),
                        "Exactly one positive click submits only the selected durable message and current local scope.");
                require(find(rows[0], MESSAGE) != null, "The action does not optimistically hide the row.");
                render(rows[0], ui, action[0], after, "second-device", 2);
                require(find(rows[0], MESSAGE) == null && find(rows[0], SENT) != null && find(rows[0], QUEUED) != null
                                && count(rows[0], discard) == 0,
                        "Once the local outbox no longer reports the message, other delivered and queued rows remain.");
                String main = HerService.mainWaitingSession("", binding);
                String route = HerService.waitingConversation(attachment, "", main);
                require(nativeSession.equals(route) && HerPage.transcriptRows(retained).stream()
                                .anyMatch(r -> attachmentId.equals(r.id()) && r.attachments() == 1)
                                && !HerService.waitingBelongs(attachment, "machine", "her", "", attachmentId),
                        "An attachment-only waiting row without cached history requires its verified native conversation.");
                var offer = new HerService.WaitingDiscard("owner", "second-device", "machine", "her", route, attachmentId, 2, 1);
                action[0].update(Map.of(attachmentId, offer));
                rows[0].removeAllViews();
                ui.add(rows[0], action[0].button(offer), MATCH, WRAP);
                click(find(rows[0], discard));
                require(find(title) != null && requests.size() == 1, "An offline attachment still requires individual confirmation.");
                click(find(discard));
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                JSONObject request = requests.size() == 2 ? requests.get(1) : new JSONObject();
                require(nativeSession.equals(request.opt("conversation")) && attachmentId.equals(request.opt("id")),
                        "Discard sends the verified offline attachment's exact native ID, not the logical main alias.");
            });
        } finally {
            test.runOnMainSync(() -> {
                if (action[0] != null) action[0].update(Map.of());
                if (container[0] != null) container[0].dismiss();
            });
        }
    }

    private static void render(LinearLayout parent, HermeshUi ui, HerWaitingDiscard discard, JSONObject state,
                               String device, int selection) {
        List<HerPage.Line> rows = HerPage.transcriptRows(state);
        Map<String, HerService.WaitingDiscard> offers = HerPage.discardOffers(rows, "owner", device, "machine", "",
                id -> new HerService.WaitingDiscard("owner", device, "machine", "her", "", id, selection, 1));
        discard.update(offers);
        parent.removeAllViews();
        for (HerPage.Line row : rows) {
            ui.add(parent, ui.text(row.text(), 13, INK, false), MATCH, WRAP);
            if (offers.containsKey(row.id())) ui.add(parent, discard.button(offers.get(row.id())), MATCH, WRAP);
        }
    }

    private static JSONObject state(boolean pending) throws Exception {
        JSONObject state = new JSONObject("""
                {
                  "snapshot":{"queued":[{"id":"hw_queued","message":{"content":[{"type":"text","text":"Fixture queued on the machine"}]}}]},
                  "waiting":[
                    {"id":"hw_sending","text":"Fixture sending","sending":true},
                    {"id":"hw_failed","text":"Fixture send error","sendFailed":true},
                    {"id":"hw_sent","text":"Fixture already delivered","delivered":true}
                  ]
                }
                """);
        if (pending) state.getJSONArray("waiting").put(new JSONObject().put("id", ID).put("text", MESSAGE));
        return state;
    }

    private static TextView find(String label) {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int i = windows.size() - 1; i >= 0; i--) {
            TextView text = find(windows.get(i), label);
            if (text != null) return text;
        }
        return null;
    }

    private static TextView find(View view, String label) {
        if (view instanceof TextView text && label.contentEquals(text.getText())) return text;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            TextView child = find(group.getChildAt(i), label);
            if (child != null) return child;
        }
        return null;
    }

    private static int count(View view, String label) {
        if (view instanceof TextView text && label.contentEquals(text.getText())) return 1;
        int count = 0;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) count += count(group.getChildAt(i), label);
        return count;
    }

    private static void click(View view) { require(view != null && view.performClick(), "Expected clickable action."); }
    private static void require(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
