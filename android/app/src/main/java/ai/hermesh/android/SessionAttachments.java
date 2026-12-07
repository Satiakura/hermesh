package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.format.Formatter;
import android.util.Base64;
import android.view.View;
import android.webkit.MimeTypeMap;
import android.view.inputmethod.InputMethodManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static ai.hermesh.android.HermeshUi.*;

/** Keeps only owner-selected document copies in a private draft; no RPC until Send or Start. */
final class SessionAttachments implements AutoCloseable {
    static final int COMPOSER_REQUEST = 14;
    static final int START_REQUEST = 16;
    static final int MAX_FILE = 8 * 1024 * 1024;
    static final int MAX_TOTAL = 32 * 1024 * 1024;
    static final int MAX_COUNT = 10;
    private static final String CACHE_PREFIX = "pending-";
    private static boolean swept;

    interface Uploader {
        JSONObject upload(JSONObject request) throws Exception;
    }
    interface PreviewReader {
        ConversationMedia.Preview read(CodingDrafts.AttachmentDraft draft, Entry entry) throws IOException;
    }

    private final Activity activity;
    private final HermeshUi ui;
    private final Runnable changed;
    private final Consumer<String> error;
    private final SessionImageLightbox gallery;
    private final PreviewReader previewReader;
    private final List<Entry> entries = new ArrayList<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService copyWorker = Executors.newSingleThreadExecutor(task -> {
        Thread worker = new Thread(task, "hermesh-stage-attachments");
        worker.setDaemon(true);
        return worker;
    });
    private CodingDrafts.AttachmentDraft draft;
    private PreviewOffer preview;
    private AlertDialog filePreview;
    private Future<?> previewJob;
    private boolean supportsFiles, supportsImages, picking, reading, closed;
    private int generation;

    SessionAttachments(Activity activity, Runnable changed, Consumer<String> error) {
        this(activity, changed, error, SessionAttachments::readPreview);
    }

    SessionAttachments(Activity activity, Runnable changed, Consumer<String> error, PreviewReader previewReader) {
        this.activity = activity;
        this.ui = new HermeshUi(activity);
        this.changed = changed;
        this.error = error;
        this.previewReader = previewReader;
        gallery = new SessionImageLightbox(activity, ui);
    }

    void configure(JSONObject capabilities) {
        supportsFiles = capabilities != null && capabilities.optBoolean("supportsFiles");
        supportsImages = capabilities != null && capabilities.optBoolean("supportsImages");
    }

    void bindDraft(String owner, String session) {
        bindDraft(CodingDrafts.AttachmentDraft.open(activity.getNoBackupFilesDir(), owner, session));
    }

    void bindDraft(CodingDrafts.AttachmentDraft next) {
        if (closed) return;
        if (Objects.equals(draft, next)) return;
        detachDraft();
        draft = next;
        readDraft();
    }

    void detachDraft() {
        dismissPreview();
        ++generation;
        picking = reading = false;
        draft = null;
        entries.clear();
    }

    private void readDraft() {
        entries.clear();
        if (draft != null) entries.addAll(draft.read());
    }

    void reloadDraft() {
        if (closed) return;
        readDraft();
        if (preview != null && !current(preview)) dismissPreview();
        changed.run();
    }

    boolean hasDraft(String owner, String session) {
        if (owner == null || owner.isBlank() || session == null) return false;
        return CodingDrafts.AttachmentDraft.open(activity.getNoBackupFilesDir(), owner, session).hasFiles();
    }

    CodingDrafts.Replacement followReplacement(String owner, String previousId, String realId) {
        if (!CodingDrafts.validReplacement(owner, previousId, realId)) return CodingDrafts.Replacement.UNCHANGED;
        File noBackup = activity.getNoBackupFilesDir();
        if (isReading() && (Objects.equals(draft, CodingDrafts.AttachmentDraft.open(noBackup, owner, previousId))
                || Objects.equals(draft, CodingDrafts.AttachmentDraft.open(noBackup, owner, realId)))) {
            return CodingDrafts.Replacement.BUSY;
        }
        return CodingDrafts.AttachmentDraft.followReplacement(noBackup, owner, previousId, realId);
    }

