package ai.hermesh.android;

import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.inspector.WindowInspector;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Real Her page after a local start receipt, with only the native async callbacks replaced. */
final class HerQueuedStartInstrumentation {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String FIRST_DEVICE = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String NEXT_DEVICE = "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee";
    private static final String MACHINE = "m_cccccccccccccccccccccccc";
    private static final String ELSEWHERE = "m_dddddddddddddddddddddddd";
    private static final String COMPUTER = "Fixture computer";
    private static final String PROVISIONAL = "s_01arz3ndektsv4rrffq69g5fav";
    private static final String CANONICAL = "s_01arz3ndektsv4rrffq69g5faw";
    private static final String STALE = "s_01arz3ndektsv4rrffq69g5fax";
    private static final String REMOVABLE = "s_01arz3ndektsv4rrffq69g5fay";
    private static final String SENT_TEXT = "Fixture first message\nKeep these two lines.";
    private static final String FILE = "fixture-offline-photo.png";
    private static final String NEXT_PHOTO = "fixture-offline-next-photo.png";
    private static final String NOTE = "fixture-offline-note.txt";
    private static final String NOTE_TEXT = "Local Her attachment\n离线保留的文字";
    private static final byte[] NOTE_BYTES = NOTE_TEXT.getBytes(StandardCharsets.UTF_8);

    private record Read(HerConversationActions.Scope scope, Consumer<JSONObject> complete) {}
    private record AttachmentRead(HerConversationActions.Scope scope, int index) {}

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        String waiting = ui.t("Waiting for " + COMPUTER + " to come back online.", "正在等待 " + COMPUTER + " 恢复连接。");
        String queued = ui.t("Queued on this phone", "已在此手机上排队");
        String attachmentCount = ui.t("3 attachments", "3 个附件");
        String discard = ui.t("Discard queued conversation", "丢弃排队中的对话");
        String confirm = ui.t("Discard this conversation?", "丢弃这段对话？");
        String previewError = ui.t("Could not open attachment", "无法打开附件");
        String closeImage = ui.t("Close", "关闭");
        String imageActions = ui.t("Image actions", "图片操作");
        String zoom = ui.t("Zoom in", "放大");
        String zoomReset = ui.t("Reset zoom", "重置缩放");
        String nextImage = ui.t("Next image", "下一张图片");
        String hint = ui.t("Message Her…", "给 Her 发消息…");
        List<Read> reads = new ArrayList<>();
        List<Read> discards = new ArrayList<>();
        List<String> opened = new ArrayList<>();
        Dialog[] host = {null};
        HerPage[] page = {null};
        HerChatGptAuth[] auth = {null};
        ConversationMedia[] media = {null};
        byte[] image = photo(Color.BLUE);
        byte[] nextPhoto = photo(Color.RED);
        AtomicBoolean wrongReceipt = new AtomicBoolean();
        AtomicBoolean holdPhoto = new AtomicBoolean();
        CountDownLatch photoHeld = new CountDownLatch(1);
        CountDownLatch releasePhoto = new CountDownLatch(1);
        ConcurrentLinkedQueue<AttachmentRead> attachmentReads = new ConcurrentLinkedQueue<>();
        JSONObject provisional = row(MACHINE, PROVISIONAL, true);
        JSONObject canonical = row(MACHINE, CANONICAL, false);

