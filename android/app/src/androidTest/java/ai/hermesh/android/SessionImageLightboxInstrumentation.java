package ai.hermesh.android;

import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.drawable.BitmapDrawable;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.inspector.WindowInspector;
import android.widget.ImageView;
import android.widget.TextView;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import org.json.JSONArray;
import org.json.JSONObject;

import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Exercises the real coding transcript and lightbox without downloading real attachments. */
final class SessionImageLightboxInstrumentation {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String DEVICE = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String MACHINE = "m_bbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String SESSION = "s_01arz3ndektsv4rrffq69g5fav";
    private static final String FIRST = "first-lightbox-fixture.png";
    private static final String SECOND = "second-lightbox-fixture.png";
    private static final String THIRD = "third-lightbox-fixture.png";
    private static final String TEXT = "note-lightbox-fixture.txt";
    private static final Set<String> IMAGE_NAMES = Set.of(FIRST, SECOND, THIRD);

    static void run(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        Picture first = Picture.create(FIRST, 48, 32, Color.RED);
        Picture second = Picture.create(SECOND, 56, 37, Color.GREEN);
        Picture third = Picture.create(THIRD, 45, 43, Color.BLUE);
        List<Picture> pictures = List.of(first, second, third);
        SessionImageThumbnails.Scope exact = new SessionImageThumbnails.Scope(OWNER, DEVICE, MACHINE, SESSION);
        AtomicReference<SessionImageThumbnails.Scope> current = new AtomicReference<>(exact);
        Downloads downloads = new Downloads();
        AtomicReference<String> thumbnailError = new AtomicReference<>();
        AtomicInteger thumbnailReads = new AtomicInteger(), externalShares = new AtomicInteger();
        List<String> opened = new ArrayList<>();
        Dialog[] transcriptDialog = new Dialog[1];
        View[] bubble = new View[1];
        SessionImageThumbnails[] thumbnails = new SessionImageThumbnails[1];
        ConversationMedia media = new ConversationMedia(activity, ui,
                () -> current.get() == null ? "" : current.get().owner(),
                (m, s, key) -> { throw new IOException("Image routing must not fall back to unscoped reads"); },
                intent -> externalShares.incrementAndGet(), downloads::call);
        ConversationMedia thumbnailMedia = new ConversationMedia(activity, ui, () -> OWNER,
                (m, s, key) -> { throw new IOException("Thumbnails must not fall back to unscoped reads"); },
                intent -> externalShares.incrementAndGet(), (target, hash) -> {
                    Picture image = pictures.stream().filter(p -> p.hash.equals(hash)).findFirst().orElse(null);
                    if (!exact.equals(target) || image == null) {
                        thumbnailError.set("Thumbnail read did not target an image in the exact session");
                        throw new IOException("Unexpected thumbnail scope");
                    }
                    thumbnailReads.incrementAndGet();
                    return response(image.data);
                });
        String close = ui.t("Close", "关闭"), previous = ui.t("Previous image", "上一张图片");
        String next = ui.t("Next image", "下一张图片"), retry = ui.t("Retry", "重试");
        String zoom = ui.t("Zoom in", "放大"), reset = ui.t("Reset zoom", "重置缩放");
        String loading = ui.t("Loading image…", "正在加载图片…");
        String imageActions = ui.t("Image actions", "图片操作");
        String unavailable = ui.t("The image is unavailable or could not be verified.", "图片当前不可用，或未通过校验。");
        try {
            onMain(test, () -> {
                TranscriptViews transcript = new TranscriptViews(ui, attachment -> opened.add(attachment.optString("name")));
                thumbnails[0] = new SessionImageThumbnails(ui, current::get, () -> true,
                        (target, ref, maxEdge) -> {
                            if (maxEdge != 192) thumbnailError.set("Thumbnail decoder was not bounded to the thumbnail size");
                            return thumbnailMedia.attachmentThumbnail(target, ref, maxEdge);
                        },
                        (target, refs, index) -> {
                            require(exact.equals(target) && refs.size() == 3 && refs.get(0).hash().equals(first.hash)
                                            && refs.get(1).hash().equals(second.hash) && refs.get(2).hash().equals(third.hash)
                                            && index == 1,
                                    "The second tile must select the second image in the same ordered bubble only");
                            media.openImageGallery(target, refs, index, () -> target.equals(current.get()), () -> true);
                        });
                transcript.setSessionImages(thumbnails[0]);
                JSONObject note = fields("name", TEXT, "mimeType", "text/plain", "blobSha256",
                        "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff", "sizeBytes", "1");
                JSONObject ownerMessage = fields("kind", "TURN_ITEM_KIND_USER_MESSAGE", "sessionId", SESSION,
                        "actor", fields("kind", "ACTOR_KIND_OWNER"), "attachments",
                        new JSONArray().put(first.attachment()).put(note).put(second.attachment()).put(third.attachment()));
                bubble[0] = transcript.item(ownerMessage);
                Dialog dialog = new Dialog(activity);
                transcriptDialog[0] = dialog;
                dialog.setTitle("Coding transcript fixture");
                dialog.setContentView(ui.scroll(bubble[0]));
                dialog.show();
                Window window = dialog.getWindow();
                if (window != null) window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            });
            await(test, "The ordered owner image strip did not lay out", () -> {
                List<String> order = new ArrayList<>();
                imageTiles(bubble[0], order);
                return order.equals(List.of(FIRST, SECOND, THIRD)) && action(bubble[0], TEXT) != null
                        && thumbnailReads.get() >= 1 && thumbnailShown(action(bubble[0], FIRST), first);
            });
            require(thumbnailError.get() == null && downloads.all.isEmpty() && opened.isEmpty(),
                    "The strip must not open the gallery or fetch files while mounting");
            await(test, "A stale tile opened after switching workspaces", () -> {
                current.set(new SessionImageThumbnails.Scope("o_cccccccccccccccccccccccc", DEVICE, MACHINE, SESSION));
                try {
                    return click(action(bubble[0], SECOND)) && viewer(close) == null;
                } finally {
                    current.set(exact);
                }
            });
            require(downloads.error.get() == null && downloads.all.isEmpty(),
                    "An old workspace's tile attempted to fetch its attachment");

            Read corrupt = downloads.expect(second, second.corrupted());
            await(test, "Could not tap the second attached image", () -> click(action(bubble[0], SECOND)));
            corrupt.awaitStart();
            await(test, "The selected second image should be loading without displaying unverified pixels",
                    () -> text(viewer(close), "2 / 3") != null && text(viewer(close), loading) != null
                            && !decoded(viewer(close), second) && action(viewer(close), imageActions) == null);
            corrupt.complete();
            await(test, "A same-length image with wrong SHA-256 was not rejected",
                    () -> text(viewer(close), unavailable) != null && !decoded(viewer(close), second));

            Read late = downloads.expect(second, second.data);
            await(test, "Missing retry on the image verification error", () -> click(action(viewer(close), retry)));
            late.awaitStart();
            Read prior = downloads.expect(first, first.data);
            await(test, "Could not go to the previous image with retry still pending",
                    () -> click(action(viewer(close), previous)));
            await(test, "Navigation stayed on the image being retried", () -> text(viewer(close), "1 / 3") != null);
            late.complete();
            prior.awaitStart();
            require(downloads.error.get() == null, "Retry or Previous downloaded the wrong image");
            await(test, "The earlier download from the prior selection replaced the new loading state",
                    () -> text(viewer(close), "1 / 3") != null && !decoded(viewer(close), second));
            prior.complete();
            await(test, "The correct previous image was not displayed as verified pixels",
                    () -> decoded(viewer(close), first) && scale(viewer(close), first) > 0f
                            && action(viewer(close), imageActions) != null);

            float[] fit = {0f};
            onMain(test, () -> fit[0] = scale(viewer(close), first));
            await(test, "Missing accessible Zoom in", () -> click(action(viewer(close), zoom)));
            await(test, "Zoom in did not increase the real image matrix scale",
                    () -> scale(viewer(close), first) > fit[0] + 0.01f);
            await(test, "Missing Reset zoom", () -> click(action(viewer(close), reset)));
            await(test, "Reset zoom did not restore the fitted image scale",
                    () -> Math.abs(scale(viewer(close), first) - fit[0]) < 0.01f);

            Read middle = downloads.expect(second, second.data);
            await(test, "Could not go forward to the second image", () -> click(action(viewer(close), next)));
            middle.awaitStart();
            Read last = downloads.expect(third, third.data);
            await(test, "Could not go forward again while the second image was pending", () -> click(action(viewer(close), next)));
            await(test, "Rapid navigation lost the third image's position", () -> text(viewer(close), "3 / 3") != null);
            middle.complete();
            last.awaitStart();
            last.complete();
            await(test, "The last attached image was not displayed with the correct scope and pixels",
                    () -> decoded(viewer(close), third));
            View[] closing = new View[1];
            await(test, "Could not close the native lightbox", () -> {
                View gallery = viewer(close);
                if (!click(action(gallery, close))) return false;
                closing[0] = gallery;
                return true;
            });
            await(test, "Closing the lightbox did not detach its window", () -> !closing[0].isAttachedToWindow());
            require(downloads.error.get() == null && thumbnailError.get() == null && downloads.pending.isEmpty()
                            && externalShares.get() == 0 && opened.isEmpty(),
                    "Browsing images must not launch external sharing or open unrelated files");
        } finally {
            downloads.finishAll();
            onMain(test, () -> {
                media.close();
                if (transcriptDialog[0] != null) transcriptDialog[0].dismiss();
                if (thumbnails[0] != null) thumbnails[0].close();
                thumbnailMedia.close();
            });
        }
        await(test, "The owner transcript window did not detach", () -> !bubble[0].isAttachedToWindow());
        verifyAssistantLinks(test, activity, ui, exact);
    }

