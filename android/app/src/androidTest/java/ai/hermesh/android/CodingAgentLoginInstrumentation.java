package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.EditText;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.click;
import static ai.hermesh.android.SessionModelInstrumentation.clickSingleChoice;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Exercises the actual coding form and login guide without authenticating or starting on a real computer. */
final class CodingAgentLoginInstrumentation {
    private static final String OWNER = "o_iiiiiiiiiiiiiiiiiiiiiiii";
    private static final String DEVICE = "jjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjj";
    private static final String ALPHA = "m_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String BETA = "m_bbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String ALPHA_NAME = "Alpha login fixture";
    private static final String BETA_NAME = "Beta login fixture";
    private static final String AGENT = "Codex";
    private static final String PROJECT = "signed-in-fixture";
    private static final String PROMPT = "Continue with the original coding draft and its notes.";
    private static final String FILE = "coding-guide-fixture.txt";
    private static final byte[] NOTES = "The unchanged coding attachment.\n".getBytes(StandardCharsets.UTF_8);
    private static final String DIGEST = SessionAttachments.hash(NOTES);

    private record Check(String machine, BooleanSupplier current, EnvironmentSettings.Result completion) {
        void complete(JSONObject value) { completion.complete(value, null); }
    }

    static void run(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        String seed = "login-guide-fixture-" + UUID.randomUUID();
        File retryDir = new File(activity.getCacheDir(), seed);
        SessionStartRecovery recovery = new SessionStartRecovery(retryDir);
        CodingDrafts.AttachmentDraft notes = CodingDrafts.AttachmentDraft.open(activity.getNoBackupFilesDir(),
                OWNER, StartSessionDialog.draftKey(BETA, PROJECT));
        AtomicBoolean betaAuthenticated = new AtomicBoolean();
        AtomicInteger alphaReads = new AtomicInteger(), betaReads = new AtomicInteger(), refreshes = new AtomicInteger();
        AtomicInteger uploads = new AtomicInteger(), writes = new AtomicInteger();
        AtomicReference<JSONObject> accepted = new AtomicReference<>(), sent = new AtomicReference<>();
        AtomicReference<String> failure = new AtomicReference<>();
        AtomicReference<EditText> original = new AtomicReference<>();
        List<Check> checks = new ArrayList<>();
        JSONObject status = fields("ownerId", OWNER, "deviceKeyId", DEVICE, "initialized", true, "relayConnected", true);
        JSONObject world = fields("status", status, "machines", new JSONArray()
                        .put(machine(ALPHA, ALPHA_NAME)).put(machine(BETA, BETA_NAME)),
                "projects", new JSONArray().put(project(ALPHA)).put(project(BETA)));
        JSONObject restricted = fields("status", status, "machines", world.optJSONArray("machines"),
                "projects", new JSONArray().put(project(ALPHA)).put(fields("machineId", BETA, "projectId", PROJECT,
                        "agents", new JSONArray().put("claude"))));
        StartSessionDialog form = new StartSessionDialog(activity,
                (operation, explanation) -> failure.set(operation + ": " + explanation), accepted::set,
                new StartProviderCache(activity.getSharedPreferences(seed + "-catalog", Context.MODE_PRIVATE)), recovery,
                new StartSessionDefaults(activity.getSharedPreferences(seed + "-defaults", Context.MODE_PRIVATE)),
                (method, envelope, timeout) -> {
                    if (method.endsWith("/GetStatus")) return status;
                    JSONObject request = envelope.optJSONObject("request");
                    if (request == null || !OWNER.equals(envelope.opt("ownerId")) || !DEVICE.equals(envelope.opt("deviceKeyId"))) {
                        throw problem(failure, "Wrong workspace for " + method);
                    }
                    String machine = request.optString("machineId");
                    if (method.endsWith("/ListProvidersScoped")) {
                        if (!PROJECT.equals(request.opt("projectId")) || !List.of(ALPHA, BETA).contains(machine)) {
                            throw problem(failure, "Agent catalog was read on the wrong target.");
                        }
                        if (request.optBoolean("refresh")) {
                            if (!BETA.equals(machine)) throw problem(failure, "An old guide refreshed the other computer.");
                            refreshes.incrementAndGet();
                        }
                        boolean beta = BETA.equals(machine);
                        (beta ? betaReads : alphaReads).incrementAndGet();
                        return catalog(beta && betaAuthenticated.get());
                    }
                    if (method.endsWith("/UploadBlobScoped")) {
                        if (!BETA.equals(machine) || !FILE.equals(request.opt("name")) || !"text/plain".equals(request.opt("mimeType"))
                                || !Arrays.equals(NOTES, Base64.getDecoder().decode(request.optString("data")))) {
                            throw problem(failure, "The new-session attachment did not keep its original bytes or target.");
                        }
                        uploads.incrementAndGet();
                        return fields("attachment", fields("name", FILE, "mimeType", "text/plain",
                                "blobSha256", DIGEST, "sizeBytes", Integer.toString(NOTES.length)));
                    }
                    if (method.endsWith("/StartSessionScoped")) {
                        writes.incrementAndGet();
                        sent.set(request);
                        return fields("session", fields("sessionId", "s_01arz3ndektsv4rrffq69g5fav", "machineId", BETA,
                                "projectId", PROJECT, "agent", "codex", "status", "SESSION_STATUS_IDLE"));
                    }
                    throw problem(failure, "Unexpected new-session request " + method);
                });
        form.setAgentChecker((owner, device, machine, current, completion) -> {
            require(OWNER.equals(owner) && DEVICE.equals(device) && BETA.equals(machine) && current.getAsBoolean(),
                    "The recheck must target the active guide's workspace, device and computer.");
            checks.add(new Check(machine, current, completion));
        });
        String title = ui.t("New coding session", "新建编码会话");
        String machineTitle = ui.t("Execution machine", "执行机器");
        String guide = ui.t("Sign in to " + AGENT, "登录 " + AGENT);
        String again = ui.t("Check again", "重新检查");
        String done = ui.t("Done", "完成");
        String checking = ui.t("Checking this computer…", "正在检查这台电脑…");
        String unverifiable = ui.t("Could not verify sign-in on this computer. Try again when it is connected.",
                "无法核实这台电脑的登录状态。请确认连接后重试。");
        String stillSignedOut = ui.t("Still signed out. Finish signing in on this computer, then check again.",
                "仍未登录。请先在这台电脑上完成登录，再重新检查。");

        try {
            // The fixture workspace is synthetic, so only remove a previous copy of this test attachment.
            notes.remove(notes.read().stream().filter(entry -> FILE.equals(entry.name))
                    .collect(java.util.stream.Collectors.toList()));
            stage(activity, notes);
            onMain(test, () -> form.show(world));
            await(test, () -> visible(title, guide) != null && alphaReads.get() == 1, "Alpha's signed-out catalog");
            click(test, title, ALPHA_NAME);
            clickSingleChoice(test, machineTitle, BETA_NAME);
            await(test, () -> visible(title, guide) != null && visible(title, BETA_NAME) != null
                    && betaReads.get() == 1, "Beta's separate signed-out catalog");
            onMain(test, () -> {
                EditText editor = editor(title);
                require(editor != null && button(title, android.R.id.button1) != null
                        && !button(title, android.R.id.button1).isEnabled(), "A signed-out agent cannot start coding.");
                editor.setText(PROMPT);
                original.set(editor);
            });

            click(test, title, guide);
            await(test, () -> visible(guide, "codex login") != null, "the fixed sign-in command");
            onMain(test, () -> require(hasTextContaining(window(guide), BETA_NAME)
                    && !hasTextContaining(window(guide), ALPHA_NAME), "The guide must identify only the selected computer."));
            click(test, guide, again);
            await(test, () -> checks.size() == 1 && visible(guide, checking) != null, "the first pending recheck");
            onMain(test, () -> {
                View checkButton = button(guide, android.R.id.button1);
                require(checkButton != null && !checkButton.isEnabled(), "A second check cannot run while the first is pending.");
                checks.get(0).complete(fields("machineId", ALPHA));
            });
            await(test, () -> visible(guide, unverifiable) != null, "the wrong computer receipt is rejected");
            require(refreshes.get() == 0, "A malformed/wrong computer check must not refresh the catalog.");

            click(test, guide, again);
            await(test, () -> checks.size() == 2, "a fresh check of Beta");
            onMain(test, () -> checks.get(1).complete(new JSONObject()));
            await(test, () -> visible(guide, stillSignedOut) != null && refreshes.get() == 1,
                    "an acknowledgment alone cannot sign in an agent");

            click(test, guide, again);
            await(test, () -> checks.size() == 3, "a delayed check of Beta");
            click(test, guide, done);
            click(test, title, BETA_NAME);
            clickSingleChoice(test, machineTitle, ALPHA_NAME);
            await(test, () -> visible(title, guide) != null && alphaReads.get() == 2, "return to Alpha's own catalog");
            onMain(test, () -> {
                require(!checks.get(2).current().getAsBoolean(), "Closing the guide or selecting another computer expires its check.");
                checks.get(2).complete(new JSONObject());
                require(editor(title) == original.get() && PROMPT.contentEquals(original.get().getText()),
                        "Switching and checking should keep the original live editor and prompt.");
            });
            test.waitForIdleSync();
            onMain(test, () -> require(!button(title, android.R.id.button1).isEnabled()
                            && uploads.get() == 0 && writes.get() == 0 && refreshes.get() == 1,
                    "A delayed Beta receipt must neither unlock Alpha nor start a session."));

            click(test, title, ALPHA_NAME);
            clickSingleChoice(test, machineTitle, BETA_NAME);
            await(test, () -> visible(title, guide) != null && visible(title, BETA_NAME) != null,
                    "Beta's signed-out guide is available again");
            click(test, title, guide);
            click(test, guide, again);
            await(test, () -> checks.size() == 4, "the check before the selected project changes");
            onMain(test, () -> {
                form.updateWorld(restricted);
                require(!checks.get(3).current().getAsBoolean(),
                        "Removing Codex from this project invalidates its in-flight check.");
                checks.get(3).complete(new JSONObject());
            });
            await(test, () -> window(guide) == null && visible(title, guide) == null
                            && button(title, android.R.id.button1) != null
                            && !button(title, android.R.id.button1).isEnabled() && refreshes.get() == 1,
                    "a project change closes the old guide without refreshing or enabling Start");
            onMain(test, () -> form.updateWorld(world));
            await(test, () -> visible(title, guide) != null, "the project allows Codex again");
            click(test, title, guide);
            click(test, guide, again);
            await(test, () -> checks.size() == 5, "the final exact login check");
            onMain(test, () -> {
                betaAuthenticated.set(true);
                checks.get(4).complete(new JSONObject());
            });
            await(test, () -> visible(title, FILE) != null && visible(title, AGENT) != null
                    && button(title, android.R.id.button1) != null && button(title, android.R.id.button1).isEnabled(),
                    "authenticated Beta provider, preserved project, and draft attachment");
            onMain(test, () -> require(visible(title, PROJECT) != null && visible(title, BETA_NAME) != null
                            && editor(title) == original.get() && PROMPT.contentEquals(original.get().getText())
                            && refreshes.get() == 2 && uploads.get() == 0 && writes.get() == 0,
                    "Successful login must restore the same editable draft without sending."));
            click(test, title, ui.t("Start", "开始"));
            await(test, () -> accepted.get() != null, "the exact coding session receipt");
            JSONObject request = sent.get(), attachment = request.getJSONArray("attachments").getJSONObject(0);
            require(writes.get() == 1 && uploads.get() == 1 && BETA.equals(request.opt("machineId"))
                            && PROJECT.equals(request.opt("projectId")) && PROMPT.equals(request.opt("initialPrompt"))
                            && "codex".equals(request.getJSONObject("modelSelection").opt("instanceId"))
                            && request.getJSONArray("attachments").length() == 1 && DIGEST.equals(attachment.opt("blobSha256"))
                            && FILE.equals(attachment.opt("name")) && !notes.hasFiles(),
                    "Only the signed-in selected agent receives the original draft and attachment once.");
            require(failure.get() == null, "Unexpected failure: " + failure.get());
        } finally {
            onMain(test, form::close);
            recovery.eraseWorkspace(OWNER);
            notes.remove(notes.read().stream().filter(entry -> FILE.equals(entry.name))
                    .collect(java.util.stream.Collectors.toList()));
            if (retryDir.isDirectory()) retryDir.delete();
            activity.deleteSharedPreferences(seed + "-defaults");
            activity.deleteSharedPreferences(seed + "-catalog");
        }
    }

