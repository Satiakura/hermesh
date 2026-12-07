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
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.IOException;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Loads only visible, verified attachments into a small memory cache for one selected session. */
final class SessionImageThumbnails implements AutoCloseable {
    static final int MAX_EDGE = 192;
    private static final int MAX_READS = 2, CACHE_BYTES = 2 * 1024 * 1024;
    private static final Set<String> IMAGE_MIME = Set.of("image/png", "image/x-png", "image/jpeg", "image/jpg",
            "image/gif", "image/webp", "image/bmp", "image/x-ms-bmp", "image/avif", "image/heic", "image/heif");

    record Scope(String owner, String device, String machine, String session) {
        boolean valid() {
            return !owner.trim().isEmpty() && !device.trim().isEmpty()
                    && !machine.trim().isEmpty() && !session.trim().isEmpty();
        }
    }

    interface Reader {
        Bitmap read(Scope scope, ConversationMedia.Ref image, int maxEdge) throws Exception;
    }

    interface Gallery {
        void open(Scope scope, List<ConversationMedia.Ref> images, int initialIndex);
    }

    private record Key(String hash, long size) {}

    private final HermeshUi ui;
    private final Supplier<Scope> selected;
    private final BooleanSupplier canRead;
    private final Reader reader;
    private final Gallery gallery;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newFixedThreadPool(MAX_READS);
    private final Set<Tile> attached = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<Key> loading = new HashSet<>();
    private final LruCache<Key, Bitmap> cache = new LruCache<>(CACHE_BYTES) {
        @Override protected int sizeOf(Key key, Bitmap image) { return image.getAllocationByteCount(); }
    };
    private final LruCache<Key, Boolean> failed = new LruCache<>(32);
    private final ViewTreeObserver.OnPreDrawListener beforeDraw = () -> { refresh(); return true; };
    private final Rect visible = new Rect();
    private ViewTreeObserver tree;
    private Scope cacheScope;
    private boolean closed, wasReady;
    private volatile int generation;
    private int running;

    SessionImageThumbnails(HermeshUi ui, Supplier<Scope> selected, BooleanSupplier canRead, Reader reader, Gallery gallery) {
        this.ui = ui;
        this.selected = selected;
        this.canRead = canRead;
        this.reader = reader;
        this.gallery = gallery;
    }

    Scope scope() {
        Scope value = selected.get();
        return value != null && value.valid() ? value : null;
    }

    static ConversationMedia.Ref imageRef(JSONObject attachment, String fallback) {
        if (attachment == null) return null;
        String declared = attachment.optString("mimeType").trim().toLowerCase(Locale.ROOT);
        try {
            ConversationMedia.Ref ref = ConversationMedia.reference(attachment, fallback);
            if (ref.size() == 0) return null;
            boolean image = IMAGE_MIME.contains(declared) || (declared.isEmpty() || "application/octet-stream".equals(declared))
                    && ref.name().toLowerCase(Locale.ROOT).matches(".+\\.(png|jpe?g|gif|webp|bmp|avif|heic|heif)");
            return image ? ref : null;
        } catch (IOException invalid) {
            return null;
        }
    }

    View tile(Context context, Scope scope, List<ConversationMedia.Ref> images, int index) {
        return new Tile(context, scope, images, index);
    }

    private void watch(Tile tile) {
        if (closed) return;
        attached.add(tile);
        ViewTreeObserver observer = tile.getViewTreeObserver();
        if (tree != observer) {
            unwatchTree();
            tree = observer;
            tree.addOnPreDrawListener(beforeDraw);
        }
    }

    private void unwatchTree() {
        if (tree != null && tree.isAlive()) tree.removeOnPreDrawListener(beforeDraw);
        tree = null;
    }

