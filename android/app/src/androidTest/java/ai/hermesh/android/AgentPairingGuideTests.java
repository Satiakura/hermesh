package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/** Exercises the actual guide without changing the clipboard, a workspace, or any grant. */
final class AgentPairingGuideTests {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String OTHER = "o_bbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String RELAY = "https://connect.hermesh.io";
    private static final String ADDRESS = "connect.hermesh.io/" + OWNER;
    private static final String OFFICIAL_MCP = "https://mcp.hermesh.io/mcp";
    private static final String PRIVATE_MCP = "https://relay.example/mcp?key=fixture-secret";

    static void check(Instrumentation test, Activity activity) throws Exception {
        JSONObject valid = status(OWNER, "fixture-A", RELAY, ADDRESS)
                .put("hosted", true).put("consoleUrl", "https://hermesh.io/account").put("mcpAllowed", true);
        JSONObject mcpOff = clone(valid).put("mcpAllowed", false);
        JSONObject switched = clone(valid).put("deviceKeyId", "fixture-B");
        JSONObject selfHosted = status(OWNER, "fixture-A", "https://relay.example", "relay.example/" + OWNER)
                .put("mcpAllowed", true).put("mcpUrl", PRIVATE_MCP);
        require(AgentPairingGuide.cliAddress(valid).equals(ADDRESS) && AgentPairingGuide.mcpEndpoint(valid).equals(OFFICIAL_MCP),
                "only the published values are copied");
        require(AgentPairingGuide.cliAddress(selfHosted).equals("relay.example/" + OWNER)
                        && AgentPairingGuide.mcpEndpoint(selfHosted).isEmpty(),
                "a self-hosted address contains no invitation and no MCP gateway key");
        require(AgentPairingGuide.cliAddress(clone(valid).put("connectAddress", "connect.hermesh.io/" + OTHER)).isEmpty()
                        && AgentPairingGuide.cliAddress(clone(valid).put("connectAddress", "elsewhere.example/" + OWNER)).isEmpty()
                        && AgentPairingGuide.cliAddress(clone(valid).put("connectAddress", ADDRESS + "?key=secret")).isEmpty()
                        && AgentPairingGuide.cliAddress(clone(valid).put("connectAddress", "hermesh://invite?relay=https%3A%2F%2Fconnect.hermesh.io&owner="
                                + OWNER + "&key=AAAAAAAAAAAAAAAAAAAAAA")).isEmpty()
                        && AgentPairingGuide.cliAddress(clone(valid).put("signedOut", true)).isEmpty(),
                "decline a different owner, relay, invitation, or non-active device");
        require(AgentPairingGuide.mcpEndpoint(mcpOff).isEmpty()
                        && AgentPairingGuide.mcpEndpoint(clone(valid).put("relayConnected", false)).isEmpty()
                        && AgentPairingGuide.mcpEndpoint(clone(valid).put("consoleUrl", "https://hermesh.io.attacker.test")).isEmpty()
                        && AgentPairingGuide.mcpEndpoint(clone(valid).put("consoleUrl", "http://hermesh.io")).isEmpty()
                        && AgentPairingGuide.mcpEndpoint(clone(selfHosted).put("hosted", true)
                                .put("consoleUrl", "https://hermesh.io")).isEmpty(),
                "an offline, opted-out or non-official workspace cannot offer the hosted connector");

        HermeshUi ui = new HermeshUi(activity);
        String title = ui.t("Connect an agent", "连接智能体");
        String copyCli = ui.t("Copy connection address", "复制连接地址");
        String copyMcp = ui.t("Copy MCP connector address", "复制 MCP 连接器地址");
        AtomicReference<JSONObject> current = new AtomicReference<>(valid);
        AtomicReference<AlertDialog> shown = new AtomicReference<>();
        AtomicReference<Runnable> dismissGrants = new AtomicReference<>();
        List<String> copied = new ArrayList<>();
        try {
            test.runOnMainSync(() -> shown.set(AgentPairingGuide.show(activity, current::get, copied::add)));
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                View content = shown.get().getWindow().getDecorView();
                require(text(content, ADDRESS) != null && text(content, OFFICIAL_MCP) != null && copied.isEmpty(),
                        "show the exact address without copying automatically");
                require(click(content, copyCli) && click(content, copyMcp)
                                && copied.equals(List.of(ADDRESS, OFFICIAL_MCP)),
                        "copy explicitly selected values only");
                current.set(mcpOff);
                require(click(content, copyMcp) && copied.size() == 2, "an old guide cannot copy MCP after turning it off");
                current.set(switched);
                require(click(content, copyCli) && copied.size() == 2, "an old guide cannot copy for another device");
                shown.get().dismiss();
            });
            JSONObject world = new JSONObject().put("status", selfHosted);
            test.runOnMainSync(() -> dismissGrants.set(GrantsPage.show(activity, world,
                    (method, request, result) -> { throw new AssertionError("guide made an RPC: " + method); },
                    () -> world, approved -> { throw new AssertionError("guide approved an agent"); })));
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                for (View root : WindowInspector.getGlobalWindowViews()) {
                    if (click(root, title)) return;
                }
                throw new AssertionError("guide is reachable from Agent grants");
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(anyText(ui.t("CLI · Recommended", "CLI · 推荐"))
                                && anyText("relay.example/" + OWNER) && !anyText(OFFICIAL_MCP)
                                && !anyText(PRIVATE_MCP) && !anyText(copyMcp),
                        "self-hosted guide never shows an MCP key or an incorrect hosted address");
                dismissGrants.get().run();
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> require(!anyText("relay.example/" + OWNER),
                    "leaving the workspace dismisses the guide with the grants window"));
        } finally {
            test.runOnMainSync(() -> {
                if (shown.get() != null) shown.get().dismiss();
                if (dismissGrants.get() != null) dismissGrants.get().run();
            });
        }
    }

    private static JSONObject status(String owner, String device, String relay, String address) throws Exception {
        return new JSONObject().put("ownerId", owner).put("deviceKeyId", device).put("relayUrl", relay)
                .put("connectAddress", address).put("relayConnected", true).put("initialized", true);
    }

    private static JSONObject clone(JSONObject value) throws Exception { return new JSONObject(value.toString()); }

    private static boolean anyText(String sought) {
        for (View root : WindowInspector.getGlobalWindowViews()) if (text(root, sought) != null) return true;
        return false;
    }

    private static boolean click(View root, String sought) {
        TextView match = text(root, sought);
        return match != null && match.performClick();
    }

    private static TextView text(View view, String sought) {
        if (!view.isShown()) return null;
        if (view instanceof TextView label && sought.contentEquals(label.getText())) return label;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                TextView label = text(group.getChildAt(i), sought);
                if (label != null) return label;
            }
        }
        return null;
    }

    private static void require(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }
}
