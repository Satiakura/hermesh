package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.net.Uri;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.TextView;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.json.JSONArray;
import org.json.JSONObject;

final class HerSkillsInstrumentation {
    private record Call(String ref, HerService.SettingsResult completion) {}
    private record FileCall(String ref, String file, HerService.SettingsResult completion) {}
    private record Write(String ref, boolean before, boolean after, HerService.SettingsResult completion) {}
    private record ArchiveCall(String ref, String operation, HerService.SettingsResult completion) {}
    private static final String REF = String.join("", Collections.nCopies(32, "ab"));
    private static final String OTHER = String.join("", Collections.nCopies(32, "bc"));
    private static final String REMOVE = String.join("", Collections.nCopies(32, "cd"));
    private static final String FILE = String.join("", Collections.nCopies(32, "de"));
    private static final String MANIFEST = String.join("", Collections.nCopies(32, "ef"));
    private static final String INSTRUCTIONS = "# Plan\nKeep this preview as plain text.", ADJUSTABLE = "Fixture planning";

    static void verify(Instrumentation test, Activity activity) {
        JSONObject catalog = new JSONObject(Map.of("enabled", false, "skills", new JSONArray()
                .put(row("Fixture planning", "system", "active", REF))
                .put(row("Unplugged fixture", "extra", "disabled", ""))
                .put(row("Broken fixture", "user", "invalid", REF))
                .put(row("Project secret", "project", "active", REF))));
        JSONObject good = new JSONObject(Map.of("ref", REF, "text", INSTRUCTIONS, "truncated", true));
        JSONObject wrong = new JSONObject(Map.of("ref", OTHER, "text", "Other computer's instructions"));
        test.runOnMainSync(() -> {
            HermeshUi ui = new HermeshUi(activity);
            List<Call> calls = new ArrayList<>();
            HerSkillsPanel panel = new HerSkillsPanel(activity, ui, true, true, true,
                    (ref, completion) -> calls.add(new Call(ref, completion)));
            try {
                panel.show();
                require(calls.size() == 1 && calls.get(0).ref.isEmpty(), "Read an environment catalog first");
                calls.get(0).completion.complete(catalog, null);
                require(find(ui.t("Installed", "已安装")) != null
                        && find(ui.t("Configured Paths", "配置目录")) != null
                        && find(ui.t("Built In", "内置")) != null
                        && find(ui.t("Skills are turned off on this computer.", "这台电脑上的技能已关闭。")) != null
                        && find("Project secret") == null && !find("Broken fixture").isClickable(),
                        "Show only categorized environment skills and never open a broken skill");
                click("Fixture planning");
                require(calls.size() == 2 && REF.equals(calls.get(1).ref), "Only the selected opaque reference is read");
                click(ui.t("Back to skills", "返回技能列表"));
                calls.get(1).completion.complete(good, null);
                require(find(INSTRUCTIONS) == null, "A late preview cannot replace the skills list");
                click("Fixture planning");
                calls.get(2).completion.complete(wrong, null);
                require(find("Other computer's instructions") == null, "An unrelated preview must not appear");
                click(ui.t("Back to skills", "返回技能列表"));
                click("Fixture planning");
                calls.get(3).completion.complete(good, null);
                require(find(INSTRUCTIONS) != null && find(INSTRUCTIONS).isTextSelectable()
                        && find(ui.t("This preview was shortened.", "此预览已截短。")) != null,
                        "The exact selected manifest is selectable plain text with a truncation note");
                panel.update(false, true, true);
                require(find(INSTRUCTIONS) == null && calls.size() == 4, "Disconnecting clears the manifest without a new call");
                panel.update(true, false, false);
                require(calls.size() == 4 && find(ui.t("Update Her on this computer to view its skills.",
                        "请更新这台电脑上的 Her，再查看技能。")) != null, "Old hosts require an update");
            } finally {
                panel.dismiss();
            }
        });
        verifyMutation(test, activity);
        verifyDetailsAndRemoval(test, activity);
        verifyArchive(test, activity);
    }

