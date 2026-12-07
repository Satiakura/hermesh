package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static ai.hermesh.android.HermeshUi.*;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

final class CodingAttachmentPreviewInstrumentation {
    private static final String DOCUMENT = "Fixture report.markdown", FIRST = "First local picture.png",
            SECOND = "Second local picture.png", TAMPERED = "Invalid staged.txt", LATE = "Late staged.txt";

    static void run(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        Path scratch = Files.createTempDirectory(activity.getNoBackupFilesDir().toPath(), "coding-preview-fixture-");
        CodingDrafts.AttachmentDraft current = CodingDrafts.AttachmentDraft.open(scratch.toFile(), "owner-a", "draft-a");
        CodingDrafts.AttachmentDraft other = CodingDrafts.AttachmentDraft.open(scratch.toFile(), "owner-b", "draft-b");
        SessionAttachments[] controller = {null};
        AlertDialog[] composer = {null};
        LinearLayout[] rows = {null};
        CountDownLatch readingLate = new CountDownLatch(1), finishLate = new CountDownLatch(1), finishedLate = new CountDownLatch(1);
        try {
            save(scratch, current, DOCUMENT, "application/octet-stream", ("# Verified draft heading\n\n"
                    + "[Safe local link label](https://example.invalid)\n\n![blocked pixels](https://example.invalid/pixel.png)")
                    .getBytes(StandardCharsets.UTF_8));
            save(scratch, current, FIRST, "image/png", image(Color.RED));
            save(scratch, current, SECOND, "image/png", image(Color.BLUE));
            save(scratch, current, TAMPERED, "text/plain", "Before".getBytes(StandardCharsets.UTF_8));
            save(scratch, current, LATE, "text/plain", "No prior draft bytes".getBytes(StandardCharsets.UTF_8));
            save(scratch, other, "Other owner's attachment.txt", "text/plain", "Other owner".getBytes(StandardCharsets.UTF_8));
            File damaged = current.read().stream().filter(entry -> TAMPERED.equals(entry.name)).findFirst().orElseThrow().file;
            try (RandomAccessFile corrupt = new RandomAccessFile(damaged, "rw")) { corrupt.writeByte('X'); }
            JSONObject caps = new JSONObject().put("supportsFiles", true).put("supportsImages", true);
            onMain(test, () -> {
                rows[0] = ui.column();
                controller[0] = new SessionAttachments(activity, () -> controller[0].render(rows[0], true),
                        message -> { throw new AssertionError(message); }, (draft, entry) -> {
                    require(draft.equals(current), "Preview tried reading a different draft.");
                    require(android.os.Looper.myLooper() != android.os.Looper.getMainLooper(), "File read on the UI thread.");
                    if (!LATE.equals(entry.name)) return SessionAttachments.readPreview(draft, entry);
                    readingLate.countDown();
                    awaitWorker(finishLate);
                    finishedLate.countDown();
                    return new ConversationMedia.Preview(null, "Late worker text must not show", false);
                });
                controller[0].configure(caps);
                controller[0].bindDraft(current);
                controller[0].render(rows[0], true);
                composer[0] = new AlertDialog.Builder(activity).setTitle("Coding attachment fixture")
                        .setView(ui.scroll(rows[0])).show();
            });
            click(test, desc(ui.t("Preview attachment ", "预览附件 ") + DOCUMENT), "open staged Markdown");
            onControl(test, text("Verified draft heading"), view -> require(view instanceof TextView title && title.isAccessibilityHeading()
                    && findInWindow(view, item -> item instanceof ImageView
                            && "blocked pixels".contentEquals(item.getContentDescription() == null ? "" : item.getContentDescription())) == null
                    && findInWindow(view, item -> item instanceof TextView words && "Safe local link label".contentEquals(words.getText())
                            && words.getText() instanceof android.text.Spanned spanned
                            && spanned.getSpans(0, spanned.length(), android.text.style.ClickableSpan.class).length > 0) == null,
                    "Rendered text activated a remote URL/picture or lost its heading."), "validated Markdown content");
            click(test, text(ui.t("Close", "关闭")), "close document preview");
            click(test, desc(ui.t("Preview attachment ", "预览附件 ") + SECOND), "open second image");
            onControl(test, item -> item instanceof ImageView && desc(SECOND).test(item), view ->
                    require(findInWindow(view, text("2 / 2")) != null, "Selected picture index/order was wrong."), "second raster");
            click(test, text(ui.t("Previous image", "上一张图片")), "previous staged image");
            onControl(test, item -> item instanceof ImageView && desc(FIRST).test(item), view ->
                    require(findInWindow(view, text("1 / 2")) != null, "Previous picture was out of order."), "first raster");
            click(test, desc(ui.t("Close", "关闭")), "close local picture gallery");
            click(test, desc(ui.t("Preview attachment ", "预览附件 ") + TAMPERED), "open tampered record");
            onControl(test, text(ui.t("The attachment could not be verified.", "附件无法通过校验。")), view ->
                    require(findInWindow(view, text("Xefore")) == null, "Tampered draft bytes were shown."), "digest rejection");
            click(test, text(ui.t("Close", "关闭")), "close verification error");
            require(current.read().size() == 5, "Preview must leave every draft entry untouched.");
            click(test, desc(ui.t("Remove attachment ", "移除附件 ") + FIRST), "remove one distinct attachment");
            require(current.read().size() == 4 && current.read().stream().noneMatch(entry -> FIRST.equals(entry.name)),
                    "Remove did not affect only the selected draft item.");
            click(test, desc(ui.t("Preview attachment ", "预览附件 ") + LATE), "start slow staged read");
            require(readingLate.await(3, TimeUnit.SECONDS), "Delayed worker did not start.");
            onMain(test, () -> {
                controller[0].bindDraft(other);
                controller[0].render(rows[0], true);
            });
            finishLate.countDown();
            require(finishedLate.await(3, TimeUnit.SECONDS), "Delayed worker did not finish.");
            test.waitForIdleSync();
            onMain(test, () -> require(find(rows[0], text("Other owner's attachment.txt")) != null
                    && find(rows[0], text(LATE)) == null && windowControl(text("Late worker text must not show")) == null,
                    "A completed read from the stale draft reappeared after account selection changed."));
            require(other.read().size() == 1 && current.read().size() == 4, "Switching preview scope changed draft storage.");
        } finally {
            finishLate.countDown();
            onMain(test, () -> {
                if (controller[0] != null) controller[0].close();
                if (composer[0] != null) composer[0].dismiss();
            });
            try (var files = Files.walk(scratch)) {
                for (Path path : files.sorted(Comparator.reverseOrder()).toArray(Path[]::new)) Files.deleteIfExists(path);
            }
        }
    }

