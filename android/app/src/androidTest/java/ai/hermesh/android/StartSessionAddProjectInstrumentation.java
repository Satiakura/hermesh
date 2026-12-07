package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.os.SystemClock;
import android.text.Editable;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.click;
import static ai.hermesh.android.SessionModelInstrumentation.clickSingleChoice;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Exercises the real New Coding Session dialog and its nested folder/confirmation UI. */
final class StartSessionAddProjectInstrumentation {
    private static final String OWNER = "o_eeeeeeeeeeeeeeeeeeeeeeee";
    private static final String DEVICE = "ffffffffffffffffffffffffffffffffffffffffffffffffffff";
    private static final String ALPHA = "m_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String BETA = "m_bbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String PROJECT = "new-fixture", FOLDER = "/home/fixture/" + PROJECT;
    private static final String CONFLICT = "existing-draft-fixture", CONFLICT_FOLDER = "/home/fixture/" + CONFLICT;
    private static final String DRAFT = "Keep this unsent coding draft";
    private static final String DOCUMENT = "fixture-note.txt", OTHER_DOCUMENT = "previous-draft.txt";

    private record Composer(EditText editor, Editable draft) {}

    static void verify(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        String seed = "new-session-project-test-" + UUID.randomUUID();
        File recoveryDir = new File(activity.getCacheDir(), seed);
        SessionStartRecovery recovery = new SessionStartRecovery(recoveryDir);
        AtomicReference<Throwable> startAttempt = new AtomicReference<>();
        List<JSONObject> writes = new ArrayList<>();
        List<String> projectCalls = new ArrayList<>();
        AtomicReference<EnvironmentSettings.Result> readback = new AtomicReference<>();
        AtomicReference<BooleanSupplier> pickerLease = new AtomicReference<>();
        AtomicReference<Composer> originalComposer = new AtomicReference<>();
        String title = ui.t("New coding session", "新建编码会话");
        String browse = ui.t("Browse folders", "浏览目录");
        String add = ui.t("Add project", "添加项目");
        String plan = ui.t("Plan", "计划");
        String temporary = ui.t("Temporary workspace", "临时工作区");
        String attach = ui.t("Attach files…", "添加附件…");
        String cancel = activity.getString(android.R.string.cancel);
        int titleId = activity.getResources().getIdentifier("alertTitle", "id", "android");
        check(titleId != 0, "The platform alert title could not be identified");
        byte[] note = "exact original attachment".getBytes(StandardCharsets.UTF_8);
        byte[] other = "untouched preexisting attachment".getBytes(StandardCharsets.UTF_8);
        CodingDrafts.AttachmentDraft original = attachmentDraft(activity, "");
        CodingDrafts.AttachmentDraft destination = attachmentDraft(activity, PROJECT);
        CodingDrafts.AttachmentDraft competing = attachmentDraft(activity, CONFLICT);
        boolean[] afterWrite = {false};
        JSONObject world = fields("status", fields("ownerId", OWNER, "deviceKeyId", DEVICE),
                "machines", new JSONArray().put(machine(ALPHA, "Alpha fixture")).put(machine(BETA, "Beta fixture")));
        StartSessionDialog dialog = new StartSessionDialog(activity,
                (operation, details) -> startAttempt.set(new AssertionError(details)),
                receipt -> startAttempt.set(new AssertionError("Registering a folder started a coding session")),
                new StartProviderCache(activity.getSharedPreferences(seed + "-catalog", Context.MODE_PRIVATE)),
                recovery, new StartSessionDefaults(activity.getSharedPreferences(seed, Context.MODE_PRIVATE)),
                (method, request, timeout) -> {
                    if (method.endsWith("/GetStatus")) return world.getJSONObject("status");
                    if (method.endsWith("/ListProvidersScoped")) {
                        return fields("providers", new JSONArray().put(fields("instanceId", "codex",
                                "displayName", "Fixture coding agent", "enabled", true, "installed", true,
                                "authenticated", true, "capabilities", fields("supportsFiles", true))));
                    }
                    AssertionError unexpected = new AssertionError("Unexpected new-session RPC: " + method);
                    startAttempt.set(unexpected);
                    throw unexpected;
                });
        dialog.setProjectAdder((owner, device, machine, projects, current, added) -> {
            check(OWNER.equals(owner) && DEVICE.equals(device) && BETA.equals(machine.optString("machineId"))
                            && (projects.length() == 0 || (projects.length() == 1
                            && BETA.equals(projects.optJSONObject(0).optString("machineId"))
                            && CONFLICT.equals(projects.optJSONObject(0).optString("projectId")))),
                    "folder picker was not bound to the selected computer");
            pickerLease.set(current);
            return EnvironmentSettings.showProjectPicker(activity, machine, projects, (method, params, result) -> {
                check(BETA.equals(params.optString("machineId")), "a nested RPC targeted a different computer");
                switch (method) {
                    case "ListMachineFolders" -> {
                        projectCalls.add("folders " + params.optString("path"));
                        if ("~".equals(params.optString("path"))) {
                            result.complete(fields("path", "~", "fullPath", "/home/fixture",
                                    "folders", new JSONArray().put(fields("name", PROJECT, "path", FOLDER))
                                            .put(fields("name", CONFLICT, "path", CONFLICT_FOLDER))), null);
                        } else {
                            String path = params.optString("path");
                            check(FOLDER.equals(path) || CONFLICT_FOLDER.equals(path), "the selected folder was lost");
                            result.complete(fields("path", path, "fullPath", path), null);
                        }
                    }
                    case "ListProjects" -> {
                        projectCalls.add(afterWrite[0] ? "readback" : "preflight");
                        if (afterWrite[0]) {
                            check(readback.compareAndSet(null, result), "unexpected duplicate readback");
                            afterWrite[0] = false;
                        } else {
                            result.complete(new JSONObject(), null); // no registrations on Beta yet
                        }
                    }
                    case "AddProject" -> {
                        projectCalls.add("add " + params.optString("path"));
                        String id = params.optString("projectId");
                        check((PROJECT.equals(id) && FOLDER.equals(params.optString("path"))
                                || CONFLICT.equals(id) && CONFLICT_FOLDER.equals(params.optString("path")))
                                && "WORKSPACE_IN_PLACE".equals(params.optString("workspace"))
                                && params.optString("defaultBaseRef").isEmpty(), "written project differs from reviewed folder");
                        writes.add(params);
                        afterWrite[0] = true;
                        result.complete(new JSONObject(), null);
                    }
                    default -> throw new AssertionError("Unexpected project RPC: " + method);
                }
            }, (target, project, result) -> {
                check(BETA.equals(target) && (PROJECT.equals(project) || CONFLICT.equals(project)),
                        "grant disclosure was for a different project");
                result.complete(fields("allProjects", new JSONArray(), "namedProject", new JSONArray()), null);
            }, current, added);
        });

        try {
            stage(activity, original, DOCUMENT, note);
            stage(activity, competing, OTHER_DOCUMENT, other);
            onMain(test, () -> dialog.show(world));
            click(test, title, "Alpha fixture");
            clickSingleChoice(test, ui.t("Execution machine", "执行机器"), "Beta fixture");
            click(test, title, ui.t("Code", "编码"));
            clickSingleChoice(test, ui.t("Interaction mode", "交互模式"), plan);
            await(test, title, "Fixture coding agent");
            await(test, title, DOCUMENT);
            await(test, title, attach);
            onMain(test, () -> {
                EditText editor = editor(title);
                check(editor.requestFocus(), "the composer did not enter editing mode");
                editor.setText(DRAFT);
                editor.setSelection(7);
                check(editor.getSelectionStart() == 7 && editor.getSelectionEnd() == 7,
                        "the fixture did not place its initial caret");
                originalComposer.set(new Composer(editor, editor.getText()));
                View picker = focused(title, view -> view instanceof TextView text && attach.contentEquals(text.getText()));
                check(picker != null && picker.isEnabled(), "the real document picker affordance should be enabled");
            });

            openReview(test, ui, title, browse, temporary, PROJECT);
            onMain(test, () -> check(writes.isEmpty(), "opening the Add confirmation wrote a project"));
            pressConfirmation(test, titleId, add, FOLDER, android.R.id.button1, add, pickerLease);
            completeRegistration(test, writes, readback, 1, FOLDER, registered(PROJECT, FOLDER + "-wrong"),
                    projectCalls, pickerLease);
            await(test, add, ui.t("Could not verify the added project. Check the computer before retrying.",
                    "无法核验已添加的项目。请先检查这台电脑，再重试。"));
            pressConfirmation(test, titleId, add, FOLDER, android.R.id.button2, cancel, pickerLease);
            click(test, browse, cancel);
            assertDraft(test, title, temporary, plan, originalComposer.get());
            check(hasBytes(original, DOCUMENT, note) && !destination.hasFiles(), "wrong receipt moved attachment data");

            openReview(test, ui, title, browse, temporary, CONFLICT);
            pressConfirmation(test, titleId, add, CONFLICT_FOLDER, android.R.id.button1, add, pickerLease);
            completeRegistration(test, writes, readback, 2, CONFLICT_FOLDER, registered(CONFLICT, CONFLICT_FOLDER),
                    projectCalls, pickerLease);
            assertDraft(test, title, temporary, plan, originalComposer.get());
            await(test, title, ui.t("Project added. Your draft stayed here because its attachments could not be moved.",
                    "项目已添加。附件未能移动，草稿仍保留在这里。"));
            check(hasBytes(original, DOCUMENT, note) && hasBytes(competing, OTHER_DOCUMENT, other),
                    "a conflicting target replaced or removed a staged file");

            openReview(test, ui, title, browse, temporary, PROJECT);
            pressConfirmation(test, titleId, add, FOLDER, android.R.id.button1, add, pickerLease);
            completeRegistration(test, writes, readback, 3, FOLDER, registered(PROJECT, FOLDER), projectCalls, pickerLease);
            assertDraft(test, title, PROJECT, plan, originalComposer.get());
            await(test, title, attach);
            check(!original.hasFiles() && hasBytes(destination, DOCUMENT, note)
                            && hasBytes(competing, OTHER_DOCUMENT, other), "live draft did not move exactly once");
            check(startAttempt.get() == null, "the project workflow dispatched an unrelated RPC");
        } finally {
            onMain(test, dialog::close);
            recovery.eraseWorkspace(OWNER);
            original.remove(original.read());
            destination.remove(destination.read());
            competing.remove(competing.read());
            if (recoveryDir.isDirectory()) recoveryDir.delete();
            activity.deleteSharedPreferences(seed);
            activity.deleteSharedPreferences(seed + "-catalog");
        }
    }