    void refresh() {
        if (closed) return;
        Scope current = scope();
        if (!Objects.equals(cacheScope, current)) {
            invalidate();
            cacheScope = current;
        }
        boolean ready = current != null && canRead.getAsBoolean();
        if (ready && !wasReady) failed.evictAll();
        wasReady = ready;
        for (Tile tile : attached) {
            if (!tile.scope.equals(current) || !tile.isShown() || !tile.getGlobalVisibleRect(visible)) {
                tile.show(null, false);
                continue;
            }
            Bitmap image = cache.get(tile.key);
            if (image == null) image = tile.shown;
            boolean unavailable = failed.get(tile.key) != null;
            tile.show(image, unavailable);
            if (ready && image == null && !unavailable && running < MAX_READS && loading.add(tile.key)) {
                fetch(current, tile.key, tile.ref);
            }
        }
    }

    private void fetch(Scope scope, Key key, ConversationMedia.Ref ref) {
        int ticket = generation;
        running++;
        worker.execute(() -> {
            Bitmap image = null;
            try {
                if (generation == ticket) image = reader.read(scope, ref, MAX_EDGE);
            } catch (Exception unavailable) {
                // The tile retains its name and can still open the gallery to retry.
            }
            Bitmap decoded = image;
            main.post(() -> {
                running--;
                if (closed || generation != ticket || !scope.equals(scope())) {
                    if (decoded != null) decoded.recycle();
                    refresh();
                    return;
                }
                loading.remove(key);
                if (decoded != null && !decoded.isRecycled() && decoded.getWidth() <= MAX_EDGE && decoded.getHeight() <= MAX_EDGE) {
                    cache.put(key, decoded);
                } else {
                    if (decoded != null) decoded.recycle();
                    if (canRead.getAsBoolean()) failed.put(key, true);
                }
                refresh();
            });
        });
    }

    void invalidate() {
        generation++;
        cacheScope = null;
        loading.clear();
        cache.evictAll();
        failed.evictAll();
        for (Tile tile : attached) tile.show(null, false);
    }

    @Override public void close() {
        closed = true;
        invalidate();
        unwatchTree();
        attached.clear();
        worker.shutdown();
    }

    private final class Tile extends FrameLayout {
        final Scope scope;
        final ConversationMedia.Ref ref;
        final Key key;
        final ImageView photo;
        final TextView label;
        Bitmap shown;
        boolean unavailable;

        Tile(Context context, Scope scope, List<ConversationMedia.Ref> images, int index) {
            super(context);
            this.scope = scope;
            ref = images.get(index);
            key = new Key(ref.hash(), ref.size());
            setBackground(ui.shape(LIGHT, 12, FAINT));
            setClipToOutline(true);
            setFocusable(true);
            setContentDescription(ref.name());
            setAccessibilityDelegate(new AccessibilityDelegate() {
                @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    info.setClassName(Button.class.getName());
                }
            });
            photo = new ImageView(context);
            photo.setScaleType(ImageView.ScaleType.CENTER_CROP);
            photo.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            addView(photo, new LayoutParams(MATCH, MATCH));
            label = ui.text(ref.name(), 11, MUTED, true);
            label.setGravity(Gravity.CENTER);
            ui.limit(label, 2);
            ui.pad(label, 6, 4, 6, 4);
            label.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            addView(label, new LayoutParams(MATCH, MATCH));
            setOnClickListener(view -> {
                if (!closed && isAttachedToWindow() && isShown() && getGlobalVisibleRect(visible)
                        && scope.equals(SessionImageThumbnails.this.scope())) gallery.open(scope, images, index);
            });
        }

        void show(Bitmap image, boolean failed) {
            if (image == shown && failed == unavailable) return;
            shown = image;
            unavailable = failed;
            photo.setImageBitmap(image);
            label.setVisibility(image == null ? VISIBLE : GONE);
            if (image == null) label.setText(failed ? ref.name() + "\n" + ui.t("Open to retry", "打开重试") : ref.name());
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            watch(this);
        }

        @Override protected void onDetachedFromWindow() {
            attached.remove(this);
            if (attached.isEmpty()) unwatchTree();
            show(null, false);
            super.onDetachedFromWindow();
        }
    }
}