    private static void verifyArchive(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        String upload = ui.t("Upload skill archive", "上传技能压缩包"), installed = ui.t("Skill installed.", "技能已安装。");
        String add = ui.t("Add", "添加"), replace = ui.t("Replace", "替换"), cancel = activity.getString(android.R.string.cancel);
        String archiveName = "review-archive", target = "~/.her/skills/review-archive";
        JSONObject empty = new JSONObject(Map.of("enabled", true, "skills", new JSONArray()));
        JSONObject hasSkill = new JSONObject(Map.of("enabled", true, "skills",
                new JSONArray().put(row(archiveName, "user", "active", REF))));
        List<Call> reads = new ArrayList<>();
        AtomicReference<Intent> pendingPick = new AtomicReference<>();
        AtomicReference<ArchiveCall> prepare = new AtomicReference<>(), commit = new AtomicReference<>();
        JSONObject ack = new JSONObject(Map.of("token", REMOVE, "name", archiveName, "installed", true, "ref", REF));
        HerSkillsPanel.Access access = new HerSkillsPanel.Access(true, true, true, false, false, false, true);
        HerSkillsPanel sheet = new HerSkillsPanel(activity, ui, "Fixture host",
                new HerSkillsPanel.Access(true, true, true, false, false, false),
                (ref, done) -> reads.add(new Call(ref, done)), null, null, null, null);
        Path staging = null, source = null, invalid = null;
        try {
            staging = Files.createTempDirectory(activity.getCacheDir().toPath(), "her-skill-stage-test");
            Path providerRoot = Files.createDirectories(activity.getCacheDir().toPath().resolve("session-share"));
            source = Files.createTempFile(providerRoot, "her-skill-fixture", ".SKILL");
            invalid = Files.createTempFile(providerRoot, "her-skill-fixture", ".txt");
            try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(source))) {
                out.putNextEntry(new ZipEntry("SKILL.md"));
                out.write("""
                        ---
                        name: review-archive
                        description: Fixture archive for review.
                        ---
                        """.getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
            byte[] original = Files.readAllBytes(source);
            Uri picked = archiveUri(activity, source), refused = archiveUri(activity, invalid);
            HerSkillArchive flow = new HerSkillArchive(activity, ui, "Fixture host", staging, pendingPick::set,
                    (ref, ext, done) -> {
                        require(prepare.compareAndSet(null, new ArchiveCall(ref, ext, done)), "Only one skill archive is prepared");
                    }, (token, decision, done) -> {
                        require(commit.compareAndSet(null, new ArchiveCall(token, decision, done)), "Do not issue a duplicate archive commit");
                    }, sheet::archiveChanged, sheet::refreshInstallation);
            test.runOnMainSync(() -> {
                sheet.setArchive(flow);
                sheet.show();
                finishRead(reads, empty);
                require(find(upload) == null, "An older host does not offer unsupported archive installation");
                sheet.update(access);
                click(upload);
                Intent request = pendingPick.getAndSet(null);
                require(request != null && Intent.ACTION_OPEN_DOCUMENT.equals(request.getAction())
                        && request.hasCategory(Intent.CATEGORY_OPENABLE)
                        && (request.getFlags() & Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) == 0,
                        "Use the system document picker without asking for a persisted grant");
                flow.background();
                require(flow.pickerPending(), "Opening the system picker must not invalidate its pending selection");
                flow.selected(null);
                require(!flow.pickerPending() && prepare.get() == null && commit.get() == null,
                        "Canceling the picker must release the handoff without preparing or installing");
                click(upload);
                flow.selected(refused);
            });
            String chooseArchive = ui.t("Choose a readable .zip or .skill archive no larger than 50 MB.",
                    "请选择能读取且不超过 50 MB 的 .zip 或 .skill 压缩包。");
            await(() -> find(chooseArchive) != null, "Reject a non-archive file picked from a content provider");
            require(prepare.get() == null, "An unsupported extension never leaves the device");
            test.runOnMainSync(() -> {
                click(upload);
                flow.selected(picked);
            });
            await(() -> prepare.get() != null, "Stage the selected archive");
            ArchiveCall first = prepare.getAndSet(null);
            require(first.ref.matches("[0-9a-f]{32}") && "skill".equals(first.operation)
                            && Arrays.equals(original, Files.readAllBytes(staging.resolve(first.ref + ".skill"))),
                    "Copy the real ContentResolver stream to an opaque short-lived private file");
            test.runOnMainSync(() -> {
                first.completion.complete(archiveReview(archiveName, target, "add"), null);
                require(find(add) != null && find(archiveName) != null && find(ui.t("Folder: ", "文件夹：") + target) != null
                                && commit.get() == null, "The review shows skill and destination before Add");
                click(cancel);
            });
            await(() -> find(upload) != null, "Cancel returns to the skills list");
            Path firstStage = staging.resolve(first.ref + ".skill");
            await(() -> !Files.exists(firstStage), "The private copy is removed after preflight");
            require(commit.get() == null, "Cancel never installs");
            test.runOnMainSync(() -> {
                click(upload);
                flow.selected(picked);
            });
            await(() -> prepare.get() != null, "Stage a replacement candidate");
            test.runOnMainSync(() -> {
                prepare.getAndSet(null).completion.complete(archiveReview(archiveName, target, "replace"), null);
                require(find(replace) != null && find(add) == null
                                && find(ui.t("A skill already uses this folder. Replace keeps the old skill in the computer’s Trash or Her’s recovery folder.",
                                    "此文件夹已有技能。替换会将原技能保留在电脑的回收站或 Her 的恢复目录中。")) != null,
                        "An occupied folder explains recovery and requires Replace rather than Add");
                View obsolete = find(replace);
                flow.background();
                obsolete.performClick();
                require(commit.get() == null, "A backgrounded review cannot commit");
                click(upload);
                flow.selected(picked);
            });
            await(() -> prepare.get() != null, "Review the replacement again");
            test.runOnMainSync(() -> {
                prepare.getAndSet(null).completion.complete(archiveReview(archiveName, target, "replace"), null);
                View button = find(replace);
                require(button != null && button.performClick(), "Confirm Replace");
                button.performClick();
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                ArchiveCall sent = commit.getAndSet(null);
                require(sent != null && REMOVE.equals(sent.ref) && "replace".equals(sent.operation) && find(installed) == null,
                        "Send only the confirmed decision and token, once");
                sent.completion.complete(ack, null);
                require(find(installed) == null, "The commit receipt cannot replace catalog readback");
                finishRead(reads, hasSkill);
                require(find(installed) != null && find(archiveName) != null, "Show installation only after the scoped catalog refresh");
            });
        } catch (Exception failure) {
            throw new AssertionError("Her skill archive fixture failed", failure);
        } finally {
            test.runOnMainSync(sheet::dismiss);
            try {
                if (source != null) Files.deleteIfExists(source);
                if (invalid != null) Files.deleteIfExists(invalid);
                if (staging != null) {
                    try (var contents = Files.newDirectoryStream(staging)) {
                        for (Path path : contents) Files.deleteIfExists(path);
                    }
                    Files.deleteIfExists(staging);
                }
            } catch (Exception ignored) {}
        }
    }

