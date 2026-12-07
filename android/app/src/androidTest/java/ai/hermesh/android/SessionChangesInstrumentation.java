package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static ai.hermesh.android.HerService.fields;

final class SessionChangesInstrumentation {
    private static final String PATCH = """
            diff --git a/docs/copy me.md b/docs/copy me.md
            index 681a118..68b3e17 100644
            --- a/docs/copy me.md\t
            +++ b/docs/copy me.md\t
            @@ -3,2 +3,2 @@
             body
            -old
            +新
            diff --git a/image.bin b/image.bin
            Binary files a/image.bin and b/image.bin differ
            diff --git a/new.txt b/new.txt
            new file mode 100644
            --- /dev/null
            +++ b/new.txt
            @@ -0,0 +1,3 @@
            +the first line
            +mid""";
    private static final String NEXT = Integer.toString(PATCH.getBytes(StandardCharsets.UTF_8).length);
    private static final String SECOND = "second raw part — not part of a complete preview";

    private SessionChangesInstrumentation() {}

    static void verify(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        AtomicInteger reads = new AtomicInteger();
        AtomicBoolean live = new AtomicBoolean(true);
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        JSONObject session = fields("machineId", "fixture-machine", "sessionId", "fixture-session");
        SessionActions actions = new SessionActions(activity, (name, message) -> { }, (name, id, body) -> { }, envelope -> {
            try {
                require("fixture-owner".equals(envelope.opt("ownerId")) && "fixture-device".equals(envelope.opt("deviceKeyId")),
                        "every read must carry its checked workspace and device");
                JSONObject request = envelope.getJSONObject("request");
                require(session.getString("machineId").equals(request.opt("machineId")) &&
                        session.getString("sessionId").equals(request.opt("sessionId")), "wrong signed session target");
                return switch (reads.incrementAndGet()) {
                    case 1 -> {
                        require(!request.has("offset"), "the first page starts at zero");
                        yield fields("diff", PATCH, "files", new JSONArray(List.of(
                                        fields("path", "docs/copy me.md", "status", "M", "additions", 1, "deletions", 1),
                                        fields("path", "image.bin", "status", "M"),
                                        fields("path", "new.txt", "status", "A", "additions", 3),
                                        fields("path", "off-page.txt", "status", "D", "deletions", 5))),
                                "stat", fields("filesChanged", 4, "insertions", 4, "deletions", 6),
                                "truncated", true, "nextOffset", NEXT);
                    }
                    case 2 -> {
                        require(NEXT.equals(request.opt("offset")), "raw paging must send the original UTF-8 byte offset");
                        yield fields("diff", SECOND);
                    }
                    case 3 -> {
                        require(!request.has("offset"), "a new dialog must start at the first page");
                        started.countDown();
                        require(release.await(5, TimeUnit.SECONDS), "did not release stale read");
                        yield fields("diff", "", "files", new JSONArray(List.of(fields("path", "stale.txt"))));
                    }
                    default -> throw new AssertionError("unexpected read from local file or raw preview");
                };
            } catch (Throwable error) {
                failure.compareAndSet(null, error);
                throw error;
            }
        });
        String files = ui.t("Changed files", "更改的文件");
        String changed = "docs/copy me.md\n+1  /  −1";
        try {
            main(test, () -> actions.diff(session, "fixture-owner", "fixture-device", live::get));
            await(test, label(changed));
            main(test, () -> {
                click(changed);
                View contents = find(text -> text.toString().contains("4  │  -old") && text.toString().contains("4  │  +新"));
                require(contents instanceof TextView text && text.isTextSelectable()
                                && text.getText() instanceof Spanned spans && spans.getSpans(0, spans.length(), BackgroundColorSpan.class).length == 2,
                        "show only the selected file's numbered, highlighted changes");
                click(files);
                click("image.bin\n+0  /  −0");
                require(find(label(ui.t("Binary file. No text diff.", "二进制文件，没有文本差异。"))) != null,
                        "report binary file without pretending it has text");
                click(files);
                click("new.txt\n+3  /  −0");
                require(find(label(ui.t("Preview incomplete. Use the raw patch for more.", "预览不完整。请打开原始差异查看更多。"))) != null &&
                                find(text -> text.toString().contains("1  │  +the first line")) != null &&
                                find(text -> text.toString().contains("+mid")) == null, "hide the partial line and mark the preview incomplete");
                click(files);
                click("off-page.txt\n+0  /  −5");
                require(find(label(ui.t("No text preview on this patch page.", "此差异页没有文本预览。"))) != null,
                        "retain off-page files from the authoritative typed file list");
                click(files);
                click(ui.t("Raw patch", "原始差异"));
                require(find(label(PATCH)) != null && reads.get() == 1, "file and raw preview use the already-authorized page");
                click(ui.t("Next page", "下一页"));
            });
            await(test, label(SECOND));
            main(test, () -> {
                click(files);
                click(changed);
                require(find(label(SECOND)) == null && reads.get() == 2, "raw pages do not get merged into structured hunks");
                actions.dismissDiff();
                actions.diff(session, "fixture-owner", "fixture-device", live::get);
            });
            require(started.await(5, TimeUnit.SECONDS), "stale read should reach its held callback");
            main(test, () -> live.set(false));
            release.countDown();
            long deadline = SystemClock.uptimeMillis() + 5000;
            AtomicBoolean dismissed = new AtomicBoolean();
            do {
                main(test, () -> dismissed.set(find(label(ui.t("Workspace changes", "工作区差异"))) == null));
                if (dismissed.get()) break;
                SystemClock.sleep(30);
            } while (SystemClock.uptimeMillis() < deadline);
            require(dismissed.get(), "a response after workspace change must close the former dialog");
            main(test, () -> require(find(label("stale.txt\n+0  /  −0")) == null, "stale data reached the screen"));
            if (failure.get() != null) throw new AssertionError("invalid fixture request", failure.get());
        } finally {
            release.countDown();
            main(test, actions::close);
        }
    }

    private static Predicate<CharSequence> label(String exact) { return exact::contentEquals; }

    private static void click(String label) {
        View view = find(label(label), true);
        require(view != null && view.performClick(), "could not click " + label);
    }

    private static void await(Instrumentation test, Predicate<CharSequence> match) {
        long deadline = SystemClock.uptimeMillis() + 5000;
        AtomicBoolean found = new AtomicBoolean();
        do {
            main(test, () -> found.set(find(match) != null));
            if (found.get()) return;
            SystemClock.sleep(30);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("workspace change view did not arrive");
    }

    private static View find(Predicate<CharSequence> match) { return find(match, false); }

    private static View find(Predicate<CharSequence> match, boolean clickable) {
        List<View> roots = WindowInspector.getGlobalWindowViews();
        for (int i = roots.size() - 1; i >= 0; i--) {
            View view = find(roots.get(i), match, clickable);
            if (view != null) return view;
        }
        return null;
    }

    private static View find(View view, Predicate<CharSequence> match, boolean clickable) {
        if (!view.isShown()) return null;
        if (view instanceof TextView text && (!clickable || text.isClickable()) && match.test(text.getText())) return view;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View found = find(group.getChildAt(i), match, clickable);
            if (found != null) return found;
        }
        return null;
    }

    private static void main(Instrumentation test, Runnable action) {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        test.runOnMainSync(() -> { try { action.run(); } catch (Throwable error) { failure.set(error); } });
        test.waitForIdleSync();
        if (failure.get() != null) throw new AssertionError("workspace changes fixture failed", failure.get());
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
