package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.graphics.Rect;
import android.net.Uri;
import android.os.SystemClock;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.TextView;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Exercises the mounted linked-file dialog, including exact version scope on export. */
final class SessionFileVersionsInstrumentation {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa", OTHER = "o_dddddddddddddddddddddddd";
    private static final String DEVICE = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String MACHINE = "m_bbbbbbbbbbbbbbbbbbbbbbbb", SESSION = "s_01arz3ndektsv4rrffq69g5fav";
    private static final String RUN = "run_fixture_reply", PATH = "docs/versions-fixture.txt";
    private static final String SERVICE = "/hermesh.session.v1.SessionService/";
    private static final Version REPLY = new Version(4, "Reply heading\nReply first selected\nReply second selected\nReply tail\n");
    private static final Version CURRENT = new Version(0, "Current heading\nNew selected text\nNew second line\nCurrent tail\n");

    static void run(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        Host host = new Host();
        AtomicReference<JSONObject> scope = new AtomicReference<>(workspace(OWNER));
        List<Intent> shares = new CopyOnWriteArrayList<>();
        List<String> copied = new CopyOnWriteArrayList<>();
        SessionFiles files = new SessionFiles(activity, ui, scope::get, host::call, shares::add, copied::add);
        String showCurrent = ui.t("Show Current Version", "查看当前版本");
        String showReply = ui.t("Show Version at Reply", "查看回复时的版本");
        String banner = ui.t("This is the current version", "这是当前版本");
        String failure = ui.t("Could not read the current version of this file.", "无法读取此文件的当前版本。");
        String retry = ui.t("Retry", "重试");
        String share = ui.t("Share…", "分享…"), save = ui.t("Save a copy", "保存副本");
        String copy = ui.t("Copy Path", "复制路径");
        try {
            onMain(test, () -> open(files));
            await(test, "Reply failed to show the exact linked line range", () -> shown(REPLY));
            require(copied.isEmpty(), "Viewing a file must not change the clipboard");
            int calls = host.calls.size();
            await(test, "Missing the copy path action for the reply", () -> click(copy));
            require(copied.equals(List.of("/fixture/worktree/" + PATH)) && host.calls.size() == calls,
                    "Copy Path must use the reviewed reply's path without downloading again");
            await(test, "Missing the current-version action", () -> click(showCurrent));
            await(test, "Current bytes lost the linked file or line range",
                    () -> shown(CURRENT) && find(banner) != null && find(REPLY.words) == null);
            await(test, "Missing the copy path action for the current file", () -> click(copy));
            require(copied.equals(List.of("/fixture/worktree/" + PATH, "D:\\fixture\\" + PATH.replace('/', '\\'))),
                    "Copy Path lost the current host folder or Windows path");
            onMain(test, () -> {
                View previous = find(copy);
                require(previous != null, "No stale action to exercise");
                scope.set(workspace(OTHER));
                previous.performClick();
                scope.set(workspace(OWNER));
            });
            require(copied.size() == 2, "An old file action copied a path after switching workspaces");
            await(test, "Missing the explicit return to the reply's version", () -> click(showReply));
            await(test, "Returning to the reply lost its own bytes or original line range",
                    () -> shown(REPLY) && find(CURRENT.words) == null && find(banner) == null);
            require(shares.isEmpty() && !host.calls.contains("ReadFileBytesScoped"),
                    "Viewing either version must not export it");

            long historicalReads = host.calls.stream().filter("ReadFile"::equals).count();
            String action = showCurrent;
            for (Reply invalid : List.of(Reply.WRONG_PATH, Reply.WRONG_TURN, Reply.MISSING)) {
                long expected = host.currentReads() + 1;
                host.nextCurrent.set(invalid);
                String control = action;
                await(test, "Could not request current version for " + invalid, () -> click(control));
                await(test, "Invalid or unavailable current version was silently accepted: " + invalid,
                        () -> host.currentReads() == expected && find(failure) != null && find(retry) != null
                                && find(showReply) != null && find(REPLY.words) == null && find(CURRENT.words) == null
                                && find(save) == null && find(share) == null && find(copy) == null);
                action = retry;
            }
            require(host.calls.stream().filter("ReadFile"::equals).count() == historicalReads,
                    "Invalid current replies may not silently load the historical copy");

            host.nextCurrent.set(Reply.LATE);
            await(test, "Could not retry before the workspace changes", () -> click(retry));
            require(host.started.await(5, TimeUnit.SECONDS), "The late read did not reach the exact current-version RPC");
            onMain(test, () -> scope.set(workspace(OTHER)));
            host.resume.countDown();
            await(test, "The late response did not close the previous workspace's preview",
                    () -> find(PATH) == null && find(failure) == null && find(CURRENT.words) == null);

            require(shares.isEmpty() && !host.calls.contains("ReadFileBytesScoped"),
                    "Failed or stale versions must not stage an export");
            onMain(test, () -> {
                scope.set(workspace(OWNER));
                open(files);
            });
            await(test, "Could not reopen the authorized reply", () -> shown(REPLY));
            await(test, "Could not reopen the current version", () -> click(showCurrent));
            await(test, "The authorized current bytes are missing", () -> shown(CURRENT));
            await(test, "Could not share the version actually being shown", () -> click(share));
            await(test, "Verified current version did not request the Sharesheet", () -> !shares.isEmpty());
            require(shares.size() == 1 && host.calls.stream().filter("ReadFileBytesScoped"::equals).count() == 1,
                    "Only one explicitly selected version may be exported");
            verifyShare(activity, shares.get(0));
            require(host.invalid.get() == null, "Unexpected file transport interaction: " + host.invalid.get());
        } finally {
            host.resume.countDown();
            onMain(test, files::close);
            for (Intent chooser : shares) {
                Uri uri = content(chooser);
                if (uri != null && (activity.getPackageName() + ".session-share").equals(uri.getAuthority())) {
                    activity.getContentResolver().delete(uri, null, null);
                }
            }
        }
    }