    private static void openReview(Instrumentation test, HermeshUi ui, String form, String browse,
                                   String temporary, String project) {
        click(test, form, temporary);
        clickSingleChoice(test, ui.t("Project", "项目"), ui.t("Add project…", "添加项目…"));
        click(test, browse, project + " ›");
        click(test, browse, ui.t("Choose this folder", "选择此目录"));
    }

    private static void pressConfirmation(Instrumentation test, int titleId, String title, String path, int id,
                                          String label, AtomicReference<BooleanSupplier> pickerLease) {
        long deadline = SystemClock.uptimeMillis() + 4_000;
        do {
            boolean[] pressed = {false};
            onMain(test, () -> {
                List<View> windows = WindowInspector.getGlobalWindowViews();
                for (int i = windows.size() - 1; i >= 0; i--) {
                    View root = windows.get(i);
                    if (!root.isAttachedToWindow() || !root.isShown() || !root.hasWindowFocus()
                            || !(root.findViewById(titleId) instanceof TextView heading) || !heading.isShown()
                            || !title.contentEquals(heading.getText())
                            || find(root, view -> view instanceof TextView text && path.contentEquals(text.getText())) == null
                            || !(root.findViewById(id) instanceof Button button) || !button.isShown() || !button.isLaidOut()
                            || !button.isEnabled() || !label.contentEquals(button.getText())) continue;
                    check(id != android.R.id.button1 || leaseCurrent(pickerLease),
                            "The selected project's picker lease had expired before confirming " + path);
                    check(button.performClick(), "The exact confirmation button did not handle " + label + " for " + path);
                    pressed[0] = true;
                    return;
                }
            });
            if (pressed[0]) return;
            SystemClock.sleep(35);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Could not activate “" + label + "” in the focused confirmation for " + path);
    }

    private static void completeRegistration(Instrumentation test, List<JSONObject> writes,
            AtomicReference<EnvironmentSettings.Result> readback, int expected, String path, JSONObject reply,
            List<String> projectCalls, AtomicReference<BooleanSupplier> pickerLease) {
        long deadline = SystemClock.uptimeMillis() + 4_000;
        int[] count = {0};
        do {
            boolean[] completed = {false};
            onMain(test, () -> {
                count[0] = writes.size();
                check(count[0] <= expected, "The confirmation sent more than one Add for " + path);
                if (count[0] != expected || readback.get() == null) return;
                check(path.equals(writes.get(expected - 1).optString("path")), "The confirmation added a different folder");
                complete(readback.getAndSet(null), reply);
                completed[0] = true;
            });
            if (completed[0]) return;
            SystemClock.sleep(35);
        } while (SystemClock.uptimeMillis() < deadline);
        var diagnostic = new AtomicReference<String>();
        onMain(test, () -> diagnostic.set("picker lease current=" + leaseCurrent(pickerLease)
                + ", readback pending=" + (readback.get() != null) + ", calls=" + projectCalls));
        throw new AssertionError("No readback after Add for " + path + " (writes " + count[0] + "/" + expected
                + ", " + diagnostic.get() + ")");
    }

    private static boolean leaseCurrent(AtomicReference<BooleanSupplier> pickerLease) {
        BooleanSupplier current = pickerLease.get();
        return current != null && current.getAsBoolean();
    }

    private static void assertDraft(Instrumentation test, String title, String project, String plan, Composer original) {
        await(test, title, project);
        await(test, title, "Beta fixture");
        await(test, title, plan);
        await(test, title, DOCUMENT);
        onMain(test, () -> {
            EditText editor = editor(title);
            // Android/IME may update native selection when focus moves between Dialog windows.
            // The app must retain the live editor and its exact unsent draft across that handoff.
            check(editor == original.editor() && editor.getText() == original.draft(), "the original composer was replaced");
            check(DRAFT.contentEquals(editor.getText()), "the unsent composer draft changed");
        });
    }

    private static JSONObject machine(String id, String name) {
        return fields("machineId", id, "machineName", name, "online", true);
    }

    private static JSONObject registered(String project, String path) {
        return fields("machineId", BETA, "projectId", project, "path", path, "workspace", "WORKSPACE_IN_PLACE");
    }

    private static CodingDrafts.AttachmentDraft attachmentDraft(Activity activity, String project) {
        return CodingDrafts.AttachmentDraft.open(activity.getNoBackupFilesDir(), OWNER, StartSessionDialog.draftKey(BETA, project));
    }

    private static void stage(Activity activity, CodingDrafts.AttachmentDraft draft, String name, byte[] bytes) throws Exception {
        var staged = Files.createTempFile(activity.getCacheDir().toPath(), "start-test-", ".tmp");
        try {
            Files.write(staged, bytes);
            check(draft.add(new SessionAttachments.Entry(staged.toFile(), name, "text/plain", bytes.length,
                    SessionAttachments.hash(bytes), bytes.length)), "could not stage a fixture file");
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    private static boolean hasBytes(CodingDrafts.AttachmentDraft draft, String name, byte[] expected) throws Exception {
        var entries = draft.read();
        if (entries.size() != 1 || !name.equals(entries.get(0).name) || entries.get(0).bytes != expected.length) return false;
        try (var file = Files.newInputStream(entries.get(0).file.toPath())) {
            return Arrays.equals(file.readNBytes(expected.length), expected);
        }
    }

    private static void complete(EnvironmentSettings.Result pending, JSONObject row) {
        pending.complete(fields("projects", new JSONArray().put(row)), null);
    }

    private static EditText editor(String title) {
        View found = focused(title, view -> view instanceof EditText);
        check(found != null, "the original task editor is missing");
        return (EditText) found;
    }

    private static void await(Instrumentation test, String title, String label) {
        long deadline = SystemClock.uptimeMillis() + 4_000;
        do {
            boolean[] shown = {false};
            onMain(test, () -> shown[0] = focused(title,
                    view -> view instanceof TextView text && label.contentEquals(text.getText())) != null);
            if (shown[0]) return;
            SystemClock.sleep(35);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Could not see “" + label + "” in “" + title + "”");
    }

    private static View focused(String title, Predicate<View> condition) {
        return WindowInspector.getGlobalWindowViews().stream()
                .filter(root -> root.hasWindowFocus()
                        && find(root, view -> view instanceof TextView text && title.contentEquals(text.getText())) != null)
                .map(root -> find(root, condition)).filter(view -> view != null).findFirst().orElse(null);
    }

    private static View find(View view, Predicate<View> condition) {
        if (view.getVisibility() != View.VISIBLE) return null;
        if (condition.test(view)) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = find(group.getChildAt(i), condition);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void check(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
    }
}
