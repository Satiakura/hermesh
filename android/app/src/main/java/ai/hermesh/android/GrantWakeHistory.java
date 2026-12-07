package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.text.format.DateUtils;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

import static ai.hermesh.android.HermeshUi.*;

/** Displays wake status and reviews actions for one exact configured wake. */
final class GrantWakeHistory {
    interface Read { void load(Result done); }
    interface Stop { void run(String name, String revision, Result done); }
    interface Checker { void run(String name, String revision, Result done); }
    interface Result { void complete(JSONObject reply, String error); }

    static GrantWakeHistory mount(Activity activity, LinearLayout details, String label, String clientId,
                                  BooleanSupplier current, Read read, Stop stop) {
        return mount(activity, details, label, clientId, "", current, read, stop, null);
    }

    static GrantWakeHistory mount(Activity activity, LinearLayout details, String label, String clientId, String grantId,
                                  BooleanSupplier current, Read read, Stop stop, Checker checker) {
        GrantWakeHistory history = new GrantWakeHistory(activity, details, label, clientId, grantId,
                current, read, stop, checker);
        history.update();
        return history;
    }

    private final Activity activity;
    private final HermeshUi ui;
    private final LinearLayout section;
    private final String label, clientId, grantId;
    private final BooleanSupplier current;
    private final Read read;
    private final Stop stop;
    private final Checker checker;
    private final Set<CheckTarget> unconfirmed = new HashSet<>();
    private AlertDialog dialog, actionConfirmation;
    private boolean available, closed, loading;
    private int generation, detailGeneration;

    private record Ring(Instant at, boolean check, String as, int status) {}
    private record Wake(String name, String revision, boolean on, Instant lastRing, int lastStatus, long waiting,
                        List<Ring> recent) {}
    private record CheckTarget(String name, String revision) {}

    private GrantWakeHistory(Activity activity, LinearLayout details, String label, String clientId, String grantId,
                             BooleanSupplier current, Read read, Stop stop, Checker checker) {
        this.activity = activity;
        this.label = label;
        this.clientId = clientId;
        this.grantId = grantId;
        this.current = current;
        this.read = read;
        this.stop = stop;
        this.checker = checker;
        ui = new HermeshUi(activity);
        section = ui.column();
        section.setVisibility(View.GONE);
        ui.add(details, section, MATCH, WRAP);
    }

    void update() {
        if (closed) return;
        if (!active()) {
            if (available) clear();
        } else if (!available) {
            available = true;
            load();
        }
    }

    void close() {
        closed = true;
        clear();
    }

    private boolean active() {
        return !closed && !activity.isFinishing() && !activity.isDestroyed() && current.getAsBoolean();
    }

    private void clear() {
        ++generation;
        ++detailGeneration;
        available = loading = false;
        dismissActionConfirmation();
        if (dialog != null) {
            dialog.dismiss();
            dialog = null;
        }
        section.removeAllViews();
        section.setVisibility(View.GONE);
    }

    private void load() {
        if (!active() || loading) return;
        loading = true;
        int request = ++generation;
        heading();
        statusLine(t("Reading wake status…", "正在读取唤醒状态…"), MUTED);
        read.load((reply, error) -> activity.runOnUiThread(() -> {
            if (request != generation || !loading) return;
            loading = false;
            if (!active()) {
                clear();
                return;
            }
            List<Wake> wakes = error == null ? parse(reply) : null;
            if (wakes == null) {
                heading();
                statusLine(t("Could not read wake status. Try again when connected.",
                        "无法读取唤醒状态。请确认连接后重试。"), MUTED);
                ui.space(section, 8);
                ui.add(section, ui.action(t("Retry", "重试"), false, this::load), MATCH, WRAP);
            } else {
                render(wakes, request);
            }
        }));
    }

    private void heading() {
        section.removeAllViews();
        section.setVisibility(View.VISIBLE);
        ui.space(section, 16);
        ui.add(section, ui.title(t("Wake on New Messages", "有新消息时唤醒"), 17), MATCH, WRAP);
        ui.space(section, 8);
    }

    private void statusLine(String text, int color) {
        TextView line = ui.text(text, 14, color, false);
        line.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.add(section, line, MATCH, WRAP);
    }

