package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static ai.hermesh.android.HermeshUi.*;

/** Opens a session's workspace or a completed turn; files stay private until the user exports one. */
final class SessionFiles implements AutoCloseable {
    static final int EXPORT_REQUEST = 12;
    private static final String SESSION = "/hermesh.session.v1.SessionService/";
    private static final int TEXT_LIMIT = 120_000;
    private static final int MARKDOWN_LIMIT = 32_000, MARKDOWN_LINES = 400;
    private static final int CHUNK = 512 * 1024;
    private static final long EXPORT_LIMIT = 512L * 1024 * 1024;

    private final Activity activity;
    private final HermeshUi ui;
    private final Supplier<JSONObject> status;
    private final FileRpc rpc;
    private final Consumer<Intent> launchShare;
    private final Consumer<String> copyPath;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private AlertDialog dialog;
    private StagedExport pendingExport;
    private volatile int generation;
    private volatile boolean closed;

    interface FileRpc {
        JSONObject call(String procedure, JSONObject body) throws Exception;
    }

    private record Scope(String owner, String device) {
        boolean valid() { return !owner.isEmpty() && !device.isEmpty(); }
    }

    private record Target(String machine, String session, String run, Scope scope) {
        Target at(String runId) { return new Target(machine, session, runId, scope); }
    }

    private record FileSelection(Target origin, String path, SessionFileLink link, int replyTurn, String replyHash,
                                 boolean current) {
        FileSelection(Target origin, String path, SessionFileLink link) { this(origin, path, link, 0, "", false); }
        boolean fromReply() { return link != null && !origin.run.isEmpty(); }
        Target target() { return current ? origin.at("") : origin; }
        FileSelection at(boolean live) { return new FileSelection(origin, path, link, replyTurn, replyHash, live); }
        FileSelection proven(int turn, String hash) { return new FileSelection(origin, path, link, turn, hash, false); }
    }

    private record StagedExport(File file, Scope scope, int generation) {}

    SessionFiles(Activity activity, HermeshUi ui, Supplier<JSONObject> status) {
        this(activity, ui, status, (procedure, body) -> new JSONObject(new String(NativeCore.unary(procedure,
                body.toString().getBytes(StandardCharsets.UTF_8), 30_000), StandardCharsets.UTF_8)));
    }

    SessionFiles(Activity activity, HermeshUi ui, Supplier<JSONObject> status, FileRpc rpc) {
        this(activity, ui, status, rpc, activity::startActivity);
    }

    SessionFiles(Activity activity, HermeshUi ui, Supplier<JSONObject> status, FileRpc rpc, Consumer<Intent> launchShare) {
        this(activity, ui, status, rpc, launchShare, path -> copyPath(activity, ui, path));
    }

    SessionFiles(Activity activity, HermeshUi ui, Supplier<JSONObject> status, FileRpc rpc,
                 Consumer<Intent> launchShare, Consumer<String> copyPath) {
        this.activity = activity;
        this.ui = ui;
        this.status = status;
        this.rpc = rpc;
        this.launchShare = launchShare;
        this.copyPath = copyPath;
    }

    private Scope scope() {
        JSONObject state = status.get();
        return state == null || !state.optBoolean("initialized") || state.optBoolean("removed") || state.optBoolean("signedOut")
                ? new Scope("", "") : new Scope(state.optString("ownerId"), state.optString("deviceKeyId"));
    }

    void show(JSONObject session) {
        Target target = new Target(session.optString("machineId"), session.optString("sessionId"), "", scope());
        if (!target.session.isEmpty()) list(target, "");
    }

