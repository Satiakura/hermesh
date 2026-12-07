package ai.hermesh.android;

import static ai.hermesh.android.CodingDrafts.Replacement.*;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

final class DraftReplacementCases {
    private static final String OWNER = "o_abcdefghijklmnopqrstuvwx";
    private static final String OTHER = "o_bcdefghijklmnopqrstuvwxy";
    private static final String PROVISIONAL = "s_01hvpg6vdskmkg2w7c9pz6xkqr";
    private static final String REAL = "s_abcdefgh_01hvpg6vdskmkg2w7c9pz6xkqr";

    static void verify(Context context) throws Exception {
        String name = "coding_replacement_fixture_" + UUID.randomUUID();
        SharedPreferences prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE);
        CodingDrafts drafts = new CodingDrafts(prefs);
        File scratch = Files.createTempDirectory(context.getNoBackupFilesDir().toPath(), "coding-replacement-").toFile();
        try {
            drafts.put(OWNER, PROVISIONAL, " unsubmitted\ntext ");
            drafts.put(OWNER, "", "new session");
            drafts.put(OTHER, PROVISIONAL, "other workspace");
            require(drafts.followReplacement(OWNER, "", REAL) == UNCHANGED
                            && drafts.followReplacement(OTHER, PROVISIONAL, PROVISIONAL) == UNCHANGED,
                    "The New Session slot and identity replacements must be untouched");
            require(drafts.followReplacement(OWNER, PROVISIONAL, REAL) == MOVED
                            && drafts.followReplacement(OWNER, PROVISIONAL, REAL) == UNCHANGED,
                    "An empty destination must accept the draft exactly once");
            CodingDrafts restored = new CodingDrafts(prefs);
            require(" unsubmitted\ntext ".equals(restored.get(OWNER, REAL))
                            && restored.get(OWNER, PROVISIONAL).isEmpty()
                            && "other workspace".equals(restored.get(OTHER, PROVISIONAL))
                            && "new session".equals(restored.get(OWNER, "")),
                    "Restart restores the exact text at the official ID without touching other drafts");
            drafts.put(OWNER, PROVISIONAL, "another unsubmitted draft");
            require(drafts.followReplacement(OWNER, PROVISIONAL, REAL) == CONFLICT,
                    "An occupied text draft must be reported as a conflict");
            drafts.flush();
            restored = new CodingDrafts(prefs);
            require("another unsubmitted draft".equals(restored.get(OWNER, PROVISIONAL))
                            && " unsubmitted\ntext ".equals(restored.get(OWNER, REAL)),
                    "Both conflicting text drafts must remain recoverable");
            verifyStorage(scratch);
        } finally {
            drafts.flush();
            prefs.edit().clear().commit();
            context.deleteSharedPreferences(name);
            try (var files = Files.walk(scratch.toPath())) {
                for (Path path : files.sorted(Comparator.reverseOrder()).toArray(Path[]::new)) Files.delete(path);
            }
        }
    }

    static void verifyStorage(File scratch) throws Exception {
        CodingDrafts.AttachmentDraft first = draft(scratch, OWNER, PROVISIONAL);
        CodingDrafts.AttachmentDraft official = draft(scratch, OWNER, REAL);
        CodingDrafts.AttachmentDraft another = draft(scratch, OTHER, PROVISIONAL);
        CodingDrafts.AttachmentDraft newSession = draft(scratch, OWNER, "");
        save(scratch, first, "first.txt", "first attachment");
        save(scratch, first, "second.txt", "second attachment");
        save(scratch, another, "other.txt", "other owner");
        save(scratch, newSession, "new.txt", "new composer");
        List<String> files = names(first);
        require(follow(scratch, OWNER, "", REAL) == UNCHANGED && follow(scratch, OWNER, REAL, REAL) == UNCHANGED,
                "New Session and the existing canonical ID cannot be mistaken for a provisional ID");
        first.beginStaging();
        first.beginStaging();
        require(follow(scratch, OWNER, PROVISIONAL, REAL) == BUSY && names(first).equals(files),
                "Migrating must wait for the earlier picker to finish");
        first.endStaging();
        require(follow(scratch, OWNER, PROVISIONAL, REAL) == BUSY, "Other active copies must also finish");
        first.endStaging();
        official.beginStaging();
        require(follow(scratch, OWNER, PROVISIONAL, REAL) == BUSY, "The destination picker must also finish");
        official.endStaging();

        require(follow(scratch, OWNER, PROVISIONAL, REAL) == MOVED && first.read().isEmpty()
                        && names(official).equals(files)
                        && names(another).equals(List.of("other.txt")) && names(newSession).equals(List.of("new.txt"))
                        && follow(scratch, OWNER, PROVISIONAL, REAL) == UNCHANGED,
                "Moving files preserves order and isolation and is safe to repeat");
        SessionAttachments.Entry moved = official.read().get(0);
        byte[] bytes = Files.readAllBytes(moved.file.toPath());
        require("first attachment".equals(new String(bytes, 0, moved.bytes, StandardCharsets.UTF_8)),
                "Official draft must have the original uploadable bytes");

        save(scratch, first, "conflict.txt", "still pending");
        require(follow(scratch, OWNER, PROVISIONAL, REAL) == CONFLICT
                        && names(first).equals(List.of("conflict.txt")) && names(official).equals(files),
                "An occupied attachment draft must preserve both sets rather than merging or replacing them");
        require(official.remove(official.read()), "The destination draft must be removable by the user");
        Files.write(official.folder().toPath(), new byte[]{1});
        require(follow(scratch, OWNER, PROVISIONAL, REAL) == FAILED && names(first).equals(List.of("conflict.txt")),
                "A local storage failure must leave the original attachment draft intact");
    }

    private static CodingDrafts.Replacement follow(File root, String owner, String previous, String real) {
        return CodingDrafts.AttachmentDraft.followReplacement(root, owner, previous, real);
    }

    private static CodingDrafts.AttachmentDraft draft(File root, String owner, String session) {
        return CodingDrafts.AttachmentDraft.open(root, owner, session);
    }

    private static List<String> names(CodingDrafts.AttachmentDraft draft) {
        return draft.read().stream().map(entry -> entry.name).collect(java.util.stream.Collectors.toList());
    }

    private static void save(File root, CodingDrafts.AttachmentDraft draft, String name, String text)
            throws IOException {
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        Path temp = Files.createTempFile(root.toPath(), "selected-", ".tmp");
        try {
            Files.write(temp, data);
            require(draft.add(new SessionAttachments.Entry(temp.toFile(), name, "text/plain", data.length,
                    SessionAttachments.hash(data), data.length)), "Could not stage the fixture attachment");
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static void require(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
}
