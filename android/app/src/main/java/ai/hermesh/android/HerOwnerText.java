package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.icu.text.BreakIterator;
import android.icu.util.ULocale;
import android.widget.TextView;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static ai.hermesh.android.HermeshUi.*;

/** Keep a long owner message compact in the timeline, while its original remains selectable in a sheet. */
final class HerOwnerText {
    private static final int PREVIEW = 3_000;
    private final Activity activity;
    private final HermeshUi ui;
    private Open opened;

    HerOwnerText(Activity activity, HermeshUi ui) {
        this.activity = activity;
        this.ui = ui;
    }

    static String excerpt(String text) {
        if (text == null || text.length() <= PREVIEW) return null;
        BreakIterator graphemes = BreakIterator.getCharacterInstance(ULocale.ROOT);
        graphemes.setText(text);
        int end = graphemes.next(PREVIEW);
        return end == BreakIterator.DONE || end == text.length() ? null : text.substring(0, end) + "…";
    }

    TextView action(String full, BooleanSupplier current, HerReplyDraft.Message source, Supplier<?> quoteScope,
                    Consumer<String> reply, Consumer<String> mark) {
        return action(ui.t("Show All", "显示全部"), full, current, source, quoteScope, reply, mark);
    }

    TextView action(String label, String full, BooleanSupplier current, HerReplyDraft.Message source,
                    Supplier<?> quoteScope, Consumer<String> reply, Consumer<String> mark) {
        TextView show = ui.action(label, BLUE_INK, SURFACE, FAINT, null);
        show.setOnClickListener(view -> {
            if (view.isAttachedToWindow() && view.isShown()) show(full, current, source, quoteScope, reply, mark);
        });
        return show;
    }

    private void show(String full, BooleanSupplier current, HerReplyDraft.Message source, Supplier<?> quoteScope,
                      Consumer<String> reply, Consumer<String> mark) {
        if (full == null || full.isEmpty() || !current.getAsBoolean()
                || activity.isFinishing() || activity.isDestroyed()) return;
        dismiss();
        TextView words = ui.text(full, 16, INK, false);
        words.setTextIsSelectable(true);
        ui.pad(words, 20, 12, 20, 16);
        AlertDialog sheet = new AlertDialog.Builder(activity)
                .setTitle(ui.t("Select Text", "选择文本")).setView(ui.scroll(words))
                .setPositiveButton(ui.t("Done", "完成"), null).create();
        Open selected = new Open(sheet, current);
        opened = selected;
        if (source != null && quoteScope != null && reply != null && mark != null) {
            HerReplyDraft.installSelection(words, ui, source, () -> live(selected) ? quoteScope.get() : null,
                    picked -> pick(selected, picked, reply), picked -> pick(selected, picked, mark));
        }
        sheet.setOnDismissListener(d -> { if (opened == selected) opened = null; });
        sheet.show();
    }

    private boolean live(Open selected) {
        return opened == selected && selected.dialog.isShowing()
                && !activity.isFinishing() && !activity.isDestroyed() && selected.current.getAsBoolean();
    }

    private void pick(Open selected, String picked, Consumer<String> action) {
        if (!live(selected)) return;
        dismiss();
        action.accept(picked);
    }

    void refresh() {
        if (opened != null && !live(opened)) dismiss();
    }

    void dismiss() {
        Open old = opened;
        opened = null;
        if (old != null) old.dialog.dismiss();
    }

    private record Open(AlertDialog dialog, BooleanSupplier current) {}
}
