package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;

import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.PersistableBundle;
import android.text.Layout;
import android.text.Spannable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.method.LinkMovementMethod;
import android.text.style.BackgroundColorSpan;
import android.text.style.ClickableSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.StrikethroughSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.commonmark.ext.gfm.tables.TableBlock;
import org.commonmark.ext.gfm.tables.TableCell;
import org.commonmark.ext.gfm.tables.TableHead;
import org.commonmark.ext.gfm.tables.TableRow;
import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.ext.gfm.strikethrough.Strikethrough;
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension;
import org.commonmark.ext.task.list.items.TaskListItemMarker;
import org.commonmark.ext.task.list.items.TaskListItemsExtension;
import org.commonmark.node.BlockQuote;
import org.commonmark.node.BulletList;
import org.commonmark.node.Code;
import org.commonmark.node.Emphasis;
import org.commonmark.node.FencedCodeBlock;
import org.commonmark.node.HardLineBreak;
import org.commonmark.node.Heading;
import org.commonmark.node.HtmlBlock;
import org.commonmark.node.HtmlInline;
import org.commonmark.node.Image;
import org.commonmark.node.IndentedCodeBlock;
import org.commonmark.node.Link;
import org.commonmark.node.ListItem;
import org.commonmark.node.Node;
import org.commonmark.node.OrderedList;
import org.commonmark.node.Paragraph;
import org.commonmark.node.SoftLineBreak;
import org.commonmark.node.StrongEmphasis;
import org.commonmark.node.Text;
import org.commonmark.node.ThematicBreak;
import org.commonmark.parser.Parser;

/** Maps the parsed Markdown tree onto views. Markup is never interpreted as HTML. */
final class MarkdownMessage {
    private static final Parser PARSER = Parser.builder()
            .extensions(List.of(TablesExtension.create(), StrikethroughExtension.create(), TaskListItemsExtension.create()))
            .maxOpenBlockParsers(48)
            .maxInlineNesting(32)
            .build();
    private static final Pattern BARE_LINK = Pattern.compile(
            "(?i)(?<![A-Za-z0-9_])(?:https?://|www\\.)"
                    + "[^\\s<>\"\\p{Z}\\p{Cc}\\u3000-\\u30FF\\u3130-\\u318F\\u3400-\\u9FFF\\uAC00-\\uD7AF\\uFF00-\\uFFEF]+");
    private static final LinkMovementMethod LINKS = new VisibleLinkMovement();
    private final HermeshUi ui;
    private final Consumer<SessionFileLink> openFile;
    private final Consumer<SessionInfoPage.Ref> openSession;
    private final boolean linkActions;

    MarkdownMessage(HermeshUi ui) { this(ui, null); }

    MarkdownMessage(HermeshUi ui, Consumer<SessionFileLink> openFile) {
        this(ui, openFile, null);
    }

    MarkdownMessage(HermeshUi ui, Consumer<SessionFileLink> openFile, Consumer<SessionInfoPage.Ref> openSession) {
        this(ui, openFile, openSession, true);
    }

    static MarkdownMessage passive(HermeshUi ui) {
        return new MarkdownMessage(ui, null, null, false);
    }

    private MarkdownMessage(HermeshUi ui, Consumer<SessionFileLink> openFile, Consumer<SessionInfoPage.Ref> openSession,
                            boolean linkActions) {
        this.ui = ui;
        this.openFile = openFile;
        this.openSession = openSession;
        this.linkActions = linkActions;
    }

    void render(LinearLayout parent, String markdown) {
        renderBlocks(parent, PARSER.parse(markdown));
    }

    /** Render bounded chat prose only when it has markup. Plain or unusually large messages stay as native text. */
    boolean renderFormatted(LinearLayout parent, String markdown) {
        if (markdown.length() > 24_000) return false;
        Node document = PARSER.parse(markdown);
        boolean formatted = false;
        int count = 0;
        for (Node node = document.getFirstChild(); node != null; ) {
            if (++count > 512) return false;
            formatted |= node instanceof Heading || node instanceof BulletList || node instanceof OrderedList
                    || node instanceof FencedCodeBlock || node instanceof IndentedCodeBlock || node instanceof BlockQuote
                    || node instanceof ThematicBreak || node instanceof TableBlock || node instanceof Emphasis
                    || node instanceof StrongEmphasis || node instanceof Strikethrough || node instanceof Link
                    || node instanceof Image || node instanceof Code;
            if (node.getFirstChild() != null) {
                node = node.getFirstChild();
            } else {
                while (node != document && node.getNext() == null) node = node.getParent();
                node = node == document ? null : node.getNext();
            }
        }
        if (formatted) renderBlocks(parent, document);
        return formatted;
    }

