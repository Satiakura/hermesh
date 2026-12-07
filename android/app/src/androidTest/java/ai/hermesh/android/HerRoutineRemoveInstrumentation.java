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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

final class HerRoutineRemoveInstrumentation {
    private static final String MACHINE = "selected-machine", BOT = "her-fixture", TASK = "r_exact";
    private static final String NAME = "Fixture task", OTHER_NAME = "Other fixture task";
    private static final String TOKEN = "c".repeat(64), PRESERVED_REPORT = "The existing fixture run is preserved.";

    private HerRoutineRemoveInstrumentation() {}

    static void verify(Instrumentation test, Activity activity) {
        AtomicReference<Fixture> state = new AtomicReference<>();
        main(test, () -> state.set(new Fixture(activity)));
        Fixture f = state.get();
        try {
            main(test, () -> {
                click(f.ui.t("Scheduled tasks", "定时任务"));
                click(NAME);
                require(label(f.deleteLabel()) == null, "the legacy delete method never offers Android deletion");
                f.guarded = true;
                f.running = true;
                f.publish();
                require(label(f.deleteLabel()) == null && f.commits == 0, "a running task cannot be deleted or implicitly stopped");
                f.running = false;
                f.publish();
                click(f.deleteLabel());
                require(f.prepares == 1 && f.commits == 0, "the first action only requests the exact live review");
                f.prepare.complete(f.offer(), null);
            });
            main(test, () -> {
                require(f.confirmButton() != null && find(view -> view instanceof TextView text
                        && text.getText().toString().contains("Fixture Assistant") && text.getText().toString().contains("Fixture Computer")
                        && text.getText().toString().contains("Fresh reviewed schedule")) != null,
                        "the reviewed task, assistant and computer are named before any write");
                click(activity.getString(android.R.string.cancel));
            });
            main(test, () -> {
                require(f.commits == 0 && f.confirmButton() == null, "cancel does not delete the task");
                click(f.deleteLabel());
                f.prepare.complete(f.offer(), null);
            });
            main(test, () -> {
                View stale = f.confirmButton();
                require(stale != null, "a second review is tied to the currently shown version");
                f.when = "Updated schedule after review";
                f.publish();
                stale.performClick();
                require(f.commits == 0, "a changed schedule invalidates the already-open confirmation");
            });
            main(test, () -> {
                click(f.deleteLabel());
                f.prepare.complete(f.offer(), null);
            });
            main(test, () -> {
                require(f.confirmButton() != null && f.confirmButton().performClick(), "confirm the fresh native review explicitly");
                require(f.commits == 1 && TOKEN.equals(f.committed), "only the exact reviewed token is submitted");
                f.commit.complete(HerService.fields("routine", "another", "removed", true), null);
                require(label(f.removedLabel()) == null && label(NAME) != null, "a mismatched receipt cannot report deletion");
                click(f.deleteLabel());
                f.prepare.complete(f.offer(), null);
            });
            main(test, () -> {
                require(f.confirmButton() != null && f.confirmButton().performClick(), "a later attempt needs another explicit review");
                f.present = false;
                f.publish();
                require(label(f.removedLabel()) == null, "Watch disappearance alone never reports a successful delete");
                f.commit.complete(HerService.fields("routine", TASK, "removed", true), null);
                require(f.commits == 2 && label(f.removedLabel()) != null && label(f.deleteLabel()) == null,
                        "the verified response makes the deleted schedule read-only");
                click(f.ui.t("Reported", "已报告"));
                require(label(PRESERVED_REPORT) != null, "the exact previously completed run still opens after deletion");
                click(f.ui.t("Back", "返回"));
                require(label(f.removedLabel()) != null && label(f.ui.t("Reported", "已报告")) != null,
                        "back preserves the loaded read-only run history");
                f.present = true;
                f.publish();
                click(f.ui.t("Back", "返回"));
                require(label(NAME) == null && label(OTHER_NAME) != null, "a stale Watch row cannot restore the deleted task or hide its sibling");
            });
        } finally {
            main(test, () -> { f.panel.dismiss(); f.service.close(); });
        }
    }

