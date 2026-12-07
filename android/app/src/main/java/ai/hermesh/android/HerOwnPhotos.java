package ai.hermesh.android;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** Read-only picture viewer for the owner's inline send blocks in one exact Her message. */
final class HerOwnPhotos implements AutoCloseable {
    private static final int MAX_BYTES = 10 * 1024 * 1024, MAX_TOTAL_BYTES = 40 * 1024 * 1024;
    private static final int MAX_SOURCE_SIDE = 16_384, MAX_SOURCE_PIXELS = 48_000_000, FULL_EDGE = 2048;
    private static final Set<String> MIMES = Set.of("image/jpeg", "image/png", "image/gif", "image/webp");
    private static final Pattern OWNER = Pattern.compile("o_[a-z2-7]{24}"), DEVICE = Pattern.compile("[a-z2-7]{52}"),
            MACHINE = Pattern.compile("m_[a-z2-7]{24}"), BOT = Pattern.compile("[A-Za-z0-9_-]{1,64}"),
            SESSION = Pattern.compile("[A-Za-z0-9_.:-]{1,128}"), MESSAGE = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    record Scope(String owner, String device, String machine, String bot, String session, String message) {
        boolean valid() {
            return matches(OWNER, owner) && matches(DEVICE, device) && matches(MACHINE, machine)
                    && matches(BOT, bot) && matches(SESSION, session) && matches(MESSAGE, message);
        }
    }

    static final class Photo {
        private final String mime, encoded;
        private final int bytes;

        private Photo(String mime, String encoded, int bytes) {
            this.mime = mime;
            this.encoded = encoded;
            this.bytes = bytes;
        }

        String mime() { return mime; }

        @Override public boolean equals(Object other) {
            return this == other || other instanceof Photo photo && bytes == photo.bytes
                    && mime.equals(photo.mime) && encoded.equals(photo.encoded);
        }

        @Override public int hashCode() { return 31 * mime.hashCode() + bytes; }
        @Override public String toString() { return "Photo[" + mime + ", " + bytes + " bytes]"; }
    }

    interface Decoder { Bitmap decode(Photo photo) throws IOException; }

