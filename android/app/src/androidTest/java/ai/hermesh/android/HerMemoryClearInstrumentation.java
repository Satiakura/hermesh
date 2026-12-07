package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.Button;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

final class HerMemoryClearInstrumentation {
    private static final String MEMORY = "A saved preference for the fixture.";
    private static final String BOT = "memory-fixture", MACHINE = "selected-machine";
    private static final String TOKEN = "6".repeat(64);

    private HerMemoryClearInstrumentation() {}

    static void verify(Instrumentation instrumentation, Activity activity) {
        AtomicReference<Fixture> state = new AtomicReference<>();
        main(instrumentation, () -> state.set(new Fixture(activity)));
        Fixture f = state.get();
        try {
            main(instrumentation, () -> {
                click(f.ui.t("Memory", "记忆"));
                f.read.complete(HerService.fields("text", MEMORY), null);
                require(findLabel(f.ui.t("Clear Memory", "清除记忆")) == null, "old host stays read-only despite nonempty memory");
                f.enable();
                f.clickPageClear();
                require(f.prepares == 1 && f.commits == 0, "the page action only requests a review");
                f.prepare.complete(f.offer(), null);
            });
            main(instrumentation, () -> {
                require(f.reviewButton() != null && find(view -> view instanceof TextView text
                        && text.getText().toString().contains("Fixture Assistant") && text.getText().toString().contains("Fixture Computer")) != null,
                        "the real confirmation identifies both the selected assistant and computer");
                click(activity.getString(android.R.string.cancel));
            });
            main(instrumentation, () -> {
                require(f.commits == 0 && f.reviewButton() == null, "cancel never applies an offer");
                f.clickPageClear();
                f.prepare.complete(f.offer(), null);
            });
            main(instrumentation, () -> {
                View stale = f.reviewButton();
                require(stale != null, "review can be reopened");
                f.generation++;
                f.panel.update(f.machine(), f.bot, new JSONObject());
                stale.performClick();
                require(f.commits == 0, "changing the attached connection invalidates an open confirmation");
            });
            main(instrumentation, () -> {
                f.clickPageClear();
                f.prepare.complete(f.offer(), null);
            });
            main(instrumentation, () -> {
                require(f.reviewButton() != null && f.reviewButton().performClick(), "explicitly confirm the fresh exact offer");
                require(f.commits == 1 && TOKEN.equals(f.committedToken), "only the reviewed native token is sent");
                f.apply.complete(HerService.fields("bot", BOT, "cleared", true, "fileCount", 2), null);
                require(findLabel(f.ui.t("Memory cleared.", "记忆已清除。")) == null, "a malformed receipt cannot report success");
                f.read.complete(HerService.fields("text", MEMORY), null);
                require(findLabel(MEMORY) != null, "the real page reloads authoritative memory after an unverified attempt");
            });
            main(instrumentation, () -> {
                f.clickPageClear();
                f.prepare.complete(f.offer(), null);
            });
            main(instrumentation, () -> {
                require(f.reviewButton() != null && f.reviewButton().performClick(), "the next write requires a new confirmation");
                f.apply.complete(HerService.fields("bot", BOT, "cleared", true, "fileCount", 1), null);
                require(findLabel(f.ui.t("Memory cleared.", "记忆已清除。")) == null, "the exact ack still waits on a fresh page read");
                f.read.complete(HerService.fields("text", ""), null);
                require(findLabel(f.ui.t("Memory cleared.", "记忆已清除。")) != null
                        && findLabel(f.ui.t("Nothing remembered yet.", "还没有保存的记忆。")) != null
                        && findLabel(f.ui.t("Clear Memory", "清除记忆")) == null,
                        "verified empty memory replaces the previous content and removes the destructive action");
            });
        } finally {
            main(instrumentation, () -> { f.panel.dismiss(); f.service.close(); });
        }
    }

