package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.widget.LinearLayout;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import org.json.JSONObject;

import static ai.hermesh.android.HermeshUi.*;

/** Selects and stages one skill archive, then requests installation only after review. */
final class HerSkillArchive {
    interface Picker { void launch(Intent intent); }
    interface Prepare { void prepare(String id, String extension, HerService.SettingsResult completion); }
    interface Commit { void commit(String token, String decision, HerService.SettingsResult completion); }
    interface Finished { void reload(String name, String ref, boolean acknowledged); }
    private record Stage(Path path, String id, String extension) {}
    private record Review(String token, String name, String description, String target, String decision) {}
    private static final long MAX_BYTES = 50L * 1024 * 1024;
    private static final long STALE_MS = 3_600_000;
    private static final Executor STAGING = Executors.newSingleThreadExecutor();
    private final Activity activity;
    private final HermeshUi ui;
    private final String machine;
    private final Path directory;
    private final Picker picker;
    private final Prepare prepare;
    private final Commit commit;
    private final Runnable changed;
    private final Finished finished;
    private volatile int generation;
    private boolean picking, busy;
    private String status = "";
    private AlertDialog confirmation;

    HerSkillArchive(Activity activity, HermeshUi ui, String machine, Path directory, Picker picker, Prepare prepare,
                    Commit commit, Runnable changed, Finished finished) {
        this.activity = activity;
        this.ui = ui;
        this.machine = machine;
        this.directory = directory;
        this.picker = picker;
        this.prepare = prepare;
        this.commit = commit;
        this.changed = changed;
        this.finished = finished;
    }

    static Path directory(Activity activity) { return activity.getNoBackupFilesDir().toPath().resolve("core/her-skill-archives"); }

    boolean busy() { return picking || busy || confirmation != null; }
    boolean pickerPending() { return picking; }
    String status() { return status; }