    private final Activity activity;
    private final HermeshUi ui;
    private final SessionImageLightbox lightbox;
    private final Decoder decoder;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(1), new ThreadPoolExecutor.DiscardOldestPolicy());
    private Display active;

    HerOwnPhotos(Activity activity, HermeshUi ui) {
        this(activity, ui, HerOwnPhotos::full);
    }

    HerOwnPhotos(Activity activity, HermeshUi ui, Decoder decoder) {
        this.activity = activity;
        this.ui = ui;
        this.decoder = decoder;
        lightbox = new SessionImageLightbox(activity, ui);
    }

    /** Accept at most a bounded ordered set; validate the encoding without allocating decoded data on this thread. */
    static List<Photo> project(JSONArray blocks) {
        if (blocks == null) return List.of();
        List<Photo> photos = new ArrayList<>();
        int count = 0, budget = MAX_TOTAL_BYTES;
        for (int i = 0; i < blocks.length(); i++) {
            JSONObject block = blocks.optJSONObject(i);
            if (block == null || !"image".equals(block.opt("type"))) continue;
            if (++count > SessionImageLightbox.MAX_IMAGES || budget <= 0) break;
            if (!(block.opt("mime_type") instanceof String mime) || !MIMES.contains(mime)
                    || !(block.opt("data") instanceof String data)) continue;
            int bytes = decodedLength(data);
            if (bytes <= 0 || bytes > budget) continue;
            budget -= bytes; // Bound the work even if this candidate turns out to be malformed.
            if (!canonical(data)) continue;
            byte[] header = Base64.getDecoder().decode(data.substring(0, Math.min(16, data.length())));
            if (mime.equals(signature(header))) photos.add(new Photo(mime, data, bytes));
        }
        return List.copyOf(photos);
    }

    boolean show(Scope scope, List<Photo> photos, int selected, BooleanSupplier current) {
        if (scope == null || !scope.valid() || photos == null || selected < 0 || selected >= photos.size()
                || photos.size() > SessionImageLightbox.MAX_IMAGES || worker.isShutdown()
                || activity.isFinishing() || activity.isDestroyed() || current == null || !current.getAsBoolean()) return false;
        int bytes = 0;
        for (Photo photo : photos) {
            if (photo == null || photo.bytes > MAX_TOTAL_BYTES - bytes) return false;
            bytes += photo.bytes;
        }
        dismiss();
        Display shown = new Display(scope, List.copyOf(photos), current);
        active = shown;
        lightbox.show(Collections.nCopies(photos.size(), ui.t("Picture", "图片")), selected,
                (index, request, complete) -> load(shown, index, request, complete),
                null, null, () -> { if (active == shown) active = null; });
        return true;
    }

    void refresh() {
        if (active != null && !live(active)) dismiss();
    }

    void dismiss() {
        active = null;
        lightbox.dismiss();
    }

    @Override public void close() {
        dismiss();
        worker.shutdownNow();
    }

    private boolean live(Display shown) {
        return active == shown && !activity.isFinishing() && !activity.isDestroyed() && shown.current.getAsBoolean();
    }

    private void load(Display shown, int index, BooleanSupplier request, Consumer<SessionImageLightbox.Result> complete) {
        if (!live(shown)) {
            refresh();
            return;
        }
        worker.execute(() -> {
            if (!request.getAsBoolean()) return;
            Bitmap bitmap = null;
            SessionImageLightbox.Failure failure = null;
            try {
                bitmap = decoder.decode(shown.photos.get(index));
            } catch (TooLarge e) {
                failure = SessionImageLightbox.Failure.TOO_LARGE;
            } catch (IOException | RuntimeException e) {
                failure = SessionImageLightbox.Failure.UNAVAILABLE;
            }
            Bitmap loaded = bitmap;
            SessionImageLightbox.Failure status = failure;
            activity.runOnUiThread(() -> {
                if (live(shown) && request.getAsBoolean()) {
                    complete.accept(new SessionImageLightbox.Result(loaded, status));
                } else {
                    if (loaded != null && !loaded.isRecycled()) loaded.recycle();
                    refresh();
                }
            });
        });
    }

    static Bitmap thumbnail(Photo photo, int maxEdge) throws IOException {
        if (maxEdge < 1 || maxEdge > 512) throw new IllegalArgumentException("Thumbnail edge");
        return decode(photo, maxEdge);
    }

    static Bitmap full(Photo photo) throws IOException { return decode(photo, FULL_EDGE); }

    private static Bitmap decode(Photo photo, int maxEdge) throws IOException {
        byte[] data;
        try { data = Base64.getDecoder().decode(photo.encoded); }
        catch (IllegalArgumentException invalid) { throw new IOException("Invalid picture encoding"); }
        if (data.length != photo.bytes || !photo.mime.equals(signature(data))) throw new IOException("Invalid picture type");
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, options);
        int width = options.outWidth, height = options.outHeight;
        if (width <= 0 || height <= 0 || !photo.mime.equals(options.outMimeType)) throw new IOException("Invalid picture");
        if (width > MAX_SOURCE_SIDE || height > MAX_SOURCE_SIDE || (long) width * height > MAX_SOURCE_PIXELS) {
            throw new TooLarge();
        }
        options.inJustDecodeBounds = false;
        options.inScaled = false;
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        options.inSampleSize = 1;
        int major = Math.max(width, height);
        while ((major + options.inSampleSize - 1) / options.inSampleSize > maxEdge) options.inSampleSize *= 2;
        Bitmap bitmap = BitmapFactory.decodeByteArray(data, 0, data.length, options);
        if (bitmap == null) throw new IOException("Invalid picture");
        if (bitmap.getWidth() > maxEdge || bitmap.getHeight() > maxEdge
                || bitmap.getAllocationByteCount() > 4L * maxEdge * maxEdge) {
            bitmap.recycle();
            throw new TooLarge();
        }
        return bitmap;
    }

    private static String signature(byte[] bytes) {
        if (starts(bytes, 0, 0xff, 0xd8, 0xff)) return "image/jpeg";
        if (starts(bytes, 0, 0x89, 'P', 'N', 'G', 13, 10, 26, 10)) return "image/png";
        if (starts(bytes, 0, 'G', 'I', 'F', '8', '7', 'a') || starts(bytes, 0, 'G', 'I', 'F', '8', '9', 'a')) return "image/gif";
        if (starts(bytes, 0, 'R', 'I', 'F', 'F') && starts(bytes, 8, 'W', 'E', 'B', 'P')) return "image/webp";
        return "";
    }

    private static boolean starts(byte[] bytes, int offset, int... expected) {
        if (bytes.length < offset + expected.length) return false;
        for (int i = 0; i < expected.length; i++) {
            if ((bytes[offset + i] & 255) != expected[i]) return false;
        }
        return true;
    }

    private static int decodedLength(String base64) {
        int length = base64.length();
        if (length < 4 || length > ((MAX_BYTES + 2) / 3) * 4 || (length & 3) != 0) return 0;
        int padding = base64.charAt(length - 1) != '=' ? 0 : base64.charAt(length - 2) == '=' ? 2 : 1;
        int bytes = length / 4 * 3 - padding;
        return bytes <= MAX_BYTES ? bytes : 0;
    }

    private static boolean canonical(String base64) {
        int end = base64.length();
        int last = end;
        while (last > end - 2 && base64.charAt(last - 1) == '=') last--;
        int v = 0;
        for (int i = 0; i < last; i++) {
            v = sextet(base64.charAt(i));
            if (v < 0) return false;
        }
        return switch (end - last) { case 1 -> (v & 3) == 0; case 2 -> (v & 15) == 0; default -> true; };
    }

    private static int sextet(char c) {
        if ('A' <= c && c <= 'Z') return c - 'A';
        if ('a' <= c && c <= 'z') return c - 'a' + 26;
        if ('0' <= c && c <= '9') return c - '0' + 52;
        return c == '+' ? 62 : c == '/' ? 63 : -1;
    }

    private static boolean matches(Pattern pattern, String value) { return value != null && pattern.matcher(value).matches(); }
    private record Display(Scope scope, List<Photo> photos, BooleanSupplier current) {}
    private static final class TooLarge extends IOException {}
}
