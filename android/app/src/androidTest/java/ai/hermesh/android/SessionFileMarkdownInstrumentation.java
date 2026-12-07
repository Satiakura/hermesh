package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.text.style.ClickableSpan;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

final class SessionFileMarkdownInstrumentation {
    private static final String MACHINE = "fixture-machine", SESSION = "fixture-session", RUN = "fixture-turn";
    private static final String MARKDOWN = "docs/Release.MARKDOWN", PLAIN = "docs/plain.txt", LONG = "docs/long.md", STALE = "docs/stale.md";
    private static final String WORDS = "# Release notes\n\nSafe **details** with a [link](https://example.invalid) and ![Image](https://example.invalid/p.png).\n\n<script>unchecked()</script>\n";

    private SessionFileMarkdownInstrumentation() {}

    static void verify(Instrumentation test, Activity activity) throws Exception {
        AtomicReference<Fixture> created = new AtomicReference<>();
        main(test, () -> created.set(new Fixture(activity)));
        Fixture f = created.get();
        try {
            main(test, () -> f.open(MARKDOWN, 0));
            await(test, view -> view instanceof TextView text && text.isAccessibilityHeading()
                    && "Release notes".contentEquals(text.getText()), "native Markdown heading");
            main(test, () -> {
                View paragraph = find(label("Safe details with a link and Image."));
                require(paragraph instanceof TextView text && noLinks(text), "preview does not open a browser or load external images");
                require(find(view -> view instanceof TextView text && text.getText().toString().contains("<script>unchecked()</script>")) != null,
                        "raw HTML in a trusted file is displayed as text");
                require(find(label(f.ui.t("Save a copy", "保存副本"))) != null && find(label(f.ui.t("Share…", "分享…"))) != null,
                        "view modes preserve existing export/share actions");
                click(f.ui.t("Source", "源码"));
                require(find(label(WORDS)) instanceof TextView source && source.isTextSelectable(), "Source exposes the literal Markdown as selectable text");
                click(f.ui.t("Preview", "预览"));
                require(find(label("Release notes")) != null && f.rpcReads() == 1, "switching views only uses the authorized original response");
                f.open(MARKDOWN, 3);
            });
            await(test, label(WORDS), "the source for a line-qualified link");
            main(test, () -> {
                View words = find(label(WORDS));
                require(find(label(f.ui.t("Preview", "预览"))) != null && words instanceof TextView text
                        && text.getText() instanceof Spanned span && exactHighlight(span),
                        "line-qualified links open Source and preserve their precise range");
                f.open(PLAIN, 0);
            });
            await(test, label("# Literal command notes\n"), "plain text source");
            main(test, () -> {
                require(find(label(f.ui.t("Source", "源码"))) == null && find(label(f.ui.t("Preview", "预览"))) == null,
                        "a non-Markdown text file has no rendered view switch");
                f.open(LONG, 0);
            });
            await(test, label(f.ui.t("Rendered preview shortened. Open Source for more.", "渲染预览已截短，可打开源码查看更多内容。")), "bounded Markdown preview note");
            main(test, () -> {
                click(f.ui.t("Source", "源码"));
                require(find(view -> view instanceof TextView text && text.getText().toString().endsWith("Entire source tail")) != null,
                        "the tighter rendering cap does not discard the authorized Source text");
                f.open(STALE, 0);
            });
            require(f.started.await(5, TimeUnit.SECONDS), "stale response fixture did not reach ReadFile");
            main(test, () -> f.status.set(f.scope("another-owner")));
            f.unblock.countDown();
            await(test, view -> false, "scope switch discards the pending file", false, label(STALE));
            require(f.rpcReads() == 5, "exactly one ReadFile is made per selected file/version, including the canceled callback");
            if (f.error.get() != null) throw new AssertionError("invalid fixture RPC scope", f.error.get());
        } finally {
            f.unblock.countDown();
            main(test, f.files::close);
        }
    }

    private static boolean exactHighlight(Spanned words) {
        BackgroundColorSpan[] highlights = words.getSpans(0, words.length(), BackgroundColorSpan.class);
        return highlights.length == 1 && words.getSpanStart(highlights[0]) == SessionFiles.lineStart(WORDS, 3)
                && words.getSpanEnd(highlights[0]) == SessionFiles.lineStart(WORDS, 4);
    }

