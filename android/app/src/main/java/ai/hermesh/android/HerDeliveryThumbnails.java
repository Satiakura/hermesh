package ai.hermesh.android;

import android.content.Context;
import android.graphics.Bitmap;
import android.view.View;
import android.widget.ImageView;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Small in-memory previews of exact Her sent files, requested only when visible. */
final class HerDeliveryThumbnails implements AutoCloseable {
    record Scope(String owner, String device, String machine, String bot, String session, String connection) {
        boolean accepts(HerDeliveryPreview.Ref ref) {
            return !owner.isEmpty() && !device.isEmpty() && !machine.isEmpty() && !connection.isEmpty()
                    && !ref.call().isEmpty() && bot.equals(ref.bot()) && session.equals(ref.session());
        }
    }

    private record Key(Scope scope, HerDeliveryPreview.Ref ref) { }
    interface Reader { Bitmap read(Scope scope, HerDeliveryPreview.Ref ref) throws Exception; }

    private final HermeshUi ui;
    private final Reader reader;
    private final HerThumbnailTiles<Key> tiles;

    HerDeliveryThumbnails(HermeshUi ui) { this(ui, HerDeliveryThumbnails::read); }

    HerDeliveryThumbnails(HermeshUi ui, Reader reader) {
        this.ui = ui;
        this.reader = reader;
        tiles = new HerThumbnailTiles<>(ui, 152, 16, ImageView.ScaleType.FIT_CENTER);
    }

    View tile(Context context, Supplier<Scope> selected, HerDeliveryPreview.Ref ref, BooleanSupplier current, Runnable open) {
        String name = ref.file().name();
        return tiles.tile(context, name, ui.t("Open image: ", "打开图片：") + name, () -> {
            Scope scope = ref.large() ? null : selected.get();
            return scope == null || !scope.accepts(ref) ? null
                    : new HerThumbnailTiles.Source<>(new Key(scope, ref), () -> reader.read(scope, ref));
        }, current, open);
    }

    void refresh() { tiles.refresh(); }
    void invalidate() { tiles.invalidate(); }
    @Override public void close() { tiles.close(); }

    private static Bitmap read(Scope scope, HerDeliveryPreview.Ref ref) throws Exception {
        ConversationMedia.Ref file = ref.file();
        if (!scope.accepts(ref) || file.size() <= 0 || file.size() > ConversationMedia.MAX_BYTES) throw new IOException();
        JSONObject target = new JSONObject().put("owner", scope.owner()).put("device", scope.device())
                .put("machine", scope.machine()).put("bot", scope.bot()).put("session", scope.session())
                .put("connection", scope.connection()).put("call", ref.call()).put("snapshot", ref.snapshot())
                .put("name", file.name()).put("sha256", file.hash()).put("size", file.size());
        byte[] raw = NativeCore.unary("AndroidHerDeliveryReadImage", target.toString().getBytes(StandardCharsets.UTF_8), 15_000);
        if (raw.length != file.size()) throw new IOException();
        byte[] data = HerDeliveryPreview.verifiedContent(file, new ByteArrayInputStream(raw));
        return ConversationMedia.boundedImage(new ConversationMedia.Picture(file.name(), file.mime(), data),
                HerThumbnailTiles.EDGE);
    }
}
