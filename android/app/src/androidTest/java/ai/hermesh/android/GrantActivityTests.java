package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

/** Opens real grant details against an isolated owner snapshot; results never touch the core. */
final class GrantActivityTests {
    private static final String CLIENT = "c_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String OTHER = "c_bbbbbbbbbbbbbbbbbbbbbbbb";

    static void check(Instrumentation test, Activity activity) throws Exception {
        JSONObject grant = new JSONObject(String.format(Locale.ROOT, """
                {"grantId":"g_fixture","clientId":"%s","label":"Grant activity fixture",
                 "online":true,"lastSeen":"2026-01-02T06:30:00Z"}
                """, CLIENT));
        JSONObject recent = session("recent", CLIENT, "Verified client session", "2026-01-02T07:10:00Z", "2026-01-02T08:05:00Z")
                .put("actor", new JSONObject().put("kind", "ACTOR_KIND_EXTERNAL_AGENT").put("id", CLIENT));
        JSONObject legacy = session("legacy", CLIENT, "Legacy client session", "2026-01-01T07:00:00Z", "2026-01-02T07:59:59Z");
        JSONObject wrong = session("other", OTHER, "Another client's session", "2026-01-01T07:00:00Z", "2026-01-02T10:10:00Z")
                .put("createdAs", "Grant activity fixture");
        JSONObject forged = session("forged", CLIENT, "Conflicting author", "2026-01-01T07:00:00Z", "2026-01-02T10:10:00Z")
                .put("actor", new JSONObject().put("kind", "ACTOR_KIND_OWNER").put("id", OTHER));
        JSONObject her = session("her", CLIENT, "Private Her conversation", "2026-01-01T07:00:00Z", "2026-01-02T10:10:00Z")
                .put("modelSelection", new JSONObject().put("instanceId", "her"));
        List<JSONObject> sessions = List.of(legacy, wrong, her, recent, forged, recent);
        GrantActivity.Summary summary = GrantActivity.summarize(grant, sessions, Instant.parse("2026-01-02T09:00:00Z"),
                ZoneId.of("America/Los_Angeles"));
        require(summary.total() == 2 && summary.today() == 1, "counts use the local day and authenticated creator");
        require(summary.recent().get(0).title().equals("Verified client session")
                        && summary.lastUsed().equals(Instant.parse("2026-01-02T07:10:00Z")),
                "uses latest creation or last-seen and sorts session updates newest first");

        JSONObject world = world("fixture-device", grant, sessions);
        JSONObject otherDevice = world("another-device", grant, sessions);
        AtomicReference<JSONObject> current = new AtomicReference<>(world);
        AtomicReference<Runnable> close = new AtomicReference<>();
        HermeshUi ui = new HermeshUi(activity);
        String row = "Grant activity fixture · " + ui.t("Online", "在线");
        String section = ui.t("Grant activity", "授权活动");
        GrantsPage.Rpc rpc = (method, request, completion) -> {
            throw new AssertionError("viewing grant activity must not issue a request: " + method);
        };
        try {
            test.runOnMainSync(() -> close.set(GrantsPage.show(activity, world, rpc, current::get, approved -> {})));
            test.waitForIdleSync();
            test.runOnMainSync(() -> require(click(row), "open the selected grant detail"));
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(text(section, false) != null
                                && text(ui.t("Last online: Now", "上次在线：现在"), false) != null
                                && text(ui.t("Recently synced sessions", "最近同步的会话"), false) != null
                                && text(ui.t("2 loaded", "2 个已加载"), true) != null
                                && text("Verified client session", false) != null
                                && text("Legacy client session", false) != null,
                        "details show only the loaded activity, with connection status and titles");
                require(text("Another client's session", false) == null && text("Conflicting author", false) == null
                                && text("Private Her conversation", false) == null,
                        "display never includes another client's session or Her");
                close.get().run();
            });

            test.runOnMainSync(() -> close.set(GrantsPage.show(activity, world, rpc, current::get, approved -> {})));
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                current.set(otherDevice);
                require(click(row), "the old dialog can still be selected if the caller has not closed it yet");
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(text(section, false) == null && text("Verified client session", false) == null,
                        "a changed trusted device cannot show the formerly bound activity");
                close.get().run();
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> require(text("Grant activity fixture", false) == null && text(row, false) == null,
                    "the workspace-change handle closes both grant windows"));
        } finally {
            if (close.get() != null) test.runOnMainSync(close.get());
        }
    }

    private static JSONObject world(String device, JSONObject grant, List<JSONObject> sessions) throws Exception {
        return new JSONObject().put("status", new JSONObject().put("ownerId", "fixture-owner")
                        .put("deviceKeyId", device).put("relayConnected", true))
                .put("clients", new JSONArray(List.of(grant)))
                .put("sessions", new JSONArray(sessions))
                .put("hasEarlierSessions", true);
    }

    private static JSONObject session(String id, String creator, String title, String created, String updated) throws Exception {
        return new JSONObject().put("sessionId", id).put("machineId", "fixture-machine").put("projectId", "alpha")
                .put("createdBy", creator).put("title", title).put("createdAt", created).put("updatedAt", updated);
    }

    private static boolean click(String text) {
        TextView label = text(text, false);
        return label != null && label.performClick();
    }

    private static TextView text(String sought, boolean contains) {
        for (View root : WindowInspector.getGlobalWindowViews()) {
            TextView label = text(root, sought, contains);
            if (label != null) return label;
        }
        return null;
    }

    private static TextView text(View view, String sought, boolean contains) {
        if (!view.isShown()) return null;
        if (view instanceof TextView label && (contains ? label.getText().toString().contains(sought)
                : sought.contentEquals(label.getText()))) return label;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                TextView label = text(group.getChildAt(i), sought, contains);
                if (label != null) return label;
            }
        }
        return null;
    }

    private static void require(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }
}
