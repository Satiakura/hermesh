package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Typeface;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Background activity already reported by the current coding session. */
final class SessionBackgroundTasks {
    private static final int MAX_ROWS = 75;
    private static final int MAX_OUTPUT = 24_000;
    private static final String RUNNING = "BACKGROUND_TASK_STATUS_RUNNING";
    private static final String SINGLE = "BACKGROUND_TASK_STOP_SCOPE_SINGLE";
    private static final Pattern TERMINAL = Pattern.compile(
            "\\x1b(?:\\[[0-?]*[ -/]*[@-~]|\\][^\\x07\\x1b]*(?:\\x07|\\x1b\\\\)|[@-_])"
                    + "|[\\p{Cc}&&[^\\n\\t]]|[\\u202a-\\u202e\\u2066-\\u2069]");

    private record Target(String owner, String device, String machine, String session) {}
    private record Card(String id, String title, String state, boolean running) {}
    private record Task(Card card, String summary, String output, String started, String ended, String updated, StopTarget stop) {}
    private enum StopState { REQUESTING, REQUESTED, UNCONFIRMED }

    record StopTarget(String owner, String device, String machine, String session, String task,
                      String run, String item, String startedAt) {
        boolean matchesRunning(JSONObject row) {
            return row != null && RUNNING.equals(row.optString("status")) && SINGLE.equals(row.optString("stopScope"))
                    && session.equals(row.optString("sessionId")) && task.equals(row.optString("taskId"))
                    && run.equals(row.optString("runId")) && item.equals(row.optString("itemId"))
                    && startedAt.equals(row.optString("startedAt"));
        }

        boolean matchesEcho(JSONObject echo) {
            return echo != null && machine.equals(echo.optString("machineId")) && session.equals(echo.optString("sessionId"))
                    && task.equals(echo.optString("taskId")) && run.equals(echo.optString("runId"))
                    && item.equals(echo.optString("itemId")) && startedAt.equals(echo.optString("startedAt"));
        }

        boolean acknowledges(String provider, JSONObject reply) {
            if (reply == null || !Boolean.TRUE.equals(reply.opt("stopRequested"))) return false;
            JSONObject echo = reply.optJSONObject("target");
            return matchesEcho(echo) && !provider.isEmpty() && provider.equals(echo.optString("providerSessionId"));
        }
    }

    interface StopRpc {
        // An empty provider is a read-only check. A stop must use the exact checked provider.
        void request(StopTarget target, String provider, BiConsumer<JSONObject, String> completion);
    }

    private final Activity activity;
    private final HermeshUi ui;
    private final Predicate<StopTarget> mayStop;
    private final StopRpc stopRpc;
    private Target target;
    private JSONObject sourceProjection;
    private Target sourceTarget;
    private Map<String, Task> tasks = Map.of();
    private List<Card> shownCards = List.of();
    private AlertDialog dialog;
    private AlertDialog stopConfirmation;
    private ScrollView scroll;
    private LinearLayout body;
    private String selected;
    private SessionWakeLinks.Entry followedWake;
    private StopTarget probe;
    private String checkedProvider = "";
    private final Map<StopTarget, StopState> stopRequests = new LinkedHashMap<>();

    SessionBackgroundTasks(Activity activity, HermeshUi ui, Predicate<StopTarget> mayStop, StopRpc stopRpc) {
        this.activity = activity;
        this.ui = ui;
        this.mayStop = mayStop;
        this.stopRpc = stopRpc;
    }

    void update(String owner, String device, JSONObject session, JSONObject projection) {
        Target next = matchingTarget(owner, device, session, projection);
        if (next != null && projection == sourceProjection && !next.equals(sourceTarget)) next = null;
        if (!Objects.equals(target, next)) {
            dismiss();
            stopRequests.clear();
        }
        if (next != null && next.equals(target) && projection == sourceProjection) return;
        target = next;
        Task previous = tasks.get(selected == null ? "" : selected);
        if (next != null) {
            sourceTarget = next;
            sourceProjection = projection;
        } else if (projection == null) {
            sourceTarget = null;
            sourceProjection = null;
        }
        tasks = next == null ? Map.of() : taskRows(projection.optJSONArray("backgroundTasks"), next);
        stopRequests.keySet().removeIf(request -> !isRunning(request));
        if (tasks.isEmpty() || followedWake != null && !isCurrentWake(followedWake)) {
            dismiss();
        } else if (dialog != null) {
            Task current = tasks.get(selected == null ? "" : selected);
            if (selected != null && current == null) {
                selected = null;
                render(false);
            } else if (selected == null ? !shownCards.equals(cards()) : !Objects.equals(previous, current)) {
                render(true);
            } else refreshActions();
        }
    }

