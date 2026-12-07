package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Map;
import java.util.function.Supplier;

import static ai.hermesh.android.HermeshUi.*;

/** Reviews an existing owner's signed erase; the hosted account is a separate operation. */
final class WorkspaceErase {
    static final String STATUS = "EraseStatusScoped";
    static final String BEGIN = "EraseEverythingScoped";
    static final String FINISH = "FinishEraseScoped";
    interface Result { void complete(JSONObject response, String error); }
    interface Rpc { void call(String owner, String device, String method, JSONObject request, Result result); }

    private final Activity activity;
    private final HermeshUi ui;
    private final Supplier<JSONObject> status;
    private final Rpc rpc;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Flow current;

    WorkspaceErase(Activity activity, HermeshUi ui, Supplier<JSONObject> status, Rpc rpc) {
        this.activity = activity;
        this.ui = ui;
        this.status = status;
        this.rpc = rpc;
    }

    void show() {
        JSONObject workspace = status.get();
        if (!eligible(workspace)) return;
        dismiss();
        if (activity.isFinishing() || activity.isDestroyed()) return;
        current = new Flow(workspace.optString("ownerId"), workspace.optString("deviceKeyId"));
        current.open();
    }

    void update() {
        if (current != null && !current.active()) dismiss();
    }

    void dismiss() {
        Flow flow = current;
        current = null;
        if (flow != null) {
            main.removeCallbacks(flow.poll);
            if (flow.dialog != null) flow.dialog.dismiss();
        }
    }

    static boolean eligible(JSONObject status) {
        return status.optBoolean("initialized") && !status.optBoolean("removed")
                && !status.optBoolean("signedOut") && !status.optBoolean("machineOnly")
                && status.optString("ownerId").matches("o_[a-z2-7]{24}")
                && status.optString("deviceKeyId").matches("[a-z2-7]{52}");
    }

    private final class Flow {
        final String owner, device;
        final Runnable poll = this::poll;
        AlertDialog dialog;
        LinearLayout body, items;
        TextView state;
        EditText input;
        String expected = "", erase = "";
        long deadline;
        boolean working;

        Flow(String owner, String device) {
            this.owner = owner;
            this.device = device;
        }

        boolean active() {
            JSONObject now = status.get();
            return current == this && eligible(now) && owner.equals(now.optString("ownerId"))
                    && device.equals(now.optString("deviceKeyId"));
        }

