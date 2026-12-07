package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.AdapterView;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Mounts the production new-session controls; turns and attachments never leave this fixture. */
final class NewSessionHerInstrumentation {
    private static final String OWNER = "o_ssssssssssssssssssssssss";
    private static final String DEVICE = "tttttttttttttttttttttttttttttttttttttttttttttttttttt";
    private static final String OTHER_DEVICE = "uuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuu";
    private static final String CODING_MACHINE = "m_vvvvvvvvvvvvvvvvvvvvvvvv";
    private static final String HER_MACHINE = "m_wwwwwwwwwwwwwwwwwwwwwwww";
    private static final String OTHER_HER_MACHINE = "m_xxxxxxxxxxxxxxxxxxxxxxxx";
    private static final String CODING_NAME = "Alpha fixture computer", HER_NAME = "Beta fixture computer";
    private static final String PROVIDER = "Fixture coding agent";
    private static final String HER_MODEL = "fixture/her-model", HER_MODEL_NAME = "Fixture Her model";
    private static final String HER_TEXT = "Fixture first message for Her.";
    private static final String HER_SESSION = "s_01arz3ndektsv4rrffq69g5fav";
    private static final String PHOTO_SESSION = "s_01arz3ndektsv4rrffq69g5faw";
    private static final String FILE_SESSION = "s_01arz3ndektsv4rrffq69g5fax";
    private static final String OFFLINE_SESSION = "s_01arz3ndektsv4rrffq69g5fay";
    private static final String OFFLINE_DRAFT = "  Queue this on the verified Her computer.\nKeep the original draft.  ";
    private static final String DRAFT = "  Keep the exact coding draft.\nIt stays unsent.  ";
    private static final String ATTACHMENT = "new-session-agents-fixture.txt";
    private static final String PHOTO = "new-session-her-fixture.png";
    private static final String HER_FILE = "new-session-her-fixture.md";
    private static final byte[] BYTES = "Attachment remains in the coding draft.\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] FILE_BYTES = "An ordinary private Her attachment.\n".getBytes(StandardCharsets.UTF_8);

