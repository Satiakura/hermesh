package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Routes the bare composer command through the existing rewind review. */
final class SessionRewindCommand {
    record State(SessionMessageRewind.Scope scope, JSONObject projection, boolean canRestoreDraft) {}

    private record Turn(long ordinal, SessionMessageRewind.Target target, JSONObject item, String draft) {
        String label(HermeshUi ui) {
            String text = draft.strip().split("\\R", 2)[0];
            int points = text.codePointCount(0, text.length());
            if (points > 120) text = text.substring(0, text.offsetByCodePoints(0, 120)) + "…";
            if (text.isEmpty()) text = ui.t("Message with attachments or quotes", "带附件或引用的消息");
            return String.format(Locale.getDefault(), "#%d  %s", ordinal, text);
        }
    }

    private final Activity activity;
    private final HermeshUi ui;
    private final Supplier<State> current;
    private final BiConsumer<JSONObject, JSONObject> review;
    private final Consumer<String> notice;
    private AlertDialog picker;

    SessionRewindCommand(Activity activity, HermeshUi ui, Supplier<State> current,
                         BiConsumer<JSONObject, JSONObject> review, Consumer<String> notice) {
        this.activity = activity;
        this.ui = ui;
        this.current = current;
        this.review = review;
        this.notice = notice;
    }

    static boolean matches(String text, boolean attachments, JSONArray quotes) {
        return !attachments && quotes.length() == 0 && "/rewind".equals(text.strip());
    }

    boolean handle(EditText composer, boolean attachments, JSONArray quotes) {
        String command = composer.getText().toString();
        if (!matches(command, attachments, quotes)) return false;
        if (picker != null) return true;
        State state = current.get();
        List<Turn> options = turns(state);
        if (options.isEmpty()) {
            notice.accept(ui.t("No message is available to rewind in this conversation.",
                    "当前会话没有可回退的消息。"));
            return true;
        }
        if (options.size() == 1) {
            choose(composer, command, state.scope(), options.get(0));
            return true;
        }
        String[] labels = options.stream().map(turn -> turn.label(ui)).toArray(String[]::new);
        int[] selected = {0};
        AlertDialog shown = new AlertDialog.Builder(activity)
                .setTitle(ui.t("Choose Message", "选择消息"))
                .setSingleChoiceItems(labels, 0, (dialog, row) -> selected[0] = row)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(ui.t("Review", "审核"), (dialog, ignored) -> {
                    if (picker == dialog) choose(composer, command, state.scope(), options.get(selected[0]));
                })
                .create();
        picker = shown;
        shown.setOnDismissListener(dialog -> { if (picker == shown) picker = null; });
        shown.show();
        return true;
    }

    void dismiss() {
        AlertDialog shown = picker;
        picker = null;
        if (shown != null) shown.dismiss();
    }

    private void choose(EditText composer, String command, SessionMessageRewind.Scope scope, Turn selected) {
        State now = current.get();
        if (!composer.isAttachedToWindow() || !command.equals(composer.getText().toString())
                || now == null || !scope.equals(now.scope())) return;
        for (Turn row : turns(now)) {
            if (row.ordinal() != selected.ordinal() || !row.target().equals(selected.target())
                    || !row.draft().equals(selected.draft())) continue;
            // Clearing the command makes the usual empty-draft gate apply to conversation rewind.
            composer.setText("");
            composer.clearFocus();
            InputMethodManager keyboard = activity.getSystemService(InputMethodManager.class);
            if (keyboard != null) keyboard.hideSoftInputFromWindow(composer.getWindowToken(), 0);
            review.accept(now.projection().optJSONObject("session"), row.item());
            return;
        }
        notice.accept(ui.t("The selected turn changed. Open the review again.", "所选轮次已更改，请重新打开审核。"));
    }

    private static List<Turn> turns(State state) {
        if (state == null || !state.projection().optBoolean("liveProgress")) return List.of();
        JSONObject session = state.projection().optJSONObject("session");
        if (session == null || !state.scope().machineId().equals(session.opt("machineId"))
                || !state.scope().sessionId().equals(session.opt("sessionId"))) return List.of();
        JSONArray items = state.projection().optJSONArray("items"), runs = state.projection().optJSONArray("checklistRuns");
        if (items == null || runs == null) return List.of();
        var prompts = new HashMap<String, JSONObject>();
        var ambiguous = new HashSet<String>();
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (!SessionForkFromMessage.messageCandidate(item) || !state.scope().sessionId().equals(item.opt("sessionId"))) continue;
            String run = item.optString("runId");
            if (prompts.putIfAbsent(run, item) != null) ambiguous.add(run);
        }
        var candidates = new ArrayList<Turn>();
        var repeatedOrdinals = new HashSet<Long>();
        var ordinals = new HashSet<Long>();
        var seenRuns = new HashSet<String>();
        for (int i = 0; i < runs.length(); i++) {
            JSONObject run = runs.optJSONObject(i);
            if (run == null) continue;
            String id = run.optString("runId");
            Object order = run.opt("ordinal");
            long ordinal = order instanceof Integer || order instanceof Long ? ((Number) order).longValue() : 0;
            if (!seenRuns.add(id)) ambiguous.add(id);
            if (ordinal > 0 && !ordinals.add(ordinal)) repeatedOrdinals.add(ordinal);
            if (ordinal <= 0 || !"ACTOR_KIND_OWNER".equals(run.opt("authorKind"))
                    || !retainedStatus(session, run, id)) continue;
            JSONObject prompt = prompts.get(id);
            SessionMessageRewind.Target target = SessionMessageRewind.target(session, prompt);
            if (!state.scope().matches(target)) continue;
            boolean restoreDraft = state.canRestoreDraft();
            if (SessionMessageRewind.mayRestoreFiles(session, prompt)
                    || restoreDraft && SessionMessageRewind.eligible(session, prompt)
                    || SessionMessageRewind.mayStopBeforeRewind(session, prompt, restoreDraft)) {
                candidates.add(new Turn(ordinal, target, prompt, prompt.optString("text")));
            }
        }
        candidates.removeIf(turn -> ambiguous.contains(turn.target().runId()) || repeatedOrdinals.contains(turn.ordinal()));
        candidates.sort(Comparator.comparingLong(Turn::ordinal).reversed());
        return candidates;
    }

    private static boolean retainedStatus(JSONObject session, JSONObject run, String id) {
        return switch (run.optString("status")) {
            case "RUN_STATUS_COMPLETED", "RUN_STATUS_INTERRUPTED", "RUN_STATUS_FAILED" -> true;
            case "RUN_STATUS_RUNNING" -> id.equals(session.opt("activeRunId"));
            default -> false;
        };
    }
}
