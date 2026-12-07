package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.graphics.Bitmap;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

/** Exercises the native attachment strip and previews without saving any documents. */
final class ConversationMediaInstrumentation {
    private ConversationMediaInstrumentation() {}

    static void run(Instrumentation instrumentation, Activity activity) {
        AtomicReference<Throwable> error = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            try {
                verify(activity);
            } catch (Throwable failure) {
                error.set(failure);
            }
        });
        if (error.get() != null) throw new AssertionError("Conversation attachment smoke failed", error.get());
    }

    private static void verify(Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        String literal = "<script>only text</script>\n你好。";
        byte[] source = literal.getBytes(StandardCharsets.UTF_8);
        JSONObject file = attachment("/etc/../\u202eexample.html", "text/html", source);
        AtomicReference<JSONObject> selected = new AtomicReference<>();
        TranscriptViews transcript = new TranscriptViews(ui, selected::set);
        View message = transcript.item(new JSONObject(Map.of("kind", "TURN_ITEM_KIND_USER_MESSAGE",
                "attachments", new JSONArray().put(file))));
        TextView chip = text(message, "example.html");
        require(chip != null && chip.performClick() && selected.get() == file, "Attachment-only bubble cannot open its chip.");

        ConversationMedia.Ref ref = ConversationMedia.reference(file, "attachment");
        byte[] verified = ConversationMedia.verifiedBytes(ref, response(source));
        require(Arrays.equals(verified, source), "Text attachment changed during verification.");
        View preview = ConversationMedia.previewView(ui, ref, ConversationMedia.preview(ref, verified));
        TextView plain = text(preview, literal);
        require(plain != null && plain.isTextSelectable(), "Attachment HTML was not preserved as selectable text.");
        byte[] changed = source.clone();
        changed[0] = '?';
        rejects(() -> ConversationMedia.verifiedBytes(ref, response(changed)), "Changed attachment passed its SHA-256 verification.");
        rejects(() -> ConversationMedia.verifiedBytes(ref, response(new byte[] {1})), "Mismatched length was accepted.");
        rejects(() -> ConversationMedia.reference(new JSONObject(file.toString())
                        .put("sizeBytes", Long.toString(ConversationMedia.MAX_BYTES + 1L)), "attachment"),
                "Oversize reference got past the attachment limit.");

        byte[] markdown = "# Attachment heading\n\nA **sample** paragraph.".getBytes(StandardCharsets.UTF_8);
        ConversationMedia.Ref markdownRef =
                ConversationMedia.reference(attachment("fixture.md", "text/markdown", markdown), "attachment");
        TextView heading = text(ConversationMedia.previewView(ui, markdownRef,
                ConversationMedia.preview(markdownRef, ConversationMedia.verifiedBytes(markdownRef, response(markdown)))),
                "Attachment heading");
        require(heading != null && heading.isAccessibilityHeading(), "Markdown attachment did not render a native heading.");

        Bitmap original = Bitmap.createBitmap(3, 2, Bitmap.Config.ARGB_8888);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        require(original.compress(Bitmap.CompressFormat.PNG, 100, bytes), "Could not make image fixture.");
        original.recycle();
        byte[] png = bytes.toByteArray();
        ConversationMedia.Ref imageRef =
                ConversationMedia.reference(attachment("fixture.png", "image/png", png), "attachment");
        ConversationMedia.Preview image = ConversationMedia.preview(imageRef,
                ConversationMedia.verifiedBytes(imageRef, response(png)));
        require(image.image() != null && image.image().getWidth() == 3 && image.image().getHeight() == 2,
                "Verified image did not produce a native bitmap.");
        View imagePreview = ConversationMedia.previewView(ui, imageRef, image);
        require(hasImage(imagePreview, "fixture.png"), "Image preview has no accessible native image.");
        verifyToolDetails(ui);
    }

    private static void verifyToolDetails(HermeshUi ui) throws Exception {
        String tag = "<script>literal output</script>\n";
        String firstPage = tag + String.join("", java.util.Collections.nCopies(15_999 - tag.length(), "x"));
        String secondPage = "😀\nLast line.";
        String fullOutput = firstPage + secondPage;
        byte[] outputBytes = fullOutput.getBytes(StandardCharsets.UTF_8);
        String key = "turnitem:session-fixture:call:with:colons:out";
        JSONObject item = new JSONObject(Map.of("kind", "TURN_ITEM_KIND_COMMAND_EXECUTION",
                "itemId", "call:with:colons", "sessionId", "session-fixture", "toolName", "Fixture command",
                "output", tag, "outputTruncated", true, "outputBlobSha256", key, "outputSize", outputBytes.length));
        AtomicReference<ConversationMedia.ToolBlob> opened = new AtomicReference<>();
        TranscriptViews transcript = new TranscriptViews(ui);
        transcript.setToolBlobs(opened::set);
        View row = transcript.item(item);
        String open = ui.t("View full output", "查看完整输出");
        TextView button = text(row, open);
        require(button != null && ((View) button.getParent()).getVisibility() == View.GONE && opened.get() == null,
                "Collapsed tool row did not defer the blob read.");
        require(((ViewGroup) row).getChildAt(0).performClick() && button.performClick(),
                "Expanded tool row did not open its full output.");
        ConversationMedia.ToolBlob ref = opened.get();
        require(ref != null && "session-fixture".equals(ref.sessionId()) && key.equals(ref.key())
                        && ref.field() == ConversationMedia.ToolField.OUTPUT,
                "The selected opaque tool result was not scoped to its item and field.");
        ConversationMedia.ToolText document = ConversationMedia.toolText(
                ConversationMedia.verifiedToolBytes(ref, response(outputBytes)));
        require(document.pages() == 2 && document.page(0).equals(firstPage) && document.page(1).equals(secondPage),
                "Tool result pagination split a Unicode character or dropped content.");
        View pager = ConversationMedia.toolTextView(ui, document);
        TextView rendered = text(pager, firstPage);
        require(rendered != null && rendered.isTextSelectable(), "Tool output was not shown as selectable literal text.");
        require(text(pager, ui.t("Next page", "下一页")).performClick() && text(pager, secondPage) != null,
                "The large tool result cannot be read beyond its first page.");
        require(text(pager, ui.t("Previous page", "上一页")).performClick() && text(pager, firstPage) != null,
                "The tool reader cannot return to an earlier page.");
        rejects(() -> ConversationMedia.verifiedToolBytes(ref, response(new byte[] {1})),
                "A shortened opaque tool result passed its length check.");

        ConversationMedia.ToolField output = ConversationMedia.ToolField.OUTPUT;
        require(ConversationMedia.toolReference(new JSONObject(item.toString())
                        .put("outputBlobSha256", key.replace("session-fixture", "another-session")), output, tag) == null
                        && ConversationMedia.toolReference(new JSONObject(item.toString())
                        .put("outputBlobSha256", key.replace(":out", ":in")), output, tag) == null
                        && ConversationMedia.toolReference(new JSONObject(item.toString())
                        .put("outputSize", ConversationMedia.MAX_BYTES + 1L), output, tag) == null,
                "A cross-session, cross-field or oversize tool reference was accepted.");
        require(text(transcript.item(new JSONObject(item.toString()).put("streaming", true)), open) == null
                        && text(transcript.item(new JSONObject(item.toString()).put("status", "denied")), open) == null,
                "A live or denied tool result exposed its blob.");

        JSONObject contentHash = attachment("tool-input.txt", "text/plain", secondPage.getBytes(StandardCharsets.UTF_8));
        JSONObject input = new JSONObject(item.toString()).put("inputBlobSha256", contentHash.getString("blobSha256"))
                .put("inputSize", contentHash.getString("sizeBytes")).put("inputTruncated", true);
        ConversationMedia.ToolBlob inputRef = ConversationMedia.toolReference(input, ConversationMedia.ToolField.INPUT, "");
        byte[] original = secondPage.getBytes(StandardCharsets.UTF_8);
        require(inputRef != null && Arrays.equals(original,
                ConversationMedia.verifiedToolBytes(inputRef, response(original))), "Hashed tool input did not verify.");
        byte[] changed = original.clone();
        changed[0] ^= 1;
        rejects(() -> ConversationMedia.verifiedToolBytes(inputRef, response(changed)),
                "Modified tool input passed SHA-256 verification.");
        JSONObject diff = new JSONObject(item.toString()).put("kind", "TURN_ITEM_KIND_FILE_CHANGE")
                .put("filePath", "main.go").put("outputBlobSha256", key.replace(":out", ":diff"));
        require(text(transcript.item(diff), ui.t("View full diff", "查看完整差异")) != null,
                "A compacted file diff lost its full-text action.");
    }

    private static JSONObject attachment(String name, String mime, byte[] data) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder hash = new StringBuilder();
        for (byte value : digest) hash.append(String.format(java.util.Locale.ROOT, "%02x", value & 0xff));
        return new JSONObject(Map.of("blobSha256", hash.toString(), "name", name, "mimeType", mime,
                "sizeBytes", Long.toString(data.length)));
    }

    private static JSONObject response(byte[] data) {
        return new JSONObject(Map.of("data", Base64.getEncoder().encodeToString(data),
                "sizeBytes", Long.toString(data.length)));
    }

    private static TextView text(View view, String value) {
        if (view instanceof TextView text && value.contentEquals(text.getText())) return text;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            TextView found = text(group.getChildAt(i), value);
            if (found != null) return found;
        }
        return null;
    }

    private static boolean hasImage(View view, String label) {
        if (view instanceof ImageView image && label.contentEquals(image.getContentDescription())) return true;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            if (hasImage(group.getChildAt(i), label)) return true;
        }
        return false;
    }

    private interface Check { void run() throws Exception; }

    private static void rejects(Check check, String message) throws Exception {
        try {
            check.run();
        } catch (java.io.IOException expected) {
            return;
        }
        throw new AssertionError(message);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
