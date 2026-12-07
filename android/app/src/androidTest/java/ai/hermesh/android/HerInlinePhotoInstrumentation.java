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
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import org.json.JSONArray;
import org.json.JSONObject;

import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Exercises owner photos in the real Her transcript with an isolated workspace and no network. */
final class HerInlinePhotoInstrumentation {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String DEVICE = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String MACHINE = "m_cccccccccccccccccccccccc", BOT = "own-photo-fixture-bot";
    private static final String MAIN = "fixture-own-photo-main";
    private static final String NAMED = "s_01arz3ndektsv4rrffq69g5fay", NATIVE_NAMED = "fixture-own-photo-named";
    private static final String CAPTION = "Caption with these two photos.";
    private static final String INVALID_NOTE = "This text stays even when its pictures cannot open.";
    private static final String REPLACEMENT = "Independent named Her conversation.";

    static void run(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        Photo first = Photo.create(23, 17, Color.RED);
        Photo second = Photo.create(19, 29, Color.BLUE);
        JSONObject workspace = world();
        JSONObject primary = state("", MAIN,
                message("m_private_photos", textBlock(CAPTION), first.block(), second.block()),
                message("m_invalid_photos", textBlock(INVALID_NOTE),
                        image("image/svg+xml", first.data), image("image/jpeg", second.data), image("image/png", "%%%%QUJDRA==")),
                message("m_relayed_note", textBlock("Relayed text only."), first.block())
                        .put("mail", fields("kind", "to_user")));
        JSONObject replacement = state(NAMED, NATIVE_NAMED, message("m_new_text_only", textBlock(REPLACEMENT)));
        HerReplyDraft.Target expected = new HerReplyDraft.Target(OWNER, DEVICE, MACHINE, "", BOT, "", MAIN);
        AtomicBoolean holdNext = new AtomicBoolean();
        AtomicReference<Bitmap> lateBitmap = new AtomicReference<>();
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        HerOwnPhotos controller = new HerOwnPhotos(activity, ui, picture -> {
            if (!holdNext.compareAndSet(true, false)) return HerOwnPhotos.full(picture);
            entered.countDown();
            try {
                if (!release.await(8, TimeUnit.SECONDS)) throw new IOException("Fixture held its photo response too long");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException(interrupted);
            }
            Bitmap bitmap = HerOwnPhotos.full(picture);
            lateBitmap.set(bitmap);
            return bitmap;
        });
        AtomicReference<HerPage> page = new AtomicReference<>();
        AtomicReference<Dialog> parent = new AtomicReference<>();
        AtomicReference<HerChatGptAuth> auth = new AtomicReference<>();
        String openFirst = ui.t("Open photo 1", "打开第 1 张照片"), openSecond = ui.t("Open photo 2", "打开第 2 张照片");
        String previous = ui.t("Previous image", "上一张图片"), next = ui.t("Next image", "下一张图片");
        String actions = ui.t("Image actions", "图片操作");
        try {
            onMain(test, () -> {
                auth.set(new HerChatGptAuth(activity, ui, ignored -> false, () -> {},
                        (method, params, timeout) -> { throw new AssertionError("Unexpected authentication"); },
                        url -> { throw new AssertionError("Unexpected browser"); }, notice -> {}));
                HerPage mounted = new HerPage(activity, () -> { throw new AssertionError("Unexpected environment"); },
                        null, auth.get(), ignored -> { throw new AssertionError("Unexpected file export"); },
                        ignored -> { throw new AssertionError("Unexpected attachment picker"); },
                        (o, d, s, m) -> { throw new AssertionError("Unexpected coding session"); }, (m, s) -> {});
                page.set(mounted);
                mounted.setOwnPhotoAuthority((target, snapshot) -> {
                    JSONObject session = snapshot == null ? null : snapshot.optJSONObject("session");
                    return expected.equals(target) && session != null && MAIN.equals(session.opt("session_id"));
                });
                mounted.setOwnPhotoGallery(controller);
                Dialog dialog = new Dialog(activity);
                parent.set(dialog);
                dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
                dialog.setContentView(mounted.view());
                dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
                dialog.show();
                dialog.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
                mounted.showSession(workspace, MACHINE, "");
                mounted.onHerState(primary);
            });
            await(test, "The owner caption, plain text and exactly two valid photo controls must be mounted", () -> {
                View root = page.get().view();
                return text(root, CAPTION) != null && text(root, INVALID_NOTE) != null && action(root, openFirst) != null
                        && action(root, openSecond) != null && photoCount(root, ui.t("Open photo ", "打开第 ")) == 2;
            });
            await(test, "Could not tap the second photo in the owner bubble", () -> click(action(page.get().view(), openSecond)));
            await(test, "The selected second image must display blue original pixels with no export menu", () -> {
                View viewer = gallery(ui);
                return text(viewer, "2 / 2") != null && pixels(viewer, second) && action(viewer, actions) == null;
            });
            await(test, "Could not reach the first photo from the same owner bubble",
                    () -> click(action(gallery(ui), previous)));
            await(test, "The first image must display red original pixels with no export menu", () -> {
                View viewer = gallery(ui);
                return text(viewer, "1 / 2") != null && pixels(viewer, first) && action(viewer, actions) == null;
            });

            holdNext.set(true);
            await(test, "Could not start a pending second-photo decode", () -> click(action(gallery(ui), next)));
            require(entered.await(5, TimeUnit.SECONDS), "The late decoder was never reached");
            onMain(test, () -> {
                View stale = action(page.get().view(), openSecond);
                require(stale != null, "The former transcript still has a photo control");
                page.get().showSession(workspace, MACHINE, NAMED);
                page.get().onHerState(replacement);
                page.get().onHerState(primary); // An old stream frame races with the new selection.
                stale.performClick();
            });
            release.countDown();
            await(test, "A stale owner photo remained visible or its late result was retained", () ->
                    gallery(ui) == null && text(page.get().view(), REPLACEMENT) != null
                            && text(page.get().view(), CAPTION) == null && action(page.get().view(), openSecond) == null
                            && lateBitmap.get() != null && lateBitmap.get().isRecycled());
        } finally {
            release.countDown();
            onMain(test, () -> {
                if (page.get() != null) page.get().close();
                else controller.close();
                if (auth.get() != null) auth.get().close();
                if (parent.get() != null) parent.get().dismiss();
            });
        }
    }

