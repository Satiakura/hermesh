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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import org.json.JSONArray;
import org.json.JSONObject;

import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** A cold Her page can render cached owner pictures only after its exact native provenance read. */
final class HerOfflineInlinePhotoInstrumentation {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa", OTHER = "o_dddddddddddddddddddddddd";
    private static final String DEVICE = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String MACHINE = "m_cccccccccccccccccccccccc", BOT = "cold-fixture-bot";
    private static final String MAIN = "fixture-cold-photo-main", NATIVE_NAMED = "fixture-cold-photo-other";
    private static final String MAIN_AFTER_CLEAR = "fixture-cold-photo-new-main";
    private static final String NAMED = "s_01arz3ndektsv4rrffq69g5fay", MESSAGE = "m_kept_photo";
    private static final String CAPTION = "Caption from the saved main conversation.";
    private static final String NAMED_TEXT = "Named conversation cannot reuse the cached photo.";
    private static final int SEQUENCE = 14, WIDTH = 27, HEIGHT = 19, SHADE = Color.MAGENTA;

    static void run(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        String picture = png(SHADE);
        String anotherPicture = png(Color.CYAN);
        // The two snapshots are parsed from separate replies in the app.
        JSONObject exact = new JSONObject(receipt(OWNER, MAIN, SEQUENCE, picture).toString());
        JSONObject saved = state("", MAIN, snapshot(MAIN, SEQUENCE, CAPTION, picture));
        JSONObject other = state(NAMED, NATIVE_NAMED, snapshot(NATIVE_NAMED, SEQUENCE, NAMED_TEXT, picture));
        String open = ui.t("Open photo 1", "打开第 1 张照片"), close = ui.t("Close", "关闭");
        String export = ui.t("Image actions", "图片操作");

        AtomicBoolean holdImage = new AtomicBoolean();
        AtomicReference<Bitmap> discarded = new AtomicReference<>();
        CountDownLatch decodeStarted = new CountDownLatch(1), decodeResume = new CountDownLatch(1);
        HerOwnPhotos slow = new HerOwnPhotos(activity, ui, photo -> {
            boolean wait = holdImage.compareAndSet(true, false);
            if (wait) {
                decodeStarted.countDown();
                waitFor(decodeResume, "late picture decoder");
            }
            Bitmap result = HerOwnPhotos.full(photo);
            if (wait) discarded.set(result);
            return result;
        });
        Proof valid = new Proof(exact, true);
        try (Mounted page = new Mounted(test, activity, saved, valid, slow)) {
            valid.started();
            onMain(test, () -> require(text(page.root(), CAPTION) != null && action(page.root(), open) == null,
                    "The cold caption can render before proof, but no unproved photo may open"));
            valid.resume.countDown();
            await(test, "The verified offline reply did not contribute a photo to the saved caption",
                    () -> text(page.root(), CAPTION) != null && action(page.root(), open) != null);
            await(test, "Could not open the verified offline photo", () -> click(action(page.root(), open)));
            await(test, "The offline picture did not show the exact verified pixels without an export control",
                    () -> hasPixels(lightbox(ui)) && action(lightbox(ui), export) == null);
            await(test, "Could not close the verified picture", () -> click(action(lightbox(ui), close)));
            await(test, "The verified picture did not close", () -> lightbox(ui) == null);

            holdImage.set(true);
            await(test, "Could not start reopening the offline picture", () -> click(action(page.root(), open)));
            require(decodeStarted.await(5, TimeUnit.SECONDS), "No old photo decode was pending");
            onMain(test, () -> {
                View stale = action(page.root(), open);
                require(stale != null, "The existing main-photo control should be available");
                page.named(other);
                page.page.onHerState(saved);
                stale.performClick();
            });
            decodeResume.countDown();
            await(test, "Named selection must discard the main decode and never reuse its proof",
                    () -> lightbox(ui) == null && text(page.root(), NAMED_TEXT) != null && text(page.root(), CAPTION) == null
                            && action(page.root(), open) == null && discarded.get() != null && discarded.get().isRecycled());
            valid.requireOne();
        } finally {
            valid.resume.countDown();
            decodeResume.countDown();
        }

        record Case(String label, JSONObject response, JSONObject displayed) {}
        for (Case bad : List.of(new Case("absent proof", null, saved),
                new Case("legacy snapshot", fields("snapshot", snapshot(MAIN, SEQUENCE, CAPTION, picture)), saved),
                new Case("wrong owner", receipt(OTHER, MAIN, SEQUENCE, picture), saved),
                new Case("wrong conversation", receipt(OWNER, NATIVE_NAMED, SEQUENCE, picture), saved),
                new Case("old transcript revision", receipt(OWNER, MAIN, SEQUENCE - 1, picture), saved),
                new Case("same identifiers and sequence with different photo", receipt(OWNER, MAIN, SEQUENCE, anotherPicture), saved),
                new Case("same photos in a different order", receipt(OWNER, MAIN, SEQUENCE, anotherPicture, picture),
                        state("", MAIN, snapshot(MAIN, SEQUENCE, CAPTION, picture, anotherPicture))),
                new Case("photo absent from displayed row", exact, state("", MAIN, snapshot(MAIN, SEQUENCE, CAPTION, null))))) {
            Proof proof = new Proof(bad.response, false);
            try (Mounted page = new Mounted(test, activity, bad.displayed, proof, null)) {
                proof.responded();
                staysHidden(test, () -> text(page.root(), CAPTION) != null && action(page.root(), open) == null
                                && lightbox(ui) == null, "Kept caption/photo separation failed for " + bad.label);
                proof.requireOne();
            }
        }

        Proof priorMain = new Proof(exact, false);
        try (Mounted page = new Mounted(test, activity, saved, priorMain, null)) {
            await(test, "Could not open the prior main photo", () -> click(action(page.root(), open)));
            await(test, "The prior main photo did not open before the new main announcement", () -> hasPixels(lightbox(ui)));
            onMain(test, () -> page.page.onHerState(state("", MAIN, saved.optJSONObject("snapshot"), MAIN_AFTER_CLEAR)));
            staysHidden(test, () -> text(page.root(), CAPTION) != null && action(page.root(), open) == null
                            && lightbox(ui) == null,
                    "The same bot's new main must dismiss and hide prior photos without hiding their captions");
            priorMain.requireOne();
        }

        Proof delayed = new Proof(exact, true);
        try (Mounted page = new Mounted(test, activity, saved, delayed, null)) {
            delayed.started();
            onMain(test, () -> page.named(other));
            delayed.resume.countDown();
            delayed.responded();
            staysHidden(test, () -> text(page.root(), NAMED_TEXT) != null && text(page.root(), CAPTION) == null
                            && action(page.root(), open) == null && lightbox(ui) == null,
                    "A valid but late main proof must not authorize a named conversation");
            delayed.requireOne();
        } finally {
            delayed.resume.countDown();
        }
    }

