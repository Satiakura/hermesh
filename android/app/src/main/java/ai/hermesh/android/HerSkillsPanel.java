package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.Typeface;
import android.text.format.Formatter;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

import static ai.hermesh.android.HermeshUi.*;

/** Displays and manages skills for the selected Her environment. */
final class HerSkillsPanel {
    interface Reader { void read(String ref, HerService.SettingsResult completion); }
    interface Writer { void set(String ref, boolean expectedEnabled, boolean enabled, HerService.SettingsResult completion); }
    interface FileReader { void read(String ref, String fileRef, HerService.SettingsResult completion); }
    record Access(boolean reachable, boolean listed, boolean previewable, boolean changeable, boolean files, boolean removable,
                  boolean upload) {
        Access(boolean reachable, boolean listed, boolean previewable, boolean changeable, boolean files, boolean removable) {
            this(reachable, listed, previewable, changeable, files, removable, false);
        }
    }
    private record Skill(String ref, String name, String description, String scope, String state,
                         String command, String source, boolean onlyNamed, String removeRef) {}
    private record SkillFile(String ref, String name, long size) {}
    private record Change(String ref, boolean enabled, boolean acknowledged) {}
    private record Removal(String ref, boolean acknowledged) {}
    private record Installation(String name, String ref, boolean acknowledged) {}
    private static final List<String> GROUPS = List.of("user", "extra", "system");
    private static final SkillFile LEGACY_MANIFEST = new SkillFile("", "SKILL.md", -1);
    private final Activity activity;
    private final HermeshUi ui;
    private final String machine;
    private final Reader reader, fileList, remover;
    private final FileReader fileReader;
    private final Writer writer;
    private Access access;
    private boolean loading, saving, writeListFresh;
    private int generation;
    private AlertDialog dialog, confirmation;
    private LinearLayout body;
    private JSONObject catalog, manifest, files;
    private List<Skill> rows = List.of();
    private List<SkillFile> entries = List.of();
    private Skill selected;
    private SkillFile openedFile;
    private HerSkillArchive archive;
    private String failure;
    private String settingStatus = "";

    HerSkillsPanel(Activity activity, HermeshUi ui, boolean reachable, boolean listed, boolean previewable, Reader reader) {
        this(activity, ui, reachable, listed, previewable, false, reader, null);
    }

    HerSkillsPanel(Activity activity, HermeshUi ui, boolean reachable, boolean listed, boolean previewable,
                   boolean changeable, Reader reader, Writer writer) {
        this(activity, ui, "", new Access(reachable, listed, previewable, changeable, false, false),
                reader, writer, null, null, null);
    }

    HerSkillsPanel(Activity activity, HermeshUi ui, String machine, Access access, Reader reader, Writer writer,
                   Reader fileList, FileReader fileReader, Reader remover) {
        this.activity = activity;
        this.ui = ui;
        this.machine = machine;
        this.access = access;
        this.reader = reader;
        this.writer = writer;
        this.fileList = fileList;
        this.fileReader = fileReader;
        this.remover = remover;
    }

    void show() {
        if (dialog != null) return;
        body = ui.column();
        ui.pad(body, 22, 8, 22, 12);
        AlertDialog window = new AlertDialog.Builder(activity).setTitle(t("Skills", "技能"))
                .setView(ui.scroll(body)).setPositiveButton(t("Done", "完成"), null).create();
        dialog = window;
        window.setOnDismissListener(ignored -> { if (dialog == window) dismiss(); });
        window.show();
        load(null);
    }

    void setArchive(HerSkillArchive archive) { this.archive = archive; }

    void archiveChanged() {
        if (dialog != null) render();
    }

    void refreshInstallation(String name, String ref, boolean acknowledged) {
        if (dialog == null) return;
        settingStatus = "";
        read(null, null, null, new Installation(name, ref, acknowledged));
    }

    void update(boolean reachable, boolean listed, boolean previewable) {
        update(reachable, listed, previewable, access.changeable);
    }

    void update(boolean reachable, boolean listed, boolean previewable, boolean changeable) {
        update(new Access(reachable, listed, previewable, changeable, access.files, access.removable, access.upload));
    }