    private record Photo(int width, int height, int color, String data) {
        static Photo create(int width, int height, int color) throws Exception {
            Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                bitmap.eraseColor(color);
                require(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out), "Could not encode fixture image");
                return new Photo(width, height, color, Base64.getEncoder().encodeToString(out.toByteArray()));
            } finally {
                bitmap.recycle();
            }
        }

        JSONObject block() { return image("image/png", data); }
    }

    private static JSONObject world() {
        return fields("status", fields("initialized", true, "relayConnected", true, "ownerId", OWNER, "deviceKeyId", DEVICE),
                "machines", new JSONArray().put(fields("machineId", MACHINE, "name", "Own photo fixture machine", "online", true,
                        "her", fields("enabled", true, "running", true, "modelReady", true))),
                "sessions", new JSONArray().put(fields("sessionId", NAMED, "machineId", MACHINE, "title", "Named fixture",
                        "status", "SESSION_STATUS_IDLE", "agent", "her", "modelSelection", fields("instanceId", "her"))));
    }

    private static JSONObject state(String task, String nativeSession, JSONObject... rows) {
        return fields("machineId", MACHINE, "sessionId", task, "conversation", task.isEmpty() ? "" : nativeSession,
                "connectionId", "fixture-link-" + nativeSession, "online", true,
                "bot", fields("id", BOT, "default", true),
                "snapshot", fields("session", fields("session_id", nativeSession),
                        "transcript", fields("items", new JSONArray(List.of(rows)))));
    }

    private static JSONObject message(String id, JSONObject... blocks) {
        return fields("type", "message", "message_id", id,
                "message", fields("role", "user", "content", new JSONArray(List.of(blocks))));
    }

    private static JSONObject textBlock(String words) { return fields("type", "text", "text", words); }
    private static JSONObject image(String mime, String data) { return fields("type", "image", "mime_type", mime, "data", data); }

    private static View gallery(HermeshUi ui) {
        List<View> roots = WindowInspector.getGlobalWindowViews();
        for (int i = roots.size() - 1; i >= 0; i--) {
            View root = roots.get(i);
            if (root.isAttachedToWindow() && root.isShown() && action(root, ui.t("Close", "关闭")) != null
                    && (text(root, "1 / 2") != null || text(root, "2 / 2") != null)) return root;
        }
        return null;
    }

    private static boolean pixels(View root, Photo expected) {
        View picture = find(root, view -> view instanceof ImageView image && image.getDrawable() instanceof BitmapDrawable);
        if (!(picture instanceof ImageView image) || !(image.getDrawable() instanceof BitmapDrawable drawable)) return false;
        Bitmap bitmap = drawable.getBitmap();
        return bitmap != null && !bitmap.isRecycled() && bitmap.getWidth() == expected.width
                && bitmap.getHeight() == expected.height && bitmap.getPixel(0, 0) == expected.color;
    }

    private static View text(View root, String label) {
        return find(root, view -> view instanceof TextView text && label.contentEquals(text.getText()));
    }

    private static View action(View root, String label) {
        return find(root, view -> view.isClickable() && (TextUtils.equals(label, view.getContentDescription())
                || view instanceof TextView text && label.contentEquals(text.getText())));
    }

    private static View find(View view, Predicate<View> match) {
        if (view == null || view.getVisibility() != View.VISIBLE) return null;
        if (match.test(view)) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View result = find(group.getChildAt(i), match);
                if (result != null) return result;
            }
        }
        return null;
    }

    private static int photoCount(View view, String prefix) {
        if (view.getVisibility() != View.VISIBLE) return 0;
        CharSequence description = view.getContentDescription();
        int count = view.isClickable() && description != null && description.toString().startsWith(prefix) ? 1 : 0;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) count += photoCount(group.getChildAt(i), prefix);
        }
        return count;
    }

    private static boolean click(View control) {
        if (control == null || !control.isAttachedToWindow() || !control.isShown() || !control.isEnabled()) return false;
        Rect local = new Rect(0, 0, control.getWidth(), control.getHeight());
        if (!local.isEmpty()) control.requestRectangleOnScreen(local, true);
        return control.getGlobalVisibleRect(new Rect()) && control.performClick();
    }

    private static void await(Instrumentation test, String failure, BooleanSupplier ready) {
        long deadline = SystemClock.uptimeMillis() + 5_000;
        do {
            boolean[] complete = {false};
            onMain(test, () -> complete[0] = ready.getAsBoolean());
            if (complete[0]) return;
            SystemClock.sleep(35);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Her inline photo: " + failure);
    }

    private static void require(boolean valid, String failure) {
        if (!valid) throw new AssertionError("Her inline photo: " + failure);
    }
}
