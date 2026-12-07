package ai.hermesh.android;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;

import java.lang.ref.WeakReference;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/** Visible, cropped thumbnails for the photos inside one owner message. */
final class HerOwnPhotoThumbnails implements AutoCloseable {
    private final HermeshUi ui;
    private final HerThumbnailTiles<Key> tiles;

    HerOwnPhotoThumbnails(HermeshUi ui) {
        this.ui = ui;
        tiles = new HerThumbnailTiles<>(ui, 72, 12, ImageView.ScaleType.CENTER_CROP);
    }

    View tile(Context context, HerOwnPhotos.Scope scope, HerOwnPhotos.Photo picture, int position,
              BooleanSupplier current, Runnable open) {
        int number = position + 1;
        String caption = ui.t("Photo " + number, "照片 " + number);
        String spoken = ui.t("Open photo " + number, "打开第 " + number + " 张照片");
        var source = new HerThumbnailTiles.Source<>(new Key(scope, position, picture),
                () -> HerOwnPhotos.thumbnail(picture, HerThumbnailTiles.EDGE));
        return tiles.tile(context, caption, spoken, () -> source, current, open);
    }

    View wrap(Context context, List<View> photos) {
        int edge = ui.dp(72);
        PhotoRows view = new PhotoRows(context, edge, ui.dp(6));
        for (View photo : photos) view.addView(photo, new ViewGroup.LayoutParams(edge, edge));
        return view;
    }

    void refresh() { tiles.refresh(); }
    void invalidate() { tiles.invalidate(); }
    @Override public void close() { tiles.close(); }

    private static final class PhotoRows extends ViewGroup {
        private final int tile, gap;
        private int edge, columns;

        PhotoRows(Context context, int tile, int gap) {
            super(context);
            this.tile = tile;
            this.gap = gap;
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int count = getChildCount();
            int desired = Math.max(0, (tile + gap) * count - gap);
            int width = resolveSize(desired, widthSpec);
            edge = Math.min(tile, width);
            columns = Math.max(1, (width + gap) / (tile + gap));
            int rows = (count + columns - 1) / columns;
            int art = MeasureSpec.makeMeasureSpec(edge, MeasureSpec.EXACTLY);
            for (int i = 0; i < count; i++) getChildAt(i).measure(art, art);
            setMeasuredDimension(width, resolveSize(Math.max(0, (edge + gap) * rows - gap), heightSpec));
        }

        @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
            int pace = edge + gap;
            for (int first = 0; first < getChildCount(); first += columns) {
                int count = Math.min(columns, getChildCount() - first);
                int y = first / columns * pace;
                for (int i = 0; i < count; i++) {
                    int x = rtl ? (count - 1 - i) * pace : getWidth() - (count - i) * pace + gap;
                    getChildAt(first + i).layout(x, y, x + edge, y + edge);
                }
            }
        }
    }

    // The thumbnail cache must not retain the message's potentially large inline bytes.
    private static final class Key {
        private final HerOwnPhotos.Scope scope;
        private final int position, hash;
        private final WeakReference<HerOwnPhotos.Photo> photo;

        Key(HerOwnPhotos.Scope scope, int position, HerOwnPhotos.Photo photo) {
            this.scope = scope;
            this.position = position;
            this.photo = new WeakReference<>(photo);
            hash = Objects.hash(scope, position, photo);
        }

        @Override public int hashCode() { return hash; }

        @Override public boolean equals(Object other) {
            if (other == this) return true;
            if (!(other instanceof Key key) || hash != key.hash || position != key.position || !scope.equals(key.scope)) {
                return false;
            }
            HerOwnPhotos.Photo a = photo.get(), b = key.photo.get();
            return a != null && a.equals(b);
        }
    }
}
