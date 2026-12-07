package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;

final class SessionActions implements AutoCloseable {
    static final String RENAME = "renameSession";
    static final String PIN = "pinSession";
    static final String DELETE = "deleteSession";
    private static final String SESSION = "/hermesh.session.v1.SessionService/";

    interface ErrorListener {
        void show(String operation, String message);
    }

    interface ChangeListener {
        void applied(String operation, String sessionId, JSONObject response);
    }

    interface DiffRead {
        JSONObject call(JSONObject envelope) throws Exception;
    }

    private final Activity activity;
    private final HermeshUi ui;
    private final ErrorListener errors;
    private final ChangeListener changes;
    private final DiffRead diffRead;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newFixedThreadPool(2);
    private final Set<String> pending = new HashSet<>();
    private AlertDialog dialog;
    private DiffDialog currentDiff;
    private boolean closed;

    SessionActions(Activity activity, ErrorListener errors, ChangeListener changes) {
        this(activity, errors, changes, request -> rpc("GetDiffScoped", request, 30_000));
    }

    SessionActions(Activity activity, ErrorListener errors, ChangeListener changes, DiffRead diffRead) {
        this.activity = activity;
        this.ui = new HermeshUi(activity);
        this.errors = errors;
        this.changes = changes;
        this.diffRead = diffRead;
    }

