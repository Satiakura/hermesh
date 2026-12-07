package ai.hermesh.android;

import android.util.AtomicFile;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/** Private, exact-conversation draft files, also the only raw leaves the Her send bridge may read. */
final class HerAttachmentDraft {
    static final int MAX_COUNT = 8;
    static final long MIB = 1024L * 1024;
    static final long MAX_PHOTO = 10 * MIB, MAX_FILE = 25 * MIB, MAX_TOTAL = 40 * MIB;
    private static final long MAX_DISK = 128 * MIB;
    private static final long STALE_PART_MS = 24L * 60 * 60 * 1000;
    private static final String INDEX = ".draft.json";
    private static final String OWNER_PREFIX = ".owner-";

    record Item(String id, String name, String kind, long size, String sha256, int pasted) {
        boolean photo() { return "photo".equals(kind); }
        HerService.Attachment wire() { return new HerService.Attachment(id, name, kind, size, sha256); }
    }

    private final File root, folder;
    private final AtomicFile index;
    private final String ownerMarker;

    HerAttachmentDraft(File noBackup, HerReplyDraft.Target target) {
        root = root(noBackup);
        folder = new File(root, HerService.attachmentScope(target));
        index = new AtomicFile(new File(folder, INDEX));
        ownerMarker = ownerMarker(target.owner());
    }

    File file(Item item) {
        if (!validId(item.id)) throw new IllegalArgumentException("Invalid attachment");
        return new File(folder, item.id);
    }

    List<Item> read() throws IOException {
        synchronized (HerAttachmentDraft.class) {
            return readLocked();
        }
    }

    private List<Item> readLocked() throws IOException {
        File metadata = index.getBaseFile();
        if (missing(metadata)) return List.of();
        checkFolder();
        if (!regular(metadata) || metadata.length() > 32_768) throw new IOException("Invalid attachment index");
        try {
            JSONArray values = new JSONArray(new String(index.readFully(), StandardCharsets.UTF_8));
            if (values.length() > MAX_COUNT) throw new IOException("Invalid attachment count");
            List<Item> current = new ArrayList<>();
            for (int i = 0; i < values.length(); i++) {
                JSONObject row = values.getJSONObject(i);
                Item item = new Item(row.getString("id"), row.getString("name"), row.getString("kind"),
                        row.getLong("size"), row.getString("sha256"), row.optInt("pasted", 0));
                if (!validId(item.id) || !safeName(item.name).equals(item.name) || (!item.photo() && !item.kind.equals("file"))
                        || item.size <= 0 || item.size > (item.photo() ? MAX_PHOTO : MAX_FILE)
                        || !item.sha256.matches("[0-9a-f]{64}") || item.pasted < 0 || item.pasted > 0
                        && (item.pasted <= HerLongPaste.FILE_OVER || !item.name.equals(HerLongPaste.NAME)
                        || item.photo() || item.size > HerLongPaste.MAX_BYTES))
                    throw new IOException("Invalid attachment index");
                File candidate = file(item);
                if (regular(candidate) && candidate.length() == item.size) current.add(item);
            }
            markOwner();
            return List.copyOf(current);
        } catch (org.json.JSONException | IllegalArgumentException invalid) {
            throw new IOException("Invalid attachment index", invalid);
        }
    }

    void copy(InputStream in, String name, boolean photo, long declared, BooleanSupplier current) throws IOException {
        copy(in, name, photo, declared, 0, current);
    }

    Item copyPaste(byte[] bytes, int count, BooleanSupplier current) throws IOException {
        return copy(new java.io.ByteArrayInputStream(bytes), HerLongPaste.NAME, false, bytes.length, count, current);
    }