    private static final class Mounted implements AutoCloseable {
        final Instrumentation test;
        final JSONObject workspace = world();
        final Proof proof;
        HerPage page;
        Dialog dialog;
        HerChatGptAuth auth;

        Mounted(Instrumentation test, Activity activity, JSONObject initial, Proof proof, HerOwnPhotos controller) {
            this.test = test;
            this.proof = proof;
            HermeshUi ui = new HermeshUi(activity);
            onMain(test, () -> {
                auth = new HerChatGptAuth(activity, ui, ignored -> false, () -> {},
                        (method, params, timeout) -> { throw new AssertionError("Unexpected native authentication"); },
                        url -> { throw new AssertionError("Unexpected browser"); }, notice -> {});
                page = new HerPage(activity, () -> { throw new AssertionError("Unexpected environment controls"); },
                        null, auth, ignored -> { throw new AssertionError("Unexpected archive picker"); },
                        ignored -> { throw new AssertionError("Unexpected attachment picker"); },
                        (o, d, s, m) -> { throw new AssertionError("Unexpected coding session"); }, (machine, task) -> {});
                page.setKeptMainReader(proof::read);
                if (controller != null) page.setOwnPhotoGallery(controller);
                dialog = new Dialog(activity);
                dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
                dialog.setContentView(page.view());
                dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
                dialog.show();
                dialog.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
                page.showSession(workspace, MACHINE, "");
                page.onHerState(initial);
            });
        }