    private void renderBlocks(LinearLayout parent, Node document) {
        boolean first = true;
        for (Node child = document.getFirstChild(); child != null; child = child.getNext()) {
            View view = block(child);
            if (view == null) continue;
            if (!first) ui.space(parent, 9);
            ui.add(parent, view, MATCH, WRAP);
            first = false;
        }
    }

    private View block(Node node) {
        if (node instanceof Paragraph) return selectable(inlines(node), 15, INK, false);
        if (node instanceof Heading heading) {
            TextView text = selectable(inlines(node), heading.getLevel() < 3 ? 20 : 17, INK, true);
            text.setAccessibilityHeading(true);
            return text;
        }
        if (node instanceof FencedCodeBlock code) {
            String info = code.getInfo();
            String language = info == null ? "" : info.trim().split("\\s+", 2)[0];
            return code(language, code.getLiteral());
        }
        if (node instanceof IndentedCodeBlock code) return code("", code.getLiteral());
        if (node instanceof BlockQuote) {
            LinearLayout quote = ui.card(LIGHT, 0, 12);
            renderBlocks(quote, node);
            return quote;
        }
        if (node instanceof OrderedList ordered) {
            Integer start = ordered.getMarkerStartNumber();
            return list(node, start == null ? 1 : start, true);
        }
        if (node instanceof BulletList) return list(node, 0, false);
        if (node instanceof TableBlock) return table(node);
        if (node instanceof HtmlBlock html) return selectable(html.getLiteral(), 15, INK, false);
        if (node instanceof ThematicBreak) {
            View divider = ui.column();
            divider.setBackgroundColor(ui.fill(FAINT));
            divider.setMinimumHeight(ui.dp(1));
            divider.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            return divider;
        }
        return null;
    }

    private View list(Node node, int start, boolean ordered) {
        LinearLayout list = ui.column();
        int number = start;
        for (Node child = node.getFirstChild(); child != null; child = child.getNext()) {
            if (!(child instanceof ListItem)) continue;
            if (list.getChildCount() != 0) ui.space(list, 5);
            LinearLayout row = ui.row();
            row.setGravity(Gravity.TOP);
            String numberOrBullet = ordered ? number++ + "." : "•";
            TaskListItemMarker task = child.getFirstChild() instanceof TaskListItemMarker mark ? mark : null;
            TextView marker = ui.text(task == null ? numberOrBullet : task.isChecked() ? "✓" : "□", 15, MUTED, true);
            if (task != null) marker.setContentDescription(task.isChecked()
                    ? ui.t("Completed task", "已完成任务") : ui.t("Incomplete task", "未完成任务"));
            marker.setGravity(Gravity.END);
            ui.add(row, marker, ordered ? WRAP : 16, WRAP);
            ui.space(row, 8);
            LinearLayout words = ui.column();
            renderBlocks(words, child);
            ui.flex(row, words);
            ui.add(list, row, MATCH, WRAP);
        }
        return list;
    }

    private View table(Node table) {
        LinearLayout grid = ui.column();
        for (Node section = table.getFirstChild(); section != null; section = section.getNext()) {
            boolean header = section instanceof TableHead;
            for (Node item = section.getFirstChild(); item != null; item = item.getNext()) {
                if (!(item instanceof TableRow)) continue;
                if (grid.getChildCount() != 0) {
                    View divider = new View(grid.getContext());
                    divider.setBackgroundColor(ui.fill(FAINT));
                    ui.add(grid, divider, MATCH, 1);
                }
                LinearLayout row = ui.row();
                row.setGravity(Gravity.TOP);
                row.setBackgroundColor(ui.fill(header ? BLUE_LIGHT : SURFACE));
                for (Node node = item.getFirstChild(); node != null; node = node.getNext()) {
                    TableCell cell = (TableCell) node;
                    TextView content = selectable(inlines(cell), 14, INK, header);
                    if (cell.getAlignment() == TableCell.Alignment.RIGHT) content.setGravity(Gravity.RIGHT);
                    else if (cell.getAlignment() == TableCell.Alignment.CENTER) content.setGravity(Gravity.CENTER_HORIZONTAL);
                    if (header) content.setAccessibilityHeading(true);
                    ui.pad(content, 11, 9, 11, 9);
                    ui.add(row, content, 148, WRAP);
                }
                ui.add(grid, row, MATCH, WRAP);
            }
        }
        HorizontalScrollView scroller = horizontal(grid);
        scroller.setBackground(ui.shape(SURFACE, 10, FAINT));
        scroller.setClipToOutline(true);
        return scroller;
    }

