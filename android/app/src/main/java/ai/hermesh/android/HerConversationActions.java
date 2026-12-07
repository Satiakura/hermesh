package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static ai.hermesh.android.HermeshUi.MATCH;
import static ai.hermesh.android.HermeshUi.WRAP;

/** Menus for task-backed Her conversations; the default Her conversation is not a task. */
final class HerConversationActions {
    enum Action {
        READ("read"), ARCHIVED("archived"), RENAME("rename"), ARCHIVE("archive"), RESTORE("restore");

        final String wire;
        Action(String wire) { this.wire = wire; }
    }

    record Scope(String owner, String device, String machine, String session) {
        boolean valid() { return !owner.isEmpty() && !device.isEmpty() && !machine.isEmpty(); }
        Scope environment() { return new Scope(owner, device, machine, ""); }
    }

    interface Transport {
        void call(Scope scope, Action action, String title, JSONObject before, HerService.SettingsResult result);
    }

    private final Activity activity;
    private final HermeshUi ui;
    private final Supplier<Scope> current;
    private final Transport transport;
    private HerFamilyArchive familyArchive;
    private BooleanSupplier archiveForeground;
    private AlertDialog dialog;

    HerConversationActions(Activity activity, HermeshUi ui, Supplier<Scope> current, Transport transport) {
        this.activity = activity;
        this.ui = ui;
        this.current = current;
        this.transport = transport;
    }

    void setFamilyArchive(HerFamilyArchive archive, BooleanSupplier foreground) {
        familyArchive = archive;
        archiveForeground = foreground;
    }

    void manage(JSONObject row, boolean online) {
        Scope scope = current.get();
        if (!online || !scope.valid() || !matches(row, scope)) return;
        dismiss();
        boolean archived = archived(row);
        boolean canArchive = canArchive(row);
        Action change = archived ? Action.RESTORE : Action.ARCHIVE;
        String changeLabel = name(change);
        String[] choices = archived || canArchive
                ? new String[]{name(Action.RENAME), changeLabel}
                : new String[]{name(Action.RENAME)};
        dialog = new AlertDialog.Builder(activity).setTitle(t("Conversation actions", "对话操作"))
                .setItems(choices, (d, choice) -> {
                    if (dialog != d || !scope.equals(current.get())) return;
                    if (choice == 0) rename(scope, row);
                    else if (change == Action.ARCHIVE && familyArchive != null) {
                        dismiss();
                        familyArchive.review(scope, displayName(row),
                                () -> archiveForeground.getAsBoolean() && scope.equals(current.get()));
                    }
                    else confirm(scope, row, change);
                })
                .setNegativeButton(android.R.string.cancel, null).show();
    }

    void dismiss() {
        if (dialog != null) dialog.dismiss();
        dialog = null;
    }

    AlertDialog window() { return dialog; }