    boolean canPick() {
        return !closed && draft != null && !isReading() && (supportsFiles || supportsImages) && entries.size() < MAX_COUNT;
    }

    boolean hasItems() { return !entries.isEmpty(); }

    boolean isReading() { return picking || reading; }

    boolean isCompatible() {
        return entries.stream().allMatch(entry -> entry.isImage() ? supportsImages : supportsFiles);
    }

    @SuppressWarnings("deprecation")
    void pick(int requestCode) {
        if (!canPick()) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType(supportsFiles ? "*/*" : "image/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            picking = true;
            activity.startActivityForResult(intent, requestCode);
            changed.run();
        } catch (ActivityNotFoundException | SecurityException failure) {
            picking = false;
            error.accept(ui.t("No document picker is available.", "没有可用的文件选择器。"));
            changed.run();
        }
    }

    /** Called with null for cancellation, so picker state is always released. */
    void receive(Intent data) {
        if (closed || !picking) return;
        picking = false;
        CodingDrafts.AttachmentDraft destination = draft;
        if (data == null || destination == null || !(supportsFiles || supportsImages)) {
            changed.run();
            return;
        }
        Set<Uri> chosen = new LinkedHashSet<>();
        if (data.getData() != null) chosen.add(data.getData());
        ClipData clip = data.getClipData();
        for (int i = 0; clip != null && i < clip.getItemCount() && chosen.size() <= MAX_COUNT; i++) {
            Uri uri = clip.getItemAt(i).getUri();
            if (uri != null) chosen.add(uri);
        }
        if (chosen.isEmpty()) {
            changed.run();
            return;
        }
        reading = true;
        int current = ++generation;
        int capacity = MAX_COUNT - entries.size();
        long budget = MAX_TOTAL - entries.stream().mapToLong(entry -> entry.bytes).sum();
        Set<String> known = new HashSet<>();
        for (Entry entry : entries) known.add(entry.digest);
        boolean files = supportsFiles;
        boolean images = supportsImages;
        destination.beginStaging();
        copyWorker.execute(() -> {
            String message;
            try {
                message = copy(chosen, known, capacity, budget, files, images, destination);
            } finally {
                destination.endStaging();
            }
            main.post(() -> {
                if (closed || !destination.equals(draft)) return;
                if (generation == current) {
                    reading = false;
                    if (!message.isEmpty()) error.accept(message);
                }
                reloadDraft();
            });
        });
        changed.run();
    }

    private String copy(Set<Uri> chosen, Set<String> known, int capacity, long budget,
            boolean files, boolean images, CodingDrafts.AttachmentDraft destination) {
        int accepted = 0;
        String warning = "";
        for (Uri uri : chosen) {
            if (Thread.currentThread().isInterrupted()) break;
            if (accepted == capacity || budget <= 0) {
                if (warning.isEmpty()) warning = ui.t("A message can include up to 10 files and 32 MiB total.",
                        "一条消息最多可添加 10 个附件，总大小不超过 32 MiB。");
                break;
            }
            Entry staged = null;
            try {
                staged = stage(uri, budget, files, images);
                if (!known.add(staged.digest)) continue;
                try {
                    if (destination.add(staged)) {
                        accepted++;
                        budget -= staged.bytes;
                    }
                } catch (CodingDrafts.AttachmentLimit limit) {
                    if (warning.isEmpty()) warning = limit.storage
                            ? ui.t("Attachment drafts can use up to 128 MiB across 50 drafts. Send or remove some attachments first.",
                                    "附件草稿最多占用 128 MiB，共可保存 50 份。请先发送或移除一些附件。")
                            : ui.t("A message can include up to 10 files and 32 MiB total.",
                                    "一条消息最多可添加 10 个附件，总大小不超过 32 MiB。");
                    break;
                } catch (IOException failure) {
                    if (warning.isEmpty()) warning = ui.t("Could not save the attachment draft.", "无法保存附件草稿。");
                    break;
                }
            } catch (IOException | RuntimeException failure) {
                if (warning.isEmpty()) {
                    warning = failure instanceof IOException && failure.getMessage() != null
                            ? failure.getMessage() : ui.t("Could not read a selected file.",
                                                            "无法读取所选文件。");
                }
            } finally {
                if (staged != null) staged.file.delete();
            }
        }
        return warning;
    }

