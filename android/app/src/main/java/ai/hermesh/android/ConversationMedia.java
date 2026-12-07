package ai.hermesh.android;

import static ai.hermesh.android.HermeshUi.*;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.format.Formatter;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.function.Supplier;

/** Reads only the referenced blob, and exports it only by user action. */
final class ConversationMedia implements AutoCloseable {
    static final int EXPORT_REQUEST = 15;
    static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final int MAX_JSON = 12 * 1024 * 1024;
    private static final int MAX_TEXT_BYTES = 64 * 1024;
    private static final int TOOL_PAGE_CHARS = 16_000;
    private static final String DOWNLOAD_BLOB = "/hermesh.session.v1.SessionService/DownloadBlob";

    private final Activity activity;
    private final HermeshUi ui;
    private final Supplier<String> currentOwner;
    private final AttachmentReader attachments;
    private final ScopedAttachmentReader scopedImages;
    private final Consumer<Intent> shareLauncher;
    private final SessionImageLightbox lightbox;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile int generation;
    private AlertDialog dialog;
    private boolean queuedPreview;
    private Export pendingExport;
    private BooleanSupplier imageScope;
    private boolean closed;

    interface AttachmentReader { JSONObject read(String machine, String session, String key) throws Exception; }
    interface QueuedAttachmentReader { JSONObject read() throws Exception; }
    interface QueuedImageReader { JSONObject read(int index) throws Exception; }
    interface ScopedAttachmentReader {
        JSONObject read(SessionImageThumbnails.Scope scope, String key) throws Exception;
    }
    private interface ImageReader { GalleryFile read(int index) throws Exception; }

    ConversationMedia(Activity activity, HermeshUi ui, Supplier<String> currentOwner) {
        this(activity, ui, currentOwner, ConversationMedia::download, activity::startActivity);
    }

    ConversationMedia(Activity activity, HermeshUi ui, Supplier<String> currentOwner,
                      AttachmentReader attachments, Consumer<Intent> shareLauncher) {
        this(activity, ui, currentOwner, attachments, shareLauncher, ConversationMedia::downloadScopedImage);
    }

    ConversationMedia(Activity activity, HermeshUi ui, Supplier<String> currentOwner,
                      AttachmentReader attachments, Consumer<Intent> shareLauncher, ScopedAttachmentReader scopedImages) {
        this.activity = activity;
        this.ui = ui;
        this.currentOwner = currentOwner;
        this.attachments = attachments;
        this.shareLauncher = shareLauncher;
        this.scopedImages = scopedImages;
        lightbox = new SessionImageLightbox(activity, ui);
    }

    Bitmap attachmentThumbnail(SessionImageThumbnails.Scope scope, Ref ref, int maxEdge) throws Exception {
        return decodeImage(attachmentPicture(scope, ref), maxEdge).bitmap();
    }

    static Bitmap boundedImage(Picture picture, int maxEdge) throws IOException {
        return decodeImage(picture, maxEdge).bitmap();
    }

    private Picture attachmentPicture(SessionImageThumbnails.Scope scope, Ref ref) throws Exception {
        return new Picture(ref.name(), ref.mime(), verifiedBytes(ref, scopedImages.read(scope, ref.hash())));
    }

    void openImageGallery(SessionImageThumbnails.Scope scope, List<Ref> refs, int selected,
                          BooleanSupplier current, BooleanSupplier canRead) {
        showImages(scope.owner(), refs.size(), selected, index -> refs.get(index).name(),
                index -> new GalleryFile(attachmentPicture(scope, refs.get(index)), false), current, canRead);
    }

    void openReplyImageGallery(SessionReplyImages.Scope scope, String run, List<SessionReplyImages.Ref> refs,
                               int selected, BooleanSupplier current, BooleanSupplier canRead) {
        showImages(scope.owner(), refs.size(), selected, index -> refs.get(index).label(), index -> {
            SessionReplyImages.Verified image = SessionReplyImages.readVerified(scope, run, refs.get(index));
            return new GalleryFile(image.picture(), image.turn() == 0);
        }, current, canRead);
    }

