package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

final class HerPermissionModesInstrumentation {
    private HerPermissionModesInstrumentation() {}

    static void verify(Instrumentation test, Activity activity) {
        AtomicReference<Fixture> created = new AtomicReference<>();
        main(test, () -> created.set(new Fixture(activity)));
        Fixture f = created.get();
        try {
            main(test, () -> {
                require(label(f.ui.t("Before acting: Allow edits without asking", "执行前：编辑时不询问")) != null,
                        "accept-edits stays distinct from manual and auto in the production settings sheet");
                click(f.review());
            });
            main(test, () -> {
                require(label(f.ui.t("Fixture Assistant on Fixture Computer", "运行于「Fixture Computer」的 Fixture Assistant")) != null,
                        "the review identifies the exact selected assistant and computer");
                for (HerPermissionModes.Mode mode : HerPermissionModes.Mode.values()) {
                    String current = mode == HerPermissionModes.Mode.ACCEPT_EDITS ? f.ui.t(" · Current", " · 当前") : "";
                    View row = label(mode.label(f.ui) + current);
                    require(row != null && !row.isClickable(), "the comparison describes each actual mode without offering a privilege grant");
                }
                require(label(f.ui.t(HerPermissionModes.Mode.FULL_ACCESS.explanation,
                        HerPermissionModes.Mode.FULL_ACCESS.explanationZh)) != null, "full access has a concrete consequence description");
                f.update("auto", true);
            });
            main(test, () -> {
                require(label(f.ui.t("Before acting: Auto", "执行前：自动")) != null
                        && label(f.ui.t("Allow edits without asking · Current", "编辑时不询问 · 当前")) == null,
                        "a live mode update discards the stale review and displays the exact new mode");
                f.update("future-unrecognized-mode", true);
                require(label(f.ui.t("Her reported an unrecognized permission mode.", "Her 报告了无法识别的权限模式。")) != null
                        && label(f.ui.t("Before acting: Ask every time", "执行前：每次都询问")) == null,
                        "an unknown mode must not be interpreted as manual");
                click(f.review());
                require(label(f.ui.t("Ask every time · Current", "每次都询问 · 当前")) == null,
                        "unknown current modes cannot select a known row");
                f.update("manual", false);
            });
            main(test, () -> {
                require(label(f.review()) == null && label(f.ui.t("Open a live conversation to check its permission mode.",
                        "打开实时对话后可查看权限模式。")) != null, "a disconnected conversation cannot present cached modes as live");
                f.update("manual", true);
                require(label(f.ui.t("Before acting: Ask every time", "执行前：每次都询问")) != null,
                        "the existing explicit manual mode remains visible");
            });
        } finally {
            main(test, () -> { f.environment.dismiss(); f.auth.close(); f.service.close(); });
        }
    }

    private static final class Fixture {
        final HermeshUi ui;
        final HerService service;
        final HerEnvironment environment;
        final HerChatGptAuth auth;
        final JSONObject machine = HerService.fields("machineId", "fixture-machine", "machineName", "Fixture Computer",
                "online", true, "her", HerService.fields("methods", new JSONArray(List.of("session/op"))));

        Fixture(Activity activity) {
            ui = new HermeshUi(activity);
            service = new HerService(ignored -> {});
            auth = new HerChatGptAuth(activity, ui, target -> false, () -> {});
            HerDeliveryPreview preview = new HerDeliveryPreview(activity, ui, service, () -> "fixture-owner");
            environment = new HerEnvironment(activity, ui, service, (m, b, cue) -> {}, preview, null, auth,
                    (m, b, routine, run) -> null, intent -> {}, (m, b) -> null);
            environment.show(machine, "", state("accept-edits", true));
        }

        void update(String mode, boolean online) { environment.update(machine, "", state(mode, online)); }
        String review() { return ui.t("Review permission modes", "查看权限模式"); }

        private static JSONObject state(String mode, boolean online) {
            return HerService.fields("online", online, "conversation", "", "bot",
                    HerService.fields("id", "her-fixture", "name", "Fixture Assistant"), "snapshot",
                    HerService.fields("session", HerService.fields("session_id", "session-fixture", "permission_mode", mode)));
        }
    }

    private static void click(String text) {
        View found = find(view -> view.isClickable() && view instanceof TextView label && text.contentEquals(label.getText()));
        require(found != null && found.isEnabled() && found.performClick(), "click " + text);
    }

    private static View label(String text) { return find(view -> view instanceof TextView label && text.contentEquals(label.getText())); }

    private static View find(Predicate<View> match) {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int i = windows.size() - 1; i >= 0; i--) {
            View result = find(windows.get(i), match);
            if (result != null) return result;
        }
        return null;
    }

    private static View find(View view, Predicate<View> match) {
        if (!view.isShown()) return null;
        if (match.test(view)) return view;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View found = find(group.getChildAt(i), match);
            if (found != null) return found;
        }
        return null;
    }

    private static void main(Instrumentation test, Runnable work) {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        test.runOnMainSync(() -> { try { work.run(); } catch (Throwable error) { failure.set(error); } });
        test.waitForIdleSync();
        if (failure.get() != null) throw new AssertionError("Her permission review UI fixture failed", failure.get());
    }

    private static void require(boolean state, String problem) { if (!state) throw new AssertionError(problem); }
}