    static void run(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        String unique = "new-session-role-test-" + UUID.randomUUID();
        String project = "coding-fixture-" + UUID.randomUUID();
        var draftPreferences = activity.getSharedPreferences(unique + "-draft", Context.MODE_PRIVATE);
        var consentPreferences = activity.getSharedPreferences(unique + "-consent", Context.MODE_PRIVATE);
        var rolePreferences = activity.getSharedPreferences("new-session", Context.MODE_PRIVATE);
        String roleKey = OWNER + "|" + DEVICE;
        String machineKey = roleKey + "|her-machine";
        String modelKey = roleKey + "|her-model|" + HER_MACHINE;
        boolean priorRoleSaved = rolePreferences.contains(roleKey), priorRole = rolePreferences.getBoolean(roleKey, false);
        String priorMachine = rolePreferences.getString(machineKey, null);
        String priorModel = rolePreferences.getString(modelKey, null);
        CodingDrafts drafts = new CodingDrafts(draftPreferences);
        HerSharingConsent sharing = new HerSharingConsent(activity, ui, consentPreferences);
        File retryDir = new File(activity.getCacheDir(), unique);
        SessionStartRecovery recovery = new SessionStartRecovery(retryDir);
        CodingDrafts.AttachmentDraft attachment = CodingDrafts.AttachmentDraft.open(activity.getNoBackupFilesDir(),
                OWNER, StartSessionDialog.draftKey(CODING_MACHINE, project));
        CodingDrafts.AttachmentDraft herAttachments = CodingDrafts.AttachmentDraft.open(activity.getNoBackupFilesDir(),
                OWNER, HerStartForm.attachmentKey(HER_MACHINE));
        byte[] image = image();
        String imageDigest = SessionAttachments.hash(image);
        String fileDigest = SessionAttachments.hash(FILE_BYTES);
        JSONObject original = world(DEVICE, project, true);
        AtomicReference<JSONObject> current = new AtomicReference<>(original);
        AtomicReference<JSONObject> completed = new AtomicReference<>(), requested = new AtomicReference<>();
        AtomicReference<String> unexpected = new AtomicReference<>();
        AtomicInteger starts = new AtomicInteger(), herReads = new AtomicInteger(), uploads = new AtomicInteger();
        AtomicBoolean supportsFiles = new AtomicBoolean();
        StartSessionDialog dialog = new StartSessionDialog(activity,
                (operation, message) -> unexpected.compareAndSet(null, operation + ": " + message), completed::set,
                new StartProviderCache(activity.getSharedPreferences(unique + "-catalog", Context.MODE_PRIVATE)), recovery,
                new StartSessionDefaults(activity.getSharedPreferences(unique + "-defaults", Context.MODE_PRIVATE)),
                (method, body, timeout) -> {
                    if (method.endsWith("/GetStatus")) return current.get().getJSONObject("status");
                    JSONObject request = body.optJSONObject("request");
                    String machine = request == null ? "" : request.optString("machineId");
                    if (method.endsWith("/ListProvidersScoped") && (CODING_MACHINE.equals(machine) || HER_MACHINE.equals(machine))
                            && OWNER.equals(body.opt("ownerId"))
                            && current.get().getJSONObject("status").optString("deviceKeyId").equals(body.opt("deviceKeyId"))) {
                        if (HER_MACHINE.equals(machine) && !"scratch".equals(request.opt("projectId"))) {
                            unexpected.compareAndSet(null, "Her catalog did not target the selected machine's scratch project");
                            throw new IllegalStateException("Wrong Her catalog scope");
                        }
                        if (HER_MACHINE.equals(machine)) herReads.incrementAndGet();
                        return HER_MACHINE.equals(machine) ? herCatalog(supportsFiles.get()) : catalog();
                    }
                    if (method.endsWith("/UploadBlobScoped") && request != null) {
                        String name = request.optString("name"), mime = request.optString("mimeType");
                        boolean photo = PHOTO.equals(name) && "image/png".equals(mime);
                        boolean file = supportsFiles.get() && HER_FILE.equals(name) && "text/markdown".equals(mime);
                        byte[] expected = photo ? image : FILE_BYTES;
                        if ((photo || file) && OWNER.equals(body.opt("ownerId")) && DEVICE.equals(body.opt("deviceKeyId"))
                                && HER_MACHINE.equals(machine) && Arrays.equals(expected, Base64.getDecoder().decode(request.optString("data")))) {
                            uploads.incrementAndGet();
                            return fields("attachment", fields("name", name, "mimeType", mime, "sizeBytes",
                                    Integer.toString(expected.length), "blobSha256", photo ? imageDigest : fileDigest));
                        }
                        unexpected.compareAndSet(null, "Unexpected upload, attachment bytes or route changed");
                        throw new IllegalStateException("Unexpected fixture upload");
                    }
                    if (method.endsWith("/StartSessionScoped")) {
                        requested.set(body);
                        String id = switch (starts.incrementAndGet()) {
                            case 1 -> HER_SESSION;
                            case 2 -> PHOTO_SESSION;
                            default -> FILE_SESSION;
                        };
                        return fields("session", fields("sessionId", id, "machineId", HER_MACHINE,
                                        "projectId", "scratch", "agent", "her", "status", "SESSION_STATUS_IDLE"),
                                "initialRun", fields("sessionId", id, "machineId", HER_MACHINE,
                                        "runId", "run_01arz3ndektsv4rrffq69g5fav", "status", "RUN_STATUS_QUEUED"));
                    }
                    unexpected.compareAndSet(null, "Unexpected RPC " + method);
                    throw new IllegalStateException("Unexpected fixture RPC");
                });
        String codingPrompt = ui.t("Describe the task for your agent…", "描述要交给代理的任务…");
        String herPrompt = ui.t("Message Her", "发消息给 Her");
        String start = ui.t("Start conversation", "开始对话");
        String defaultModel = ui.t("Her’s default", "Her 的默认模型");
        String attachPhotos = ui.t("Attach photos…", "添加照片…");
        String attachFiles = ui.t("Attach files or photos…", "添加文件或照片…");
        String incompatible = ui.t("Remove attachments the selected agent does not support.",
                "请移除所选智能体不支持的附件。");
        String disclosure = ui.t("Share data with third-party AI?", "要与第三方 AI 分享数据吗？");
        String machine = ui.t("Her on " + HER_NAME, "Her 在 " + HER_NAME);
        try {
            stage(activity, attachment, ATTACHMENT, "text/plain", BYTES);
            onMain(test, () -> {
                dialog.setCodingDrafts(drafts);
                dialog.setHerStart(current::get, sharing);
                dialog.show(original);
            });
            await(test, () -> form(codingPrompt) != null || form(herPrompt) != null, "the actual global New Session form");
            onMain(test, () -> {
                if (form(codingPrompt) == null) pressRole(form(herPrompt), "presence-agent");
            });
            await(test, () -> text(form(codingPrompt), ATTACHMENT) != null
                    && text(form(codingPrompt), PROVIDER) != null, "coding draft attachment and agent");
            onMain(test, () -> {
                View coding = form(codingPrompt);
                require(text(coding, CODING_NAME) != null && text(coding, project) != null, "The coding draft selects its original project");
                input(coding, codingPrompt).setText(DRAFT);
                pressRole(coding, "presence-her");
            });
            await(test, () -> text(form(herPrompt), machine) != null, "the native Her role on the exact other machine");
            onMain(test, () -> {
                View her = form(herPrompt);
                require(input(her, herPrompt).length() == 0 && text(her, ATTACHMENT) == null && starts.get() == 0,
                        "Switching roles does not carry private coding text or files into a Her send");
            });
            startHer(test, ui, herPrompt, start, disclosure);
            onMain(test, () -> {
                require(starts.get() == 0 && consentPreferences.getAll().isEmpty(), "The first send waits for consent");
                press(button(window(disclosure), android.R.id.button2), "decline consent");
            });
            await(test, () -> window(disclosure) == null && form(herPrompt) != null, "return to the unsent Her form");
            onMain(test, () -> {
                require(starts.get() == 0 && consentPreferences.getAll().isEmpty()
                                && HER_TEXT.contentEquals(input(form(herPrompt), herPrompt).getText()),
                        "Declining consent leaves the Her draft untouched and makes no start");
                pressRole(form(herPrompt), "presence-agent");
            });
            await(test, () -> text(form(codingPrompt), ATTACHMENT) != null, "restored coding attachment");
            onMain(test, () -> {
                View coding = form(codingPrompt);
                require(DRAFT.contentEquals(input(coding, codingPrompt).getText()) && text(coding, project) != null,
                        "Switching back restores the exact unsent coding text and project");
                pressRole(coding, "presence-her");
            });
            startHer(test, ui, herPrompt, start, disclosure);
            onMain(test, () -> {
                View staleAllow = button(window(disclosure), android.R.id.button1);
                require(staleAllow != null, "Capture the native prior-device consent action");
                JSONObject other = world(OTHER_DEVICE, project, true);
                current.set(other);
                dialog.updateWorld(other);
                staleAllow.performClick();
            });
            await(test, () -> window(disclosure) == null, "the old-device disclosure to close");
            onMain(test, () -> {
                require(starts.get() == 0 && consentPreferences.getAll().isEmpty(),
                        "A consent action retained after switching device cannot start or save consent");
                dialog.dismiss();
                current.set(original);
            });
            await(test, () -> form(herPrompt) == null && form(codingPrompt) == null, "the old form to close");
            onMain(test, () -> dialog.show(original));
            await(test, () -> form(codingPrompt) != null || form(herPrompt) != null, "a fresh form on the original scope");
            onMain(test, () -> {
                if (form(herPrompt) == null) pressRole(form(codingPrompt), "presence-her");
            });
            startHer(test, ui, herPrompt, start, disclosure);
            int readsBeforeStart = herReads.get();
            onMain(test, () -> press(button(window(disclosure), android.R.id.button1), "approve the current Her start"));
            await(test, () -> completed.get() != null, "the scoped Her session receipt");
            JSONObject outer = requested.get(), sent = outer.optJSONObject("request");
            JSONObject selection = sent == null ? null : sent.optJSONObject("modelSelection");
            require(starts.get() == 1 && herReads.get() == readsBeforeStart + 1 && uploads.get() == 0
                            && OWNER.equals(outer.opt("ownerId")) && DEVICE.equals(outer.opt("deviceKeyId"))
                            && sent != null && HER_MACHINE.equals(sent.opt("machineId")) && "scratch".equals(sent.opt("projectId"))
                            && HER_TEXT.equals(sent.opt("initialPrompt")) && selection != null && "her".equals(selection.opt("instanceId"))
                            && HER_MODEL.equals(selection.opt("model")) && !sent.optString("commandId").isEmpty()
                            && "RUNTIME_MODE_SUPERVISED".equals(sent.opt("runtimeMode"))
                            && "INTERACTION_MODE_CODE".equals(sent.opt("interactionMode"))
                            && "WORKSPACE_IN_PLACE".equals(sent.getJSONObject("workspace").opt("mode"))
                            && !sent.has("attachments") && HER_SESSION.equals(completed.get().getJSONObject("session").opt("sessionId"))
                            && unexpected.get() == null,
                    "Explicit confirmation starts one exact Her conversation without submitting coding content: " + unexpected.get());
            onMain(test, () -> require(DRAFT.equals(drafts.get(OWNER, "")), "The confirmed Her start does not clear the coding draft"));
            require(hasOriginal(attachment) && HER_MODEL.equals(rolePreferences.getString(modelKey, "")),
                    "The original coding file remains intact and the accepted Her model is remembered for this machine");
            await(test, () -> form(herPrompt) == null, "closing the completed Her form");

            stage(activity, herAttachments, PHOTO, "image/png", image);
            completed.set(null);
            onMain(test, () -> dialog.show(original));
            await(test, () -> form(codingPrompt) != null || form(herPrompt) != null, "a fresh photo-only New Session");
            onMain(test, () -> {
                if (form(herPrompt) == null) pressRole(form(codingPrompt), "presence-her");
            });
            await(test, () -> enabled(clickText(form(herPrompt), start)) && text(form(herPrompt), PHOTO) != null
                            && text(form(herPrompt), HER_MODEL_NAME) != null,
                    "the saved photo and remembered exact model in the reopened Her form");
            pickHerModel(test, ui, herPrompt, defaultModel);
            onMain(test, () -> {
                require(input(form(herPrompt), herPrompt).length() == 0 && uploads.get() == 0,
                        "The verified first send clears the prior Her text and restores only the new photo");
                press(clickText(form(herPrompt), start), "send only the confirmed Her photo draft");
            });
            await(test, () -> completed.get() != null, "the photo-only scoped Her session receipt");
            JSONObject photoEnvelope = requested.get(), photoRequest = photoEnvelope.getJSONObject("request");
            JSONArray refs = photoRequest.optJSONArray("attachments");
            require(starts.get() == 2 && uploads.get() == 1 && OWNER.equals(photoEnvelope.opt("ownerId"))
                            && DEVICE.equals(photoEnvelope.opt("deviceKeyId")) && HER_MACHINE.equals(photoRequest.opt("machineId"))
                            && "scratch".equals(photoRequest.opt("projectId")) && "".equals(photoRequest.opt("initialPrompt"))
                            && photoRequest.getJSONObject("modelSelection").length() == 1
                            && "her".equals(photoRequest.getJSONObject("modelSelection").opt("instanceId"))
                            && refs != null && refs.length() == 1 && imageDigest.equals(refs.getJSONObject(0).opt("blobSha256"))
                            && PHOTO_SESSION.equals(completed.get().getJSONObject("session").opt("sessionId"))
                            && herAttachments.read().isEmpty() && hasOriginal(attachment)
                            && "".equals(rolePreferences.getString(modelKey, null)),
                    "Photo-only start sends only the exact verified Her upload and clears only its receipt's draft");
            await(test, () -> form(herPrompt) == null, "closing the completed photo-only form");

            stage(activity, herAttachments, HER_FILE, "text/markdown", FILE_BYTES);
            completed.set(null);
            onMain(test, () -> dialog.show(original));
            await(test, () -> text(form(herPrompt), HER_FILE) != null && text(form(herPrompt), attachPhotos) != null
                            && text(form(herPrompt), incompatible) != null,
                    "the unsupported ordinary file stays visible in the legacy Her draft");
            onMain(test, () -> {
                View legacy = form(herPrompt);
                View startButton = clickText(legacy, start);
                require(startButton != null && !startButton.isEnabled() && uploads.get() == 1 && starts.get() == 2,
                        "Without advertised file support, an ordinary file cannot start or upload");
                press(button(legacy, android.R.id.button2), "cancel the incompatible draft");
            });
            await(test, () -> form(herPrompt) == null, "closing the legacy Her form");
            supportsFiles.set(true);
            onMain(test, () -> dialog.show(original));
            await(test, () -> text(form(herPrompt), HER_FILE) != null && text(form(herPrompt), attachFiles) != null
                            && text(form(herPrompt), incompatible) == null && enabled(clickText(form(herPrompt), start)),
                    "a refreshed capable Her host accepts the same private ordinary file");
            onMain(test, () -> press(clickText(form(herPrompt), start), "start Her with the exact ordinary file"));
            await(test, () -> completed.get() != null, "the ordinary-file scoped Her session receipt");
            JSONObject fileEnvelope = requested.get(), fileRequest = fileEnvelope.getJSONObject("request");
            JSONArray fileRefs = fileRequest.getJSONArray("attachments");
            require(starts.get() == 3 && uploads.get() == 2 && OWNER.equals(fileEnvelope.opt("ownerId"))
                            && DEVICE.equals(fileEnvelope.opt("deviceKeyId")) && HER_MACHINE.equals(fileRequest.opt("machineId"))
                            && "scratch".equals(fileRequest.opt("projectId")) && "".equals(fileRequest.opt("initialPrompt"))
                            && fileRefs.length() == 1 && fileDigest.equals(fileRefs.getJSONObject(0).opt("blobSha256"))
                            && FILE_SESSION.equals(completed.get().getJSONObject("session").opt("sessionId"))
                            && herAttachments.read().isEmpty() && hasOriginal(attachment),
                    "The advertised path sends only the original ordinary file bytes and clears only its accepted Her draft");
            await(test, () -> form(herPrompt) == null, "closing the completed ordinary-file form");
            onMain(test, () -> {
                JSONObject unavailable = world(DEVICE, project, false);
                current.set(unavailable);
                dialog.show(unavailable);
            });
            await(test, () -> text(form(codingPrompt), ATTACHMENT) != null, "coding form with no eligible Her target");
            onMain(test, () -> {
                View coding = form(codingPrompt);
                View otherRole = tagged(coding, "presence-her");
                require(otherRole == null || !otherRole.isEnabled() || !otherRole.isClickable(),
                        "Remembering Her does not offer a different or unavailable Her target");
                press(button(coding, android.R.id.button2), "cancel New Session");
            });
            await(test, () -> form(codingPrompt) == null, "cancelling the unsent coding form");
            require(starts.get() == 3 && uploads.get() == 2 && hasOriginal(attachment) && unexpected.get() == null,
                    "Cancelling or an unavailable Her role creates no additional session");
        } finally {
            onMain(test, () -> {
                dialog.close();
                sharing.dismiss();
                drafts.flush();
            });
            attachment.remove(attachment.read());
            herAttachments.remove(herAttachments.read());
            recovery.eraseWorkspace(OWNER);
            if (retryDir.isDirectory()) retryDir.delete();
            for (String suffix : List.of("-draft", "-consent", "-catalog", "-defaults")) activity.deleteSharedPreferences(unique + suffix);
            var restore = rolePreferences.edit();
            if (priorRoleSaved) restore.putBoolean(roleKey, priorRole);
            else restore.remove(roleKey);
            if (priorMachine != null) restore.putString(machineKey, priorMachine);
            else restore.remove(machineKey);
            if (priorModel != null) restore.putString(modelKey, priorModel);
            else restore.remove(modelKey);
            restore.commit();
        }
    }