    private void showImages(String owner, int count, int selected, IntFunction<String> caption,
                            ImageReader reader, BooleanSupplier current, BooleanSupplier canRead) {
        if (closed || pendingExport != null || !current.getAsBoolean() || !owner.equals(currentOwner.get())
                || selected < 0 || selected >= count) return;
        dismiss();
        int request = generation;
        int begin = Math.max(0, Math.min(selected, count - SessionImageLightbox.MAX_IMAGES));
        List<String> captions = new ArrayList<>();
        for (int index = begin; index < count && captions.size() < SessionImageLightbox.MAX_IMAGES; index++) {
            captions.add(caption.apply(index));
        }
        Gallery gallery = new Gallery();
        BooleanSupplier active = () -> !closed && !activity.isFinishing() && request == generation
                && owner.equals(currentOwner.get()) && current.getAsBoolean();
        imageScope = active;
        lightbox.show(captions, selected - begin, (index, ticket, complete) -> {
            gallery.loaded = null;
            if (!active.getAsBoolean() || !canRead.getAsBoolean()) {
                complete.accept(new SessionImageLightbox.Result(null, SessionImageLightbox.Failure.OFFLINE));
                return;
            }
            worker.execute(() -> {
                if (request != generation || !ticket.getAsBoolean()) return;
                DecodedImage decoded;
                GalleryFile file;
                try {
                    file = reader.read(begin + index);
                    if (request != generation || !ticket.getAsBoolean()) return;
                    decoded = decodeImage(file.picture(), 2200);
                } catch (Exception failure) {
                    main.post(() -> {
                        if (!active.getAsBoolean() || !ticket.getAsBoolean()) return;
                        SessionImageLightbox.Failure reason = !canRead.getAsBoolean()
                                ? SessionImageLightbox.Failure.OFFLINE : "size".equals(failure.getMessage())
                                || failure instanceof NativeCore.RpcException rpc && "resource_exhausted".equals(rpc.code)
                                ? SessionImageLightbox.Failure.TOO_LARGE : SessionImageLightbox.Failure.UNAVAILABLE;
                        complete.accept(new SessionImageLightbox.Result(null, reason));
                    });
                    return;
                }
                main.post(() -> {
                    if (!active.getAsBoolean() || !ticket.getAsBoolean()) {
                        decoded.bitmap().recycle();
                        return;
                    }
                    gallery.loaded = new GalleryImage(index, decoded.picture());
                    complete.accept(new SessionImageLightbox.Result(decoded.bitmap(), null, file.currentProject()));
                });
            });
        }, index -> {
            GalleryImage item = gallery.loaded;
            if (item != null && index == item.index() && active.getAsBoolean()) {
                selectDestination(request, owner, item.picture(), active);
            }
        }, index -> {
            GalleryImage item = gallery.loaded;
            if (item == null || index != item.index() || gallery.sharing || !active.getAsBoolean()) return;
            gallery.sharing = true;
            stageShare(item.picture(), () -> active.getAsBoolean() && gallery.loaded == item,
                    () -> gallery.sharing = false);
        }, () -> {
            gallery.loaded = null;
            if (imageScope == active) imageScope = null;
        });
    }

    void updateImageScope() {
        if (imageScope != null && !imageScope.getAsBoolean()) dismiss();
    }

    private static DecodedImage decodeImage(Picture original, int maxEdge) throws IOException {
        byte[] bytes = original.bytes();
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        String mime = options.outMimeType;
        if (mime == null || !mime.matches("image/(png|jpeg|gif|webp|bmp|avif|heic|heif)")
                || options.outWidth <= 0 || options.outHeight <= 0) throw new IOException("image");
        int edge = Math.max(options.outWidth, options.outHeight);
        if (edge > 16_384 || (long) options.outWidth * options.outHeight > 48_000_000) {
            throw new IOException("size");
        }
        options.inSampleSize = 1;
        while ((edge + options.inSampleSize - 1) / options.inSampleSize > maxEdge) options.inSampleSize *= 2;
        options.inJustDecodeBounds = false;
        Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        if (bitmap == null) throw new IOException("image");
        return new DecodedImage(new Picture(original.name(), mime, bytes), bitmap);
    }