        View root() { return page.view(); }

        void named(JSONObject snapshot) {
            page.showSession(workspace, MACHINE, NAMED);
            page.onHerState(snapshot);
        }

        @Override public void close() {
            proof.resume.countDown();
            onMain(test, () -> {
                if (page != null) page.close();
                if (dialog != null) dialog.dismiss();
                if (auth != null) auth.close();
            });
        }
    }

    private static final class Proof {
        final JSONObject response;
        final CountDownLatch requested = new CountDownLatch(1), completed = new CountDownLatch(1);
        final CountDownLatch resume;
        final AtomicInteger calls = new AtomicInteger();
        final AtomicReference<String> unexpected = new AtomicReference<>();

        Proof(JSONObject response, boolean hold) {
            this.response = response;
            resume = new CountDownLatch(hold ? 1 : 0);
        }

        JSONObject read(JSONObject request) throws Exception {
            calls.incrementAndGet();
            requested.countDown();
            try {
                if (request.length() != 5 || !OWNER.equals(request.opt("owner")) || !DEVICE.equals(request.opt("device"))
                        || !MACHINE.equals(request.opt("machine")) || !BOT.equals(request.opt("bot"))
                        || !MAIN.equals(request.opt("session"))) {
                    unexpected.set("Guarded reader did not receive the exact current owner, device, machine, bot and native main");
                    return null;
                }
                waitFor(resume, "guarded saved-conversation read");
                return response;
            } finally {
                completed.countDown();
            }
        }

        void started() throws IOException { waitFor(requested, "guarded saved-conversation read to start"); }
        void responded() throws IOException { waitFor(completed, "guarded saved-conversation read to finish"); }

        void requireOne() {
            require(calls.get() == 1 && unexpected.get() == null,
                    "The native proof may be read once, only for exact offline main: " + unexpected.get());
        }
    }

    private static void waitFor(CountDownLatch latch, String step) throws IOException {
        try {
            if (!latch.await(6, TimeUnit.SECONDS)) throw new IOException("Timed out waiting for " + step);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException(interrupted);
        }
    }

    private static JSONObject world() {
        return fields("status", fields("initialized", true, "relayConnected", false, "ownerId", OWNER, "deviceKeyId", DEVICE),
                "machines", new JSONArray().put(fields("machineId", MACHINE, "name", "Offline fixture", "online", false,
                        "her", fields("enabled", true, "running", true, "modelReady", true))),
                "sessions", new JSONArray().put(fields("sessionId", NAMED, "machineId", MACHINE, "title", "Second conversation",
                        "status", "SESSION_STATUS_IDLE", "agent", "her", "modelSelection", fields("instanceId", "her"))));
    }

    private static JSONObject state(String route, String nativeId, JSONObject snapshot) {
        return state(route, nativeId, snapshot, null);
    }

    private static JSONObject state(String route, String nativeId, JSONObject snapshot, String announcedMain) {
        return fields("machineId", MACHINE, "sessionId", route, "conversation", route.isEmpty() ? "" : nativeId,
                "online", false, "bot", fields("id", BOT, "default", true, "session_id", announcedMain), "snapshot", snapshot);
    }