    View code(String language, String text) {
        LinearLayout block = ui.card(DARK, 0, 11);
        LinearLayout header = ui.row();
        String label = language.isEmpty() ? ui.t("Code", "代码") : language;
        TextView languageView = ui.eyebrow(label, PALE);
        ui.limit(languageView, 1);
        ui.flex(header, languageView);
        if (!text.isEmpty()) {
            TextView copy = ui.action(ui.t("Copy code", "复制代码"), SURFACE, 0xff293052, 0,
                    () -> copy(block.getContext(), ui.t("Code", "代码"), text));
            ui.add(header, copy, WRAP, WRAP);
        }
        ui.add(block, header, MATCH, WRAP);
        if (!text.isEmpty()) {
            ui.space(block, 5);
            TextView code = selectable(text, 13, SURFACE, false);
            code.setTypeface(Typeface.MONOSPACE);
            code.setHorizontallyScrolling(true);
            ui.add(block, horizontal(code), MATCH, WRAP);
        }
        return block;
    }

    private HorizontalScrollView horizontal(View content) {
        HorizontalScrollView scroll = new HorizontalScrollView(content.getContext());
        scroll.addView(content, new HorizontalScrollView.LayoutParams(WRAP, WRAP));
        return scroll;
    }

    TextView selectable(CharSequence value, int size, int color, boolean strong) {
        TextView text = ui.text(value, size, color, strong);
        text.setTextIsSelectable(true);
        text.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);
        if (value instanceof Spanned spans && spans.getSpans(0, value.length(), ClickableSpan.class).length != 0) {
            text.setMovementMethod(LINKS);
        }
        return text;
    }

    void copy(Context context, String label, String text) {
        ClipboardManager clipboard = context.getSystemService(ClipboardManager.class);
        if (clipboard == null) return;
        ClipData clip = ClipData.newPlainText(label, text);
        PersistableBundle metadata = new PersistableBundle();
        metadata.putBoolean("android.content.extra.IS_SENSITIVE", true);
        clip.getDescription().setExtras(metadata);
        try {
            clipboard.setPrimaryClip(clip);
            if (Build.VERSION.SDK_INT < 33) Toast.makeText(context, ui.t("Copied", "已复制"), Toast.LENGTH_SHORT).show();
        } catch (RuntimeException e) {
            Toast.makeText(context, ui.t("Couldn’t copy to the clipboard", "无法复制到剪贴板"), Toast.LENGTH_SHORT).show();
        }
    }

    private SpannableStringBuilder inlines(Node block) {
        SpannableStringBuilder out = new SpannableStringBuilder();
        appendChildren(out, block, linkActions);
        return out;
    }

    private void appendChildren(SpannableStringBuilder out, Node parent, boolean canLink) {
        for (Node node = parent.getFirstChild(); node != null; node = node.getNext()) {
            int start = out.length();
            if (node instanceof Text text) {
                if (canLink) appendBareLinks(out, text.getLiteral());
                else out.append(text.getLiteral());
            } else if (node instanceof Code code) {
                out.append(code.getLiteral());
                span(out, start, new TypefaceSpan("monospace"));
                span(out, start, new BackgroundColorSpan(ui.fill(BLUE_LIGHT)));
                span(out, start, new ForegroundColorSpan(ui.color(BLUE_INK)));
                if (canLink) addFileLink(out, start, out.length(), code.getLiteral(), true);
            } else if (node instanceof SoftLineBreak || node instanceof HardLineBreak) {
                out.append('\n');
            } else if (node instanceof HtmlInline html) {
                out.append(html.getLiteral());
            } else if (node instanceof Image) {
                appendChildren(out, node, false);
                if (out.length() == start) out.append(ui.t("Image", "图片"));
            } else if (node instanceof Link link) {
                appendChildren(out, node, false);
                if (canLink && !webLink(out, start, out.length(), link.getDestination())) {
                    SessionInfoPage.Ref session = openSession == null ? null
                            : SessionInfoPage.Ref.parse(link.getDestination());
                    if (session == null) addFileLink(out, start, out.length(), link.getDestination(), false);
                    else if (out.length() > start) out.setSpan(new ClickableSpan() {
                        @Override public void onClick(View view) { openSession.accept(session); }
                    }, start, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
            } else {
                appendChildren(out, node, canLink);
                if (node instanceof StrongEmphasis) span(out, start, new StyleSpan(Typeface.BOLD));
                if (node instanceof Emphasis) span(out, start, new StyleSpan(Typeface.ITALIC));
                if (node instanceof Strikethrough) span(out, start, new StrikethroughSpan());
            }
        }
    }

    private void appendBareLinks(SpannableStringBuilder out, String text) {
        Matcher matcher = BARE_LINK.matcher(text);
        int from = 0;
        while (matcher.find()) {
            out.append(text, from, matcher.start());
            int start = out.length(), end = matcher.end();
            while (end > matcher.start() && ".,!?;:".indexOf(text.charAt(end - 1)) >= 0) end--;
            String candidate = text.substring(matcher.start(), end);
            int parentheses = 0;
            for (int i = 0; i < candidate.length(); i++) {
                if (candidate.charAt(i) == '(') parentheses++;
                else if (candidate.charAt(i) == ')') parentheses--;
            }
            while (parentheses < 0 && end > matcher.start() && text.charAt(end - 1) == ')') {
                end--;
                parentheses++;
            }
            candidate = text.substring(matcher.start(), end);
            out.append(candidate);
            String destination = candidate.regionMatches(true, 0, "www.", 0, 4) ? "https://" + candidate : candidate;
            webLink(out, start, out.length(), destination);
            out.append(text, end, matcher.end());
            from = matcher.end();
        }
        out.append(text, from, text.length());
    }

    private static void span(SpannableStringBuilder out, int start, Object style) {
        if (out.length() > start) out.setSpan(style, start, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    private void addFileLink(SpannableStringBuilder out, int start, int end, String target, boolean inferred) {
        if (openFile == null || end <= start) return;
        SessionFileLink candidate = SessionFileLink.parse(target, inferred);
        if (candidate == null) return;
        out.setSpan(new ClickableSpan() {
            @Override public void onClick(View view) { openFile.accept(candidate); }
        }, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    private static boolean webLink(SpannableStringBuilder out, int start, int end, String destination) {
        Uri url = safeWebLink(destination);
        if (url != null && end > start) {
            out.setSpan(new ClickableSpan() {
                @Override public void onClick(View view) {
                    try {
                        view.getContext().startActivity(new Intent(Intent.ACTION_VIEW, url)
                                .addCategory(Intent.CATEGORY_BROWSABLE));
                    } catch (ActivityNotFoundException | SecurityException ignored) {
                        // The text remains available to select and copy if no browser opened it.
                    }
                }
            }, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            return true;
        }
        return false;
    }

    private static Uri safeWebLink(String destination) {
        if (destination == null) return null;
        try {
            URI parsed = new URI(destination);
            if (parsed.getHost() == null || parsed.getUserInfo() != null) return null;
            String scheme = parsed.getScheme();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) return null;
            return Uri.parse(parsed.toASCIIString()).normalizeScheme();
        } catch (URISyntaxException invalid) {
            return null;
        }
    }

    /** Older Android releases otherwise treat whitespace after a trailing link as part of it. */
    private static final class VisibleLinkMovement extends LinkMovementMethod {
        @Override public boolean onTouchEvent(TextView view, Spannable text, MotionEvent event) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_UP) {
                Layout layout = view.getLayout();
                if (layout != null) {
                    float x = event.getX() - view.getTotalPaddingLeft() + view.getScrollX();
                    float y = event.getY() - view.getTotalPaddingTop() + view.getScrollY();
                    if (y < 0 || y >= layout.getHeight()) return false;
                    int line = layout.getLineForVertical((int) y);
                    if (x < layout.getLineLeft(line) || x >= layout.getLineRight(line)) return false;
                }
            }
            return super.onTouchEvent(view, text, event);
        }
    }
}