    void open(String owner, String session, String machine, JSONObject attachment) {
        if (closed || pendingExport != null || owner.isEmpty() || !owner.equals(currentOwner.get())
                || session.isEmpty()) return;
        dismiss();
        Ref ref;
        try {
            ref = reference(attachment, t("Attachment", "附件"));
        } catch (IOException invalid) {
            fail(invalid);
            return;
        }
        int request = generation;
        replace(new AlertDialog.Builder(activity).setTitle(ref.name())
                .setMessage(t("Loading attachment…", "正在加载附件…"))
                .setNegativeButton(android.R.string.cancel, null).create());
        worker.execute(() -> {
            if (generation != request) return;
            try {
                JSONObject result = attachments.read(machine, session, ref.hash());
                if (generation != request) return;
                byte[] data = verifiedBytes(ref, result);
                Preview preview = preview(ref, data);
                main.post(() -> {
                    if (active(request, owner)) show(request, owner, ref, data, preview);
                    else if (preview.image() != null) preview.image().recycle();
                });
            } catch (Exception failure) {
                main.post(() -> {
                    if (active(request, owner)) fail(failure);
                });
            }
        });
    }

    void openQueued(JSONObject attachment, BooleanSupplier current, QueuedAttachmentReader reader) {
        String owner = currentOwner.get();
        if (closed || pendingExport != null || owner.isEmpty() || !current.getAsBoolean()) return;
        dismiss();
        queuedPreview = true;
        int request = generation;
        String name = displayName(attachment, t("Attachment", "附件"));
        Ref ref;
        try {
            ref = queuedRef(attachment);
        } catch (IOException invalid) {
            fail(invalid);
            return;
        }
        replace(new AlertDialog.Builder(activity).setTitle(name)
                .setMessage(t("Loading attachment…", "正在加载附件…"))
                .setNegativeButton(android.R.string.cancel, null).create());
        worker.execute(() -> {
            if (request != generation) return;
            try {
                JSONObject result = reader.read();
                if (request != generation) return;
                Preview preview = preview(ref, queuedBytes(ref, result));
                main.post(() -> {
                    if (active(request, owner) && current.getAsBoolean()) {
                        replace(new AlertDialog.Builder(activity).setTitle(name)
                                .setView(ui.scroll(previewView(ui, ref, preview, false)))
                                .setNegativeButton(t("Close", "关闭"), null).create());
                    } else if (preview.image() != null) preview.image().recycle();
                });
            } catch (Exception | LinkageError failure) {
                main.post(() -> {
                    if (active(request, owner) && current.getAsBoolean()) {
                        fail(failure instanceof Exception error ? error : new IOException("unavailable", failure));
                    }
                });
            }
        });
    }

    void openQueuedImages(List<JSONObject> attachments, int selected, BooleanSupplier current, QueuedImageReader reader) {
        String owner = currentOwner.get();
        if (closed || pendingExport != null || owner.isEmpty() || !current.getAsBoolean()
                || selected < 0 || selected >= attachments.size() || attachments.size() > SessionImageLightbox.MAX_IMAGES) return;
        List<Ref> refs = new ArrayList<>();
        List<String> captions = new ArrayList<>();
        try {
            for (JSONObject item : attachments) {
                Ref ref = queuedRef(item);
                refs.add(ref);
                captions.add(ref.name());
            }
        } catch (IOException invalid) {
            return;
        }
        dismiss();
        queuedPreview = true;
        int request = generation;
        BooleanSupplier active = () -> !closed && request == generation && owner.equals(currentOwner.get())
                && current.getAsBoolean();
        lightbox.show(captions, selected, (index, ticket, complete) -> {
            if (!active.getAsBoolean()) {
                complete.accept(new SessionImageLightbox.Result(null, SessionImageLightbox.Failure.UNAVAILABLE));
                return;
            }
            worker.execute(() -> {
                if (request != generation || !ticket.getAsBoolean()) return;
                Bitmap image = null;
                SessionImageLightbox.Failure problem = null;
                try {
                    Ref ref = refs.get(index);
                    byte[] data = queuedBytes(ref, reader.read(index));
                    if (request != generation || !ticket.getAsBoolean()) return;
                    image = boundedImage(new Picture(ref.name(), ref.mime(), data), 2200);
                } catch (Exception | LinkageError failure) {
                    problem = exceedsLimit(failure) ? SessionImageLightbox.Failure.TOO_LARGE
                            : SessionImageLightbox.Failure.UNAVAILABLE;
                }
                SessionImageLightbox.Result result = new SessionImageLightbox.Result(image, problem);
                main.post(() -> {
                    if (active.getAsBoolean() && ticket.getAsBoolean()) complete.accept(result);
                    else if (result.bitmap() != null) result.bitmap().recycle();
                });
            });
        }, null, null, () -> {
            if (request == generation) {
                queuedPreview = false;
                generation++;
            }
        });
    }