    private Item copy(InputStream in, String name, boolean photo, long declared, int pasted, BooleanSupplier current)
            throws IOException {
        if (!current.getAsBoolean()) return null;
        List<Item> existing = read();
        long available = MAX_TOTAL - existing.stream().mapToLong(Item::size).sum();
        long photoAvailable = MAX_PHOTO - existing.stream().filter(Item::photo).mapToLong(Item::size).sum();
        long limit = Math.min(photo ? photoAvailable : MAX_FILE, available);
        if (existing.size() >= MAX_COUNT || limit <= 0 || declared > limit) throw new Limit();
        synchronized (HerAttachmentDraft.class) {
            if (!current.getAsBoolean()) return null;
            ensureFolder();
            markOwner();
        }
        String id = UUID.randomUUID().toString().replace("-", "");
        File scratch = new File(folder, ".part-" + id);
        File leaf = new File(folder, id);
        try {
            int size = 0;
            byte[] header = new byte[12], chunk = new byte[32 * 1024];
            MessageDigest digest = digest();
            try (FileOutputStream out = new FileOutputStream(scratch)) {
                for (int n; (n = in.read(chunk)) != -1; ) {
                    if (!current.getAsBoolean() || Thread.currentThread().isInterrupted()) return null;
                    if (n == 0) continue;
                    if (size + n > limit) throw new Limit();
                    if (size < header.length) {
                        System.arraycopy(chunk, 0, header, size, Math.min(n, header.length - size));
                    }
                    out.write(chunk, 0, n);
                    digest.update(chunk, 0, n);
                    size += n;
                }
                out.getFD().sync();
            }
            if (size == 0) throw new IOException("Empty attachment");
            if (photo && SessionAttachments.rasterMime(header, size).isEmpty()) throw new PhotoType();
            Item item = new Item(id, safeName(name), photo ? "photo" : "file", size, hex(digest.digest()), pasted);
            synchronized (HerAttachmentDraft.class) {
                if (!current.getAsBoolean()) return null;
                checkFolder();
                if (!isOwnerMarker(new File(folder, ownerMarker))) throw new IOException("Attachment workspace changed");
                List<Item> updated = new ArrayList<>(readLocked());
                if (pasted == 0 && updated.stream().anyMatch(a -> a.pasted == 0 && a.sha256.equals(item.sha256)
                        && a.name.equals(item.name) && a.kind.equals(item.kind))) return null;
                if (updated.size() >= MAX_COUNT || size + updated.stream().mapToLong(Item::size).sum() > MAX_TOTAL
                        || photo && size + updated.stream().filter(Item::photo).mapToLong(Item::size).sum() > MAX_PHOTO
                        || size + bytesStored() > MAX_DISK) throw new Limit();
                Files.move(scratch.toPath(), leaf.toPath(), StandardCopyOption.ATOMIC_MOVE);
                updated.add(item);
                try {
                    write(updated);
                } catch (IOException failure) {
                    leaf.delete();
                    throw failure;
                }
            }
            return item;
        } finally {
            scratch.delete();
        }
    }