    private void render(List<Wake> wakes, int request) {
        if (wakes.isEmpty()) {
            section.removeAllViews();
            section.setVisibility(View.GONE);
            return;
        }
        heading();
        for (Wake wake : wakes) {
            LinearLayout row = ui.card(SURFACE, FAINT, 12);
            ui.add(row, ui.action(title(wake), false, () -> {
                if (request == generation && active()) show(wake);
                else update();
            }), MATCH, WRAP);
            ui.space(row, 8);
            line(row, state(wake), wake.on() ? GREEN : RED);
            line(row, summary(wake), MUTED);
            ui.add(section, row, MATCH, WRAP);
            ui.space(section, 8);
        }
        line(section, t("Hermesh wakes this agent when one of its sessions finishes or another agent sends it a message.",
                "此智能体发起的会话结束，或其他智能体向它发送消息时，Hermesh 会唤醒它。"), MUTED);
    }

    private void show(Wake wake) {
        if (dialog != null && dialog.isShowing()) return;
        LinearLayout body = ui.column();
        ui.pad(body, 24, 8, 24, 16);
        AlertDialog sheet = new AlertDialog.Builder(activity).setTitle(title(wake))
                .setView(ui.scroll(body)).setPositiveButton(android.R.string.ok, null).create();
        dialog = sheet;
        sheet.setOnDismissListener(d -> {
            if (dialog == sheet) {
                ++detailGeneration;
                dialog = null;
                dismissActionConfirmation();
            }
        });
        sheet.show();
        refreshDetail(sheet, body, wake, false);
    }

    private void refreshDetail(AlertDialog sheet, LinearLayout body, Wake previous, boolean checkingStop) {
        if (dialog != sheet || !sheet.isShowing() || !active()) return;
        int request = ++detailGeneration;
        renderDetail(body, previous);
        if (checkingStop) detailMessage(body, t("Checking wake status…", "正在检查唤醒状态…"));
        read.load((reply, error) -> activity.runOnUiThread(() -> {
            if (!currentDetail(sheet, request)) return;
            int reviewed = ++detailGeneration;
            List<Wake> wakes = error == null ? parse(reply) : null;
            if (wakes == null) {
                renderDetail(body, previous);
                detailMessage(body, checkingStop
                        ? t("Could not confirm the change. Check wake status before trying again.", "无法确认更改。请先检查唤醒状态。")
                        : t("Could not read wake status. Try again when connected.", "无法读取唤醒状态。请确认连接后重试。"));
                ui.space(body, 8);
                String retry = checkingStop ? t("Check Status", "检查状态") : t("Retry", "重试");
                ui.add(body, ui.action(retry, false, () -> {
                    if (currentDetail(sheet, reviewed)) refreshDetail(sheet, body, previous, checkingStop);
                }), MATCH, WRAP);
                return;
            }
            render(wakes, generation);
            Wake selected = find(wakes, previous.name());
            if (selected == null) {
                if (checkingStop) stopped(sheet, previous);
                else sheet.dismiss();
                return;
            }
            renderDetail(body, selected);
            if (checkingStop) detailMessage(body, previous.revision().equals(selected.revision())
                    ? t("Wake is still configured. Review it before trying again.", "唤醒仍处于配置状态。请核对后再试。")
                    : t("This wake configuration changed. Review it before trying again.", "唤醒配置已变更。请核对后再试。"));
            renderActions(sheet, body, selected, reviewed, supportsCheck(reply));
        }));
    }

    private boolean supportsCheck(JSONObject reply) {
        return checker != null && !grantId.isEmpty() && Boolean.TRUE.equals(reply.opt("supportsCheckExact"));
    }

    private void renderActions(AlertDialog sheet, LinearLayout body, Wake wake, int reviewed, boolean canCheck) {
        if (wake.revision().isEmpty()) return;
        if (canCheck) {
            ui.space(body, 16);
            if (unconfirmed.contains(new CheckTarget(wake.name(), wake.revision()))) {
                checkStatusOnly(sheet, body, wake, reviewed);
            } else {
                ui.add(body, ui.action(t("Wake It Once…", "唤醒一次…"), false,
                        () -> confirmCheck(sheet, body, wake, reviewed)), MATCH, WRAP);
            }
        }
        if (stop != null) {
            ui.space(body, canCheck ? 8 : 16);
            ui.add(body, ui.action(t("Stop Waking…", "停止唤醒…"), RED, RED_LIGHT, 0,
                    () -> confirmStop(sheet, body, wake, reviewed)), MATCH, WRAP);
        }
    }

    private boolean currentDetail(AlertDialog sheet, int request) {
        if (dialog != sheet || !sheet.isShowing() || request != detailGeneration) return false;
        if (active()) return true;
        clear();
        return false;
    }

