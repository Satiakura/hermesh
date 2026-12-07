package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ContextWrapper;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

final class WorkspaceCleanupInstrumentation {
    static void run(Instrumentation test, Activity activity) throws Exception {
        File scratch = Files.createTempDirectory(activity.getNoBackupFilesDir().toPath(), "fixture-erase-").toFile();
        ContextWrapper isolated = new ContextWrapper(activity) {
            @Override public File getNoBackupFilesDir() { return scratch; }
            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                return super.getSharedPreferences(scratch.getName() + name, mode);
            }
        };
        String erased = "o_aaaaaaaaaaaaaaaaaaaaaaaa";
        String other = "o_bbbbbbbbbbbbbbbbbbbbbbbb";
        String device = "cccccccccccccccccccccccccc" + "cccccccccccccccccccccccccc";
        try {
            var drafts = new CodingDrafts(isolated.getSharedPreferences("coding_drafts", 0));
            var starts = new SessionStartRecovery(isolated);
            var target = attachment(scratch, erased);
            var keep = attachment(scratch, other);
            var quotes = isolated.getSharedPreferences("session_quotes", 0);
            quotes.edit().putString(erased + "/session", "erase quote").putString(other + "/session", "keep quote").commit();
            var guide = isolated.getSharedPreferences(FirstOwnerGuide.PREFERENCES, 0);
            String erasedKey = erased + "." + device, otherKey = other + "." + device;
            guide.edit().putString(erasedKey, "later:").putString(otherKey, "new:").commit();
            String machine = "m_dddddddddddddddddddddddd";
            var herChoices = isolated.getSharedPreferences(StartSessionDialog.HER_CHOICES, 0);
            String erasedHer = erased + "|" + device + "|her-model|" + machine;
            String keptHer = other + "|" + device + "|her-model|" + machine;
            herChoices.edit().putString(erasedHer, "fixture/erased").putString(keptHer, "fixture/kept").commit();
            var catalog = new StartProviderCache(isolated);
            JSONObject her = HerService.fields("providers", new JSONArray().put(
                    HerService.fields("instanceId", "her", "driver", "her", "enabled", true, "installed", true,
                            "authenticated", true)));
            catalog.saveHer(erased, device, machine, her);
            catalog.saveHer(other, device, machine, her);
            JSONObject request = new JSONObject().put("commandId", "fixture").put("machineId", machine)
                    .put("projectId", "scratch");
            starts.record(erased, device, request);
            starts.record(other, device, request);
            File marker = new File(scratch, "core/erase-cleanup/" + erased);
            Files.createDirectories(marker.toPath().getParent());
            Files.createFile(marker.toPath());
            AtomicReference<Throwable> failure = new AtomicReference<>();
            test.runOnMainSync(() -> {
                try {
                    drafts.put(erased, "session", "erase draft");
                    drafts.put(other, "session", "keep draft");
                    require(!WorkspaceCleanup.finish(isolated, erased, drafts) && marker.isFile()
                            && target.hasFiles() && guide.contains(erasedKey), "Active workspace was cleaned before core switched away");
                    target.beginStaging();
                    try {
                        require(WorkspaceCleanup.finish(isolated, other, drafts) && marker.isFile()
                                && target.hasFiles(), "An in-flight attachment write lost its cleanup marker");
                    } finally {
                        target.endStaging();
                    }
                    require(!WorkspaceCleanup.finish(isolated, other, drafts) && !marker.exists(),
                            "Completed cleanup did not retire its marker");
                    var reopened = new CodingDrafts(isolated.getSharedPreferences("coding_drafts", 0));
                    require(!target.hasFiles() && starts.load(erased, device) == null
                            && reopened.get(erased, "session").isEmpty() && !quotes.contains(erased + "/session")
                            && !guide.contains(erasedKey) && !herChoices.contains(erasedHer)
                            && catalog.loadHer(erased, device, machine) == null,
                            "An app-owned record of the erased workspace survived");
                    require(keep.hasFiles() && starts.load(other, device) != null
                            && "keep draft".equals(reopened.get(other, "session")) && quotes.contains(other + "/session")
                            && "new:".equals(guide.getString(otherKey, ""))
                            && "fixture/kept".equals(herChoices.getString(keptHer, ""))
                            && HerStartTargets.provider(catalog.loadHer(other, device, machine)) != null,
                            "Cleanup changed another workspace's records");
                } catch (Throwable problem) {
                    failure.set(problem);
                }
            });
            if (failure.get() != null) throw new AssertionError("Workspace cleanup fixture failed", failure.get());
        } finally {
            for (String prefs : new String[]{"coding_drafts", "session_quotes", "session-library", "coding-start-catalogs",
                    StartSessionDialog.HER_CHOICES, FirstOwnerGuide.PREFERENCES}) {
                activity.deleteSharedPreferences(scratch.getName() + prefs);
            }
            try (var files = Files.walk(scratch.toPath())) {
                for (Path file : files.sorted(Comparator.reverseOrder()).collect(Collectors.toList())) {
                    Files.deleteIfExists(file);
                }
            }
        }
    }

    private static CodingDrafts.AttachmentDraft attachment(File scratch, String owner) throws IOException {
        var draft = CodingDrafts.AttachmentDraft.open(scratch, owner, "session");
        byte[] bytes = {42};
        File staged = File.createTempFile("fixture-", ".txt", scratch);
        Files.write(staged.toPath(), bytes);
        require(draft.add(new SessionAttachments.Entry(staged, "draft.txt", "text/plain", bytes.length,
                SessionAttachments.hash(bytes), bytes.length)), "Could not stage isolated draft");
        return draft;
    }

    private static void require(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }
}
