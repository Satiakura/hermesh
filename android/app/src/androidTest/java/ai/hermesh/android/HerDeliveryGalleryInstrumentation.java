package ai.hermesh.android;

import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.BitmapDrawable;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inspector.WindowInspector;
import android.widget.ImageView;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import org.json.JSONArray;
import org.json.JSONObject;

import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** A real transcript and pager, with only the immutable stage transport replaced. */
final class HerDeliveryGalleryInstrumentation {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String DEVICE = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String MACHINE = "m_cccccccccccccccccccccccc";
    private static final String BOT = "gallery-bot", SESSION = "gallery-main", OTHER_SESSION = "gallery-replacement";
    private static final String MESSAGE = "gallery-delivery", UNRELATED = "gallery-unrelated-delivery";
    private static final String FIRST = "gallery-first.png", SECOND = "gallery-second.png", THIRD = "gallery-third.png";
    private static final String OTHER = "gallery-other-message.png", TEXT = "gallery-note.txt";
    private static final String STAGE = "AndroidHerDeliveryStage", RELEASE = "AndroidHerDeliveryRelease";

    static void verify(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        Photo first = Photo.create(FIRST, Color.RED), second = Photo.create(SECOND, Color.GREEN);
        Photo third = Photo.create(THIRD, Color.BLUE), unrelated = Photo.create(OTHER, Color.YELLOW);
        HerService.DeliveryScope exact = new HerService.DeliveryScope(1, 2, MACHINE, BOT, "", SESSION);
        AtomicReference<HerService.DeliveryScope> scope = new AtomicReference<>(exact);
        AtomicInteger handoffs = new AtomicInteger();
        AtomicReference<HerPage> page = new AtomicReference<>();
        AtomicReference<Dialog> parent = new AtomicReference<>();
        AtomicReference<HerChatGptAuth> authorization = new AtomicReference<>();
        AtomicReference<View> staleTile = new AtomicReference<>();
        HerService adapter = new HerService(ignored -> {});
        Host host = new Host(activity.getCacheDir().toPath());
        HerDeliveryPreview preview = new HerDeliveryPreview(activity, ui, adapter, () -> OWNER, host::call,
                intent -> handoffs.incrementAndGet(), (machine, bot) -> scope.get());
        String previous = ui.t("Previous image", "上一张图片"), next = ui.t("Next image", "下一张图片");
        String unavailable = ui.t("The image is unavailable or could not be verified.", "图片当前不可用，或未通过校验。");
        String imageActions = ui.t("Image actions", "图片操作");
        JSONObject transcript = snapshot(SESSION, first, second, third, unrelated);
        try {
            onMain(test, () -> {
                HerChatGptAuth auth = new HerChatGptAuth(activity, ui, ignored -> false, () -> {},
                        (method, params, timeout) -> { throw new AssertionError("Gallery cannot authenticate"); },
                        url -> { throw new AssertionError("Gallery cannot open a website"); }, notice -> {});
                authorization.set(auth);
                HerPage shown = new HerPage(activity, () -> { throw new AssertionError("Unexpected environment action"); },
                        null, auth, unused -> { throw new AssertionError("Unexpected skill picker"); },
                        unused -> { throw new AssertionError("Unexpected file picker"); },
                        (o, d, s, m) -> { throw new AssertionError("Unexpected coding session"); },
                        (machine, task) -> {});
                page.set(shown);
                shown.setDeliveryGallery(new HerDeliveryGallery(activity, ui, preview, candidate -> candidate.equals(scope.get())),
                        (machine, bot) -> MACHINE.equals(machine) && BOT.equals(bot) ? scope.get() : null);
                Dialog dialog = new Dialog(activity);
                parent.set(dialog);
                dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
                dialog.setContentView(shown.view());
                dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
                dialog.show();
                dialog.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
                shown.showSession(world(), MACHINE, "");
                shown.onHerState(transcript);
            });
            await(test, "Delivered files did not mount in the real transcript", () -> {
                View root = page.get().view();
                return photoAction(root, ui, FIRST) != null && photoAction(root, ui, SECOND) != null
                        && photoAction(root, ui, THIRD) != null && photoAction(root, ui, OTHER) != null
                        && action(root, TEXT) != null && photoAction(root, ui, TEXT) == null;
            });
            require(host.reads.isEmpty() && handoffs.get() == 0 && host.error.get() == null,
                    "Mounting metadata must not download or hand off any file");

            Read corrupt = host.expect(second, second.corrupted());
            await(test, "Could not tap the second delivered image", () -> click(photoAction(page.get().view(), ui, SECOND)));
            corrupt.started();
            await(test, "The second image should open at position 2 of 3 without unverified pixels", () -> {
                View gallery = viewer(ui);
                return text(gallery, "2 / 3") != null && text(gallery, SECOND) != null
                        && !decoded(gallery, second) && action(gallery, imageActions) == null;
            });
            corrupt.complete();
            corrupt.released();
            await(test, "Same-size bytes with another SHA-256 must not appear or offer handoff", () -> {
                View gallery = viewer(ui);
                return text(gallery, unavailable) != null && !decoded(gallery, second)
                        && action(gallery, imageActions) == null;
            });

            Read prior = host.expect(first, first.data());
            await(test, "Could not navigate to the first delivered image", () -> click(action(viewer(ui), previous)));
            prior.started();
            prior.complete();
            prior.released();
            await(test, "The first file version should show its exact decoded pixels", () -> {
                View gallery = viewer(ui);
                return text(gallery, "1 / 3") != null && decoded(gallery, first);
            });
            Read middle = host.expect(second, second.data());
            await(test, "Could not navigate back to the second image", () -> click(action(viewer(ui), next)));
            middle.started();
            middle.complete();
            middle.released();
            await(test, "The second file version should now display its exact verified pixels", () -> {
                View gallery = viewer(ui);
                return text(gallery, "2 / 3") != null && decoded(gallery, second);
            });
            onMain(test, () -> {
                staleTile.set(photoAction(page.get().view(), ui, SECOND));
                require(staleTile.get() != null, "The real transcript anchor should still exist");
            });
            Read late = host.expect(third, third.data());
            await(test, "Could not navigate to the third image", () -> click(action(viewer(ui), next)));
            late.started();
            await(test, "The third slot must belong to this bubble and exclude the other message's image", () -> {
                View gallery = viewer(ui);
                return text(gallery, "3 / 3") != null && text(gallery, THIRD) != null
                        && text(gallery, OTHER) == null && action(gallery, next) != null
                        && !action(gallery, next).isEnabled();
            });
            onMain(test, () -> {
                scope.set(new HerService.DeliveryScope(1, 3, MACHINE, BOT, "", OTHER_SESSION));
                page.get().onHerState(snapshot(OTHER_SESSION, first, second, third, unrelated));
                staleTile.get().performClick();
            });
            late.complete();
            late.released();
            await(test, "A read from a previous native conversation must close its gallery without showing pixels",
                    () -> viewer(ui) == null);
            require(host.reads.equals(List.of(second.name(), first.name(), second.name(), third.name())) && host.error.get() == null
                            && handoffs.get() == 0,
                    "Only the four explicit exact version reads may reach the transport: " + host.error.get());
        } finally {
            host.unblock();
            onMain(test, () -> {
                if (page.get() != null) page.get().close();
                if (parent.get() != null) parent.get().dismiss();
                if (authorization.get() != null) authorization.get().close();
                preview.close();
                adapter.close();
            });
            host.deleteFiles();
        }
    }