        void open() {
            body = ui.column();
            ui.pad(body, 24, 12, 24, 10);
            state = ui.text(t("Loading the workspace and affected devices…", "正在读取工作台和受影响的设备…"), 14, MUTED, false);
            ui.add(body, state, MATCH, WRAP);
            items = ui.column();
            ui.add(body, items, MATCH, WRAP);
            input = ui.input(t("Type the account or relay address", "输入账号或中继地址"), false);
            input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
            input.setImeOptions(input.getImeOptions() | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
            input.setVisibility(View.GONE);
            input.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) { buttons(); }
                @Override public void afterTextChanged(Editable s) {}
            });
            ui.add(body, input, MATCH, WRAP);
            dialog = new AlertDialog.Builder(activity)
                    .setTitle(t("Erase workspace", "清除工作台"))
                    .setView(ui.scroll(body))
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(t("Erase workspace", "清除工作台"), null)
                    .create();
            dialog.setOnDismissListener(ignored -> { if (current == this) dismiss(); });
            dialog.show();
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(ignored -> submitOrFinish());
            buttons();
            rpc.call(owner, device, STATUS, new JSONObject(), (response, error) -> {
                if (!active()) return;
                if (error != null || response == null) {
                    message(t("Could not load the erase review. Close this page and try again.", "无法加载清除预览。请关闭后重试。"), true);
                    return;
                }
                if (validEraseId(response.optString("eraseId"))) {
                    beginProgress(response);
                    return;
                }
                expected = response.optString("confirmationText");
                if (expected.isBlank() || expected.length() > 512) {
                    expected = "";
                    message(t("The workspace did not provide a confirmation address.", "工作台未提供可用于确认的地址。"), true);
                    return;
                }
                renderItems(response.optJSONArray("items"));
                message(t("This removes the workspace’s Hermesh records and unpairs its devices, machines and agents. "
                                + "Project repositories, worktrees with uncommitted changes, other workspaces and your account stay. "
                                + "Files saved outside Hermesh and old Android drafts may remain. This cannot be undone.",
                        "此操作会删除该工作台的 Hermesh 记录，解除设备、电脑和智能体的配对。项目仓库、有未提交更改的工作树、其他工作台及账号本身会保留。应用外另存的文件和旧版 Android 草稿可能仍在。此操作无法撤销。"), false);
                TextView label = ui.text(t("Type to confirm: ", "请输入以下内容以确认：") + expected, 14, INK, true);
                body.addView(label, body.indexOfChild(input), new LinearLayout.LayoutParams(-1, -2));
                input.setVisibility(View.VISIBLE);
                buttons();
            });
        }

        void submitOrFinish() {
            if (!active() || working) return;
            if (!erase.isEmpty()) {
                finish();
                return;
            }
            if (!matches()) return;
            String confirmation = input.getText().toString().trim();
            working = true;
            buttons();
            message(t("Confirm with Android to authorize this workspace erase…",
                    "请通过 Android 身份验证授权清除此工作台…"), false);
            rpc.call(owner, device, BEGIN, new JSONObject(Map.of("confirmation", confirmation)), (response, error) -> {
                if (!active()) return;
                working = false;
                if (error != null || response == null || !validEraseId(response.optString("eraseId"))) {
                    input.setText("");
                    message(t("The erase was not confirmed. Reopen this page to check its status.",
                            "此次清除未得到确认。请重新打开页面查看状态。"), true);
                    expected = "";
                    buttons();
                    return;
                }
                beginProgress(response);
            });
        }

        void beginProgress(JSONObject reply) {
            erase = reply.optString("eraseId");
            deadline = SystemClock.elapsedRealtime() + 15_000;
            expected = "";
            input.setText("");
            input.setVisibility(View.GONE);
            message(t("Waiting for the workspace’s online devices to report. This phone resets last.",
                    "正在等待工作台中在线的设备报告结果。这台手机将最后重置。"), false);
            working = true;
            buttons();
            main.post(poll);
        }

        void poll() {
            if (!active() || erase.isEmpty()) return;
            if (SystemClock.elapsedRealtime() >= deadline) {
                finish();
                return;
            }
            rpc.call(owner, device, STATUS, new JSONObject(Map.of("eraseId", erase)), (response, error) -> {
                if (!active()) return;
                JSONArray rows = response == null ? null : response.optJSONArray("items");
                if (rows != null) renderItems(rows);
                if (rows != null && allReported(rows)) finish();
                else main.postDelayed(poll, 1_000);
            });
        }

        void finish() {
            if (!active() || !validEraseId(erase)) return;
            working = true;
            buttons();
            rpc.call(owner, device, FINISH, new JSONObject(Map.of("eraseId", erase)), (response, error) -> {
                if (!active()) return;
                if (error == null && response != null) dismiss();
                else {
                    working = false;
                    message(t("Could not finish the reset on this phone. You can retry finishing without signing again.",
                            "无法完成本机重置。可以重试完成，无需再次授权。"), true);
                    buttons();
                }
            });
        }

        boolean matches() {
            return !expected.isEmpty() && expected.equalsIgnoreCase(input.getText().toString().trim());
        }

        void buttons() {
            if (dialog == null || !dialog.isShowing()) return;
            Button positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            positive.setText(erase.isEmpty() ? t("Erase workspace", "清除工作台") : t("Finish reset", "完成重置"));
            positive.setEnabled(!working && (matches() || validEraseId(erase)));
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(!working);
            dialog.setCancelable(!working);
            input.setEnabled(!working);
        }

        void message(String text, boolean error) {
            state.setText(text);
            state.setTextColor(ui.color(error ? RED : MUTED));
            state.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        }

        void renderItems(JSONArray rows) {
            items.removeAllViews();
            if (rows == null) return;
            for (String kind : new String[]{"device", "machine", "agent"}) {
                boolean header = false;
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject row = rows.optJSONObject(i);
                    if (row == null || !kind.equals(row.optString("kind"))) continue;
                    if (!header) {
                        header = true;
                        ui.space(items, 8);
                        ui.add(items, ui.text(switch (kind) {
                            case "device" -> t("Trusted devices", "可信设备");
                            case "machine" -> t("Computers", "电脑");
                            default -> t("Agents", "智能体");
                        }, 14, INK, true), MATCH, WRAP);
                    }
                    String label = row.optBoolean("thisDevice") ? t("This phone", "本机")
                            : row.optString("name").replaceAll("[\\p{Cc}\\p{Cf}]", " ");
                    if (label.length() > 160) label = label.substring(0, 160);
                    String progress = row.optBoolean("done") ? t(" · Done", " · 已完成")
                            : (row.optBoolean("thisDevice") || row.optBoolean("online") || "agent".equals(kind)) ? ""
                            : t(" · Offline", " · 离线");
                    ui.add(items, ui.text(label + progress, 14, MUTED, false), MATCH, WRAP);
                }
            }
        }
    }

    private static boolean allReported(JSONArray items) {
        for (int i = 0; i < items.length(); i++) {
            JSONObject row = items.optJSONObject(i);
            if (row != null && !row.optBoolean("thisDevice") && row.optBoolean("online")
                    && !row.optBoolean("done")) return false;
        }
        return true;
    }

    private static boolean validEraseId(String id) { return id.matches("[0-9a-f]{32}"); }

    private String t(String en, String zh) { return ui.t(en, zh); }
}