    private static final class Fixture {
        final HermeshUi ui;
        final HerService service;
        final HerWorkspacePanel panel;
        final JSONObject run = HerService.fields("id", "run_retained", "outcome", "reported", "report", PRESERVED_REPORT);
        HerService.SettingsResult prepare, commit;
        int prepares, commits;
        boolean guarded, running, present = true;
        String when = "Original daily schedule", committed = "";

        Fixture(Activity activity) {
            ui = new HermeshUi(activity);
            service = new HerService(ignored -> {});
            HerDeliveryPreview preview = new HerDeliveryPreview(activity, ui, service, () -> "fixture-owner");
            panel = new HerWorkspacePanel(activity, ui, service, machine(), bot(), new JSONObject(), (m, b, cue) -> {}, preview,
                    (m, b, s, a, c, done) -> {}, (m, b, s) -> false, (m, b, r) -> null, this::read,
                    (m, b, r, latest) -> null, (m, b, r, a) -> null, new HerSharingConsent(activity, ui),
                    (m, b) -> () -> true, (m, b) -> null, this::connection);
            panel.show();
        }

        JSONObject machine() {
            List<String> methods = new ArrayList<>(List.of("bots/routine", "bots/routine_runs", "bots/routine_run", "bots/routine_delete"));
            if (guarded) methods.addAll(List.of(HerRoutineRemove.PREPARE, HerRoutineRemove.COMMIT));
            return HerService.fields("machineId", MACHINE, "machineName", "Fixture Computer", "online", true,
                    "her", HerService.fields("methods", new JSONArray(methods)));
        }

        JSONObject bot() {
            JSONArray rows = new JSONArray();
            if (present) rows.put(task());
            rows.put(HerService.fields("id", "r_other", "name", OTHER_NAME, "state", "paused"));
            return HerService.fields("id", BOT, "name", "Fixture Assistant", "routines", rows);
        }

        JSONObject task() { return HerService.fields("id", TASK, "name", NAME, "when", when, "state", "paused", "running", running); }

        void publish() { panel.update(machine(), bot(), new JSONObject()); }

        String deleteLabel() { return ui.t("Delete scheduled task", "删除定时任务"); }

        String removedLabel() { return ui.t("Scheduled task deleted. Previous runs are kept.", "定时任务已删除，已有运行记录会保留。"); }

        JSONObject offer() {
            return HerService.fields("routine", TASK, "token", TOKEN, "name", NAME, "when", "Fresh reviewed schedule", "state", "paused");
        }

        View confirmButton() { return find(view -> view instanceof Button button
                && ui.t("Delete task", "删除任务").contentEquals(button.getText())); }

        void read(String machine, String bot, HerService.WorkspaceRead read, String routine, String cursor,
                  HerService.SettingsResult completion) {
            require(MACHINE.equals(machine) && BOT.equals(bot) && TASK.equals(routine), "all reads stay on the exact selected task");
            switch (read) {
                case ROUTINE -> completion.complete(HerService.fields("routine", HerService.fields("summary", task())), null);
                case RUNS -> completion.complete(HerService.fields("runs", new JSONArray(List.of(run))), null);
                case RUN -> {
                    require("run_retained".equals(cursor), "history loads only the selected historical run");
                    completion.complete(HerService.fields("run", run, "routine_deleted", !present), null);
                }
                default -> throw new AssertionError("unexpected routine read " + read);
            }
        }

        HerRoutineRemove.Connection connection(String machine, String bot, String routine) {
            require(MACHINE.equals(machine) && BOT.equals(bot) && TASK.equals(routine), "review cannot drift to a neighboring task or assistant");
            return new HerRoutineRemove.Connection() {
                @Override public boolean current() { return true; }
                @Override public void prepare(HerService.SettingsResult done) { prepares++; prepare = done; }
                @Override public void commit(String token, HerService.SettingsResult done) { commits++; committed = token; commit = done; }
            };
        }
    }

    private static void click(String text) {
        View view = label(text);
        require(view != null && view.isEnabled() && view.performClick(), "click " + text);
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
        if (failure.get() != null) throw new AssertionError("Her scheduled task removal UI fixture failed", failure.get());
    }

    private static void require(boolean state, String problem) { if (!state) throw new AssertionError(problem); }
}
