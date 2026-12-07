package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.text.NumberFormat;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/** Live workspace counts from the mobile core's work replica, independent of session paging. */
final class WorkOverview implements AutoCloseable {
    private static final String QUERY = "/hermesh.local.v1.LocalService/QueryWork";
    private static final int[] DAYS = {1, 7, 30};
    private static final int LOW_PERCENT = 20;
    private static final int KEPT = 16;
    private enum Tab { LIVE, USAGE, LIMITS }
    private final Activity activity;
    private final HermeshUi ui;
    private final Runnable openSessions;
    private final Runnable openPairings;
    private final SharedPreferences preferences;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable load = this::load;
    private final Runnable refreshClock = this::tick;
    private final NumberFormat number;
    private final DateTimeFormatter date;
    private final DateTimeFormatter hour;
    private final DateTimeFormatter shortDateTime;
    private final WorkFlowMap flow;
    private final Map<Range, Result> cached = new LinkedHashMap<>();
    private final Map<Range, Versioned<JSONObject>> menus = new LinkedHashMap<>();
    private final Map<WorkTimeline.Window, Versioned<WorkTimeline.Timeline>> timelines = new LinkedHashMap<>();
    private LinearLayout body;
    private LinearLayout tabs;
    private LinearLayout live;
    private LinearLayout liveFlow;
    private LinearLayout work;
    private JSONObject world;
    private Range desired;
    private Range inFlight;
    private Range attempted;
    private int days;
    private Tab tab = Tab.LIVE;
    private WorkFilters.Filter filter = WorkFilters.Filter.ALL;
    private boolean closed;
    private boolean loading;
    private boolean forceExtras;
    private String owner = "";
    private String sourceVersion = "";
    private String liveVersion = "";
    private String limitsVersion = "";
    private String failure = "";
    private String timelineFailure = "";

    private record Versioned<T>(String version, T answer) {}