    private static JSONObject world() {
        JSONObject machine = fields("machineId", MACHINE, "name", "Delivery gallery fixture", "online", true,
                "her", fields("enabled", true, "running", true, "modelReady", true));
        return fields("status", fields("initialized", true, "relayConnected", true, "ownerId", OWNER, "deviceKeyId", DEVICE),
                "machines", new JSONArray().put(machine), "sessions", new JSONArray());
    }

    private static JSONObject snapshot(String session, Photo first, Photo second, Photo third, Photo unrelated) {
        JSONObject note = version(TEXT, "text/plain", "f".repeat(64), 1);
        JSONObject elsewhere = fields("path", "/fixture/other.png", "image", true,
                "size", second.data().length, "sha256", second.hash(), "snapshot", "/fixture/outside-sent/other.png");
        JSONArray files = new JSONArray().put(first.version()).put(note).put(second.version()).put(elsewhere).put(third.version());
        JSONArray records = new JSONArray().put(call(MESSAGE)).put(result(MESSAGE, files))
                .put(call(UNRELATED)).put(result(UNRELATED, new JSONArray().put(unrelated.version())));
        return fields("machineId", MACHINE, "sessionId", "", "conversation", "", "connectionId", "gallery-link-" + session,
                "online", true, "bot", fields("id", BOT, "default", true),
                "snapshot", fields("session", fields("session_id", session),
                        "transcript", fields("items", records)));
    }