    private static boolean noLinks(TextView text) {
        return !(text.getText() instanceof Spanned span) || span.getSpans(0, span.length(), ClickableSpan.class).length == 0;
    }

    private static final class Fixture {
        final HermeshUi ui;
        final SessionFiles files;
        final AtomicReference<JSONObject> status = new AtomicReference<>();
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final ConcurrentLinkedQueue<String> reads = new ConcurrentLinkedQueue<>();
        final CountDownLatch started = new CountDownLatch(1), unblock = new CountDownLatch(1);

        Fixture(Activity activity) {
            ui = new HermeshUi(activity);
            status.set(scope("fixture-owner"));
            files = new SessionFiles(activity, ui, status::get, this::rpc);
        }

        JSONObject scope(String owner) {
            return HerService.fields("initialized", true, "ownerId", owner, "deviceKeyId", "fixture-device");
        }

        int rpcReads() { return reads.size(); }

        void open(String path, int line) {
            files.openLink(HerService.fields("machineId", MACHINE, "sessionId", SESSION), RUN, new SessionFileLink(path, line, 0));
        }

        JSONObject rpc(String procedure, JSONObject request) throws Exception {
            try {
                require(MACHINE.equals(request.opt("machineId")) && SESSION.equals(request.opt("sessionId")) && RUN.equals(request.opt("runId")),
                        "reopening or switching modes must never select a different machine, session or checkpoint");
                if (procedure.endsWith("/ResolveFiles")) {
                    String path = request.getJSONArray("paths").getString(0);
                    require(List.of(MARKDOWN, PLAIN, LONG, STALE).contains(path), "unexpected file path resolution");
                    return HerService.fields("files", new JSONArray(List.of(HerService.fields("asked", path, "path", path, "kind", "FILE_REF_KIND_FILE"))));
                }
                require(procedure.endsWith("/ReadFile"), "a rendered file never initiates extra network activity");
                String path = request.getString("path");
                reads.add(path);
                String words = switch (path) {
                    case MARKDOWN -> WORDS;
                    case PLAIN -> "# Literal command notes\n";
                    case LONG -> "preview line\n".repeat(405) + "Entire source tail";
                    case STALE -> {
                        started.countDown();
                        if (!unblock.await(5, TimeUnit.SECONDS)) throw new AssertionError("test did not release stale read");
                        yield "# Stale workspace content";
                    }
                    default -> throw new AssertionError("unrecognized preview path");
                };
                return HerService.fields("path", path, "kind", "FILE_CONTENT_KIND_TEXT", "text", words,
                        "size", words.length(), "turn", 4, "hash", "a".repeat(64));
            } catch (Throwable failure) {
                error.compareAndSet(null, failure);
                throw failure;
            }
        }
    }

    private static Predicate<View> label(String text) {
        return view -> view instanceof TextView label && text.contentEquals(label.getText());
    }

    private static void click(String text) {
        View found = find(view -> view.isClickable() && label(text).test(view));
        require(found != null && found.performClick(), "click " + text);
    }

    private static void await(Instrumentation test, Predicate<View> match, String detail) {
        await(test, match, detail, true, match);
    }

    private static void await(Instrumentation test, Predicate<View> match, String detail, boolean present, Predicate<View> absent) {
        long end = SystemClock.uptimeMillis() + 5000;
        AtomicReference<Boolean> ready = new AtomicReference<>(false);
        do {
            main(test, () -> ready.set(present ? find(match) != null : find(absent) == null));
            if (ready.get()) return;
            SystemClock.sleep(40);
        } while (SystemClock.uptimeMillis() < end);
        throw new AssertionError("Timed out waiting for " + detail);
    }

    private static View find(Predicate<View> match) {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int i = windows.size() - 1; i >= 0; i--) {
            View result = find(windows.get(i), match);
            if (result != null) return result;
        }
        return null;
    }

    private static View find(View view, Predicate<View> match) {
        if (!view.isShown()) return null;
        if (match.test(view)) return view;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View found = find(group.getChildAt(i), match);
            if (found != null) return found;
        }
        return null;
    }

    private static void main(Instrumentation test, Runnable work) {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        test.runOnMainSync(() -> { try { work.run(); } catch (Throwable error) { failure.set(error); } });
        test.waitForIdleSync();
        if (failure.get() != null) throw new AssertionError("Session file Markdown UI fixture failed", failure.get());
    }

    private static void require(boolean state, String problem) { if (!state) throw new AssertionError(problem); }
}