    private static final class Fixture {
        final HermeshUi ui;
        final HerService service;
        final HerWorkspacePanel panel;
        final JSONObject bot = HerService.fields("id", BOT, "name", "Fixture Assistant");
        HerService.SettingsResult read, prepare, apply;
        int generation = 1, prepares, commits;
        boolean guarded;
        String committedToken;

        Fixture(Activity activity) {
            ui = new HermeshUi(activity);
            service = new HerService(ignored -> {});
            HerDeliveryPreview preview = new HerDeliveryPreview(activity, ui, service, () -> "fixture-owner");
            panel = new HerWorkspacePanel(activity, ui, service, machine(), bot, new JSONObject(), (m, b, cue) -> {}, preview,
                    (m, b, s, a, c, done) -> {}, (m, b, s) -> false, (m, b, r) -> null,
                    (m, b, kind, r, cursor, complete) -> {
                        require(MACHINE.equals(m) && BOT.equals(b) && kind == HerService.WorkspaceRead.MEMORY,
                                "readback must keep the exact reviewed machine and bot");
                        read = complete;
                    }, (m, b, r, run) -> null, (m, b, r, a) -> null, new HerSharingConsent(activity, ui),
                    (m, b) -> () -> false, this::connection);
            panel.show();
        }

        JSONObject machine() {
            return HerService.fields("machineId", MACHINE, "machineName", "Fixture Computer", "online", true,
                    "her", HerService.fields("methods", new JSONArray(guarded
                            ? List.of("bots/memory", HerService.PREPARE_MEMORY_CLEAR, HerService.COMMIT_MEMORY_CLEAR)
                            : List.of("bots/memory", "bots/memory_clear"))));
        }

        void enable() { guarded = true; panel.update(machine(), bot, new JSONObject()); }

        HerService.MemoryClearConnection connection(String m, String b) {
            require(MACHINE.equals(m) && BOT.equals(b), "a memory offer cannot change assistant or machine");
            int expected = generation;
            return new HerService.MemoryClearConnection() {
                @Override public boolean current() { return generation == expected; }
                @Override public void prepare(HerService.SettingsResult completion) { prepares++; prepare = completion; }
                @Override public void commit(String token, HerService.SettingsResult completion) {
                    require(current(), "a stale connection never receives the destructive request");
                    commits++;
                    committedToken = token;
                    apply = completion;
                }
            };
        }

        JSONObject offer() { return HerService.fields("bot", BOT, "token", TOKEN, "fileCount", 1, "totalBytes", 0); }

        void clickPageClear() {
            String label = ui.t("Clear Memory", "清除记忆");
            View pageAction = find(view -> view instanceof TextView text && !(view instanceof Button)
                    && label.contentEquals(text.getText()));
            int count = prepares;
            require(pageAction != null && pageAction.isEnabled() && pageAction.performClick()
                    && prepares == count + 1, "click the memory page action and request a fresh review");
        }

        View reviewButton() { return find(view -> view instanceof Button b
                && ui.t("Clear Memory", "清除记忆").contentEquals(b.getText())); }
    }

    private static void click(String label) {
        View view = findLabel(label);
        require(view != null && view.isEnabled() && view.performClick(), "click " + label);
    }

    private static View findLabel(String label) {
        return find(view -> view instanceof TextView text && label.contentEquals(text.getText()));
    }

    private static View find(Predicate<View> wanted) {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int i = windows.size() - 1; i >= 0; i--) {
            View found = find(windows.get(i), wanted);
            if (found != null) return found;
        }
        return null;
    }

    private static View find(View view, Predicate<View> wanted) {
        if (!view.isShown()) return null;
        if (wanted.test(view)) return view;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View found = find(group.getChildAt(i), wanted);
            if (found != null) return found;
        }
        return null;
    }

    private static void main(Instrumentation test, Runnable work) {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        test.runOnMainSync(() -> { try { work.run(); } catch (Throwable problem) { failure.set(problem); } });
        test.waitForIdleSync();
        if (failure.get() != null) throw new AssertionError("Her memory clear UI fixture failed", failure.get());
    }

    private static void require(boolean state, String problem) {
        if (!state) throw new AssertionError(problem);
    }
}