    private void confirmStop(AlertDialog sheet, LinearLayout body, Wake wake, int reviewed) {
        if (!currentDetail(sheet, reviewed) || actionConfirmation != null) return;
        String target = who(wake);
        String message = t("Hermesh will stop calling its webhook. Its messages will still be waiting.",
                "Hermesh 将停止调用它的 Webhook。等待中的消息仍会保留。");
        if (!wake.name().isEmpty()) message = t("Agent: ", "智能体：") + label + "\n\n" + message;
        AlertDialog confirm = new AlertDialog.Builder(activity)
                .setTitle(t("Stop waking " + target + "?", "停止唤醒 " + target + "？")).setMessage(message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Stop Waking", "停止唤醒"), (d, ignored) -> {
                    if (actionConfirmation != d || !actionConfirmation.isShowing() || !currentDetail(sheet, reviewed)) return;
                    dismissActionConfirmation();
                    stopWake(sheet, body, wake);
                }).create();
        showActionConfirmation(confirm);
        confirm.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(ui.color(RED));
    }

    private void showActionConfirmation(AlertDialog confirm) {
        actionConfirmation = confirm;
        confirm.setOnDismissListener(d -> { if (actionConfirmation == confirm) actionConfirmation = null; });
        confirm.show();
    }

    private void dismissActionConfirmation() {
        AlertDialog old = actionConfirmation;
        actionConfirmation = null;
        if (old != null) old.dismiss();
    }

    private void confirmCheck(AlertDialog sheet, LinearLayout body, Wake wake, int reviewed) {
        if (!currentDetail(sheet, reviewed) || actionConfirmation != null
                || unconfirmed.contains(new CheckTarget(wake.name(), wake.revision()))) return;
        String target = who(wake);
        String message = t("Hermesh will call this configured wake once. The agent or bot may run and read its waiting messages.",
                "Hermesh 会调用已配置的唤醒一次。智能体或机器人可能运行并读取等待中的消息。");
        if (!wake.name().isEmpty()) message = t("Agent: ", "智能体：") + label + "\n\n" + message;
        showActionConfirmation(new AlertDialog.Builder(activity)
                .setTitle(t("Wake " + target + " once?", "唤醒 " + target + " 一次？")).setMessage(message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Wake It Once", "唤醒一次"), (d, ignored) -> {
                    if (actionConfirmation != d || !actionConfirmation.isShowing() || !currentDetail(sheet, reviewed)) return;
                    dismissActionConfirmation();
                    verifyCheck(sheet, body, wake);
                }).create());
    }

    private void verifyCheck(AlertDialog sheet, LinearLayout body, Wake wake) {
        int request = ++detailGeneration;
        renderDetail(body, wake);
        detailMessage(body, t("Checking wake status…", "正在检查唤醒状态…"));
        read.load((reply, error) -> activity.runOnUiThread(() -> {
            if (!currentDetail(sheet, request)) return;
            int reviewed = ++detailGeneration;
            List<Wake> wakes = error == null ? parse(reply) : null;
            if (wakes == null) {
                renderDetail(body, wake);
                detailMessage(body, t("Could not verify this wake. No wake was requested.", "无法核实此唤醒，未发送请求。"));
                refreshAction(sheet, body, wake, reviewed);
                return;
            }
            render(wakes, generation);
            Wake selected = find(wakes, wake.name());
            if (selected == null) {
                renderDetail(body, wake);
                detailMessage(body, t("This wake is no longer configured. No wake was requested.",
                        "此唤醒已取消配置，未发送请求。"));
            } else if (!supportsCheck(reply) || !selected.revision().equals(wake.revision())) {
                renderDetail(body, selected);
                detailMessage(body, t("This wake changed. No wake was requested. Review it again.",
                        "此唤醒已更改，未发送请求。请重新核对。"));
                renderActions(sheet, body, selected, reviewed, supportsCheck(reply));
            } else {
                checkWake(sheet, body, selected);
            }
        }));
    }

    private void checkWake(AlertDialog sheet, LinearLayout body, Wake wake) {
        CheckTarget target = new CheckTarget(wake.name(), wake.revision());
        if (!unconfirmed.add(target)) return;
        int request = ++detailGeneration;
        renderDetail(body, wake);
        detailMessage(body, t("Waking it once…", "正在唤醒一次…"));
        checker.run(target.name(), target.revision(), (reply, error) -> activity.runOnUiThread(() -> {
            if (!currentDetail(sheet, request)) return;
            int reviewed = ++detailGeneration;
            List<Wake> wakes = error == null ? parse(reply) : null;
            Wake selected = wakes == null ? null : find(wakes, target.name());
            int status = checkStatus(reply);
            if (selected == null || !target.revision().equals(selected.revision()) || !supportsCheck(reply) || status < 0) {
                renderDetail(body, wake);
                checkStatusOnly(sheet, body, wake, reviewed);
                return;
            }
            unconfirmed.remove(target);
            render(wakes, generation);
            renderDetail(body, selected);
            detailMessage(body, status >= 200 && status < 300
                    ? t("Wake request accepted.", "已接收唤醒请求。")
                    : t("The wake request was not accepted: ", "唤醒请求未获接受：") + outcome(status));
            renderActions(sheet, body, selected, reviewed, true);
        }));
    }

    private void checkStatusOnly(AlertDialog sheet, LinearLayout body, Wake wake, int reviewed) {
        detailMessage(body, t("Could not confirm the wake. Check its history before leaving this page.",
                "无法确认唤醒结果。请查看最近记录。"));
        refreshAction(sheet, body, wake, reviewed);
    }

    private void refreshAction(AlertDialog sheet, LinearLayout body, Wake wake, int reviewed) {
        ui.space(body, 8);
        ui.add(body, ui.action(t("Check Status", "检查状态"), false, () -> {
            if (currentDetail(sheet, reviewed)) refreshDetail(sheet, body, wake, false);
        }), MATCH, WRAP);
    }

    private static int checkStatus(JSONObject reply) {
        JSONObject check = reply == null ? null : reply.optJSONObject("check");
        if (check == null || !(check.opt("ok") instanceof Boolean ok)) return -1;
        int status = code(check.opt("status"));
        return ok == (status >= 200 && status < 300) ? status : -1;
    }

    private void stopWake(AlertDialog sheet, LinearLayout body, Wake wake) {
        int request = ++detailGeneration;
        renderDetail(body, wake);
        detailMessage(body, t("Stopping wake…", "正在停止唤醒…"));
        stop.run(wake.name(), wake.revision(), (reply, error) -> activity.runOnUiThread(() -> {
            if (!currentDetail(sheet, request)) return;
            List<Wake> wakes = error == null ? parse(reply) : null;
            if (wakes != null && find(wakes, wake.name()) == null) {
                render(wakes, generation);
                stopped(sheet, wake);
            } else {
                refreshDetail(sheet, body, wake, true);
            }
        }));
    }

    private void stopped(AlertDialog sheet, Wake wake) {
        ++detailGeneration;
        sheet.dismiss();
        Toast.makeText(activity, t("No longer waking " + who(wake), "已停止唤醒 " + who(wake)), Toast.LENGTH_SHORT).show();
    }

    private void detailMessage(LinearLayout body, String message) {
        ui.space(body, 8);
        TextView text = ui.text(message, 14, MUTED, false);
        text.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.add(body, text, MATCH, WRAP);
    }

    private static Wake find(List<Wake> wakes, String name) {
        return wakes.stream().filter(wake -> name.equals(wake.name())).findFirst().orElse(null);
    }

    private void renderDetail(LinearLayout body, Wake wake) {
        body.removeAllViews();
        LinearLayout facts = ui.card(SURFACE, FAINT, 14);
        pair(facts, t("Status", "状态"), state(wake), wake.on() ? GREEN : RED);
        ui.space(facts, 10);
        pair(facts, t("Waiting messages", "等待中的消息"), Long.toString(wake.waiting()), INK);
        if (!wake.on()) {
            ui.space(facts, 8);
            line(facts, outcome(wake.lastStatus()), RED);
        }
        ui.add(body, facts, MATCH, WRAP);
        ui.space(body, 16);
        ui.add(body, ui.title(t("Recent", "最近记录"), 17), MATCH, WRAP);
        ui.space(body, 8);
        if (wake.recent().isEmpty()) line(body, t("Not woken yet", "尚未唤醒"), MUTED);
        for (Ring ring : wake.recent()) {
            LinearLayout entry = ui.card(SURFACE, FAINT, 12);
            line(entry, relative(ring.at()), MUTED);
            ui.space(entry, 4);
            String reason = ring.check() ? t("A try", "测试") : ring.as().isEmpty() || ring.as().equals(wake.name())
                    ? t("New messages", "新消息") : t("New messages for " + ring.as(), ring.as() + " 的新消息");
            line(entry, reason + " · " + outcome(ring.status()), INK);
            ui.add(body, entry, MATCH, WRAP);
            ui.space(body, 6);
        }
    }

    private void pair(LinearLayout parent, String label, String value, int color) {
        LinearLayout row = ui.row();
        ui.flex(row, ui.text(label, 14, MUTED, false));
        ui.space(row, 8);
        ui.add(row, ui.text(value, 14, color, true), WRAP, WRAP);
        ui.add(parent, row, MATCH, WRAP);
    }

    private void line(LinearLayout parent, String value, int color) {
        ui.add(parent, ui.text(value, 14, color, false), MATCH, WRAP);
    }

    private String title(Wake wake) {
        return t("Wake " + who(wake), "唤醒 " + who(wake));
    }

    private String who(Wake wake) { return wake.name().isEmpty() ? label : wake.name(); }

    private String state(Wake wake) {
        return wake.on() ? t("Turned On", "已开启") : t("Not working", "无法工作");
    }

    private String summary(Wake wake) {
        if (!wake.on()) return outcome(wake.lastStatus());
        if (wake.lastRing() == null) return t("Not woken yet", "尚未唤醒");
        String waiting = wake.waiting() == 0 ? t("all read", "已全部读取")
                : t(wake.waiting() + " waiting", wake.waiting() + " 条等待中");
        return t("Woken ", "已唤醒：") + relative(wake.lastRing()) + " · " + waiting;
    }

    private String outcome(int status) {
        if (status >= 200 && status < 300) return t("Accepted", "已接收");
        if (status >= 500) return t("Server error (" + status + ")", "服务器错误（" + status + "）");
        return switch (status) {
            case 0 -> t("Not reached", "无法连接");
            case 400 -> t("The routine may be paused (400)", "例程可能已暂停（400）");
            case 401, 403 -> t("Key not accepted (" + status + ")", "密钥未获接受（" + status + "）");
            case 404, 410 -> t("Webhook not found (" + status + ")", "未找到 Webhook（" + status + "）");
            case 429 -> t("Busy (429)", "调用过于频繁（429）");
            default -> t("Response: " + status, "响应：" + status);
        };
    }

    private static String relative(Instant instant) {
        return DateUtils.getRelativeTimeSpanString(instant.toEpochMilli(), System.currentTimeMillis(),
                DateUtils.MINUTE_IN_MILLIS).toString();
    }

    private List<Wake> parse(JSONObject reply) {
        if (reply == null || !clientId.equals(reply.opt("clientId"))
                || !grantId.isEmpty() && !grantId.equals(reply.opt("grantId"))) return null;
        JSONArray rows = reply.optJSONArray("wakes");
        if (rows == null) return null;
        List<Wake> wakes = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null || (row.has("clientId") && !clientId.equals(row.opt("clientId")))) return null;
            String name = name(row.opt("name"));
            Object state = row.opt("state");
            int status = code(row.opt("lastStatus"));
            long waiting = number(row.opt("waiting"));
            Instant lastRing = time(row.opt("lastRingAt"));
            JSONArray recent = row.optJSONArray("recent");
            if (name == null || !names.add(name) || !("on".equals(state) || "broken".equals(state))
                    || status < 0 || waiting < 0 || waiting > 0xffffffffL || recent == null
                    || row.has("lastRingAt") && lastRing == null) return null;
            Object rawRevision = row.opt("revision");
            String revision = rawRevision instanceof String value && value.matches("[0-9a-f]{64}") ? value : "";
            List<Ring> rings = new ArrayList<>();
            for (int j = 0; j < recent.length(); j++) {
                JSONObject ring = recent.optJSONObject(j);
                if (ring == null) return null;
                String as = name(ring.opt("as"));
                int result = code(ring.opt("status"));
                Instant at = time(ring.opt("at"));
                if (as == null || result < 0 || at == null || !(ring.opt("check") instanceof Boolean check)) return null;
                rings.add(new Ring(at, check, as, result));
            }
            wakes.add(new Wake(name, revision, "on".equals(state), lastRing, status, waiting, rings));
        }
        return wakes;
    }

    private static String name(Object value) {
        if (!(value instanceof String text)) return null;
        return text.isEmpty() || text.codePointCount(0, text.length()) <= 40
                && text.matches("[\\p{L}\\p{Nd}]+(?:-[\\p{L}\\p{Nd}]+)*") ? text : null;
    }

    private static Instant time(Object value) {
        try {
            if (!(value instanceof String text) || text.length() < 20 || text.length() > 35
                    || text.charAt(4) != '-') return null;
            return Instant.parse(text);
        } catch (DateTimeParseException ignored) { return null; }
    }

    private static int code(Object value) {
        long status = number(value);
        return status == 0 || status >= 100 && status <= 999 ? (int) status : -1;
    }

    private static long number(Object value) {
        return value instanceof Integer || value instanceof Long ? ((Number) value).longValue() : -1;
    }

    private String t(String en, String zh) { return ui.t(en, zh); }
}
