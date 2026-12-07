package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.ListView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

import static ai.hermesh.android.SessionModelInstrumentation.onMain;

final class HerDeliveryVersionsInstrumentation {
    private static final String MACHINE = "fixture-machine", BOT = "fixture-bot", SESSION = "main-conversation";
    private static final String FILE = "Quarterly report.txt";
    private static final String LATEST = "Final figures", INTERMEDIATE = "From a previous conversation", FIRST = "First report";

    private HerDeliveryVersionsInstrumentation() {}

    static void verify(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        HerService service = new HerService(state -> {});
        HerDeliveryPreview preview = new HerDeliveryPreview(activity, ui, service, () -> "fixture-owner");
        HerWorkspacePanel[] panel = {null};
        JSONObject latest = version(54, "final-call", SESSION, 'c', LATEST);
        JSONObject intermediate = version(40, "earlier-call", "earlier-conversation", 'b', INTERMEDIATE);
        JSONObject first = version(12, "first-call", SESSION, 'a', FIRST);
        JSONObject file = HerService.fields("name", FILE, "path", "/fixture/" + FILE,
                "versions", new JSONArray().put(latest).put(intermediate).put(first));
        JSONObject rows = HerService.fields("seen", 54, "files", new JSONArray().put(file));
        List<HerDeliveryPreview.Ref> revealed = new ArrayList<>();
        int[] reads = {0};
        View[] oldReveal = {null};
        String workspace = ui.t("Workspace details", "工作区详情");
        String choose = ui.t("Select version", "选择版本");
        String top = ui.t("Version 3 · Latest", "版本 3 · 最新");
        String second = ui.t("Version 2", "版本 2");
        String oldest = ui.t("Version 1", "版本 1");
        String open = ui.t("Open sent version", "打开已发送版本");
        String share = ui.t("Share this version", "分享此版本");
        String reveal = ui.t("Show in conversation", "在对话中查看");
        try {
            onMain(test, () -> {
                JSONObject machine = HerService.fields("machineId", MACHINE, "online", true,
                        "her", HerService.fields("methods", new JSONArray().put("deliveries/list")));
                JSONObject bot = HerService.fields("id", BOT, "name", "Fixture Her");
                panel[0] = new HerWorkspacePanel(activity, ui, service, machine, bot,
                        HerService.fields("session", HerService.fields("session_id", SESSION)),
                        (m, b, cue) -> {}, preview);
                panel[0].setDeliveryAccess((filter, before, saved, result) -> {
                    require(!saved && before == 0, "The file list should read only one online page.");
                    reads[0]++;
                    result.complete(rows, null);
                }, new HerDeliverySeen.Connection() {
                    @Override public boolean current() { return false; }
                    @Override public void mark(long ceiling, HerService.SettingsResult result) {
                        throw new AssertionError("Version selection must not mark deliveries.");
                    }
                });
                panel[0].setDeliveryRevealTarget((host, botId, selected) -> {
                    require(MACHINE.equals(host) && BOT.equals(botId), "Reveal changed Her environment.");
                    revealed.add(selected);
                    return true;
                });
                panel[0].showSentFiles();
            });
            inDialog(test, workspace, null, root -> {
                click(root, FILE);
                require(count(root, top) == 1 && count(root, LATEST) == 1
                        && count(root, FIRST) == 0 && count(root, INTERMEDIATE) == 0
                        && count(root, open) == 1 && count(root, share) == 1 && count(root, reveal) == 1,
                        "The newest version and its single set of actions should open by default.");
                oldReveal[0] = action(root, reveal);
                click(root, top);
            });
            inDialog(test, choose, second, item -> select(item, second));
            inDialog(test, workspace, null, root -> {
                require(count(root, INTERMEDIATE) == 1 && count(root, LATEST) == 0
                        && count(root, open) == 1 && count(root, share) == 1
                        && count(root, reveal) == 0, "An older version should show only its metadata and compatible actions.");
                oldReveal[0].performClick();
                require(revealed.isEmpty(), "A stale button revealed the previously selected version.");
                click(root, second);
            });
            inDialog(test, choose, oldest, item -> select(item, oldest));
            inDialog(test, workspace, null, root -> {
                require(count(root, FIRST) == 1 && count(root, INTERMEDIATE) == 0 && count(root, reveal) == 1,
                        "The oldest version's own caption and same-conversation action should be available.");
                click(root, reveal);
                HerDeliveryPreview.Ref expected = HerDeliveryPreview.fromVersion(BOT, file, first);
                require(expected != null && revealed.equals(List.of(expected)),
                        "Reveal did not receive the selected version's exact call, session, snapshot and hash.");
                click(root, ui.t("Back", "返回"));
                click(root, FILE);
                require(count(root, top) == 1 && count(root, LATEST) == 1 && count(root, FIRST) == 0 && reads[0] == 1,
                        "Reopening the same file should select latest without reloading the list.");
            });
        } finally {
            onMain(test, () -> {
                if (panel[0] != null) panel[0].dismiss();
                preview.close();
                service.close();
            });
        }
    }

    private static JSONObject version(int seq, String call, String session, char letter, String caption) {
        char[] hex = new char[64];
        Arrays.fill(hex, letter);
        String hash = new String(hex);
        return HerService.fields("seq", seq, "call_id", call, "session_id", session, "sha256", hash,
                "snapshot", "/fixture/bots/" + BOT + "/sent/" + hash + "/" + FILE,
                "size", 20, "mime_type", "text/plain", "text", caption);
    }

    private static void inDialog(Instrumentation test, String title, String option, Consumer<View> operation) {
        long deadline = SystemClock.uptimeMillis() + 4000;
        boolean[] ready = {false};
        do {
            onMain(test, () -> {
                for (View root : WindowInspector.getGlobalWindowViews()) {
                    if (!root.isAttachedToWindow() || !root.hasWindowFocus() || count(root, title) == 0) continue;
                    View target = option == null ? root : all(root, option).stream()
                            .filter(view -> view.isLaidOut() && view.getHeight() > 0 && mountedList(view) != null)
                            .findFirst().orElse(null);
                    if (target != null) {
                        operation.accept(target);
                        ready[0] = true;
                        return;
                    }
                }
            });
            if (ready[0]) return;
            SystemClock.sleep(24);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Could not mount " + title + (option == null ? "" : ": " + option));
    }

    private static ListView mountedList(View item) {
        for (View parent = item; parent != null; parent = parent.getParent() instanceof View v ? v : null) {
            if (parent instanceof ListView list && list.getPositionForView(item) >= 0) return list;
        }
        return null;
    }

    private static void select(View item, String label) {
        ListView list = mountedList(item);
        int position = list == null ? -1 : list.getPositionForView(item);
        require(position >= 0 && list.performItemClick(item, position, list.getItemIdAtPosition(position)),
                "Could not choose " + label);
    }

    private static void click(View root, String label) {
        View action = action(root, label);
        require(action != null && action.performClick(), "Missing action: " + label);
    }

    private static View action(View root, String label) {
        return all(root, label).stream().filter(View::isClickable).findFirst().orElse(null);
    }

    private static int count(View root, String label) { return all(root, label).size(); }

    private static List<View> all(View root, String label) {
        List<View> items = new ArrayList<>();
        collect(root, label, items);
        return items;
    }

    private static void collect(View view, String label, List<View> items) {
        if (!view.isShown()) return;
        if (view instanceof TextView words && label.contentEquals(words.getText())) items.add(view);
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) collect(group.getChildAt(i), label, items);
    }

    private static void require(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }
}