    private static JSONObject archiveReview(String name, String target, String decision) {
        return new JSONObject(Map.of("token", REMOVE, "name", name, "description", "Fixture archive", "target", target,
                "decision", decision));
    }

    private static Uri archiveUri(Activity activity, Path path) {
        return new Uri.Builder().scheme("content").authority(activity.getPackageName() + ".session-share")
                .appendPath("exports").appendPath(path.getFileName().toString()).build();
    }

    private static void await(BooleanSupplier condition, String message) {
        long until = SystemClock.elapsedRealtime() + 8000;
        while (SystemClock.elapsedRealtime() < until) {
            if (condition.getAsBoolean()) return;
            SystemClock.sleep(30);
        }
        throw new AssertionError(message);
    }

    private static void verifyDetailsAndRemoval(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        String installed = "review-kit", builtIn = "other-kit", host = "Fixture Mac", path = "references/checklist.md";
        String copy = ui.t("Copy invocation", "复制调用指令"), backFile = ui.t("Back to skill", "返回技能详情");
        String backSkills = ui.t("Back to skills", "返回技能列表"), delete = ui.t("Delete Skill", "删除技能");
        String confirmDelete = ui.t("Delete", "删除"), removed = ui.t("Skill moved to the computer’s Trash.", "技能已移到电脑的回收站。");
        JSONObject own = new JSONObject(Map.of("ref", REF, "scope", "user", "state", "disabled", "name", installed,
                "removable", true, "removeRef", REMOVE, "source", "upload", "command", "/skill:" + installed));
        JSONObject nonUser = new JSONObject(Map.of("ref", OTHER, "scope", "system", "state", "active", "name", builtIn,
                "removable", true, "removeRef", REMOVE, "command", "/skill:elsewhere"));
        JSONObject catalog = new JSONObject(Map.of("enabled", true, "skills", new JSONArray().put(own).put(nonUser)));
        JSONObject after = new JSONObject(Map.of("enabled", true, "skills", new JSONArray().put(nonUser)));
        JSONObject files = new JSONObject(Map.of("ref", REF, "files", new JSONArray()
                .put(new JSONObject(Map.of("ref", MANIFEST, "name", "SKILL.md", "size", 40)))
                .put(new JSONObject(Map.of("ref", FILE, "name", path, "size", 20)))
                .put(new JSONObject(Map.of("ref", OTHER, "name", "../private.txt")))));
        JSONObject correct = new JSONObject(Map.of("ref", REF, "fileRef", FILE, "text", INSTRUCTIONS, "truncated", true));
        JSONObject wrong = new JSONObject(Map.of("ref", REF, "fileRef", MANIFEST, "text", "Unrelated text", "truncated", false));
        JSONObject receipt = new JSONObject(Map.of("ref", REMOVE, "removed", true));
        List<Call> reads = new ArrayList<>(), listings = new ArrayList<>(), deletes = new ArrayList<>();
        List<FileCall> fileReads = new ArrayList<>();
        HerSkillsPanel.Access allowed = new HerSkillsPanel.Access(true, true, true, false, true, true);
        HerSkillsPanel sheet = new HerSkillsPanel(activity, ui, host, allowed,
                (ref, done) -> reads.add(new Call(ref, done)), null, (ref, done) -> listings.add(new Call(ref, done)),
                (ref, file, done) -> fileReads.add(new FileCall(ref, file, done)), (ref, done) -> deletes.add(new Call(ref, done)));
        try {
            test.runOnMainSync(() -> {
                sheet.show();
                finishRead(reads, catalog);
                click(builtIn);
                require(listings.size() == 1 && OTHER.equals(listings.get(0).ref) && reads.isEmpty(),
                        "Open a file catalog only for the selected skill");
                listings.remove(0).completion.complete(files, null);
                require(find(path) == null && find(copy) == null && find(delete) == null,
                        "Reject another skill’s files, an unrelated invocation and deletion of built-in skills");
                click("SKILL.md");
                require(reads.size() == 1 && OTHER.equals(reads.get(0).ref) && fileReads.isEmpty(),
                        "A missing file-list method still falls back to the scoped manifest preview");
                reads.remove(0).completion.complete(new JSONObject(Map.of("ref", OTHER, "text", INSTRUCTIONS)), null);
                require(find(INSTRUCTIONS) != null && find(INSTRUCTIONS).isTextSelectable(), "Legacy manifest is plain text");
                click(backFile);
                click(backSkills);
                click(installed);
                require(listings.size() == 1 && REF.equals(listings.get(0).ref), "Open only the exact installed skill’s file list");
                listings.remove(0).completion.complete(files, null);
                require(find(copy) != null && find("/skill:" + installed) != null && find("../private.txt") == null
                                && find(ui.t("Uploaded", "已上传")) != null,
                        "Show the canonical invocation, source and projected file names");
                click(path);
                require(fileReads.size() == 1 && REF.equals(fileReads.get(0).ref) && FILE.equals(fileReads.get(0).file),
                        "Request a file only by exact skill and file references");
                fileReads.remove(0).completion.complete(wrong, null);
                require(find("Unrelated text") == null, "Do not show a response for another file");
                click(backFile);
                click(path);
                fileReads.remove(0).completion.complete(correct, null);
                require(find(INSTRUCTIONS) != null && find(INSTRUCTIONS).isTextSelectable()
                                && find(ui.t("This preview was shortened.", "此预览已截短。")) != null,
                        "The selected UTF-8 file has a selectable preview and truncation note");
                click(backFile);
                click(delete);
                require(find(ui.t("Delete " + installed + "?", "删除 " + installed + "？")) != null
                                && find(ui.t("It moves to the Trash on " + host + ", and new conversations no longer have it.",
                                    "此技能会移到 " + host + " 的回收站，新对话将无法再使用它。")) != null,
                        "Confirm names the selected skill and machine and explains the effect");
                click(activity.getString(android.R.string.cancel));
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(deletes.isEmpty(), "Cancel does not remove a skill");
                click(delete);
                View obsolete = find(confirmDelete);
                sheet.update(new HerSkillsPanel.Access(true, true, true, false, true, false));
                obsolete.performClick();
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(deletes.isEmpty() && find(delete) == null, "Revoked removal capability invalidates the old confirmation");
                sheet.update(allowed);
                click(backSkills);
                finishRead(reads, catalog);
                click(installed);
                listings.remove(0).completion.complete(files, null);
                click(delete);
                View button = find(confirmDelete);
                require(button != null && button.performClick(), "Confirm delete");
                button.performClick();
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(deletes.size() == 1 && REMOVE.equals(deletes.get(0).ref) && find(removed) == null,
                        "One confirmation submits only the separate removal reference and never pretends to succeed");
                deletes.remove(0).completion.complete(receipt, null);
                require(find(removed) == null, "Even an exact receipt needs a fresh catalog");
                finishRead(reads, catalog);
                require(find(removed) == null && find(installed) != null, "A skill still listed on the computer stays visible");
                click(installed);
                listings.remove(0).completion.complete(files, null);
                click(delete);
                click(confirmDelete);
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(deletes.size() == 1, "Only a new explicit confirmation can remove again");
                deletes.remove(0).completion.complete(receipt, null);
                finishRead(reads, after);
                require(find(removed) != null && find(installed) == null && find(builtIn) != null,
                        "An exact receipt and complete readback confirm only the selected skill moved to Trash");
            });
        } finally {
            test.runOnMainSync(sheet::dismiss);
        }
    }