    WorkOverview(Activity activity, HermeshUi ui, Runnable openSessions, Runnable openPairings,
                 Consumer<JSONObject> openSession) {
        this.activity = activity;
        this.ui = ui;
        this.openSessions = openSessions;
        this.openPairings = openPairings;
        preferences = activity.getSharedPreferences("work_overview", Activity.MODE_PRIVATE);
        int preferred = preferences.getInt("days", 7);
        days = preferred == 1 || preferred == 30 ? preferred : 7;
        Locale locale = activity.getResources().getConfiguration().getLocales().get(0);
        number = NumberFormat.getIntegerInstance(locale);
        flow = new WorkFlowMap(activity, ui, this::n, openSession);
        date = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale);
        hour = DateTimeFormatter.ofPattern("HH:mm XXX", locale);
        shortDateTime = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withLocale(locale);
    }

    void render(LinearLayout container, JSONObject snapshot) {
        if (closed) return;
        JSONObject status = snapshot.optJSONObject("status");
        String nextOwner = status == null ? "" : status.optString("ownerId");
        boolean accountChanged = !owner.equals(nextOwner);
        if (accountChanged) {
            cached.clear();
            menus.clear();
            timelines.clear();
            sourceVersion = "";
            attempted = null;
            failure = timelineFailure = "";
            owner = nextOwner;
            filter = WorkFilters.Filter.ALL;
        }
        world = snapshot;
        boolean first = container != body;
        if (first) {
            body = container;
            tabs = ui.row();
            live = ui.column();
            work = ui.column();
            ui.add(body, tabs, MATCH, WRAP);
            ui.space(body, 12);
            ui.add(body, live, MATCH, WRAP);
            ui.add(body, work, MATCH, WRAP);
            liveVersion = "";
            limitsVersion = "";
            drawTabs();
            if (!main.hasCallbacks(refreshClock)) main.postDelayed(refreshClock, 60_000);
        }
        live.setVisibility(tab == Tab.LIVE ? View.VISIBLE : View.GONE);
        work.setVisibility(tab == Tab.LIVE ? View.GONE : View.VISIBLE);
        if (tab == Tab.LIMITS) {
            drawLimits();
            return;
        }
        if (tab == Tab.LIVE) updateLive(status);
        if (tab != Tab.USAGE) return;
        Range next = range(snapshot.optString("workVersion"));
        if (first || accountChanged || !next.equals(desired)) {
            desired = next;
            failure = timelineFailure = "";
            loading = true;
            drawWork();
            scheduleLoad();
        } else {
            // Machine names and relay presence can change without a new work revision.
            if (!sources().equals(sourceVersion)) drawWork();
        }
    }

    void refresh() {
        if (body == null || closed) return;
        if (tab != Tab.USAGE) {
            if (tab == Tab.LIMITS) {
                limitsVersion = "";
                drawLimits();
            }
            return;
        }
        attempted = null;
        failure = timelineFailure = "";
        Range next = range(world.optString("workVersion"));
        forceExtras = next.equals(desired);
        desired = next;
        loading = true;
        drawWork();
        scheduleLoad();
    }

    void detach() {
        body = tabs = live = liveFlow = work = null;
        world = null;
        desired = attempted = null;
        flow.detach();
        main.removeCallbacks(load);
        main.removeCallbacks(refreshClock);
    }

    @Override public void close() {
        closed = true;
        detach();
        worker.shutdownNow();
    }

    private Range range(String version) {
        ZoneId zone = ZoneId.systemDefault();
        return new Range(owner, zone, LocalDate.now(zone).minusDays(days - 1L), days, filter, version);
    }

    private void tick() {
        if (closed || body == null || world == null) return;
        render(body, world);
        main.postDelayed(refreshClock, 60_000);
    }

    private String sources() {
        return rows(world, "machines").toString() + rows(world, "clients") + connected() + desired.presentBucket();
    }

    private void drawTabs() {
        tabs.removeAllViews();
        for (Tab choice : Tab.values()) {
            if (choice != Tab.LIVE) ui.space(tabs, 6);
            String label = switch (choice) {
                case LIVE -> ui.t("Live", "实时");
                case USAGE -> ui.t("Usage", "用量");
                case LIMITS -> ui.t("Limits", "额度");
            };
            TextView button = ui.action(label, choice == tab, () -> {
                if (tab == choice) return;
                if (tab == Tab.LIVE) flow.detach();
                tab = choice;
                desired = attempted = null;
                limitsVersion = "";
                drawTabs();
                render(body, world);
            });
            ui.pad(button, 5, 8, 5, 8);
            button.setSelected(choice == tab);
            ui.flex(tabs, button);
        }
    }

    private void scheduleLoad() {
        if (body == null || inFlight != null || desired == null || desired.equals(attempted)) return;
        if (!main.hasCallbacks(load)) main.postDelayed(load, 250);
    }

    private void load() {
        if (body == null || desired == null || inFlight != null || desired.equals(attempted)) return;
        Range requested = desired;
        inFlight = attempted = requested;
        Range menuKey = requested.menuKey();
        WorkTimeline.Window timelineKey = requested.timeline();
        boolean getMenus = forceExtras || !fresh(menus.get(menuKey), requested);
        boolean getTimeline = forceExtras || !fresh(timelines.get(timelineKey), requested);
        forceExtras = false;
        worker.execute(() -> {
            Result result = null;
            JSONObject menu = null;
            WorkTimeline.Timeline timeline = null;
            String error = "";
            String weeksError = "";
            try {
                result = new Result(ask(requested.parameters()));
            } catch (Exception | LinkageError e) {
                error = e.getMessage();
                if (error == null || error.isEmpty()) error = ui.t(
                        "Could not read the work replica.", "无法读取工作统计。");
            }
            if (getMenus) try { menu = ask(menuKey.menuParameters()); }
            catch (Exception | LinkageError ignored) { /* Retain a same-range menu if it was already read. */ }
            if (getTimeline) try { timeline = WorkTimeline.read(timelineKey, ask(timelineKey.parameters())); }
            catch (Exception | LinkageError ignored) {
                weeksError = ui.t("Could not read the daily timeline.", "无法读取每日用量。");
            }
            Result value = result;
            JSONObject menuValue = menu;
            WorkTimeline.Timeline timelineValue = timeline;
            String message = error;
            String weeksMessage = weeksError;
            main.post(() -> {
                inFlight = null;
                if (closed) return;
                if (requested.owner().equals(owner)) {
                    if (value != null) remember(cached, requested.withoutVersion(), value);
                    if (menuValue != null) remember(menus, menuKey, new Versioned<>(requested.version(), menuValue));
                    if (timelineValue != null) remember(timelines, timelineKey, new Versioned<>(requested.version(), timelineValue));
                }
                if (requested.equals(desired)) {
                    loading = false;
                    failure = message;
                    timelineFailure = weeksMessage;
                    drawWork();
                }
                scheduleLoad();
            });
        });
    }

    private static boolean fresh(Versioned<?> value, Range range) {
        return value != null && value.version().equals(range.version());
    }

    private static <K, V> void remember(Map<K, V> cache, K key, V value) {
        cache.remove(key);
        cache.put(key, value);
        if (cache.size() > KEPT) cache.remove(cache.keySet().iterator().next());
    }

    private static JSONObject ask(JSONObject body) throws Exception {
        byte[] reply = NativeCore.unary(QUERY, body.toString().getBytes(StandardCharsets.UTF_8), 10_000);
        return new JSONObject(new String(reply, StandardCharsets.UTF_8));
    }

    private void updateLive(JSONObject status) {
        long waiting = 0;
        long running = 0;
        JSONArray sessions = rows(world, "sessions");
        for (int i = 0; i < sessions.length(); i++) {
            JSONObject s = sessions.optJSONObject(i);
            if (s == null) continue;
            switch (s.optString("status")) {
                case "SESSION_STATUS_WAITING_INPUT" -> waiting++;
                case "SESSION_STATUS_RUNNING", "SESSION_STATUS_PREPARING" -> running++;
            }
        }
        int pairingCount = rows(world, "pairings").length();
        int expiring = 0;
        JSONArray clients = rows(world, "clients");
        Instant deadline = Instant.now().plus(Duration.ofDays(7));
        for (int i = 0; i < clients.length(); i++) {
            JSONObject c = clients.optJSONObject(i);
            if (c == null || c.optBoolean("revoked")) continue;
            Instant expiry = timestamp(c.optString("expiresAt"));
            if (expiry != null && expiry.isBefore(deadline)) expiring++;
        }
        boolean linked = status != null && status.optBoolean("relayConnected");
        String version = waiting + ":" + running + ":" + pairingCount + ":" + expiring + ":" + linked;
        if (version.equals(liveVersion)) {
            flow.update(liveFlow, world);
            return;
        }
        liveVersion = version;
        live.removeAllViews();
        LinearLayout panel = ui.card(SURFACE, FAINT, 14);
        ui.add(panel, ui.eyebrow(linked ? ui.t("Relay connected", "中继已连接")
                : ui.t("Relay disconnected", "中继未连接"), linked ? GREEN : AMBER), MATCH, WRAP);
        ui.space(panel, 9);
        ui.add(panel, ui.title(ui.t("Workspace overview", "工作台概览"), 23), MATCH, WRAP);
        ui.space(panel, 12);
        ui.add(panel, ui.action(n(waiting) + ui.t(" waiting for you", " 项待你处理"), false, openSessions), MATCH, WRAP);
        ui.space(panel, 6);
        ui.add(panel, ui.action(n(pairingCount) + ui.t(" pairing requests", " 个配对请求"), false, openPairings), MATCH, WRAP);
        ui.space(panel, 9);
        ui.add(panel, ui.text(n(running) + ui.t(" in progress", " 项进行中")
                + "  ·  " + n(expiring) + ui.t(" grants ending soon", " 个授权即将过期"), 13, MUTED, false), MATCH, WRAP);
        ui.add(live, panel, MATCH, WRAP);
        liveFlow = ui.column();
        ui.add(live, liveFlow, MATCH, WRAP);
        flow.update(liveFlow, world);
    }

    private boolean connected() {
        JSONObject status = world == null ? null : world.optJSONObject("status");
        return status != null && status.optBoolean("relayConnected");
    }

    private void drawWork() {
        if (work == null || desired == null) return;
        sourceVersion = sources();
        work.removeAllViews();
        LinearLayout chooser = ui.row();
        for (int day : DAYS) {
            if (day != DAYS[0]) ui.space(chooser, 5);
            TextView button = ui.action(period(day), days == day, () -> {
                if (days != day) {
                    days = day;
                    preferences.edit().putInt("days", day).apply();
                    refresh();
                }
            });
            ui.pad(button, 5, 8, 5, 8);
            button.setSelected(days == day);
            ui.flex(chooser, button);
        }
        ui.add(work, chooser, MATCH, WRAP);
        ui.space(work, 12);
        LinearLayout section = ui.card(SURFACE, FAINT, 14);
        ui.add(work, section, MATCH, WRAP);
        LinearLayout header = ui.row();
        ui.flex(header, ui.title(ui.t("Work over this range", "所选时段的工作"), 19));
        ui.add(header, ui.action(ui.t("Refresh", "刷新"), false, this::refresh), WRAP, WRAP);
        ui.add(section, header, MATCH, WRAP);
        ui.space(section, 7);
        ui.add(section, ui.action(ui.t("Filter usage", "筛选用量"), false, this::chooseFilter), MATCH, WRAP);
        List<String> applied = new ArrayList<>();
        if (!filter.agent().isEmpty()) applied.add(agentName(filter.agent()));
        if (!filter.machine().isEmpty()) applied.add(placeName(filter.machine(), filter.project()));
        if (!filter.client().isEmpty()) applied.add(clientName(filter.client()));
        if (!applied.isEmpty()) {
            ui.space(section, 6);
            ui.add(section, ui.text(String.join(" · ", applied), 13, BLUE_INK, true), MATCH, WRAP);
        }
        ui.space(section, 6);
        ui.add(section, ui.text(ui.t("Time zone: ", "时区：") + desired.zone().getId(), 12, MUTED, false), MATCH, WRAP);
        Result result = cached.get(desired.withoutVersion());
        if (loading) {
            ui.space(section, 7);
            ui.add(section, ui.text(ui.t("Reading work statistics…", "正在读取工作统计…"), 13, MUTED, false), MATCH, WRAP);
        }
        if (!failure.isEmpty()) {
            ui.space(section, 7);
            ui.add(section, ui.text(failure, 13, RED, false), MATCH, WRAP);
        }
        if (result == null) return;
        ui.space(section, 12);
        metricRow(section, n(result.sessionTotal), ui.t("Sessions at work", "有活动的会话"),
                n(result.done), ui.t("Now done", "现已完成"));
        ui.space(section, 8);
        metricRow(section, n(result.turnTotal), ui.t("Completed turns", "已结束的轮次"),
                n(result.failed), ui.t("Failed turns", "失败轮次"));
        ui.space(section, 8);
        ui.add(section, ui.text(ui.t("Agent work time: ", "智能体工作时长：") + duration(result.busySeconds),
                13, MUTED, false), MATCH, WRAP);
        ui.space(section, 4);
        ui.add(section, ui.text(comparison(result.sessionTotal, result.previousSessions), 13, MUTED, false), MATCH, WRAP);
        ui.space(section, 16);
        drawChart(section, result, desired, false);
        LinearLayout usage = ui.card(SURFACE, FAINT, 14);
        ui.space(work, 10);
        ui.add(work, usage, MATCH, WRAP);
        ui.add(usage, ui.title(n(result.input + result.output) + ui.t(" tokens", " 个标记"), 19), MATCH, WRAP);
        ui.space(usage, 8);
        metricRow(usage, n(result.input), ui.t("Input", "输入"), n(result.output), ui.t("Output", "输出"));
        ui.space(usage, 8);
        ui.add(usage, ui.text(comparison(result.input + result.output, result.previousTokens), 13, MUTED, false), MATCH, WRAP);
        ui.space(usage, 12);
        drawChart(usage, result, desired, true);
        Versioned<WorkTimeline.Timeline> history = timelines.get(desired.timeline());
        if (history != null) {
            ui.space(work, 10);
            ui.add(work, WorkTimeline.view(activity, ui, history.answer(), date::format, this::n, this::duration), MATCH, WRAP);
        }
        if (!timelineFailure.isEmpty()) {
            ui.space(work, 7);
            ui.add(work, ui.text(timelineFailure, 13, AMBER, false), MATCH, WRAP);
        }
        drawSources(result);
        drawAttribution(result);
    }

    private String comparison(long current, long previous) {
        if (previous == 0) return ui.t("Previous comparable range: no activity", "此前相近时段没有活动");
        long percent = Math.round((current / (double) previous - 1) * 100);
        String change = percent > 0 ? "+" + n(percent) : n(percent);
        return change + "% " + (days == 1 ? ui.t("vs yesterday at this time", "较昨日同期")
                : ui.t("vs the previous comparable range", "较此前相近时段"));
    }

    private void chooseFilter() {
        if (desired == null) return;
        Versioned<JSONObject> menu = menus.get(desired.menuKey());
        WorkFilters.Choices counts = WorkFilters.choices(menu == null ? null : menu.answer(), filter);
        String agent = ui.t("Coding agent", "编码智能体"), place = ui.t("Machine or project", "机器或项目"),
                client = ui.t("Requested by", "请求来源");
        new AlertDialog.Builder(activity).setTitle(ui.t("Filter usage", "筛选用量"))
                .setItems(new String[]{agent, place, client, ui.t("Clear all filters", "清除全部筛选")}, (dialog, index) -> {
                    switch (index) {
                        case 0 -> chooseDimension(agent, counts.agents(), filter.agent(), WorkOverview::agentName,
                                id -> setFilter(filter.agent(id)), ui.t("All agents", "所有智能体"));
                        case 1 -> chooseDimension(place, counts.machines(), filter.machine(), this::machineName,
                                id -> chooseProject(id, counts.machines()), ui.t("Everywhere", "所有机器"));
                        case 2 -> chooseDimension(client, counts.clients(), filter.client(), this::clientName,
                                id -> setFilter(filter.client(id)), ui.t("All senders", "所有来源"));
                        default -> setFilter(WorkFilters.Filter.ALL);
                    }
                }).setNegativeButton(android.R.string.cancel, null).show();
    }

    private void chooseProject(String machine, List<WorkFilters.Choice> machines) {
        if (machine.isEmpty()) {
            setFilter(filter.place("", ""));
            return;
        }
        List<WorkFilters.Choice> projects = machines.stream().filter(choice -> choice.id().equals(machine))
                .findFirst().map(WorkFilters.Choice::projects).orElse(List.of());
        chooseDimension(machineName(machine), projects, machine.equals(filter.machine()) ? filter.project() : "",
                id -> id, id -> setFilter(filter.place(machine, id)), ui.t("All projects", "所有项目"));
    }

    private void chooseDimension(String title, List<WorkFilters.Choice> choices, String selected,
                                 java.util.function.Function<String, String> name, java.util.function.Consumer<String> choose,
                                 String all) {
        List<String> labels = new ArrayList<>();
        labels.add(all);
        int checked = selected.isEmpty() ? 0 : -1;
        for (WorkFilters.Choice choice : choices) {
            if (selected.equals(choice.id())) checked = labels.size();
            labels.add(name.apply(choice.id()) + "\n" + n(choice.sessions()) + ui.t(" sessions", " 个会话")
                    + " · " + n(choice.tokens()) + ui.t(" tokens", " 个标记"));
        }
        AlertDialog.Builder dialog = new AlertDialog.Builder(activity).setTitle(title);
        if (choices.isEmpty()) labels.set(0, all + "\n" + (loading
                ? ui.t("Reading work history…", "正在读取工作历史…")
                : ui.t("No matching entries in the available work history.", "当前工作历史没有符合条件的记录。")));
        dialog.setSingleChoiceItems(labels.toArray(new String[0]), checked, (window, index) -> {
            window.dismiss();
            choose.accept(index == 0 ? "" : choices.get(index - 1).id());
        }).setNegativeButton(android.R.string.cancel, null).show();
    }

    private void setFilter(WorkFilters.Filter choice) {
        if (choice.equals(filter) || world == null || tab != Tab.USAGE) return;
        filter = choice;
        refresh();
    }

    private void metricRow(LinearLayout parent, String left, String leftLabel, String right, String rightLabel) {
        LinearLayout row = ui.row();
        ui.flex(row, metric(left, leftLabel));
        ui.space(row, 8);
        ui.flex(row, metric(right, rightLabel));
        ui.add(parent, row, MATCH, WRAP);
    }

    private View metric(String value, String label) {
        LinearLayout metric = ui.card(BG, FAINT, 10);
        ui.add(metric, ui.text(value, 21, INK, true), MATCH, WRAP);
        ui.space(metric, 5);
        ui.add(metric, ui.text(label, 12, MUTED, false), MATCH, WRAP);
        return metric;
    }

    private void drawChart(LinearLayout panel, Result result, Range range, boolean tokens) {
        long[] buckets = result.buckets(range, tokens);
        String caption = tokens ? (range.days() == 1 ? ui.t("Tokens by hour", "每小时的标记量")
                : ui.t("Tokens by day", "每天的标记量")) : (range.days() == 1
                ? ui.t("Working sessions by hour", "每小时有活动的会话")
                : ui.t("Working sessions by day", "每天有活动的会话"));
        ui.add(panel, ui.eyebrow(caption, MUTED), MATCH, WRAP);
        ui.space(panel, 8);
        int present = range.presentBucket();
        View chart = new Bars(activity, buckets, present);
        ui.add(panel, chart, MATCH, 90);
        LinearLayout labels = ui.row();
        TextView first = ui.text(bucketLabel(range, 0), 11, MUTED, false);
        TextView last = ui.text(range.days() == 1 ? ui.t("End of day", "当天结束")
                : ui.t("Today", "今天"), 11, MUTED, false);
        last.setGravity(Gravity.END);
        ui.flex(labels, first);
        ui.flex(labels, last);
        ui.add(panel, labels, MATCH, WRAP);
        ui.space(panel, 7);
        ui.add(panel, ui.action(ui.t("Show bucket counts", "查看分时段计数"), false, () -> {
            List<String> values = new ArrayList<>();
            for (int i = 0; i < buckets.length && i <= present; i++) {
                values.add(bucketLabel(range, i) + "  ·  " + n(buckets[i])
                        + (tokens ? ui.t(" tokens", " 个标记") : ui.t(" sessions", " 个会话")));
            }
            new AlertDialog.Builder(activity).setTitle(caption)
                    .setItems(values.toArray(new String[0]), (dialog, index) -> showBucket(range, index, result))
                    .setPositiveButton(android.R.string.ok, null).show();
        }), MATCH, WRAP);
    }

    private void showBucket(Range range, int index, Result result) {
        Bucket detail = result.bucket(index);
        new AlertDialog.Builder(activity).setTitle(bucketLabel(range, index))
                .setMessage(n(detail.sessions) + ui.t(" sessions at work", " 个有活动的会话")
                        + " · " + n(detail.done) + ui.t(" now done", " 个现已完成") + "\n"
                        + n(detail.turns) + ui.t(" completed turns", " 个已结束轮次")
                        + " · " + n(detail.failed) + ui.t(" failed", " 个失败") + "\n"
                        + ui.t("Input tokens: ", "输入标记：") + n(detail.input) + "\n"
                        + ui.t("Output tokens: ", "输出标记：") + n(detail.output) + "\n"
                        + ui.t("Agent work time: ", "智能体工作时长：") + duration(detail.busySeconds))
                .setPositiveButton(android.R.string.ok, null).show();
    }

    private void drawSources(Result result) {
        JSONArray machines = rows(world, "machines");
        Map<String, JSONObject> pending = new LinkedHashMap<>();
        for (int i = 0; i < machines.length(); i++) {
            JSONObject machine = machines.optJSONObject(i);
            if (machine != null) pending.put(machine.optString("machineId"), machine);
        }
        LinearLayout panel = ui.card(SURFACE, FAINT, 14);
        ui.add(panel, ui.title(ui.t("Machine coverage", "统计涵盖的机器"), 19), MATCH, WRAP);
        ui.space(panel, 7);
        if (!connected()) {
            ui.add(panel, ui.text(ui.t("Relay disconnected. Statistics reflect the last sync.",
                    "中继未连接，统计仅涵盖上次同步的数据。"), 13, AMBER, false), MATCH, WRAP);
        }
        if (result.sources.length() == 0) {
            ui.add(panel, ui.text(ui.t("No machine has supplied work history yet.",
                    "还没有机器提供工作历史。"), 13, MUTED, false), MATCH, WRAP);
        }
        for (int i = 0; i < result.sources.length(); i++) {
            JSONObject source = result.sources.optJSONObject(i);
            if (source == null) continue;
            String id = source.optString("machineId");
            JSONObject m = pending.remove(id);
            String name = m == null ? id : m.optString("machineName", id);
            String status;
            if (source.optBoolean("syncing")) status = ui.t("History syncing", "正在同步历史");
            else if (source.optBoolean("live") && connected()) status = ui.t("Up to date", "已同步");
            else status = ui.t("Last synchronized data", "截至上次同步");
            Instant at = timestamp(source.optString("syncedAt"));
            if (at != null && !source.optBoolean("live"))
                status += " · " + shortDateTime.withZone(desired.zone()).format(at);
            sourceRow(panel, name, status);
        }
        for (Map.Entry<String, JSONObject> m : pending.entrySet()) {
            sourceRow(panel, m.getValue().optString("machineName", m.getKey()),
                    ui.t("Not counted yet", "尚未计入统计"));
        }
        ui.space(work, 10);
        ui.add(work, panel, MATCH, WRAP);
    }

    private void sourceRow(LinearLayout panel, String name, String detail) {
        ui.space(panel, 8);
        ui.add(panel, ui.text(name, 14, INK, true), MATCH, WRAP);
        ui.space(panel, 4);
        ui.add(panel, ui.text(detail, 12, MUTED, false), MATCH, WRAP);
    }

    private Map<String, String> clientNames() {
        JSONArray clients = rows(world, "clients");
        Map<String, String> names = new HashMap<>();
        for (int i = 0; i < clients.length(); i++) {
            JSONObject client = clients.optJSONObject(i);
            if (client != null && !client.optString("clientId").isEmpty() && !client.optString("label").isEmpty()) {
                names.put(client.optString("clientId"), client.optString("label"));
            }
        }
        return names;
    }

    private String clientName(String id) {
        if (id.equals("owner")) return ui.t("You", "你");
        return clientNames().getOrDefault(id, shortID(id));
    }

    private String machineName(String id) {
        JSONArray machines = rows(world, "machines");
        for (int i = 0; i < machines.length(); i++) {
            JSONObject machine = machines.optJSONObject(i);
            if (machine != null && id.equals(machine.optString("machineId"))) {
                String name = machine.optString("machineName");
                if (!name.isEmpty()) return name;
            }
        }
        return shortID(id);
    }

    private String placeName(String machine, String project) {
        return machineName(machine) + (project.isEmpty() ? "" : " / " + project);
    }

    private String shortID(String id) {
        return id.length() <= 12 ? id : id.substring(0, 12) + "…";
    }

    private static String agentName(String agent) {
        return switch (agent) {
            case "claude" -> "Claude Code";
            case "codex" -> "Codex";
            case "gemini" -> "Gemini";
            case "antigravity" -> "Antigravity";
            default -> agent;
        };
    }

    private void drawAttribution(Result result) {
        if (result.pairs.isEmpty()) return;
        Map<String, String> names = clientNames();
        LinearLayout panel = ui.card(SURFACE, FAINT, 14);
        ui.add(panel, ui.title(ui.t("Who asked which agent", "请求来源与编码智能体"), 19), MATCH, WRAP);
        for (Map.Entry<Pair, Totals> line : result.pairs.entrySet().stream()
                .sorted(Comparator.<Map.Entry<Pair, Totals>>comparingLong(e -> e.getValue().turns).reversed()
                        .thenComparing(e -> e.getKey().agent())
                        .thenComparing(e -> e.getKey().client())).collect(java.util.stream.Collectors.toList())) {
            Pair pair = line.getKey();
            Totals counts = line.getValue();
            String client = pair.client().isEmpty() ? ui.t("Owner or unavailable", "所有者或未知来源")
                    : pair.client().equals("owner") ? ui.t("You", "你") : names.getOrDefault(pair.client(), shortID(pair.client()));
            String agent = pair.agent().isEmpty() ? ui.t("Unspecified agent", "未指定智能体") : agentName(pair.agent());
            sourceRow(panel, client + " → " + agent, n(counts.sessions) + ui.t(" sessions started", " 个会话由其发起")
                    + "  ·  " + n(counts.turns) + ui.t(" turns requested", " 个轮次由其请求"));
        }
        ui.space(work, 10);
        ui.add(work, panel, MATCH, WRAP);
    }

    private void drawLimits() {
        JSONArray machines = rows(world, "machines");
        Instant now = Instant.now();
        ZoneId zone = ZoneId.systemDefault();
        String version = machines.toString() + (now.getEpochSecond() / 60) + zone.getId() + connected();
        if (version.equals(limitsVersion)) return;
        limitsVersion = version;
        work.removeAllViews();
        Map<String, Provider> latest = new LinkedHashMap<>();
        for (int i = 0; i < machines.length(); i++) {
            JSONObject m = machines.optJSONObject(i);
            if (m == null) continue;
            JSONObject status = m.optJSONObject("status");
            if (status == null) continue;
            JSONArray agents = rows(status, "agents");
            for (int j = 0; j < agents.length(); j++) {
                JSONObject a = agents.optJSONObject(j);
                if (a == null || a.optBoolean("disabled")) continue;
                String agent = a.optString("name");
                JSONObject reported = a.optJSONObject("limits");
                if (agent.isEmpty() || !a.optBoolean("available") && reported == null) continue;
                Instant observed = reported == null ? null : timestamp(reported.optString("observedAt"));
                Provider before = latest.get(agent);
                if (before != null && (observed == null
                        || before.observed() != null && !observed.isAfter(before.observed()))) continue;
                List<Window> windows = new ArrayList<>();
                JSONArray all = reported == null ? new JSONArray() : rows(reported, "windows");
                for (int k = 0; k < all.length(); k++) {
                    JSONObject w = all.optJSONObject(k);
                    if (w == null) continue;
                    Instant reset = timestamp(w.optString("resetsAt"));
                    if (reset != null && reset.getEpochSecond() > 0 && !reset.isAfter(now)) continue;
                    if (reset != null && reset.getEpochSecond() <= 0) reset = null;
                    windows.add(new Window(w.optString("group"), w.optInt("minutes"),
                            Math.max(0, Math.min(100, 100 - w.optInt("usedPercent"))), reset));
                }
                latest.put(agent, new Provider(agent, m.optString("machineName", m.optString("machineId")),
                        reported == null ? "" : reported.optString("plan"), observed, windows,
                        all.length() > 0 && windows.isEmpty()));
            }
        }
        List<Provider> providers = new ArrayList<>(latest.values());
        providers.sort(Comparator.comparingInt(p -> p.windows().stream().mapToInt(Window::left).min().orElse(101)));
        if (providers.isEmpty()) {
            LinearLayout notice = ui.card(SURFACE, FAINT, 14);
            ui.add(notice, ui.title(ui.t("No provider limits available", "暂无可用额度信息"), 19), MATCH, WRAP);
            ui.space(notice, 7);
            ui.add(notice, ui.text(ui.t("A connected machine must report its provider’s limits.",
                    "连接的机器上报服务商额度后才会显示。"), 13, MUTED, false), MATCH, WRAP);
            ui.add(work, notice, MATCH, WRAP);
        }
        for (Provider provider : providers) {
            LinearLayout panel = ui.card(SURFACE, FAINT, 14);
            LinearLayout head = ui.row();
            ui.flex(head, ui.title(agentName(provider.agent()), 19));
            if (!provider.plan().isEmpty()) ui.add(head, ui.pill(provider.plan(), BLUE_INK, BLUE_LIGHT), WRAP, WRAP);
            ui.add(panel, head, MATCH, WRAP);
            ui.space(panel, 7);
            if (provider.observed() != null) {
                ui.add(panel, ui.text(provider.machine() + " · "
                        + shortDateTime.withZone(zone).format(provider.observed()), 12, MUTED, false), MATCH, WRAP);
            }
            if (provider.windows().isEmpty()) {
                ui.add(panel, ui.text(provider.stale() ? ui.t("Reported limits have reset; waiting for a new report.",
                        "已上报的额度周期已重置，等待新数据。") : ui.t("No limit windows reported.", "此智能体没有上报额度周期。"),
                        13, MUTED, false), MATCH, WRAP);
            }
            for (Window window : provider.windows()) drawLimitWindow(panel, window, zone, now);
            ui.add(work, panel, MATCH, WRAP);
            ui.space(work, 9);
        }
        ui.add(work, ui.text(ui.t("These are the latest limits reported by your machines. Providers that do not report usage may have no data here.",
                "这里显示各台机器最近上报的额度。不会报告用量的服务商可能没有数据。"), 13, MUTED, false), MATCH, WRAP);
    }

    private void drawLimitWindow(LinearLayout panel, Window window, ZoneId zone, Instant now) {
        ui.space(panel, 10);
        String duration = window.minutes() == 0 ? ui.t("Limit window", "额度周期")
                : window.minutes() % 1440 == 0 ? n(window.minutes() / 1440) + ui.t(" days", " 天")
                : window.minutes() % 60 == 0 ? n(window.minutes() / 60) + ui.t(" hours", " 小时")
                : n(window.minutes()) + ui.t(" minutes", " 分钟");
        int tint = window.left() <= LOW_PERCENT ? AMBER : BLUE_INK;
        ui.add(panel, ui.text((window.group().isEmpty() ? "" : window.group() + " · ") + duration
                + " · " + n(window.left()) + ui.t("% left", "% 剩余"), 14, tint, true), MATCH, WRAP);
        ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setProgress(window.left());
        bar.setProgressTintList(ColorStateList.valueOf(ui.color(tint)));
        bar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        ui.add(panel, bar, MATCH, 9);
        String reset = ui.t("Starts counting when first used", "首次使用后开始计时");
        if (window.reset() != null) {
            reset = ui.t("Resets ", "重置时间：") + shortDateTime.withZone(zone).format(window.reset());
            if (window.minutes() <= 24 * 60) {
                long remaining = Math.max(1, (Duration.between(now, window.reset()).getSeconds() + 59) / 60);
                reset += " · " + ui.t("Time left: ", "剩余时间：") + duration(remaining * 60);
            }
        }
        ui.add(panel, ui.text(reset, 12, MUTED, false), MATCH, WRAP);
    }

    private String bucketLabel(Range range, int bucket) {
        if (range.days() != 1) return date.format(range.first().plusDays(bucket));
        return hour.format(range.start().plusHours(bucket));
    }

    private String period(int days) {
        return switch (days) {
            case 1 -> ui.t("Today", "今天");
            case 7 -> ui.t("7 days", "最近 7 天");
            default -> ui.t("30 days", "最近 30 天");
        };
    }

    private String n(long value) { return number.format(value); }

    private String duration(long seconds) {
        if (seconds <= 0) return "0" + ui.t(" min", " 分钟");
        if (seconds < 60) return ui.t("<1 min", "不到 1 分钟");
        long minutes = seconds / 60, hours = minutes / 60;
        return (hours > 0 ? n(hours) + ui.t(" hr", " 小时") : "")
                + (hours == 0 || minutes % 60 != 0 ? (hours > 0 ? " " : "") + n(minutes % 60)
                + ui.t(" min", " 分钟") : "");
    }

    private static JSONArray rows(JSONObject object, String name) {
        JSONArray array = object == null ? null : object.optJSONArray(name);
        return array == null ? new JSONArray() : array;
    }

    private static Instant timestamp(String value) {
        if (value.isEmpty()) return null;
        try { return Instant.parse(value); }
        catch (DateTimeParseException ignored) { return null; }
    }

    record Range(String owner, ZoneId zone, LocalDate first, int days, WorkFilters.Filter filter, String version) {
        JSONObject parameters() throws JSONException {
            JSONObject out = new JSONObject().put("timeZone", zone.getId()).put("firstDay", first.toString())
                    .put("days", days).put("bucket", days == 1 ? "WORK_BUCKET_HOUR" : "WORK_BUCKET_DAY")
                    .put("previous", true)
                    .put("groupBy", new JSONArray(List.of("WORK_DIMENSION_CLIENT", "WORK_DIMENSION_AGENT")));
            return filter.addTo(out);
        }

        JSONObject menuParameters() throws JSONException {
            return new JSONObject().put("timeZone", zone.getId()).put("firstDay", first.toString())
                    .put("days", days).put("bucket", "WORK_BUCKET_NONE")
                    .put("groupBy", new JSONArray(List.of("WORK_DIMENSION_CLIENT", "WORK_DIMENSION_AGENT",
                            "WORK_DIMENSION_MACHINE", "WORK_DIMENSION_PROJECT")));
        }

        Range menuKey() { return new Range(owner, zone, first, days, WorkFilters.Filter.ALL, ""); }
        Range withoutVersion() { return new Range(owner, zone, first, days, filter, ""); }
        WorkTimeline.Window timeline() { return new WorkTimeline.Window(zone, first.plusDays(days - 1L), filter); }
        ZonedDateTime start() { return first.atStartOfDay(zone); }

        int bucketCount() {
            if (days != 1) return days;
            long minutes = Duration.between(start(), first.plusDays(1).atStartOfDay(zone)).toMinutes();
            return (int) ((minutes + 59) / 60);
        }

        int presentBucket() {
            return presentBucket(Instant.now());
        }

        int presentBucket(Instant now) {
            if (days != 1) return days - 1;
            return (int) Math.max(0, Math.min(bucketCount() - 1,
                    Duration.between(start().toInstant(), now).toHours()));
        }
    }

    private record Pair(String client, String agent) {}
    private record Window(String group, int minutes, int left, Instant reset) {}
    private record Provider(String agent, String machine, String plan, Instant observed, List<Window> windows, boolean stale) {}

    private static final class Totals {
        long sessions, turns;
    }

    static final class Bucket {
        long sessions, done, turns, failed, input, output, busySeconds;
    }

    static final class Result {
        final JSONArray sessions;
        final JSONArray turns;
        final JSONArray sources;
        final Map<Pair, Totals> pairs = new LinkedHashMap<>();
        long sessionTotal, done, turnTotal, failed, input, output, busySeconds;
        long previousSessions, previousTokens;

        Result(JSONObject answer) {
            sessions = rows(answer, "sessions");
            turns = rows(answer, "turns");
            sources = rows(answer, "sources");
            JSONArray rangeSessions = rows(answer, "rangeSessions");
            for (int i = 0; i < rangeSessions.length(); i++) {
                JSONObject s = rangeSessions.optJSONObject(i);
                if (s == null) continue;
                long count = s.optLong("sessions");
                sessionTotal += count;
                done += s.optLong("done");
                totals(s).sessions += count;
            }
            JSONArray rangeTurns = rows(answer, "rangeTurns");
            for (int i = 0; i < rangeTurns.length(); i++) {
                JSONObject t = rangeTurns.optJSONObject(i);
                if (t == null) continue;
                long count = t.optLong("turns");
                turnTotal += count;
                failed += t.optLong("failedTurns");
                input += t.optLong("inputTokens");
                output += t.optLong("outputTokens");
                busySeconds += t.optLong("busySeconds");
                totals(t).turns += count;
            }
            JSONArray earlier = rows(answer, "previousSessions");
            for (int i = 0; i < earlier.length(); i++) {
                JSONObject data = earlier.optJSONObject(i);
                if (data != null) previousSessions += data.optLong("sessions");
            }
            earlier = rows(answer, "previousTurns");
            for (int i = 0; i < earlier.length(); i++) {
                JSONObject data = earlier.optJSONObject(i);
                if (data != null) previousTokens += data.optLong("inputTokens") + data.optLong("outputTokens");
            }
        }

        private Totals totals(JSONObject row) {
            JSONObject g = row.optJSONObject("group");
            Pair pair = new Pair(g == null ? "" : g.optString("client"), g == null ? "" : g.optString("agent"));
            return pairs.computeIfAbsent(pair, ignored -> new Totals());
        }

        long[] buckets(Range range, boolean tokens) {
            JSONArray source = tokens ? turns : sessions;
            long[] buckets = new long[range.bucketCount()];
            for (int i = 0; i < source.length(); i++) {
                JSONObject s = source.optJSONObject(i);
                if (s == null) continue;
                int bucket = s.optInt("bucket");
                if (bucket >= 0 && bucket < buckets.length) {
                    buckets[bucket] += tokens ? s.optLong("inputTokens") + s.optLong("outputTokens")
                            : s.optLong("sessions");
                }
            }
            return buckets;
        }

        Bucket bucket(int selected) {
            Bucket counts = new Bucket();
            for (int i = 0; i < sessions.length(); i++) {
                JSONObject row = sessions.optJSONObject(i);
                if (row == null || row.optInt("bucket") != selected) continue;
                counts.sessions += row.optLong("sessions");
                counts.done += row.optLong("done");
            }
            for (int i = 0; i < turns.length(); i++) {
                JSONObject row = turns.optJSONObject(i);
                if (row == null || row.optInt("bucket") != selected) continue;
                counts.turns += row.optLong("turns");
                counts.failed += row.optLong("failedTurns");
                counts.input += row.optLong("inputTokens");
                counts.output += row.optLong("outputTokens");
                counts.busySeconds += row.optLong("busySeconds");
            }
            return counts;
        }
    }

    private final class Bars extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final long[] values;
        private final int present;
        private final long peak;

        Bars(Context context, long[] values, int present) {
            super(context);
            this.values = values;
            this.present = present;
            peak = Math.max(1, Arrays.stream(values).max().orElse(0));
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (values.length == 0) return;
            float stride = getWidth() / (float) values.length;
            float margin = Math.min(ui.dp(2), stride / 5);
            float bottom = getHeight() - ui.dp(4);
            for (int i = 0; i < values.length; i++) {
                float left = i * stride + margin;
                float right = (i + 1) * stride - margin;
                float height = Math.max(ui.dp(3), bottom * (float) values[i] / peak);
                paint.setColor(ui.color(i > present ? LIGHT : values[i] == 0 ? FAINT : BLUE));
                canvas.drawRoundRect(left, bottom - height, right, bottom, margin, margin, paint);
                if (i == present) {
                    paint.setColor(ui.color(BLUE_INK));
                    canvas.drawRect(left, bottom + ui.dp(2), right, getHeight(), paint);
                }
            }
        }
    }
}
