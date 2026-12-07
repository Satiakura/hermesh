package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.text.format.DateUtils;
import android.view.Gravity;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static ai.hermesh.android.HermeshUi.*;

/** Passive source presentation for an exact Her progress record. The caller owns scope and navigation. */
final class HerProgressSource {
    record Related(String agentId, String title, String status, boolean here) {}

    private HerProgressSource() {}

    static View row(HermeshUi ui, HerProgressOrigin.Origin source, BooleanSupplier current,
                    Consumer<HerProgressOrigin.Origin> openDetails) {
        LinearLayout row = ui.row();
        LinearLayout capsule = ui.row();
        boolean available = source != null;
        String text = available ? summary(ui, row, source) : ui.t("Asked earlier", "更早交代的");
        row.setMinimumHeight(ui.dp(48));
        capsule.setMinimumHeight(ui.dp(28));
        capsule.setBackground(available ? ui.ripple(LIGHT, 18, 0, 0x153d5bff) : ui.shape(LIGHT, 18, 0));
        capsule.setDuplicateParentStateEnabled(true);
        ui.pad(capsule, 8, 2, 11, 2);
        ui.add(capsule, ui.icon("chat", null, MUTED, LIGHT, null), 22, 22);
        ui.space(capsule, 4);
        TextView words = ui.text(text, 13, MUTED, false);
        ui.limit(words, 1);
        words.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        ui.add(capsule, words, WRAP, WRAP);
        ui.add(row, capsule, WRAP, WRAP);
        row.setContentDescription(text);
        row.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        if (available) clickable(row, () -> { if (current.getAsBoolean()) openDetails.accept(source); });
        return row;
    }

    static AlertDialog show(Activity activity, HermeshUi ui, HerProgressOrigin.Origin source, BooleanSupplier current,
                            Consumer<HerProgressOrigin.Origin> openConversation,
                            Consumer<HerProgressOrigin.Origin> openRun) {
        return show(activity, ui, source, current, openConversation, openRun, List.of(), null);
    }

    static AlertDialog show(Activity activity, HermeshUi ui, HerProgressOrigin.Origin source, BooleanSupplier current,
                            Consumer<HerProgressOrigin.Origin> openConversation, Consumer<HerProgressOrigin.Origin> openRun,
                            List<Related> related, Consumer<Related> openRelated) {
        if (source == null || activity.isFinishing() || activity.isDestroyed() || !current.getAsBoolean()) return null;
        boolean owner = source.kind() == HerProgressOrigin.Kind.OWNER;
        LinearLayout body = ui.column();
        ui.pad(body, 20, 12, 20, 12);
        String time = when(body, source.at());
        String subtitle;
        if (owner) subtitle = time.isEmpty() ? ui.t("To Her", "对 Her 说") : time + ui.t(" · to Her", " · 对 Her 说");
        else subtitle = routine(ui, source, time);
        ui.add(body, ui.text(subtitle, 14, MUTED, false), MATCH, WRAP);
        if (owner && !source.text().isEmpty()) {
            ui.space(body, 12);
            TextView message = ui.text(source.text(), 16, INK, false);
            message.setTextIsSelectable(true);
            message.setBackground(ui.shape(BLUE_LIGHT, 20, 0));
            ui.pad(message, 14, 10, 14, 10);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(WRAP, WRAP);
            params.gravity = Gravity.END;
            body.addView(message, params);
        }
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(owner ? ui.t("What you said", "来自你的一句话") : ui.t("What set it off", "来自定时任务"))
                .setView(ui.scroll(body))
                .setNegativeButton(ui.t("Close", "关闭"), null).create();
        if (related.size() > 1) addRelated(ui, body, dialog, current, related, openRelated);
        if (!owner && openRun != null && !source.routine().isEmpty() && !source.run().isEmpty()) {
            action(ui, body, ui.t("Open This Run", "查看这次运行"), dialog, current, () -> openRun.accept(source));
        }
        if (openConversation != null) {
            action(ui, body, ui.t("Open the Conversation", "打开对话"), dialog, current, () -> openConversation.accept(source));
        }
        dialog.show();
        return dialog;
    }