    private static JSONObject call(String id) {
        return fields("type", "message", "message_id", "assistant-" + id, "message",
                fields("role", "assistant", "content", new JSONArray().put(fields("type", "tool_call",
                        "name", "send_to_user", "id", id, "arguments", fields("type", "attachment", "text", id)))));
    }

    private static JSONObject result(String id, JSONArray files) {
        return fields("type", "tool_result", "call_id", id, "result",
                fields("call_id", id, "tool_name", "send_to_user", "is_error", false, "details", fields("files", files)));
    }

    private static JSONObject version(String name, String mime, String hash, int bytes) {
        return fields("path", "/fixture/reports/" + name, "mime_type", mime, "image", mime.startsWith("image/"), "size", bytes,
                "sha256", hash, "snapshot", snapshotPath(hash, name));
    }

    private static String snapshotPath(String hash, String name) {
        return "/fixture/her/bots/" + BOT + "/sent/" + hash + "/" + name;
    }

    private record Photo(String name, int color, byte[] data, String hash) {
        static Photo create(String name, int color) throws Exception {
            Bitmap source = Bitmap.createBitmap(24, 18, Bitmap.Config.ARGB_8888);
            byte[] padded;
            try (ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                source.eraseColor(color);
                require(source.compress(Bitmap.CompressFormat.PNG, 100, bytes), "Could not write fixture image");
                padded = Arrays.copyOf(bytes.toByteArray(), bytes.size() + 1);
            } finally {
                source.recycle();
            }
            StringBuilder hash = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-256").digest(padded)) hash.append(String.format(Locale.ROOT, "%02x", b & 255));
            return new Photo(name, color, padded, hash.toString());
        }
        byte[] corrupted() {
            byte[] other = data.clone();
            other[other.length - 1] = 1; // Touch only trailing padding, leaving valid PNG pixels.
            return other;
        }
        JSONObject version() { return HerDeliveryGalleryInstrumentation.version(name, "image/png", hash, data.length); }
    }

    private record Read(Photo photo, Path path, CountDownLatch startedGate, CountDownLatch response, CountDownLatch release) {
        void started() throws InterruptedException { require(startedGate.await(5, TimeUnit.SECONDS), "The exact read did not start: " + photo.name()); }
        void complete() { response.countDown(); }
        void released() throws InterruptedException { require(release.await(5, TimeUnit.SECONDS), "The immutable stage was not released"); }
    }

    private static final class Host {
        final Path directory;
        final AtomicReference<Read> pending = new AtomicReference<>();
        final AtomicReference<String> error = new AtomicReference<>();
        final ConcurrentHashMap<String, Read> running = new ConcurrentHashMap<>();
        final List<String> reads = new CopyOnWriteArrayList<>();
        final List<Read> created = new CopyOnWriteArrayList<>();

