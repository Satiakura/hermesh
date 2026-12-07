package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.EditText;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

final class HerDeliverySeenInstrumentation {
    private static final String MACHINE = "delivery-seen-machine", BOT = "delivery-seen-bot";

    static void verify(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        HerService service = new HerService(state -> {});
        JSONObject bot = HerService.fields("id", BOT, "name", "Fixture Her", "new_deliveries", 2,
                "deliveries_latest", 900L);
        JSONObject regular = page(20, file("Report.txt", 34), file("Earlier.txt", 14),
                file("Malformed.txt", "800"));
        JSONObject filtered = page(20, file("Matching.txt", 52), file("Hidden malformed.txt", 55.5));
        JSONObject newer = page(20, file("New on Her.txt", 61));
        List<Long> writes = new ArrayList<>();
        boolean[] current = {true}, useNewer = {false};
        HerWorkspacePanel[] panel = new HerWorkspacePanel[1];
        String newLabel = ui.t("New", "新文件");
        String done = ui.t("Done", "完成"), back = ui.t("Back", "返回");
        try {
            test.runOnMainSync(() -> {
                panel[0] = new HerWorkspacePanel(activity, ui, service, machine(true), bot, new JSONObject(),
                        (m, b, cue) -> {}, new HerDeliveryPreview(activity, ui, service, () -> "fixture-owner"));
                panel[0].setDeliveryAccess((filter, before, saved, result) ->
                                result.complete(filter.active() ? filtered : useNewer[0] ? newer : regular, null),
                        new HerDeliverySeen.Connection() {
                            @Override public boolean current() { return current[0]; }
                            @Override public void mark(long ceiling, HerService.SettingsResult result) {
                                writes.add(ceiling);
                                result.complete(HerService.fields("bot", BOT, "seen", ceiling), null);
                            }
                        });
                panel[0].show();
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(count(ui.t("2 new", "2 个新文件")) == 1, "The workspace shows the assistant's unread file count");
                click(ui.t("Files Her sent", "Her 发送的文件"));
                require(count(newLabel) == 1 && count("Earlier.txt") == 1 && count("Report.txt") == 1
                        && writes.isEmpty(), "Only valid newest versions above the stored mark are new");
                click("Report.txt");
                require(writes.isEmpty(), "Opening file detail stays inside the same sent files visit");
                click(back);
                require(writes.isEmpty(), "Returning from a file does not mark the sent file list");
                click(back);
                require(writes.equals(List.of(34L)), "Leaving marks the shown newest version, not bot metadata or malformed versions");
                click(ui.t("Files Her sent", "Her 发送的文件"));
                panel[0].update(machine(false), bot, new JSONObject());
                require(count(newLabel) == 0, "Disconnecting cannot reopen confirmed files as new with an older saved watermark");
                click(back);
                require(writes.equals(List.of(34L)), "Offline departure never writes");
                panel[0].update(machine(true), bot, new JSONObject());
                click(ui.t("Files Her sent", "Her 发送的文件"));
                click(ui.t("Search files", "搜索文件"));
                EditText search = findEditor();
                require(search != null, "The real search field is available");
                search.setText("Matching");
                click(ui.t("Search", "搜索"));
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(count("Matching.txt") == 1 && count("Report.txt") == 0 && count(newLabel) == 1,
                        "A filtered list marks only rows that it presented");
                click(back);
                require(writes.equals(List.of(34L, 52L)), "Leaving a filtered list marks only through its actual top version");
                useNewer[0] = true;
                click(ui.t("Files Her sent", "Her 发送的文件"));
                require(count(newLabel) == 1, "An actually new delivery is visible before the scope changes");
                current[0] = false;
                click(done);
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(writes.equals(List.of(34L, 52L)), "A stale delivery scope cannot send a mark");
                panel[0].showSentFiles();
                current[0] = true;
                panel[0].dismiss();
                require(writes.equals(List.of(34L, 52L)), "Programmatic dismissal does not mark another workspace");
            });
        } finally {
            test.runOnMainSync(() -> {
                if (panel[0] != null) panel[0].dismiss();
                service.close();
            });
        }
    }

    private static JSONObject machine(boolean online) {
        return HerService.fields("machineId", MACHINE, "machineName", "Fixture machine", "online", online,
                "her", HerService.fields("methods", new JSONArray().put("deliveries/list").put("deliveries/seen")));
    }

    private static JSONObject page(long seen, JSONObject... rows) {
        JSONArray files = new JSONArray();
        for (JSONObject row : rows) files.put(row);
        return HerService.fields("seen", seen, "files", files);
    }

    private static JSONObject file(String name, Object seq) {
        return HerService.fields("name", name, "path", "/fixture/" + name, "kind", "doc",
                "versions", new JSONArray().put(HerService.fields("seq", seq, "session_id", "session",
                        "call_id", "call", "size", 100)));
    }

    private static int count(String label) {
        return (int) views().stream().filter(view -> view instanceof TextView text && view.isShown()
                && label.contentEquals(text.getText())).count();
    }

    private static void click(String label) {
        View match = views().stream().filter(view -> view instanceof TextView text && view.isShown()
                && view.isClickable() && label.contentEquals(text.getText())).findFirst().orElse(null);
        require(match != null && match.performClick(), "Missing clickable action: " + label);
    }

    private static EditText findEditor() {
        return views().stream().filter(view -> view instanceof EditText && view.isShown())
                .map(view -> (EditText) view).findFirst().orElse(null);
    }

    private static List<View> views() {
        List<View> roots = WindowInspector.getGlobalWindowViews();
        ArrayList<View> result = new ArrayList<>();
        for (int i = roots.size() - 1; i >= 0; i--) collect(roots.get(i), result);
        return result;
    }

    private static void collect(View view, List<View> result) {
        result.add(view);
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) collect(group.getChildAt(i), result);
    }

    private static void require(boolean pass, String message) {
        if (!pass) throw new AssertionError(message);
    }
}
