package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.concurrent.atomic.AtomicReference;

final class CodingAttachmentDraftCases {
    static void verify(Instrumentation test, Activity activity) throws Exception {
        File scratch = Files.createTempDirectory(activity.getNoBackupFilesDir().toPath(), "coding-attachment-test-").toFile();
        try {
            verifyStorage(scratch);
            CodingDrafts.AttachmentDraft selected = draft(scratch, "owner-a", "session-a");
            CodingDrafts.AttachmentDraft other = draft(scratch, "owner-b", "session-a");
            CodingDrafts.AttachmentDraft legacy = draft(scratch, "owner-a", "");
            CodingDrafts.AttachmentDraft newSession = draft(scratch, "owner-a",
                    StartSessionDialog.draftKey("machine-a", ""));
            CodingDrafts.AttachmentDraft otherMachine = draft(scratch, "owner-a",
                    StartSessionDialog.draftKey("machine-b", ""));
            CodingDrafts.AttachmentDraft otherProject = draft(scratch, "owner-a",
                    StartSessionDialog.draftKey("machine-a", "repo"));
            byte[] document = "keep this selected document".getBytes(StandardCharsets.UTF_8);
            save(scratch, selected, "selected.txt", document);
            save(scratch, other, "another-owner.txt", new byte[]{51});
            save(scratch, newSession, "new-session.txt", new byte[]{52});
            save(scratch, legacy, "unassigned-old-draft.txt", new byte[]{54});
            save(scratch, otherProject, "other-project.txt", new byte[]{55});
            JSONObject capabilities = new JSONObject().put("supportsFiles", true);
            AtomicReference<SessionAttachments.Batch> submitted = new AtomicReference<>();
            onMain(test, () -> {
                SessionAttachments first = attachments(activity, capabilities);
                first.bindDraft(selected);
                first.detachDraft();
                require(!first.hasItems(), "Closing a conversation only detaches its visible attachments");
                first.close();
                SessionAttachments recreated = attachments(activity, capabilities);
                recreated.bindDraft(selected);
                LinearLayout rows = new LinearLayout(activity);
                recreated.render(rows, true);
                require(text(rows, "selected.txt") != null, "A new composer restores the staged file");
                try (SessionAttachments.Batch retry = recreated.snapshot()) {
                    try {
                        retry.upload("fixture-machine", request -> { throw new IOException("fixture send failure"); });
                        throw new AssertionError("Expected the simulated failed dispatch");
                    } catch (Exception expected) {
                        require(expected instanceof IOException && selected.read().size() == 1,
                                "Failed send must leave the staged copy available");
                    }
                }
                submitted.set(recreated.snapshot());
                recreated.bindDraft(other);
                recreated.render(rows, true);
                require(text(rows, "another-owner.txt") != null && text(rows, "selected.txt") == null,
                        "Switching owner must not expose another workspace’s draft");
                recreated.bindDraft(newSession);
                recreated.render(rows, true);
                require(text(rows, "new-session.txt") != null && text(rows, "another-owner.txt") == null
                                && text(rows, "unassigned-old-draft.txt") == null,
                        "New Session must restore only its assigned draft");
                recreated.bindDraft(otherMachine);
                require(!recreated.hasItems(), "A different machine must not inherit the New Session attachments");
                recreated.bindDraft(otherProject);
                recreated.render(rows, true);
                require(text(rows, "other-project.txt") != null && text(rows, "new-session.txt") == null,
                        "Changing projects must restore only the new project's draft");
                recreated.bindDraft(newSession);
                require(recreated.hasItems(), "Returning to the original target must restore its kept draft");
                recreated.close();
            });
            save(scratch, selected, "added-after-send.txt", new byte[]{53});
            try (SessionAttachments.Batch batch = submitted.get()) {
                var references = batch.upload("fixture-machine", request -> {
                    require("fixture-machine".equals(request.optString("machineId"))
                                    && "selected.txt".equals(request.optString("name"))
                                    && Arrays.equals(document, Base64.getDecoder().decode(request.getString("data"))),
                            "Explicit Send reads the exact original file, without sending its metadata footer");
                    return new JSONObject().put("attachment", new JSONObject()
                            .put("blobSha256", SessionAttachments.hash(document)).put("sizeBytes", document.length));
                });
                require(references.length() == 1, "Only the submitted attachment is uploaded");
            }
            require(submitted.get().clearSent() && selected.read().size() == 1
                            && "added-after-send.txt".equals(selected.read().get(0).name)
                            && other.read().size() == 1 && newSession.read().size() == 1,
                    "Acknowledgement clears only the original submitted item, even after composer teardown");

            onMain(test, () -> {
                SessionAttachments restored = attachments(activity, capabilities);
                restored.bindDraft(selected);
                LinearLayout rows = new LinearLayout(activity);
                restored.render(rows, true);
                HermeshUi ui = new HermeshUi(activity);
                View remove = text(rows, ui.t("Remove", "移除"));
                require(remove != null && remove.performClick() && selected.read().isEmpty(),
                        "Removing through the attachment row removes the durable copy");
                restored.close();
            });
        } finally {
            try (var files = Files.walk(scratch.toPath())) {
                for (Path path : files.sorted(Comparator.reverseOrder()).toArray(Path[]::new)) Files.delete(path);
            }
        }
    }