    void dismissQueued() {
        if (queuedPreview) dismiss();
    }

    private Ref queuedRef(JSONObject attachment) throws IOException {
        long size = boundedSize(attachment);
        if (size == 0) throw new IOException("invalid length");
        return new Ref("", displayName(attachment, t("Attachment", "附件")), attachment.optString("mimeType"), size);
    }

    private static byte[] queuedBytes(Ref ref, JSONObject result) throws IOException {
        if (result == null || !ref.name().equals(result.opt("name"))
                || !ref.mime().equals(result.opt("mimeType")) || !(result.opt("data") instanceof String)) {
            throw new IOException("attachment changed");
        }
        // The local native reader checks the bytes against the original queued reference's digest.
        return sizedBytes(ref.size(), result);
    }

    void openTool(String owner, String session, String machine, ToolBlob ref) {
        if (closed || pendingExport != null || owner.isEmpty() || !owner.equals(currentOwner.get())
                || machine.isEmpty() || !session.equals(ref.sessionId()) || !ref.valid()) return;
        dismiss();
        int request = generation;
        String title = switch (ref.field()) {
            case INPUT -> t("Full input", "完整输入");
            case OUTPUT -> t("Full output", "完整输出");
            case DIFF -> t("Full diff", "完整差异");
        };
        AlertDialog loading = new AlertDialog.Builder(activity).setTitle(title)
                .setMessage(t("Loading full text…", "正在加载完整文本…"))
                .setNegativeButton(android.R.string.cancel, null).create();
        replace(loading);
        loading.setOnDismissListener(ignored -> {
            if (dialog == loading) {
                dialog = null;
                generation++;
            }
        });
        worker.execute(() -> {
            if (generation != request) return;
            try {
                JSONObject response = download(machine, session, ref.key());
                if (generation != request) return;
                ToolText text = toolText(verifiedToolBytes(ref, response));
                main.post(() -> {
                    if (active(request, owner)) replace(new AlertDialog.Builder(activity)
                            .setTitle(title).setView(toolTextView(ui, text))
                            .setPositiveButton(t("Close", "关闭"), null).create());
                });
            } catch (Exception failure) {
                main.post(() -> {
                    if (!active(request, owner)) return;
                    replace(new AlertDialog.Builder(activity).setTitle(title)
                            .setMessage(t("The full text is unavailable or could not be verified. The preview is still in the conversation.",
                                    "完整文本当前不可用或未通过校验，会话中仍保留预览。"))
                            .setPositiveButton(t("Close", "关闭"), null).create());
                });
            }
        });
    }

    private static JSONObject download(String machine, String session, String key) throws Exception {
        JSONObject body = new JSONObject().put("sessionId", session).put("machineId", machine).put("blobSha256", key);
        byte[] result = NativeCore.unary(DOWNLOAD_BLOB, body.toString().getBytes(StandardCharsets.UTF_8), 30_000);
        if (result.length > MAX_JSON) throw new IOException("size");
        return new JSONObject(new String(result, StandardCharsets.UTF_8));
    }

    private static JSONObject downloadScopedImage(SessionImageThumbnails.Scope scope, String key) throws Exception {
        JSONObject request = new JSONObject().put("sessionId", scope.session()).put("machineId", scope.machine())
                .put("blobSha256", key);
        JSONObject body = new JSONObject().put("ownerId", scope.owner()).put("deviceKeyId", scope.device())
                .put("request", request);
        byte[] result = NativeCore.unary(DOWNLOAD_BLOB + "ImageScoped", body.toString().getBytes(StandardCharsets.UTF_8),
                30_000);
        if (result.length > MAX_JSON) throw new IOException("size");
        return new JSONObject(new String(result, StandardCharsets.UTF_8));
    }