        try {
            onMain(test, () -> {
                auth[0] = new HerChatGptAuth(activity, ui, ignored -> false, () -> {},
                        (method, params, timeout) -> { throw new AssertionError("Unexpected account RPC: " + method); },
                        ignored -> { throw new AssertionError("Unexpected browser handoff"); }, ignored -> {});
                page[0] = new HerPage(activity, () -> {}, null, auth[0], ignored -> {},
                        ignored -> { throw new AssertionError("Queued preview must not open a document picker"); },
                        (owner, device, session, machine) -> { throw new AssertionError("Unexpected coding navigation"); },
                        (machine, task) -> opened.add(machine + "/" + task));
                page[0].setQueuedReader((scope, end) -> reads.add(new Read(scope, end)));
                page[0].setQueuedDiscard((scope, end) -> discards.add(new Read(scope, end)));
                media[0] = new ConversationMedia(activity, ui, () -> OWNER,
                        (machine, session, key) -> { throw new IllegalStateException("Unexpected generic attachment read"); },
                        ignored -> { throw new AssertionError("A queued preview must not share its file"); });
                page[0].setQueuedAttachmentPreview(media[0]);
                page[0].setQueuedAttachmentReader((scope, index) -> {
                    attachmentReads.add(new AttachmentRead(scope, index));
                    if (index == 0) {
                        if (holdPhoto.get()) {
                            photoHeld.countDown();
                            if (!releasePhoto.await(12, TimeUnit.SECONDS)) throw new IllegalStateException("Photo read timed out");
                        }
                        return attachmentReply(FILE, "image/png", image);
                    }
                    if (index == 1) return attachmentReply(wrongReceipt.get() ? "unrelated.txt" : NOTE, "text/plain", NOTE_BYTES);
                    if (index == 2) return attachmentReply(NEXT_PHOTO, "image/png", nextPhoto);
                    throw new IllegalStateException("Unknown fixture attachment");
                });

                host[0] = new Dialog(activity);
                host[0].requestWindowFeature(Window.FEATURE_NO_TITLE);
                host[0].setContentView(page[0].view());
                host[0].show();
                host[0].getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);

                JSONObject world = world(FIRST_DEVICE, false, null);
                page[0].rememberQueuedSession(world, provisional);
                page[0].showSession(world, MACHINE, PROVISIONAL);
                require(reads.size() == 1 && opened.isEmpty(), "Local start receipt reads without opening the live conversation");
                assertScope(reads.get(0), FIRST_DEVICE);
                View view = page[0].view();
                require(text(view, waiting) != null && text(view, discard) == null && !canWrite(view, hint),
                        "Unverified provisional content can neither send nor be discarded");
                reads.get(0).complete.accept(pending(provisional, SENT_TEXT, image, nextPhoto));
            });
            await(test, () -> text(page[0].view(), FILE) != null, "mounted attachment caption");
            onMain(test, () -> {
                View view = page[0].view();
                View words = text(view, SENT_TEXT);
                require(text(view, queued) != null && text(view, attachmentCount) != null
                                && words instanceof TextView body && body.isTextSelectable()
                                && !canWrite(view, hint) && opened.isEmpty(),
                        "Show exact queued text and attachment while disabling the composer");
                click(text(view, FILE), "Open the first queued attachment");
            });
            await(test, () -> picture(photoWindow(FILE, closeImage), FILE) != null, "the decoded local PNG");
            onMain(test, () -> {
                View preview = photoWindow(FILE, closeImage);
                require(readAttachment(FIRST_DEVICE, PROVISIONAL, 0).equals(attachmentReads.poll())
                                && description(preview, imageActions) == null,
                        "The photo uses the exact original slot, with neither export nor share actions");
                click(text(preview, zoom), "Zoom the original photo");
                require(text(preview, zoomReset).isEnabled(), "The real photo is zoomable in its lightbox");
                click(text(preview, nextImage), "Navigate past a text file to the next photo");
            });
            await(test, () -> picture(photoWindow(NEXT_PHOTO, closeImage), NEXT_PHOTO) != null, "the second local photo");
            onMain(test, () -> {
                require(readAttachment(FIRST_DEVICE, PROVISIONAL, 2).equals(attachmentReads.poll()),
                        "Gallery navigation uses the second photo’s original slot, skipping the text file");
                click(description(photoWindow(NEXT_PHOTO, closeImage), closeImage), "Close the photo lightbox");
                wrongReceipt.set(true);
                click(text(page[0].view(), NOTE), "Read the second queued attachment with a wrong receipt");
            });
            await(test, () -> mediaWindow(previewError) != null, "mismatched preview receipt to be rejected");
            onMain(test, () -> {
                require(readAttachment(FIRST_DEVICE, PROVISIONAL, 1).equals(attachmentReads.poll())
                                && mediaWindow(NOTE) == null && mediaWindow(NOTE_TEXT) == null,
                        "A result with mismatched metadata cannot display its bytes");
                click(mediaWindow(previewError).findViewById(android.R.id.button1), "Close the receipt error");
                wrongReceipt.set(false);
                click(text(page[0].view(), NOTE), "Read the verified queued text");
            });
            await(test, () -> mediaWindow(NOTE_TEXT) != null, "the original local UTF-8 attachment");
            onMain(test, () -> {
                require(readAttachment(FIRST_DEVICE, PROVISIONAL, 1).equals(attachmentReads.poll()),
                        "The text bytes come from the second slot in the exact queued conversation");
                click(mediaWindow(NOTE_TEXT).findViewById(android.R.id.button2), "Close the queued text preview");
                View view = page[0].view();
                click(text(view, discard), "Open the exact provisional discard confirmation");
            });
            await(test, () -> confirmation(confirm) != null, "native discard confirmation");
            onMain(test, () -> click(confirmation(confirm).findViewById(android.R.id.button2), "Cancel discard"));
            await(test, () -> confirmation(confirm) == null, "cancel without discarding");

