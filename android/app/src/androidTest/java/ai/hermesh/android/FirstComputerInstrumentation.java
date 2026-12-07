package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;

import static ai.hermesh.android.HermeshUi.*;

/** The real Sessions setup controls using an isolated inventory; never pairs a computer. */
final class FirstComputerInstrumentation {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa", DEVICE = "b".repeat(52);
    private record Check(PairingApprovalScan.Scope scope, EnvironmentSettings.Result result) {
        void finish(boolean hasComputer) {
            result.complete(HerService.fields("owner", scope.owner(), "device", scope.device(), "hasMachine", hasComputer), null);
        }
    }

    static void verify(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        String check = ui.t("Checking for computers", "正在查看已连接的电脑");
        String add = ui.t("Add a machine", "添加机器");
        String noMatches = ui.t("No sessions to show", "没有可显示的会话");
        List<Check> checks = new ArrayList<>();
        List<PairingApprovalScan.Scope> reconnects = new ArrayList<>();
        class Screen {
            final LinearLayout host = ui.column();
            LinearLayout rows = ui.column();
            AlertDialog window, guide;
            JSONObject world = new JSONObject();
            final FirstComputer panel = new FirstComputer(ui, (scope, result) -> checks.add(new Check(scope, result)),
                    scope -> guide = MachinePairingGuide.show(activity, world.optJSONObject("status"), () -> {}, () -> {}),
                    reconnects::add);
            void paint() {
                rows.removeAllViews();
                if (!panel.render(rows, world, true, this::paint)) ui.add(rows, ui.title(noMatches, 18), MATCH, WRAP);
            }
        }
        Screen screen = new Screen();
        try {
            test.runOnMainSync(() -> {
                ui.add(screen.host, screen.rows, MATCH, WRAP);
                screen.window = new AlertDialog.Builder(activity).setView(screen.host).create();
                screen.window.show();
                screen.paint();
                require(text(screen.rows, add) == null && checks.isEmpty(), "A missing world looked empty.");
                screen.world = world(false, 1, new JSONArray(), new JSONArray(), DEVICE);
                screen.paint();
                View retry = text(screen.rows, ui.t("Reconnect", "重新连接"));
                require(retry != null && text(screen.rows, add) == null && checks.isEmpty(), "A disconnected cache offered setup.");
                retry.performClick();
                require(reconnects.size() == 1 && OWNER.equals(reconnects.get(0).owner()), "Reconnect used another owner.");
                screen.world = world(true, 2, new JSONArray(), new JSONArray(), DEVICE);
                screen.paint();
                require(checks.size() == 1 && text(screen.rows, check) != null && text(screen.rows, add) == null,
                        "The UI claimed no computers before the relay replied.");
                screen.world = world(true, 3, new JSONArray(), new JSONArray(), DEVICE);
                screen.paint();
                checks.get(0).finish(false);
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(checks.size() == 2 && text(screen.rows, check) != null && text(screen.rows, add) == null,
                        "A replaced replica confirmed the older world as empty.");
                checks.get(1).result().complete(null, "unavailable");
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                View retry = text(screen.rows, ui.t("Try again", "重试"));
                require(retry != null && text(screen.rows, add) == null, "Failed inventory was treated as an empty account.");
                retry.performClick();
                require(checks.size() == 3, "Retry did not request a fresh inventory.");
                LinearLayout previous = screen.rows;
                screen.host.removeView(previous);
                screen.rows = ui.column();
                ui.add(screen.host, screen.rows, MATCH, WRAP);
                screen.paint();
                require(!previous.isAttachedToWindow() && checks.size() == 3 && text(screen.rows, check) != null,
                        "Rebuilding Sessions lost or repeated its pending inventory.");
                checks.get(2).finish(false);
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                View addFirst = text(screen.rows, add);
                require(addFirst != null && text(screen.rows, noMatches) == null, "Confirmed empty workspace did not show onboarding.");
                addFirst.performClick();
                require(screen.guide != null && screen.guide.isShowing() && text(screen.guide.getWindow().getDecorView(),
                                ui.t("Review pairing requests", "查看配对请求")) != null,
                        "The primary action did not open the existing trusted pairing guide.");
                screen.guide.dismiss();
                JSONObject offlineMachine = HerService.fields("machineId", "m_aaaaaaaaaaaaaaaaaaaaaaaa", "online", false);
                screen.world = world(true, 3, new JSONArray(List.of(offlineMachine)), new JSONArray(), DEVICE);
                screen.paint();
                addFirst.performClick();
                require(!screen.guide.isShowing() && text(screen.rows, add) == null && text(screen.rows, noMatches) != null,
                        "An existing offline computer or empty search started the guide again.");
                screen.world = world(true, 4, new JSONArray(), new JSONArray(), "c".repeat(52));
                screen.paint();
                require(checks.size() == 4 && text(screen.rows, check) != null, "The other trusted device inherited the previous inventory.");
                checks.get(3).finish(true);
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(text(screen.rows, noMatches) != null && text(screen.rows, add) == null,
                        "An existing computer that had not reached the replica offered first-time setup.");
            });
        } finally {
            test.runOnMainSync(() -> {
                screen.panel.reset();
                if (screen.guide != null) screen.guide.dismiss();
                if (screen.window != null) screen.window.dismiss();
            });
        }
    }

    private static JSONObject world(boolean connected, int generation, JSONArray machines, JSONArray sessions, String device) {
        return HerService.fields("machines", machines, "sessions", sessions, "worldGeneration", generation, "status",
                HerService.fields("initialized", true, "ownerId", OWNER, "deviceKeyId", device, "relayConnected", connected,
                        "relayUrl", "https://relay.example.invalid", "connectAddress", "https://relay.example.invalid/" + OWNER));
    }

    private static TextView text(View view, String label) {
        if (view instanceof TextView value && label.contentEquals(value.getText())) return value;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                TextView child = text(group.getChildAt(i), label);
                if (child != null) return child;
            }
        }
        return null;
    }

    private static void require(boolean ok, String reason) {
        if (!ok) throw new AssertionError("First computer: " + reason);
    }
}