    static LinearLayout toolTextView(HermeshUi ui, ToolText document) {
        LinearLayout body = ui.column();
        ui.pad(body, 20, 10, 20, 12);
        int[] page = {0};
        TextView index = ui.text("", 13, MUTED, true);
        TextView literal = ui.text("", 14, INK, false);
        literal.setTypeface(Typeface.MONOSPACE);
        literal.setTextIsSelectable(true);
        LinearLayout lines = ui.column();
        ui.add(lines, literal, MATCH, WRAP);
        ScrollView scroll = ui.scroll(lines);
        LinearLayout actions = ui.row();
        TextView previous = ui.action(ui.t("Previous page", "上一页"), false, null);
        TextView next = ui.action(ui.t("Next page", "下一页"), false, null);
        ui.flex(actions, previous);
        ui.space(actions, 8);
        ui.flex(actions, next);
        Runnable show = () -> {
            index.setText(ui.t("Page ", "第 ") + (page[0] + 1) + " / " + document.pages()
                    + ui.t("", " 页"));
            literal.setText(document.page(page[0]));
            previous.setEnabled(page[0] > 0);
            next.setEnabled(page[0] + 1 < document.pages());
            scroll.scrollTo(0, 0);
        };
        previous.setOnClickListener(view -> { if (page[0] > 0) { page[0]--; show.run(); } });
        next.setOnClickListener(view -> { if (page[0] + 1 < document.pages()) { page[0]++; show.run(); } });
        if (document.pages() > 1) {
            index.setAccessibilityLiveRegion(TextView.ACCESSIBILITY_LIVE_REGION_POLITE);
            ui.add(body, index, MATCH, WRAP);
            ui.add(body, actions, MATCH, WRAP);
            ui.space(body, 6);
        }
        ui.add(body, scroll, MATCH, WRAP);
        show.run();
        return body;
    }

    private void show(int request, String owner, Ref ref, byte[] data, Preview preview) {
        AlertDialog shown = new AlertDialog.Builder(activity).setTitle(ref.name()).setView(ui.scroll(previewView(ui, ref, preview)))
                .setNegativeButton(t("Close", "关闭"), null)
                .setNeutralButton(t("Share…", "分享…"), null)
                .setPositiveButton(t("Save a copy", "保存副本"),
                        (d, which) -> selectDestination(request, owner, ref, data)).create();
        replace(shown);
        if (shown.isShowing()) {
            Button share = shown.getButton(AlertDialog.BUTTON_NEUTRAL);
            share.setOnClickListener(view -> shareAttachment(request, owner, ref, data, share));
        }
    }

    private void shareAttachment(int request, String owner, Ref ref, byte[] data, Button button) {
        if (!active(request, owner) || !button.isEnabled()) return;
        button.setEnabled(false);
        stageShare(new Picture(ref.name(), ref.mime(), data), () -> active(request, owner),
                () -> button.setEnabled(true));
    }

    private void stageShare(Picture fileData, BooleanSupplier active, Runnable ready) {
        worker.execute(() -> {
            File file = null;
            try {
                file = SessionShare.stage(activity, fileData.name());
                try (var out = new FileOutputStream(file)) {
                    out.write(fileData.bytes());
                }
                File staged = file;
                main.post(() -> {
                    ready.run();
                    if (!active.getAsBoolean()) {
                        staged.delete();
                        return;
                    }
                    try {
                        shareLauncher.accept(SessionShare.chooser(activity, staged, fileData.mime()));
                    } catch (RuntimeException failure) {
                        staged.delete();
                        toast(t("Could not open the share sheet.", "无法打开系统分享面板。"));
                    }
                });
            } catch (IOException failure) {
                if (file != null) file.delete();
                main.post(() -> {
                    ready.run();
                    if (!active.getAsBoolean()) return;
                    toast(t("Could not prepare this attachment.", "无法准备此附件。"));
                });
            }
        });
    }

