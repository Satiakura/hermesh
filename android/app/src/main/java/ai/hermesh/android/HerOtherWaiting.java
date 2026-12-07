package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.text.DateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;

import static ai.hermesh.android.HermeshUi.*;
import static ai.hermesh.android.HerService.*;

/** Recovery for durable messages addressed to a different Her conversation on the selected computer. */
final class HerOtherWaiting {
    interface Discard {
        boolean submit(OtherWaitingScope scope, WaitingDiscard message, SettingsResult complete);
    }

    private final Activity activity;
    private final HermeshUi ui;
    private final Discard discard;
    private final Runnable refresh;
    private final HerWaitingDiscard confirmation;
    private final TextView entry;
    private OtherWaitingState state;
    private WaitingDiscard pending;
    private AlertDialog dialog;
    private LinearLayout body;
    private String error = "";

    HerOtherWaiting(Activity activity, HermeshUi ui, Discard discard, Runnable refresh) {
        this.activity = activity;
        this.ui = ui;
        this.discard = discard;
        this.refresh = refresh;
        confirmation = new HerWaitingDiscard(activity, ui, this::submit);
        entry = ui.action(t("Other waiting messages", "其他待发消息"), false, this::open);
        entry.setVisibility(View.GONE);
    }

    TextView entry() { return entry; }

    void update(OtherWaitingState current) {
        if (state != null && (current == null || !state.scope().equals(current.scope()))) dismiss();
        boolean changed = !java.util.Objects.equals(state, current);
        state = current;
        entry.setVisibility(current != null && !current.rows().isEmpty() ? View.VISIBLE : View.GONE);
        if (dialog != null && changed) render();
    }

    private void open() {
        if (dialog != null || state == null || state.rows().isEmpty()) return;
        body = ui.column();
        ui.pad(body, 22, 8, 22, 16);
        AlertDialog shown = new AlertDialog.Builder(activity).setTitle(t("Other waiting messages", "其他待发消息"))
                .setView(ui.scroll(body)).setPositiveButton(t("Done", "完成"), null).create();
        dialog = shown;
        shown.setOnDismissListener(ignored -> { if (dialog == shown) dismiss(); });
        render();
        shown.show();
        refresh.run();
    }

    private void render() {
        if (dialog == null || state == null) return;
        Map<String, WaitingDiscard> choices = new LinkedHashMap<>();
        if (pending == null) for (OtherWaiting row : state.rows()) choices.put(row.offer().id(), row.offer());
        confirmation.update(choices);
        body.removeAllViews();
        ui.add(body, ui.text(t("These messages are waiting on this phone for another conversation on this computer. A message from a previous main conversation may appear here.",
                "这些消息仍保存在本机，等待发送到这台电脑上的其他对话。原主对话的待发消息也可能出现在这里。"), 14, MUTED, false), MATCH, WRAP);
        if (state.rows().isEmpty()) {
            ui.space(body, 10);
            ui.add(body, ui.text(t("No other messages waiting", "没有其他待发消息"), 14, MUTED, false), MATCH, WRAP);
        }
        if (!error.isEmpty()) {
            ui.space(body, 10);
            ui.add(body, ui.text(error, 14, RED, false), MATCH, WRAP);
        }
        DateFormat dates = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT);
        int i = 0;
        for (OtherWaiting row : state.rows()) {
            i++;
            String name = t("Waiting message " + i, "待发消息 " + i);
            String detail = row.created() == null ? "" : " · " + dates.format(Date.from(row.created()));
            LinearLayout group = ui.card(SURFACE, FAINT, 12);
            ui.add(group, ui.text(name + detail, 14, INK, true), MATCH, WRAP);
            ui.space(group, 6);
            TextView button = confirmation.button(row.offer());
            button.setContentDescription(t("Discard " + name, "丢弃" + name));
            button.setEnabled(pending == null);
            if (row.offer().equals(pending)) button.setText(t("Discarding…", "正在丢弃…"));
            ui.add(group, button, WRAP, WRAP);
            ui.space(body, 8);
            ui.add(body, group, MATCH, WRAP);
        }
    }

    private void submit(WaitingDiscard offer) {
        if (dialog == null || state == null || pending != null
                || state.rows().stream().noneMatch(row -> offer.equals(row.offer()))) return;
        AlertDialog shown = dialog;
        pending = offer;
        error = "";
        if (!discard.submit(state.scope(), offer, (reply, failure) -> {
            if (dialog != shown || pending != offer) return;
            pending = null;
            if (failure != null) error = switch (failure) {
                case "aborted" -> t("The outbox is busy. Check whether this message is still waiting.",
                        "待发消息正在处理。请确认这条消息是否仍在等待。");
                case "not_found" -> t("This message is no longer waiting on this phone.", "这条消息已不在本机的待发列表中。");
                default -> t("Could not confirm removal. Check whether this message is still waiting.",
                        "无法确认移除。请确认这条消息是否仍在等待。");
            };
            render();
        })) {
            pending = null;
            error = t("Can't discard this message right now. Check the updated list.", "暂时无法丢弃这条消息，请查看更新后的列表。");
            refresh.run();
        }
        render();
    }

    private void dismiss() {
        AlertDialog shown = dialog;
        dialog = null;
        pending = null;
        error = "";
        confirmation.update(Map.of());
        if (shown != null) shown.dismiss();
        body = null;
    }

    private String t(String en, String zh) { return ui.t(en, zh); }
}