    private static void save(Path root, CodingDrafts.AttachmentDraft draft, String name, String mime, byte[] data)
            throws IOException {
        Path staged = Files.createTempFile(root, "attachment-", ".tmp");
        try {
            Files.write(staged, data);
            require(draft.add(new SessionAttachments.Entry(staged.toFile(), name, mime, data.length,
                    SessionAttachments.hash(data), data.length)), "Could not stage " + name);
        } finally { Files.deleteIfExists(staged); }
    }

    private static byte[] image(int color) {
        Bitmap bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(color);
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        require(bitmap.compress(Bitmap.CompressFormat.PNG, 100, encoded), "Could not make fixture image.");
        bitmap.recycle();
        return encoded.toByteArray();
    }

    private static void awaitWorker(CountDownLatch latch) throws IOException {
        long end = SystemClock.uptimeMillis() + 3000;
        for (long left; (left = end - SystemClock.uptimeMillis()) > 0; ) {
            try { if (latch.await(left, TimeUnit.MILLISECONDS)) return; }
            catch (InterruptedException ignored) { /* Deliberately exercise a result racing cancellation. */ }
        }
        throw new IOException("Fixture worker did not release.");
    }

    private static void click(Instrumentation test, Predicate<View> match, String stage) {
        onControl(test, view -> match.test(view) && view.isClickable() && view.isEnabled() && view.isLaidOut(),
                view -> require(view.performClick(), "Could not " + stage), stage);
    }

    private static void onControl(Instrumentation test, Predicate<View> match, java.util.function.Consumer<View> check, String stage) {
        long deadline = SystemClock.uptimeMillis() + 4000;
        boolean[] found = {false};
        do {
            onMain(test, () -> {
                View view = windowControl(match);
                if (view == null) return;
                check.accept(view);
                found[0] = true;
            });
            if (found[0]) { test.waitForIdleSync(); return; }
            SystemClock.sleep(25);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Missing attachment preview control: " + stage);
    }

    private static View windowControl(Predicate<View> match) {
        return WindowInspector.getGlobalWindowViews().stream().filter(View::isAttachedToWindow)
                .map(window -> find(window, match)).filter(java.util.Objects::nonNull).findFirst().orElse(null);
    }

    private static View findInWindow(View anchor, Predicate<View> match) { return find(anchor.getRootView(), match); }
    private static Predicate<View> text(String label) { return view -> view instanceof TextView t && label.contentEquals(t.getText()); }
    private static Predicate<View> desc(String label) {
        return view -> view.getContentDescription() != null && label.contentEquals(view.getContentDescription());
    }

    private static View find(View root, Predicate<View> match) {
        if (!root.isShown()) return null;
        if (match.test(root)) return root;
        if (root instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View child = find(group.getChildAt(i), match);
            if (child != null) return child;
        }
        return null;
    }

    private static void require(boolean pass, String message) { if (!pass) throw new AssertionError(message); }
}
