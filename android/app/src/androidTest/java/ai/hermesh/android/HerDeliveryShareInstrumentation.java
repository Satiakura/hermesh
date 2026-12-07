package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.content.pm.ProviderInfo;
import android.graphics.Rect;
import android.net.Uri;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.ListView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.DataInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Opens one real Her delivery version and captures the Sharesheet without sharing to another app. */
final class HerDeliveryShareInstrumentation {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String MACHINE = "m_cccccccccccccccccccccccc", BOT = "fixture-delivery-bot";
    private static final String MAIN = "fixture-current-her-session", SOURCE = "fixture-old-her-session";
    private static final String NAME = "share-exact-fixture.txt", TYPE = "text/plain";
    private static final String NEWEST = "Newest version, not selected", SELECTED = "Earlier version explicitly selected";
    private static final byte[] NEW_BYTES = "Newest fixture file\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] CHOSEN_BYTES = "Chosen fixture file\n".getBytes(StandardCharsets.UTF_8);
    private static final String STAGE = "AndroidHerDeliveryStage", RELEASE = "AndroidHerDeliveryRelease";

    static void run(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        String workspace = ui.t("Workspace details", "工作区详情");
        String files = ui.t("Files Her sent", "Her 发送的文件");
        String versionSelector = ui.t("Select version", "选择版本");
        String latestVersion = ui.t("Version 2 · Latest", "版本 2 · 最新");
        String earlierVersion = ui.t("Version 1", "版本 1");
        String share = ui.t("Share this version", "分享此版本");
        String progress = ui.t("Checking this sent version before sharing…", "正在验证要分享的发送版本…");
        String cancel = activity.getString(android.R.string.cancel);
        Path good = null, wrong = null;
        Host host = new Host();
        List<Intent> choosers = new CopyOnWriteArrayList<>();
        HerWorkspacePanel[] panel = new HerWorkspacePanel[1];
        HerDeliveryPreview[] preview = new HerDeliveryPreview[1];
        HerService service = new HerService(state -> {});
        HerService.DeliveryScope exact = new HerService.DeliveryScope(1, 2, MACHINE, BOT, "", MAIN);
        AtomicReference<HerService.DeliveryScope> scope = new AtomicReference<>(exact);
        try {
            require(NEW_BYTES.length == CHOSEN_BYTES.length, "Corruption fixture must keep the same length");
            good = Files.write(Files.createTempFile(activity.getCacheDir().toPath(), "her-share-chosen-", ".txt"),
                    CHOSEN_BYTES);
            wrong = Files.write(Files.createTempFile(activity.getCacheDir().toPath(), "her-share-other-", ".txt"),
                    NEW_BYTES);
            Version latest = new Version(MAIN, "fixture-call-latest", NEWEST, sha256(NEW_BYTES), NEW_BYTES.length);
            Version earlier = new Version(SOURCE, "fixture-call-earlier", SELECTED, sha256(CHOSEN_BYTES),
                    CHOSEN_BYTES.length);
            JSONObject row = fields("name", NAME, "path", "/fixture/" + NAME, "kind", "doc",
                    "versions", new JSONArray().put(latest.json(22)).put(earlier.json(11)));
            JSONObject page = fields("seen", 100, "files", new JSONArray().put(row));
            JSONObject machine = fields("machineId", MACHINE, "machineName", "Fixture machine", "online", true,
                    "her", fields("methods", new JSONArray().put("deliveries/list")));
            onMain(test, () -> {
                preview[0] = new HerDeliveryPreview(activity, ui, service, () -> OWNER, host::call, choosers::add,
                        (machineId, botId) -> MACHINE.equals(machineId) && BOT.equals(botId) ? scope.get() : null);
                panel[0] = new HerWorkspacePanel(activity, ui, service, machine, fields("id", BOT, "default", true),
                        fields("session", fields("session_id", MAIN)), (m, b, cue) -> {}, preview[0]);
                panel[0].setDeliveryAccess((filter, before, saved, result) -> result.complete(page, null),
                        new HerDeliverySeen.Connection() {
                            @Override public boolean current() { return false; }
                            @Override public void mark(long ceiling, HerService.SettingsResult result) {
                                host.invalid.set("Sharing attempted to mark this bot's files");
                            }
                        });
                panel[0].show();
            });
            await(test, "Missing the real sent files list action", () -> click(action(window(workspace), files)));
            await(test, "Missing the real delivered file row", () -> click(action(window(workspace), NAME)));
            await(test, "Missing the latest version and its selector", () -> {
                View root = window(workspace);
                return versionAction(root, NEWEST, share) != null && click(action(root, latestVersion));
            });
            await(test, "Could not choose the earlier version from the mounted selector",
                    () -> selectVersion(window(versionSelector), earlierVersion));
            await(test, "The earlier version must have its own caption and Share action", () -> {
                View root = window(workspace);
                return window(versionSelector) == null && action(root, earlierVersion) != null
                        && versionAction(root, SELECTED, share) != null;
            });
            require(host.attempted.isEmpty() && choosers.isEmpty(), "Opening the file history cannot stage or share");

            Transfer cancelled = start(test, host, good, earlier, workspace, share);
            await(test, "Missing Cancel while staging the selected version",
                    () -> click(action(window(progress), cancel)));
            await(test, "Cancellation did not dismiss staging", () -> window(progress) == null);
            settle(test, host, cancelled, progress);
            require(choosers.isEmpty(), "A valid but cancelled download launched the chooser");

            Transfer corrupted = start(test, host, wrong, earlier, workspace, share);
            settle(test, host, corrupted, progress);
            require(choosers.isEmpty(), "Same-size bytes with another version's digest launched the chooser");

            Transfer changed = start(test, host, good, earlier, workspace, share);
            onMain(test, () -> scope.set(new HerService.DeliveryScope(1, 3, MACHINE, BOT,
                    "fixture-other-conversation", "fixture-other-her-session")));
            settle(test, host, changed, progress);
            require(choosers.isEmpty(), "Staging completed for a conversation that was no longer selected");
            onMain(test, () -> scope.set(exact));

            Transfer sent = start(test, host, good, earlier, workspace, share);
            settle(test, host, sent, progress);
            await(test, "Verified version did not request the Sharesheet", () -> !choosers.isEmpty());
            require(choosers.size() == 1 && host.attempted.size() == 4 && host.invalid.get() == null,
                    "Expected exactly one handoff, with only exact staging/release calls: " + host.invalid.get());
            verifyChooser(activity, choosers.get(0));
        } finally {
            host.releaseWaiting();
            onMain(test, () -> {
                if (panel[0] != null) panel[0].dismiss();
                if (preview[0] != null) preview[0].close();
                service.close();
            });
            if (good != null) Files.deleteIfExists(good);
            if (wrong != null) Files.deleteIfExists(wrong);
        }
    }

