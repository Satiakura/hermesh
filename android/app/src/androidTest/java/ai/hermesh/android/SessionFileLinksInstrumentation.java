package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.text.Spanned;
import android.text.style.ClickableSpan;
import android.text.style.StrikethroughSpan;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

final class SessionFileLinksInstrumentation {
    private record Opened(String run, SessionFileLink link) {}

    private SessionFileLinksInstrumentation() {}

    static void run(Instrumentation instrumentation, Activity activity) {
        AtomicReference<Throwable> problem = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            try {
                verify(activity);
            } catch (Throwable error) {
                problem.set(error);
            }
        });
        if (problem.get() != null) throw new AssertionError("Session file links and details smoke failed", problem.get());
    }

    private static void verify(Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        List<Opened> opened = new ArrayList<>();
        TranscriptViews transcript = new TranscriptViews(ui);
        transcript.setSessionFileLinks((run, link) -> opened.add(new Opened(run, link)));
        String message = """
                Read [release](./docs/Release%20Notes.md#L12-L18) and `src/Main.java:42`.

                [parent](%2e%2e/secret.txt) [absolute](/etc/hosts) [scheme](file:///tmp/a) `cat src/Main.java`

                - [x] Checked
                - [ ] Open

                This is ~~obsolete~~.
                """;
        View tree = transcript.item(new JSONObject(Map.of("kind", "TURN_ITEM_KIND_ASSISTANT_MESSAGE",
                "runId", "turn-7", "text", message)));
        require(opened.isEmpty(), "File resolution was triggered before a tap.");
        TextView first = text(tree, "Read release and src/Main.java:42.");
        ClickableSpan[] links = spans(first);
        require(links.length == 2, "Expected only the explicit and inline-code workspace links.");
        Arrays.sort(links, Comparator.comparingInt(((Spanned) first.getText())::getSpanStart));
        for (ClickableSpan link : links) link.onClick(first);
        SessionFileLink release = new SessionFileLink("docs/Release Notes.md", 12, 18);
        require(opened.get(0).equals(new Opened("turn-7", release)), "The workspace path, line range or turn changed.");
        require(opened.get(1).equals(new Opened("turn-7", new SessionFileLink("src/Main.java", 42, 0))),
                "The inline path and line did not reach the session viewer.");
        require(spans(text(tree, "parent absolute scheme cat src/Main.java")).length == 0,
                "An unsafe path or a shell fragment gained a session link.");
        require(text(tree, "✓") != null && text(tree, "□") != null
                && text(tree, "Checked") != null && text(tree, "Open") != null,
                "GFM tasks did not render literal check states.");
        Spanned obsolete = (Spanned) text(tree, "This is obsolete.").getText();
        require(obsolete.getSpans(0, obsolete.length(), StrikethroughSpan.class).length == 1,
                "GFM strikethrough did not render.");

        String path = release.path();
        require(release.resolvedKind(resolution(path, path, "FILE_REF_KIND_FILE")) == SessionFileLink.Kind.FILE,
                "Exact file resolver result was not usable.");
        require(release.resolvedKind(resolution(path, path, "FILE_REF_KIND_FOLDER")) == SessionFileLink.Kind.INVALID,
                "Line anchors are invalid for folders.");
        require(release.resolvedKind(resolution(path, "../outside", "FILE_REF_KIND_FILE")) == SessionFileLink.Kind.INVALID
                && release.resolvedKind(resolution(path, path, "FILE_REF_KIND_MISSING")) == SessionFileLink.Kind.INVALID
                && release.resolvedKind(resolution(path, path, "FILE_REF_KIND_OUTSIDE")) == SessionFileLink.Kind.INVALID,
                "A mismatched, outside or missing result was usable.");
        for (String bad : List.of("..%2fsecret", "docs/../secret", "docs/.GIT/config", "C:/Users/test.txt",
                "//host/share/a.txt", "docs/%252e%252e/sensitive", "src/nul.txt", "src/a.java#L8-L7",
                "src/a.java#L0", "src/a.java?open", "src/a.java%00")) {
            require(SessionFileLink.parse(bad, false) == null, "Unsafe file reference allowed: " + bad);
        }

        View changed = transcript.item(new JSONObject(Map.of("kind", "TURN_ITEM_KIND_FILE_CHANGE",
                "runId", "turn-8", "filePath", "docs/guide.md", "diff", "+Draft")));
        text(changed, "▸  docs/guide.md").performClick();
        text(changed, ui.t("Open session file", "打开会话文件")).performClick();
        require(opened.get(2).equals(new Opened("turn-8", new SessionFileLink("docs/guide.md", 0, 0))),
                "File change did not route to its own turn.");

        View detail = transcript.item(new JSONObject(Map.of("kind", "TURN_ITEM_KIND_COMMAND_EXECUTION",
                "runId", "turn-8", "toolName", "Sample tool", "command", "sample command",
                "input", "sample input", "output", "sample output", "outputTruncated", true, "exitCode", 2)));
        TextView output = text(detail, "sample output");
        require(!visibleInside(detail, output), "Tool output was not collapsed.");
        text(detail, "▸  Sample tool · " + ui.t("Exit ", "退出码 ") + "2").performClick();
        require(visibleInside(detail, output) && text(detail, "sample command") != null && text(detail, "sample input") != null
                && text(detail, ui.t("Output", "输出").toUpperCase(Locale.ROOT)) != null
                && text(detail, ui.t("Preview shortened on the machine", "远程环境已截短预览")) != null,
                "Command, input and output did not render as separate, read-only details.");
    }

    private static JSONObject resolution(String asked, String path, String kind) {
        return new JSONObject(Map.of("files", new JSONArray().put(new JSONObject(
                Map.of("asked", asked, "path", path, "kind", kind)))));
    }

    private static ClickableSpan[] spans(TextView view) {
        return view.getText() instanceof Spanned text ? text.getSpans(0, text.length(), ClickableSpan.class)
                : new ClickableSpan[0];
    }

    private static TextView text(View view, String value) {
        TextView found = find(view, value);
        if (found == null) throw new AssertionError("Missing transcript text: " + value);
        return found;
    }

    private static TextView find(View view, String value) {
        if (view instanceof TextView text && value.contentEquals(text.getText())) return text;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            TextView found = find(group.getChildAt(i), value);
            if (found != null) return found;
        }
        return null;
    }

    private static boolean visibleInside(View root, View view) {
        for (View at = view; at != root; at = (View) at.getParent()) {
            if (at.getVisibility() != View.VISIBLE) return false;
        }
        return true;
    }

    private static void require(boolean condition, String problem) {
        if (!condition) throw new AssertionError(problem);
    }
}