    static void runOffline(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        String unique = "new-session-her-offline-" + UUID.randomUUID();
        var rolePrefs = activity.getSharedPreferences("new-session", Context.MODE_PRIVATE);
        String machineKey = OWNER + "|" + DEVICE + "|her-machine", modelKey = OWNER + "|" + DEVICE + "|her-model|" + HER_MACHINE;
        String previousMachine = rolePrefs.getString(machineKey, null), previousModel = rolePrefs.getString(modelKey, null);
        var consentPrefs = activity.getSharedPreferences(unique + "-consent", Context.MODE_PRIVATE);
        HerSharingConsent sharing = new HerSharingConsent(activity, ui, consentPrefs);
        CodingDrafts drafts = new CodingDrafts(activity.getSharedPreferences(unique + "-draft", Context.MODE_PRIVATE));
        File retryDir = new File(activity.getCacheDir(), unique);
        SessionStartRecovery recovery = new SessionStartRecovery(retryDir);
        JSONObject connected = herWorld(DEVICE, true), offline = herWorld(DEVICE, false), otherDevice = herWorld(OTHER_DEVICE, false);
        AtomicReference<JSONObject> current = new AtomicReference<>(offline);
        AtomicReference<JSONObject> queued = new AtomicReference<>(), submitted = new AtomicReference<>();
        AtomicReference<String> unexpected = new AtomicReference<>();
        AtomicInteger remoteReads = new AtomicInteger(), queues = new AtomicInteger();
        CountDownLatch releaseQueue = new CountDownLatch(1);
        StartSessionDialog dialog = new StartSessionDialog(activity,
                (operation, error) -> unexpected.compareAndSet(null, operation + ": " + error), queued::set,
                new StartProviderCache(activity.getSharedPreferences(unique + "-catalog", Context.MODE_PRIVATE)),
                recovery, new StartSessionDefaults(activity.getSharedPreferences(unique + "-defaults", Context.MODE_PRIVATE)),
                (method, envelope, timeout) -> {
                    JSONObject selected = current.get();
                    if (method.endsWith("/GetStatus")) return selected.getJSONObject("status");
                    JSONObject request = envelope.optJSONObject("request");
                    boolean exact = request != null && OWNER.equals(envelope.opt("ownerId")) && DEVICE.equals(envelope.opt("deviceKeyId"))
                            && HER_MACHINE.equals(request.opt("machineId")) && "scratch".equals(request.opt("projectId"));
                    if (method.endsWith("/ListProvidersScoped")) {
                        remoteReads.incrementAndGet();
                        if (selected == connected && exact) return herCatalog(false);
                        unexpected.compareAndSet(null, "An offline or wrong-scope form attempted a remote catalog read");
                    } else if (method.endsWith("/StartSessionScoped") && selected == offline && exact) {
                        queues.incrementAndGet();
                        submitted.set(request);
                        if (!releaseQueue.await(12, TimeUnit.SECONDS)) throw new IllegalStateException("Fixture queue acknowledgement timed out");
                        return fields("queuedOffline", true, "session", fields("sessionId", OFFLINE_SESSION,
                                "machineId", HER_MACHINE, "projectId", "scratch", "agent", "her",
                                "offlineQueued", true, "status", "SESSION_STATUS_QUEUED"),
                                "initialRun", fields("sessionId", OFFLINE_SESSION, "machineId", HER_MACHINE,
                                        "runId", "run_01arz3ndektsv4rrffq69g5fay", "status", "RUN_STATUS_QUEUED"));
                    }
                    unexpected.compareAndSet(null, "Unexpected offline start RPC: " + method);
                    throw new IllegalStateException("Unexpected offline fixture RPC");
                });
        String prompt = ui.t("Message Her", "发消息给 Her");
        String queue = ui.t("Queue Until It’s Online", "排队等待电脑上线");
        String defaultModel = ui.t("Her’s default", "Her 的默认模型");
        String defaultOffline = ui.t("Computer offline · Her’s default model", "电脑离线 · 使用 Her 的默认模型");
        String verifiedOffline = ui.t("Computer offline · Last verified models", "电脑离线 · 使用上次验证的模型");
        String disclosure = ui.t("Share data with third-party AI?", "要与第三方 AI 分享数据吗？");
        try {
            onMain(test, () -> {
                dialog.setCodingDrafts(drafts);
                dialog.setHerStart(current::get, sharing);
                dialog.showHer(offline, HER_MACHINE);
            });
            await(test, () -> text(form(prompt), defaultOffline) != null && text(form(prompt), defaultModel) != null,
                    "the offline-only default without a prior catalog");
            onMain(test, () -> {
                View form = form(prompt);
                requireDefaultOnly(form, defaultModel, "Known-ready offline Her offers only its own default");
                require(remoteReads.get() == 0, "Opening a no-cache offline form does not fetch a catalog");
                input(form, prompt).setText(OFFLINE_DRAFT);
                press(clickText(form, queue), queue);
            });
            await(test, () -> window(disclosure) != null, "consent for the default offline queue action");
            onMain(test, () -> press(button(window(disclosure), android.R.id.button2), "cancel the default offline queue"));
            await(test, () -> window(disclosure) == null && form(prompt) != null, "the unsent offline draft after cancellation");
            onMain(test, () -> {
                require(queues.get() == 0 && remoteReads.get() == 0 && consentPrefs.getAll().isEmpty(),
                        "Cancelling the default sends nothing and reads no host catalog");
                require(OFFLINE_DRAFT.contentEquals(input(form(prompt), prompt).getText()), "The exact draft survived cancellation");
                current.set(connected);
                dialog.updateWorld(connected);
            });
            pickHerModel(test, ui, prompt, HER_MODEL_NAME);
            int onlineReads = remoteReads.get();
            require(onlineReads == 1, "A real online form verified one exact Her catalog");
            onMain(test, () -> {
                current.set(offline);
                dialog.updateWorld(offline);
            });
            await(test, () -> text(form(prompt), verifiedOffline) != null && text(form(prompt), HER_MODEL_NAME) != null,
                    "verified model retained through the disconnect");
            onMain(test, () -> {
                require(OFFLINE_DRAFT.contentEquals(input(form(prompt), prompt).getText()), "Disconnect preserves the current draft");
                press(clickText(form(prompt), queue), queue);
            });
            await(test, () -> window(disclosure) != null, "consent for the exact cached offline model");
            onMain(test, () -> press(button(window(disclosure), android.R.id.button1), "consent to queue the cached model"));
            await(test, () -> submitted.get() != null, "the exact scope-bound local queue request");
            JSONObject request = submitted.get();
            JSONObject selection = request.optJSONObject("modelSelection");
            require(queues.get() == 1 && remoteReads.get() == onlineReads && unexpected.get() == null
                            && OFFLINE_DRAFT.trim().equals(request.opt("initialPrompt")) && !request.optString("commandId").isEmpty()
                            && selection != null && "her".equals(selection.opt("instanceId")) && HER_MODEL.equals(selection.opt("model"))
                            && !request.has("attachments") && queued.get() == null,
                    "Explicit queue uses only the verified Her model with the selected local scope and no offline catalog RPC");
            SessionStartRecovery.Pending pending = recovery.load(OWNER, DEVICE);
            require(pending != null && OFFLINE_DRAFT.equals(pending.draftText())
                            && request.optString("commandId").equals(pending.commandId()),
                    "An unconfirmed queue keeps the exact original draft and its durable command identity");
            onMain(test, () -> require(OFFLINE_DRAFT.equals(drafts.get(OWNER, HerStartForm.TEXT_DRAFT)),
                    "Acknowledgement must arrive before the unsent Her draft is cleared"));
            releaseQueue.countDown();
            await(test, () -> queued.get() != null && form(prompt) == null, "a confirmed queued Her session");
            JSONObject receipt = queued.get();
            require(HerStartTargets.receipt(receipt, HER_MACHINE) && receipt.optBoolean("queuedOffline")
                            && OFFLINE_SESSION.equals(receipt.getJSONObject("session").opt("sessionId"))
                            && recovery.load(OWNER, DEVICE) == null,
                    "Only the exact queued session receipt completes and clears its pending attempt");
            onMain(test, () -> {
                require(drafts.get(OWNER, HerStartForm.TEXT_DRAFT).isEmpty(), "The acknowledged queue consumes only the sent Her draft");
                current.set(otherDevice);
                dialog.showHer(otherDevice, HER_MACHINE);
            });
            await(test, () -> text(form(prompt), defaultOffline) != null && text(form(prompt), defaultModel) != null,
                    "default-only fallback on the different device");
            onMain(test, () -> {
                requireDefaultOnly(form(prompt), defaultModel, "Another device cannot borrow an exact cached model");
                press(button(form(prompt), android.R.id.button2), "leave the other device's unsent form");
            });
            await(test, () -> form(prompt) == null, "the different device's form to close");
            onMain(test, () -> {
                JSONObject otherMachine = herWorld(DEVICE, false, OTHER_HER_MACHINE);
                current.set(otherMachine);
                dialog.showHer(otherMachine, OTHER_HER_MACHINE);
            });
            await(test, () -> text(form(prompt), defaultOffline) != null && text(form(prompt), defaultModel) != null,
                    "default-only fallback on the other machine with the same display name");
            onMain(test, () -> {
                requireDefaultOnly(form(prompt), defaultModel, "Another machine cannot borrow a catalog from the same-name computer");
                require(remoteReads.get() == onlineReads && queues.get() == 1 && unexpected.get() == null,
                        "Other scopes do not make an offline catalog read or a queue request");
                press(button(form(prompt), android.R.id.button2), "leave the other machine's unsent form");
            });
        } finally {
            releaseQueue.countDown();
            onMain(test, () -> {
                dialog.close();
                sharing.dismiss();
                drafts.flush();
            });
            recovery.eraseWorkspace(OWNER);
            if (retryDir.isDirectory()) retryDir.delete();
            for (String suffix : List.of("-draft", "-consent", "-catalog", "-defaults")) activity.deleteSharedPreferences(unique + suffix);
            var restore = rolePrefs.edit();
            if (previousMachine != null) restore.putString(machineKey, previousMachine);
            else restore.remove(machineKey);
            if (previousModel != null) restore.putString(modelKey, previousModel);
            else restore.remove(modelKey);
            restore.commit();
        }
    }