    static LinearLayout previewView(HermeshUi ui, Ref ref, Preview preview) {
        return previewView(ui, ref, preview, true);
    }

    private static LinearLayout previewView(HermeshUi ui, Ref ref, Preview preview, boolean exportable) {
        LinearLayout body = ui.column();
        ui.pad(body, 20, 10, 20, 12);
        ui.add(body, ui.text(Formatter.formatFileSize(body.getContext(), ref.size()), 13, MUTED, false), MATCH, WRAP);
        ui.space(body, 10);
        if (preview.image() != null) {
            ImageView image = new ImageView(body.getContext());
            image.setAdjustViewBounds(true);
            image.setImageBitmap(preview.image());
            image.setContentDescription(ref.name());
            ui.add(body, image, MATCH, WRAP);
        } else if (preview.text() != null) {
            if (preview.shortened()) {
                String label = exportable ? ui.t("Preview shortened. Save a copy for the full file.",
                        "预览已截短。保存副本可查看完整文件。") : ui.t("Preview shortened.", "预览已截短。");
                ui.add(body, ui.text(label, 13, MUTED, false), MATCH, WRAP);
                ui.space(body, 8);
            }
            String name = ref.name().toLowerCase(Locale.ROOT);
            if ("text/markdown".equals(ref.mime()) || name.endsWith(".md") || name.endsWith(".mdx")) {
                new MarkdownMessage(ui).render(body, preview.text());
            } else {
                TextView text = ui.text(preview.text(), 14, INK, false);
                text.setTypeface(Typeface.MONOSPACE);
                text.setTextIsSelectable(true);
                ui.add(body, text, MATCH, WRAP);
            }
        } else {
            ui.add(body, ui.text(ui.t("Preview unavailable for this file.", "此文件无法预览。"),
                    14, MUTED, false), MATCH, WRAP);
        }
        return body;
    }

    private void selectDestination(int request, String owner, Ref ref, byte[] bytes) {
        selectDestination(request, owner, new Picture(ref.name(), ref.mime(), bytes),
                () -> !closed && request == generation && owner.equals(currentOwner.get()));
    }

    private void selectDestination(int request, String owner, Picture picture, BooleanSupplier current) {
        if (pendingExport != null || !current.getAsBoolean()) return;
        pendingExport = new Export(request, owner, picture.bytes(), current);
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(picture.mime()).putExtra(Intent.EXTRA_TITLE, picture.name());
        try {
            activity.startActivityForResult(intent, EXPORT_REQUEST);
        } catch (RuntimeException unavailable) {
            pendingExport = null;
            toast(t("No file picker is available.", "系统文件选择器不可用。"));
        }
    }

    void destination(Uri uri) {
        Export export = pendingExport;
        pendingExport = null;
        if (closed || export == null || export.generation() != generation || !export.owner().equals(currentOwner.get())
                || !export.current().getAsBoolean() || uri == null || !"content".equals(uri.getScheme())) return;
        worker.execute(() -> {
            if (export.generation() != generation) return;
            try (var destination = activity.getContentResolver().openOutputStream(uri, "wt")) {
                if (destination == null) throw new IOException();
                destination.write(export.bytes());
                main.post(() -> toast(t("File saved", "文件已保存")));
            } catch (IOException | SecurityException failure) {
                main.post(() -> toast(t("Could not save the file.", "无法保存文件。")));
            }
        });
    }

    void dismiss() {
        generation++;
        queuedPreview = false;
        pendingExport = null;
        lightbox.dismiss();
        if (dialog != null) dialog.dismiss();
        dialog = null;
    }

    @Override public void close() {
        closed = true;
        dismiss();
        worker.shutdownNow();
    }

    private void replace(AlertDialog next) {
        if (dialog != null) dialog.dismiss();
        dialog = next;
        next.setOnDismissListener(ignored -> {
            if (dialog != next) return;
            dialog = null;
            if (queuedPreview) {
                queuedPreview = false;
                generation++;
            }
        });
        if (!closed && !activity.isFinishing()) next.show();
    }

    private boolean active(int request, String owner) {
        return !closed && !activity.isFinishing() && generation == request && owner.equals(currentOwner.get())
                && dialog != null && dialog.isShowing();
    }