    String readPaste(Item item) throws IOException {
        synchronized (HerAttachmentDraft.class) {
            if (!HerLongPaste.canRestore(item) || !readLocked().contains(item)) throw new IOException("Invalid paste");
            try (DataInputStream in = new DataInputStream(Files.newInputStream(file(item).toPath(), LinkOption.NOFOLLOW_LINKS))) {
                byte[] data = new byte[(int) item.size];
                in.readFully(data);
                if (in.read() != -1 || !SessionAttachments.hash(data).equals(item.sha256))
                    throw new IOException("Changed paste");
                return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(data)).toString();
            }
        }
    }

    void remove(List<Item> sent) throws IOException {
        synchronized (HerAttachmentDraft.class) {
            List<Item> current = new ArrayList<>(readLocked());
            List<Item> removed = new ArrayList<>();
            for (Item item : sent) if (current.remove(item)) removed.add(item);
            if (removed.isEmpty()) return;
            write(current);
            for (Item item : removed) file(item).delete();
        }
    }

    private void write(List<Item> items) throws IOException {
        JSONArray payload = new JSONArray();
        for (Item item : items) {
            JSONObject row = HerService.fields("id", item.id, "name", item.name, "kind", item.kind,
                    "size", item.size, "sha256", item.sha256);
            if (item.pasted > 0) try {
                row.put("pasted", item.pasted);
            } catch (org.json.JSONException impossible) {
                throw new AssertionError(impossible);
            }
            payload.put(row);
        }
        FileOutputStream out = index.startWrite();
        try {
            out.write(payload.toString().getBytes(StandardCharsets.UTF_8));
            index.finishWrite(out);
        } catch (IOException failure) {
            index.failWrite(out);
            throw failure;
        }
    }

    private void ensureFolder() throws IOException {
        File core = root.getParentFile();
        if (!directory(core.getParentFile())) throw new IOException("Invalid attachment storage");
        for (File dir : List.of(core, root, folder)) {
            if (missing(dir)) Files.createDirectory(dir.toPath());
            if (!directory(dir)) throw new IOException("Invalid attachment root");
        }
    }

    private void checkFolder() throws IOException {
        if (!directory(root.getParentFile().getParentFile()) || !directory(root.getParentFile())
                || !directory(root) || !directory(folder)) throw new IOException("Invalid attachment root");
    }

    private void markOwner() throws IOException {
        File[] markers = folder.listFiles((dir, name) -> name.startsWith(OWNER_PREFIX));
        if (markers == null || markers.length > 1 || markers.length == 1
                && (!ownerMarker.equals(markers[0].getName()) || !isOwnerMarker(markers[0]))) {
            throw new IOException("Invalid attachment owner");
        }
        if (markers.length == 0) Files.createFile(new File(folder, ownerMarker).toPath());
    }

    /** Only a trusted scope can mark an old draft; globally unmarked stages remain unattributed. */
    static boolean eraseWorkspace(File noBackup, String owner) {
        if (owner == null || !owner.matches("o_[a-z2-7]{24}")) return false;
        synchronized (HerAttachmentDraft.class) {
            File root = root(noBackup), core = root.getParentFile();
            if (!directory(noBackup)) return false;
            if (missing(core)) return true;
            if (!directory(core)) return false;
            if (missing(root)) return true;
            if (!directory(root)) return false;
            File[] folders = root.listFiles();
            if (folders == null) return false;
            String markerName = ownerMarker(owner);
            boolean complete = true;
            for (File folder : folders) {
                if (!scopeFolder(folder)) continue;
                File marker = new File(folder, markerName);
                if (missing(marker)) continue;
                complete &= eraseFolder(folder, marker);
            }
            return complete;
        }
    }

    private static boolean eraseFolder(File folder, File marker) {
        if (!isOwnerMarker(marker)) return false;
        File[] children = folder.listFiles();
        if (children == null) return false;
        for (File child : children) {
            String name = child.getName();
            if (!regular(child) || !child.equals(marker) && !validId(name) && !partName(name)
                    && !INDEX.equals(name) && !(INDEX + ".new").equals(name) && !(INDEX + ".bak").equals(name)) return false;
        }
        try {
            for (File child : children) if (!child.equals(marker)) Files.deleteIfExists(child.toPath());
            Files.deleteIfExists(marker.toPath());
            Files.deleteIfExists(folder.toPath());
            return true;
        } catch (IOException | SecurityException unavailable) {
            return false;
        }
    }

    private long bytesStored() throws IOException {
        long bytes = 0;
        File[] folders = root.listFiles();
        if (folders == null) throw new IOException("Cannot read attachment sizes");
        for (File dir : folders) {
            if (!scopeFolder(dir)) continue;
            File[] leaves = dir.listFiles();
            if (leaves == null) throw new IOException("Cannot read attachment sizes");
            for (File leaf : leaves) {
                if (!regular(leaf)) continue;
                String name = leaf.getName();
                if (validId(name)) bytes += leaf.length();
                if (partName(name) && System.currentTimeMillis() - leaf.lastModified() > STALE_PART_MS) leaf.delete();
            }
        }
        return bytes;
    }

    private static boolean regular(File file) {
        return Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS);
    }

    private static File root(File storage) { return new File(new File(storage, "core"), "her-send-staged"); }
    private static String ownerMarker(String owner) {
        return OWNER_PREFIX + SessionAttachments.hash(owner.getBytes(StandardCharsets.UTF_8));
    }
    private static boolean isOwnerMarker(File file) { return regular(file) && file.length() == 0; }
    private static boolean directory(File file) { return Files.isDirectory(file.toPath(), LinkOption.NOFOLLOW_LINKS); }
    private static boolean missing(File file) { return Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS); }
    private static boolean scopeFolder(File file) { return file.getName().matches("[0-9a-f]{64}") && directory(file); }
    private static boolean partName(String name) { return name.startsWith(".part-") && validId(name.substring(6)); }
    private static boolean validId(String id) { return id.matches("[0-9a-f]{32}"); }

    static String safeName(String name) {
        String safe = name == null ? "" : name.replaceAll("[<>:\"/\\\\|?*\\p{Zl}\\p{Zp}]", "_");
        safe = HerReplyDraft.clean(SessionAttachments.safeName(safe)).replaceAll("[.\\p{Z}\\s]+$", "");
        return safe.isEmpty() ? "attachment" : safe;
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) out.append(Character.forDigit((value & 0xff) >>> 4, 16))
                .append(Character.forDigit(value & 0xf, 16));
        return out.toString();
    }

    static final class Limit extends IOException {}
    static final class PhotoType extends IOException {}
}
