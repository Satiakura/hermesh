package ai.hermesh.android;

import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/** Unsent coding drafts for New Session and existing sessions, isolated by workspace. */
final class CodingDrafts {
    private static final String STORAGE = "drafts";
    private static final int LIMIT = 50;
    private final SharedPreferences preferences;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable save = this::flush;
    private final Map<Target, String> entries = new LinkedHashMap<>();
    private boolean dirty;

    enum Replacement { UNCHANGED, MOVED, CONFLICT, BUSY, FAILED }

    private record Target(String owner, String session) {}

    CodingDrafts(SharedPreferences preferences) {
        this.preferences = preferences;
        try {
            JSONArray stored = new JSONArray(preferences.getString(STORAGE, "[]"));
            for (int i = Math.max(0, stored.length() - LIMIT); i < stored.length(); i++) {
                JSONObject row = stored.optJSONObject(i);
                if (row == null) continue;
                String owner = row.optString("owner");
                String text = row.optString("text");
                if (!owner.isEmpty() && !text.isBlank()) {
                    entries.put(new Target(owner, row.optString("session")), text);
                }
            }
        } catch (JSONException ignored) {
            // Recover from a malformed local draft record without affecting other workspace data.
        }
    }

    String get(String owner, String session) {
        return entries.getOrDefault(new Target(owner, session), "");
    }

    void put(String owner, String session, String text) {
        if (owner.isEmpty()) return;
        Target target = new Target(owner, session);
        String next = text.isBlank() ? "" : text;
        if (next.equals(entries.getOrDefault(target, ""))) return;
        entries.remove(target);
        if (!next.isEmpty()) entries.put(target, next);
        while (entries.size() > LIMIT) entries.remove(entries.keySet().iterator().next());
        dirty = true;
        main.removeCallbacks(save);
        main.postDelayed(save, 260);
    }

    boolean canSeedDraft(String owner, String session) {
        return !owner.isEmpty() && !session.isEmpty() && entries.size() < LIMIT
                && !entries.containsKey(new Target(owner, session));
    }

    boolean seedForkDraft(String owner, String session, String text) {
        if (text.isBlank() || !canSeedDraft(owner, session)) return false;
        put(owner, session, text);
        flush();
        return true;
    }

    void clearSent(String owner, String session, String submitted) {
        if (get(owner, session).equals(submitted)) put(owner, session, "");
    }

    boolean eraseWorkspace(String owner) {
        dirty |= entries.keySet().removeIf(target -> owner.equals(target.owner));
        if (!dirty) return true;
        boolean saved = preferences.edit().putString(STORAGE, encode(entries)).commit();
        if (saved) {
            dirty = false;
            main.removeCallbacks(save);
        }
        return saved;
    }

    Replacement followReplacement(String owner, String previousId, String realId) {
        if (!validReplacement(owner, previousId, realId)) return Replacement.UNCHANGED;
        Target previous = new Target(owner, previousId);
        Target real = new Target(owner, realId);
        String text = entries.get(previous);
        if (text == null) return Replacement.UNCHANGED;
        if (entries.containsKey(real)) return Replacement.CONFLICT;

        Map<Target, String> moved = new LinkedHashMap<>();
        entries.forEach((key, value) -> moved.put(previous.equals(key) ? real : key, value));
        // Persist both sides together: a process restart must not restore only the old key.
        if (!preferences.edit().putString(STORAGE, encode(moved)).commit()) {
            preferences.edit().putString(STORAGE, encode(entries)).apply();
            return Replacement.FAILED;
        }
        entries.clear();
        entries.putAll(moved);
        dirty = false;
        main.removeCallbacks(save);
        return Replacement.MOVED;
    }

    static boolean validReplacement(String owner, String previousId, String realId) {
        return owner != null && !owner.isBlank() && previousId != null && !previousId.isBlank()
                && realId != null && !realId.isBlank() && !previousId.equals(realId);
    }

    void flush() {
        main.removeCallbacks(save);
        if (!dirty) return;
        preferences.edit().putString(STORAGE, encode(entries)).apply();
        dirty = false;
    }

    private static String encode(Map<Target, String> values) {
        JSONArray stored = new JSONArray();
        values.forEach((key, text) -> stored.put(new JSONObject(Map.of(
                "owner", key.owner, "session", key.session, "text", text))));
        return stored.toString();
    }

    /** A private file per attachment: document bytes, an indexed metadata footer, and its length. */
    record AttachmentDraft(File root, File folder, String owner) {
        static final long DISK_LIMIT = 128L * 1024 * 1024;
        private static final int FOOTER_LIMIT = 4096;
        private static final Pattern FILE = Pattern.compile("[0-9a-f]{16}-[0-9a-f-]{36}\\.draft");
        private static final Pattern FOLDER = Pattern.compile("[0-9a-f]{64}");
        private static final Map<AttachmentDraft, Integer> WRITING = new LinkedHashMap<>();