    void update(Access next) {
        if (access.equals(next)) return;
        boolean readChanged = access.reachable != next.reachable || access.listed != next.listed
                || access.previewable != next.previewable || access.files != next.files;
        boolean writeAppeared = (!access.changeable && next.changeable) || (!access.removable && next.removable);
        access = next;
        if (archive != null && (!access.upload || !access.reachable || !access.listed)) archive.invalidate();
        writeListFresh = false;
        closeConfirmation();
        if (dialog != null) {
            if (readChanged || (writeAppeared && selected == null && !saving)) load(null);
            else render();
        }
    }

    void dismiss() {
        AlertDialog window = dialog;
        dialog = null;
        ++generation;
        closeConfirmation();
        catalog = null;
        rows = List.of();
        selected = null;
        if (archive != null) archive.invalidate();
        clearDetail();
        saving = false;
        writeListFresh = false;
        if (window != null) window.dismiss();
    }

    private void load(Skill skill) {
        settingStatus = "";
        read(skill, null, null);
    }

    private void read(Skill skill, Change change, Removal removal) {
        read(skill, change, removal, null);
    }

    private void read(Skill skill, Change change, Removal removal, Installation installation) {
        closeConfirmation();
        if (removal == null) selected = skill;
        if (skill == null) {
            catalog = null;
            rows = List.of();
            writeListFresh = false;
        }
        saving = removal != null;
        clearDetail();
        int ticket = ++generation;
        failure = null;
        loading = access.reachable && access.listed && (skill == null || access.previewable || access.files);
        render();
        if (!loading) return;
        String ref = skill == null ? "" : skill.ref;
        boolean listingFiles = skill != null && access.files && fileList != null;
        (listingFiles ? fileList : reader).read(ref, (reply, error) -> {
            if (dialog == null || ticket != generation) return;
            loading = false;
            saving = false;
            if (removal != null) selected = null;
            failure = error;
            if (error == null && reply != null) {
                if (skill == null && reply.optJSONArray("skills") != null) {
                    catalog = reply;
                    rows = catalogRows(reply.optJSONArray("skills"));
                    writeListFresh = true;
                } else if (skill != null && ref.equals(reply.opt("ref"))) {
                    if (listingFiles && reply.optJSONArray("files") != null) {
                        files = reply;
                        entries = fileRows(reply.optJSONArray("files"));
                    } else if (!listingFiles && validText(reply)) manifest = reply;
                }
            }
            if (change != null) reportReadback(change);
            if (removal != null) reportRemoval(removal);
            if (installation != null) reportInstallation(installation);
            render();
        });
    }

    private void clearDetail() {
        manifest = files = null;
        entries = List.of();
        openedFile = null;
    }

    private void render() {
        body.removeAllViews();
        dialog.setTitle(openedFile != null ? openedFile.name : selected == null ? t("Skills", "技能") : selected.name);
        if (openedFile != null) ui.add(body, ui.action(t("Back to skill", "返回技能详情"), false, () -> {
            ++generation;
            openedFile = null;
            manifest = null;
            failure = null;
            loading = false;
            render();
        }), MATCH, WRAP);
        else if (selected != null && !saving) ui.add(body, ui.action(t("Back to skills", "返回技能列表"), false, () -> {
            ++generation;
            selected = null;
            clearDetail();
            failure = null;
            loading = false;
            if ((access.changeable || access.removable) && !writeListFresh) load(null);
            else render();
        }), MATCH, WRAP);
        if (saving) line(selected != null ? t("Moving the skill to the computer’s Trash…", "正在将技能移到电脑的回收站…")
                : t("Saving skill setting…", "正在保存技能设置…"), MUTED);
        if (!settingStatus.isEmpty()) line(settingStatus, MUTED);
        if (archive != null && !archive.status().isEmpty()) line(archive.status(), MUTED);
        if (!access.listed || selected == null && "unimplemented".equals(failure)) {
            line(t("Update Her on this computer to view its skills.", "请更新这台电脑上的 Her，再查看技能。"), MUTED);
        } else if (!access.reachable) {
            line(t("Connect to this computer to view its skills.", "连接到这台电脑后可查看技能。"), MUTED);
        } else if (loading) {
            line(t("Reading skills…", "正在读取技能…"), MUTED);
        } else if (selected != null) {
            if (openedFile != null) preview();
            else details(selected);
        } else if (catalog == null) {
            line(t("Could not read the skills list.", "无法读取技能列表。"), MUTED);
            ui.add(body, ui.action(t("Retry", "重试"), false, () -> load(null)), MATCH, WRAP);
        } else {
            catalog();
            if (!saving && !archiveBusy()) {
                if (archive != null && access.upload) ui.add(body, ui.action(t("Upload skill archive", "上传技能压缩包"),
                        false, () -> {
                            if (dialog != null && selected == null && access.reachable && access.listed && access.upload
                                    && !saving && !loading) archive.choose();
                        }), MATCH, WRAP);
                ui.add(body, ui.action(t("Refresh", "刷新"), false, () -> load(null)), MATCH, WRAP);
            }
        }
    }

