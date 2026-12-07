package ai.hermesh.android;

import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;

import androidx.core.content.FileProvider;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;

/** Stages one private, explicitly selected export for Android's read-only URI grant. */
final class SessionShare {
    private static final String DIRECTORY = "session-share";
    private static final long EXPIRES_AFTER = 30 * 60_000L;

    private SessionShare() {}

    static File stage(Context context, String name) throws IOException {
        File folder = new File(context.getCacheDir(), DIRECTORY);
        if (!folder.isDirectory() && !folder.mkdir() && !folder.isDirectory()) throw new IOException("share cache");
        File[] files = folder.listFiles();
        long cutoff = System.currentTimeMillis() - EXPIRES_AFTER;
        if (files != null) for (File file : files) {
            if (!file.isDirectory() || file.lastModified() >= cutoff) continue;
            File[] exports = file.listFiles();
            if (exports != null) for (File export : exports) export.delete();
            file.delete();
        }
        String safe = name(name);
        if (safe.getBytes(StandardCharsets.UTF_8).length > 255) {
            String extension = safe.substring(Math.max(0, safe.lastIndexOf('.')));
            safe = safe.substring(0, safe.offsetByCodePoints(0, 60))
                    + (extension.matches("\\.[A-Za-z0-9]{1,12}") ? extension : "");
        }
        return Files.createFile(Files.createTempDirectory(folder.toPath(), "share-").resolve(safe)).toFile();
    }

    static Intent chooser(Context context, File file, String mime) {
        Uri uri = FileProvider.getUriForFile(context, context.getPackageName() + ".session-share", file);
        String type = mime.matches("[A-Za-z0-9!#$&^_.+-]{1,63}/[A-Za-z0-9!#$&^_.+-]{1,63}")
                ? mime : "application/octet-stream";
        Intent send = new Intent(Intent.ACTION_SEND).setType(type).putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        send.setClipData(ClipData.newRawUri(file.getName(), uri));
        return Intent.createChooser(send, null);
    }

    private static String name(String value) {
        return ConversationMedia.displayName(new JSONObject(Map.of("name", value)), "file");
    }
}
