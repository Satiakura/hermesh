package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

import static ai.hermesh.android.HermeshUi.*;

final class HerComposerAttachmentsInstrumentation {
    static void verify(Instrumentation test, Activity activity) throws Exception {
        checkScopedErase(activity);
        String machine = "fixture-attachment-" + UUID.randomUUID();
        HerReplyDraft.Target original = target("first-owner", machine, "main-original");
        HerReplyDraft.Target otherOwner = target("other-owner", machine, "main-original");
        HerReplyDraft.Target otherChat = target("first-owner", machine, "main-replaced");
        HerService.AttachmentScope offline = new HerService.AttachmentScope(original, false);
        HerService.AttachmentScope online = new HerService.AttachmentScope(original, true);
        JSONObject emptyChat = new JSONObject();
        JSONObject displayedReplaced = new JSONObject().put("snapshot",
                new JSONObject().put("session", new JSONObject().put("session_id", otherChat.session())));
        JSONObject closed = new JSONObject().put("session_id", original.session()).put("reason", "closed");
        JSONObject unloaded = new JSONObject().put("session_id", original.session()).put("reason", "unloaded");
        JSONObject unrelatedClose = new JSONObject().put("session_id", otherChat.session()).put("reason", "closed");
        HerReplyDraft.Selection words = HerReplyDraft.selection(original, HerReplyDraft.own("prior-message", "Quoted text"), "");
        require(HerPage.matchesAttachmentScope(offline, original.owner(), original.device(), machine, "", emptyChat)
                        && !HerPage.matchesAttachmentScope(null, original.owner(), original.device(), machine, "", emptyChat)
                        && !HerPage.matchesAttachmentScope(offline, original.owner(), original.device(), machine, "", displayedReplaced)
                        && !HerPage.matchesAttachmentScope(offline, otherOwner.owner(), original.device(), machine, "", emptyChat),
                "Only the certified exact target can restore a draft before its transcript returns");
        require(HerPage.attachmentReady(offline, original, List.of()) && !HerPage.attachmentReady(offline, otherChat, List.of())
                        && !HerPage.attachmentReady(offline, original, List.of(words))
                        && HerPage.attachmentReady(online, original, List.of(words)),
                "Offline attachments require the original target and hold quotes until it reconnects");
        List<HerReplyDraft.Target> scopes = List.of(original, otherOwner, otherChat);
        File document = SessionShare.stage(activity, "her-fixture-document.txt");
        byte[] content = "Test document for Her.\n".getBytes(StandardCharsets.UTF_8);
        Files.write(document.toPath(), content);
        File photo = SessionShare.stage(activity, "her-fixture-image.png");
        Bitmap pixel = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888);
        try (FileOutputStream output = new FileOutputStream(photo)) {
            require(pixel.compress(Bitmap.CompressFormat.PNG, 100, output), "Fixture is an actual PNG image");
        } finally {
            pixel.recycle();
        }
        Uri docUri = documentUri(activity, document, "text/plain"), photoUri = documentUri(activity, photo, "image/png");
        HermeshUi ui = new HermeshUi(activity);
        AtomicReference<HerComposerAttachments> control = new AtomicReference<>();
        AtomicReference<AlertDialog> parent = new AtomicReference<>();
        AtomicReference<Intent> picker = new AtomicReference<>();
        AtomicReference<String> error = new AtomicReference<>();
        AtomicReference<HerComposerAttachments.Batch> captured = new AtomicReference<>();
        String files = ui.t("Files", "文件"), photos = ui.t("Photos", "照片");
        try {
            test.runOnMainSync(() -> open(activity, ui, control, parent, picker, error, original));
            await(test, () -> control.get().addButton().isEnabled(), "The attachment picker is ready");
            test.runOnMainSync(() -> click(control.get().addButton()));
            await(test, () -> find(files, false) != null, "The attachment menu displays Files");
            test.runOnMainSync(() -> {
                clickOption(files);
                Intent chosen = picker.getAndSet(null);
                require(chosen != null && Intent.ACTION_OPEN_DOCUMENT.equals(chosen.getAction())
                        && "*/*".equals(chosen.getType()) && chosen.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false)
                        && (chosen.getFlags() & Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) == 0,
                        "Files open the system picker with temporary access and multiple selection");
                control.get().receive(new Intent().setData(docUri));
            });
            await(test, () -> find(document.getName(), false) != null, "Selected file stays in the composer");
            test.runOnMainSync(() -> click(control.get().addButton()));
            await(test, () -> find(photos, false) != null, "The attachment menu displays Photos");
            test.runOnMainSync(() -> {
                clickOption(photos);
                require("image/*".equals(picker.getAndSet(null).getType()), "Photos filter the native picker");
                control.get().receive(new Intent().setData(photoUri));
            });
            await(test, () -> find(photo.getName(), false) != null, "Selected image stays in the composer");
            test.runOnMainSync(() -> {
                var batch = control.get().batch();
                captured.set(batch);
                require(batch.items().size() == 2 && "file".equals(batch.wire().get(0).kind())
                        && "photo".equals(batch.wire().get(1).kind()), "File and image stay as distinct native attachments");
                click(find(photo.getName(), false));
            });
            String done = ui.t("Done", "完成");
            await(test, () -> find(photo.getName(), false) != null && find(done, false) != null,
                    "Tap a draft thumbnail to open its own preview");
            test.runOnMainSync(() -> {
                click(find(done, false));
                var batch = captured.get();
                control.get().sending(batch);
                control.get().sendFinished(batch, false);
                require(control.get().batch().items().size() == 2, "Unconfirmed send leaves both exact files in the draft");
            });
            String sendId = captured.get().messageId("caption", List.of());
            require(sendId.equals(captured.get().messageId("caption", List.of()))
                    && !sendId.equals(captured.get().messageId("changed", List.of())), "Unchanged attempts keep their message identity");
            HerAttachmentDraft store = captured.get().draft();
            require(java.util.Arrays.equals(content, Files.readAllBytes(store.file(captured.get().items().get(0)).toPath())),
                    "The private raw stage contains only the explicit document bytes");
            require(new HerAttachmentDraft(activity.getNoBackupFilesDir(), otherChat).read().isEmpty()
                    && new HerAttachmentDraft(activity.getNoBackupFilesDir(), otherOwner).read().isEmpty(),
                    "Another account or rotated main chat cannot read these attachments");
            test.waitForIdleSync();
            test.runOnMainSync(() -> click(control.get().addButton()));
            await(test, () -> find(files, false) != null, "The next picker menu is ready");
            test.runOnMainSync(() -> {
                clickOption(files);
                control.get().update(otherChat, true);
                control.get().receive(new Intent().setData(docUri));
            });
            await(test, () -> !control.get().busy(), "The picker operation settles after a target switch");
            require(new HerAttachmentDraft(activity.getNoBackupFilesDir(), otherChat).read().isEmpty(),
                    "A delayed picker result never populates a replacing conversation");
            test.runOnMainSync(() -> {
                control.get().close();
                parent.get().dismiss();
                open(activity, ui, control, parent, picker, error, null);
                picker.set(null);
                View add = control.get().addButton();
                require(!add.isEnabled(), "The picker is disabled with no certified target after relaunch");
                add.performClick();
                require(picker.get() == null, "No picker is launched to find an unverified destination");
                control.get().update(offline.target(), true, true);
            });
            await(test, () -> find(document.getName(), false) != null && find(photo.getName(), false) != null,
                    "Recreated composer restores original attachment drafts even when offline");
            require(findOnMain(test, ui.t("Offline · 2 attachments in draft", "离线 · 草稿有 2 个附件")),
                    "An offline composer reports the exact number of staged attachments");
            test.runOnMainSync(() -> {
                require(!HerService.closedAttachmentConversation(original.session(), unloaded)
                                && !HerService.closedAttachmentConversation(original.session(), unrelatedClose)
                                && HerService.closedAttachmentConversation(original.session(), closed),
                        "Only a terminal close for the current native conversation invalidates the retained proof");
                control.get().update(null, false, false);
                require(!control.get().addButton().isEnabled() && control.get().batch() == null,
                        "A closed conversation stops offering its retained attachment draft");
                control.get().update(otherChat, true, false);
            });
            await(test, () -> !control.get().busy(), "A verified replacement uses its own draft");
            require(store.read().size() == 2 && new HerAttachmentDraft(activity.getNoBackupFilesDir(), otherChat).read().isEmpty(),
                    "Closing the original leaves its private files intact without moving them to the new main");
            test.runOnMainSync(() -> control.get().update(offline.target(), true, true));
            await(test, () -> find(document.getName(), false) != null && find(photo.getName(), false) != null,
                    "The isolated original fixture can be reopened for removal, without touching the replacement");
            test.runOnMainSync(() -> click(find(ui.t("Remove ", "移除") + document.getName(), true)));
            await(test, () -> find(document.getName(), false) == null && find(photo.getName(), false) != null,
                    "Remove deletes only the chosen draft file");
            test.runOnMainSync(() -> {
                var batch = control.get().batch();
                control.get().sending(batch);
                control.get().sendFinished(batch, true);
            });
            await(test, () -> !control.get().busy() && control.get().batch() == null, "Confirmed send clears remaining attachments");
            require(store.read().isEmpty() && error.get() == null, "The persisted draft is empty without raw-payload errors");
            JSONObject state = new JSONObject().put("waiting", new JSONArray().put(new JSONObject()
                    .put("id", "queued-attachment").put("attachmentCount", 1)));
            require(HerPage.transcriptRows(state).stream().anyMatch(row -> row.attachments() == 1 && "waiting".equals(row.note())),
                    "Attachment-only durable messages stay visible before delivery");
        } finally {
            test.runOnMainSync(() -> {
                if (control.get() != null) control.get().close();
                if (parent.get() != null) parent.get().dismiss();
            });
            for (HerReplyDraft.Target scope : scopes) {
                HerAttachmentDraft local = new HerAttachmentDraft(activity.getNoBackupFilesDir(), scope);
                local.remove(local.read());
            }
            document.delete();
            photo.delete();
        }
    }

    private static void checkScopedErase(Activity activity) throws Exception {
        String old = "o_aaaaaaaaaaaaaaaaaaaaaaaa", other = "o_bbbbbbbbbbbbbbbbbbbbbbbb";
        File storage = Files.createTempDirectory(activity.getNoBackupFilesDir().toPath(), "her-draft-erase-fixture-").toFile();
        HerAttachmentDraft owned = new HerAttachmentDraft(storage, target(old, "fixture", "owned"));
        HerAttachmentDraft unrelated = new HerAttachmentDraft(storage, target(other, "fixture", "other"));
        HerAttachmentDraft legacy = new HerAttachmentDraft(storage, target(old, "fixture", "unmarked"));
        java.nio.file.Path symlink = null;
        try {
            byte[] bytes = {1, 2, 3};
            for (HerAttachmentDraft draft : List.of(owned, unrelated, legacy)) {
                draft.copy(new ByteArrayInputStream(bytes), "test.txt", false, bytes.length, () -> true);
            }
            File selected = owned.file(owned.read().get(0));
            File kept = unrelated.file(unrelated.read().get(0));
            File unattributed = legacy.file(legacy.read().get(0));
            String ownerHash = SessionAttachments.hash(old.getBytes(StandardCharsets.UTF_8));
            Files.delete(new File(unattributed.getParentFile(), ".owner-" + ownerHash).toPath());
            symlink = new File(selected.getParentFile(), ".part-00000000000000000000000000000000").toPath();
            Files.createSymbolicLink(symlink, kept.toPath());
            require(!HerAttachmentDraft.eraseWorkspace(storage, old) && selected.isFile() && kept.isFile()
                            && Files.isSymbolicLink(symlink),
                    "Owned cleanup declines a symlink without altering either its folder or its target");
            Files.delete(symlink);
            require(HerAttachmentDraft.eraseWorkspace(storage, old) && !selected.exists() && kept.isFile()
                            && unattributed.isFile(),
                    "Authorized erase removes only identified old-owner attachments and leaves other or unmarked files");
        } finally {
            if (symlink != null) Files.deleteIfExists(symlink);
            legacy.read(); // Reopening this exact test scope can authenticate and mark the legacy directory.
            HerAttachmentDraft.eraseWorkspace(storage, old);
            HerAttachmentDraft.eraseWorkspace(storage, other);
            Files.deleteIfExists(new File(storage, "core/her-send-staged").toPath());
            Files.deleteIfExists(new File(storage, "core").toPath());
            Files.deleteIfExists(storage.toPath());
        }
    }

    private static void open(Activity activity, HermeshUi ui, AtomicReference<HerComposerAttachments> control,
                             AtomicReference<AlertDialog> parent, AtomicReference<Intent> picker,
                             AtomicReference<String> error, HerReplyDraft.Target target) {
        HerComposerAttachments view = new HerComposerAttachments(activity, ui, picker::set, () -> {}, error::set);
        control.set(view);
        LinearLayout column = ui.column();
        ui.add(column, view.bar(), MATCH, WRAP);
        ui.add(column, view.addButton(), WRAP, WRAP);
        parent.set(new AlertDialog.Builder(activity).setTitle("Her composer fixture").setView(column).show());
        view.update(target, true);
    }

    private static Uri documentUri(Activity activity, File file, String mime) {
        Intent chooser = SessionShare.chooser(activity, file, mime);
        Intent send = chooser.getParcelableExtra(Intent.EXTRA_INTENT);
        return send.getParcelableExtra(Intent.EXTRA_STREAM);
    }

    private static HerReplyDraft.Target target(String owner, String machine, String session) {
        return new HerReplyDraft.Target(owner, "device-fixture", machine, "", "her-fixture", "", session);
    }

    private static void await(Instrumentation test, BooleanSupplier done, String message) {
        long until = SystemClock.uptimeMillis() + 5_000;
        while (SystemClock.uptimeMillis() < until) {
            boolean[] ready = {false};
            test.runOnMainSync(() -> ready[0] = done.getAsBoolean());
            if (ready[0]) return;
            SystemClock.sleep(30);
        }
        throw new AssertionError(message);
    }

    private static boolean findOnMain(Instrumentation test, String label) {
        boolean[] found = {false};
        test.runOnMainSync(() -> found[0] = find(label, false) != null);
        return found[0];
    }

    private static View find(String label, boolean desc) {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int i = windows.size() - 1; i >= 0; i--) {
            View result = find(windows.get(i), label, desc);
            if (result != null) return result;
        }
        return null;
    }

    private static View find(View view, String label, boolean desc) {
        CharSequence text = desc ? view.getContentDescription() : view instanceof TextView words ? words.getText() : null;
        if (text != null && label.contentEquals(text) && view.isShown()) return view;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View result = find(group.getChildAt(i), label, desc);
            if (result != null) return result;
        }
        return null;
    }

    private static void click(View view) { require(view != null && view.performClick(), "Expected a visible clickable action"); }
    private static void clickOption(String label) {
        View item = find(label, false);
        for (View ancestor = item; ancestor != null; ancestor = ancestor.getParent() instanceof View v ? v : null) {
            if (ancestor instanceof ListView list) {
                int index = list.getPositionForView(item);
                require(index >= 0 && list.performItemClick(item, index, list.getItemIdAtPosition(index)), "Expected picker option: " + label);
                return;
            }
        }
        throw new AssertionError("Missing picker option: " + label);
    }
    private static void require(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