    private static List<Skill> catalogRows(JSONArray list) {
        List<Skill> rows = new ArrayList<>();
        for (int i = 0; list != null && i < list.length() && i < 512; i++) {
            JSONObject row = list.optJSONObject(i);
            if (row == null) continue;
            String name = row.optString("name"), state = row.optString("state"), scope = row.optString("scope");
            if (name.isBlank() || !GROUPS.contains(scope) || !List.of("active", "disabled", "invalid").contains(state)) continue;
            String removeRef = "user".equals(scope) && Boolean.TRUE.equals(row.opt("removable"))
                    && validRef(row.optString("removeRef")) ? row.optString("removeRef") : "";
            String command = row.optString("command");
            if (name.length() > 64 || !name.matches("[a-z0-9]+(?:-[a-z0-9]+)*") || !command.equals("/skill:" + name)) {
                command = "";
            }
            rows.add(new Skill(row.optString("ref"), name, row.optString("description"), scope, state,
                    command, row.optString("source"), Boolean.FALSE.equals(row.opt("modelInvocable")), removeRef));
        }
        return rows;
    }

    private void catalog() {
        if (!catalog.optBoolean("enabled", true)) line(t("Skills are turned off on this computer.",
                "这台电脑上的技能已关闭。"), MUTED);
        if (rows.isEmpty()) line(t("No skills are listed.", "没有列出的技能。"), MUTED);
        for (String scope : GROUPS) {
            if (rows.stream().noneMatch(row -> scope.equals(row.scope))) continue;
            line(switch (scope) {
                case "user" -> t("Installed", "已安装");
                case "extra" -> t("Configured Paths", "配置目录");
                default -> t("Built In", "内置");
            }, BLUE_INK);
            for (Skill skill : rows) if (scope.equals(skill.scope)) {
                LinearLayout row = ui.row();
                LinearLayout info = ui.column();
                ui.flex(row, info);
                if ((access.previewable || access.files || access.removable)
                        && !saving && !archiveBusy() && !"invalid".equals(skill.state) && validRef(skill.ref)) {
                    ui.add(info, ui.action(skill.name, false, () -> load(skill)), MATCH, WRAP);
                } else line(info, skill.name, INK);
                if (!skill.description.isEmpty()) line(info, skill.description, MUTED);
                if ("disabled".equals(skill.state)) line(info, t("Off", "已关闭"), MUTED);
                if ("invalid".equals(skill.state)) line(info, t("Did not load", "加载失败"), MUTED);
                if (canChange(skill)) {
                    boolean enable = "disabled".equals(skill.state);
                    String label = enable ? t("Turn on", "启用") : t("Turn off", "停用");
                    TextView button = ui.action(label, false, () -> confirm(skill, enable));
                    button.setContentDescription(label + " " + skill.name);
                    ui.space(row, 8);
                    ui.add(row, button, WRAP, WRAP);
                }
                ui.add(body, row, MATCH, WRAP);
            }
        }
        if (catalog.optBoolean("omitted")) line(t("The list was shortened.", "列表已截短。"), MUTED);
    }