    void rename(JSONObject session) {
        String id = session.optString("sessionId");
        if (!canChange(id)) return;
        String current = session.optString("title");
        EditText field = ui.input(t("Session title", "会话名称"), false);
        field.setText(current);
        field.setSelectAllOnFocus(true);
        LinearLayout container = ui.column();
        ui.pad(container, 24, 8, 24, 0);
        ui.add(container, field, HermeshUi.MATCH, HermeshUi.WRAP);
        AlertDialog rename = new AlertDialog.Builder(activity)
                .setTitle(t("Rename session", "重命名会话"))
                .setView(container)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Rename", "重命名"), (d, which) ->
                        mutate(RENAME, "UpdateSession", session, "title", field.getText().toString().trim()))
                .create();
        field.requestFocus();
        show(rename);
        if (rename.getWindow() != null) {
            rename.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        }
        TextView save = rename.getButton(AlertDialog.BUTTON_POSITIVE);
        save.setEnabled(false);
        field.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                String value = s.toString().trim();
                save.setEnabled(!value.isEmpty() && !value.equals(current.trim()));
            }
            @Override public void afterTextChanged(Editable s) {}
        });
    }

    void setPinned(JSONObject session, boolean pinned) {
        mutate(PIN, "UpdateSession", session, "hasPinned", true, "pinned", pinned);
    }

    void delete(JSONObject session) {
        if (!canChange(session.optString("sessionId"))) return;
        String title = session.optString("title").trim();
        if (title.isEmpty()) title = t("Untitled session", "未命名会话");
        String branch = session.optString("branch");
        JSONObject workspace = session.optJSONObject("workspaceStrategy");
        if (branch.isEmpty() && workspace != null) branch = workspace.optString("branch");
        String message = branch.isEmpty()
                ? t("The session and its conversation will be permanently deleted.",
                    "此会话及其对话记录将被永久删除。")
                : t("The session and its conversation will be permanently deleted. The branch is kept: ",
                    "此会话及其对话记录将被永久删除。以下分支会保留：") + branch;
        String state = session.optString("status");
        if (!session.optString("activeRunId").isEmpty() || state.endsWith("_RUNNING")
                || state.endsWith("_PREPARING") || state.endsWith("_WAITING_INPUT")) {
            message += t(" The current run will stop first.", "正在执行的任务会先停止。");
        }
        AlertDialog confirm = new AlertDialog.Builder(activity)
                .setTitle(t("Delete “" + title + "”?", "删除「" + title + "」？"))
                .setMessage(message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Delete", "删除"), (d, which) ->
                        mutate(DELETE, "DeleteSession", session))
                .create();
        show(confirm);
        confirm.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(ui.color(HermeshUi.RED));
    }

    void diff(JSONObject session, String owner, String device, BooleanSupplier live) {
        String id = session.optString("sessionId"), machine = session.optString("machineId");
        if (!alive() || owner.isEmpty() || device.isEmpty() || id.isEmpty() || machine.isEmpty() || !live.getAsBoolean())
            return;
        dismissDiff();
        currentDiff = new DiffDialog(owner, device, machine, id, live);
        currentDiff.open();
    }

    void dismissDiff() {
        if (currentDiff != null) {
            currentDiff.window.dismiss();
            currentDiff = null;
        }
    }

    private void mutate(String operation, String method, JSONObject session, Object... fields) {
        String id = session.optString("sessionId");
        if (!canChange(id)) return;
        JSONObject request = target(session);
        put(request, "commandId", UUID.randomUUID().toString());
        for (int i = 0; i < fields.length; i += 2) {
            put(request, (String) fields[i], fields[i + 1]);
        }
        pending.add(id);
        worker.execute(() -> {
            try {
                JSONObject response = rpc(method, request, DELETE.equals(operation) ? 60_000 : 15_000);
                main.post(() -> {
                    pending.remove(id);
                    if (alive()) changes.applied(operation, id, response);
                });
            } catch (Exception | LinkageError e) {
                main.post(() -> {
                    pending.remove(id);
                    if (alive()) errors.show(operation, message(e));
                });
            }
        });
    }

    private final class DiffDialog {
        private final String owner, device, machine, session;
        private final BooleanSupplier live;
        private final TextView summary = ui.text("", 13, HermeshUi.MUTED, false);
        private final LinearLayout body = ui.column();
        private final ScrollView vertical = new ScrollView(activity);
        private final LinearLayout panel = ui.column();
        private AlertDialog window;
        private JSONObject first;
        private SessionChanges.Page files;
        private String nextOffset = "";

        DiffDialog(String owner, String device, String machine, String session, BooleanSupplier live) {
            this.owner = owner;
            this.device = device;
            this.machine = machine;
            this.session = session;
            this.live = live;
        }

        void open() {
            ui.pad(body, 24, 8, 24, 0);
            ui.pad(summary, 0, 0, 0, 12);
            ui.add(body, summary, HermeshUi.MATCH, HermeshUi.WRAP);
            vertical.addView(panel);
            ui.add(body, vertical, HermeshUi.MATCH, ui.dp(Math.min(400, Math.max(144,
                    activity.getResources().getConfiguration().screenHeightDp * 0.52f))));
            window = new AlertDialog.Builder(activity)
                    .setTitle(t("Workspace changes", "工作区差异"))
                    .setView(body)
                    .setNegativeButton(t("Done", "完成"), null)
                    .setNeutralButton(t("Next page", "下一页"), null)
                    .create();
            show(window);
            window.setOnDismissListener(d -> {
                if (dialog == window) dialog = null;
                if (currentDiff == this) currentDiff = null;
            });
            load("", 1, false);
        }

        private void load(String requestedOffset, int page, boolean raw) {
            if (!isCurrent()) return;
            button("", null);
            summary.setText(t("Loading changes…", "正在加载差异…"));
            panel.removeAllViews();
            JSONObject request = HerService.fields("machineId", machine, "sessionId", session);
            if (!requestedOffset.isEmpty()) put(request, "offset", requestedOffset);
            JSONObject scoped = HerService.fields("ownerId", owner, "deviceKeyId", device, "request", request);
            worker.execute(() -> {
                try {
                    JSONObject result = diffRead.call(scoped);
                    SessionChanges.Page index = raw ? null : SessionChanges.firstPage(result);
                    main.post(() -> {
                        if (!isCurrent()) return;
                        if (raw) showRaw(result, requestedOffset, page);
                        else {
                            first = result;
                            files = index;
                            showFiles();
                        }
                    });
                } catch (Exception | LinkageError e) {
                    main.post(() -> {
                        if (!isCurrent()) return;
                        summary.setText(message(e));
                        button(t("Retry", "重试"), () -> load(requestedOffset, page, raw));
                    });
                }
            });
        }

        private void showFiles() {
            if (!isCurrent()) return;
            window.setTitle(t("Workspace changes", "工作区差异"));
            summary.setText(stat(first));
            panel.removeAllViews();
            if (first.optBoolean("truncated"))
                note(t("File previews use the first patch page.", "文件预览仅使用差异的第一页。"));
            for (SessionChanges.File file : files.files()) {
                String label = SessionChanges.display(file.path()) + "\n+" + file.additions() + "  /  −" + file.deletions();
                ui.add(panel, ui.action(label, false, () -> showFile(file)), HermeshUi.MATCH, HermeshUi.WRAP);
                ui.space(panel, 6);
            }
            if (files.listLimited())
                note(t("The changed file list is shortened.", "已缩短更改文件列表。"));
            String patch = first.optString("diff");
            if (files.files().isEmpty() && patch.isEmpty())
                note(t("No text changes to show.", "没有可显示的文本差异。"));
            button(patch.isEmpty() ? "" : t("Raw patch", "原始差异"), () -> showRaw(first, "", 1));
            vertical.scrollTo(0, 0);
        }

        private void showFile(SessionChanges.File file) {
            if (!isCurrent()) return;
            window.setTitle(SessionChanges.display(file.path()));
            summary.setText("+" + file.additions() + "  /  −" + file.deletions());
            panel.removeAllViews();
            SessionChanges.Section section = file.section();
            if (section != null && section.binary()) {
                note(t("Binary file. No text diff.", "二进制文件，没有文本差异。"));
            } else {
                SessionChanges.Preview preview = SessionChanges.preview(ui, section);
                if (preview.text().length() != 0) patch(preview.text());
                else note(t("No text preview on this patch page.", "此差异页没有文本预览。"));
                if (preview.partial() || section == null && first.optBoolean("truncated"))
                    note(t("Preview incomplete. Use the raw patch for more.", "预览不完整。请打开原始差异查看更多。"));
            }
            button(t("Changed files", "更改的文件"), this::showFiles);
            vertical.scrollTo(0, 0);
        }

        private String stat(JSONObject result) {
            JSONObject stat = result.optJSONObject("stat");
            if (stat == null) return "";
            return String.format(Locale.getDefault(), t("%d files · +%d / −%d", "%d 个文件 · +%d / −%d"),
                    stat.optLong("filesChanged"), stat.optLong("insertions"), stat.optLong("deletions"));
        }

        private void showRaw(JSONObject result, String previousOffset, int page) {
            if (!isCurrent()) return;
            window.setTitle(t("Raw patch", "原始差异"));
            String summaryText = stat(result);
            nextOffset = result.optString("nextOffset");
            boolean more = result.optBoolean("truncated") && isForwardOffset(previousOffset, nextOffset);
            if (more || page > 1) {
                String pageText = String.format(Locale.getDefault(), t("Page %d", "第 %d 页"), page);
                summaryText = summaryText.isEmpty() ? pageText : summaryText + " · " + pageText;
            }
            summary.setText(summaryText);
            String diff = result.optString("diff");
            panel.removeAllViews();
            ui.add(panel, ui.action(t("Changed files", "更改的文件"), false, this::showFiles),
                    HermeshUi.MATCH, HermeshUi.WRAP);
            if (diff.isEmpty()) note(t("No text changes to show.", "没有可显示的文本差异。"));
            else patch(diff);
            vertical.scrollTo(0, 0);
            button(more ? t("Next page", "下一页") : "", () -> load(nextOffset, page + 1, true));
        }

        private void patch(CharSequence text) {
            TextView view = ui.text(text, 13, HermeshUi.INK, false);
            view.setTypeface(Typeface.MONOSPACE);
            view.setTextIsSelectable(true);
            view.setHorizontallyScrolling(true);
            HorizontalScrollView horizontal = new HorizontalScrollView(activity);
            horizontal.addView(view);
            ui.add(panel, horizontal, HermeshUi.MATCH, HermeshUi.WRAP);
        }

        private void note(String text) {
            TextView note = ui.text(text, 13, HermeshUi.MUTED, false);
            ui.pad(note, 0, 8, 0, 10);
            ui.add(panel, note, HermeshUi.MATCH, HermeshUi.WRAP);
        }

        private void button(String title, Runnable action) {
            TextView button = window.getButton(AlertDialog.BUTTON_NEUTRAL);
            button.setText(title);
            button.setVisibility(title.isEmpty() ? View.GONE : View.VISIBLE);
            button.setOnClickListener(v -> {
                if (isCurrent() && action != null) action.run();
            });
        }

        private boolean isCurrent() {
            if (!alive() || currentDiff != this || dialog != window || !window.isShowing()) return false;
            if (live.getAsBoolean()) return true;
            window.dismiss();
            return false;
        }
    }

    private static boolean isForwardOffset(String previous, String next) {
        try {
            return Long.compareUnsigned(Long.parseUnsignedLong(next),
                    previous.isEmpty() ? 0 : Long.parseUnsignedLong(previous)) > 0;
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    private static JSONObject target(JSONObject session) {
        JSONObject request = new JSONObject();
        put(request, "sessionId", session.optString("sessionId"));
        String machine = session.optString("machineId");
        if (!machine.isEmpty()) put(request, "machineId", machine);
        return request;
    }

    private static JSONObject rpc(String method, JSONObject request, int timeout) throws Exception {
        byte[] reply = NativeCore.unary(SESSION + method,
                request.toString().getBytes(StandardCharsets.UTF_8), timeout);
        return new JSONObject(new String(reply, StandardCharsets.UTF_8));
    }

    private static void put(JSONObject target, String key, Object value) {
        try {
            target.put(key, value);
        } catch (JSONException e) {
            throw new IllegalArgumentException("Could not encode " + key, e);
        }
    }

    private boolean canChange(String id) {
        return alive() && !id.isEmpty() && !pending.contains(id);
    }

    private void show(AlertDialog next) {
        if (dialog != null) dialog.dismiss();
        dialog = next;
        next.setOnDismissListener(d -> {
            if (dialog == next) dialog = null;
        });
        next.show();
    }

    private boolean alive() {
        return !closed && !activity.isFinishing() && !activity.isDestroyed();
    }

    private String message(Throwable error) {
        String message = error.getMessage();
        return message != null && !message.trim().isEmpty()
                ? message : t("The session request did not complete.", "会话操作未完成。");
    }

    private String t(String en, String zh) {
        return ui.t(en, zh);
    }

    @Override public void close() {
        closed = true;
        if (dialog != null) dialog.dismiss();
        worker.shutdownNow();
    }
}