    private static void verifyAssistantLinks(Instrumentation test, Activity activity, HermeshUi ui,
                                             SessionImageThumbnails.Scope exact) {
        String run = "run_fixture_reply", item = "item:fixture-reply";
        String prefix = ui.t("Open image: ", "打开图片："), first = "First plot", second = "Second plot";
        String markdown = """
                ![First plot](./plots/first.png) [Second plot](plots/second.jpg)
                [Repeat](./plots/second.jpg) ![Traversal](../outside.png)
                ![Absolute](/tmp/outside.png) ![Remote](https://example.invalid/plot.png)
                """;
        List<SessionReplyImages.Ref> expected = List.of(new SessionReplyImages.Ref("plots/first.png", first),
                new SessionReplyImages.Ref("plots/second.jpg", second));
        AtomicInteger requests = new AtomicInteger();
        SessionImageThumbnails scope = new SessionImageThumbnails(ui, () -> exact, () -> false,
                (target, ref, edge) -> { throw new AssertionError("Assistant links cannot prefetch owner attachments"); },
                (target, files, index) -> { throw new AssertionError("Assistant links cannot open the owner image gallery"); });
        Dialog[] window = new Dialog[1];
        View[] reply = new View[1];
        try {
            boolean[] built = {false};
            onMain(test, () -> {
                TranscriptViews transcript = new TranscriptViews(ui);
                transcript.setSessionImages(scope);
                transcript.setReplyImageGallery((target, sourceRun, sourceItem, files, index) -> {
                    require(exact.equals(target) && run.equals(sourceRun) && item.equals(sourceItem)
                                    && expected.equals(files) && index == 1,
                            "Assistant chip must pass the exact session, run, item and selected local image");
                    requests.incrementAndGet();
                });
                reply[0] = transcript.item(fields("kind", "TURN_ITEM_KIND_ASSISTANT_MESSAGE", "status", "completed",
                        "sessionId", SESSION, "runId", run, "itemId", item, "text", markdown));
                built[0] = action(reply[0], prefix + first) != null && action(reply[0], prefix + second) != null;
                if (!built[0]) return;
                Dialog dialog = new Dialog(activity);
                window[0] = dialog;
                dialog.setTitle("Assistant reply fixture");
                dialog.setContentView(ui.scroll(reply[0]));
                dialog.show();
                dialog.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            });
            require(built[0], "The rendered assistant reply did not create both exact local image chips");
            await(test, "The assistant reply dialog did not attach and lay out",
                    () -> reply[0].isAttachedToWindow() && reply[0].isShown()
                            && reply[0].getWidth() > 0 && reply[0].getHeight() > 0);
            onMain(test, () -> {
                require(requests.get() == 0, "Rendering assistant Markdown must not start image reads");
                for (String invalid : List.of("Repeat", "Traversal", "Absolute", "Remote")) {
                    require(action(reply[0], prefix + invalid) == null, "Unexpected assistant image chip: " + invalid);
                }
            });
            await(test, "Could not select the assistant's second local image",
                    () -> click(action(reply[0], prefix + second)));
            require(requests.get() == 1, "Only the explicit selection may hand off to the assistant gallery");
        } finally {
            onMain(test, () -> {
                if (window[0] != null) window[0].dismiss();
                scope.close();
            });
        }
    }

