package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.view.Gravity;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.TextView;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Schedules one visible Her thumbnail at a time. Only small bitmaps and keys are cached. */
final class HerThumbnailTiles<K> implements AutoCloseable {
    static final int EDGE = 256;
    private static final int CACHE_BYTES = 2 * 1024 * 1024;

    record Source<K>(K key, Callable<Bitmap> read) { }

    private final HermeshUi ui;
    private final int height, corner;
    private final ImageView.ScaleType scale;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Set<Tile> attached = new HashSet<>();
    private final Rect visible = new Rect();
    private final LruCache<K, Bitmap> cache = new LruCache<>(CACHE_BYTES) {
        @Override protected int sizeOf(K key, Bitmap image) { return image.getAllocationByteCount(); }
    };
    private final LruCache<K, Boolean> failed = new LruCache<>(32);
    private final ViewTreeObserver.OnPreDrawListener beforeDraw = () -> { refresh(); return true; };
    private ViewTreeObserver tree;
    private volatile int generation;
    private boolean running, closed;

    HerThumbnailTiles(HermeshUi ui, int height, int corner, ImageView.ScaleType scale) {
        this.ui = ui;
        this.height = height;
        this.corner = corner;
        this.scale = scale;
    }

    View tile(Context context, String caption, String spoken, Supplier<Source<K>> source,
              BooleanSupplier current, Runnable open) {
        return new Tile(context, caption, spoken, source, current, open);
    }

    void refresh() {
        if (closed) return;
        for (Tile tile : attached) {
            Source<K> source = tile.isShown() && tile.getGlobalVisibleRect(visible) ? tile.source() : null;
            Bitmap image = source == null ? null : cache.get(source.key());
            tile.show(image);
            if (source != null && image == null && !running && failed.get(source.key()) == null) fetch(tile, source);
        }
    }

    private void fetch(Tile tile, Source<K> source) {
        int request = generation;
        running = true;
        worker.execute(() -> {
            Bitmap found = null;
            try {
                if (request == generation) found = source.read().call();
            } catch (Exception unavailable) {
                // Keep the caption available as a gallery entry.
            }
            Bitmap image = found;
            main.post(() -> {
                running = false;
                Source<K> selected = tile.source();
                if (!closed && request == generation && selected != null && source.key().equals(selected.key())) {
                    if (image == null) failed.put(source.key(), true);
                    else cache.put(source.key(), image);
                } else if (image != null) {
                    image.recycle();
                }
                refresh();
            });
        });
    }

    void invalidate() {
        generation++;
        cache.evictAll();
        failed.evictAll();
        for (Tile tile : attached) tile.show(null);
    }

    @Override public void close() {
        closed = true;
        invalidate();
        unwatch();
        attached.clear();
        worker.shutdownNow();
    }

    private void unwatch() {
        if (tree != null && tree.isAlive()) tree.removeOnPreDrawListener(beforeDraw);
        tree = null;
    }

    private final class Tile extends FrameLayout {
        private final Supplier<Source<K>> selection;
        private final BooleanSupplier current;
        private final ImageView photo;
        private final TextView label;
        private Bitmap displayed;

        Tile(Context context, String caption, String spoken, Supplier<Source<K>> selection,
             BooleanSupplier current, Runnable open) {
            super(context);
            this.selection = selection;
            this.current = current;
            setBackground(ui.shape(LIGHT, corner, FAINT));
            setClipToOutline(true);
            setMinimumHeight(ui.dp(height));
            setFocusable(true);
            setContentDescription(spoken);
            setAccessibilityDelegate(new AccessibilityDelegate() {
                @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    info.setClassName(ImageButton.class.getName());
                }
            });
            photo = new ImageView(context);
            photo.setScaleType(scale);
            photo.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            addView(photo, new LayoutParams(MATCH, MATCH));
            label = ui.text(caption, 13, MUTED, true);
            label.setGravity(Gravity.CENTER);
            ui.pad(label, 8, 6, 8, 6);
            ui.limit(label, 2);
            label.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            addView(label, new LayoutParams(MATCH, MATCH));
            setOnClickListener(view -> {
                if (!closed && isAttachedToWindow() && current.getAsBoolean()) open.run();
            });
        }

        Source<K> source() {
            return !closed && isAttachedToWindow() && current.getAsBoolean() ? selection.get() : null;
        }

        void show(Bitmap image) {
            if (displayed == image) return;
            displayed = image;
            photo.setImageBitmap(image);
            label.setVisibility(image == null ? VISIBLE : GONE);
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (closed) return;
            attached.add(this);
            ViewTreeObserver now = getViewTreeObserver();
            if (now != tree) {
                unwatch();
                tree = now;
                tree.addOnPreDrawListener(beforeDraw);
            }
        }

        @Override protected void onDetachedFromWindow() {
            attached.remove(this);
            if (attached.isEmpty()) unwatch();
            show(null);
            super.onDetachedFromWindow();
        }
    }
}
