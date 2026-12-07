package ai.hermesh.android;

import android.app.Activity;
import android.graphics.Bitmap;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** Ordered picture navigation within one authenticated delivery message. */
final class HerDeliveryGallery implements AutoCloseable {
    private final SessionImageLightbox lightbox;
    private final HerDeliveryPreview preview;
    private final Predicate<HerService.DeliveryScope> currentScope;
    private Display active;

    HerDeliveryGallery(Activity activity, HermeshUi ui, HerService service, HerDeliveryPreview preview) {
        this(activity, ui, preview, scope -> scope.equals(service.deliveryScope(scope.machine(), scope.bot())));
    }

    HerDeliveryGallery(Activity activity, HermeshUi ui, HerDeliveryPreview preview,
                       Predicate<HerService.DeliveryScope> currentScope) {
        lightbox = new SessionImageLightbox(activity, ui);
        this.preview = preview;
        this.currentScope = currentScope;
    }

    /** The source must already mark the immutable delivery record as an image. */
    static boolean image(HerDeliveryPreview.Ref ref) {
        return HerDeliveryPreview.canShare(ref) && ref.file() != null
                && ref.file().size() > 0 && !ref.large();
    }

    boolean show(HerService.DeliveryScope scope, List<HerDeliveryPreview.Ref> pictures, int selected,
                 BooleanSupplier current) {
        if (scope == null || pictures == null || selected < 0 || selected >= pictures.size()
                || pictures.size() > SessionImageLightbox.MAX_IMAGES || !preview.galleryAvailable()
                || current == null || !current.getAsBoolean() || !currentScope.test(scope)) return false;
        HerDeliveryPreview.Ref tapped = pictures.get(selected);
        if (!image(tapped)) return false;
        List<String> names = new ArrayList<>(pictures.size());
        HashSet<HerDeliveryPreview.Ref> unique = new HashSet<>();
        for (HerDeliveryPreview.Ref ref : pictures) {
            if (!image(ref) || !scope.bot().equals(ref.bot()) || !scope.session().equals(ref.session())
                    || !tapped.call().equals(ref.call()) || !unique.add(ref)) return false;
            names.add(ref.file().name());
        }
        dismiss();
        preview.dismiss();
        Display displayed = new Display(scope, List.copyOf(pictures), current);
        active = displayed;
        lightbox.show(names, selected, (index, reading, complete) -> load(displayed, index, reading, complete),
                index -> save(displayed, index), index -> share(displayed, index), () -> clear(displayed));
        return true;
    }

    void refresh() {
        if (active != null && !live(active)) dismiss();
    }

    void dismiss() {
        Display displayed = active;
        if (displayed != null) clear(displayed);
        lightbox.dismiss();
    }

    @Override public void close() { dismiss(); }

    private boolean live(Display displayed) {
        return active == displayed && displayed.current.getAsBoolean() && currentScope.test(displayed.scope);
    }

    private void clear(Display displayed) {
        if (active == displayed) active = null;
        displayed.loaded = null;
    }

    private void load(Display displayed, int index, BooleanSupplier reading,
                      Consumer<SessionImageLightbox.Result> complete) {
        displayed.loaded = null;
        if (!live(displayed)) {
            refresh();
            return;
        }
        HerDeliveryPreview.Ref ref = displayed.pictures.get(index);
        preview.loadGallery(displayed.scope, ref, reading, verified -> {
            Bitmap bitmap = verified == null ? null : verified.preview().image();
            if (!reading.getAsBoolean() || !live(displayed)) {
                if (bitmap != null && !bitmap.isRecycled()) bitmap.recycle();
                refresh();
                return;
            }
            if (bitmap == null) {
                complete.accept(new SessionImageLightbox.Result(null, SessionImageLightbox.Failure.UNAVAILABLE));
                return;
            }
            displayed.loaded = new Loaded(index, ref, verified.bytes());
            complete.accept(new SessionImageLightbox.Result(bitmap, null));
        });
    }

    private void save(Display displayed, int index) {
        Loaded selected = displayed.loaded;
        if (selected != null && selected.index == index && live(displayed)) {
            preview.saveGallery(displayed.scope, selected.ref, selected.bytes);
        }
    }

    private void share(Display displayed, int index) {
        Loaded selected = displayed.loaded;
        if (selected != null && selected.index == index && live(displayed)) {
            preview.shareSelected(displayed.scope, selected.ref, () -> displayed.loaded == selected && live(displayed));
        }
    }

    private static final class Display {
        final HerService.DeliveryScope scope;
        final List<HerDeliveryPreview.Ref> pictures;
        final BooleanSupplier current;
        Loaded loaded;

        Display(HerService.DeliveryScope scope, List<HerDeliveryPreview.Ref> pictures, BooleanSupplier current) {
            this.scope = scope;
            this.pictures = pictures;
            this.current = current;
        }
    }

    private record Loaded(int index, HerDeliveryPreview.Ref ref, byte[] bytes) {}
}
