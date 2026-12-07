package ai.hermesh.android;

import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.BitmapDrawable;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** A mounted sent-image tile must keep lazy reads within the selected Her conversation. */
final class HerDeliveryThumbnailInstrumentation {
    private static final HerDeliveryThumbnails.Scope EXACT = new HerDeliveryThumbnails.Scope(
            "o_aaaaaaaaaaaaaaaaaaaaaaaa", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            "m_bbbbbbbbbbbbbbbbbbbbbbbb", "fixture-bot", "fixture-her-conversation", "fixture-live-connection");

    static void run(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        AtomicReference<HerDeliveryThumbnails.Scope> selected = new AtomicReference<>(EXACT);
        HerDeliveryPreview.Ref visible = ref("visible.png", "fixture-visible-call");
        HerDeliveryPreview.Ref gone = ref("gone.png", "fixture-gone-call");
        HerDeliveryPreview.Ref late = ref("late.png", "fixture-late-call");
        List<HerDeliveryPreview.Ref> reads = new CopyOnWriteArrayList<>(), opened = new CopyOnWriteArrayList<>();
        AtomicReference<String> unexpected = new AtomicReference<>();
        AtomicReference<Bitmap> rejected = new AtomicReference<>();
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        HerDeliveryThumbnails thumbnails = new HerDeliveryThumbnails(ui, (scope, image) -> {
            reads.add(image);
            if (!EXACT.equals(scope) || !image.equals(visible) && !image.equals(late)) {
                unexpected.set("Unrelated scope or nonvisible thumbnail reached the reader");
                return null;
            }
            if (image.equals(late)) {
                entered.countDown();
                if (!release.await(8, TimeUnit.SECONDS)) {
                    unexpected.set("Fixture did not release thumbnail");
                    return null;
                }
            }
            Bitmap bitmap = Bitmap.createBitmap(16, 10, Bitmap.Config.ARGB_8888);
            bitmap.eraseColor(image.equals(visible) ? Color.RED : Color.BLUE);
            if (image.equals(late)) rejected.set(bitmap);
            return bitmap;
        });
        Dialog[] window = new Dialog[1];
        ScrollView[] scroll = new ScrollView[1];
        View[] first = new View[1], delayed = new View[1];
        BooleanSupplier current = () -> EXACT.equals(selected.get());
        try {
            onMain(test, () -> {
                LinearLayout rows = ui.column();
                first[0] = thumbnails.tile(activity, selected::get, visible, current, () -> opened.add(visible));
                View hidden = thumbnails.tile(activity, selected::get, gone, current, () -> opened.add(gone));
                delayed[0] = thumbnails.tile(activity, selected::get, late, current, () -> opened.add(late));
                ui.add(rows, first[0], HermeshUi.MATCH, 92);
                hidden.setVisibility(View.GONE);
                ui.add(rows, hidden, HermeshUi.MATCH, 92);
                ui.space(rows, 640);
                ui.add(rows, delayed[0], HermeshUi.MATCH, 92);
                scroll[0] = ui.scroll(rows);
                window[0] = new Dialog(activity);
                window[0].setContentView(scroll[0], new ViewGroup.LayoutParams(HermeshUi.MATCH, ui.dp(225)));
                window[0].show();
            });
            await(test, "The actual visible thumbnail never rendered", () -> hasPixels(first[0], Color.RED));
            onMain(test, () -> {
                require(!delayed[0].getGlobalVisibleRect(new Rect()), "The second tile must start outside the viewport");
                thumbnails.refresh();
                require(reads.equals(List.of(visible)) && opened.isEmpty(),
                        "Mounting must not read hidden/offscreen files or open an image");
                require(first[0].getGlobalVisibleRect(new Rect())
                                && first[0].performClick() && opened.equals(List.of(visible)),
                        "Only explicit selection opens the exact attached delivery");
                scroll[0].scrollTo(0, delayed[0].getTop());
            });
            require(entered.await(5, TimeUnit.SECONDS), "Scrolling to a delivery did not start its thumbnail");
            onMain(test, () -> {
                require(!first[0].getGlobalVisibleRect(new Rect()) && delayed[0].getGlobalVisibleRect(new Rect()),
                        "The delayed tile must be visible only after scrolling");
                selected.set(new HerDeliveryThumbnails.Scope(EXACT.owner(), EXACT.device(), EXACT.machine(),
                        EXACT.bot(), EXACT.session(), "fixture-replaced-connection"));
                thumbnails.refresh();
            });
            release.countDown();
            await(test, "An old connection's late bitmap was not discarded",
                    () -> rejected.get() != null && rejected.get().isRecycled() && !hasPixels(delayed[0], Color.BLUE));
            onMain(test, () -> {
                delayed[0].performClick();
                require(opened.equals(List.of(visible)) && reads.equals(List.of(visible, late))
                                && unexpected.get() == null,
                        "The stale connection must neither display nor open an image: " + unexpected.get());
            });
        } finally {
            release.countDown();
            onMain(test, () -> {
                if (window[0] != null) window[0].dismiss();
                thumbnails.close();
            });
        }
    }

    private static HerDeliveryPreview.Ref ref(String name, String call) {
        String hash = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789";
        return new HerDeliveryPreview.Ref(EXACT.bot(), EXACT.session(), call,
                "/fixture/bots/" + EXACT.bot() + "/sent/" + hash + "/" + name,
                new ConversationMedia.Ref(hash, name, "image/png", 1024));
    }

    private static boolean hasPixels(View tile, int color) {
        if (!(tile instanceof ViewGroup group) || !(group.getChildAt(0) instanceof ImageView image)
                || !(image.getDrawable() instanceof BitmapDrawable drawable)) return false;
        Bitmap bitmap = drawable.getBitmap();
        return !bitmap.isRecycled() && bitmap.getPixel(0, 0) == color;
    }

    private static void await(Instrumentation test, String failure, BooleanSupplier ready) {
        long deadline = SystemClock.uptimeMillis() + 5_000;
        do {
            boolean[] complete = {false};
            onMain(test, () -> complete[0] = ready.getAsBoolean());
            if (complete[0]) return;
            SystemClock.sleep(35);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Her delivery thumbnail: " + failure);
    }

    private static void require(boolean valid, String failure) {
        if (!valid) throw new AssertionError("Her delivery thumbnail: " + failure);
    }
}
