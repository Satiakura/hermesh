package ai.hermesh.android;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.LinkOption;

/** App-owned records left outside a profile already authorized for erasure by the core. */
final class WorkspaceCleanup {
    private WorkspaceCleanup() {}

    static boolean finish(Context context, String activeOwner, CodingDrafts drafts) {
        File storage = context.getNoBackupFilesDir();
        File pending = new File(storage, "core/erase-cleanup");
        if (!Files.isDirectory(pending.toPath(), LinkOption.NOFOLLOW_LINKS)) return false;
        File[] markers = pending.listFiles();
        if (markers == null) return true;
        boolean unfinished = false;
        for (File marker : markers) {
            String owner = marker.getName();
            if (!owner.matches("o_[a-z2-7]{24}") || owner.equals(activeOwner)
                    || !Files.isRegularFile(marker.toPath(), LinkOption.NOFOLLOW_LINKS)) continue;
            // Unfinished work keeps its marker and can be retried after foregrounding.
            boolean removed = drafts.eraseWorkspace(owner);
            removed &= new SessionStartRecovery(context).eraseWorkspace(owner);
            removed &= CodingDrafts.AttachmentDraft.eraseWorkspace(storage, owner);
            removed &= HerAttachmentDraft.eraseWorkspace(storage, owner);
            removed &= new StartProviderCache(context).eraseWorkspace(owner);
            removed &= new StartSessionDefaults(context).eraseWorkspace(owner);
            removed &= new SessionManualOrder(context).eraseWorkspace(owner);
            removed &= FirstOwnerGuide.clearErased(context, owner);
            SharedPreferences quotes = context.getSharedPreferences("session_quotes", Context.MODE_PRIVATE);
            SharedPreferences.Editor edit = quotes.edit();
            for (String key : quotes.getAll().keySet()) {
                if (key.startsWith(owner + "/")) edit.remove(key);
            }
            removed &= edit.commit();
            SharedPreferences newSessions = context.getSharedPreferences(StartSessionDialog.HER_CHOICES, Context.MODE_PRIVATE);
            SharedPreferences.Editor herChoices = newSessions.edit();
            for (String key : newSessions.getAll().keySet()) {
                if (key.startsWith(owner + "|")) herChoices.remove(key);
            }
            removed &= herChoices.commit();
            removed &= context.getSharedPreferences("session-library", Context.MODE_PRIVATE)
                    .edit().remove("recent." + owner).remove("nested." + owner)
                    .remove("collapsedFamilies." + owner).commit();
            unfinished |= !removed || !marker.delete();
        }
        return unfinished;
    }
}
