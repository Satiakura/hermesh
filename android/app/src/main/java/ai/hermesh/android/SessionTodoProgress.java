package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;

import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** The latest checklist reported for the selected live coding turn. */
final class SessionTodoProgress {
    private static final int MAX_STEPS = 100;

    private enum Status { PENDING, RUNNING, COMPLETED, SKIPPED, FAILED }
    private record Step(String text, Status status) {}
    private record Progress(String run, List<Step> steps, String focus, boolean truncated) {}
    private record Run(String id, long ordinal, boolean system) {}
    private record Chain(String latest, Set<String> runIds) {}

    private final HermeshUi ui;
    private final LinearLayout view, rows;
    private final TextView heading, focus;
    private final ScrollView scroller;
    private Progress shown;
    private int highlighted = -1;

    SessionTodoProgress(HermeshUi ui) {
        this.ui = ui;
        view = ui.column();
        ui.pad(view, 16, 4, 16, 4);
        heading = ui.title("", 13);
        ui.add(view, heading, MATCH, WRAP);
        rows = ui.column();
        scroller = new ScrollView(view.getContext()) {
            @Override protected void onMeasure(int width, int height) {
                int limit = ui.dp(156);
                if (MeasureSpec.getMode(height) != MeasureSpec.UNSPECIFIED) limit = Math.min(limit, MeasureSpec.getSize(height));
                super.onMeasure(width, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST));
            }
        };
        scroller.addView(rows, new ScrollView.LayoutParams(MATCH, WRAP));
        ui.add(view, scroller, MATCH, WRAP);
        focus = ui.text("", 13, MUTED, false);
        ui.limit(focus, 2);
        ui.add(view, focus, MATCH, WRAP);
        view.setVisibility(View.GONE);
    }

    View view() { return view; }

    void update(String machine, String session, JSONObject projection, boolean live) {
        Progress next = progress(machine, session, projection, live);
        if (Objects.equals(shown, next)) return;
        Progress previous = shown;
        shown = next;
        rows.removeAllViews();
        if (next == null) {
            view.setVisibility(View.GONE);
            heading.setText("");
            focus.setText("");
            highlighted = -1;
            return;
        }
        view.setVisibility(View.VISIBLE);
        heading.setText(ui.t("Current turn checklist", "当前轮次清单"));
        List<Step> steps = next.steps();
        int firstWorking = -1, firstPending = -1;
        for (int i = 0; i < steps.size(); i++) {
            if (working(steps.get(i))) { firstWorking = i; break; }
            if (firstPending == -1 && steps.get(i).status() == Status.PENDING) firstPending = i;
        }
        int active = firstWorking >= 0 ? firstWorking : firstPending;
        boolean repeated = false;
        for (int i = 0; i < steps.size(); i++) {
            Step step = steps.get(i);
            boolean emphasized = working(step) || i == active;
            if (emphasized && step.text().equals(next.focus())) repeated = true;
            boolean parallel = step.status() == Status.RUNNING && (i > 0 && steps.get(i - 1).status() == Status.RUNNING
                    || i + 1 < steps.size() && steps.get(i + 1).status() == Status.RUNNING);
            addStep(step, i + 1, next.truncated() ? "" : "/" + steps.size(), emphasized, parallel);
        }
        if (next.truncated()) ui.add(rows, ui.text(ui.t("More steps omitted", "已省略更多步骤"), 12, MUTED, false), MATCH, WRAP);
        focus.setText(next.focus());
        focus.setVisibility(next.focus().isEmpty() || repeated ? View.GONE : View.VISIBLE);
        if (active != highlighted || previous == null || !next.run().equals(previous.run())) {
            View activeRow = rows.getChildAt(active);
            scroller.post(() -> {
                if (shown != next) return;
                int top = activeRow.getTop(), bottom = activeRow.getBottom(), offset = scroller.getScrollY();
                if (top < offset) scroller.scrollTo(0, top);
                else if (bottom > offset + scroller.getHeight()) scroller.scrollTo(0, bottom - scroller.getHeight());
            });
        }
        highlighted = active;
    }

    private void addStep(Step step, int number, String total, boolean emphasized, boolean parallel) {
        LinearLayout row = ui.row();
        ui.pad(row, 0, 4, 0, 4);
        int ink = step.status() == Status.FAILED ? RED : emphasized ? BLUE_INK : MUTED;
        String glyph = switch (step.status()) {
            case COMPLETED -> "✓";
            case SKIPPED -> "–";
            case RUNNING -> "●";
            case FAILED -> "!";
            case PENDING -> "○";
        };
        TextView mark = ui.text(glyph, 13, ink, emphasized);
        TextView text = ui.text(step.text() + (emphasized ? "  ·  " + number + total : ""), 13,
                emphasized ? INK : MUTED, emphasized);
        mark.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        text.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        ui.add(row, mark, 20, WRAP);
        ui.flex(row, text);
        String state = switch (step.status()) {
            case COMPLETED -> ui.t("Completed", "已完成");
            case SKIPPED -> ui.t("Skipped", "已跳过");
            case RUNNING -> ui.t("In progress", "进行中");
            case FAILED -> ui.t("Failed", "失败");
            case PENDING -> ui.t("Pending", "待处理");
        };
        row.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        row.setScreenReaderFocusable(true);
        row.setContentDescription(ui.t("Step ", "步骤 ") + number + total + " · " + state
                + (parallel ? ui.t(" · Parallel", " · 并行") : "") + " · " + step.text());
        ui.add(rows, row, MATCH, WRAP);
    }

    private static boolean working(Step step) {
        return step.status() == Status.RUNNING || step.status() == Status.FAILED;
    }

    private static Progress progress(String machine, String session, JSONObject projection, boolean live) {
        if (!live || machine.isEmpty() || session.isEmpty() || projection == null) return null;
        JSONObject target = projection.optJSONObject("session");
        if (target == null || !machine.equals(target.optString("machineId")) || !session.equals(target.optString("sessionId"))
                || target.optBoolean("offlineQueued")) return null;
        JSONObject selection = target.optJSONObject("modelSelection");
        if ("her".equals(target.optString("agent")) || selection != null && "her".equals(selection.optString("instanceId"))) return null;
        boolean idle = "SESSION_STATUS_IDLE".equals(target.optString("status"));
        switch (target.optString("status")) {
            case "SESSION_STATUS_PREPARING", "SESSION_STATUS_RUNNING", "SESSION_STATUS_WAITING_INPUT", "SESSION_STATUS_IDLE" -> { }
            default -> { return null; }
        }
        String active = target.optString("activeRunId");
        if (active.isEmpty() && !idle) return null;
        JSONObject progress = target.optJSONObject("progress");
        Chain chain = chain(active, projection.optJSONArray("checklistRuns"), progress == null ? 0 : progress.optLong("turnCount"));
        if (chain == null || idle && !waitingOnTask(projection.optJSONArray("backgroundTasks"), session, chain)) return null;
        JSONArray items = projection.optJSONArray("items");
        String latestFocus = null;
        // Android's Conversation snapshot already orders items by sequence.
        for (int i = items == null ? -1 : items.length() - 1; i >= 0; i--) {
            JSONObject item = items.optJSONObject(i);
            if (item == null || !session.equals(item.optString("sessionId")) || !chain.runIds().contains(item.optString("runId"))
                    || !"TURN_ITEM_KIND_TODO_LIST".equals(item.optString("kind"))) continue;
            if (latestFocus == null) latestFocus = label(item);
            JSONArray steps = item.optJSONArray("todoSteps");
            if (steps != null && steps.length() > 0) return parse(chain.latest(), steps, latestFocus);
        }
        return null;
    }

    private static Chain chain(String active, JSONArray compact, long turnCount) {
        Map<Long, Run> runs = new HashMap<>();
        Set<Long> ambiguous = new HashSet<>();
        Run latest = null, selected = null;
        for (int i = 0; compact != null && i < compact.length(); i++) {
            JSONObject row = compact.optJSONObject(i);
            if (row == null) continue;
            String id = row.optString("runId"), status = row.optString("status");
            long ordinal = row.optLong("ordinal");
            if (id.isEmpty() || ordinal <= 0 || status.isEmpty() || "RUN_STATUS_QUEUED".equals(status)
                    || "RUN_STATUS_ROLLED_BACK".equals(status) || "RUN_STATUS_CANCELLED".equals(status)) {
                if (!active.isEmpty() && active.equals(id)) return null;
                continue;
            }
            Run run = new Run(id, ordinal, "ACTOR_KIND_SYSTEM".equals(row.optString("authorKind")));
            Run prior = runs.put(ordinal, run);
            if (prior != null && !prior.equals(run)) ambiguous.add(ordinal);
            if (latest == null || latest.ordinal() < ordinal) latest = run;
            if (active.equals(id)) selected = run;
        }
        if (active.isEmpty()) {
            if (latest == null || ambiguous.contains(latest.ordinal()) || turnCount > 0 && latest.ordinal() != turnCount) return null;
            selected = latest;
        } else if (selected == null || ambiguous.contains(selected.ordinal())) {
            // Old compact snapshots may not carry the run ancestry. Keep the exact live run only.
            return new Chain(active, Set.of(active));
        }
        Set<String> ids = new HashSet<>();
        for (Run run = selected; run != null; run = runs.get(run.ordinal() - 1)) {
            if (ambiguous.contains(run.ordinal())) break;
            ids.add(run.id());
            if (!run.system()) break;
        }
        return new Chain(selected.id(), ids);
    }

    static Set<String> exactTurnChain(String active, JSONArray compact) {
        Chain chain = active.isEmpty() ? null : chain(active, compact, 0);
        return chain == null ? Set.of() : chain.runIds();
    }

    private static boolean waitingOnTask(JSONArray tasks, String session, Chain chain) {
        for (int i = 0; tasks != null && i < tasks.length(); i++) {
            JSONObject row = tasks.optJSONObject(i);
            if (row != null && session.equals(row.optString("sessionId")) && chain.runIds().contains(row.optString("runId"))
                    && Boolean.TRUE.equals(row.opt("awaited")) && "BACKGROUND_TASK_STATUS_RUNNING".equals(row.optString("status"))) return true;
        }
        return false;
    }

    private static Progress parse(String run, JSONArray raw, String focus) {
        List<Step> steps = new ArrayList<>();
        boolean unsettled = false;
        for (int i = 0; i < Math.min(raw.length(), MAX_STEPS); i++) {
            JSONObject step = raw.optJSONObject(i);
            if (step == null) continue;
            String text = label(step);
            if (text.isEmpty()) continue;
            Status status = switch (step.optString("status").trim().toLowerCase(Locale.ROOT)) {
                case "completed", "complete", "done" -> Status.COMPLETED;
                case "in_progress", "inprogress", "active", "running" -> Status.RUNNING;
                case "skipped", "cancelled", "canceled" -> Status.SKIPPED;
                case "failed", "error" -> Status.FAILED;
                default -> Status.PENDING;
            };
            unsettled |= status != Status.COMPLETED && status != Status.SKIPPED;
            steps.add(new Step(text, status));
        }
        return unsettled ? new Progress(run, List.copyOf(steps), focus, raw.length() > MAX_STEPS) : null;
    }

    private static String label(JSONObject source) {
        if (!(source.opt("text") instanceof String raw)) return "";
        String value = raw.substring(0, Math.min(400, raw.length())).trim().replace('\n', ' ').replace('\r', ' ');
        return value.isEmpty() || !Character.isHighSurrogate(value.charAt(value.length() - 1))
                ? value : value.substring(0, value.length() - 1);
    }
}