            onMain(test, () -> {
                View view = page[0].view();
                require(discards.isEmpty() && text(view, SENT_TEXT) != null && text(view, FILE) != null,
                        "Cancel keeps the queued first message without writing");
                click(text(view, discard), "Reopen discard before changing device");
            });
            await(test, () -> confirmation(confirm) != null, "second discard confirmation");
            onMain(test, () -> {
                View view = page[0].view();
                View oldPositive = confirmation(confirm).findViewById(android.R.id.button1);
                page[0].onDeliveryForeground();
                require(reads.size() == 2, "Only one refresh is in flight for the original scope");
                assertScope(reads.get(1), FIRST_DEVICE);
                page[0].showSession(world(NEXT_DEVICE, true, provisional), MACHINE, PROVISIONAL);
                require(reads.size() == 3, "Device change starts a separate exact preview read");
                assertScope(reads.get(2), NEXT_DEVICE);
                oldPositive.performClick(); // A queued tap from the previous dialog can arrive after selection changes.
                reads.get(1).complete.accept(fields("session", row(MACHINE, STALE, false)));
                require(opened.isEmpty() && text(view, SENT_TEXT) == null && text(view, FILE) == null && !canWrite(view, hint),
                        "Late canonical result from the old device cannot navigate or leak its preview");
            });
            await(test, () -> confirmation(confirm) == null, "close old confirmation after switching device");
            onMain(test, () -> {
                View view = page[0].view();
                require(discards.isEmpty(), "The old confirmation cannot discard in either device scope");
                reads.get(2).complete.accept(fields("session", row(ELSEWHERE, STALE, false)));
                require(opened.isEmpty() && text(view, discard) == null && !canWrite(view, hint),
                        "A different machine cannot replace or enable the provisional conversation");
                page[0].onDeliveryForeground();
                require(reads.size() == 4, "The current device may refresh again");
                assertScope(reads.get(3), NEXT_DEVICE);
                reads.get(3).complete.accept(fields("session", canonical));
                require(opened.equals(List.of(MACHINE + "/" + CANONICAL)) && text(view, queued) == null
                                && text(view, discard) == null && !canWrite(view, hint),
                        "Only the current read opens the exact canonical route, once");
                page[0].onHerState(fields("machineId", MACHINE, "sessionId", CANONICAL, "conversation", CANONICAL,
                        "online", true, "environmentOnline", true, "taskRecord", canonical, "bot", fields("id", "fixture-bot"),
                        "snapshot", fields("session", fields("session_id", CANONICAL),
                                "transcript", fields("items", new JSONArray()))));
                require(canWrite(view, hint), "The confirmed live conversation restores the regular composer");
            });