    private record Version(String session, String call, String caption, String digest, int size) {
        String snapshot() { return "/fixture/start/bots/" + BOT + "/sent/" + digest + "/" + NAME; }
        JSONObject json(int sequence) {
            return fields("seq", sequence, "session_id", session, "call_id", call, "text", caption,
                    "sha256", digest, "snapshot", snapshot(), "size", size, "mime_type", TYPE);
        }
    }

    private static final class Transfer {
        final Path file;
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch respond = new CountDownLatch(1);
        final AtomicBoolean returned = new AtomicBoolean();
        volatile JSONObject request;

        Transfer(Path file) { this.file = file; }

        String id() { return request == null ? "" : request.optString("id"); }
    }

    private static final class Host {
        final AtomicReference<Transfer> incoming = new AtomicReference<>();
        final ConcurrentHashMap<String, Transfer> attempted = new ConcurrentHashMap<>();
        final Set<String> released = ConcurrentHashMap.newKeySet();
        final AtomicReference<String> invalid = new AtomicReference<>();

        Transfer arm(Path file) {
            Transfer newTransfer = new Transfer(file);
            require(incoming.compareAndSet(null, newTransfer), "A transfer was already awaiting the click");
            return newTransfer;
        }

        JSONObject call(String method, JSONObject request, int timeout) throws Exception {
            if (RELEASE.equals(method)) {
                String id = request.optString("id");
                Transfer transfer = attempted.get(id);
                if (request.length() != 1 || transfer == null) {
                    invalid.set("Stage release targeted unknown data");
                } else if (transfer.returned.get()) {
                    released.add(id);
                }
                return new JSONObject();
            }
            Transfer transfer = incoming.getAndSet(null);
            if (!STAGE.equals(method) || transfer == null) {
                invalid.set("Unexpected native delivery call " + method);
                return new JSONObject();
            }
            transfer.request = request;
            if (attempted.putIfAbsent(transfer.id(), transfer) != null) invalid.set("Reused stage identity");
            transfer.started.countDown();
            if (!transfer.respond.await(10, TimeUnit.SECONDS)) {
                invalid.set("Fixture did not complete the staged read");
                return new JSONObject();
            }
            transfer.returned.set(true);
            return fields("path", transfer.file.toString());
        }

