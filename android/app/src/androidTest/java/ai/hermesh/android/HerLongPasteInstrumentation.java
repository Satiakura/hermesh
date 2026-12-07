package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.content.ClipData;
import android.os.SystemClock;
import android.view.ContentInfo;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static ai.hermesh.android.HermeshUi.MATCH;
import static ai.hermesh.android.HermeshUi.WRAP;

final class HerLongPasteInstrumentation {
    static void verify(Instrumentation test, Activity activity) throws Exception {
        String run = UUID.randomUUID().toString();
        HerReplyDraft.Target original = target(run, "a"), other = target(run, "b");
        HerAttachmentDraft store = new HerAttachmentDraft(activity.getNoBackupFilesDir(), original);
        HerAttachmentDraft foreign = new HerAttachmentDraft(activity.getNoBackupFilesDir(), other);
        HermeshUi ui = new HermeshUi(activity);
        HerComposerAttachments[] attachments = new HerComposerAttachments[1];
        EditText[] editor = new EditText[1];
        AlertDialog[] dialog = new AlertDialog[1];
        String insert = ui.t("Insert as Text", "作为文字插入");
        String words = "字".repeat(5_001) + "🙂\nLast line";
        try {
            test.runOnMainSync(() -> {
                attachments[0] = new HerComposerAttachments(activity, ui,
                        picker -> { throw new AssertionError("Clipboard paste must not open the file picker"); },
                        () -> {}, message -> { throw new AssertionError(message); });
                editor[0] = ui.input("Fixture composer", true);
                attachments[0].bindPaste(editor[0]);
                LinearLayout body = ui.column();
                ui.add(body, attachments[0].bar(), MATCH, WRAP);
                ui.add(body, editor[0], MATCH, WRAP);
                dialog[0] = new AlertDialog.Builder(activity).setView(body).create();
                dialog[0].show();
                attachments[0].update(original, true);
            });
            await(test, () -> !attachments[0].busy(), "Her draft attachment controls did not load");
            test.runOnMainSync(() -> {
                EditText input = editor[0];
                input.setText("");
                paste(input, "字".repeat(5_000));
                require(input.length() == 5_000 && attachments[0].batch() == null, "Threshold text should paste inline");
                input.setText("Before [select] after");
                input.setSelection(7, 15);
                paste(input, words);
            });
            await(test, () -> attachments[0].batch() != null && !attachments[0].busy(), "Long paste did not appear as a draft attachment");
            test.runOnMainSync(() -> {
                EditText input = editor[0];
                require("Before  after".contentEquals(input.getText()) && input.getSelectionStart() == 7
                        && input.getSelectionEnd() == 7, "Native paste replaces selection and leaves the caret where the file was inserted");
            });
            List<HerAttachmentDraft.Item> staged = store.read();
            require(staged.size() == 1 && HerLongPaste.NAME.equals(staged.get(0).name())
                    && Arrays.equals(words.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(store.file(staged.get(0)).toPath())),
                    "Only the exact pasted text is stored as UTF-8");
            click(test, HerLongPaste.NAME);
            click(test, insert);
            await(test, () -> !attachments[0].busy() && attachments[0].batch() == null, "Explicit Insert as Text did not remove the chip");
            test.runOnMainSync(() -> {
                EditText input = editor[0];
                require(("Before  after\n" + words).contentEquals(input.getText()) && input.getSelectionStart() == input.length(),
                        "Restoration appends exact words after the existing draft and moves the caret to the end");
                input.setText("");
                paste(input, "字".repeat(20_001));
            });
            await(test, () -> attachments[0].batch() != null && !attachments[0].busy(), "Oversized inline restoration fixture did not stage");
            click(test, HerLongPaste.NAME);
            String done = ui.t("Done", "完成");
            await(test, () -> find(done) != null, "Draft file detail did not open");
            test.runOnMainSync(() -> require(find(insert) == null, "Pastes above 20,000 characters cannot be restored inline"));
            click(test, done);
            test.runOnMainSync(() -> {
                EditText input = editor[0];
                input.setText("Old draft ");
                input.setSelection(input.length());
                paste(input, words);
                attachments[0].update(other, true);
                input.setText("Different workspace draft");
            });
            await(test, () -> !attachments[0].busy(), "New workspace attachment controls did not load");
            test.runOnMainSync(() -> require("Different workspace draft".contentEquals(editor[0].getText())
                            && attachments[0].batch() == null,
                    "An in-flight paste cannot alter another workspace or attach to it"));
            require(foreign.read().isEmpty() && store.read().size() == 1,
                    "Stale paste cleanup leaves only the original workspace's previously confirmed file");
        } finally {
            test.runOnMainSync(() -> {
                if (attachments[0] != null) attachments[0].close();
                if (dialog[0] != null) dialog[0].dismiss();
            });
            store.remove(store.read());
            foreign.remove(foreign.read());
        }
    }

    private static HerReplyDraft.Target target(String run, String suffix) {
        return new HerReplyDraft.Target("paste-owner-" + suffix, "paste-device", "paste-machine-" + run,
                "", "paste-bot", "", "paste-session");
    }

    private static void paste(EditText editor, String text) {
        // The exact native clipboard content dispatch used by EditText; leave the device clipboard untouched.
        editor.performReceiveContent(new ContentInfo.Builder(ClipData.newPlainText("Fixture", text),
                ContentInfo.SOURCE_CLIPBOARD).build());
    }

    private static void await(Instrumentation test, BooleanSupplier finished, String message) {
        long end = SystemClock.uptimeMillis() + 5_000;
        boolean[] passed = new boolean[1];
        do {
            test.runOnMainSync(() -> passed[0] = finished.getAsBoolean());
            if (passed[0]) return;
            SystemClock.sleep(25);
        } while (SystemClock.uptimeMillis() < end);
        throw new AssertionError(message);
    }

    private static void click(Instrumentation test, String label) {
        await(test, () -> find(label) != null, "Missing " + label);
        test.runOnMainSync(() -> require(find(label).performClick(), "Could not press " + label));
    }

    private static View find(String label) {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int i = windows.size() - 1; i >= 0; i--) {
            View result = find(windows.get(i), label);
            if (result != null) return result;
        }
        return null;
    }

    private static View find(View view, String label) {
        if (view instanceof TextView text && label.contentEquals(text.getText()) && view.isShown()) return view;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View result = find(group.getChildAt(i), label);
            if (result != null) return result;
        }
        return null;
    }

    private static void require(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
}