    private static JSONObject snapshot(String nativeId, int sequence, String caption, String photo, String... more) {
        JSONArray blocks = new JSONArray().put(fields("type", "text", "text", caption));
        if (photo != null) blocks.put(fields("type", "image", "mime_type", "image/png", "data", photo));
        for (String item : more) blocks.put(fields("type", "image", "mime_type", "image/png", "data", item));
        JSONObject message = fields("type", "message", "message_id", MESSAGE,
                "message", fields("role", "user", "content", blocks));
        return fields("session", fields("session_id", nativeId), "last_seq", sequence,
                "transcript", fields("items", new JSONArray().put(message)));
    }

    private static JSONObject receipt(String owner, String session, int revision, String photo, String... more) {
        return fields("owner", owner, "device", DEVICE, "machine", MACHINE, "bot", BOT, "session", session,
                "snapshot", snapshot(session, revision, CAPTION, photo, more));
    }

    private static String png(int color) throws Exception {
        Bitmap bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            bitmap.eraseColor(color);
            require(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes), "Could not encode the offline picture");
            return Base64.getEncoder().encodeToString(bytes.toByteArray());
        } finally {
            bitmap.recycle();
        }
    }

    private static View lightbox(HermeshUi ui) {
        var roots = WindowInspector.getGlobalWindowViews();
        for (int i = roots.size() - 1; i >= 0; i--) {
            View root = roots.get(i);
            if (root.isAttachedToWindow() && root.isShown() && action(root, ui.t("Close", "关闭")) != null
                    && text(root, "1 / 1") != null) return root;
        }
        return null;
    }

    private static boolean hasPixels(View root) {
        View found = find(root, v -> v instanceof ImageView image && image.getDrawable() instanceof BitmapDrawable);
        if (!(found instanceof ImageView image) || !(image.getDrawable() instanceof BitmapDrawable picture)) return false;
        Bitmap bitmap = picture.getBitmap();
        return bitmap != null && !bitmap.isRecycled() && bitmap.getWidth() == WIDTH && bitmap.getHeight() == HEIGHT
                && bitmap.getPixel(0, 0) == SHADE;
    }

    private static View action(View root, String name) {
        return find(root, v -> v.isClickable() && TextUtils.equals(name, v.getContentDescription()));
    }

    private static View text(View root, String words) {
        return find(root, v -> v instanceof TextView text && words.contentEquals(text.getText()));
    }

    private static View find(View view, Predicate<View> match) {
        if (view == null || view.getVisibility() != View.VISIBLE) return null;
        if (match.test(view)) return view;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View found = find(group.getChildAt(i), match);
            if (found != null) return found;
        }
        return null;
    }

    private static boolean click(View control) {
        if (control == null || !control.isAttachedToWindow() || !control.isShown() || !control.isEnabled()) return false;
        Rect local = new Rect(0, 0, control.getWidth(), control.getHeight());
        if (!local.isEmpty()) control.requestRectangleOnScreen(local, true);
        return control.getGlobalVisibleRect(new Rect()) && control.performClick();
    }

    private static void await(Instrumentation test, String failure, BooleanSupplier check) {
        long deadline = SystemClock.uptimeMillis() + 5_000;
        do {
            boolean[] ready = {false};
            onMain(test, () -> ready[0] = check.getAsBoolean());
            if (ready[0]) return;
            SystemClock.sleep(35);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Offline Her inline photo: " + failure);
    }

    private static void staysHidden(Instrumentation test, BooleanSupplier hidden, String failure) {
        // The read latch precedes receipt parsing; keep observing across later UI dispatches.
        long until = SystemClock.uptimeMillis() + 250;
        do {
            test.waitForIdleSync();
            onMain(test, () -> require(hidden.getAsBoolean(), failure));
            SystemClock.sleep(35);
        } while (SystemClock.uptimeMillis() < until);
    }

    private static void require(boolean pass, String failure) {
        if (!pass) throw new AssertionError("Offline Her inline photo: " + failure);
    }
}