    private void details(Skill skill) {
        line(t("Source", "来源"), BLUE_INK);
        line(switch (skill.source) {
            case "catalog" -> t("Featured", "精选");
            case "upload" -> t("Uploaded", "已上传");
            case "local" -> t("Local", "本地");
            default -> switch (skill.scope) {
                case "system" -> t("Built In", "内置");
                case "extra" -> t("Configured Paths", "配置目录");
                default -> t("Installed", "已安装");
            };
        }, INK);
        if (!skill.command.isEmpty()) {
            line(t("Invoke", "调用"), BLUE_INK);
            TextView code = ui.text(skill.command, 14, INK, false);
            code.setTypeface(Typeface.MONOSPACE);
            ui.add(body, code, MATCH, WRAP);
            ui.add(body, ui.action(t("Copy invocation", "复制调用指令"), false, () -> {
                if (selected != skill || openedFile != null || !access.reachable || loading || saving) return;
                ClipboardManager clipboard = activity.getSystemService(ClipboardManager.class);
                if (clipboard != null) clipboard.setPrimaryClip(ClipData.newPlainText(t("Skill invocation", "技能调用指令"), skill.command));
            }), MATCH, WRAP);
        }
        if (skill.onlyNamed) line(t("Her uses it only when you name it.", "只有明确提到此技能时，Her 才会使用它。"), MUTED);
        if (!skill.description.isEmpty()) {
            line(t("About", "关于"), BLUE_INK);
            line(skill.description, INK);
        }
        line(t("Files", "文件"), BLUE_INK);
        if (access.files && fileList != null) {
            if (files == null) line(t("Could not read the skill’s files.", "无法读取此技能的文件。"), MUTED);
            else if (entries.isEmpty()) line(t("No previewable files are listed.", "没有列出可预览的文件。"), MUTED);
            if (access.previewable && (fileReader == null || entries.stream().noneMatch(file -> "SKILL.md".equals(file.name)))) {
                fileRow(skill, LEGACY_MANIFEST);
            }
            for (SkillFile file : entries) fileRow(skill, file);
            if (files != null && files.optBoolean("omitted")) line(t("The file list was shortened.", "文件列表已截短。"), MUTED);
        } else preview();
        if (canRemove(skill)) ui.add(body, ui.action(t("Delete Skill", "删除技能"), RED, RED_LIGHT, 0,
                () -> confirmRemoval(skill)), MATCH, WRAP);
    }

    private void fileRow(Skill skill, SkillFile file) {
        LinearLayout line = ui.row();
        if (access.previewable && (file.ref.isEmpty() || fileReader != null) && !saving) {
            ui.flex(line, ui.action(file.name, false, () -> openFile(skill, file)));
        } else ui.flex(line, ui.text(file.name, 14, INK, false));
        if (file.size >= 0) {
            ui.space(line, 8);
            ui.add(line, ui.text(Formatter.formatShortFileSize(activity, file.size), 12, MUTED, false), WRAP, WRAP);
        }
        ui.add(body, line, MATCH, WRAP);
    }

    private void openFile(Skill skill, SkillFile file) {
        if (selected != skill || openedFile != null || !access.reachable || !access.files || !access.previewable
                || loading || saving || (file != LEGACY_MANIFEST && (fileReader == null || !entries.contains(file)))) return;
        openedFile = file;
        manifest = null;
        failure = null;
        loading = true;
        int ticket = ++generation;
        render();
        HerService.SettingsResult done = (reply, error) -> {
            if (dialog == null || ticket != generation) return;
            loading = false;
            if (error == null && reply != null && skill.ref.equals(reply.opt("ref")) && validText(reply)
                    && (file == LEGACY_MANIFEST || file.ref.equals(reply.opt("fileRef")))) manifest = reply;
            render();
        };
        if (file == LEGACY_MANIFEST) reader.read(skill.ref, done);
        else fileReader.read(skill.ref, file.ref, done);
    }