    void openLink(JSONObject session, String run, SessionFileLink link) {
        Target target = new Target(session.optString("machineId"), session.optString("sessionId"), run, scope());
        if (target.session.isEmpty() || target.machine.isEmpty() || !target.scope.valid() || !canonical(link.path())) return;
        int request = loading(link.path());
        worker.execute(() -> {
            try {
                if (request != generation) return;
                JSONObject result = call("ResolveFiles", target, "paths", new JSONArray(List.of(link.path())));
                main.post(() -> {
                    if (!active(request)) return;
                    if (!target.scope.equals(scope())) { dismiss(); return; }
                    switch (link.resolvedKind(result)) {
                        case FILE -> preview(target, link.path(), link);
                        case FOLDER -> list(target, link.path());
                        case INVALID -> error(t("This file isn't available in the linked workspace version.",
                                "链接所指的工作区版本里没有可读取的文件。"), null);
                    }
                });
            } catch (Exception failure) {
                fail(request, failure, null);
            }
        });
    }

    private void list(Target target, String path) {
        int request = loading(t("Session files", "会话文件"));
        worker.execute(() -> {
            try {
                JSONObject result = call("ListFiles", target, "dir", path);
                main.post(() -> {
                    if (active(request)) renderFolder(target, path, result);
                });
            } catch (Exception error) {
                fail(request, error, () -> list(target, path));
            }
        });
    }