    boolean available() {
        return target != null && !tasks.isEmpty();
    }

    void show() {
        show(null, null);
    }

    void showWake(String owner, String device, SessionWakeLinks.Entry wake) {
        if (target == null || wake == null || wake.task() == null || !target.owner().equals(owner)
                || !target.device().equals(device) || !isCurrentWake(wake)) return;
        show(wake.task().taskId(), wake);
    }

    private boolean isCurrentWake(SessionWakeLinks.Entry wake) {
        return tasks.containsKey(wake.task().taskId()) && wake.equals(
                SessionWakeLinks.read(target.machine(), target.session(), sourceProjection).get(wake.runId()));
    }

    private void show(String firstTask, SessionWakeLinks.Entry wake) {
        if (!available() || dialog != null || activity.isFinishing() || activity.isDestroyed()) return;
        selected = firstTask;
        followedWake = wake;
        body = ui.column();
        ui.pad(body, 20, 7, 20, 12);
        scroll = ui.scroll(body);
        AlertDialog open = new AlertDialog.Builder(activity)
                .setTitle(t("Background tasks", "后台任务"))
                .setView(scroll)
                .setNegativeButton(t("Back to tasks", "返回任务列表"), null)
                .setPositiveButton(t("Done", "完成"), null).create();
        dialog = open;
        open.setOnDismissListener(d -> { if (dialog == open) clearDialog(); });
        open.show();
        open.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v -> {
            if (dialog != open) return;
            selected = null;
            followedWake = null;
            render(false);
        });
        render(false);
    }

    void dismiss() {
        AlertDialog open = dialog;
        clearDialog();
        if (open != null) open.dismiss();
    }

    private void clearDialog() {
        dialog = null;
        body = null;
        scroll = null;
        selected = null;
        followedWake = null;
        shownCards = List.of();
        resetStopProbe();
    }

    private void render(boolean preserveScroll) {
        AlertDialog open = dialog;
        ScrollView currentScroll = scroll;
        int y = preserveScroll ? currentScroll.getScrollY() : 0;
        body.removeAllViews();
        boolean showingDetail = selected != null;
        open.setTitle(showingDetail ? t("Task details", "任务详情") : t("Background tasks", "后台任务"));
        open.getButton(AlertDialog.BUTTON_NEGATIVE).setVisibility(showingDetail ? View.VISIBLE : View.GONE);
        if (showingDetail) {
            renderDetail(tasks.get(selected));
        } else {
            renderList(open, target);
        }
        currentScroll.post(() -> { if (scroll == currentScroll) currentScroll.scrollTo(0, y); });
        checkStop();
    }

    private void renderList(AlertDialog open, Target scope) {
        shownCards = cards();
        Boolean lastRunning = null;
        for (Card card : shownCards) {
            if (lastRunning == null || lastRunning != card.running()) {
                ui.add(body, ui.title(card.running() ? t("Running", "运行中") : t("Recent", "最近任务"), 15), MATCH, WRAP);
                ui.space(body, 6);
                lastRunning = card.running();
            }
            TextView row = ui.action(card.title(), false, () -> {
                if (dialog != open || !scope.equals(target) || !tasks.containsKey(card.id())) return;
                selected = card.id();
                render(false);
            });
            row.setContentDescription(card.title() + " · " + card.state());
            ui.limit(row, 2);
            ui.add(body, row, MATCH, WRAP);
            ui.add(body, ui.text(card.state(), 12, MUTED, false), MATCH, WRAP);
            ui.space(body, 10);
        }
        if (tasks.size() > shownCards.size()) line(t("Showing the most recent tasks.", "仅显示较新的任务。"));
    }

    private void renderDetail(Task task) {
        ui.add(body, ui.title(task.card().title(), 19), MATCH, WRAP);
        line(task.card().state());
        renderStop(task.stop());
        String started = date(task.started());
        if (!started.isEmpty()) line(t("Started: ", "开始：") + started);
        String ended = date(task.ended());
        if (!ended.isEmpty()) line(t("Finished: ", "结束：") + ended);
        if (!task.summary().isEmpty()) line(task.summary());
        ui.space(body, 10);
        ui.add(body, ui.title(t("Recent output", "最近输出"), 15), MATCH, WRAP);
        ui.space(body, 6);
        if (task.output().length() > MAX_OUTPUT) line(t("Earlier output is omitted.", "更早的输出已省略。"));
        String log = text(task.output(), MAX_OUTPUT, true);
        if (log.isBlank()) {
            line(t("No output recorded.", "没有输出记录。"));
        } else {
            TextView literal = ui.text(log, 13, INK, false);
            literal.setTypeface(Typeface.MONOSPACE);
            literal.setTextIsSelectable(true);
            ui.add(body, literal, MATCH, WRAP);
        }
    }

    void refreshActions() {
        if (dialog != null && selected != null && !Objects.equals(probe, eligibleStop())) render(true);
    }

    private StopTarget eligibleStop() {
        Task task = selected == null ? null : tasks.get(selected);
        StopTarget stop = task == null ? null : task.stop();
        return stop != null && mayStop.test(stop) ? stop : null;
    }

    private boolean isRunning(StopTarget stop) {
        Task task = tasks.get(stop.task());
        return task != null && stop.equals(task.stop());
    }

    private void resetStopProbe() {
        probe = null;
        checkedProvider = "";
        AlertDialog old = stopConfirmation;
        stopConfirmation = null;
        if (old != null) old.dismiss();
    }

    private void checkStop() {
        StopTarget candidate = eligibleStop();
        if (Objects.equals(probe, candidate)) return;
        resetStopProbe();
        probe = candidate;
        if (candidate == null || stopRequests.containsKey(candidate)) return;
        stopRpc.request(candidate, "", (reply, failure) -> {
            if (probe != candidate || !candidate.equals(eligibleStop()) || failure != null
                    || !candidate.matchesEcho(reply)) return;
            String provider = reply.optString("providerSessionId");
            if (provider.isBlank()) return;
            checkedProvider = provider;
            render(true);
        });
    }

    private void renderStop(StopTarget stop) {
        if (stop == null) return;
        StopState state = stopRequests.get(stop);
        if (state != null) {
            line(switch (state) {
                case REQUESTING -> t("Requesting stop…", "正在请求停止…");
                case REQUESTED -> t("Stop requested. Waiting for the machine to report the result.", "停止请求已发送，正在等待机器报告结果。");
                case UNCONFIRMED -> t("Could not confirm the stop request.", "无法确认停止请求。");
            });
        } else if (stop.equals(probe) && stop.equals(eligibleStop()) && !checkedProvider.isEmpty()) {
            TextView action = ui.action(t("Stop task", "停止任务"), false, () -> confirmStop(stop));
            action.setTextColor(ui.color(RED));
            ui.add(body, action, MATCH, WRAP);
            ui.space(body, 6);
        }
    }

    private void confirmStop(StopTarget stop) {
        String provider = checkedProvider;
        if (stopConfirmation != null || provider.isEmpty() || !stop.equals(eligibleStop()) || stopRequests.containsKey(stop)) return;
        AlertDialog confirmation = new AlertDialog.Builder(activity)
                .setTitle(t("Stop this background task?", "停止这个后台任务？"))
                .setMessage(t("Only the selected task will receive the stop request.", "停止请求只会发送给选中的任务。"))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Stop task", "停止任务"), (closed, which) -> {
                    if (stopConfirmation != closed || !provider.equals(checkedProvider)
                            || !stop.equals(eligibleStop()) || stopRequests.containsKey(stop)) return;
                    stopConfirmation = null;
                    stopRequests.put(stop, StopState.REQUESTING);
                    render(true);
                    stopRpc.request(stop, provider, (reply, failure) -> {
                        if (!isRunning(stop) || stopRequests.get(stop) != StopState.REQUESTING) return;
                        stopRequests.put(stop, failure == null && stop.acknowledges(provider, reply)
                                ? StopState.REQUESTED : StopState.UNCONFIRMED);
                        if (dialog != null && stop.task().equals(selected)) render(true);
                    });
                }).create();
        stopConfirmation = confirmation;
        confirmation.setOnDismissListener(ignored -> { if (stopConfirmation == confirmation) stopConfirmation = null; });
        confirmation.show();
    }

    private void line(String message) {
        ui.add(body, ui.text(message, 13, MUTED, false), MATCH, WRAP);
        ui.space(body, 4);
    }

    private List<Card> cards() {
        return tasks.values().stream()
                .sorted(Comparator.comparing((Task task) -> !task.card().running())
                        .thenComparing(Task::updated, Comparator.reverseOrder()))
                .limit(MAX_ROWS).map(Task::card).collect(Collectors.toList());
    }

    private Map<String, Task> taskRows(JSONArray entries, Target scope) {
        Map<String, Task> rows = new LinkedHashMap<>();
        for (int i = 0; entries != null && i < entries.length(); i++) {
            JSONObject row = entries.optJSONObject(i);
            if (row == null || !scope.session().equals(row.optString("sessionId"))) continue;
            String id = row.optString("taskId");
            if (id.isBlank() || id.length() > 512) continue;
            String kind = switch (row.optString("kind")) {
                case "BACKGROUND_TASK_KIND_COMMAND" -> t("Command", "命令");
                case "BACKGROUND_TASK_KIND_SUBAGENT" -> t("Subagent", "子智能体");
                case "BACKGROUND_TASK_KIND_SCHEDULE" -> t("Schedule", "定时任务");
                case "BACKGROUND_TASK_KIND_DAEMON" -> t("Service", "服务");
                default -> t("Task", "任务");
            };
            String status = row.optString("status");
            String state = switch (status) {
                case RUNNING -> t("Running", "运行中");
                case "BACKGROUND_TASK_STATUS_COMPLETED" -> t("Completed", "已完成");
                case "BACKGROUND_TASK_STATUS_FAILED" -> row.has("exitCode")
                        ? t("Failed (exit ", "失败（退出码 ") + row.optInt("exitCode") + t(")", "）")
                        : t("Failed", "失败");
                case "BACKGROUND_TASK_STATUS_STOPPED" -> t("Stopped", "已停止");
                default -> t("Unknown status", "状态未知");
            };
            String rawTitle = row.optString("title");
            String title = rawTitle.equals(row.optString("command"))
                    ? "" : text(rawTitle, 160, false).strip().replace('\n', ' ').replace('\t', ' ');
            String summary = text(row.optString("summary"), 1000, false).strip();
            boolean running = RUNNING.equals(status);
            Card card = new Card(id, title.isEmpty() ? kind : title, kind + " · " + state, running);
            String updated = row.optString("updatedAt");
            String started = row.optString("startedAt"), run = row.optString("runId"), item = row.optString("itemId");
            StopTarget stop = running && SINGLE.equals(row.optString("stopScope")) && !run.isBlank() && !item.isBlank()
                    && !started.isBlank() ? new StopTarget(scope.owner(), scope.device(), scope.machine(),
                    scope.session(), id, run, item, started) : null;
            rows.put(id, new Task(card, summary, row.optString("outputTail"), started,
                    running ? "" : row.optString("completedAt", updated), updated, stop));
        }
        return rows;
    }

    private static Target matchingTarget(String owner, String device, JSONObject session, JSONObject projection) {
        if (owner == null || owner.isBlank() || device == null || device.isBlank() || session == null || projection == null) return null;
        JSONObject projected = projection.optJSONObject("session");
        if (projected == null || !SessionModelSettings.matchesTarget(session, projected)
                || isHer(session) || isHer(projected)) return null;
        return new Target(owner, device, session.optString("machineId"), session.optString("sessionId"));
    }

    private static boolean isHer(JSONObject session) {
        JSONObject selection = session.optJSONObject("modelSelection");
        return "her".equals(session.optString("agent"))
                || selection != null && "her".equals(selection.optString("instanceId"));
    }

    private String date(String value) {
        if (value.isEmpty()) return "";
        try {
            return DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM)
                    .withLocale(activity.getResources().getConfiguration().getLocales().get(0))
                    .withZone(ZoneId.systemDefault()).format(Instant.parse(value));
        } catch (RuntimeException invalid) {
            return "";
        }
    }

    private static String text(String value, int max, boolean tail) {
        int start = tail ? Math.max(0, value.length() - max) : 0;
        int end = Math.min(value.length(), start + max);
        if (start < end && Character.isLowSurrogate(value.charAt(start))) start++;
        if (start < end && Character.isHighSurrogate(value.charAt(end - 1))) end--;
        return TERMINAL.matcher(value.substring(start, end).replace("\r\n", "\n")).replaceAll("");
    }

    private String t(String en, String zh) { return ui.t(en, zh); }
}