            onMain(test, () -> {
                JSONObject another = row(MACHINE, REMOVABLE, true);
                JSONObject world = world(NEXT_DEVICE, false, null);
                page[0].rememberQueuedSession(world, another);
                page[0].showSession(world, MACHINE, REMOVABLE);
                Read read = reads.get(reads.size() - 1);
                require(new HerConversationActions.Scope(OWNER, NEXT_DEVICE, MACHINE, REMOVABLE).equals(read.scope),
                        "The next queued conversation is independently verified");
                read.complete.accept(pending(another, SENT_TEXT, image, nextPhoto));
                click(text(page[0].view(), discard), "Review discard for the next exact provisional session");
            });
            await(test, () -> confirmation(confirm) != null, "confirm exact discard");
            onMain(test, () -> click(confirmation(confirm).findViewById(android.R.id.button1), "Discard the queued conversation"));
            await(test, () -> !discards.isEmpty(), "scoped discard submission");
            onMain(test, () -> {
                require(discards.size() == 1 && new HerConversationActions.Scope(OWNER, NEXT_DEVICE, MACHINE, REMOVABLE)
                        .equals(discards.get(0).scope) && opened.equals(List.of(MACHINE + "/" + CANONICAL)),
                        "Confirmation submits once for the exact scope and waits for its receipt");
                discards.get(0).complete.accept(fields("sessionId", REMOVABLE, "discarded", true));
                require(opened.equals(List.of(MACHINE + "/" + CANONICAL, MACHINE + "/"))
                                && text(page[0].view(), SENT_TEXT) == null && text(page[0].view(), discard) == null,
                        "The matching discard receipt removes the preview and returns to the same computer’s main conversation");
            });