    private record Picture(String name, int width, int height, int color, byte[] data, String hash) {
        static Picture create(String name, int width, int height, int color) throws Exception {
            Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            byte[] data;
            try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                bitmap.eraseColor(color);
                require(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out), "Could not encode fixture PNG");
                data = out.toByteArray();
            } finally {
                bitmap.recycle();
            }
            StringBuilder hex = new StringBuilder(64);
            for (byte b : MessageDigest.getInstance("SHA-256").digest(data)) {
                hex.append(String.format(Locale.ROOT, "%02x", b & 255));
            }
            return new Picture(name, width, height, color, data, hex.toString());
        }

        JSONObject attachment() {
            return fields("blobSha256", hash, "name", name, "mimeType", "image/png",
                    "sizeBytes", Integer.toString(data.length));
        }

        byte[] corrupted() {
            byte[] wrong = data.clone();
            wrong[wrong.length / 2] ^= 1;
            return wrong;
        }
    }

    private record Read(Picture picture, byte[] bytes, CountDownLatch started, CountDownLatch finish) {
        void awaitStart() throws InterruptedException {
            require(started.await(5, TimeUnit.SECONDS), "No scoped read for " + picture.name);
        }

        void complete() { finish.countDown(); }
    }

    private static final class Downloads {
        final BlockingQueue<Read> pending = new LinkedBlockingQueue<>();
        final List<Read> all = new CopyOnWriteArrayList<>();
        final AtomicReference<String> error = new AtomicReference<>();

        Read expect(Picture image, byte[] data) {
            Read read = new Read(image, data, new CountDownLatch(1), new CountDownLatch(1));
            all.add(read);
            pending.add(read);
            return read;
        }

        JSONObject call(SessionImageThumbnails.Scope scope, String key) throws Exception {
            Read read = pending.poll();
            if (read == null || !OWNER.equals(scope.owner()) || !DEVICE.equals(scope.device())
                    || !MACHINE.equals(scope.machine()) || !SESSION.equals(scope.session())
                    || !key.equals(read.picture.hash)) {
                error.set("Read did not request the exact owner, device, machine, session and selected content hash");
                if (read != null) read.started.countDown();
                throw new IOException("Unexpected attachment scope");
            }
            read.started.countDown();
            if (!read.finish.await(10, TimeUnit.SECONDS)) {
                error.set("Fixture did not release the attachment read");
                throw new IOException("Incomplete fixture");
            }
            return response(read.bytes);
        }

        void finishAll() { all.forEach(Read::complete); }
    }

    private static JSONObject response(byte[] bytes) {
        return fields("data", Base64.getEncoder().encodeToString(bytes), "sizeBytes", Integer.toString(bytes.length));
    }

    private static boolean thumbnailShown(View tile, Picture picture) {
        View thumbnail = find(tile, view -> view instanceof ImageView image
                && image.getDrawable() instanceof BitmapDrawable);
        if (!(thumbnail instanceof ImageView image) || !(image.getDrawable() instanceof BitmapDrawable drawable)) return false;
        Bitmap bitmap = drawable.getBitmap();
        return bitmap != null && !bitmap.isRecycled() && bitmap.getWidth() <= 192 && bitmap.getHeight() <= 192
                && bitmap.getPixel(0, 0) == picture.color;
    }

    private static boolean decoded(View viewer, Picture picture) {
        View image = find(viewer, view -> view instanceof ImageView && TextUtils.equals(picture.name, view.getContentDescription()));
        if (!(image instanceof ImageView visible) || !(visible.getDrawable() instanceof BitmapDrawable drawable)) return false;
        Bitmap bitmap = drawable.getBitmap();
        return bitmap != null && !bitmap.isRecycled() && bitmap.getWidth() == picture.width
                && bitmap.getHeight() == picture.height && bitmap.getPixel(0, 0) == picture.color;
    }

    private static float scale(View viewer, Picture picture) {
        View image = find(viewer, view -> view instanceof ImageView && TextUtils.equals(picture.name, view.getContentDescription()));
        if (!(image instanceof ImageView visible) || visible.getDrawable() == null || visible.getWidth() == 0) return 0f;
        float[] values = new float[9];
        visible.getImageMatrix().getValues(values);
        return values[Matrix.MSCALE_X];
    }

    private static View viewer(String close) {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int i = windows.size() - 1; i >= 0; i--) {
            View root = windows.get(i);
            if (root.isAttachedToWindow() && root.isShown() && action(root, close) != null
                    && (text(root, FIRST) != null || text(root, SECOND) != null || text(root, THIRD) != null)) return root;
        }
        return null;
    }

    private static View action(View root, String label) {
        return find(root, view -> view.isClickable() && (TextUtils.equals(label, view.getContentDescription())
                || view instanceof TextView text && label.contentEquals(text.getText())));
    }

    private static View text(View root, String label) {
        return find(root, view -> view instanceof TextView text && label.contentEquals(text.getText()));
    }

    private static View find(View view, Predicate<View> matches) {
        if (view == null || view.getVisibility() != View.VISIBLE) return null;
        if (matches.test(view)) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View result = find(group.getChildAt(i), matches);
                if (result != null) return result;
            }
        }
        return null;
    }

    private static void imageTiles(View view, List<String> names) {
        if (view.getVisibility() != View.VISIBLE) return;
        CharSequence description = view.getContentDescription();
        if (view.isClickable() && description != null && IMAGE_NAMES.contains(description.toString())) {
            names.add(description.toString());
        }
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) imageTiles(group.getChildAt(i), names);
        }
    }

    private static boolean click(View control) {
        if (control == null || !control.isAttachedToWindow() || !control.isShown()
                || !control.isEnabled() || !control.isClickable()) return false;
        Rect local = new Rect(0, 0, control.getWidth(), control.getHeight());
        if (!local.isEmpty()) control.requestRectangleOnScreen(local, true);
        if (!control.getGlobalVisibleRect(new Rect())) return false;
        require(control.performClick(), "Visible native action did not dispatch");
        return true;
    }

    private static void await(Instrumentation test, String description, BooleanSupplier checkOnMain) {
        long deadline = SystemClock.uptimeMillis() + 5_000;
        do {
            boolean[] yes = {false};
            onMain(test, () -> yes[0] = checkOnMain.getAsBoolean());
            if (yes[0]) return;
            SystemClock.sleep(35);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Coding lightbox: " + description);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError("Coding lightbox: " + message);
    }
}