    void choose() {
        if (busy()) return;
        picking = true;
        status = "";
        try {
            picker.launch(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        } catch (RuntimeException unavailable) {
            picking = false;
            status = t("Could not open the file picker.", "无法打开文件选择器。");
        }
        changed.run();
    }

    void selected(Uri uri) {
        if (!picking) return;
        picking = false;
        if (uri == null) {
            changed.run();
            return;
        }
        busy = true;
        status = t("Checking the skill archive…", "正在检查技能压缩包…");
        int ticket = ++generation;
        changed.run();
        STAGING.execute(() -> {
            Stage staged = null;
            try {
                staged = stage(activity.getContentResolver(), uri, directory, () -> ticket == generation);
            } catch (IOException | RuntimeException ignored) {
                // Errors from a document provider may include private provider paths.
            }
            Stage result = staged;
            activity.runOnUiThread(() -> preparedFile(ticket, result));
        });
    }

    void invalidate() {
        ++generation;
        picking = busy = false;
        status = "";
        AlertDialog asked = confirmation;
        confirmation = null;
        if (asked != null) asked.dismiss();
    }

    void background() {
        if (picking || !busy()) return;
        invalidate();
        changed.run();
    }

    private void preparedFile(int ticket, Stage stage) {
        if (ticket != generation) {
            if (stage != null) discard(stage.path);
            return;
        }
        if (stage == null) {
            busy = false;
            status = t("Choose a readable .zip or .skill archive no larger than 50 MB.",
                    "请选择能读取且不超过 50 MB 的 .zip 或 .skill 压缩包。");
            changed.run();
            return;
        }
        prepare.prepare(stage.id, stage.extension, (reply, error) -> {
            discard(stage.path);
            if (ticket != generation) return;
            busy = false;
            status = "";
            Review review = error == null ? review(reply) : null;
            if (review == null) {
                status = t("Her could not check this skill archive. Choose the archive again to start over.",
                        "Her 无法检查此技能压缩包。请重新选择压缩包后再试。");
            } else confirm(ticket, review);
            changed.run();
        });
    }

    private void confirm(int ticket, Review review) {
        boolean replacing = "replace".equals(review.decision);
        LinearLayout details = ui.column();
        ui.pad(details, 24, 10, 24, 12);
        line(details, review.name, INK);
        if (!review.description.isEmpty()) line(details, review.description, MUTED);
        line(details, t("Computer: ", "电脑：") + machine, MUTED);
        line(details, t("Folder: ", "文件夹：") + review.target, MUTED);
        line(details, replacing ? t("A skill already uses this folder. Replace keeps the old skill in the computer’s Trash or Her’s recovery folder.",
                "此文件夹已有技能。替换会将原技能保留在电脑的回收站或 Her 的恢复目录中。")
                : t("Add this skill so it can be used in new conversations.", "添加此技能，让新对话可以使用它。"), INK);
        AlertDialog asked = new AlertDialog.Builder(activity)
                .setTitle(replacing ? t("Replace skill?", "替换技能？") : t("Add skill?", "添加技能？"))
                .setView(ui.scroll(details)).setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(replacing ? t("Replace", "替换") : t("Add", "添加"), (dialog, which) -> {
                    if (ticket == generation && confirmation == dialog && !busy) submit(review);
                }).create();
        confirmation = asked;
        asked.setOnDismissListener(ignored -> {
            if (confirmation == asked) {
                confirmation = null;
                changed.run();
            }
        });
        asked.show();
        if (replacing) asked.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(ui.color(RED));
    }

    private void submit(Review review) {
        confirmation = null;
        busy = true;
        status = t("Installing the skill…", "正在安装技能…");
        int ticket = ++generation;
        changed.run();
        commit.commit(review.token, review.decision, (reply, error) -> {
            if (ticket != generation) return;
            busy = false;
            status = "";
            boolean acknowledged = error == null && reply != null && review.token.equals(reply.opt("token"))
                    && review.name.equals(reply.opt("name")) && Boolean.TRUE.equals(reply.opt("installed"));
            String ref = acknowledged ? plain(reply, "ref", 64, false) : "";
            finished.reload(review.name, ref.matches("[0-9a-f]{64}") ? ref : "", acknowledged);
        });
    }

    private void line(LinearLayout details, String value, int color) {
        var text = ui.text(value, 14, color, false);
        ui.pad(text, 0, 3, 0, 7);
        ui.add(details, text, MATCH, WRAP);
    }

    private static Review review(JSONObject reply) {
        if (reply == null) return null;
        String token = plain(reply, "token", 64, false), name = plain(reply, "name", 180, false),
                description = plain(reply, "description", 4096, true), target = plain(reply, "target", 240, false),
                decision = plain(reply, "decision", 7, false);
        String prefix = "~/.her/skills/";
        String folder = target.startsWith(prefix) ? target.substring(prefix.length()) : "";
        if (!token.matches("[0-9a-f]{64}") || name.isBlank() || folder.startsWith(".")
                || folder.getBytes(StandardCharsets.UTF_8).length > 64 || !folder.matches("[\\p{L}\\p{N}_.-]+")
                || !("add".equals(decision) || "replace".equals(decision))) return null;
        return new Review(token, name, description, target, decision);
    }

    private static String plain(JSONObject value, String key, int limit, boolean multiline) {
        if (!(value.opt(key) instanceof String text) || text.length() > limit || text.codePoints().anyMatch(c ->
                (Character.isISOControl(c) && !(multiline && (c == '\n' || c == '\t'))) || Character.getType(c) == Character.FORMAT)) return "";
        return text;
    }

    private static Stage stage(ContentResolver resolver, Uri uri, Path directory, BooleanSupplier current) throws IOException {
        if (!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme()) || uri.getAuthority() == null || !current.getAsBoolean()) return null;
        String name = "";
        long size = -1;
        try (Cursor row = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
            if (row != null && row.moveToFirst()) {
                int label = row.getColumnIndex(OpenableColumns.DISPLAY_NAME), bytes = row.getColumnIndex(OpenableColumns.SIZE);
                if (label >= 0 && !row.isNull(label)) name = row.getString(label).toLowerCase(Locale.ROOT);
                if (bytes >= 0 && !row.isNull(bytes)) size = row.getLong(bytes);
            }
        }
        String extension = name.endsWith(".zip") ? "zip" : name.endsWith(".skill") ? "skill" : "";
        if (extension.isEmpty() || size > MAX_BYTES || !current.getAsBoolean()) return null;
        Files.createDirectories(directory);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return null;
        prune(directory);
        String id = UUID.randomUUID().toString().replace("-", "");
        Path path = directory.resolve(id + "." + extension);
        boolean kept = false;
        boolean created = false;
        try (InputStream in = resolver.openInputStream(uri)) {
            if (in == null) return null;
            try (OutputStream out = Files.newOutputStream(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                created = true;
                byte[] buffer = new byte[64 * 1024];
                long total = 0;
                for (int n; current.getAsBoolean() && (n = in.read(buffer)) != -1; ) {
                    total += n;
                    if (total > MAX_BYTES) return null;
                    out.write(buffer, 0, n);
                }
                if (total == 0 || !current.getAsBoolean()) return null;
            }
            kept = true;
            return new Stage(path, id, extension);
        } finally {
            if (created && !kept) remove(path);
        }
    }

    private static void prune(Path directory) {
        long oldest = System.currentTimeMillis() - STALE_MS;
        try (var files = Files.newDirectoryStream(directory, path ->
                path.getFileName().toString().matches("[0-9a-f]{32}\\.(zip|skill)"))) {
            for (Path path : files) if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                    && Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis() < oldest) remove(path);
        } catch (IOException ignored) {
        }
    }

    private static void discard(Path path) { STAGING.execute(() -> remove(path)); }

    private static void remove(Path path) {
        try { Files.deleteIfExists(path); } catch (IOException ignored) {}
    }

    private String t(String en, String zh) { return ui.t(en, zh); }
}