        void releaseWaiting() {
            for (Transfer transfer : attempted.values()) transfer.respond.countDown();
        }
    }

    private static void assertStage(Transfer call, Version version) throws Exception {
        require(call.started.await(5, TimeUnit.SECONDS), "An explicit share did not start staging");
        JSONObject r = call.request;
        require(r.length() == 10 && call.id().matches("[a-f0-9-]{36}"),
                "Staging must carry exactly the ten documented fields, including its transfer ID");
        require(OWNER.equals(r.opt("owner")) && MACHINE.equals(r.opt("machine")) && BOT.equals(r.opt("bot")),
                "Staging must target the exact workspace, machine and assistant");
        require(version.session.equals(r.opt("session")) && version.call.equals(r.opt("call"))
                        && version.snapshot().equals(r.opt("snapshot")) && NAME.equals(r.opt("name"))
                        && version.digest.equals(r.opt("sha256")) && r.optLong("size") == version.size,
                "Staging must target the exact earlier immutable version");
    }

    private static Transfer start(Instrumentation test, Host host, Path reply, Version earlier,
                                  String workspace, String share) throws Exception {
        Transfer pending = host.arm(reply);
        await(test, "Could not tap Share for the earlier version",
                () -> click(versionAction(window(workspace), SELECTED, share)));
        assertStage(pending, earlier);
        return pending;
    }

    private static void settle(Instrumentation test, Host host, Transfer transfer, String progress) {
        transfer.respond.countDown();
        await(test, "The exact stage was not released or the loading modal stayed open",
                () -> host.released.contains(transfer.id()) && window(progress) == null);
    }

    private static void verifyChooser(Activity activity, Intent chooser) throws Exception {
        require(chooser != null && Intent.createChooser(new Intent(Intent.ACTION_SEND), null).getAction().equals(chooser.getAction()),
                "The user action should request the Android Sharesheet");
        Intent send = chooser.getParcelableExtra(Intent.EXTRA_INTENT);
        require(send != null && Intent.ACTION_SEND.equals(send.getAction()) && TYPE.equals(send.getType())
                        && send.getPackage() == null && send.getComponent() == null && !send.hasExtra(Intent.EXTRA_TEXT)
                        && (send.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0
                        && (send.getFlags() & (Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                            | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)) == 0,
                "The chooser should grant only one read, with no selected recipient or extra text");
        Uri content = send.getParcelableExtra(Intent.EXTRA_STREAM);
        require(content != null && "content".equals(content.getScheme())
                        && (activity.getPackageName() + ".session-share").equals(content.getAuthority())
                        && send.getClipData() != null && send.getClipData().getItemCount() == 1
                        && content.equals(send.getClipData().getItemAt(0).getUri()),
                "Only an exact private content URI may leave the app");
        ProviderInfo provider = activity.getPackageManager().resolveContentProvider(content.getAuthority(), 0);
        require(provider != null && !provider.exported && provider.grantUriPermissions,
                "The provider grants per-file access and is not exported");
        try (var stream = activity.getContentResolver().openInputStream(content);
             var metadata = activity.getContentResolver().query(content,
                     new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
            require(stream != null && metadata != null && metadata.moveToFirst() && NAME.equals(metadata.getString(0))
                            && metadata.getLong(1) == CHOSEN_BYTES.length,
                    "The receiver gets the original display name and selected size");
            byte[] contents = new byte[CHOSEN_BYTES.length];
            new DataInputStream(stream).readFully(contents);
            require(Arrays.equals(contents, CHOSEN_BYTES) && stream.read() == -1,
                    "The URI must open the selected earlier bytes, never the latest copy with the same name");
        }
    }

    private static String sha256(byte[] bytes) throws Exception {
        StringBuilder digest = new StringBuilder(64);
        for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes)) digest.append(String.format(Locale.ROOT, "%02x", b & 255));
        return digest.toString();
    }