    private static JSONObject machine(String id, String name) {
        return fields("machineId", id, "machineName", name, "online", true);
    }

    private static JSONObject project(String id) {
        return fields("machineId", id, "projectId", PROJECT, "agents", new JSONArray().put("codex"));
    }

    private static JSONObject catalog(boolean authenticated) {
        return fields("providers", new JSONArray().put(fields("instanceId", "codex", "driver", "codex",
                "displayName", AGENT, "enabled", true, "installed", true, "authenticated", authenticated,
                "capabilities", fields("supportsFiles", true))));
    }

    private static void stage(Activity activity, CodingDrafts.AttachmentDraft draft) throws Exception {
        var file = Files.createTempFile(activity.getCacheDir().toPath(), "coding-login-test-", ".tmp");
        try {
            Files.write(file, NOTES);
            require(draft.add(new SessionAttachments.Entry(file.toFile(), FILE, "text/plain", NOTES.length, DIGEST,
                    NOTES.length)), "Could not stage a private fixture attachment.");
        } finally {
            Files.deleteIfExists(file);
        }
    }

    private static RuntimeException problem(AtomicReference<String> failure, String message) {
        failure.compareAndSet(null, message);
        return new IllegalStateException(message);
    }

    private static View window(String title) {
        for (View root : WindowInspector.getGlobalWindowViews()) {
            if (root.hasWindowFocus() && find(root,
                    view -> view instanceof TextView label && title.contentEquals(label.getText())) != null) return root;
        }
        return null;
    }

    private static EditText editor(String title) {
        return (EditText) find(window(title), view -> view instanceof EditText);
    }

    private static View visible(String title, String label) {
        return find(window(title), view -> view instanceof TextView text && label.contentEquals(text.getText()));
    }

    private static View button(String title, int id) {
        View root = window(title);
        return root == null ? null : root.findViewById(id);
    }

    private static boolean hasTextContaining(View root, String name) {
        return find(root, view -> view instanceof TextView text && text.getText().toString().contains(name)) != null;
    }

    private static View find(View root, Predicate<View> predicate) {
        if (root == null || !root.isShown()) return null;
        if (predicate.test(root)) return root;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = find(group.getChildAt(i), predicate);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void await(Instrumentation test, BooleanSupplier ready, String phase) {
        long deadline = SystemClock.uptimeMillis() + 5_000;
        do {
            boolean[] now = {false};
            onMain(test, () -> now[0] = ready.getAsBoolean());
            if (now[0]) return;
            SystemClock.sleep(30);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Coding login guide: timed out waiting for " + phase);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError("Coding login guide: " + message);
    }
}
