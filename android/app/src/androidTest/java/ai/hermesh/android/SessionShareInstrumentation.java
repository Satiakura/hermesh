package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.content.pm.ProviderInfo;
import android.net.Uri;
import android.os.SystemClock;
import android.provider.OpenableColumns;

import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static ai.hermesh.android.SessionModelInstrumentation.click;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Opens the real attachment preview and captures the user-triggered Android sharesheet. */
final class SessionShareInstrumentation {
    static void run(Instrumentation test, Activity activity) throws Exception {
        byte[] data = "one selected file\n".getBytes(StandardCharsets.UTF_8);
        StringBuilder sha = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(data)) sha.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        String hash = sha.toString();
        String display = "fixture.txt";
        String owner = "owner-share-fixture";
        String action = new HermeshUi(activity).t("Share…", "分享…");
        AtomicReference<String> activeOwner = new AtomicReference<>(owner);
        AtomicReference<Intent> chooser = new AtomicReference<>();
        ConversationMedia media = new ConversationMedia(activity, new HermeshUi(activity), activeOwner::get,
                (machine, session, digest) -> {
                    check("share-machine".equals(machine) && "share-session".equals(session) && hash.equals(digest),
                            "loaded only the referenced attachment");
                    return new JSONObject(Map.of("sizeBytes", data.length, "data", Base64.getEncoder().encodeToString(data)));
                }, chooser::set);
        JSONObject ref = new JSONObject(Map.of("name", "some/fixture.txt", "blobSha256", hash,
                "mimeType", "text/plain", "sizeBytes", data.length));
        Uri content = null;
        File other = null;
        try {
            onMain(test, () -> media.open(owner, "share-session", "share-machine", ref));
            activeOwner.set("another-workspace");
            onMain(test, media::dismiss);
            check(chooser.get() == null, "no share before selecting the action");
            activeOwner.set(owner);
            onMain(test, () -> media.open(owner, "share-session", "share-machine", ref));
            click(test, display, action);
            long deadline = SystemClock.uptimeMillis() + 5_000;
            while (chooser.get() == null && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(30);
            Intent picker = chooser.get();
            check(picker != null, "the attachment preview requested sharing");
            // Some device builds supply their own system chooser action.
            String systemAction = Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain"), null).getAction();
            check(systemAction.equals(picker.getAction()), "the platform chooser was requested");
            Intent send = picker.getParcelableExtra(Intent.EXTRA_INTENT);
            check(send != null && Intent.ACTION_SEND.equals(send.getAction()) && "text/plain".equals(send.getType())
                    && !send.hasExtra(Intent.EXTRA_TEXT) && send.getPackage() == null && send.getComponent() == null
                    && (send.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0
                    && (send.getFlags() & Intent.FLAG_GRANT_WRITE_URI_PERMISSION) == 0,
                    "explicitly selected file is shared read-only without a preset recipient");
            content = send.getParcelableExtra(Intent.EXTRA_STREAM);
            check(content != null && "content".equals(content.getScheme()) && send.getClipData().getItemCount() == 1
                    && content.equals(send.getClipData().getItemAt(0).getUri()), "only one private content URI is shared");
            ProviderInfo provider = activity.getPackageManager().resolveContentProvider(content.getAuthority(), 0);
            check(provider != null && !provider.exported && provider.grantUriPermissions, "provider is private with per-URI grants");
            try (var input = activity.getContentResolver().openInputStream(content);
                 var info = activity.getContentResolver().query(content, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                check(input != null, "the provider opened the selected file");
                byte[] actual = new byte[data.length];
                new DataInputStream(input).readFully(actual);
                check(Arrays.equals(data, actual) && input.read() == -1, "share contains the original verified bytes");
                check(info != null && info.moveToFirst() && display.equals(info.getString(0)), "share has the displayed basename");
            }
            other = File.createTempFile("unrelated-session-fixture-", ".txt", activity.getCacheDir());
            try {
                SessionShare.chooser(activity, other, "text/plain");
                throw new AssertionError("unrelated application cache was exposed");
            } catch (IllegalArgumentException expected) {
                // FileProvider is limited to the dedicated share folder.
            }
        } finally {
            onMain(test, media::close);
            if (content != null) activity.getContentResolver().delete(content, null, null);
            if (other != null) other.delete();
        }
    }

    private static void check(boolean valid, String message) {
        if (!valid) throw new AssertionError("Session sharing: " + message);
    }
}
