package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;

import android.os.Handler;
import android.os.Looper;
import android.widget.LinearLayout;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.function.Consumer;

/** A fresh inventory result decides whether setup belongs on the Sessions screen. */
final class FirstComputer {
    interface Inventory {
        void check(PairingApprovalScan.Scope scope, EnvironmentSettings.Result result);
    }

    private enum State { CHECKING, EMPTY, HAS_COMPUTER, UNAVAILABLE }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final HermeshUi ui;
    private final Inventory inventory;
    private final Consumer<PairingApprovalScan.Scope> openGuide, reconnect;
    private PairingApprovalScan.Scope scope;
    private int generation;
    private Object request;
    private State state;

    FirstComputer(HermeshUi ui, Inventory inventory, Consumer<PairingApprovalScan.Scope> openGuide,
                  Consumer<PairingApprovalScan.Scope> reconnect) {
        this.ui = ui;
        this.inventory = inventory;
        this.openGuide = openGuide;
        this.reconnect = reconnect;
    }

    void reset() {
        request = null;
        scope = null;
        generation = 0;
        state = null;
    }

    static boolean emptyWorkspaceLists(JSONObject world) {
        JSONArray machines = world.optJSONArray("machines"), sessions = world.optJSONArray("sessions");
        return machines != null && machines.length() == 0 && sessions != null && sessions.length() == 0
                && !world.optBoolean("hasEarlierSessions") && world.optInt("worldGeneration") > 0;
    }

    boolean render(LinearLayout parent, JSONObject world, boolean current, Runnable redraw) {
        JSONObject status = world.optJSONObject("status");
        PairingApprovalScan.Scope selected = status == null ? null : PairingApprovalScan.Scope.from(status);
        if (!current || selected == null || !emptyWorkspaceLists(world)) {
            reset();
            return false;
        }
        if (!status.optBoolean("relayConnected")) {
            reset();
            card(parent, ui.t("Waiting for the workspace", "正在等待工作台连接"),
                    ui.t("Reconnect to check which computers have joined.", "重新连接后即可查看已加入的电脑。"),
                    ui.t("Reconnect", "重新连接"), false, () -> reconnect.accept(selected));
            return true;
        }
        int observed = world.optInt("worldGeneration");
        if (!selected.equals(scope) || generation != observed) {
            reset();
            scope = selected;
            generation = observed;
            // A main-loop callback keeps an immediate transport failure from
            // rebuilding the enclosing Sessions view inside its current pass.
            check(redraw);
        }
        switch (state) {
            case CHECKING -> card(parent, ui.t("Checking for computers", "正在查看已连接的电脑"), "", null, false, null);
            case EMPTY -> card(parent, ui.t("Connect your first computer", "连接第一台电脑"),
                    ui.t("Her and coding agents run on your computer. Add a Mac, Windows PC, or Linux machine to get started.",
                            "Her 和编码智能体在电脑上运行。添加一台 Mac、Windows 或 Linux 电脑即可开始。"),
                    ui.t("Add a machine", "添加机器"), true, () -> {
                        if (generation == observed && selected.equals(scope) && state == State.EMPTY) openGuide.accept(selected);
                    });
            case UNAVAILABLE -> card(parent, ui.t("Could not check for computers", "无法查看已连接的电脑"),
                    ui.t("Try again to check which computers have joined this workspace.", "重试后即可查看哪些电脑已加入此工作台。"),
                    ui.t("Try again", "重试"), false, () -> {
                        if (!selected.equals(scope) || state != State.UNAVAILABLE) return;
                        check(redraw);
                        redraw.run();
                    });
            case HAS_COMPUTER -> { return false; }
        }
        return true;
    }

    private void check(Runnable redraw) {
        PairingApprovalScan.Scope requested = scope;
        Object checking = new Object();
        request = checking;
        state = State.CHECKING;
        inventory.check(requested, (result, error) -> main.post(() -> {
            if (request != checking || !requested.equals(scope)) return;
            request = null;
            Object present = result == null ? null : result.opt("hasMachine");
            if (error != null || !(present instanceof Boolean hasMachine) || result.length() != 3
                    || !requested.owner().equals(result.opt("owner")) || !requested.device().equals(result.opt("device"))) {
                state = State.UNAVAILABLE;
            } else state = hasMachine ? State.HAS_COMPUTER : State.EMPTY;
            redraw.run();
        }));
    }

    private void card(LinearLayout parent, String title, String detail, String button, boolean primary, Runnable action) {
        LinearLayout content = ui.column();
        ui.pad(content, 16, 16, 16, 16);
        content.setBackground(ui.shape(SURFACE, 16, FAINT));
        ui.add(content, ui.title(title, 19), MATCH, WRAP);
        if (!detail.isEmpty()) {
            ui.space(content, 8);
            ui.add(content, ui.text(detail, 14, MUTED, false), MATCH, WRAP);
        }
        if (button != null) {
            ui.space(content, 14);
            ui.add(content, ui.action(button, primary, action), MATCH, WRAP);
        }
        ui.space(parent, 14);
        ui.add(parent, content, MATCH, WRAP);
    }
}