    private void fail(Exception error) {
        replace(new AlertDialog.Builder(activity)
                .setTitle(t("Could not open attachment", "无法打开附件"))
                .setMessage(exceedsLimit(error) ? t("The download limit is 8 MiB per attachment.", "每个附件最多可下载 8 MiB。")
                        : t("The file is unavailable or could not be verified.", "文件当前不可用，或未通过完整性校验。"))
                .setPositiveButton(android.R.string.ok, null).create());
    }

    private static boolean exceedsLimit(Throwable failure) {
        return "size".equals(failure.getMessage()) || failure instanceof NativeCore.RpcException rpc
                && "resource_exhausted".equals(rpc.code);
    }

    private void toast(String message) {
        if (!closed && !activity.isFinishing()) Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
    }

    private String t(String en, String zh) { return ui.t(en, zh); }

    static String displayName(JSONObject attachment, String fallback) {
        String name = attachment.optString("name").replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).replaceAll("[\\p{Cc}\\p{Cf}]", "").trim();
        if (name.isEmpty() || name.equals(".") || name.equals("..")) return fallback;
        int length = name.codePointCount(0, name.length());
        if (length <= 180) return name;
        return name.substring(0, name.offsetByCodePoints(0, 180));
    }

    static Ref reference(JSONObject attachment, String fallback) throws IOException {
        String sha = attachment.optString("blobSha256").toLowerCase(Locale.ROOT);
        if (!sha.matches("[0-9a-f]{64}")) throw new IOException("hash");
        String name = displayName(attachment, fallback);
        String mime = attachment.optString("mimeType").toLowerCase(Locale.ROOT);
        if (!mime.matches("[a-z0-9!#$&^_.+-]{1,63}/[a-z0-9!#$&^_.+-]{1,63}")) mime = "application/octet-stream";
        return new Ref(sha, name, mime, boundedSize(attachment));
    }

    static byte[] verifiedBytes(Ref ref, JSONObject response) throws Exception {
        byte[] decoded = sizedBytes(ref.size(), response);
        checkHash(ref.hash(), decoded);
        return decoded;
    }

    static byte[] verifiedToolBytes(ToolBlob ref, JSONObject response) throws Exception {
        if (!ref.valid()) throw new IOException("reference");
        byte[] decoded = sizedBytes(ref.size(), response);
        // Compacted rows can carry a session-scoped lookup key instead of a content hash.
        if (ref.isDigest()) checkHash(ref.key(), decoded);
        return decoded;
    }

    private static byte[] sizedBytes(long expected, JSONObject response) throws IOException {
        long size = boundedSize(response);
        if (size != expected) throw new IOException("invalid length");
        String encoded = response.optString("data");
        if (encoded.length() > (size + 2) / 3 * 4) throw new IOException("invalid encoding");
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("invalid encoding", invalid);
        }
        if (decoded.length != size) throw new IOException("invalid length");
        return decoded;
    }

    private static void checkHash(String hash, byte[] decoded) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(decoded);
        byte[] expected = new byte[digest.length];
        for (int i = 0; i < expected.length; i++) {
            int high = Character.digit(hash.charAt(i * 2), 16);
            int low = Character.digit(hash.charAt(i * 2 + 1), 16);
            expected[i] = (byte) ((high << 4) | low);
        }
        if (!MessageDigest.isEqual(expected, digest)) throw new IOException("hash");
    }

    static ToolBlob toolReference(JSONObject item, ToolField field, String preview) {
        long size;
        try {
            size = Long.parseLong(item.optString(field.prefix + "Size"));
        } catch (NumberFormatException invalid) {
            return null;
        }
        ToolBlob ref = new ToolBlob(item.optString("sessionId"), item.optString("itemId"),
                item.optString(field.prefix + "BlobSha256"), size, field);
        return ref.valid() && (item.optBoolean(field.prefix + "Truncated")
                || size > preview.getBytes(StandardCharsets.UTF_8).length) ? ref : null;
    }

    static ToolText toolText(byte[] data) {
        String text = new String(data, StandardCharsets.UTF_8);
        List<Integer> offsets = new ArrayList<>();
        int start = 0;
        offsets.add(start);
        while (start < text.length()) {
            int end = Math.min(text.length(), start + TOOL_PAGE_CHARS);
            if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) end--;
            offsets.add(end);
            start = end;
        }
        if (offsets.size() == 1) offsets.add(0);
        return new ToolText(text, List.copyOf(offsets));
    }

    private static long boundedSize(JSONObject fields) throws IOException {
        try {
            long size = Long.parseLong(fields.optString("sizeBytes", "0"));
            if (size >= 0 && size <= MAX_BYTES) return size;
        } catch (NumberFormatException ignored) {
            // Protobuf uint64 is a string; very large values should also fail closed.
        }
        throw new IOException("size");
    }

    static Preview preview(Ref ref, byte[] data) {
        String name = ref.name().toLowerCase(Locale.ROOT);
        if (ref.mime().startsWith("image/") || name.matches(".+\\.(png|jpe?g|webp|gif|bmp|avif|heic|heif)")) {
            try {
                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(data, 0, data.length, options);
                int width = options.outWidth, height = options.outHeight;
                if (width > 0 && height > 0 && width <= 16_384 && height <= 16_384 && (long) width * height <= 48_000_000) {
                    options.inSampleSize = 1;
                    while (Math.max(width, height) / options.inSampleSize > 1600) options.inSampleSize *= 2;
                    options.inJustDecodeBounds = false;
                    Bitmap image = BitmapFactory.decodeByteArray(data, 0, data.length, options);
                    if (image != null) return new Preview(image, null, false);
                }
            } catch (IllegalArgumentException unsupported) {
                // The original bytes remain available for export.
            }
        }
        if (ref.mime().startsWith("text/") || ref.mime().matches("application/(json|xml|javascript|yaml|toml)")
                || name.matches(".+\\.(txt|md|mdx|csv|log|diff|patch|json|xml|ya?ml|toml|html?|java|kt|go|rs|c|cpp|h|css|js|ts|py|sh)")) {
            int end = Math.min(data.length, MAX_TEXT_BYTES);
            while (end < data.length && (data[end] & 0xc0) == 0x80) end--;
            try {
                String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data, 0, end)).toString();
                if (!text.codePoints().anyMatch(ch -> ch < 32 && ch != '\n' && ch != '\r' && ch != '\t')) {
                    return new Preview(null, text, end < data.length);
                }
            } catch (CharacterCodingException unsupported) {
                // Not UTF-8 text.
            }
        }
        return new Preview(null, null, false);
    }

    record Ref(String hash, String name, String mime, long size) { }
    record Picture(String name, String mime, byte[] bytes) { }
    private record DecodedImage(Picture picture, Bitmap bitmap) { }
    private record GalleryFile(Picture picture, boolean currentProject) { }
    private record GalleryImage(int index, Picture picture) { }
    private static final class Gallery {
        GalleryImage loaded;
        boolean sharing;
    }
    enum ToolField {
        INPUT("input", "in"), OUTPUT("output", "out"), DIFF("output", "diff");
        final String prefix, suffix;
        ToolField(String prefix, String suffix) { this.prefix = prefix; this.suffix = suffix; }
    }
    record ToolBlob(String sessionId, String itemId, String key, long size, ToolField field) {
        boolean isDigest() { return key.matches("[0-9a-f]{64}"); }
        boolean valid() {
            return size > 0 && size <= MAX_BYTES && field != null && !sessionId.isBlank() && sessionId.length() <= 128
                    && sessionId.indexOf(':') < 0 && !itemId.isBlank() && itemId.length() <= 512
                    && sessionId.codePoints().noneMatch(Character::isISOControl)
                    && itemId.codePoints().noneMatch(Character::isISOControl)
                    && (isDigest() || key.equals("turnitem:" + sessionId + ":" + itemId + ":" + field.suffix));
        }
    }
    record ToolText(String text, List<Integer> offsets) {
        int pages() { return offsets.size() - 1; }
        String page(int index) { return text.substring(offsets.get(index), offsets.get(index + 1)); }
    }
    record Preview(Bitmap image, String text, boolean shortened) { }
    private record Export(int generation, String owner, byte[] bytes, BooleanSupplier current) { }
}