    private static View window(String title) {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int i = windows.size() - 1; i >= 0; i--) {
            View root = windows.get(i);
            if (!root.isAttachedToWindow() || !root.isShown()) continue;
            List<TextView> lines = new ArrayList<>();
            labels(root, lines);
            if (lines.stream().anyMatch(text -> title.contentEquals(text.getText()))) return root;
        }
        return null;
    }

    private static void labels(View view, List<TextView> lines) {
        if (view.getVisibility() != View.VISIBLE) return;
        if (view instanceof TextView text) lines.add(text);
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) labels(group.getChildAt(i), lines);
        }
    }

    private static View action(View root, String label) {
        if (root == null) return null;
        List<TextView> rows = new ArrayList<>();
        labels(root, rows);
        return rows.stream().filter(row -> row.isClickable() && label.contentEquals(row.getText()))
                .findFirst().orElse(null);
    }

    private static View versionAction(View root, String caption, String label) {
        if (root == null) return null;
        List<TextView> rows = new ArrayList<>();
        labels(root, rows);
        boolean selected = false;
        TextView control = null;
        for (TextView row : rows) {
            if (NEWEST.contentEquals(row.getText()) || SELECTED.contentEquals(row.getText())) {
                if (!caption.contentEquals(row.getText())) return null;
                selected = true;
            } else if (row.isClickable() && label.contentEquals(row.getText())) {
                if (control != null) return null;
                control = row;
            }
        }
        return selected ? control : null;
    }

    private static boolean selectVersion(View root, String label) {
        if (root == null) return false;
        List<TextView> rows = new ArrayList<>();
        labels(root, rows);
        for (TextView row : rows) {
            if (!label.contentEquals(row.getText()) || !row.isLaidOut() || !row.getGlobalVisibleRect(new Rect())) continue;
            for (View parent = row; parent != null; parent = parent.getParent() instanceof View v ? v : null) {
                if (parent instanceof ListView list) {
                    int position = list.getPositionForView(row);
                    if (position >= 0 && list.performItemClick(row, position, list.getItemIdAtPosition(position))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean click(View control) {
        if (control == null || !control.isAttachedToWindow() || !control.isShown()
                || !control.isEnabled() || !control.isClickable()) return false;
        Rect local = new Rect(0, 0, control.getWidth(), control.getHeight());
        if (!local.isEmpty()) control.requestRectangleOnScreen(local, true);
        if (!control.getGlobalVisibleRect(new Rect())) return false;
        require(control.performClick(), "The visible native control did not dispatch");
        return true;
    }

    private static void await(Instrumentation test, String reason, BooleanSupplier checkOnMain) {
        long deadline = SystemClock.uptimeMillis() + 5_000;
        do {
            boolean[] yes = {false};
            onMain(test, () -> yes[0] = checkOnMain.getAsBoolean());
            if (yes[0]) return;
            SystemClock.sleep(35);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Her delivery sharing: " + reason);
    }

    private static void require(boolean valid, String reason) {
        if (!valid) throw new AssertionError("Her delivery sharing: " + reason);
    }
}
