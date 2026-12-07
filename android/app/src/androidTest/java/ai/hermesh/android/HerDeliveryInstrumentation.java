package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;

/** Exercises the same attachment metadata, verification, and native view path without a device owner. */
final class HerDeliveryInstrumentation {
    private static final String REPORT = "Verified report.\n交付文件。";

    private HerDeliveryInstrumentation() { }

    static void run(Instrumentation instrumentation, Activity activity) {
        AtomicReference<Throwable> error = new AtomicReference<>();
        AtomicBoolean saveChosen = new AtomicBoolean();
        instrumentation.runOnMainSync(() -> {
            try {
                verify(new HermeshUi(activity));
                largeDialog(activity, saveChosen);
            } catch (Throwable failure) {
                error.set(failure);
            }
        });
        instrumentation.waitForIdleSync();
        if (error.get() != null) throw new AssertionError("Her delivery smoke failed", error.get());
        if (!saveChosen.get()) throw new AssertionError("The large-file dialog did not dispatch an explicit save.");
        try {
            verifyLargeCopy(activity.getCacheDir().toPath());
        } catch (Exception failure) {
            throw new AssertionError("Her large-file copy failed", failure);
        }
    }

    public static void main(String[] args) throws Exception {
        verifyReferences(REPORT.getBytes(StandardCharsets.UTF_8));
        verifyLargeCopy(Paths.get(System.getProperty("java.io.tmpdir")));
    }

    private static void verify(HermeshUi ui) throws Exception {
        byte[] contents = REPORT.getBytes(StandardCharsets.UTF_8);
        HerDeliveryPreview.Ref ref = verifyReferences(contents);
        View preview = ConversationMedia.previewView(ui, ref.file(), ConversationMedia.preview(ref.file(), contents));
        TextView report = findText(preview, REPORT);
        require(report != null && report.isTextSelectable(), "No selectable native preview appeared for the sent file.");
    }

    private static HerDeliveryPreview.Ref verifyReferences(byte[] contents) throws Exception {
        StringBuilder digest = new StringBuilder(64);
        for (byte b : MessageDigest.getInstance("SHA-256").digest(contents)) {
            digest.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        }
        String suffix = "/bots/her/sent/" + digest + "/report.txt";
        JSONObject row = json("name", "report.txt", "path", "/never/read/the/original.txt");
        JSONObject version = json("session_id", "source-session", "size", contents.length, "sha256", digest.toString(),
                "snapshot", "/home/user/.her" + suffix, "mime_type", "text/plain");
        HerDeliveryPreview.Ref ref = HerDeliveryPreview.fromVersion("her", row, version);
        require(ref != null && "source-session".equals(ref.session()) && ref.snapshot().endsWith(suffix),
                "Library failed to select the exact sent version.");
        byte[] verified = HerDeliveryPreview.verifiedContent(ref.file(), new ByteArrayInputStream(contents));
        require(Arrays.equals(verified, contents), "Verified bytes changed.");

        for (String path : new String[] {"", "/home/user/.her/bots/her/files/report.txt",
                "file:///home/user/.her" + suffix, "https://example.com" + suffix,
                "/home/user/../.her" + suffix, "/home/user/.her" + suffix.replace("/her/sent/", "/another/sent/"),
                "/home/user/.her" + suffix.replace("/report.txt", "/not-report.txt"),
                "/home/user/.her" + suffix.replace(digest.toString(),
                        "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")}) {
            require(HerDeliveryPreview.fromVersion("her", row, copy(version).put("snapshot", path)) == null,
                    "Non-delivery path accepted.");
        }
        require(HerDeliveryPreview.fromVersion("her", row, copy(version).put("size", ConversationMedia.MAX_BYTES + 1L)) == null,
                "Oversize sent version accepted.");
        require(HerDeliveryPreview.fromVersion("her", row, copy(version).put("sha256", "")) == null,
                "Unverified legacy file accepted.");
        byte[] changed = contents.clone();
        changed[0] = '!';
        rejectBytes(ref, changed);
        rejectBytes(ref, Arrays.copyOf(contents, contents.length - 1));
        rejectBytes(ref, Arrays.copyOf(contents, contents.length + 1));

        JSONObject delivered = copy(version).put("path", "/home/user/.her/bots/her/files/report.txt");
        JSONObject call = json("type", "tool_call", "name", "send_to_user", "id", "c1",
                "arguments", json("type", "attachment", "files", new JSONArray().put(
                        json("path", "/not-a-confirmed-attachment.txt"))));
        JSONArray entries = new JSONArray().put(json("type", "message", "message_id", "m1",
                "message", json("role", "assistant", "content", new JSONArray().put(call))));
        JSONObject state = json("bot", new JSONObject(Map.of("id", "her")),
                "snapshot", json("session", json("session_id", "active-session"),
                        "transcript", json("items", entries)));
        require(HerPage.transcriptRows(state).isEmpty(), "An unconfirmed attachment became actionable.");
        entries.put(json("type", "tool_result", "call_id", "c1",
                "result", json("details", json("files", new JSONArray().put(delivered)))));
        var lines = HerPage.transcriptRows(state);
        require(lines.size() == 1 && lines.get(0).files().size() == 1, "Confirmed sent file was not attached to its message.");
        require("active-session".equals(lines.get(0).files().get(0).session())
                && "c1".equals(lines.get(0).files().get(0).call())
                && lines.get(0).files().get(0).snapshot().equals(ref.snapshot()),
                "Transcript did not bind the immutable reference to this conversation.");
        return ref;
    }