    private void rename(Scope scope, JSONObject row) {
        EditText input = ui.input(t("Conversation name", "对话名称"), false);
        input.setText(row.optString("title"));
        input.selectAll();
        input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(80)});
        LinearLayout form = ui.column();
        ui.pad(form, 24, 8, 24, 0);
        ui.add(form, input, MATCH, WRAP);
        AlertDialog shown = new AlertDialog.Builder(activity).setTitle(name(Action.RENAME))
                .setView(form).setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Rename", "重命名"), null).create();
        dialog = shown;
        shown.show();
        shown.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String title = input.getText().toString().trim();
            if (title.isEmpty()) {
                input.setError(t("Enter a conversation name.", "请输入对话名称。"));
                return;
            }
            shown.dismiss();
            submit(scope, Action.RENAME, title);
        });
    }

    private void confirm(Scope scope, JSONObject row, Action action) {
        String detail = action == Action.ARCHIVE
                ? t("Your messages stay available in Archived conversations. You can restore the conversation to send new messages.",
                    "消息仍可在已归档对话中查看。恢复对话后即可继续发送消息。")
                : t("This moves the conversation back to your active list and lets you send new messages.",
                    "此操作会将对话移回使用中的列表，你可以继续发送消息。");
        dialog = new AlertDialog.Builder(activity).setTitle(name(action))
                .setMessage(displayName(row) + "\n\n" + detail)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(action == Action.ARCHIVE ? t("Archive", "归档") : t("Restore", "恢复"),
                        (d, which) -> submit(scope, action, "")).show();
    }

    private void submit(Scope scope, Action action, String title) {
        if (!scope.equals(current.get())) return;
        transport.call(scope, action, title, null, (result, error) -> {
            if (!sameEnvironment(scope)) return;
            JSONObject row = result == null ? null : result.optJSONObject("session");
            if (error == null && matches(row, scope) && (action == Action.RENAME ||
                    archived(row) == (action == Action.ARCHIVE))) return;
            if (dialog != null && dialog.isShowing()) return;
            dialog = new AlertDialog.Builder(activity).setTitle(name(action))
                    .setMessage(t("The machine didn't confirm this change. Open the conversation again to check its current state.",
                                  "机器未确认此次更改。请重新打开对话，查看当前状态。"))
                    .setPositiveButton(android.R.string.ok, null).show();
        });
    }

    void archivedList(Consumer<JSONObject> select) {
        Scope scope = current.get().environment();
        if (!scope.valid()) return;
        dismiss();
        ArchivedList list = new ArchivedList(scope, select);
        list.render();
        list.fetch();
    }

    private final class ArchivedList {
        final Scope scope;
        final Consumer<JSONObject> select;
        final Map<String, JSONObject> rows = new LinkedHashMap<>();
        AlertDialog window;
        JSONObject before;
        boolean loading = true, failed, done;

        ArchivedList(Scope scope, Consumer<JSONObject> select) {
            this.scope = scope;
            this.select = select;
        }

        void fetch() {
            transport.call(scope, Action.ARCHIVED, "", before, (result, error) -> {
                if (!sameEnvironment(scope) || window != dialog || !window.isShowing()) return;
                loading = false;
                failed = error != null || result == null;
                if (!failed) {
                    String previous = before == null ? "" : before.toString();
                    before = result.optJSONObject("next");
                    done = before == null || before.toString().equals(previous);
                    JSONArray listed = result.optJSONArray("sessions");
                    for (int i = 0; listed != null && i < listed.length(); i++) {
                        JSONObject row = listed.optJSONObject(i);
                        if (archived(row) && scope.machine.equals(row.optString("machineId"))
                                && "her".equals(row.optString("agent")) && !row.optString("sessionId").isEmpty()) {
                            rows.put(row.optString("sessionId"), row);
                        }
                    }
                }
                render();
            });
        }

        void render() {
            if (window == null) {
                LinearLayout content = ui.column();
                ui.pad(content, 16, 5, 16, 10);
                window = new AlertDialog.Builder(activity).setTitle(t("Archived conversations", "已归档对话"))
                        .setView(ui.scroll(content)).setPositiveButton(t("Done", "完成"), null).create();
                windowBody = content;
                dialog = window;
                window.show();
            }
            windowBody.removeAllViews();
            for (JSONObject row : rows.values()) {
                ui.add(windowBody, ui.action(displayName(row), false, () -> {
                    if (!sameEnvironment(scope) || window != dialog) return;
                    window.dismiss();
                    select.accept(row);
                }), MATCH, WRAP);
            }
            if (loading || failed || rows.isEmpty()) {
                String label = loading ? t("Loading archived conversations…", "正在加载已归档对话…")
                        : failed ? t("Can't load archived conversations. Check the machine connection.", "无法加载已归档对话，请检查机器连接。")
                        : done ? t("No archived conversations", "没有已归档对话")
                        : t("No Her conversations on this page", "此页没有已归档的 Her 对话");
                ui.add(windowBody, ui.text(label, 14, HermeshUi.MUTED, false), MATCH, WRAP);
            }
            if (!loading && (failed || !done)) {
                View more = ui.action(failed ? t("Try again", "重试") : t("Load more", "加载更多"), false, () -> {
                    if (!sameEnvironment(scope) || window != dialog) return;
                    loading = true;
                    render();
                    fetch();
                });
                ui.add(windowBody, more, MATCH, WRAP);
            }
        }

        LinearLayout windowBody;
    }

    private boolean sameEnvironment(Scope expected) { return expected.environment().equals(current.get().environment()); }

    private String name(Action action) {
        return switch (action) {
            case RENAME -> t("Rename conversation", "重命名对话");
            case ARCHIVE -> t("Archive conversation", "归档对话");
            case RESTORE -> t("Restore conversation", "恢复对话");
            default -> throw new IllegalArgumentException();
        };
    }

    private String displayName(JSONObject row) {
        String title = row.optString("title");
        return title.isEmpty() ? t("Untitled conversation", "未命名对话") : title;
    }

    static boolean matches(JSONObject row, Scope scope) {
        return row != null && !scope.session.isEmpty() && scope.session.equals(row.optString("sessionId"))
                && scope.machine.equals(row.optString("machineId")) && "her".equals(row.optString("agent"));
    }

    static boolean archived(JSONObject row) {
        return row != null && "SESSION_STATUS_ARCHIVED".equals(row.optString("status"));
    }

    static boolean writable(JSONObject row) {
        return row != null && switch (row.optString("status")) {
            case "SESSION_STATUS_QUEUED", "SESSION_STATUS_PREPARING", "SESSION_STATUS_RUNNING",
                 "SESSION_STATUS_IDLE", "SESSION_STATUS_CRASHED", "SESSION_STATUS_WAITING_INPUT" -> true;
            default -> false;
        };
    }

    static boolean canArchive(JSONObject row) {
        String state = row == null ? "" : row.optString("status");
        return ("SESSION_STATUS_IDLE".equals(state) || "SESSION_STATUS_CRASHED".equals(state))
                && row.optString("activeRunId").isEmpty() && row.optString("pendingRequestId").isEmpty()
                && row.optInt("queuedRunCount") == 0 && row.optInt("activeBackgroundCount") == 0
                && row.optInt("activeDaemonCount") == 0;
    }

    static JSONObject request(Scope scope, Action action, String name, JSONObject before) {
        JSONObject packet = new JSONObject(Map.of("owner", scope.owner, "device", scope.device,
                "machine", scope.machine, "action", action.wire));
        try {
            if (action != Action.ARCHIVED) packet.put("session", scope.session);
            if (action == Action.RENAME) packet.put("title", name);
            if (action != Action.ARCHIVED && action != Action.READ) packet.put("command", UUID.randomUUID().toString());
            if (action == Action.ARCHIVED && before != null) packet.put("before", before);
        } catch (org.json.JSONException e) {
            throw new IllegalArgumentException(e);
        }
        return packet;
    }

    private String t(String en, String zh) { return ui.t(en, zh); }
}
