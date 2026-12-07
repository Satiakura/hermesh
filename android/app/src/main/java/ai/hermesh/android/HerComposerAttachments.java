package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.TextUtils;
import android.text.format.Formatter;
import android.view.ContentInfo;
import android.view.View;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.json.JSONArray;

import static ai.hermesh.android.HermeshUi.*;

/** System picker and private attachment drafts for the Her composer. */
final class HerComposerAttachments implements AutoCloseable {
    interface Picker { void launch(Intent intent); }

    record Batch(HerReplyDraft.Target target, HerAttachmentDraft draft, List<HerAttachmentDraft.Item> items) {
        List<HerService.Attachment> wire() {
            List<HerService.Attachment> result = new ArrayList<>();
            for (var item : items) result.add(item.wire());
            return List.copyOf(result);
        }

        String messageId(String text, List<HerReplyDraft.Selection> quotes) {
            JSONArray fields = new JSONArray().put(HerService.attachmentScope(target)).put(text);
            for (var item : items) fields.put(item.id()).put(item.sha256());
            for (var quote : quotes) fields.put(quote.quote().json()).put(quote.excerpt());
            return "hw_" + SessionAttachments.hash(fields.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)).substring(0, 48);
        }
    }

    private record Pick(HerReplyDraft.Target target, boolean photos) {}

    private final Activity activity;
    private final HermeshUi ui;
    private final Picker picker;
    private final Runnable updated;
    private final Consumer<String> error;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final TextView add;
    private final TextView offlineCount;
    private final LinearLayout bar, chips;
    private volatile HerReplyDraft.Target bound;
    private volatile boolean closed;
    private volatile HerAttachmentDraft draft;
    private EditText editor;
    private List<HerAttachmentDraft.Item> items = List.of();
    private Pick pending;
    private final Map<HerReplyDraft.Target, Batch> sending = new HashMap<>();
    private boolean writable, reading, offline;
    private AlertDialog sheet;
    private PopupMenu options;
    private Supplier<Runnable> connectorOption = () -> null;

    HerComposerAttachments(Activity activity, HermeshUi ui, Picker picker, Runnable updated, Consumer<String> error) {
        this.activity = activity;
        this.ui = ui;
        this.picker = picker;
        this.updated = updated;
        this.error = error;
        add = ui.action("＋", false, this::choose);
        add.setContentDescription(t("Add photos or files", "添加照片或文件"));
        chips = ui.row();
        HorizontalScrollView rail = new HorizontalScrollView(activity);
        rail.setHorizontalScrollBarEnabled(false);
        rail.addView(chips);
        bar = ui.column();
        offlineCount = ui.text("", 13, MUTED, false);
        ui.pad(offlineCount, 4, 2, 4, 3);
        ui.add(bar, offlineCount, MATCH, WRAP);
        ui.add(bar, rail, MATCH, WRAP);
        render();
    }

    TextView addButton() { return add; }
    LinearLayout bar() { return bar; }
    boolean pickerPending() { return pending != null; }
    boolean busy() { return reading || sending.containsKey(bound) || pending != null && Objects.equals(bound, pending.target); }

    void setConnectorOption(Supplier<Runnable> option) { connectorOption = option; }

    void refreshOptions() {
        add.setEnabled(canPick() || connectorOption.get() != null);
    }

    void dismissOptions() {
        PopupMenu previous = options;
        options = null;
        if (previous != null) previous.dismiss();
    }

    void bindPaste(EditText composer) {
        editor = composer;
        composer.setOnReceiveContentListener(new String[]{"text/plain"}, (view, content) -> paste(composer, content));
    }

    private ContentInfo paste(EditText composer, ContentInfo content) {
        HerReplyDraft.Target target = bound;
        HerAttachmentDraft source = draft;
        if (!canPick() || editor != composer || !composer.isEnabled() || source == null) return content;
        Editable inline = composer.getText();
        int from = Math.min(composer.getSelectionStart(), composer.getSelectionEnd());
        int to = Math.max(composer.getSelectionStart(), composer.getSelectionEnd());
        if (from < 0 || to > inline.length() || HerLongPaste.composing(inline)) return content;
        HerLongPaste.Words paste = HerLongPaste.words(content, inline.subSequence(from, to).toString());
        if (paste == null) return content;
        String expected = inline.subSequence(0, from).toString() + paste.text() + inline.subSequence(to, inline.length());
        // Paste inline first. Failure, editing during staging, and lost scope must never silently discard those words.
        inline.replace(from, to, paste.text());
        if (!TextUtils.equals(inline, expected)) return null;
        int end = from + paste.text().length();
        composer.setSelection(end);
        reading = true;
        render();
        updated.run();
        worker.execute(() -> {
            HerAttachmentDraft.Item saved = null;
            String message = "";
            try {
                saved = source.copyPaste(paste.bytes(), paste.count(), () -> same(target) && draft == source);
            } catch (IOException | RuntimeException unavailable) {
                message = t("The paste stayed in your draft because it could not be kept as a file.",
                        "无法将粘贴内容保存为文件，已保留在草稿中。");
            }
            HerAttachmentDraft.Item item = saved;
            String status = message;
            main.post(() -> {
                boolean current = same(target) && draft == source && editor == composer;
                boolean convert = current && writable && composer.getText() == inline && TextUtils.equals(inline, expected)
                        && composer.getSelectionStart() == end && composer.getSelectionEnd() == end && !HerLongPaste.composing(inline);
                if (item != null && convert) {
                    inline.delete(from, end);
                    composer.setSelection(from);
                    ArrayList<HerAttachmentDraft.Item> next = new ArrayList<>(items);
                    next.add(item);
                    items = List.copyOf(next);
                } else if (item != null) {
                    try {
                        source.remove(List.of(item));
                    } catch (IOException unavailable) {
                        if (current) error.accept(t("Could not remove the extra pasted attachment.", "无法移除多余的粘贴附件。"));
                    }
                }
                if (!current) return;
                reading = false;
                render();
                if (!status.isEmpty()) error.accept(status);
                updated.run();
            });
        });
        return null;
    }

    void update(HerReplyDraft.Target target, boolean writable) {
        update(target, writable, false);
    }

    void update(HerReplyDraft.Target target, boolean writable, boolean offline) {
        if (closed) return;
        boolean presentationChanged = this.writable != writable || this.offline != offline;
        this.writable = writable;
        this.offline = offline;
        if (Objects.equals(bound, target)) {
            if (presentationChanged) render();
            return;
        }
        bound = target;
        dismissOptions();
        dismissSheet();
        draft = target == null ? null : new HerAttachmentDraft(activity.getNoBackupFilesDir(), target);
        items = List.of();
        reading = draft != null;
        if (draft != null) load(target, draft);
        render();
    }

    private void load(HerReplyDraft.Target target, HerAttachmentDraft source) {
        worker.execute(() -> {
            List<HerAttachmentDraft.Item> found = List.of();
            String message = "";
            try {
                found = source.read();
            } catch (IOException failure) {
                message = t("Could not read your attachment draft.", "无法读取附件草稿。");
            }
            deliver(target, source, found, message);
        });
    }

    Batch batch() {
        return bound == null || draft == null || items.isEmpty() ? null : new Batch(bound, draft, items);
    }

    boolean current(Batch batch) {
        return batch != null && batch.target.equals(bound) && batch.draft == draft && batch.items.equals(items);
    }

    void sending(Batch batch) {
        if (current(batch)) sending.put(batch.target, batch);
        render();
    }

    void sendFinished(Batch batch, boolean acknowledged) {
        if (closed) return;
        if (!acknowledged) {
            sending.remove(batch.target, batch);
            render();
            return;
        }
        if (same(batch.target)) reading = true;
        render();
        worker.execute(() -> {
            String message = "";
            try {
                batch.draft.remove(batch.items);
            } catch (IOException failure) {
                message = t("The message was accepted, but some draft files couldn't be removed.", "消息已接收，但部分草稿附件未能移除。");
            }
            String status = message;
            main.post(() -> {
                sending.remove(batch.target, batch);
                if (!same(batch.target) || draft == null) return;
                load(batch.target, draft);
                if (!status.isEmpty()) error.accept(status);
            });
        });
    }

    private void choose() {
        HerReplyDraft.Target target = bound;
        Runnable connectors = connectorOption.get();
        boolean pickable = canPick();
        if (closed || sheet != null || options != null || !add.isAttachedToWindow() || !add.isShown()
                || !pickable && connectors == null) return;
        PopupMenu popup = new PopupMenu(activity, add);
        popup.getMenu().add(0, 1, 0, t("Photos", "照片")).setEnabled(pickable);
        popup.getMenu().add(0, 2, 1, t("Files", "文件")).setEnabled(pickable);
        if (connectors != null) popup.getMenu().add(1, 3, 2, t("Connectors", "连接器"));
        popup.getMenu().setGroupDividerEnabled(true);
        popup.setOnDismissListener(ignored -> { if (options == popup) options = null; });
        popup.setOnMenuItemClickListener(item -> {
            if (options != popup) return false;
            dismissOptions();
            if (item.getItemId() == 3 && connectors != null) connectors.run();
            else if (target != null && target.equals(bound) && canPick()) pick(target, item.getItemId() == 1);
            return true;
        });
        options = popup;
        popup.show();
    }

    private void pick(HerReplyDraft.Target target, boolean photos) {
        pending = new Pick(target, photos);
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(photos ? "image/*" : "*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            picker.launch(intent);
        } catch (RuntimeException unavailable) {
            pending = null;
            error.accept(t("No document picker is available.", "没有可用的文件选择器。"));
        }
        render();
        updated.run();
    }

    void receive(Intent data) {
        Pick request = pending;
        pending = null;
        if (closed || request == null) return;
        HerAttachmentDraft destination = draft;
        if (data == null || destination == null || !request.target.equals(bound)) {
            render();
            updated.run();
            return;
        }
        LinkedHashSet<Uri> files = new LinkedHashSet<>();
        if (data.getData() != null) files.add(data.getData());
        android.content.ClipData clip = data.getClipData();
        for (int i = 0; clip != null && i < clip.getItemCount() && i <= HerAttachmentDraft.MAX_COUNT; i++) {
            Uri uri = clip.getItemAt(i).getUri();
            if (uri != null) files.add(uri);
        }
        if (files.isEmpty()) {
            render();
            updated.run();
            return;
        }
        reading = true;
        render();
        updated.run();
        worker.execute(() -> stage(request, destination, files));
    }

    private void stage(Pick request, HerAttachmentDraft destination, Iterable<Uri> files) {
        ContentResolver resolver = activity.getContentResolver();
        String status = "";
        for (Uri file : files) {
            if (!same(request.target)) return;
            String name = null;
            long size = -1;
            try {
                if (!ContentResolver.SCHEME_CONTENT.equals(file.getScheme())) throw new IOException("Not a document URI");
                try (Cursor row = resolver.query(file, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE},
                        null, null, null)) {
                    if (row != null && row.moveToFirst()) {
                        int nameCol = row.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                        int sizeCol = row.getColumnIndex(OpenableColumns.SIZE);
                        if (nameCol >= 0) name = row.getString(nameCol);
                        if (sizeCol >= 0 && !row.isNull(sizeCol)) size = row.getLong(sizeCol);
                    }
                } catch (IllegalArgumentException ignored) {
                    // Some document providers only offer a stream.
                }
                try (InputStream in = resolver.openInputStream(file)) {
                    if (in == null) throw new IOException("Empty provider stream");
                    destination.copy(in, name, request.photos, size, () -> same(request.target));
                }
            } catch (HerAttachmentDraft.Limit limit) {
                status = t("Up to 8 attachments and 40 MiB total, with 10 MiB for all photos and 25 MiB per file.",
                        "最多 8 个附件，总大小不超过 40 MiB，其中照片合计不超过 10 MiB，单个文件不超过 25 MiB。");
            } catch (HerAttachmentDraft.PhotoType format) {
                status = t("Choose a JPEG, PNG, GIF or WebP photo.", "请选择 JPEG、PNG、GIF 或 WebP 照片。");
            } catch (IOException | RuntimeException unavailable) {
                status = t("Could not keep a selected attachment.", "无法保留所选附件。");
            }
        }
        try {
            deliver(request.target, destination, destination.read(), status);
        } catch (IOException unavailable) {
            deliver(request.target, destination, List.of(), t("Could not read your attachment draft.", "无法读取附件草稿。"));
        }
    }

    private void deliver(HerReplyDraft.Target target, HerAttachmentDraft source, List<HerAttachmentDraft.Item> entries, String message) {
        main.post(() -> {
            if (!same(target) || source != draft) return;
            items = entries;
            reading = false;
            render();
            if (!message.isEmpty()) error.accept(message);
            updated.run();
        });
    }

    private void render() {
        refreshOptions();
        chips.removeAllViews();
        bar.setVisibility(items.isEmpty() && !reading ? View.GONE : View.VISIBLE);
        boolean showCount = offline && !items.isEmpty();
        offlineCount.setVisibility(showCount ? View.VISIBLE : View.GONE);
        if (showCount) {
            int count = items.size();
            offlineCount.setText(count == 1 ? t("Offline · 1 attachment in draft", "离线 · 草稿有 1 个附件")
                    : t("Offline · " + count + " attachments in draft", "离线 · 草稿有 " + count + " 个附件"));
        }
        if (reading) ui.add(chips, ui.text(t("Reading attachments…", "正在读取附件…"), 13, MUTED, false), WRAP, WRAP);
        for (HerAttachmentDraft.Item item : items) {
            LinearLayout chip = ui.card(SURFACE, FAINT, 12);
            TextView name = ui.action(item.name(), false, () -> preview(item));
            ui.limit(name, 1);
            name.setMaxWidth(ui.dp(170));
            ui.add(chip, name, WRAP, WRAP);
            TextView remove = ui.action("×", false, () -> remove(item));
            remove.setContentDescription(t("Remove ", "移除") + item.name());
            remove.setEnabled(!busy());
            ui.add(chip, remove, WRAP, WRAP);
            ui.space(chips, 6);
            ui.add(chips, chip, WRAP, WRAP);
        }
    }

    private void preview(HerAttachmentDraft.Item item) {
        if (!items.contains(item) || draft == null || sheet != null) return;
        HerReplyDraft.Target target = bound;
        File staged = draft.file(item);
        LinearLayout contents = ui.column();
        ui.pad(contents, 22, 10, 22, 14);
        String summary = (item.photo() ? t("Photo", "照片") : t("File", "文件"))
                + " · " + Formatter.formatFileSize(activity, item.size());
        ui.add(contents, ui.text(summary, 14, MUTED, false), MATCH, WRAP);
        ImageView preview = new ImageView(activity);
        preview.setAdjustViewBounds(true);
        if (item.photo()) ui.add(contents, preview, MATCH, WRAP);
        AlertDialog window = new AlertDialog.Builder(activity).setTitle(item.name()).setView(contents)
                .setPositiveButton(t("Done", "完成"), null).create();
        if (editor != null && writable && !busy() && HerLongPaste.canRestore(item)) {
            window.setButton(AlertDialog.BUTTON_NEUTRAL, t("Insert as Text", "作为文字插入"),
                    (d, which) -> restorePaste(item));
        }
        track(window);
        if (item.photo()) worker.execute(() -> {
            Bitmap bitmap = photo(staged);
            main.post(() -> {
                if (bitmap == null) return;
                if (sheet == window && same(target)) preview.setImageBitmap(bitmap);
                else bitmap.recycle();
            });
        });
    }

    private void restorePaste(HerAttachmentDraft.Item item) {
        HerReplyDraft.Target target = bound;
        HerAttachmentDraft source = draft;
        EditText composer = editor;
        if (target == null || source == null || composer == null || !composer.isEnabled() || !writable
                || busy() || !items.contains(item) || !HerLongPaste.canRestore(item)
                || HerLongPaste.composing(composer.getText())) return;
        reading = true;
        render();
        updated.run();
        worker.execute(() -> {
            String restored = null;
            try {
                restored = source.readPaste(item);
            } catch (IOException | RuntimeException unavailable) {
                // Keep the draft attachment if its contents cannot be read.
            }
            String words = restored;
            main.post(() -> {
                if (!same(target) || draft != source || editor != composer) return;
                Editable text = composer.getText();
                if (writable && composer.isEnabled() && !HerLongPaste.composing(text)) {
                    try {
                        if (words == null) throw new IOException("Unreadable paste");
                        source.remove(List.of(item));
                        if (text.length() > 0 && text.charAt(text.length() - 1) != '\n') text.append('\n');
                        text.append(words);
                        composer.setSelection(text.length());
                        ArrayList<HerAttachmentDraft.Item> next = new ArrayList<>(items);
                        next.remove(item);
                        items = List.copyOf(next);
                    } catch (IOException unavailable) {
                        error.accept(t("Could not insert the pasted text.", "无法插入粘贴的文字。"));
                    }
                }
                reading = false;
                render();
                updated.run();
            });
        });
    }

    private static Bitmap photo(File staged) {
        BitmapFactory.Options info = new BitmapFactory.Options();
        info.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(staged.getPath(), info);
        if (info.outWidth <= 0 || info.outHeight <= 0) return null;
        info.inJustDecodeBounds = false;
        info.inSampleSize = 1;
        while (Math.max(info.outWidth, info.outHeight) / info.inSampleSize > 1200) info.inSampleSize *= 2;
        return BitmapFactory.decodeFile(staged.getPath(), info);
    }

    private void remove(HerAttachmentDraft.Item item) {
        HerReplyDraft.Target target = bound;
        HerAttachmentDraft source = draft;
        if (target == null || source == null || busy() || !items.contains(item)) return;
        reading = true;
        render();
        updated.run();
        worker.execute(() -> {
            try {
                source.remove(List.of(item));
                deliver(target, source, source.read(), "");
            } catch (IOException unavailable) {
                main.post(() -> {
                    if (same(target) && source == draft) {
                        reading = false;
                        render();
                        error.accept(t("Could not remove this attachment.", "无法移除此附件。"));
                        updated.run();
                    }
                });
            }
        });
    }

    private void track(AlertDialog window) {
        sheet = window;
        window.setOnDismissListener(d -> { if (sheet == d) sheet = null; });
        window.show();
    }

    private void dismissSheet() {
        AlertDialog window = sheet;
        sheet = null;
        if (window != null) window.dismiss();
    }

    private boolean canPick() {
        return writable && bound != null && !busy() && pending == null && items.size() < HerAttachmentDraft.MAX_COUNT;
    }

    private boolean same(HerReplyDraft.Target target) { return !closed && target.equals(bound); }
    private String t(String en, String zh) { return ui.t(en, zh); }

    @Override public void close() {
        closed = true;
        bound = null;
        if (editor != null) editor.setOnReceiveContentListener(null, null);
        dismissOptions();
        dismissSheet();
        worker.shutdownNow();
    }
}