        static AttachmentDraft open(File noBackup, String owner, String session) {
            if (owner.isEmpty()) return null;
            File root = new File(noBackup, "coding-attachment-drafts");
            String key = SessionAttachments.hash((owner.length() + ":" + owner + session)
                    .getBytes(StandardCharsets.UTF_8));
            return new AttachmentDraft(root, new File(root, key), owner);
        }

        boolean hasFiles() {
            synchronized (AttachmentDraft.class) {
                boolean present = files(folder).length != 0;
                if (present) markOwnerIfPossible();
                return present;
            }
        }

        void beginStaging() {
            synchronized (AttachmentDraft.class) {
                WRITING.merge(this, 1, Integer::sum);
            }
        }

        void endStaging() {
            synchronized (AttachmentDraft.class) {
                WRITING.computeIfPresent(this, (key, count) -> count == 1 ? null : count - 1);
            }
        }

        static Replacement followReplacement(File noBackup, String owner, String previousId, String realId) {
            if (!validReplacement(owner, previousId, realId)) return Replacement.UNCHANGED;
            AttachmentDraft previous = open(noBackup, owner, previousId);
            AttachmentDraft real = open(noBackup, owner, realId);
            synchronized (AttachmentDraft.class) {
                if (WRITING.containsKey(previous) || WRITING.containsKey(real)) return Replacement.BUSY;
                var source = previous.folder.toPath();
                var target = real.folder.toPath();
                try {
                    if (Files.notExists(source, LinkOption.NOFOLLOW_LINKS)) return Replacement.UNCHANGED;
                    if (!Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) return Replacement.FAILED;
                    String[] from = previous.folder.list();
                    if (from == null) return Replacement.FAILED;
                    if (from.length == 0 || (from.length == 1 && from[0].equals(previous.ownerMarker().getName()))) {
                        return Replacement.UNCHANGED;
                    }
                    if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                        if (!Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) return Replacement.FAILED;
                        String[] to = real.folder.list();
                        if (to == null) return Replacement.FAILED;
                        if (to.length == 1 && to[0].equals(real.ownerMarker().getName())) {
                            Files.delete(real.ownerMarker().toPath());
                        } else if (to.length != 0) return Replacement.CONFLICT;
                        Files.delete(target);
                    }
                    // All records live in this owner/session directory; move them as a unit.
                    Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
                    return Replacement.MOVED;
                } catch (IOException | SecurityException unavailable) {
                    return Replacement.FAILED;
                }
            }
        }

        List<SessionAttachments.Entry> read() {
            synchronized (AttachmentDraft.class) {
                return readLocked();
            }
        }

        private List<SessionAttachments.Entry> readLocked() {
            List<SessionAttachments.Entry> entries = new ArrayList<>();
            File[] files = files(folder);
            if (files.length != 0) markOwnerIfPossible();
            Arrays.sort(files, Comparator.comparing(File::getName));
            for (File file : files) {
                if (entries.size() == SessionAttachments.MAX_COUNT) break;
                SessionAttachments.Entry entry = metadata(file);
                if (entry != null) entries.add(entry);
            }
            return entries;
        }

        boolean add(SessionAttachments.Entry staged) throws IOException {
            synchronized (AttachmentDraft.class) {
                List<SessionAttachments.Entry> entries = readLocked();
                for (SessionAttachments.Entry entry : entries) {
                    if (entry.digest.equals(staged.digest)) return false;
                }
                if (files(folder).length >= SessionAttachments.MAX_COUNT
                        || entries.stream().mapToLong(entry -> entry.bytes).sum() + staged.bytes > SessionAttachments.MAX_TOTAL) {
                    throw new AttachmentLimit(false);
                }
                byte[] footer = new JSONObject(Map.of("name", staged.name, "mime", staged.mime,
                        "bytes", staged.bytes, "sha256", staged.digest)).toString().getBytes(StandardCharsets.UTF_8);
                if (footer.length > FOOTER_LIMIT || staged.bytes <= 0 || staged.bytes > SessionAttachments.MAX_FILE
                        || staged.file.length() != staged.bytes) throw new IOException("Invalid attachment");
                long size = staged.bytes + footer.length + 4L;
                long used = 0;
                int drafts = 0;
                if (root.isDirectory()) {
                    File[] folders = root.listFiles(file -> file.isDirectory() && FOLDER.matcher(file.getName()).matches());
                    if (folders == null) throw new IOException("Could not read attachment drafts");
                    for (File candidate : folders) {
                        File[] stored = files(candidate);
                        if (stored.length != 0) drafts++;
                        for (File file : stored) used += file.length();
                    }
                }
                if (used + size > DISK_LIMIT || (entries.isEmpty() && drafts >= LIMIT)) {
                    throw new AttachmentLimit(true);
                }
                if (!folder.isDirectory() && !folder.mkdirs()) throw new IOException("Could not save attachment draft");
                markOwner();
                long order = System.currentTimeMillis();
                if (!entries.isEmpty()) {
                    String last = entries.get(entries.size() - 1).file.getName();
                    order = Math.max(order, Long.parseUnsignedLong(last.substring(0, 16), 16) + 1);
                }
                File saved = new File(folder, String.format(Locale.ROOT, "%016x-%s.draft", order, UUID.randomUUID()));
                try (RandomAccessFile file = new RandomAccessFile(staged.file, "rw")) {
                    file.seek(staged.bytes);
                    file.write(footer);
                    file.writeInt(footer.length);
                    file.getFD().sync();
                }
                Files.move(staged.file.toPath(), saved.toPath(), StandardCopyOption.ATOMIC_MOVE);
                return true;
            }
        }