    private static void addRelated(HermeshUi ui, LinearLayout body, AlertDialog dialog, BooleanSupplier current,
                                   List<Related> related, Consumer<Related> openRelated) {
        ui.space(body, 12);
        TextView heading = ui.text(ui.t("This sent out " + related.size(), "这句话派出了 " + related.size() + " 路"), 13, MUTED, false);
        heading.setAccessibilityHeading(true);
        ui.add(body, heading, MATCH, WRAP);
        ui.space(body, 6);
        LinearLayout group = ui.card(LIGHT, 0, 4);
        for (Related record : related) {
            LinearLayout row = ui.row();
            ui.pad(row, 12, 6, 8, 6);
            row.setMinimumHeight(ui.dp(52));
            LinearLayout words = ui.column();
            ui.add(words, ui.text(record.title(), 15, INK, record.here()), MATCH, WRAP);
            if (!record.status().isEmpty()) ui.add(words, ui.text(record.status(), 13, MUTED, false), MATCH, WRAP);
            words.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            ui.flex(row, words);
            String here = record.here() ? ui.t("Here", "当前") : "";
            if (record.here()) {
                TextView selected = ui.pill(here, MUTED, SURFACE);
                selected.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                ui.add(row, selected, WRAP, WRAP);
                row.setSelected(true);
            } else if (openRelated != null) {
                row.setBackground(ui.ripple(LIGHT, 14, 0, 0x153d5bff));
                ui.add(row, ui.icon("next", null, MUTED, LIGHT, null), 22, 24);
                clickable(row, () -> navigate(dialog, current, () -> openRelated.accept(record)));
            }
            row.setContentDescription(record.title() + (record.status().isEmpty() ? "" : ", " + record.status())
                    + (here.isEmpty() ? "" : ", " + here));
            row.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
            ui.add(group, row, MATCH, WRAP);
        }
        ui.add(body, group, MATCH, WRAP);
    }

    private static void clickable(View row, Runnable onClick) {
        row.setFocusable(true);
        row.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(Button.class.getName());
            }
        });
        row.setOnClickListener(view -> { if (view.isAttachedToWindow() && view.isShown()) onClick.run(); });
    }

    private static void action(HermeshUi ui, LinearLayout body, String label, AlertDialog dialog, BooleanSupplier current,
                               Runnable open) {
        ui.space(body, 12);
        ui.add(body, ui.action(label, false, () -> navigate(dialog, current, open)), MATCH, WRAP);
    }

    private static void navigate(AlertDialog dialog, BooleanSupplier current, Runnable open) {
        if (!dialog.isShowing()) return;
        if (!current.getAsBoolean()) { dialog.dismiss(); return; }
        dialog.dismiss();
        open.run();
    }

    private static String summary(HermeshUi ui, View view, HerProgressOrigin.Origin source) {
        String time = when(view, source.at());
        if (source.kind() == HerProgressOrigin.Kind.ROUTINE) return routine(ui, source, time);
        String start = ui.t("You", "你") + (time.isEmpty() ? "" : " " + time);
        return source.text().isEmpty() ? start : start + " · " + source.text().replace('\n', ' ');
    }

    private static String routine(HermeshUi ui, HerProgressOrigin.Origin source, String time) {
        String prefix = source.text().isEmpty() ? ui.t("Scheduled task", "定时任务")
                : ui.t("Scheduled task “" + source.text() + "”", "定时任务「" + source.text() + "」");
        return time.isEmpty() ? prefix : prefix + ui.t(" · ", "· ") + time;
    }

    private static String when(View view, long at) {
        if (at <= 0) return "";
        int flags = DateUtils.FORMAT_SHOW_TIME;
        if (!DateUtils.isToday(at)) flags |= DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_ABBREV_MONTH;
        return DateUtils.formatDateTime(view.getContext(), at, flags);
    }
}
