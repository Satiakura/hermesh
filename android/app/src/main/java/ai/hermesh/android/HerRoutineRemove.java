package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/** The bounded remove offer for one idle schedule, never a run-control request. */
final class HerRoutineRemove {
    static final String PREPARE = "bots/routine_delete_prepare";
    static final String COMMIT = "bots/routine_delete_commit";
    private static final Set<String> STATES = Set.of("active", "paused", "finished");
    private static final Pattern TOKEN = Pattern.compile("[0-9a-f]{64}");

    interface Connection {
        boolean current();
        void prepare(HerService.SettingsResult completion);
        void commit(String token, HerService.SettingsResult completion);
    }

    record Offer(String routine, String token, String name, String when, String state) {
        boolean matches(JSONObject live) {
            return eligible(live) && routine.equals(live.opt("id")) && name.equals(live.opt("name"))
                    && state.equals(live.opt("state"));
        }

        boolean confirmed(JSONObject receipt) {
            return receipt != null && receipt.length() == 2 && routine.equals(receipt.opt("routine"))
                    && Boolean.TRUE.equals(receipt.opt("removed"));
        }
    }

    private HerRoutineRemove() {}

    static boolean validToken(String token) { return token != null && TOKEN.matcher(token).matches(); }

    static boolean advertised(JSONObject machine) {
        JSONObject her = machine.optJSONObject("her");
        JSONArray methods = her == null ? null : her.optJSONArray("methods");
        boolean prepare = false, commit = false;
        for (int i = 0; methods != null && i < methods.length(); i++) {
            prepare |= PREPARE.equals(methods.opt(i));
            commit |= COMMIT.equals(methods.opt(i));
        }
        return prepare && commit;
    }

    static boolean eligible(JSONObject row) {
        return row != null && row.opt("state") instanceof String state && STATES.contains(state)
                && (!row.has("running") || Boolean.FALSE.equals(row.opt("running")));
    }

    static Offer offer(JSONObject reply, String routine) {
        if (reply == null || reply.length() != 5 || !routine.equals(reply.opt("routine"))
                || !(reply.opt("token") instanceof String token) || !validToken(token)
                || !(reply.opt("name") instanceof String name) || name.isBlank() || name.length() > 1024
                || !(reply.opt("when") instanceof String when) || when.length() > 4096
                || !(reply.opt("state") instanceof String state) || !STATES.contains(state)) return null;
        return new Offer(routine, token, name, when, state);
    }

    static AlertDialog review(Activity activity, HermeshUi ui, Offer offer, String assistant, String computer,
                              BooleanSupplier current, Runnable confirm) {
        if (!current.getAsBoolean()) return null;
        String name = HerWorkspacePanel.safeRoutineName(offer.name);
        String schedule = HerWorkspacePanel.safeRoutineName(offer.when);
        String detail = ui.t("Task: " + name + "\nAssistant: " + assistant + "\nComputer: " + computer,
                "任务：" + name + "\n助手：" + assistant + "\n电脑：" + computer);
        if (!schedule.isEmpty()) detail += ui.t("\nSchedule: ", "\n定时计划：") + schedule;
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(ui.t("Delete this scheduled task?", "删除此定时任务？"))
                .setMessage(detail + ui.t("\n\nIt won’t run again. Previous runs stay in its history.",
                        "\n\n此任务不会再运行，已有运行记录会保留。"))
                .setNegativeButton(android.R.string.cancel, null).setPositiveButton(ui.t("Delete task", "删除任务"), null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(ui.color(HermeshUi.RED));
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            if (current.getAsBoolean()) confirm.run();
            dialog.dismiss();
        });
        return dialog;
    }
}