    private static void requireDefaultOnly(View form, String label, String message) {
        View model = tagged(form, "thread-model");
        require(model instanceof TextView words && label.contentEquals(words.getText()) && !model.isEnabled(), message);
    }

    private static JSONObject herWorld(String device, boolean online) {
        return herWorld(device, online, HER_MACHINE);
    }

    private static JSONObject herWorld(String device, boolean online, String machine) {
        return fields("status", fields("ownerId", OWNER, "deviceKeyId", device, "initialized", true, "relayConnected", true),
                "machines", new JSONArray().put(fields("machineId", machine, "machineName", HER_NAME,
                        "online", online, "unreachable", online ? "" : "offline", "status", fields("paused", false),
                        "her", fields("enabled", true, "running", true, "modelReady", true))),
                "sessions", new JSONArray());
    }

    private static void startHer(Instrumentation test, HermeshUi ui, String hint, String start, String disclosure) {
        pickHerModel(test, ui, hint, HER_MODEL_NAME);
        onMain(test, () -> input(form(hint), hint).setText(HER_TEXT));
        await(test, () -> enabled(clickText(form(hint), start)), "the enabled Her start control");
        onMain(test, () -> press(clickText(form(hint), start), start));
        await(test, () -> window(disclosure) != null, "a fresh AI disclosure");
    }