    private record Version(int turn, String words) {
        byte[] bytes() { return words.getBytes(StandardCharsets.UTF_8); }
        JSONObject preview(String path, int announcedTurn) throws Exception {
            return fields("path", path, "turn", announcedTurn, "now",
                    turn == 0 ? "FILE_NOW_UNCHANGED" : "FILE_NOW_CHANGED", "kind", "FILE_CONTENT_KIND_TEXT",
                    "text", words, "size", bytes().length, "hash", hash(bytes()), "mimeType", "text/plain",
                    "folder", turn == 0 ? "D:\\fixture\\" : "/fixture/worktree/");
        }
    }

    private enum Reply { PRESENT, WRONG_PATH, WRONG_TURN, MISSING, LATE }

    private static final class Host {
        final List<String> calls = new CopyOnWriteArrayList<>();
        final AtomicReference<String> invalid = new AtomicReference<>();
        final AtomicReference<Reply> nextCurrent = new AtomicReference<>(Reply.PRESENT);
        final CountDownLatch started = new CountDownLatch(1), resume = new CountDownLatch(1);

        long currentReads() { return calls.stream().filter("ReadFileCurrentVersionScoped"::equals).count(); }

        JSONObject call(String route, JSONObject json) throws Exception {
            try {
                require(route.startsWith(SERVICE), "Unexpected service");
                String method = route.substring(SERVICE.length());
                calls.add(method);
                boolean scoped = method.equals("ReadFileCurrentVersionScoped") || method.equals("ReadFileBytesScoped");
                JSONObject request = scoped ? json.getJSONObject("request") : json;
                if (scoped) require(json.length() == 3 && OWNER.equals(json.opt("ownerId"))
                        && DEVICE.equals(json.opt("deviceKeyId")), "The current read or export lost its owner/device scope");
                require(MACHINE.equals(request.opt("machineId")) && SESSION.equals(request.opt("sessionId")),
                        "The selected file must stay on its exact machine and session");
                return switch (method) {
                    case "ResolveFiles" -> {
                        require(RUN.equals(request.opt("runId")) && request.length() == 4
                                        && request.getJSONArray("paths").length() == 1
                                        && PATH.equals(request.getJSONArray("paths").getString(0)),
                                "Reply resolution must use the exact run and path");
                        yield fields("files", new JSONArray(List.of(fields("asked", PATH, "path", PATH,
                                "kind", "FILE_REF_KIND_FILE"))));
                    }
                    case "ReadFile" -> {
                        require(RUN.equals(request.opt("runId")) && PATH.equals(request.opt("path"))
                                && request.length() == 4, "Reply preview must use the original run and path");
                        yield REPLY.preview(PATH, REPLY.turn);
                    }
                    case "ReadFileCurrentVersionScoped" -> {
                        require(PATH.equals(request.opt("path")) && request.length() == 3,
                                "Current read must carry only the selected path, with no run override");
                        yield switch (nextCurrent.getAndSet(Reply.PRESENT)) {
                            case PRESENT -> CURRENT.preview(PATH, 0);
                            case WRONG_PATH -> CURRENT.preview("docs/different-file.txt", 0);
                            case WRONG_TURN -> CURRENT.preview(PATH, REPLY.turn);
                            case MISSING -> new JSONObject();
                            case LATE -> {
                                started.countDown();
                                require(resume.await(8, TimeUnit.SECONDS), "Fixture did not release the late response");
                                yield CURRENT.preview(PATH, 0);
                            }
                        };
                    }
                    case "ReadFileBytesScoped" -> {
                        require(request.length() == 5 && PATH.equals(request.opt("path")) && !request.has("runId")
                                        && request.optLong("offset", -1) == 0 && request.optInt("length") > 0,
                                "Shared bytes must be for the displayed current version, not the linked historical turn");
                        yield fields("size", CURRENT.bytes().length, "turn", 0, "mimeType", "text/plain",
                                "data", Base64.getEncoder().encodeToString(CURRENT.bytes()));
                    }
                    default -> throw new AssertionError("Unexpected file call " + method);
                };
            } catch (AssertionError mismatch) {
                invalid.compareAndSet(null, mismatch.getMessage());
                throw new IOException("Fixture rejected file scope");
            }
        }
    }

