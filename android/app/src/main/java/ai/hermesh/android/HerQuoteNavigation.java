package ai.hermesh.android;

import android.graphics.Rect;
import android.text.Layout;
import android.text.Spannable;
import android.text.SpannableString;
import android.text.style.BackgroundColorSpan;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static ai.hermesh.android.HermeshUi.AMBER_LIGHT;

/** Jumps from a visible quote to its loaded source in the same conversation. */
final class HerQuoteNavigation {
    private record Row(HerPage.Line line, View bubble, TextView words) {}
    private record Range(int start, int end) {}

    private final HermeshUi ui;
    private final ScrollView scroll;
    private final Supplier<HerReplyDraft.Target> current;
    private final BooleanSupplier hasEarlier;
    private final Consumer<String> notice;
    private final List<Row> rows = new ArrayList<>();
    private Runnable clearFlash;

    HerQuoteNavigation(HermeshUi ui, ScrollView scroll, Supplier<HerReplyDraft.Target> current,
                       BooleanSupplier hasEarlier, Consumer<String> notice) {
        this.ui = ui;
        this.scroll = scroll;
        this.current = current;
        this.hasEarlier = hasEarlier;
        this.notice = notice;
    }

    void clear() {
        clearHighlight();
        rows.clear();
    }

    void register(HerPage.Line line, View bubble, TextView words) {
        rows.add(new Row(line, bubble, words));
    }

    LinearLayout panel(HerPage.Line reply, HerReplyDraft.Quote quote) {
        LinearLayout panel = HerReplyDraft.panel(ui, quote);
        HerReplyDraft.Target scope = current.get();
        if (scope == null || !scope.valid()) return panel;
        String label = ui.t("Show original message", "查看原消息");
        panel.setFocusable(true);
        panel.setTooltipText(label);
        panel.setOnClickListener(v -> show(v, scope, reply, quote));
        panel.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host, android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.addAction(new android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction(
                        android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, label));
            }
        });
        return panel;
    }

    private void show(View chip, HerReplyDraft.Target scope, HerPage.Line reply, HerReplyDraft.Quote quote) {
        if (!chip.isAttachedToWindow() || !chip.isShown() || !scroll.isAttachedToWindow() || !scope.equals(current.get())
                || !reply.sentQuote().contains(quote) || !HerReplyDraft.validRef(quote.ref())) return;
        Row original = null;
        boolean foundReply = false, ambiguous = false;
        for (Row row : rows) {
            if (row.line == reply) {
                foundReply = true;
                break;
            }
            if (!quote.ref().equals(row.line.id())) continue;
            HerReplyDraft.Message source = row.line.quoteSource();
            if (original != null || source == null || !quote.ref().equals(source.ref())
                    || source.own() != quote.own()) ambiguous = true;
            else original = row;
        }
        if (!foundReply) return;
        if (original == null || ambiguous || !original.bubble.isAttachedToWindow()) {
            notice.accept(hasEarlier.getAsBoolean()
                    ? ui.t("The original message isn’t loaded. Try loading earlier messages.",
                           "原消息尚未加载。请尝试加载更早消息。")
                    : ui.t("The original message isn’t available here.", "当前对话中找不到原消息。"));
            return;
        }
        reveal(original, quote);
    }

    private void reveal(Row row, HerReplyDraft.Quote quote) {
        clearHighlight();
        Rect bounds = new Rect();
        TextView words = row.words;
        Range range = quote.partial() && words != null ? range(words.getText().toString(), quote.text()) : null;
        if (range != null) {
            CharSequence saved = words.getText();
            SpannableString marked = new SpannableString(saved);
            marked.setSpan(new BackgroundColorSpan(ui.color(AMBER_LIGHT)), range.start, range.end,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            Layout layout = words.getLayout();
            if (layout != null) {
                int line = layout.getLineForOffset(range.start);
                bounds.set(0, words.getTotalPaddingTop() + layout.getLineTop(line), words.getWidth(),
                        words.getTotalPaddingTop() + layout.getLineBottom(line));
                scroll.offsetDescendantRectToMyCoords(words, bounds);
            }
            words.setText(marked);
            clearFlash = () -> words.setText(saved);
        } else {
            row.bubble.setActivated(true);
            clearFlash = () -> row.bubble.setActivated(false);
        }
        if (bounds.isEmpty()) {
            row.bubble.getDrawingRect(bounds);
            scroll.offsetDescendantRectToMyCoords(row.bubble, bounds);
        }
        scroll.scrollTo(0, Math.max(0, bounds.centerY() - scroll.getHeight() / 2));
        row.bubble.announceForAccessibility(ui.t("Original message", "原消息"));
        Runnable shown = clearFlash;
        row.bubble.postDelayed(() -> { if (shown == clearFlash) clearHighlight(); }, 1800);
    }

    private void clearHighlight() {
        if (clearFlash != null) clearFlash.run();
        clearFlash = null;
    }

    private static Range range(String words, String quote) {
        if (quote.isEmpty()) return null;
        int start = words.indexOf(quote);
        if (start < 0 && quote.contains("\n") && !quote.contains("\r") && words.contains("\r\n")) {
            quote = quote.replace("\n", "\r\n");
            start = words.indexOf(quote);
        }
        return start >= 0 && words.indexOf(quote, start + 1) < 0 ? new Range(start, start + quote.length()) : null;
    }
}