        boolean remove(List<SessionAttachments.Entry> entries) {
            synchronized (AttachmentDraft.class) {
                boolean removed = true;
                for (SessionAttachments.Entry entry : entries) {
                    File file = entry.file;
                    if (folder.equals(file.getParentFile()) && FILE.matcher(file.getName()).matches()
                            && file.exists() && !file.delete()) removed = false;
                }
                if (files(folder).length == 0) {
                    ownerMarker().delete();
                    folder.delete();
                }
                return removed;
            }
        }

        static boolean eraseWorkspace(File noBackup, String owner) {
            synchronized (AttachmentDraft.class) {
                if (WRITING.keySet().stream().anyMatch(draft -> draft.owner.equals(owner))) return false;
                File root = new File(noBackup, "coding-attachment-drafts");
                if (!root.exists()) return true;
                File[] buckets = root.listFiles();
                if (buckets == null) return false;
                boolean complete = true;
                for (File bucket : buckets) {
                    if (!FOLDER.matcher(bucket.getName()).matches()
                            || !Files.isDirectory(bucket.toPath(), LinkOption.NOFOLLOW_LINKS)) continue;
                    AttachmentDraft draft = new AttachmentDraft(root, bucket, owner);
                    File marker = draft.ownerMarker();
                    if (!Files.isRegularFile(marker.toPath(), LinkOption.NOFOLLOW_LINKS)) continue;
                    boolean removed = true;
                    for (File file : files(bucket)) removed &= file.delete();
                    if (removed) {
                        removed = marker.delete();
                        if (removed) bucket.delete();
                    }
                    complete &= removed;
                }
                return complete;
            }
        }

        private File ownerMarker() {
            return new File(folder, ".owner-" + SessionAttachments.hash(owner.getBytes(StandardCharsets.UTF_8)));
        }

        private void markOwner() throws IOException {
            File marker = ownerMarker();
            if (!marker.isFile() && !marker.createNewFile() && !marker.isFile()) {
                throw new IOException("Could not identify the draft workspace");
            }
        }

        private void markOwnerIfPossible() {
            try {
                markOwner();
            } catch (IOException ignored) {
                // Legacy records remain readable if the ownership marker cannot be written yet.
            }
        }

        private static File[] files(File folder) {
            File[] files = folder.listFiles(file -> file.isFile() && FILE.matcher(file.getName()).matches());
            return files == null ? new File[0] : files;
        }

        private static SessionAttachments.Entry metadata(File item) {
            try (RandomAccessFile file = new RandomAccessFile(item, "r")) {
                long size = file.length();
                if (size < 6 || size > SessionAttachments.MAX_FILE + FOOTER_LIMIT + 4L) return null;
                file.seek(size - 4);
                int footer = file.readInt();
                long bytes = size - 4 - footer;
                if (footer <= 0 || footer > FOOTER_LIMIT || bytes <= 0 || bytes > SessionAttachments.MAX_FILE) return null;
                byte[] raw = new byte[footer];
                file.seek(bytes);
                file.readFully(raw);
                JSONObject data = new JSONObject(new String(raw, StandardCharsets.UTF_8));
                String name = data.getString("name");
                String mime = data.getString("mime");
                String digest = data.getString("sha256");
                if (data.getInt("bytes") != bytes || !name.equals(SessionAttachments.safeName(name))
                        || !SessionAttachments.validMime(mime) || !digest.matches("[0-9a-f]{64}")) return null;
                return new SessionAttachments.Entry(item, name, mime, (int) bytes, digest, size);
            } catch (IOException | JSONException invalid) {
                return null;
            }
        }
    }

    static final class AttachmentLimit extends IOException {
        final boolean storage;
        AttachmentLimit(boolean storage) { this.storage = storage; }
    }
}