    static void verifyStorage(File scratch) throws Exception {
        CodingDrafts.AttachmentDraft draft = draft(scratch, "quota-owner", "quota-target");
        require(draft(scratch, "", "session") == null, "An uninitialized owner gets no attachment draft");
        for (int i = 0; i < SessionAttachments.MAX_COUNT; i++) {
            require(save(scratch, draft, i + ".txt", new byte[]{(byte) (i + 1)}), "Unique file was not saved");
        }
        require(!save(scratch, draft, "same-content.txt", new byte[]{1}), "Duplicate content inflated the draft");
        try {
            save(scratch, draft, "one-too-many.txt", new byte[]{111});
            throw new AssertionError("Draft count limit was not enforced");
        } catch (CodingDrafts.AttachmentLimit expected) {
            require(!expected.storage, "A full draft should report its own limit");
        }
        require(draft.read().size() == SessionAttachments.MAX_COUNT && "0.txt".equals(draft.read().get(0).name),
                "Limit did not preserve the existing selected attachments and their order");

        CodingDrafts.AttachmentDraft quiet = draft(scratch, "quota-owner", "next-target");
        File reserve = new File(draft.folder(), "0000000000000000-00000000-0000-0000-0000-000000000000.draft");
        try (RandomAccessFile bytes = new RandomAccessFile(reserve, "rw")) {
            bytes.setLength(CodingDrafts.AttachmentDraft.DISK_LIMIT);
            try {
                save(scratch, quiet, "over-budget.txt", new byte[]{112});
                throw new AssertionError("Device disk limit was not enforced");
            } catch (CodingDrafts.AttachmentLimit expected) {
                require(expected.storage && quiet.read().isEmpty(), "Global disk limit must not partially save or evict files");
            }
        } finally {
            Files.deleteIfExists(reserve.toPath());
        }
        require(draft.remove(draft.read()) && draft.read().isEmpty(), "Test draft cleanup failed");
    }

    private static CodingDrafts.AttachmentDraft draft(File root, String owner, String session) {
        return CodingDrafts.AttachmentDraft.open(root, owner, session);
    }

    private static boolean save(File scratch, CodingDrafts.AttachmentDraft target, String name, byte[] raw)
            throws IOException {
        Path staged = Files.createTempFile(scratch.toPath(), "selected-", ".tmp");
        try {
            Files.write(staged, raw);
            return target.add(new SessionAttachments.Entry(staged.toFile(), name, "text/plain", raw.length,
                    SessionAttachments.hash(raw), raw.length));
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    private static SessionAttachments attachments(Activity activity, JSONObject capabilities) {
        SessionAttachments attachments = new SessionAttachments(activity, () -> {}, message -> {
            throw new AssertionError(message);
        });
        attachments.configure(capabilities);
        return attachments;
    }

    private static View text(View view, String value) {
        if (view instanceof TextView text && value.contentEquals(text.getText())) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = text(group.getChildAt(i), value);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void onMain(Instrumentation test, Runnable check) {
        AtomicReference<Throwable> error = new AtomicReference<>();
        test.runOnMainSync(() -> {
            try {
                check.run();
            } catch (Throwable failure) {
                error.set(failure);
            }
        });
        if (error.get() != null) throw new AssertionError("Coding attachment draft smoke failed", error.get());
    }

    private static void require(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }
}
