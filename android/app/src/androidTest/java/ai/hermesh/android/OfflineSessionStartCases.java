package ai.hermesh.android;

import android.content.Context;
import android.content.ContextWrapper;

import org.json.JSONObject;

import java.io.File;
import java.nio.file.Files;
import java.util.List;

/** Offline form and start receipt contracts without changing a paired workspace. */
final class OfflineSessionStartCases {
    static void run(Context context) throws Exception {
        JSONObject live = new JSONObject("""
                {"providers":[
                  {"instanceId":"codex-acp","driver":"acp","acpFlavor":"codex","displayName":"Codex",
                   "enabled":true,"installed":true,"authenticated":true,
                   "binaryPath":"/private/bin","launchArgs":["--secret"],"redactedEnv":{"TOKEN":"private"},
                   "capabilities":{"supportsImages":true,"supportsFiles":true,
                                   "supportedRuntimeModes":["RUNTIME_MODE_AUTO_EDITS"]},
                   "models":[{"slug":"large","isDefault":true,"optionDescriptors":[
                     {"id":"effort","type":"OPTION_DESCRIPTOR_TYPE_SELECT","role":"reasoning",
                      "currentValue":{"stringValue":"medium"},"choices":[{"id":"medium"},{"id":"high"}]},
                     {"id":"style","type":"OPTION_DESCRIPTOR_TYPE_SELECT",
                      "currentValue":{"stringValue":"balanced"},"choices":[{"id":"balanced"},{"id":"concise"}]},
                     {"id":"fast","type":"OPTION_DESCRIPTOR_TYPE_BOOLEAN","currentValue":{"boolValue":false}}]}]},
                  {"instanceId":"her","enabled":true,"installed":true,"authenticated":true},
                  {"instanceId":"disabled","enabled":false,"installed":true,"authenticated":true}]}
                """);
        JSONObject project = new JSONObject("{\"agents\":[\"codex\"]}");
        JSONObject cached = StartProviderCache.snapshot(live);
        var offlineProviders = StartSessionDialog.readyProviders(cached, project);
        require(offlineProviders.size() == 1, "The offline catalog still respects the project's allowed agents");
        JSONObject provider = offlineProviders.get(0);
        JSONObject model = StartSessionDialog.modelEntry(StartSessionDialog.rows(provider, "models"), "");
        JSONObject onlineModel = live.getJSONArray("providers").getJSONObject(0).getJSONArray("models").getJSONObject(0);
        JSONObject onlineSelection = StartSessionDialog.modelSelection("codex-acp", true, onlineModel, "high");
        JSONObject offlineSelection = StartSessionDialog.modelSelection("codex-acp", true, model, "high");
        JSONObject options = offlineSelection.getJSONObject("options");
        require(onlineSelection.toString().equals(offlineSelection.toString())
                        && !options.getJSONObject("fast").getBoolean("boolValue"),
                "A cached concrete model builds the same typed boolean and select options as a live model");
        require(StartSessionDialog.readyProviders(cached, new JSONObject("{\"agents\":[\"gemini\"]}")).isEmpty(),
                "A catalog cannot bypass a project's changed allow list");
        require(!cached.toString().contains("private") && !cached.toString().contains("--secret")
                        && !provider.getJSONObject("capabilities").has("supportedRuntimeModes")
                        && provider.getJSONObject("capabilities").getBoolean("supportsFiles"),
                "Keep attachment capability but no launch configuration or cached permission expansion");
        String key = StartProviderCache.key("owner", "device", "machine", "project");
        require(!key.equals(StartProviderCache.key("other", "device", "machine", "project"))
                        && !key.equals(StartProviderCache.key("owner", "other", "machine", "project"))
                        && !key.equals(StartProviderCache.key("owner", "device", "other", "project"))
                        && !key.equals(StartProviderCache.key("owner", "device", "machine", "scratch")),
                "No catalog can be reused across a profile, machine, project or scratch target");
        require(StartSessionDialog.offlineTarget(new JSONObject("{\"machineId\":\"first\",\"unreachable\":\"offline\"}"))
                        && !StartSessionDialog.offlineTarget(new JSONObject(
                            "{\"machineId\":\"first\",\"status\":{\"paused\":true}}"))
                        && !StartSessionDialog.offlineTarget(new JSONObject(
                            "{\"machineId\":\"first\",\"online\":true,\"unreachable\":\"permission denied\"}")),
                "An offline target is eligible only if the paired machine is not paused or known unauthorized");

        JSONObject receipt = new JSONObject("""
                {"queuedOffline":true,"session":{"machineId":"first","projectId":"project","sessionId":"provisional"}}
                """);
        require(StartSessionDialog.validReceipt(receipt, "first", "project")
                        && !StartSessionDialog.validReceipt(receipt, "second", "project")
                        && !StartSessionDialog.validReceipt(receipt, "first", "scratch")
                        && !StartSessionDialog.validReceipt(new JSONObject("{\"queuedOffline\":true}"), "first", "project"),
                "Offline queue success needs the exact target and a real provisional session ID");
        checkRecovery(context);
    }

    private static void checkRecovery(Context context) throws Exception {
        File fixture = Files.createTempDirectory(context.getCacheDir().toPath(), "offline-session-start").toFile();
        Context isolated = new ContextWrapper(context) {
            @Override public File getNoBackupFilesDir() { return fixture; }
        };
        String owner = "o_aaaaaaaaaaaaaaaaaaaaaaaa";
        String device = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
        String draft = "  Build the patch  \n";
        String id = "0000000000000001-abcdefff-9999-4444-aaaa-0123456789ab.draft";
        String command = "offline-start-fixture";
        JSONObject request = new JSONObject().put("commandId", command)
                .put("machineId", "m_cccccccccccccccccccccccc").put("projectId", "scratch")
                .put("initialPrompt", draft.trim());
        String original = request.toString();
        SessionStartRecovery recovery = new SessionStartRecovery(isolated);
        try {
            recovery.record(owner, device, request, draft, List.of(id));
            request.put("initialPrompt", "unrelated draft");
            SessionStartRecovery.Pending reopened = new SessionStartRecovery(isolated).load(owner, device);
            require(reopened != null && draft.equals(reopened.draftText())
                            && reopened.attachmentDraftIds().equals(List.of(id)),
                    "Recovery preserves the exact untrimmed prompt and local attachment IDs after reopening");
            require(original.equals(reopened.request().toString())
                            && !reopened.request().has("draftText") && !reopened.request().has("attachmentDraftIds"),
                    "Local cleanup metadata stays outside the original wire request");
            recovery.clear(owner, device, "another-command");
            require(recovery.load(owner, device) != null,
                    "Acknowledging a different command cannot clear the pending start");
            recovery.clear(owner, device, command);
            require(recovery.load(owner, device) == null, "Acknowledging the exact command clears its stored retry");
        } finally {
            recovery.clear(owner, device, command);
            Files.deleteIfExists(new File(fixture, "session-starts").toPath());
            Files.delete(fixture.toPath());
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError("Offline new session: " + message);
    }
}