    private void preview() {
        if (manifest == null) {
            line(openedFile == null ? t("This skill could not be read. Refresh the list before trying again.",
                    "无法读取此技能。请刷新列表后再试。") : t("This file could not be shown as plain text.", "无法以纯文本显示此文件。"), MUTED);
            return;
        }
        if (manifest.optBoolean("truncated")) line(t("This preview was shortened.", "此预览已截短。"), MUTED);
        TextView text = ui.text(manifest.optString("text"), 14, INK, false);
        text.setTypeface(Typeface.MONOSPACE);
        text.setTextIsSelectable(true);
        ui.add(body, text, MATCH, WRAP);
    }

    private static boolean validText(JSONObject reply) {
        return reply.opt("text") instanceof String text && text.length() <= 64 * 1024 && text.indexOf('\0') == -1;
    }

    private static List<SkillFile> fileRows(JSONArray list) {
        List<SkillFile> files = new ArrayList<>();
        Map<String, Integer> refs = new HashMap<>(), names = new HashMap<>();
        for (int i = 0; i < list.length() && i < 512; i++) {
            JSONObject row = list.optJSONObject(i);
            if (row == null) continue;
            String ref = row.optString("ref"), name = row.optString("name");
            if (!validRef(ref) || !validFileName(name)) continue;
            long size = row.optLong("size", -1);
            files.add(new SkillFile(ref, name, size < 0 || size > 1024 * 1024 ? -1 : size));
            refs.merge(ref, 1, Integer::sum);
            names.merge(name, 1, Integer::sum);
        }
        files.removeIf(file -> refs.get(file.ref) != 1 || names.get(file.name) != 1);
        return files;
    }