    private static void verifyMutation(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        JSONObject active = toggleCatalog(true, "active"), disabled = toggleCatalog(true, "disabled");
        JSONObject unavailable = toggleCatalog(false, "active");
        JSONObject offReceipt = new JSONObject(Map.of("ref", REF, "enabled", false));
        JSONObject wrongReceipt = new JSONObject(Map.of("ref", OTHER, "enabled", false));
        JSONObject onReceipt = new JSONObject(Map.of("ref", REF, "enabled", true));
        String off = ui.t("Turn off", "停用") + " " + ADJUSTABLE;
        String on = ui.t("Turn on", "启用") + " " + ADJUSTABLE;
        String confirmOff = ui.t("Turn off skill", "停用技能"), confirmOn = ui.t("Turn on skill", "启用技能");
        String turnedOn = ui.t("Skill turned on for new conversations.", "技能已为新对话启用。");
        String turnedOff = ui.t("Skill turned off for new conversations.", "技能已为新对话停用。");
        List<Call> reads = new ArrayList<>();
        List<Write> writes = new ArrayList<>();
        AtomicReference<HerSkillsPanel> panel = new AtomicReference<>();
        try {
            test.runOnMainSync(() -> {
                HerSkillsPanel sheet = new HerSkillsPanel(activity, ui, true, true, true, true,
                        (ref, done) -> reads.add(new Call(ref, done)),
                        (ref, before, after, done) -> writes.add(new Write(ref, before, after, done)));
                panel.set(sheet);
                sheet.show();
                finishRead(reads, unavailable);
                require(find(off) == null && find(ADJUSTABLE).isClickable(),
                        "A globally disabled catalog stays read-only and still offers the skill preview");
                click(ui.t("Refresh", "刷新"));
                finishRead(reads, active);
                require(find(off) != null && find(on) == null
                                && find(ui.t("Turn on", "启用") + " Broken skill") == null
                                && find(ui.t("Turn on", "启用") + " Missing reference") == null,
                        "Only the actionable, exact row offers a state change");
                click(off);
                require(find(ui.t("Turn off this skill?", "停用此技能？")) != null
                                && find(ui.t(ADJUSTABLE + "\n\nThis changes which skills are available to new conversations on this computer.",
                                     ADJUSTABLE + "\n\n这会更改此电脑上新对话可用的技能。")) != null,
                        "The confirmation names the exact skill and explains the effect on new conversations");
                click(activity.getString(android.R.string.cancel));
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(writes.isEmpty(), "Cancel never writes");
                click(off);
                View obsolete = find(confirmOff);
                panel.get().update(true, true, true, false);
                obsolete.performClick();
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(writes.isEmpty() && find(off) == null && find(ADJUSTABLE).isClickable(),
                        "Losing the advertised capability invalidates confirmation and leaves read access");
                panel.get().update(true, true, true, true);
                require(find(off) == null, "Regaining the capability requires a fresh list");
                finishRead(reads, active);
                click(off);
                View confirm = find(confirmOff);
                require(confirm != null && confirm.performClick(), "Confirm turning off the skill");
                confirm.performClick();
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(writes.size() == 1 && writes.get(0).ref.equals(REF) && writes.get(0).before && !writes.get(0).after
                                && find(on) == null && find(turnedOff) == null,
                        "One exact compare-and-set request is sent without optimistic status");
                writes.get(0).completion.complete(offReceipt, null);
                require(find(on) == null && find(turnedOff) == null, "A write receipt cannot change displayed status");
                finishRead(reads, active);
                require(find(off) != null && find(on) == null && find(turnedOff) == null,
                        "A fresh list that disagrees leaves the original state visible");
                click(off);
                click(confirmOff);
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(writes.size() == 2, "Another write requires another confirmation");
                writes.get(1).completion.complete(wrongReceipt, null);
                finishRead(reads, disabled);
                require(find(off) == null && find(on) != null && find(ui.t(
                        "The latest skills list shows this skill is off.", "最新技能列表显示此技能已停用。")) != null,
                        "An unrelated receipt is ignored; the exact fresh catalogue still supplies the real state");
                click(on);
                click(confirmOn);
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(writes.size() == 3 && writes.get(2).ref.equals(REF) && !writes.get(2).before && writes.get(2).after,
                        "Enable compares the same skill’s disabled state");
                writes.get(2).completion.complete(onReceipt, null);
                finishRead(reads, active);
                require(find(turnedOn) != null && find(off) != null, "Only authoritative enable readback reports success");
            });
        } finally {
            test.runOnMainSync(() -> { if (panel.get() != null) panel.get().dismiss(); });
        }
    }