    private void renderFolder(Target target, String path, JSONObject result) {
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        if (!path.isEmpty()) {
            labels.add("↑  " + t("Parent folder", "上一级目录"));
            actions.add(() -> list(target, parent(path)));
        } else {
            labels.add(t("Switch between current files and completed turns…", "切换当前文件或已完成轮次…"));
            actions.add(() -> chooseTurn(target));
        }
        JSONArray entries = result.optJSONArray("entries");
        if (entries != null) {
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.optJSONObject(i);
                if (entry == null) continue;
                String name = entry.optString("name");
                if (!singleName(name)) continue;
                String child = path.isEmpty() ? name : path + "/" + name;
                boolean folder = entry.optBoolean("dir");
                labels.add(folder ? name + "/" : name);
                actions.add(folder ? () -> list(target, child) : () -> preview(target, child));
            }
        }
        if (actions.size() == 1) {
            labels.add(t("No files in this folder", "此目录中没有文件"));
            actions.add(() -> renderFolder(target, path, result));
        }
        String title = path.isEmpty() ? t("Session files", "会话文件") : path;
        int turn = result.optInt("turn");
        if (turn > 0) title += " · " + turnLabel(turn);
        if (result.optBoolean("truncated")) title += " · " + t("First 5,000 entries", "仅显示前 5000 项");
        replace(new AlertDialog.Builder(activity).setTitle(title)
                .setItems(labels.toArray(new String[0]), (d, position) -> actions.get(position).run())
                .setNegativeButton(android.R.string.cancel, null).create());
    }

    private void chooseTurn(Target target) {
        int request = loading(t("Completed turns", "已完成轮次"));
        worker.execute(() -> {
            try {
                JSONObject result = call("ListCheckpoints", target.at(""));
                main.post(() -> {
                    if (!active(request)) return;
                    ArrayList<String> labels = new ArrayList<>();
                    ArrayList<String> runs = new ArrayList<>();
                    labels.add(t("Current workspace", "当前工作区"));
                    runs.add("");
                    JSONArray checkpoints = result.optJSONArray("checkpoints");
                    if (checkpoints != null) for (int i = checkpoints.length() - 1; i >= 0; i--) {
                        JSONObject checkpoint = checkpoints.optJSONObject(i);
                        if (checkpoint == null) continue;
                        String run = checkpoint.optString("runId");
                        if (!run.isEmpty() && !runs.contains(run)) {
                            labels.add(turnLabel(checkpoint.optInt("runOrdinal")));
                            runs.add(run);
                        }
                    }
                    replace(new AlertDialog.Builder(activity).setTitle(t("File version", "文件版本"))
                            .setItems(labels.toArray(new String[0]),
                                    (d, position) -> list(target.at(runs.get(position)), ""))
                            .setNegativeButton(t("Back", "返回"), (d, which) -> list(target, "")).create());
                });
            } catch (Exception error) {
                fail(request, error, () -> list(target, ""));
            }
        });
    }

    private void preview(Target target, String path) {
        preview(target, path, null);
    }

    private void preview(Target target, String path, SessionFileLink link) {
        preview(new FileSelection(target, path, link));
    }

    private void preview(FileSelection selected) {
        Target target = selected.target();
        String path = selected.path;
        if (!target.scope.valid() || !target.scope.equals(scope())) return;
        int request = loading(path);
        worker.execute(() -> {
            try {
                if (request != generation) return;
                JSONObject result = call(selected.current ? "ReadFileCurrentVersionScoped" : "ReadFile", target, "path", path);
                FileSelection checked = checkedVersion(selected, result);
                if (checked == null) {
                    boolean onlyLive = selected.fromReply() && !selected.current && selected.replyTurn == 0
                            && exactFile(selected, result) && turn(result) == 0;
                    main.post(() -> handleReadFailure(request, selected, null, onlyLive));
                    return;
                }
                Bitmap image = result.optString("kind").equals("FILE_CONTENT_KIND_IMAGE")
                        ? thumbnail(result, selected.fromReply()) : null;
                main.post(() -> {
                    if (active(request) && target.scope.equals(scope())) {
                        renderFile(checked, result, image);
                    } else {
                        if (image != null) image.recycle();
                        if (active(request)) dismiss();
                    }
                });
            } catch (Exception error) {
                main.post(() -> handleReadFailure(request, selected, error, false));
            }
        });
    }

    private static FileSelection checkedVersion(FileSelection selected, JSONObject result) {
        if (selected.link == null) return selected; // The file tree's existing behaviour.
        if (!exactFile(selected, result)) return null;
        int received = turn(result);
        if (!selected.fromReply()) return received >= 0 ? selected : null;
        if (selected.current) return received == 0 ? selected : null;
        if (received <= 0 || selected.replyTurn > 0 && received != selected.replyTurn) return null;
        String hash = displayHash(result);
        if (!selected.replyHash.isEmpty() && !selected.replyHash.equals(hash)) return null;
        return selected.replyTurn == 0 ? selected.proven(received, hash) : selected;
    }

    private static boolean exactFile(FileSelection selected, JSONObject response) {
        if (response == null || !selected.path.equals(response.opt("path"))) return false;
        return switch (response.optString("kind")) {
            case "FILE_CONTENT_KIND_TEXT", "FILE_CONTENT_KIND_IMAGE", "FILE_CONTENT_KIND_BINARY",
                    "FILE_CONTENT_KIND_TOO_LARGE" -> true;
            default -> false;
        };
    }

    private void handleReadFailure(int request, FileSelection selected, Exception failure, boolean onlyLive) {
        if (!active(request)) return;
        if (!selected.origin.scope.equals(scope())) { dismiss(); return; }
        if (!selected.fromReply()) {
            String detail = failure == null || failure instanceof JSONException || failure.getMessage() == null
                    ? t("Could not read this session's file.", "无法读取此会话的文件。") : failure.getMessage();
            error(detail, () -> list(selected.origin, parent(selected.path)));
            return;
        }
        AlertDialog.Builder issue = new AlertDialog.Builder(activity).setTitle(selected.path)
                .setMessage(selected.current ? t("Could not read the current version of this file.", "无法读取此文件的当前版本。")
                        : t("The version at this reply is unavailable.", "回复时的文件版本不可用。"))
                .setPositiveButton(t("Retry", "重试"), (d, which) -> {
                    if (active(request)) preview(selected);
                })
                .setNegativeButton(t("Back", "返回"), (d, which) -> {
                    if (active(request)) list(selected.origin, parent(selected.path));
                });
        if (selected.current && selected.replyTurn > 0) {
            issue.setNeutralButton(replyVersion(), (d, which) -> {
                if (active(request)) preview(selected.at(false));
            });
        } else if (onlyLive) {
            issue.setNeutralButton(t("Open current file", "打开当前文件"), (d, which) -> {
                if (active(request)) preview(selected.at(true));
            });
        }
        replace(issue.create());
    }

    private void renderFile(FileSelection selected, JSONObject result, Bitmap image) {
        Target target = selected.target();
        String path = selected.path;
        SessionFileLink link = selected.link;
        int ticket = generation;
        LinearLayout body = ui.column();
        ScrollView scroll = ui.scroll(body);
        ui.pad(body, 20, 8, 20, 12);
        LinearLayout versions = ui.column();
        ui.pad(versions, 20, 8, 20, 8);
        versions.setBackgroundColor(ui.fill(LIGHT));
        if (selected.current) {
            ui.add(versions, ui.text(t("This is the current version", "这是当前版本"), 13, MUTED, false), MATCH, WRAP);
            if (selected.replyTurn > 0) {
                ui.space(versions, 4);
                ui.add(versions, ui.action(replyVersion(), false, () -> {
                    if (active(ticket)) preview(selected.at(false));
                }), MATCH, WRAP);
            }
        } else if (result.optInt("turn") > 0) {
            String detail = turnLabel(result.optInt("turn"));
            String now = result.optString("now");
            detail += switch (now) {
                case "FILE_NOW_CHANGED" -> t(" · Changed in the current workspace", " · 当前工作区已修改");
                case "FILE_NOW_GONE" -> t(" · Missing from the current workspace", " · 当前工作区已无此文件");
                case "FILE_NOW_UNKNOWN" -> t(" · Current workspace unavailable", " · 当前工作区不可用");
                default -> "";
            };
            ui.add(versions, ui.text(detail, 13, MUTED, false), MATCH, WRAP);
            if (selected.fromReply() && selected.replyTurn > 0 && "FILE_NOW_CHANGED".equals(now)) {
                ui.space(versions, 4);
                ui.add(versions, ui.action(t("Show Current Version", "查看当前版本"), false, () -> {
                    if (active(ticket)) preview(selected.at(true));
                }), MATCH, WRAP);
            }
        }
        if (image != null) {
            ImageView photo = new ImageView(activity);
            photo.setImageBitmap(image);
            photo.setAdjustViewBounds(true);
            photo.setContentDescription(path);
            ui.add(body, photo, MATCH, WRAP);
        } else if ("FILE_CONTENT_KIND_TEXT".equals(result.optString("kind"))) {
            renderTextFile(body, scroll, target, path, result.optString("text"), link);
        } else {
            ui.add(body, ui.text(t("Preview unavailable for this file.", "此文件无法预览。"),
                    14, MUTED, false), MATCH, WRAP);
        }
        if (exactFile(selected, result) && path.codePoints().noneMatch(Character::isISOControl)) {
            String address = fileAddress(result.optString("folder"), path);
            ui.space(versions, 4);
            ui.add(versions, ui.action(t("Copy Path", "复制路径"), false, () -> {
                if (active(ticket) && target.scope.equals(scope())) copyPath.accept(address);
            }), MATCH, WRAP);
        }
        String hash = displayHash(result);
        View content = scroll;
        if (versions.getChildCount() > 0) {
            LinearLayout page = ui.column();
            ui.flex(page, scroll);
            ui.add(page, versions, MATCH, WRAP);
            content = page;
        }
        AlertDialog.Builder actions = new AlertDialog.Builder(activity).setTitle(path).setView(content)
                .setNegativeButton(t("Back", "返回"), (d, which) -> {
                    if (active(ticket)) list(selected.origin, parent(path));
                });
        if (!selected.fromReply() || !hash.isEmpty()) {
            actions.setPositiveButton(t("Save a copy", "保存副本"), (d, which) -> {
                if (active(ticket)) prepareExport(selected, result, false);
            });
        } else {
            ui.add(body, ui.text(t("This version has no verified export.", "此版本没有可验证的导出副本。"),
                    13, MUTED, false), MATCH, WRAP);
        }
        if (target.scope.valid() && !hash.isEmpty()) {
            actions.setNeutralButton(t("Share…", "分享…"), (d, which) -> {
                if (active(ticket)) prepareExport(selected, result, true);
            });
        }
        replace(actions.create());
    }

    private static String fileAddress(String folder, String path) {
        if (folder.length() > 4096 || folder.codePoints().anyMatch(Character::isISOControl)) return path;
        if (folder.matches("^[A-Za-z]:[\\\\/].*") || folder.startsWith("\\\\")) {
            String base = folder.replace('/', '\\');
            return base + (base.endsWith("\\") ? "" : "\\") + path.replace('/', '\\');
        }
        return folder.startsWith("/") ? folder + (folder.endsWith("/") ? "" : "/") + path : path;
    }

    private static void copyPath(Activity activity, HermeshUi ui, String path) {
        ClipboardManager clipboard = activity.getSystemService(ClipboardManager.class);
        if (clipboard == null) return;
        ClipData clip = ClipData.newPlainText(ui.t("File path", "文件路径"), path);
        PersistableBundle extras = new PersistableBundle();
        extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
        clip.getDescription().setExtras(extras);
        clipboard.setPrimaryClip(clip);
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(activity, ui.t("Copied", "已复制"), Toast.LENGTH_SHORT).show();
    }

    private String replyVersion() { return t("Show Version at Reply", "查看回复时的版本"); }

    private void renderTextFile(LinearLayout body, ScrollView scroll, Target target, String path, String raw, SessionFileLink link) {
        int end = safeEnd(raw, Math.min(raw.length(), TEXT_LIMIT));
        String text = raw.substring(0, end);
        boolean shortened = end < raw.length();
        String lower = path.toLowerCase(Locale.ROOT);
        if (!lower.endsWith(".md") && !lower.endsWith(".markdown")) {
            renderSource(body, scroll, text, shortened, link);
            return;
        }
        LinearLayout preview = ui.column(), source = ui.column();
        TextView toggle = ui.action("", false, null);
        int request = generation;
        ui.add(body, toggle, MATCH, WRAP);
        ui.space(body, 6);
        ui.add(body, preview, MATCH, WRAP);
        ui.add(body, source, MATCH, WRAP);
        toggle.setOnClickListener(view -> {
            if (!active(request)) return;
            if (!target.scope.equals(scope())) { dismiss(); return; }
            showTextMode(preview, source, scroll, toggle, text, shortened, link, source.getVisibility() != View.VISIBLE);
        });
        showTextMode(preview, source, scroll, toggle, text, shortened, link, link != null && link.line() > 0);
    }

    private void showTextMode(LinearLayout preview, LinearLayout source, ScrollView scroll, TextView toggle,
                              String text, boolean shortened, SessionFileLink link, boolean showSource) {
        source.setVisibility(showSource ? View.VISIBLE : View.GONE);
        preview.setVisibility(showSource ? View.GONE : View.VISIBLE);
        toggle.setText(showSource ? t("Preview", "预览") : t("Source", "源码"));
        toggle.setStateDescription(showSource ? t("Showing source", "正在显示源码") : t("Showing preview", "正在显示预览"));
        scroll.scrollTo(0, 0);
        if (showSource) {
            if (source.getChildCount() == 0) renderSource(source, scroll, text, shortened, link);
            else if (link != null && link.line() > 0) {
                View last = source.getChildAt(source.getChildCount() - 1);
                if (last instanceof TextView words) scrollToLine(scroll, words, lineStart(text, link.line()));
            }
        } else if (preview.getChildCount() == 0) {
            int end = Math.min(text.length(), MARKDOWN_LIMIT);
            for (int i = 0, lines = 0; i < end; i++) {
                if (text.charAt(i) == '\n' && ++lines == MARKDOWN_LINES) { end = i; break; }
            }
            end = safeEnd(text, end);
            if (shortened || end < text.length()) ui.add(preview, ui.text(t(
                    "Rendered preview shortened. Open Source for more.", "渲染预览已截短，可打开源码查看更多内容。"), 13, MUTED, false), MATCH, WRAP);
            MarkdownMessage.passive(ui).render(preview, text.substring(0, end));
        }
    }

    private void renderSource(LinearLayout body, ScrollView scroll, String text, boolean shortened, SessionFileLink link) {
        if (shortened) ui.add(body, ui.text(t("Preview shortened. Export for the full file.",
                "预览已截短，可导出完整文件。"), 13, MUTED, false), MATCH, WRAP);
        TextView source = ui.text(text, 13, INK, false);
        source.setTypeface(Typeface.MONOSPACE);
        source.setTextIsSelectable(true);
        if (link != null && link.line() > 0) {
            int from = lineStart(text, link.line());
            if (from >= 0 && from < text.length()) {
                int endLine = Math.max(link.line(), link.endLine());
                int to = endLine == Integer.MAX_VALUE ? -1 : lineStart(text, endLine + 1);
                SpannableString selected = new SpannableString(text);
                selected.setSpan(new BackgroundColorSpan(ui.fill(AMBER_LIGHT)), from,
                        to < 0 ? text.length() : to, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                source.setText(selected);
                scrollToLine(scroll, source, from);
            }
        }
        ui.add(body, source, MATCH, WRAP);
    }

    private static int safeEnd(String text, int end) {
        return end > 0 && end < text.length() && Character.isHighSurrogate(text.charAt(end - 1)) ? end - 1 : end;
    }

    private static void scrollToLine(ScrollView scroll, TextView source, int offset) {
        if (offset < 0 || offset >= source.length()) return;
        scroll.post(() -> {
            if (source.getLayout() == null || !source.isShown() || !scroll.isAttachedToWindow()) return;
            int y = source.getLayout().getLineTop(source.getLayout().getLineForOffset(offset));
            Rect marker = new Rect(0, y, 1, y + 1);
            scroll.offsetDescendantRectToMyCoords(source, marker);
            scroll.scrollTo(0, marker.top);
        });
    }

    static int lineStart(String text, int line) {
        if (line < 1) return -1;
        int start = 0;
        for (int i = 1; i < line; i++) {
            int newline = text.indexOf('\n', start);
            if (newline < 0) return -1;
            start = newline + 1;
        }
        return start;
    }

    private void prepareExport(FileSelection selected, JSONObject metadata, boolean sharing) {
        Target target = selected.target();
        String path = selected.path;
        boolean scoped = selected.fromReply() || sharing;
        String hash = scoped ? displayHash(metadata) : metadata.optString("hash");
        if (!target.scope.valid() || !target.scope.equals(scope()) || scoped && hash.isEmpty()) return;
        long size = metadata.optLong("size", scoped && !metadata.has("size") ? 0 : -1);
        int version = scoped ? turn(metadata) : metadata.optInt("turn");
        if (size < 0 || size > EXPORT_LIMIT) {
            error(t("This file is larger than the 512 MiB export limit.", "此文件超过 512 MiB 导出上限。"),
                    () -> preview(selected));
            return;
        }
        int request = loading(t("Preparing file…", "正在准备文件…"));
        worker.execute(() -> {
            File staged = null;
            try {
                staged = sharing ? SessionShare.stage(activity, path)
                        : File.createTempFile("hermesh-session-", ".part", activity.getCacheDir());
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                String mime = metadata.optString("mimeType");
                long offset = 0;
                try (var output = new FileOutputStream(staged)) {
                    do {
                        if (closed || request != generation || Thread.currentThread().isInterrupted()) {
                            throw new IOException();
                        }
                        JSONObject response = call(scoped ? "ReadFileBytesScoped" : "ReadFileBytes", target,
                                "path", path, "offset", Long.toString(offset), "length", CHUNK);
                        byte[] bytes = Base64.getDecoder().decode(response.optString("data"));
                        if (response.optLong("size", !scoped || !response.has("size") ? 0 : -1) != size
                                || (scoped ? turn(response) : response.optInt("turn")) != version
                                || bytes.length > size - offset || bytes.length == 0 && offset < size) {
                            throw new IOException(t("The file changed while exporting. Open it again and retry.",
                                    "导出时文件发生变化，请重新打开后再试。"));
                        }
                        if (mime.isEmpty()) mime = response.optString("mimeType");
                        digest.update(bytes);
                        output.write(bytes);
                        offset += bytes.length;
                    } while (offset < size);
                }
                if (!hash.isEmpty() && !hash.equalsIgnoreCase(hex(digest.digest()))) {
                    throw new IOException(t("The file changed while exporting. Open it again and retry.",
                            "导出时文件发生变化，请重新打开后再试。"));
                }
                File ready = staged;
                String contentType = mime;
                main.post(() -> {
                    if (sharing) share(request, selected, ready, contentType);
                    else selectDestination(request, target.scope, path, ready, contentType);
                });
            } catch (Exception error) {
                if (staged != null) staged.delete();
                main.post(() -> {
                    if (!active(request)) return;
                    if (!target.scope.equals(scope())) { dismiss(); return; }
                    if (scoped) {
                        error(t("Could not verify this file version for export.", "无法验证要导出的文件版本。"),
                                () -> preview(selected));
                    } else fail(request, error, () -> preview(selected));
                });
            }
        });
    }

    private void share(int request, FileSelection selected, File staged, String mime) {
        if (!active(request) || !selected.origin.scope.equals(scope())) {
            staged.delete();
            return;
        }
        try {
            launchShare.accept(SessionShare.chooser(activity, staged, mime));
            dialog.dismiss();
        } catch (RuntimeException unsupported) {
            staged.delete();
            error(t("Could not open the share sheet.", "无法打开系统分享面板。"), () -> preview(selected));
        }
    }

    private void selectDestination(int request, Scope expected, String path, File staged, String mime) {
        if (!active(request) || !expected.equals(scope()) || pendingExport != null) {
            staged.delete();
            return;
        }
        pendingExport = new StagedExport(staged, expected, request);
        dialog.dismiss();
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(mime.matches("[A-Za-z0-9!#$&^_.+-]+/[A-Za-z0-9!#$&^_.+-]+")
                        ? mime : "application/octet-stream")
                .putExtra(Intent.EXTRA_TITLE, path.substring(path.lastIndexOf('/') + 1));
        try {
            activity.startActivityForResult(intent, EXPORT_REQUEST);
        } catch (RuntimeException unsupported) {
            pendingExport = null;
            staged.delete();
            error(t("No file picker is available.", "系统文件选择器不可用。"), null);
        }
    }

    void destination(Uri uri) {
        StagedExport export = pendingExport;
        pendingExport = null;
        if (export == null) return;
        File staged = export.file;
        if (uri == null || !"content".equals(uri.getScheme()) || !export.scope.equals(scope())) {
            staged.delete();
            return;
        }
        worker.execute(() -> {
            if (closed || generation != export.generation) {
                staged.delete();
                return;
            }
            try (var in = new FileInputStream(staged);
                 var out = activity.getContentResolver().openOutputStream(uri, "w")) {
                if (out == null) throw new IOException();
                byte[] buffer = new byte[64 * 1024];
                for (int count; (count = in.read(buffer)) != -1; ) out.write(buffer, 0, count);
                main.post(() -> toast(t("File saved", "文件已保存")));
            } catch (IOException | SecurityException error) {
                main.post(() -> toast(t("Could not save the file.", "无法保存文件。")));
            } finally {
                staged.delete();
            }
        });
    }

    private static Bitmap thumbnail(JSONObject response, boolean verify) throws Exception {
        String encoded = response.optString("image");
        long expected = response.optLong("size", -1);
        if (verify && (expected <= 0 || expected > 10L * 1024 * 1024 || encoded.length() > (expected + 2) / 3 * 4)) {
            throw new IOException("image size");
        }
        byte[] data = Base64.getDecoder().decode(encoded);
        if (verify && (data.length != expected || !displayHash(response).equals(hex(MessageDigest.getInstance("SHA-256").digest(data))))) {
            throw new IOException("image digest");
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, options);
        if (options.outWidth <= 0 || options.outHeight <= 0) return null;
        options.inSampleSize = 1;
        while (Math.max(options.outWidth, options.outHeight) / options.inSampleSize > 1800) {
            options.inSampleSize *= 2;
        }
        options.inJustDecodeBounds = false;
        return BitmapFactory.decodeByteArray(data, 0, data.length, options);
    }

    private JSONObject call(String method, Target target, Object... values) throws Exception {
        JSONObject body = new JSONObject().put("machineId", target.machine).put("sessionId", target.session);
        if (!target.run.isEmpty()) body.put("runId", target.run);
        for (int i = 0; i < values.length; i += 2) body.put((String) values[i], values[i + 1]);
        if (method.equals("ReadFileBytesScoped") || method.equals("ReadFileCurrentVersionScoped")) {
            body = new JSONObject().put("ownerId", target.scope().owner()).put("deviceKeyId", target.scope().device())
                    .put("request", body);
        }
        return rpc.call(SESSION + method, body);
    }

    private static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            text.append(Character.forDigit((value & 0xf0) >>> 4, 16));
            text.append(Character.forDigit(value & 0xf, 16));
        }
        return text.toString();
    }

    private static boolean canonical(String path) {
        SessionFileLink parsed = SessionFileLink.parse(path, false);
        return parsed != null && parsed.line() == 0 && parsed.path().equals(path);
    }

    private static int turn(JSONObject result) {
        Object value = result.opt("turn");
        if (value == null) return 0;
        if (value instanceof Integer ordinal && ordinal >= 0) return ordinal;
        if (value instanceof Long ordinal && ordinal >= 0 && ordinal <= Integer.MAX_VALUE) return ordinal.intValue();
        return -1;
    }

    private static String displayHash(JSONObject result) {
        Object value = result.opt("hash");
        return value instanceof String hash && hash.matches("[a-fA-F0-9]{64}") ? hash.toLowerCase(Locale.ROOT) : "";
    }

    private static boolean singleName(String name) {
        return !name.isEmpty() && !name.equals(".") && !name.equals("..")
                && !name.contains("/") && !name.contains("\\");
    }

    private static String parent(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? "" : path.substring(0, slash);
    }

    private int loading(String title) {
        replace(new AlertDialog.Builder(activity).setTitle(title).setMessage(t("Loading…", "正在加载…"))
                .setNegativeButton(android.R.string.cancel, null).create());
        return ++generation;
    }

    private void fail(int request, Exception failure, Runnable back) {
        main.post(() -> {
            if (active(request)) error(failure instanceof JSONException || failure.getMessage() == null
                    ? t("Could not read this session's file.", "无法读取此会话的文件。") : failure.getMessage(), back);
        });
    }

    private void error(String message, Runnable back) {
        replace(new AlertDialog.Builder(activity).setMessage(message).setPositiveButton(t("OK", "确定"),
                (d, which) -> { if (back != null) back.run(); }).create());
    }

    private void replace(AlertDialog next) {
        if (dialog != null) dialog.dismiss();
        dialog = next;
        if (!closed && !activity.isFinishing()) next.show();
    }

    private boolean active(int request) {
        return !closed && request == generation && dialog != null && dialog.isShowing() && !activity.isFinishing();
    }

    private void toast(String message) {
        if (!closed) Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
    }

    private String turnLabel(int turn) { return t("Turn ", "轮次 ") + turn; }
    private String t(String en, String zh) { return ui.t(en, zh); }

    void dismiss() {
        ++generation;
        if (dialog != null) dialog.dismiss();
        dialog = null;
        if (pendingExport != null) pendingExport.file.delete();
        pendingExport = null;
    }

    @Override public void close() {
        closed = true;
        dismiss();
        worker.shutdown();
    }
}