    private static JSONObject workspace(String owner) {
        return fields("initialized", true, "ownerId", owner, "deviceKeyId", DEVICE);
    }

    private static void open(SessionFiles files) {
        files.openLink(fields("machineId", MACHINE, "sessionId", SESSION), RUN, new SessionFileLink(PATH, 2, 3));
    }

    private static boolean shown(Version version) {
        View source = find(version.words);
        if (!(source instanceof TextView text) || !text.isTextSelectable() || !(text.getText() instanceof Spanned spans)) {
            return false;
        }
        BackgroundColorSpan[] marks = spans.getSpans(0, spans.length(), BackgroundColorSpan.class);
        int start = version.words.indexOf('\n') + 1;
        int end = version.words.lastIndexOf('\n', version.words.length() - 2) + 1;
        return marks.length == 1 && spans.getSpanStart(marks[0]) == start && spans.getSpanEnd(marks[0]) == end
                && find(PATH) != null;
    }

    private static Uri content(Intent chooser) {
        Intent send = chooser == null ? null : chooser.getParcelableExtra(Intent.EXTRA_INTENT);
        return send == null ? null : send.getParcelableExtra(Intent.EXTRA_STREAM);
    }

    private static void verifyShare(Activity activity, Intent chooser) throws Exception {
        Intent send = chooser.getParcelableExtra(Intent.EXTRA_INTENT);
        Uri uri = content(chooser);
        require(Intent.createChooser(new Intent(Intent.ACTION_SEND), null).getAction().equals(chooser.getAction())
                        && send != null && Intent.ACTION_SEND.equals(send.getAction()) && "text/plain".equals(send.getType())
                        && (send.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0
                        && (send.getFlags() & Intent.FLAG_GRANT_WRITE_URI_PERMISSION) == 0
                        && uri != null && "content".equals(uri.getScheme())
                        && (activity.getPackageName() + ".session-share").equals(uri.getAuthority()),
                "Displayed file must use a private read-only receiver URI");
        try (var input = activity.getContentResolver().openInputStream(uri)) {
            require(input != null, "Selected version did not create a readable share URI");
            byte[] actual = new byte[CURRENT.bytes().length];
            new DataInputStream(input).readFully(actual);
            require(Arrays.equals(actual, CURRENT.bytes()) && input.read() == -1,
                    "Share must contain the current bytes that were displayed");
        }
    }

    private static String hash(byte[] bytes) throws Exception {
        StringBuilder hex = new StringBuilder(64);
        for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes)) {
            hex.append(String.format(Locale.ROOT, "%02x", b & 255));
        }
        return hex.toString();
    }

    private static View find(String label) {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int i = windows.size() - 1; i >= 0; i--) {
            View root = windows.get(i);
            if (root.isAttachedToWindow() && root.isShown()) {
                View candidate = find(root, label);
                if (candidate != null) return candidate;
            }
        }
        return null;
    }

    private static View find(View view, String label) {
        if (view.getVisibility() != View.VISIBLE) return null;
        if (view instanceof TextView text && label.contentEquals(text.getText())) return text;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = find(group.getChildAt(i), label);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static boolean click(String label) {
        View control = find(label);
        if (control == null || !control.isEnabled() || !control.isClickable()) return false;
        Rect local = new Rect(0, 0, control.getWidth(), control.getHeight());
        if (!local.isEmpty()) control.requestRectangleOnScreen(local, true);
        return control.getGlobalVisibleRect(new Rect()) && control.performClick();
    }

    private static void await(Instrumentation test, String description, BooleanSupplier condition) {
        long deadline = SystemClock.uptimeMillis() + 5_000;
        do {
            boolean[] satisfied = {false};
            onMain(test, () -> satisfied[0] = condition.getAsBoolean());
            if (satisfied[0]) return;
            SystemClock.sleep(35);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Session file versions: " + description);
    }

    private static void require(boolean valid, String description) {
        if (!valid) throw new AssertionError("Session file versions: " + description);
    }
}