    private static void pickHerModel(Instrumentation test, HermeshUi ui, String hint, String model) {
        await(test, () -> enabled(tagged(form(hint), "thread-model")), "the Her model catalog");
        onMain(test, () -> press(tagged(form(hint), "thread-model"), "open the native Her model picker"));
        String picker = ui.t("Model", "模型");
        await(test, () -> text(window(picker), model) != null, "the mounted Her model choice");
        onMain(test, () -> chooseListItem(text(window(picker), model)));
        await(test, () -> text(form(hint), model) != null, "the selected Her model");
    }

    private static void chooseListItem(View item) {
        for (View parent = item; parent != null; parent = parent.getParent() instanceof View view ? view : null) {
            if (parent instanceof ListView list) {
                int position = list.getPositionForView(item);
                require(position != AdapterView.INVALID_POSITION && list.performItemClick(item, position, list.getItemIdAtPosition(position)),
                        "Choose the selected Her model from the native list");
                return;
            }
        }
        throw new AssertionError("New Session Her: missing model ListView");
    }

    private static JSONObject world(String device, String project, boolean herReady) {
        return fields("status", fields("ownerId", OWNER, "deviceKeyId", device, "initialized", true, "relayConnected", true),
                "machines", new JSONArray()
                        .put(fields("machineId", CODING_MACHINE, "machineName", CODING_NAME, "online", true))
                        .put(fields("machineId", HER_MACHINE, "machineName", HER_NAME, "online", true,
                                "status", fields("paused", false),
                                "her", fields("enabled", true, "running", true, "modelReady", herReady))),
                "projects", new JSONArray().put(fields("machineId", CODING_MACHINE, "projectId", project,
                        "workspace", "WORKSPACE_IN_PLACE")), "sessions", new JSONArray());
    }