        Host(Path directory) { this.directory = directory; }
        Read expect(Photo photo, byte[] bytes) throws IOException {
            Path file = Files.write(Files.createTempFile(directory, "her-gallery-stage-", ".png"), bytes);
            Read read = new Read(photo, file, new CountDownLatch(1), new CountDownLatch(1), new CountDownLatch(1));
            created.add(read);
            require(pending.compareAndSet(null, read), "Unexpected concurrent fixture request");
            return read;
        }
        JSONObject call(String method, JSONObject request, int timeout) throws Exception {
            String id = request.optString("id");
            if (RELEASE.equals(method)) {
                Read read = running.remove(id);
                if (read == null || request.length() != 1) error.set("Unknown stage release");
                else read.release().countDown();
                return new JSONObject();
            }
            Read read = pending.getAndSet(null);
            if (!STAGE.equals(method) || read == null) {
                error.set("Unexpected native gallery payload request");
                throw new IOException("unexpected fixture request");
            }
            Photo photo = read.photo();
            if (request.length() != 10 || id.isEmpty() || !OWNER.equals(request.opt("owner"))
                    || !MACHINE.equals(request.opt("machine")) || !BOT.equals(request.opt("bot"))
                    || !SESSION.equals(request.opt("session")) || !MESSAGE.equals(request.opt("call"))
                    || !photo.name().equals(request.opt("name")) || !photo.hash().equals(request.opt("sha256"))
                    || !snapshotPath(photo.hash(), photo.name()).equals(request.opt("snapshot"))
                    || photo.data().length != request.optLong("size")) error.set("Wrong machine, conversation or immutable version");
            if (running.putIfAbsent(id, read) != null) error.set("Reused stage ID");
            reads.add(photo.name());
            read.startedGate().countDown();
            if (!read.response().await(8, TimeUnit.SECONDS)) throw new IOException("fixture timeout");
            return fields("path", read.path().toString());
        }
        void unblock() { for (Read read : created) read.complete(); }
        void deleteFiles() throws IOException { for (Read read : created) Files.deleteIfExists(read.path()); }
    }

    private static View photoAction(View root, HermeshUi ui, String name) {
        return action(root, ui.t("Open image: " + name, "打开图片：" + name));
    }

    private static View viewer(HermeshUi ui) {
        for (View root : WindowInspector.getGlobalWindowViews()) {
            if (root.isAttachedToWindow() && root.isShown() && action(root, ui.t("Close", "关闭")) != null
                    && (text(root, FIRST) != null || text(root, SECOND) != null || text(root, THIRD) != null)) return root;
        }
        return null;
    }

    private static boolean decoded(View root, Photo photo) {
        View view = find(root, node -> node instanceof ImageView && TextUtils.equals(photo.name(), node.getContentDescription()));
        if (!(view instanceof ImageView image) || !(image.getDrawable() instanceof BitmapDrawable drawable)) return false;
        Bitmap bitmap = drawable.getBitmap();
        return bitmap != null && !bitmap.isRecycled() && bitmap.getWidth() == 24 && bitmap.getHeight() == 18
                && bitmap.getPixel(0, 0) == photo.color();
    }

    private static View action(View root, String label) {
        return find(root, view -> view.isClickable() && (TextUtils.equals(label, view.getContentDescription())
                || view instanceof TextView shown && label.contentEquals(shown.getText())));
    }
    private static View text(View root, String value) {
        return find(root, view -> view instanceof TextView shown && value.contentEquals(shown.getText()));
    }
    private static View find(View root, Predicate<View> match) {
        if (root == null || root.getVisibility() != View.VISIBLE) return null;
        if (match.test(root)) return root;
        if (root instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View candidate = find(group.getChildAt(i), match);
            if (candidate != null) return candidate;
        }
        return null;
    }
    private static boolean click(View button) {
        if (button == null || !button.isAttachedToWindow() || !button.isShown() || !button.isEnabled()) return false;
        Rect area = new Rect(0, 0, button.getWidth(), button.getHeight());
        if (!area.isEmpty()) button.requestRectangleOnScreen(area, true);
        return button.getGlobalVisibleRect(new Rect()) && button.performClick();
    }
    private static void await(Instrumentation test, String description, BooleanSupplier condition) {
        long end = SystemClock.uptimeMillis() + 5000;
        do {
            boolean[] ready = {false};
            onMain(test, () -> ready[0] = condition.getAsBoolean());
            if (ready[0]) return;
            SystemClock.sleep(20);
        } while (SystemClock.uptimeMillis() < end);
        throw new AssertionError(description);
    }
    private static void require(boolean pass, String reason) {
        if (!pass) throw new AssertionError(reason);
    }
}
