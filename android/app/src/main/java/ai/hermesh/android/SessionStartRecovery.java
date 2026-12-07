package ai.hermesh.android;

import android.content.Context;
import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.List;

/** One unacknowledged start per trusted profile; nothing is sent without user action. */
final class SessionStartRecovery {
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final int MAX_RECORD_BYTES = 4 * MAX_BYTES;
    private static final Object LOCK = new Object();
    private final File directory;

    SessionStartRecovery(Context context) {
        this(new File(context.getNoBackupFilesDir(), "session-starts"));
    }

    SessionStartRecovery(File directory) {
        this.directory = directory;
    }

    Pending load(String owner, String device) throws IOException {
        synchronized (LOCK) {
            AtomicFile file = file(owner, device);
            byte[] data;
            try {
                data = file.readFully();
            } catch (FileNotFoundException absent) {
                return null;
            }
            if (data.length > MAX_RECORD_BYTES) throw new IOException("The pending session start is too large.");
            String raw = new String(data, StandardCharsets.UTF_8);
            try {
                JSONObject record = new JSONObject(raw);
                if (!record.has("payload")) return parse(owner, device, raw, null, List.of());
                JSONArray ids = record.getJSONArray("attachmentDraftIds");
                List<String> draftIds = new ArrayList<>();
                for (int i = 0; i < ids.length(); i++) draftIds.add(ids.getString(i));
                return parse(owner, device, record.getString("payload"),
                        record.isNull("draftText") ? null : record.getString("draftText"), draftIds);
            } catch (JSONException invalid) {
                throw new IOException("Could not read the pending session start.", invalid);
            }
        }
    }

    Pending record(String owner, String device, JSONObject exactStartRequest) throws IOException {
        return record(owner, device, exactStartRequest, null, List.of());
    }

    Pending record(String owner, String device, JSONObject exactStartRequest, String draftText,
                   List<String> attachmentDraftIds) throws IOException {
        String payload = exactStartRequest.toString();
        if (payload.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            throw new IOException("The pending session start is too large.");
        }
        Pending next = parse(owner, device, payload, draftText, attachmentDraftIds);
        byte[] data;
        try {
            data = new JSONObject().put("payload", payload).put("draftText", draftText)
                    .put("attachmentDraftIds", new JSONArray(attachmentDraftIds)).toString()
                    .getBytes(StandardCharsets.UTF_8);
        } catch (JSONException invalid) {
            throw new IOException("Could not save the pending session start.", invalid);
        }
        if (data.length > MAX_RECORD_BYTES) throw new IOException("The pending session start is too large.");
        synchronized (LOCK) {
            Pending prior = load(owner, device);
            if (prior != null) {
                if (prior.payload.equals(payload)) return prior;
                throw new IOException("Retry or forget the previous session start first.");
            }
            AtomicFile file = file(owner, device);
            FileOutputStream output = file.startWrite();
            try {
                output.write(data);
                file.finishWrite(output);
            } catch (IOException error) {
                file.failWrite(output);
                throw error;
            }
            Pending saved = load(owner, device);
            if (saved == null || !saved.payload.equals(next.payload)) {
                throw new IOException("Could not keep the session start for recovery.");
            }
            return saved;
        }
    }

    void clear(String owner, String device, String commandId) throws IOException {
        synchronized (LOCK) {
            Pending prior = load(owner, device);
            if (prior != null && prior.commandId.equals(commandId)) {
                file(owner, device).delete();
                if (load(owner, device) != null) throw new IOException("Could not remove the pending session start.");
            }
        }
    }

    boolean eraseWorkspace(String owner) {
        synchronized (LOCK) {
            if (!directory.exists()) return true;
            File[] files = directory.listFiles();
            if (files == null) return false;
            boolean complete = true;
            for (File candidate : files) {
                String name = candidate.getName();
                if (name.startsWith(owner + "_")
                        && name.substring(owner.length() + 1).matches("[a-z2-7]{52}\\.json(?:\\.new|\\.bak)?")
                        && Files.isRegularFile(candidate.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    complete &= candidate.delete();
                }
            }
            return complete;
        }
    }

    private AtomicFile file(String owner, String device) throws IOException {
        if (!owner.matches("o_[a-z2-7]{24}") || !device.matches("[a-z2-7]{52}")) {
            throw new IOException("The trusted workspace is unavailable.");
        }
        return new AtomicFile(new File(directory, owner + "_" + device + ".json"));
    }

    private static Pending parse(String owner, String device, String payload, String draftText,
                                 List<String> attachmentDraftIds) throws IOException {
        try {
            JSONObject request = new JSONObject(payload);
            String command = request.getString("commandId");
            String machine = request.getString("machineId");
            String project = request.getString("projectId");
            if (!command.matches("[a-zA-Z0-9_-]{1,128}") || !machine.matches("m_[a-z2-7]{24}")
                    || project.isEmpty()) {
                throw new IOException("The pending session start has no valid target.");
            }
            if (attachmentDraftIds.size() > SessionAttachments.MAX_COUNT ||
                    attachmentDraftIds.stream().anyMatch(id -> !id.matches("[0-9a-f]{16}-[0-9a-f-]{36}\\.draft"))) {
                throw new IOException("The pending start has invalid attachment draft IDs.");
            }
            return new Pending(owner, device, command, machine, project, payload, draftText, List.copyOf(attachmentDraftIds));
        } catch (JSONException error) {
            throw new IOException("Could not read the pending session start.", error);
        }
    }

    record Pending(String owner, String device, String commandId, String machineId, String projectId, String payload,
                   String draftText, List<String> attachmentDraftIds) {
        JSONObject request() throws JSONException { return new JSONObject(payload); }
        @Override public String toString() { return "SessionStartRecovery.Pending"; }
    }
}
