package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

final class HerDeliverySearchTests {
    static void run(Instrumentation instrumentation, Activity activity) throws Exception {
        AtomicReference<String> submitted = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            AlertDialog chooser = null;
            try {
                HermeshUi ui = new HermeshUi(activity);
                chooser = HerWorkspacePanel.deliverySearchDialog(activity, ui, "", submitted::set);
                chooser.show();
                EditText input = input(chooser.getWindow().getDecorView());
                require(input != null && submitted.get() == null, "Opening search should not request a page");
                input.setText("  Morning notes ");
                chooser.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            } catch (Throwable error) {
                failure.set(error);
                if (chooser != null) chooser.dismiss();
            }
        });
        instrumentation.waitForIdleSync();
        if (failure.get() != null) throw new AssertionError("Sent file search dialog", failure.get());
        require("  Morning notes ".equals(submitted.get()), "Search did not send the typed text after confirmation");

        var routine = new HerDeliveryFilter.Source(HerDeliveryFilter.SourceKind.ROUTINE, "routine-1");
        var docs = new HerDeliveryFilter(submitted.get(), HerDeliveryFilter.Type.DOCUMENTS, routine);
        JSONObject pageOne = request(docs, 0), pageTwo = request(docs, 35);
        require(!pageOne.has("before") && pageTwo.getLong("before") == 35 && !pageTwo.getBoolean("media")
                        && "Morning notes".equals(pageTwo.getString("query"))
                        && "routine-1".equals(pageTwo.getJSONObject("source").getString("id")),
                "Adding an earlier cursor must preserve the selected search, type and source");
        require(docs.next(35, new JSONObject("{\"next\":36}")) == 0
                        && docs.next(35, new JSONObject("{\"next\":20}")) == 20,
                "A reconnecting or older host must not repeat its cursor");
        JSONObject unfiltered = request(HerDeliveryFilter.ALL, 0);
        require(unfiltered.length() == 2 && !unfiltered.has("query") && !unfiltered.has("source") && !unfiltered.has("media"),
                "Clearing filters must request the default first page");
        JSONArray cached = new JSONArray("""
                [{"path":"/run","name":"brief.md","kind":"doc","versions":[
                   {"text":"Morning notes","source":{"kind":"routine","id":"routine-1","name":"Daily"}},
                   {"text":"Earlier","source":{"kind":"routine","id":"routine-2","name":"Old"}}]},
                 {"path":"/image","name":"Morning notes.png","kind":"image","versions":[
                   {"source":{"kind":"routine","id":"routine-1","name":"Daily"}}]},
                 {"path":"/changed","name":"archive.md","kind":"doc","versions":[
                   {"source":{"kind":"session","id":"s1","name":"Morning notes"}},
                   {"text":"Morning notes","source":{"kind":"routine","id":"routine-1","name":"Daily"}}]}]
                """);
        JSONArray result = docs.rows(cached, true);
        require(result.length() == 1 && "/run".equals(result.getJSONObject(0).getString("path")),
                "Offline search applies the type and latest source to the saved page without opening files");
        require(docs.rows(cached, false).length() == 2, "Legacy live host media filtering still excludes media locally");
        List<HerDeliveryFilter.Facet> facets = HerDeliveryFilter.facets(new JSONObject("""
                {"sources":[{"filter":{"kind":"routine","id":"routine-1"},"name":"Daily","files":3,"media":1,"gone":true},
                 {"filter":{"kind":"session","name":"Review"},"files":2,"media":0},
                 {"filter":{"kind":"unknown","name":"Do not display"},"files":5,"media":0}]}
                """));
        require(facets.size() == 2 && facets.get(0).deleted() && facets.get(0).count(HerDeliveryFilter.Type.DOCUMENTS) == 2,
                "Only implemented source types and accurate media counts are selectable");
        require("Review".equals(request(new HerDeliveryFilter("", HerDeliveryFilter.Type.ALL, facets.get(1).source()), 0)
                        .getJSONObject("source").getString("name")),
                "Coding sessions use their server-defined source name, not a session id");
    }

    private static JSONObject request(HerDeliveryFilter filter, long before) throws Exception {
        JSONObject body = HerService.deliveryListCall("fixture-machine", "fixture-bot", filter, before, "zh-CN");
        JSONObject call = body.getJSONObject("call"), request = call.getJSONObject("request");
        JSONObject payload = new JSONObject(new String(Base64.getDecoder().decode(request.getString("params")),
                StandardCharsets.UTF_8));
        require("fixture-machine".equals(body.getString("machineId")) && "fixture-bot".equals(payload.getString("bot_id"))
                        && "deliveries/list".equals(request.getString("method")) && !call.has("connectionId")
                        && !payload.has("path"), "Search is scoped metadata, not a file read");
        return payload;
    }

    private static EditText input(View root) {
        if (root instanceof EditText field) return field;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                EditText field = input(group.getChildAt(i));
                if (field != null) return field;
            }
        }
        return null;
    }

    private static void require(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }
}