    private Entry stage(Uri uri, long budget, boolean files, boolean images) throws IOException {
        if (!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
            throw new IOException(ui.t("Choose a file through the document picker.", "请通过文件选择器选取文件。"));
        }
        ContentResolver resolver = activity.getApplicationContext().getContentResolver();
        String name = "";
        long declared = -1;
        try (Cursor row = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE},
                null, null, null)) {
            if (row != null && row.moveToFirst()) {
                int title = row.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (title >= 0) name = row.getString(title);
                int size = row.getColumnIndex(OpenableColumns.SIZE);
                if (size >= 0 && !row.isNull(size)) declared = row.getLong(size);
            }
        } catch (SecurityException e) {
            throw new IOException(ui.t("Permission to read the selected file was denied.", "没有权限读取所选文件。"));
        } catch (IllegalArgumentException ignored) {
            // Some providers implement byte streams without openable metadata.
        }
        name = safeName(name);
        long limit = Math.min(MAX_FILE, budget);
        if (declared > limit) throw sizeError(name, limit);
        String mime = detectedMime(resolver.getType(uri), name);
        File pending = File.createTempFile(CACHE_PREFIX, ".tmp", stagingDirectory());
        boolean kept = false;
        try {
            Entry entry;
            try (InputStream in = resolver.openInputStream(uri); FileOutputStream out = new FileOutputStream(pending)) {
                if (in == null) throw new IOException(ui.t("Could not read ", "无法读取 ") + name);
                byte[] buffer = new byte[32 * 1024];
                byte[] header = new byte[12];
                MessageDigest digest = sha256();
                int count = 0;
                for (int n; (n = in.read(buffer)) != -1; ) {
                    if (n == 0) continue;
                    if (count + n > limit) throw sizeError(name, limit);
                    if (count < header.length) System.arraycopy(buffer, 0, header, count,
                            Math.min(n, header.length - count));
                    digest.update(buffer, 0, n);
                    out.write(buffer, 0, n);
                    count += n;
                    if (Thread.currentThread().isInterrupted()) throw new IOException(ui.t("Reading cancelled.", "读取已取消。"));
                }
                if (count == 0) throw new IOException(ui.t("This file is empty: ", "此文件为空：") + name);
                String raster = rasterMime(header, count);
                if (!raster.isEmpty()) mime = raster;
                if (mime.startsWith("image/")) {
                    if (!images) throw new IOException(ui.t("The selected agent does not support images.",
                            "所选智能体不支持图片。"));
                    if (raster.isEmpty()) throw new IOException(ui.t("Use a PNG, JPEG, GIF, or WebP image.",
                            "请选择 PNG、JPEG、GIF 或 WebP 图片。"));
                } else if (!files) {
                    throw new IOException(ui.t("The selected agent accepts images only.", "所选智能体只接受图片。"));
                }
                entry = new Entry(pending, name, mime, count, hex(digest.digest()), count);
            }
            kept = true;
            return entry;
        } catch (SecurityException e) {
            throw new IOException(ui.t("Permission to read the selected file was denied.", "没有权限读取所选文件。"));
        } finally {
            if (!kept) pending.delete();
        }
    }

    private IOException sizeError(String name, long limit) {
        return new IOException((limit == MAX_FILE ? ui.t("File exceeds 8 MiB: ", "文件大小超过 8 MiB：")
                : ui.t("The attachments would exceed 32 MiB: ", "附件总大小将超过 32 MiB：")) + name);
    }

    private File stagingDirectory() throws IOException {
        File directory = new File(activity.getCacheDir(), "session-attachment-staging");
        synchronized (SessionAttachments.class) {
            if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException(ui.t(
                    "Could not create the attachment cache.", "无法创建附件缓存。"));
            if (!swept) {
                File[] stale = directory.listFiles((dir, name) -> name.startsWith(CACHE_PREFIX) && name.endsWith(".tmp"));
                if (stale != null) for (File file : stale) file.delete();
                swept = true;
            }
        }
        return directory;
    }

    void render(LinearLayout rows, boolean removable) {
        if (preview != null && (!removable || preview.rows != rows || !current(preview))) dismissPreview();
        rows.removeAllViews();
        rows.setVisibility(hasItems() || isReading() ? View.VISIBLE : View.GONE);
        if (isReading()) {
            ui.add(rows, ui.text(ui.t("Reading attachments…", "正在读取附件…"), 13, MUTED, false), MATCH, WRAP);
        }
        CodingDrafts.AttachmentDraft selectedDraft = draft;
        int selection = generation;
        for (Entry entry : entries) {
            LinearLayout row = ui.row();
            boolean okay = entry.isImage() ? supportsImages : supportsFiles;
            TextView label = ui.action(entry.name, okay ? BLUE_INK : RED, SURFACE, FAINT, null);
            label.setContentDescription(ui.t("Preview attachment ", "预览附件 ") + entry.name);
            label.setEnabled(removable && !isReading());
            label.setOnClickListener(view -> {
                if (removable && view.isEnabled() && view.isAttachedToWindow()
                        && view.isShown() && selection == generation && Objects.equals(selectedDraft, draft)
                        && contains(entry) && !isReading()) openPreview(rows, entry);
            });
            ui.limit(label, 2);
            ui.flex(row, label);
            if (removable) {
                TextView remove = ui.action(ui.t("Remove", "移除"), false, () -> {
                    if (selection == generation && Objects.equals(selectedDraft, draft) && contains(entry)) removeFromDraft(List.of(entry));
                });
                remove.setContentDescription(ui.t("Remove attachment ", "移除附件 ") + entry.name);
                ui.add(row, remove, WRAP, WRAP);
            }
            ui.add(rows, row, MATCH, WRAP);
        }
        if (!isCompatible()) {
            ui.add(rows, ui.text(ui.t("Remove attachments the selected agent does not support.",
                    "请移除所选智能体不支持的附件。"), 13, RED, false), MATCH, WRAP);
        }
    }

    private final class PreviewOffer implements View.OnAttachStateChangeListener {
        final CodingDrafts.AttachmentDraft source = draft;
        final int generationAtOpen = generation;
        final LinearLayout rows;
        final List<Entry> entries;
        volatile boolean active = true;

        PreviewOffer(LinearLayout rows, List<Entry> entries) {
            this.rows = rows;
            this.entries = List.copyOf(entries);
        }
        @Override public void onViewAttachedToWindow(View view) {}
        @Override public void onViewDetachedFromWindow(View view) { if (preview == this) dismissPreview(); }
    }

    private boolean contains(Entry expected) {
        return indexOf(entries, expected) >= 0;
    }

    private static int indexOf(List<Entry> list, Entry expected) {
        for (int i = 0; i < list.size(); i++) {
            Entry item = list.get(i);
            if (expected.file.equals(item.file) && expected.digest.equals(item.digest)
                    && expected.bytes == item.bytes && expected.recordBytes == item.recordBytes
                    && expected.name.equals(item.name) && expected.mime.equals(item.mime)) return i;
        }
        return -1;
    }

    private boolean current(PreviewOffer shown) {
        return preview == shown && shown.active && !closed && !activity.isFinishing() && !activity.isDestroyed()
                && shown.source != null && shown.source.equals(draft) && shown.generationAtOpen == generation
                && shown.rows.isAttachedToWindow() && shown.rows.isShown() && shown.entries.stream().allMatch(this::contains);
    }

    private void openPreview(LinearLayout rows, Entry selected) {
        dismissPreview();
        View focused = rows.getRootView().findFocus();
        InputMethodManager keyboard = activity.getSystemService(InputMethodManager.class);
        if (focused != null && keyboard != null) keyboard.hideSoftInputFromWindow(focused.getWindowToken(), 0);
        List<Entry> pictures = new ArrayList<>();
        if (selected.isImage()) for (Entry item : entries) if (item.isImage()) pictures.add(item);
        int selectedIndex = indexOf(pictures, selected);
        if (selected.isImage() && selectedIndex < 0) return;
        PreviewOffer shown = new PreviewOffer(rows, selected.isImage() ? pictures : List.of(selected));
        preview = shown;
        rows.addOnAttachStateChangeListener(shown);
        if (selected.isImage()) {
            List<String> captions = new ArrayList<>();
            for (Entry entry : pictures) captions.add(entry.name);
            gallery.show(captions, selectedIndex,
                    (index, page, complete) -> loadPreview(shown, pictures.get(index), page, result -> {
                        if (!current(shown)) { recycle(result); return; }
                        if (!page.getAsBoolean()) { recycle(result); return; }
                        complete.accept(result == null || result.image() == null
                                ? new SessionImageLightbox.Result(null, SessionImageLightbox.Failure.UNAVAILABLE)
                                : new SessionImageLightbox.Result(result.image(), null));
                    }), null, null, () -> { if (preview == shown) dismissPreview(); });
            return;
        }
        LinearLayout body = ui.column();
        ui.pad(body, 20, 8, 20, 12);
        ui.add(body, ui.text(Formatter.formatFileSize(activity, selected.bytes), 13, MUTED, false), MATCH, WRAP);
        LinearLayout content = ui.column();
        ui.add(body, content, MATCH, WRAP);
        ui.add(content, ui.text(ui.t("Opening attachment…", "正在打开附件…"), 14, MUTED, false), MATCH, WRAP);
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(selected.name).setView(ui.scroll(body))
                .setPositiveButton(ui.t("Close", "关闭"), null).create();
        filePreview = dialog;
        dialog.setOnDismissListener(ignored -> { if (filePreview == dialog) dismissPreview(); });
        dialog.show();
        loadPreview(shown, selected, () -> shown.active, result -> {
            if (filePreview != dialog || !dialog.isShowing() || !current(shown)) { recycle(result); return; }
            content.removeAllViews();
            showFilePreview(content, selected, result);
        });
    }

    private void showFilePreview(LinearLayout content, Entry selected, ConversationMedia.Preview result) {
        if (result == null || result.text() == null) {
            recycle(result);
            ui.add(content, ui.text(result == null ? ui.t("The attachment could not be verified.",
                            "附件无法通过校验。") : ui.t("Preview unavailable for this file.", "此文件无法预览。"),
                    14, MUTED, false), MATCH, WRAP);
            return;
        }
        if (result.shortened()) ui.add(content, ui.text(ui.t("Preview shortened.", "预览已截短。"),
                13, MUTED, false), MATCH, WRAP);
        if (!markdown(selected) || !MarkdownMessage.passive(ui).renderFormatted(content, result.text())) {
            TextView words = ui.text(result.text(), 14, INK, false);
            words.setTextIsSelectable(true);
            words.setTypeface(android.graphics.Typeface.MONOSPACE);
            ui.add(content, words, MATCH, WRAP);
        }
    }

    private void loadPreview(PreviewOffer shown, Entry entry, BooleanSupplier wanted, Consumer<ConversationMedia.Preview> complete) {
        if (previewJob != null) previewJob.cancel(true);
        if (!current(shown)) return;
        previewJob = copyWorker.submit(() -> {
            if (!shown.active || !wanted.getAsBoolean()) return;
            ConversationMedia.Preview result;
            try { result = previewReader.read(shown.source, entry); }
            catch (IOException | RuntimeException unavailable) { result = null; }
            ConversationMedia.Preview read = result;
            if (!shown.active || !wanted.getAsBoolean()) { recycle(read); return; }
            main.post(() -> {
                if (current(shown) && wanted.getAsBoolean()) complete.accept(read);
                else recycle(read);
            });
        });
    }

    static ConversationMedia.Preview readPreview(CodingDrafts.AttachmentDraft origin, Entry entry) throws IOException {
        if (origin == null || entry.bytes <= 0 || entry.bytes > MAX_FILE || !origin.folder().equals(entry.file.getParentFile())
                || !origin.root().equals(origin.folder().getParentFile())
                || !Files.isDirectory(origin.root().toPath(), LinkOption.NOFOLLOW_LINKS)
                || !Files.isDirectory(origin.folder().toPath(), LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(entry.file.toPath(), LinkOption.NOFOLLOW_LINKS)
                || Files.size(entry.file.toPath()) != entry.recordBytes) throw new IOException("unavailable");
        byte[] bytes = new byte[entry.bytes];
        try (DataInputStream source = new DataInputStream(Files.newInputStream(entry.file.toPath(), LinkOption.NOFOLLOW_LINKS))) {
            source.readFully(bytes);
        }
        if (Thread.currentThread().isInterrupted() || !entry.digest.equals(hash(bytes))) throw new IOException("unavailable");
        if (entry.isImage() && !entry.mime.equals(rasterMime(bytes, bytes.length))) throw new IOException("invalid image");
        String mime = markdown(entry) && !entry.isImage() ? "text/markdown" : entry.mime;
        return ConversationMedia.preview(new ConversationMedia.Ref(entry.digest, entry.name, mime, entry.bytes), bytes);
    }

    private static boolean markdown(Entry entry) {
        return "text/markdown".equals(entry.mime) || entry.name.toLowerCase(Locale.ROOT)
                .matches(".+\\.(md|mdx|markdown|mdown|mkd|mkdn)");
    }

    private static void recycle(ConversationMedia.Preview preview) {
        if (preview != null && preview.image() != null) preview.image().recycle();
    }

    void dismissPreview() {
        PreviewOffer before = preview;
        preview = null;
        if (before != null) {
            before.active = false;
            before.rows.removeOnAttachStateChangeListener(before);
        }
        if (previewJob != null) previewJob.cancel(true);
        previewJob = null;
        AlertDialog prior = filePreview;
        filePreview = null;
        if (prior != null) prior.dismiss();
        gallery.dismiss();
    }

    Batch snapshot() {
        if (closed || isReading() || !isCompatible()) throw new IllegalStateException(
                ui.t("Wait for compatible attachments before sending.", "请等待读取并移除不兼容的附件。"));
        return new Batch(draft, entries, ui.t("An attachment is no longer available. Pick it again.",
                "附件已无法读取，请重新选择。"));
    }

    private void removeFromDraft(List<Entry> selected) {
        if (draft != null && !draft.remove(selected)) {
            error.accept(ui.t("Could not remove an attachment from the draft.", "无法从草稿中移除附件。"));
        }
        reloadDraft();
    }

    @Override public void close() {
        closed = true;
        detachDraft();
        copyWorker.shutdown();
    }

    static final class Batch implements AutoCloseable {
        private final CodingDrafts.AttachmentDraft draft;
        private final List<Entry> entries;
        private final String unavailable;
        private boolean released;

        private Batch(CodingDrafts.AttachmentDraft draft, List<Entry> entries, String unavailable) {
            this.draft = draft;
            this.entries = List.copyOf(entries);
            this.unavailable = unavailable;
        }

        boolean isEmpty() { return entries.isEmpty(); }

        boolean hasFiles() { return entries.stream().anyMatch(entry -> !entry.isImage()); }

        List<String> draftIds() {
            List<String> ids = new ArrayList<>(entries.size());
            for (Entry entry : entries) ids.add(entry.file.getName());
            return ids;
        }

        synchronized JSONArray upload(String machineId, Uploader rpc) throws Exception {
            if (released || machineId.isBlank()) throw new IOException(unavailable);
            JSONArray refs = new JSONArray();
            for (Entry entry : entries) {
                byte[] data = new byte[entry.bytes];
                try (DataInputStream in = new DataInputStream(new FileInputStream(entry.file))) {
                    in.readFully(data);
                    if (entry.file.length() != entry.recordBytes || !entry.digest.equals(hash(data))) {
                        throw new IOException(unavailable);
                    }
                } catch (IOException failure) {
                    throw new IOException(unavailable, failure);
                }
                JSONObject reply = rpc.upload(new JSONObject().put("machineId", machineId).put("name", entry.name)
                        .put("mimeType", entry.mime).put("data", Base64.encodeToString(data, Base64.NO_WRAP)));
                JSONObject ref = reply == null ? null : reply.optJSONObject("attachment");
                if (ref == null || !entry.digest.equals(ref.optString("blobSha256"))
                        || ref.optLong("sizeBytes") != entry.bytes) {
                    throw new IOException(unavailable);
                }
                refs.put(ref);
            }
            return refs;
        }

        @Override public synchronized void close() {
            released = true;
        }

        /** Call only after the machine has accepted this send/start. The batch may already be closed. */
        boolean clearSent() {
            return draft == null || draft.remove(entries);
        }
    }

    static final class Entry {
        final File file;
        final String name, mime, digest;
        final int bytes;
        final long recordBytes;

        Entry(File file, String name, String mime, int bytes, String digest, long recordBytes) {
            this.file = file;
            this.name = name;
            this.mime = mime;
            this.bytes = bytes;
            this.digest = digest;
            this.recordBytes = recordBytes;
        }

        boolean isImage() { return mime.startsWith("image/"); }
    }

    static String safeName(String raw) {
        String input = raw == null ? "" : raw;
        StringBuilder result = new StringBuilder();
        int bytes = 0;
        for (int i = 0; i < input.length(); ) {
            int c = input.codePointAt(i);
            i += Character.charCount(c);
            if (Character.isISOControl(c) || Character.getType(c) == Character.FORMAT) continue;
            if (c == '/' || c == '\\') c = '_';
            String piece = new String(Character.toChars(c));
            bytes += piece.getBytes(StandardCharsets.UTF_8).length;
            if (bytes > 120) break;
            result.append(piece);
        }
        String name = result.toString().strip();
        return name.isEmpty() || ".".equals(name) || "..".equals(name) ? "attachment" : name;
    }

    private static String detectedMime(String type, String name) {
        String mime = type == null ? "" : type.toLowerCase(Locale.ROOT);
        if (mime.isEmpty() || "application/octet-stream".equals(mime)) {
            int dot = name.lastIndexOf('.');
            if (dot >= 0) mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(
                    name.substring(dot + 1).toLowerCase(Locale.ROOT));
        }
        return validMime(mime) ? mime : "application/octet-stream";
    }

    static boolean validMime(String mime) {
        return mime != null && mime.length() <= 127 && mime.matches("[a-z0-9!#$&^_.+-]+/[a-z0-9!#$&^_.+-]+");
    }

    static String rasterMime(byte[] header, int count) {
        if (count >= 8 && starts(header, 0, 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n')) return "image/png";
        if (count >= 3 && starts(header, 0, 0xff, 0xd8, 0xff)) return "image/jpeg";
        if (count >= 6 && (starts(header, 0, 'G', 'I', 'F', '8', '7', 'a')
                || starts(header, 0, 'G', 'I', 'F', '8', '9', 'a'))) return "image/gif";
        if (count >= 12 && starts(header, 0, 'R', 'I', 'F', 'F')
                && starts(header, 8, 'W', 'E', 'B', 'P')) return "image/webp";
        return "";
    }

    private static boolean starts(byte[] header, int offset, int... values) {
        if (header.length < offset + values.length) return false;
        for (int i = 0; i < values.length; i++) if ((header[offset + i] & 0xff) != values[i]) return false;
        return true;
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }

    static String hash(byte[] data) {
        return hex(sha256().digest(data));
    }

    private static String hex(byte[] hash) {
        StringBuilder encoded = new StringBuilder(hash.length * 2);
        for (byte value : hash) {
            encoded.append(Character.forDigit((value & 0xff) >>> 4, 16));
            encoded.append(Character.forDigit(value & 0xf, 16));
        }
        return encoded.toString();
    }
}
