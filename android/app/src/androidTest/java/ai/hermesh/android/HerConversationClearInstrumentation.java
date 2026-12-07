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

final class HerConversationClearInstrumentation {
    private static final String MACHINE = "selected-machine", BOT = "selected-bot", OLD = "old-main", NEW = "new-main";
    private static final String TOKEN = "a".repeat(64);

    private HerConversationClearInstrumentation() {}

    static void verify(Instrumentation test, Activity activity) {
        AtomicReference<Fixture> state = new AtomicReference<>();
        main(test, () -> state.set(new Fixture(activity)));
        Fixture f = state.get();
        try {
            main(test, () -> {
                f.show("", "", OLD, true);
                require(label(f.clearLabel()) == null, "the legacy clear route is never offered");
                f.guarded = true;
                f.show("", "named-side-session", OLD, true);
                require(label(f.clearLabel()) == null, "an explicit secondary Her conversation cannot clear main");
                f.show("archived-task", "archived-session", OLD, false);
                require(label(f.clearLabel()) == null, "an archived task cannot clear main");
                f.show("", "", OLD, false);
                require(label(f.clearLabel()) == null, "an offline main cannot clear history");
                f.show("", "", OLD, true);
                click(f.clearLabel());
                require(f.prepares == 1 && f.commits == 0, "the settings row only requests the current main review");
                f.prepare.complete(f.offer(), null);
            });
            main(test, () -> {
                require(f.reviewButton() != null && find(view -> view instanceof TextView text
                        && text.getText().toString().contains("Fixture Assistant") && text.getText().toString().contains("Fixture Computer")
                        && text.getText().toString().contains("6")) != null, "the real confirmation shows the assistant, computer, and review count");
                click(activity.getString(android.R.string.cancel));
            });
            main(test, () -> {
                require(f.commits == 0 && f.reviewButton() == null, "cancel cannot clear history or switch chats");
                click(f.clearLabel());
                f.prepare.complete(f.offer(), null);
            });
            main(test, () -> {
                View stale = f.reviewButton();
                require(stale != null, "the fresh review is visible");
                f.generation++;
                f.update(OLD, true);
                stale.performClick();
                require(f.commits == 0 && f.reviewButton() == null, "changing the old live attachment invalidates confirmation");
                click(f.clearLabel());
                f.prepare.complete(f.offer(), null);
            });
            main(test, () -> {
                require(f.reviewButton() != null && f.reviewButton().performClick() && TOKEN.equals(f.submitted),
                        "only explicit confirmation sends the reviewed token");
                f.commit.complete(HerService.fields("bot", BOT, "oldSession", "another-main", "cleared", true), null);
                require(label(f.awaitingLabel()) == null && label(f.settingsTitle()) != null,
                        "a mismatched receipt does not start reporting a fresh chat");
                click(f.clearLabel());
                f.prepare.complete(f.offer(), null);
            });
            main(test, () -> {
                require(f.reviewButton() != null && f.reviewButton().performClick(), "retry requires a fresh deliberate confirmation");
                f.generation++;
                f.update("", false);
                f.commit.complete(HerService.fields("bot", BOT, "oldSession", OLD, "cleared", true), null);
                require(f.commits == 2 && label(f.awaitingLabel()) != null && label(f.settingsTitle()) != null,
                        "a verified old deletion may survive intentional detach, but remains waiting for an actually fresh live main");
                f.update(OLD, true);
                require(label(f.awaitingLabel()) != null, "an old snapshot is not a replacement main");
                f.update(NEW, false);
                require(label(f.awaitingLabel()) != null, "an offline replacement snapshot is not a live main");
                f.update(NEW, true);
                require(label(f.settingsTitle()) == null && f.commits == 2,
                        "only the attached new main dismisses the completed settings flow, without any automatic second write");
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
        HerService.SettingsResult prepare, commit;
        int generation = 1, prepares, commits;
        boolean guarded;
        String submitted = "";

        Fixture(Activity activity) {
            ui = new HermeshUi(activity);
            service = new HerService(ignored -> {});
            auth = new HerChatGptAuth(activity, ui, target -> false, () -> {});
            HerDeliveryPreview preview = new HerDeliveryPreview(activity, ui, service, () -> "fixture-owner");
            environment = new HerEnvironment(activity, ui, service, (m, b, cue) -> {}, preview, null, auth,
                    (m, b, routine, run) -> null, intent -> {}, this::connect);
        }

        JSONObject machine() {
            return HerService.fields("machineId", MACHINE, "machineName", "Fixture Computer", "online", true,
                    "her", HerService.fields("methods", new JSONArray(guarded
                            ? List.of(HerConversationClear.PREPARE, HerConversationClear.COMMIT)
                            : List.of("bots/clear"))));
        }

        JSONObject state(String conversation, String session, boolean online) {
            return HerService.fields("bot", HerService.fields("id", BOT, "name", "Fixture Assistant"), "online", online,
                    "conversation", conversation, "snapshot", HerService.fields("session", HerService.fields("session_id", session)));
        }

        void show(String task, String conversation, String session, boolean online) {
            environment.dismiss();
            environment.show(machine(), task, state(conversation, session, online));
        }

        void update(String session, boolean online) { environment.update(machine(), "", state("", session, online)); }

        JSONObject offer() { return HerService.fields("bot", BOT, "oldSession", OLD, "token", TOKEN, "messageCount", 6); }

        String clearLabel() { return ui.t("Clear conversation", "清空对话"); }
        String awaitingLabel() { return ui.t("Waiting for the new main conversation to open…", "正在等待新的主对话打开…"); }
        String settingsTitle() { return ui.t("Her environment", "Her 的运行环境"); }

        View reviewButton() { return find(view -> view instanceof Button button && clearLabel().contentEquals(button.getText())); }

        HerConversationClear.Connection connect(String machine, String bot) {
            require(MACHINE.equals(machine) && BOT.equals(bot), "the review binds its exact assistant and computer");
            int expected = generation;
            return new HerConversationClear.Connection() {
                @Override public boolean current() { return generation == expected; }
                @Override public void prepare(HerService.SettingsResult done) { prepares++; prepare = done; }
                @Override public void commit(String token, HerService.SettingsResult done) {
                    require(current(), "a stale main attachment cannot submit the destructive action");
                    commits++;
                    submitted = token;
                    commit = done;
                }
            };
        }
    }

    private static void click(String text) {
        View found = label(text);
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
        if (failure.get() != null) throw new AssertionError("Her main conversation clear UI fixture failed", failure.get());
    }

    private static void require(boolean state, String problem) { if (!state) throw new AssertionError(problem); }
}
