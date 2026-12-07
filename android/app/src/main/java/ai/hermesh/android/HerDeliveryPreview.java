package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.text.format.Formatter;
import android.webkit.MimeTypeMap;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.BooleanSupplier;

/** Opens, saves and shares immutable versions from the selected assistant's sent-file history. */
final class HerDeliveryPreview implements AutoCloseable {
    static final int EXPORT_REQUEST = 17;
    static final long MAX_SENT_BYTES = 100L * 1024 * 1024;
    private static final long SHARE_EXPIRY = 30 * 60_000L;

    interface DeliveryRpc {
        JSONObject call(String method, JSONObject request, int timeout) throws Exception;
    }

    record Ref(String bot, String session, String call, String snapshot, ConversationMedia.Ref file) {
        boolean large() { return file.size() > ConversationMedia.MAX_BYTES; }
    }
    record Content(byte[] bytes, ConversationMedia.Preview preview) { }
    private record Scope(String owner, HerService.DeliveryScope service) { }
    private record Stage(String id, Path path) { }
    private record Export(Scope scope, Ref ref, byte[] bytes, Stage stage) { }

    private final Activity activity;
    private final HermeshUi ui;
    private final HerService service;
    private final Supplier<String> owner;
    private final DeliveryRpc deliveryCalls;
    private final Consumer<Intent> shareLauncher;
    private final BiFunction<String, String, HerService.DeliveryScope> shareScope;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService writer = Executors.newFixedThreadPool(2);
    // One staged picture at a time; rapid paging replaces the pending, already stale request.
    private final ExecutorService galleryReader = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(1), new ThreadPoolExecutor.DiscardOldestPolicy());
    private final Map<File, Runnable> sharedCopies = new HashMap<>();
    private AlertDialog dialog, sharing;
    private Export pending;
    private volatile String preparing;
    private Scope writing;
    private volatile int exportGeneration;

    HerDeliveryPreview(Activity activity, HermeshUi ui, HerService service, Supplier<String> owner) {
        this(activity, ui, service, owner, HerDeliveryPreview::deliveryRpc, activity::startActivity);
    }

    HerDeliveryPreview(Activity activity, HermeshUi ui, HerService service, Supplier<String> owner,
                       DeliveryRpc deliveryCalls, Consumer<Intent> shareLauncher) {
        this(activity, ui, service, owner, deliveryCalls, shareLauncher, service::deliveryScope);
    }

    HerDeliveryPreview(Activity activity, HermeshUi ui, HerService service, Supplier<String> owner,
                       DeliveryRpc deliveryCalls, Consumer<Intent> shareLauncher,
                       BiFunction<String, String, HerService.DeliveryScope> shareScope) {
        this.activity = activity;
        this.ui = ui;
        this.service = service;
        this.owner = owner;
        this.deliveryCalls = deliveryCalls;
        this.shareLauncher = shareLauncher;
        this.shareScope = shareScope;
    }

    void open(String machine, String bot, Ref ref, boolean fromMessage) {
        HerService.DeliveryScope context = service.deliveryScope(machine, bot);
        String currentOwner = owner.get();
        if (currentOwner.isEmpty() || !bot.equals(ref.bot()) || pending != null || writing != null
                || activity.isFinishing() || activity.isDestroyed()) return;
        if (context == null || (fromMessage && !ref.session().equals(context.session()))) {
            toast(t("Connect to Her to open this sent version.", "连接 Her 后可打开已发送版本。"));
            return;
        }
        Scope scope = new Scope(currentOwner, context);
        Consumer<DialogInterface> share = canShare(ref) ? shown -> {
            if (dialog == shown && dialog.isShowing()) share(machine, bot, ref,
                    () -> scope.owner().equals(owner.get()) && context.equals(shareScope.apply(machine, bot)));
        } : null;
        dismiss();
        if (ref.large()) {
            show(largeDialog(activity, ui, ref, () -> prepare(scope, ref), share));
            return;
        }
        AlertDialog loading = new AlertDialog.Builder(activity).setTitle(ref.file().name())
                .setMessage(t("Opening sent version…", "正在打开已发送版本…"))
                .setNegativeButton(android.R.string.cancel, null).create();
        show(loading);
        service.readDelivery(context, ref, activity.getCacheDir(), content -> {
            if (dialog != loading || !current(scope)) return;
            dismiss();
            if (content == null) {
                show(new AlertDialog.Builder(activity).setTitle(ref.file().name())
                        .setMessage(t("Could not open the verified sent version. Check that Her is online.",
                                "无法打开已验证的发送版本。请检查 Her 是否在线。"))
                        .setPositiveButton(t("Close", "关闭"), null).create());
                return;
            }
            AlertDialog.Builder preview = new AlertDialog.Builder(activity).setTitle(ref.file().name())
                    .setView(ui.scroll(ConversationMedia.previewView(ui, ref.file(), content.preview())))
                    .setNegativeButton(t("Close", "关闭"), null)
                    .setPositiveButton(t("Save a copy", "保存副本"),
                            (d, which) -> selectDestination(new Export(scope, ref, content.bytes(), null)));
            if (share != null) preview.setNeutralButton(t("Share", "分享"), (d, which) -> share.accept(d));
            show(preview.create());
        });
    }

    static AlertDialog largeDialog(Activity activity, HermeshUi ui, Ref ref, Runnable save) {
        return largeDialog(activity, ui, ref, save, null);
    }

    private static AlertDialog largeDialog(Activity activity, HermeshUi ui, Ref ref, Runnable save,
                                           Consumer<DialogInterface> share) {
        AlertDialog.Builder dialog = new AlertDialog.Builder(activity).setTitle(ref.file().name())
                .setMessage(Formatter.formatShortFileSize(activity, ref.file().size()) + "\n\n"
                        + (share == null ? ui.t("Save this verified sent version without opening a preview.",
                                            "可以保存此已验证的发送版本，无需预览。")
                                         : ui.t("Save or share this verified sent version without opening a preview.",
                                                 "可以保存或分享此已验证的发送版本，无需预览。")))
                .setNegativeButton(ui.t("Close", "关闭"), null)
                .setPositiveButton(ui.t("Save a copy", "保存副本"), (d, which) -> save.run());
        if (share != null) dialog.setNeutralButton(ui.t("Share", "分享"), (d, which) -> share.accept(d));
        return dialog.create();
    }

    static boolean canShare(Ref ref) {
        return ref != null && !ref.call().isBlank() && ref.call().getBytes(StandardCharsets.UTF_8).length <= 256
                && !ref.session().isBlank() && ref.session().getBytes(StandardCharsets.UTF_8).length <= 128;
    }

    boolean galleryAvailable() {
        return !owner.get().isEmpty() && pending == null && writing == null && preparing == null
                && !galleryReader.isShutdown() && !activity.isFinishing() && !activity.isDestroyed();
    }

    void loadGallery(HerService.DeliveryScope selection, Ref ref, BooleanSupplier reading,
                     Consumer<Content> complete) {
        if (!galleryAvailable() || !galleryRef(selection, ref)) {
            complete.accept(null);
            return;
        }
        Scope scope = new Scope(owner.get(), selection);
        galleryReader.execute(() -> {
            if (!reading.getAsBoolean()) return;
            String id = UUID.randomUUID().toString();
            Content content = null;
            try {
                Stage exact = stage(scope, ref, id, reading);
                if (!reading.getAsBoolean()) return;
                try (InputStream source = Files.newInputStream(exact.path(), LinkOption.NOFOLLOW_LINKS)) {
                    byte[] data = verifiedContent(ref.file(), source);
                    if (!reading.getAsBoolean()) return;
                    // The receipt marked this as a picture by its bytes, even without a filename suffix.
                    ConversationMedia.Ref file = ref.file();
                    ConversationMedia.Ref raster = new ConversationMedia.Ref(file.hash(), file.name(), "image/unknown", file.size());
                    content = new Content(data, ConversationMedia.preview(raster, data));
                }
            } catch (Exception ignored) {
                // Never show an unverified version or a host error containing a path.
            } finally {
                releaseNow(id);
            }
            Content verified = content;
            main.post(() -> {
                if (reading.getAsBoolean() && scope.owner().equals(owner.get())) complete.accept(verified);
                else if (verified != null && verified.preview().image() != null) verified.preview().image().recycle();
            });
        });
    }

    void saveGallery(HerService.DeliveryScope selection, Ref ref, byte[] verified) {
        if (galleryAvailable() && galleryRef(selection, ref) && verified != null
                && verified.length == ref.file().size()) {
            selectDestination(new Export(new Scope(owner.get(), selection), ref, verified, null));
        }
    }

    private static boolean galleryRef(HerService.DeliveryScope selection, Ref ref) {
        return selection != null && canShare(ref) && !ref.large() && ref.file().size() > 0
                && selection.bot().equals(ref.bot()) && selection.session().equals(ref.session());
    }

    void share(String machine, String bot, Ref ref, BooleanSupplier selected) {
        HerService.DeliveryScope exact = shareScope.apply(machine, bot);
        if (exact == null) {
            toast(t("Connect to Her to share this sent version.", "连接 Her 后可分享此发送版本。"));
            return;
        }
        if (!machine.equals(exact.machine()) || !bot.equals(exact.bot())) return;
        shareSelected(exact, ref, () -> selected.getAsBoolean() && exact.equals(shareScope.apply(machine, bot)));
    }

    void shareSelected(HerService.DeliveryScope selection, Ref ref, BooleanSupplier selected) {
        if (!canShare(ref) || !selection.bot().equals(ref.bot()) || preparing != null || pending != null || writing != null
                || activity.isFinishing() || activity.isDestroyed() || writer.isShutdown()) return;
        Scope scope = new Scope(owner.get(), selection);
        if (scope.owner().isEmpty() || !selected.getAsBoolean()) return;
        String id = UUID.randomUUID().toString();
        preparing = id;
        AlertDialog loading = new AlertDialog.Builder(activity).setTitle(ref.file().name())
                .setMessage(t("Checking this sent version before sharing…", "正在验证要分享的发送版本…"))
                .setNegativeButton(android.R.string.cancel, null).create();
        sharing = loading;
        show(loading);
        loading.setOnDismissListener(d -> {
            if (dialog == loading) dialog = null;
            if (sharing == loading) sharing = null;
            if (id.equals(preparing)) {
                preparing = null;
                release(id);
            }
        });
        writer.execute(() -> {
            if (!id.equals(preparing)) return;
            File copy = null;
            boolean ready = false;
            try {
                Stage verified = stage(scope, ref, id);
                if (!id.equals(preparing)) throw new IOException("cancelled");
                copy = SessionShare.stage(activity, ref.file().name());
                try (InputStream source = Files.newInputStream(verified.path(), LinkOption.NOFOLLOW_LINKS);
                     OutputStream target = Files.newOutputStream(copy.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    verifiedCopy(ref.file(), source, target, () -> id.equals(preparing));
                }
                ready = id.equals(preparing);
            } catch (Exception ignored) {
                // A failed or cancelled check never creates a readable share URI.
            } finally {
                releaseNow(id);
                if (!ready) deleteShare(copy);
            }
            File verified = ready ? copy : null;
            main.post(() -> {
                if (!id.equals(preparing) || dialog != loading || !loading.isShowing()) {
                    deleteShare(verified);
                    return;
                }
                preparing = null;
                dismiss();
                if (!scope.owner().equals(owner.get()) || !selected.getAsBoolean()
                        || activity.isFinishing() || activity.isDestroyed()) {
                    deleteShare(verified);
                    return;
                }
                if (verified == null) {
                    toast(t("Could not verify the complete sent version.", "无法验证完整的发送版本。"));
                    return;
                }
                Runnable expire = () -> {
                    if (sharedCopies.remove(verified) != null) deleteShare(verified);
                };
                try {
                    sharedCopies.put(verified, expire);
                    main.postDelayed(expire, SHARE_EXPIRY);
                    shareLauncher.accept(SessionShare.chooser(activity, verified, ref.file().mime()));
                } catch (RuntimeException unavailable) {
                    main.removeCallbacks(expire);
                    expire.run();
                    toast(t("No share sheet is available.", "系统分享面板不可用。"));
                }
            });
        });
    }

    void cancelShare() {
        if (sharing != null && dialog == sharing) dismiss();
    }

    private static void deleteShare(File copy) {
        if (copy == null) return;
        copy.delete();
        copy.getParentFile().delete();
    }

    private void prepare(Scope scope, Ref ref) {
        if (!current(scope) || preparing != null || pending != null || writing != null) return;
        String id = UUID.randomUUID().toString();
        preparing = id;
        AlertDialog loading = new AlertDialog.Builder(activity).setTitle(ref.file().name())
                .setMessage(t("Downloading and checking this sent version…", "正在下载并验证此发送版本…"))
                .setNegativeButton(android.R.string.cancel, null).create();
        show(loading);
        loading.setOnDismissListener(d -> {
            if (dialog == loading) dialog = null;
            if (id.equals(preparing)) {
                preparing = null;
                release(id);
            }
        });
        writer.execute(() -> {
            if (!id.equals(preparing)) return;
            Stage stage = null;
            try {
                stage = stage(scope, ref, id);
            } catch (Exception ignored) { }
            Stage verified = stage;
            main.post(() -> {
                if (!id.equals(preparing) || dialog != loading) {
                    release(id);
                    return;
                }
                preparing = null;
                dismiss();
                if (!current(scope) || verified == null) {
                    release(id);
                    toast(t("Could not verify the complete sent version.", "无法验证完整的发送版本。"));
                    return;
                }
                selectDestination(new Export(scope, ref, null, verified));
            });
        });
    }

    private Stage stage(Scope scope, Ref ref, String id) throws Exception {
        return stage(scope, ref, id, () -> true);
    }

    private synchronized Stage stage(Scope scope, Ref ref, String id, BooleanSupplier active) throws Exception {
        if (!active.getAsBoolean()) throw new IOException("cancelled");
        JSONObject request = new JSONObject().put("id", id).put("owner", scope.owner())
                .put("machine", scope.service().machine()).put("bot", ref.bot()).put("session", ref.session())
                .put("call", ref.call()).put("snapshot", ref.snapshot()).put("name", ref.file().name())
                .put("sha256", ref.file().hash()).put("size", ref.file().size());
        JSONObject result = deliveryCalls.call("AndroidHerDeliveryStage", request, 120_000);
        Path path = Paths.get(result.getString("path"));
        if (!path.isAbsolute() || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                || Files.size(path) != ref.file().size()) throw new IOException("stage");
        return new Stage(id, path);
    }

    private void show(AlertDialog next) {
        dialog = next;
        next.setOnDismissListener(d -> { if (dialog == next) dialog = null; });
        next.show();
    }

    private boolean current(Scope scope) {
        return scope.owner().equals(owner.get()) && service.sameDeliveryScope(scope.service());
    }

    private void selectDestination(Export export) {
        if (!current(export.scope())) {
            release(export);
            return;
        }
        pending = export;
        ConversationMedia.Ref file = export.ref().file();
        Intent picker = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(file.mime()).putExtra(Intent.EXTRA_TITLE, file.name());
        try {
            activity.startActivityForResult(picker, EXPORT_REQUEST);
        } catch (RuntimeException unavailable) {
            pending = null;
            release(export);
            toast(t("No file picker is available.", "系统文件选择器不可用。"));
        }
    }

    void destination(Uri destination) {
        Export export = pending;
        pending = null;
        if (export == null) return;
        if (!current(export.scope()) || destination == null || !"content".equals(destination.getScheme())
                || !DocumentsContract.isDocumentUri(activity, destination)) {
            release(export);
            return;
        }
        int generation = exportGeneration;
        writing = export.scope();
        writer.execute(() -> {
            boolean opened = false;
            boolean saved = false;
            try {
                if (generation != exportGeneration) throw new IOException("cancelled");
                try (OutputStream target = activity.getContentResolver().openOutputStream(destination, "wt")) {
                    if (target == null) throw new IOException("destination");
                    opened = true;
                    if (export.stage() == null) {
                        target.write(export.bytes());
                    } else {
                        try (InputStream source = Files.newInputStream(export.stage().path(), LinkOption.NOFOLLOW_LINKS)) {
                            verifiedCopy(export.ref().file(), source, target, () -> generation == exportGeneration);
                        }
                    }
                }
                saved = generation == exportGeneration;
            } catch (Exception ignored) { }
            boolean removed = false;
            if (!saved && opened) {
                // This URI came from ACTION_CREATE_DOCUMENT for this export only.
                try { removed = DocumentsContract.deleteDocument(activity.getContentResolver(), destination); }
                catch (Exception ignored) { }
            }
            releaseNow(export.stage() == null ? null : export.stage().id());
            boolean success = saved;
            boolean partial = opened && !removed && !success;
            main.post(() -> {
                writing = null;
                if (generation == exportGeneration && current(export.scope())) {
                    toast(success ? t("File saved", "文件已保存")
                            : partial ? t("Could not save the file. An incomplete copy may remain.",
                                          "无法保存文件，目标位置可能留有不完整的副本。")
                            : t("Could not save the file.", "无法保存文件。"));
                }
            });
        });
    }

    private void release(Export export) {
        if (export != null && export.stage() != null) release(export.stage().id());
    }

    private void release(String id) {
        if (!writer.isShutdown()) writer.execute(() -> releaseNow(id));
    }

    private void releaseNow(String id) {
        if (id == null) return;
        try { deliveryCalls.call("AndroidHerDeliveryRelease", new JSONObject().put("id", id), 2_000); }
        catch (Exception ignored) { }
    }

    private static JSONObject deliveryRpc(String method, JSONObject request, int timeout) throws Exception {
        return new JSONObject(new String(NativeCore.unary(method, request.toString().getBytes(StandardCharsets.UTF_8),
                timeout), StandardCharsets.UTF_8));
    }

    void dismiss() {
        AlertDialog previous = dialog;
        dialog = null;
        if (previous == null) return;
        if (previous == sharing) {
            sharing = null;
            String id = preparing;
            preparing = null;
            if (id != null) release(id);
        }
        previous.dismiss();
    }

    void selectionChanged(String machine, String task) {
        if (pending != null && differentSelection(pending.scope(), machine, task)
                || writing != null && differentSelection(writing, machine, task)) reset();
        else dismiss();
    }

    private static boolean differentSelection(Scope scope, String machine, String task) {
        return !scope.service().machine().equals(machine) || !scope.service().task().equals(task);
    }

    void reset() {
        release(pending);
        pending = null;
        exportGeneration++;
        dismiss();
        sharedCopies.forEach((copy, expiry) -> {
            main.removeCallbacks(expiry);
            deleteShare(copy);
        });
        sharedCopies.clear();
    }

    @Override public void close() {
        reset();
        galleryReader.shutdownNow();
        writer.shutdown();
    }

    private void toast(String message) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
    }

    private String t(String en, String zh) { return ui.t(en, zh); }

    static Ref fromVersion(String bot, JSONObject row, JSONObject version) {
        return reference(bot, version.optString("session_id"), version.optString("call_id"), row.optString("name"), version);
    }

    static Ref fromMessage(String bot, String session, String call, JSONObject delivered) {
        String path = delivered.optString("path").replace('\\', '/');
        return reference(bot, session, call, path.substring(path.lastIndexOf('/') + 1), delivered);
    }

    private static Ref reference(String bot, String session, String call, String name, JSONObject metadata) {
        String hash = metadata.optString("sha256");
        String snapshot = metadata.optString("snapshot");
        String size = metadata.optString("size");
        if (session.isBlank() || !bot.matches("[A-Za-z0-9_-]{1,64}") || !hash.matches("[0-9a-f]{64}")
                || !size.matches("[0-9]{1,9}") || !sentPath(snapshot, bot, hash, name)) return null;
        long bytes = Long.parseLong(size);
        if (bytes > MAX_SENT_BYTES || bytes > ConversationMedia.MAX_BYTES
                && (call.isBlank() || call.length() > 256 || session.length() > 128)) return null;
        String mime = metadata.optString("mime_type").toLowerCase(Locale.ROOT);
        if (!mime.matches("[a-z0-9!#$&^_.+-]{1,63}/[a-z0-9!#$&^_.+-]{1,63}")) {
            int dot = name.lastIndexOf('.');
            mime = dot < 0 ? null : MimeTypeMap.getSingleton()
                    .getMimeTypeFromExtension(name.substring(dot + 1).toLowerCase(Locale.ROOT));
        }
        return new Ref(bot, session, call, snapshot, new ConversationMedia.Ref(hash, name,
                mime == null ? "application/octet-stream" : mime, bytes));
    }

    private static boolean sentPath(String path, String bot, String hash, String name) {
        if (path.isEmpty() || path.length() > 4096 || !path.equals(path.trim())
                || path.matches("(?s).*[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}].*")
                || name.isBlank() || name.length() > 180 || !name.equals(name.trim())
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0
                || name.equals(".") || name.equals("..")) return false;
        String absolute;
        if (path.startsWith("/") && path.indexOf('\\') < 0) absolute = path.substring(1);
        else if (path.matches("^[A-Za-z]:[/\\\\].+")) absolute = path.substring(3).replace('\\', '/');
        else return false;
        if (absolute.indexOf(':') >= 0) return false;
        String[] parts = absolute.split("/", -1);
        for (String part : parts) if (part.isEmpty() || part.equals(".") || part.equals("..")) return false;
        return ("/" + absolute).endsWith("/bots/" + bot + "/sent/" + hash + "/" + name);
    }

    static byte[] verifiedContent(ConversationMedia.Ref ref, InputStream source) throws Exception {
        int size = Math.toIntExact(ref.size());
        if (size < 0 || size > ConversationMedia.MAX_BYTES) throw new IOException("length");
        byte[] bytes = new byte[size];
        for (int offset = 0; offset < size; ) {
            int count = source.read(bytes, offset, size - offset);
            if (count <= 0) throw new IOException("length");
            offset += count;
        }
        if (source.read() != -1) throw new IOException("length");
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
        if (!MessageDigest.isEqual(expectedDigest(ref.hash()), digest)) throw new IOException("hash");
        return bytes;
    }

    static void verifiedCopy(ConversationMedia.Ref ref, InputStream source, OutputStream destination,
                             BooleanSupplier active) throws Exception {
        long remaining = ref.size();
        if (remaining < 0 || remaining > MAX_SENT_BYTES) throw new IOException("length");
        byte[] buffer = new byte[64 * 1024];
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        while (remaining > 0) {
            if (!active.getAsBoolean()) throw new IOException("cancelled");
            int n = source.read(buffer, 0, (int) Math.min(remaining, buffer.length));
            if (n <= 0) throw new IOException("length");
            destination.write(buffer, 0, n);
            digest.update(buffer, 0, n);
            remaining -= n;
        }
        if (!active.getAsBoolean() || source.read() != -1
                || !MessageDigest.isEqual(expectedDigest(ref.hash()), digest.digest())) throw new IOException("integrity");
    }

    private static byte[] expectedDigest(String hash) {
        byte[] expected = new byte[32];
        for (int i = 0; i < expected.length; i++) {
            expected[i] = (byte) Integer.parseInt(hash.substring(i * 2, i * 2 + 2), 16);
        }
        return expected;
    }
}