    private static JSONObject catalog() {
        return fields("providers", new JSONArray().put(fields("instanceId", "codex", "displayName", PROVIDER,
                "enabled", true, "installed", true, "authenticated", true, "capabilities", fields("supportsFiles", true))));
    }

    private static JSONObject herCatalog(boolean supportsFiles) {
        return fields("providers", new JSONArray().put(fields("instanceId", "her", "driver", "her", "displayName", "Her",
                "enabled", true, "installed", true, "authenticated", true,
                "capabilities", supportsFiles ? fields("supportsFiles", true) : null,
                "models", new JSONArray().put(fields("slug", HER_MODEL, "name", HER_MODEL_NAME, "isDefault", true)))));
    }

    private static byte[] image() {
        Bitmap pixels = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888);
        try (var output = new ByteArrayOutputStream()) {
            pixels.eraseColor(Color.BLUE);
            require(pixels.compress(Bitmap.CompressFormat.PNG, 100, output), "Encode a real fixture PNG");
            return output.toByteArray();
        } catch (java.io.IOException impossible) {
            throw new AssertionError(impossible);
        } finally {
            pixels.recycle();
        }
    }

    private static void stage(Activity activity, CodingDrafts.AttachmentDraft draft, String name,
                              String mime, byte[] bytes) throws Exception {
        var temp = Files.createTempFile(activity.getCacheDir().toPath(), "new-session-role-", ".tmp");
        try {
            Files.write(temp, bytes);
            require(draft.add(new SessionAttachments.Entry(temp.toFile(), name, mime, bytes.length,
                    SessionAttachments.hash(bytes), bytes.length)), "Stage a private fixture attachment");
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static boolean hasOriginal(CodingDrafts.AttachmentDraft draft) throws Exception {
        List<SessionAttachments.Entry> files = draft.read();
        if (files.size() != 1 || !ATTACHMENT.equals(files.get(0).name) || files.get(0).bytes != BYTES.length) return false;
        try (var data = Files.newInputStream(files.get(0).file.toPath())) {
            return Arrays.equals(data.readNBytes(BYTES.length), BYTES);
        }
    }

    private static View window(String title) {
        return windowWhere(root -> text(root, title) != null);
    }

    private static View form(String hint) {
        return windowWhere(root -> input(root, hint) != null);
    }

    private static View windowWhere(Predicate<View> match) {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int i = windows.size() - 1; i >= 0; i--) {
            View root = windows.get(i);
            if (root.isAttachedToWindow() && root.getWindowVisibility() == View.VISIBLE && match.test(root)) return root;
        }
        return null;
    }

    private static void pressRole(View root, String tag) {
        press(tagged(root, tag), tag);
    }

    private static View tagged(View root, String tag) { return find(root, v -> tag.equals(v.getTag())); }
    private static boolean enabled(View view) { return view != null && view.isEnabled(); }

    private static View button(View root, int id) {
        return root == null ? null : root.findViewById(id);
    }

    private static View text(View root, String label) {
        return find(root, v -> v instanceof TextView t && label.contentEquals(t.getText()));
    }

    private static View clickText(View root, String label) {
        return find(root, v -> v instanceof TextView t && label.contentEquals(t.getText()) && v.isClickable());
    }

    private static EditText input(View root, String hint) {
        return (EditText) find(root, v -> v instanceof EditText e && hint.contentEquals(e.getHint()));
    }

    private static View find(View root, Predicate<View> match) {
        if (root == null || !root.isShown()) return null;
        if (match.test(root)) return root;
        if (root instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View found = find(group.getChildAt(i), match);
            if (found != null) return found;
        }
        return null;
    }

    private static void press(View action, String label) {
        require(action != null && action.isEnabled() && action.performClick(), "Press " + label);
    }

    private static void await(Instrumentation test, BooleanSupplier ready, String phase) {
        long deadline = SystemClock.uptimeMillis() + 4_000;
        boolean[] found = {false};
        do {
            onMain(test, () -> found[0] = ready.getAsBoolean());
            if (found[0]) return;
            SystemClock.sleep(30);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("New Session Her: timed out waiting for " + phase);
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError("New Session Her: " + message);
    }
}