    private static void largeDialog(Activity activity, AtomicBoolean selected) throws Exception {
        HerDeliveryPreview.Ref ref = largeReference("a000000000000000000000000000000000000000000000000000000000000000", (9 << 20) + 3);
        require(ref != null && ref.large(), "An immutable 9 MiB version cannot be saved.");
        require(largeReference(ref.file().hash(), HerDeliveryPreview.MAX_SENT_BYTES + 1) == null,
                "Android accepted a version larger than Her's immutable copy limit.");
        HermeshUi ui = new HermeshUi(activity);
        AlertDialog dialog = HerDeliveryPreview.largeDialog(activity, ui, ref, () -> selected.set(true));
        dialog.show();
        require(!selected.get(), "Opening metadata saved a file without asking.");
        require(ui.t("Save a copy", "保存副本").contentEquals(dialog.getButton(AlertDialog.BUTTON_POSITIVE).getText()),
                "Large sent files do not offer explicit save.");
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
    }

    private static void verifyLargeCopy(Path directory) throws Exception {
        int size = (9 << 20) + 3;
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        byte[] block = new byte[64 << 10];
        Arrays.fill(block, (byte) 0xa5);
        for (int remaining = size; remaining > 0; ) {
            int n = Math.min(remaining, block.length);
            hash.update(block, 0, n);
            remaining -= n;
        }
        StringBuilder expected = new StringBuilder(64);
        for (byte b : hash.digest()) expected.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        HerDeliveryPreview.Ref ref = largeReference(expected.toString(), size);
        Path result = Files.createTempFile(directory, "her-copy-test-", ".bin");
        try {
            try (OutputStream destination = Files.newOutputStream(result)) {
                HerDeliveryPreview.verifiedCopy(ref.file(), payload(size, (byte) 0xa5), destination, () -> true);
            }
            require(Files.size(result) == size, "The file exported to disk was incomplete.");
            for (InputStream invalid : new InputStream[] {
                    payload(size - 1, (byte) 0xa5), payload(size, (byte) 0x5a), payload(size + 1, (byte) 0xa5)}) {
                try {
                    HerDeliveryPreview.verifiedCopy(ref.file(), invalid, new OutputStream() {
                        @Override public void write(int value) { }
                        @Override public void write(byte[] value, int offset, int length) { }
                    }, () -> true);
                    throw new AssertionError("An incomplete or changed large file was accepted.");
                } catch (IOException expectedFailure) { }
            }
        } finally {
            Files.deleteIfExists(result);
        }
    }

    private static HerDeliveryPreview.Ref largeReference(String digest, long size) throws Exception {
        return HerDeliveryPreview.fromVersion("her", json("name", "archive.bin"),
                json("session_id", "source-session", "call_id", "send-call", "sha256", digest, "size", size,
                        "snapshot", "/home/user/.her/bots/her/sent/" + digest + "/archive.bin",
                        "mime_type", "application/octet-stream"));
    }

    private static InputStream payload(int size, byte value) {
        return new InputStream() {
            private int remaining = size;

            @Override public int read() {
                if (remaining == 0) return -1;
                remaining--;
                return value & 0xff;
            }

            @Override public int read(byte[] target, int offset, int length) {
                require(length <= 64 * 1024, "The large copy tried to buffer a full file.");
                if (remaining == 0) return -1;
                int take = Math.min(length, remaining);
                Arrays.fill(target, offset, offset + take, value);
                remaining -= take;
                return take;
            }
        };
    }

    private static void rejectBytes(HerDeliveryPreview.Ref ref, byte[] content) throws Exception {
        try {
            HerDeliveryPreview.verifiedContent(ref.file(), new ByteArrayInputStream(content));
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("Changed file passed verification.");
    }

    private static JSONObject json(Object... keyValues) throws Exception {
        JSONObject obj = new JSONObject();
        for (int i = 0; i < keyValues.length; i += 2) obj.put((String) keyValues[i], keyValues[i + 1]);
        return obj;
    }

    private static JSONObject copy(JSONObject object) throws Exception { return new JSONObject(object.toString()); }

    private static TextView findText(View view, String label) {
        if (view instanceof TextView text && label.contentEquals(text.getText())) return text;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            TextView found = findText(group.getChildAt(i), label);
            if (found != null) return found;
        }
        return null;
    }

    private static void require(boolean result, String message) {
        if (!result) throw new AssertionError(message);
    }
}