    private static JSONObject toggleCatalog(boolean enabled, String state) {
        return new JSONObject(Map.of("enabled", enabled, "skills", new JSONArray()
                .put(row(ADJUSTABLE, "system", state, REF))
                .put(row("Broken skill", "user", "invalid", OTHER))
                .put(row("Missing reference", "extra", "disabled", ""))));
    }

    private static void finishRead(List<Call> reads, JSONObject result) {
        require(reads.size() == 1 && reads.get(0).ref.isEmpty(), "Mutation needs a fresh scoped catalog");
        reads.remove(0).completion.complete(result, null);
    }

    private static JSONObject row(String name, String scope, String state, String ref) {
        return new JSONObject(Map.of("name", name, "scope", scope, "state", state, "ref", ref));
    }

    private static void click(String label) {
        View view = find(label);
        while (view != null && !view.isClickable()) view = view.getParent() instanceof View parent ? parent : null;
        require(view != null && view.performClick(), "Missing skill action " + label);
    }

    private static TextView find(String label) {
        List<View> windows = WindowInspector.getGlobalWindowViews();
        for (int i = windows.size() - 1; i >= 0; i--) {
            TextView row = find(windows.get(i), label);
            if (row != null) return row;
        }
        return null;
    }

    private static TextView find(View view, String label) {
        if (view instanceof TextView text && (label.contentEquals(text.getText())
                || label.equals(text.getContentDescription()))) return text;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            TextView found = find(group.getChildAt(i), label);
            if (found != null) return found;
        }
        return null;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