            onMain(test, () -> {
                page[0].showSession(world(FIRST_DEVICE, false, provisional), MACHINE, PROVISIONAL);
                reads.get(reads.size() - 1).complete.accept(pending(provisional, SENT_TEXT, image, nextPhoto));
                holdPhoto.set(true);
                click(text(page[0].view(), FILE), "Begin a local photo read before switching devices");
            });
            await(test, () -> photoHeld.getCount() == 0, "the actual photo reader to be in flight");
            onMain(test, () -> {
                require(readAttachment(FIRST_DEVICE, PROVISIONAL, 0).equals(attachmentReads.poll()),
                        "The blocked photo read is bound to the original device");
                page[0].showSession(world(NEXT_DEVICE, false, provisional), MACHINE, PROVISIONAL);
                reads.get(reads.size() - 1).complete.accept(pending(provisional, SENT_TEXT, image, nextPhoto));
                require(photoWindow(FILE, closeImage) == null, "Changing device dismisses the original photo viewer immediately");
                releasePhoto.countDown();
                click(text(page[0].view(), NOTE), "Open the second device’s verified attachment");
            });
            await(test, () -> mediaWindow(NOTE_TEXT) != null, "the new device’s local text preview");
            onMain(test, () -> require(readAttachment(NEXT_DEVICE, PROVISIONAL, 1).equals(attachmentReads.poll())
                            && photoWindow(FILE, closeImage) == null && attachmentReads.isEmpty(),
                    "The late original photo cannot replace the new device’s preview"));
        } finally {
            releasePhoto.countDown();
            onMain(test, () -> {
                if (page[0] != null) page[0].close();
                if (media[0] != null) media[0].close();
                if (auth[0] != null) auth[0].close();
                if (host[0] != null) host[0].dismiss();
            });
        }
    }

    private static JSONObject row(String machine, String session, boolean queued) {
        return fields("machineId", machine, "sessionId", session, "projectId", "scratch", "agent", "her", "offlineQueued", queued,
                "status", queued ? "SESSION_STATUS_QUEUED" : "SESSION_STATUS_IDLE",
                "title", queued ? "Fixture provisional" : "Fixture canonical");
    }

    private static JSONObject world(String device, boolean online, JSONObject row) {
        JSONArray sessions = new JSONArray();
        if (row != null) sessions.put(row);
        return fields("status", fields("ownerId", OWNER, "deviceKeyId", device, "initialized", true, "relayConnected", true),
                "machines", new JSONArray().put(fields("machineId", MACHINE, "machineName", COMPUTER, "online", online,
                        "her", fields("enabled", true, "running", true, "modelReady", true))), "sessions", sessions);
    }

    private static JSONObject pending(JSONObject session, String text, byte[] photo, byte[] nextPhoto) {
        return fields("session", session, "pending", fields("text", text, "attachments",
                new JSONArray().put(fields("name", FILE, "mimeType", "image/png", "size", photo.length))
                        .put(fields("name", NOTE, "mimeType", "text/plain", "size", NOTE_BYTES.length))
                        .put(fields("name", NEXT_PHOTO, "mimeType", "image/png", "size", nextPhoto.length))));
    }

    private static AttachmentRead readAttachment(String device, String session, int index) {
        return new AttachmentRead(new HerConversationActions.Scope(OWNER, device, MACHINE, session), index);
    }

    private static JSONObject attachmentReply(String name, String mime, byte[] bytes) {
        return fields("name", name, "mimeType", mime, "sizeBytes", Integer.toString(bytes.length),
                "data", Base64.getEncoder().encodeToString(bytes));
    }

    private static byte[] photo(int color) {
        Bitmap bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888);
        try {
            bitmap.eraseColor(color);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            require(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out), "Encode a real queued PNG");
            return out.toByteArray();
        } finally {
            bitmap.recycle();
        }
    }

    private static View picture(View root, String file) {
        return root == null ? null : find(root, view -> view instanceof ImageView && file.equals(view.getContentDescription()));
    }

    private static View photoWindow(String file, String close) {
        return WindowInspector.getGlobalWindowViews().stream()
                .filter(root -> root.isAttachedToWindow() && root.getWindowVisibility() == View.VISIBLE
                        && text(root, file) != null && description(root, close) != null)
                .findFirst().orElse(null);
    }

    private static View mediaWindow(String caption) {
        return WindowInspector.getGlobalWindowViews().stream()
                .filter(root -> root.isAttachedToWindow() && root.getWindowVisibility() == View.VISIBLE
                        && text(root, caption) != null && (visibleButton(root, android.R.id.button1)
                        || visibleButton(root, android.R.id.button2)))
                .findFirst().orElse(null);
    }

    private static boolean visibleButton(View root, int id) {
        View button = root.findViewById(id);
        return button != null && button.isShown();
    }

    private static View description(View root, String label) {
        return find(root, view -> view.getContentDescription() != null && label.contentEquals(view.getContentDescription()));
    }

    private static void assertScope(Read read, String device) {
        require(new HerConversationActions.Scope(OWNER, device, MACHINE, PROVISIONAL).equals(read.scope),
                "Preview RPC includes only the current owner, device, machine and provisional session");
    }

    private static boolean canWrite(View root, String hint) {
        return find(root, view -> view instanceof EditText edit && edit.getHint() != null
                && hint.contentEquals(edit.getHint()) && edit.isEnabled()) != null;
    }

    private static View confirmation(String title) {
        List<View> roots = WindowInspector.getGlobalWindowViews();
        for (int i = roots.size() - 1; i >= 0; i--) {
            View root = roots.get(i);
            if (root.isAttachedToWindow() && root.getWindowVisibility() == View.VISIBLE && text(root, title) != null
                    && root.findViewById(android.R.id.button1) != null && root.findViewById(android.R.id.button2) != null) return root;
        }
        return null;
    }

    private static View text(View root, String label) {
        return find(root, view -> view instanceof TextView words && label.contentEquals(words.getText()));
    }

    private static View find(View root, Predicate<View> match) {
        if (!root.isShown()) return null;
        if (match.test(root)) return root;
        if (root instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View found = find(group.getChildAt(i), match);
            if (found != null) return found;
        }
        return null;
    }

    private static void await(Instrumentation test, BooleanSupplier predicate, String what) {
        boolean[] ready = {false};
        long deadline = SystemClock.uptimeMillis() + 4_000;
        do {
            onMain(test, () -> ready[0] = predicate.getAsBoolean());
            if (ready[0]) return;
            SystemClock.sleep(30);
        } while (SystemClock.uptimeMillis() < deadline);
        require(false, "Timed out waiting for " + what);
    }

    private static void click(View button, String what) {
        require(button != null && button.isShown() && button.isEnabled() && button.performClick(), what);
    }

    private static void require(boolean value, String what) {
        if (!value) throw new AssertionError("Her queued conversation: " + what);
    }
}