    private static boolean validFileName(String name) {
        if (name.isEmpty() || name.length() > 1024 || name.contains("\\") || name.contains(":")
                || name.codePoints().anyMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.FORMAT)) return false;
        for (String part : name.split("/", -1)) if (part.isBlank() || ".".equals(part) || "..".equals(part)) return false;
        return true;
    }

    private static boolean validRef(String ref) { return ref.matches("[0-9a-f]{64}"); }

    private Skill uniqueSkill(String ref) {
        Skill exact = null;
        for (Skill skill : rows) {
            if (!ref.equals(skill.ref)) continue;
            if (exact != null) return null;
            exact = skill;
        }
        return exact;
    }

    private boolean canChange(Skill skill) {
        return access.reachable && access.listed && access.changeable && writeListFresh && writer != null
                && !loading && !saving && !archiveBusy() && selected == null
                && catalog != null && Boolean.TRUE.equals(catalog.opt("enabled")) && validRef(skill.ref)
                && ("active".equals(skill.state) || "disabled".equals(skill.state))
                && skill.equals(uniqueSkill(skill.ref));
    }

    private void confirm(Skill skill, boolean enabled) {
        if (confirmation != null || !canChange(skill)) return;
        int shown = generation;
        AlertDialog asked = new AlertDialog.Builder(activity)
                .setTitle(enabled ? t("Turn on this skill?", "启用此技能？") : t("Turn off this skill?", "停用此技能？"))
                .setMessage(skill.name + "\n\n" + t("This changes which skills are available to new conversations on this computer.",
                        "这会更改此电脑上新对话可用的技能。"))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(enabled ? t("Turn on skill", "启用技能") : t("Turn off skill", "停用技能"), (d, which) -> {
                    if (d == confirmation && shown == generation && canChange(skill)) save(skill, enabled);
                }).create();
        confirmation = asked;
        asked.setOnDismissListener(d -> { if (confirmation == asked) confirmation = null; });
        asked.show();
    }

    private void save(Skill skill, boolean enabled) {
        int ticket = ++generation;
        saving = true;
        settingStatus = "";
        render();
        writer.set(skill.ref, !enabled, enabled, (reply, error) -> {
            if (dialog == null || ticket != generation) return;
            boolean acknowledged = error == null && reply != null && reply.length() == 2
                    && skill.ref.equals(reply.opt("ref")) && Boolean.valueOf(enabled).equals(reply.opt("enabled"));
            read(null, new Change(skill.ref, enabled, acknowledged), null);
        });
    }

    private void reportReadback(Change change) {
        Skill current = uniqueSkill(change.ref);
        if (catalog == null || !Boolean.TRUE.equals(catalog.opt("enabled")) || current == null
                || !(change.enabled ? "active" : "disabled").equals(current.state)) {
            settingStatus = t("The computer’s skills list did not confirm the change.", "此电脑上的技能列表未确认更改。");
            return;
        }
        settingStatus = change.enabled ?
                (change.acknowledged ? t("Skill turned on for new conversations.", "技能已为新对话启用。")
                        : t("The latest skills list shows this skill is on.", "最新技能列表显示此技能已启用。"))
                : (change.acknowledged ? t("Skill turned off for new conversations.", "技能已为新对话停用。")
                        : t("The latest skills list shows this skill is off.", "最新技能列表显示此技能已停用。"));
    }

    private boolean canRemove(Skill skill) {
        return access.reachable && access.listed && access.removable && writeListFresh && remover != null
                && !machine.isBlank() && !loading && !saving && selected == skill && openedFile == null
                && "user".equals(skill.scope) && validRef(skill.ref) && validRef(skill.removeRef)
                && ("active".equals(skill.state) || "disabled".equals(skill.state)) && skill.equals(uniqueSkill(skill.ref));
    }

    private void confirmRemoval(Skill skill) {
        if (confirmation != null || !canRemove(skill)) return;
        int shown = generation;
        AlertDialog asked = new AlertDialog.Builder(activity)
                .setTitle(String.format(t("Delete %s?", "删除 %s？"), skill.name))
                .setMessage(String.format(t("It moves to the Trash on %s, and new conversations no longer have it.",
                        "此技能会移到 %s 的回收站，新对话将无法再使用它。"), machine))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Delete", "删除"), (d, which) -> {
                    if (d == confirmation && shown == generation && canRemove(skill)) remove(skill);
                }).create();
        confirmation = asked;
        asked.setOnDismissListener(d -> { if (confirmation == asked) confirmation = null; });
        asked.show();
        asked.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(ui.color(RED));
    }

    private void remove(Skill skill) {
        int ticket = ++generation;
        saving = true;
        settingStatus = "";
        render();
        remover.read(skill.removeRef, (reply, error) -> {
            if (dialog == null || ticket != generation) return;
            boolean acknowledged = error == null && reply != null && reply.length() == 2
                    && skill.removeRef.equals(reply.opt("ref")) && Boolean.TRUE.equals(reply.opt("removed"));
            read(null, null, new Removal(skill.ref, acknowledged));
        });
    }

    private void reportRemoval(Removal removal) {
        boolean absent = catalog != null && !catalog.optBoolean("omitted")
                && rows.stream().noneMatch(row -> removal.ref.equals(row.ref));
        settingStatus = removal.acknowledged && absent ? t("Skill moved to the computer’s Trash.", "技能已移到电脑的回收站。")
                : t("The move to Trash could not be confirmed. Check the refreshed skills list.",
                        "无法确认技能已移到回收站。请查看刷新后的技能列表。");
    }

    private boolean archiveBusy() { return archive != null && archive.busy(); }

    private void reportInstallation(Installation installation) {
        boolean installed = catalog != null && rows.stream().anyMatch(row -> "user".equals(row.scope)
                && installation.name.equals(row.name) && (installation.ref.isEmpty() || installation.ref.equals(row.ref)));
        settingStatus = installation.acknowledged && installed ? t("Skill installed.", "技能已安装。")
                : t("Installation could not be confirmed. Check the refreshed skills list.", "无法确认技能已安装。请查看刷新后的技能列表。");
    }

    private void closeConfirmation() {
        AlertDialog asked = confirmation;
        confirmation = null;
        if (asked != null) asked.dismiss();
    }

    private void line(String text, int color) { line(body, text, color); }

    private void line(LinearLayout target, String text, int color) {
        TextView label = ui.text(text, 14, color, false);
        ui.pad(label, 0, 4, 0, 5);
        ui.add(target, label, MATCH, WRAP);
    }

    private String t(String en, String zh) { return ui.t(en, zh); }
}
