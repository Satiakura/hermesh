package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ContextWrapper;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.text.Layout;
import android.text.Spannable;
import android.text.Spanned;
import android.text.style.ClickableSpan;
import android.text.style.StyleSpan;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;

/** Exercises the production transcript views without changing the user's clipboard or opening a browser. */
final class MarkdownInstrumentation {
    private static final String CODE = "  $ printf '<button>literal</button>'  \n";
    private static final String MESSAGE = """
            # Release notes

            **Bold** and *italic*
            remain on separate lines.

            3. First item
            4. Second item

            > A quoted note

            Read [the guide](https://example.org/guide?q=one). 见https://example.org/help，然后继续。

            [JS](javascript:alert%281%29) [file](file:///tmp/file) [internal](content://example.org/demo) [relative](/private)

            ![example alt text](https://example.org/private.png)

            <div onclick="alert(1)">literal HTML</div>

            | Name | Status | Notes | Reference |
            | --- | :---: | ---: | --- |
            | Demo | Ready | [View details](http://example.org/info) | A-01 |

            ```sh
            """ + CODE + "```\n";

    private MarkdownInstrumentation() {}

    static void run(Instrumentation instrumentation, Activity activity) {
        AtomicReference<Throwable> failed = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            try {
                verify(activity);
            } catch (Throwable failure) {
                failed.set(failure);
            }
        });
        if (failed.get() != null) throw new AssertionError("Markdown transcript smoke failed", failed.get());
    }

    private static void verify(Activity activity) {
        List<Intent> opened = new ArrayList<>();
        ContextWrapper observer = new ContextWrapper(activity) {
            @Override public void startActivity(Intent intent) { opened.add(new Intent(intent)); }
        };
        HermeshUi ui = new HermeshUi(observer);
        TranscriptViews transcript = new TranscriptViews(ui);
        View message = assistant(transcript, MESSAGE, false);
        layout(message, ui.dp(280));

        TextView heading = text(message, "Release notes");
        assertTrue(heading.isAccessibilityHeading() && heading.isTextSelectable(), "Markdown heading lost its semantics.");
        TextView prose = text(message, "Bold and italic\nremain on separate lines.");
        assertTrue(prose.isTextSelectable(), "Markdown prose is not selectable.");
        Spanned styled = (Spanned) prose.getText();
        boolean bold = false, italic = false;
        for (StyleSpan style : styled.getSpans(0, styled.length(), StyleSpan.class)) {
            bold |= style.getStyle() == Typeface.BOLD && "Bold".contentEquals(
                    styled.subSequence(styled.getSpanStart(style), styled.getSpanEnd(style)));
            italic |= style.getStyle() == Typeface.ITALIC && "italic".contentEquals(
                    styled.subSequence(styled.getSpanStart(style), styled.getSpanEnd(style)));
        }
        assertTrue(bold && italic, "Markdown emphasis did not apply to the intended text.");
        text(message, "3.");
        text(message, "4.");
        text(message, "A quoted note");
        text(message, "example alt text");
        text(message, "<div onclick=\"alert(1)\">literal HTML</div>");
        assertTrue(spans(text(message, "JS file internal relative")).length == 0, "Unsafe URI gained a clickable span.");
        assertTrue(spans(text(message, "example alt text")).length == 0, "An image URL became clickable.");
        assertTrue(opened.isEmpty(), "Markdown rendering automatically opened a URI.");

        TextView links = text(message, "Read the guide. 见https://example.org/help，然后继续。");
        assertTrue(links.isTextSelectable() && spans(links).length == 2, "Expected selectable explicit and bare links.");
        tapLink(links, "the guide");
        assertLink(opened, 1, "https://example.org/guide?q=one");
        tapLink(links, "https://example.org/help");
        assertLink(opened, 2, "https://example.org/help");

        TextView tableHead = text(message, "Status");
        assertTrue(tableHead.isAccessibilityHeading(), "Table header has no accessible heading.");
        HorizontalScrollView table = horizontalParent(tableHead);
        assertTrue(table.getWidth() < table.getChildAt(0).getWidth(), "Wide table does not overflow into its scroller.");
        table.scrollTo(ui.dp(90), 0);
        assertTrue(table.getScrollX() > 0, "Wide table cannot scroll horizontally.");
        tapLink(text(table, "View details"), "View details");
        assertLink(opened, 3, "http://example.org/info");

        TextView code = text(message, CODE);
        assertTrue(code.isTextSelectable() && horizontalParent(code) != null, "Fenced code must be selectable and scrollable.");
        assertTrue(text(message, ui.t("Copy code", "复制代码")).hasOnClickListeners(), "Fenced code has no copy action.");
        View streaming = assistant(transcript, "Still writing:\n\n~~~sh\n  echo sample  \n", true);
        text(streaming, "  echo sample  \n");
        text(streaming, ui.t("Copy code", "复制代码"));

        View tool = transcript.item(new JSONObject(Map.of("kind", "TURN_ITEM_KIND_TOOL_CALL",
                "toolName", "Demo tool", "output", "literal output")));
        TextView output = text(tool, "literal output");
        assertTrue(output.getParent() != null && !visibleInside(tool, output), "Tool output should start collapsed.");
        text(tool, "▸  Demo tool").performClick();
        assertTrue(visibleInside(tool, output), "Tool output did not expand.");
    }

    private static View assistant(TranscriptViews transcript, String source, boolean streaming) {
        return transcript.item(new JSONObject(Map.of("kind", "TURN_ITEM_KIND_ASSISTANT_MESSAGE",
                "text", source, "streaming", streaming)));
    }

    private static void layout(View view, int width) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        view.layout(0, 0, width, view.getMeasuredHeight());
    }

    private static void tapLink(TextView view, String label) {
        Spannable words = (Spannable) view.getText();
        int start = words.toString().indexOf(label);
        assertTrue(start >= 0, "Link label missing: " + label);
        int center = start + label.length() / 2;
        Layout layout = view.getLayout();
        int line = layout.getLineForOffset(center);
        float x = view.getTotalPaddingLeft() + layout.getPrimaryHorizontal(center) - view.getScrollX();
        float y = view.getTotalPaddingTop() + (layout.getLineTop(line) + layout.getLineBottom(line)) / 2f
                - view.getScrollY();
        long now = SystemClock.uptimeMillis();
        for (int action : new int[] {MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
            MotionEvent event = MotionEvent.obtain(now, now, action, x, y, 0);
            try {
                view.getMovementMethod().onTouchEvent(view, words, event);
            } finally {
                event.recycle();
            }
        }
    }

    private static void assertLink(List<Intent> opened, int count, String url) {
        assertTrue(opened.size() == count, "Expected exactly " + count + " opened links.");
        Intent result = opened.get(count - 1);
        assertTrue(Intent.ACTION_VIEW.equals(result.getAction()) && result.hasCategory(Intent.CATEGORY_BROWSABLE)
                && url.equals(result.getDataString()), "Incorrect external link destination.");
    }

    private static ClickableSpan[] spans(TextView view) {
        return view.getText() instanceof Spanned text ? text.getSpans(0, text.length(), ClickableSpan.class)
                : new ClickableSpan[0];
    }

    private static TextView text(View tree, String value) {
        TextView match = findText(tree, value);
        if (match == null) throw new AssertionError("No transcript text: " + value);
        return match;
    }

    private static TextView findText(View tree, String value) {
        if (tree instanceof TextView text && value.contentEquals(text.getText())) return text;
        if (tree instanceof ViewGroup group) {
            for (int n = 0; n < group.getChildCount(); n++) {
                TextView child = findText(group.getChildAt(n), value);
                if (child != null) return child;
            }
        }
        return null;
    }

    private static HorizontalScrollView horizontalParent(View view) {
        for (View current = view; current.getParent() instanceof View parent; current = parent) {
            if (parent instanceof HorizontalScrollView scroll) return scroll;
        }
        return null;
    }

    private static boolean visibleInside(View tree, View view) {
        for (View current = view; current != tree && current != null;
                current = current.getParent() instanceof View parent ? parent : null) {
            if (current.getVisibility() != View.VISIBLE) return false;
        }
        return true;
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
