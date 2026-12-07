package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static ai.hermesh.android.HermeshUi.*;

/** Local account selector. A profile change never signs out or erases another account. */
final class ProfilesPage implements AutoCloseable {
    interface Result {
        void complete(JSONObject response, String error);
    }

    interface Rpc {
        void call(String method, JSONObject request, Result completion);
    }

    interface Listener {
        void onProfileChanging();
        void onProfileChanged(String id, boolean added, boolean signedOut);
    }

    private final Activity activity;
    private final HermeshUi ui;
    private final Rpc rpc;
    private final Listener listener;
    private AlertDialog sheet, confirm;
    private LinearLayout content;
    private List<Profile> profiles = List.of();
    private int generation;
    private boolean closed, loading, changing;
    private String error = "";

    ProfilesPage(Activity activity, Rpc rpc, Listener listener) {
        this.activity = activity;
        this.ui = new HermeshUi(activity);
        this.rpc = rpc;
        this.listener = listener;
    }

    void show() {
        if (closed || sheet != null || activity.isFinishing() || activity.isDestroyed()) return;
        content = ui.column();
        ui.pad(content, 24, 8, 24, 8);
        sheet = new AlertDialog.Builder(activity)
                .setTitle(t("Accounts on this device", "此设备上的账号"))
                .setView(ui.scroll(content))
                .setPositiveButton(t("Done", "完成"), null)
                .create();
        sheet.setOnDismissListener(d -> {
            if (confirm != null) confirm.dismiss();
            sheet = confirm = null;
            profiles = List.of();
            generation++;
        });
        sheet.show();
        load();
    }

    private void load() {
        loading = true;
        error = "";
        int expected = ++generation;
        render();
        rpc.call("ListProfiles", new JSONObject(), (response, failure) ->
                activity.runOnUiThread(() -> {
                    if (!current(expected)) return;
                    loading = false;
                    if (failure != null && !failure.isEmpty()) {
                        error = failure;
                    } else {
                        try {
                            profiles = readProfiles(response);
                        } catch (JSONException invalid) {
                            error = t("Could not read the accounts on this device.",
                                    "无法读取此设备上的账号。");
                        }
                    }
                    render();
                }));
    }

    private void render() {
        if (sheet == null) return;
        content.removeAllViews();
        sheet.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(!changing);
        sheet.setCancelable(!changing);
        sheet.setCanceledOnTouchOutside(false);
        if (loading || changing) {
            writeStatus(loading ? t("Reading accounts…", "正在读取账号…")
                    : t("Changing accounts…", "正在切换账号…"), MUTED);
            return;
        }
        if (!error.isEmpty()) {
            writeStatus(error, RED);
            ui.add(content, ui.action(t("Reload accounts", "重新加载账号"), false, this::load), MATCH, WRAP);
            return;
        }
        for (Profile profile : profiles) {
            LinearLayout row = ui.card(SURFACE, FAINT, 12);
            ui.add(row, ui.title(name(profile), 15), MATCH, WRAP);
            String state = description(profile);
            if (!state.isEmpty()) {
                ui.space(row, 5);
                ui.add(row, ui.text(state, 13, MUTED, false), MATCH, WRAP);
            }
            if (!profile.current) {
                ui.space(row, 8);
                ui.add(row, ui.action(t("Switch to this account", "切换到此账号"), false,
                        () -> consider(profile)), MATCH, WRAP);
            }
            ui.add(content, row, MATCH, WRAP);
            ui.space(content, 8);
        }
        if (canAdd(profiles)) {
            ui.add(content, ui.action(t("Add another account", "添加其他账号"), false,
                    () -> consider(null)), MATCH, WRAP);
        } else {
            writeStatus(t("To finish adding an account, close this list and sign in or connect to a workspace.",
                    "关闭此列表后，登录或连接工作台即可完成账号设置。"), MUTED);
        }
    }

    private void writeStatus(String text, int color) {
        TextView label = ui.text(text, 14, color, false);
        label.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.add(content, label, MATCH, WRAP);
        ui.space(content, 8);
    }

    private void consider(Profile target) {
        if (changing || loading || !error.isEmpty()) return;
        boolean adding = target == null;
        String title = adding ? t("Add another account?", "添加其他账号？")
                : t("Switch to " + name(target) + "?", "切换到「" + name(target) + "」？");
        String message = adding
                ? t("This creates a separate place to sign in or pair. Your existing accounts, pairing and keys stay on this device.",
                    "你将进入一个独立的档案进行登录或配对。现有账号、配对和密钥仍保留在这台设备上。")
                : t("Only the selected account will be active here. The previous account and its pairing stay on this device.",
                    "本机将使用所选账号，原账号及其配对会保留在本机。");
        if (!adding && target.signedOut) {
            message += t(" You will need to sign in again.", "切换后需重新登录。");
        }
        confirm = new AlertDialog.Builder(activity)
                .setTitle(title).setMessage(message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(adding ? t("Add account", "添加账号") : t("Switch account", "切换账号"),
                        (d, which) -> change(target))
                .show();
    }

    private void change(Profile target) {
        if (sheet == null || loading || changing || !error.isEmpty()) return;
        boolean adding = target == null;
        if (adding ? !canAdd(profiles) : target.current || !profiles.contains(target)) return;
        changing = true;
        int expected = ++generation;
        render();
        listener.onProfileChanging();
        JSONObject request = new JSONObject();
        if (!adding) {
            try {
                request.put("id", target.id);
            } catch (JSONException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
        rpc.call(adding ? "AddProfile" : "SwitchProfile", request, (response, failure) ->
                activity.runOnUiThread(() -> {
                    if (!current(expected)) return;
                    changing = false;
                    if (failure != null && !failure.isEmpty()) {
                        error = failure;
                        render();
                        return;
                    }
                    String id = adding ? (response == null ? "" : response.optString("id")) : target.id;
                    if (id.isEmpty()) {
                        error = t("Could not confirm the new account. Reload accounts to check.",
                                "无法确认新账号。请重新加载账号并检查。");
                        render();
                        return;
                    }
                    sheet.dismiss();
                    listener.onProfileChanged(id, adding, !adding && target.signedOut);
                }));
    }

    private boolean current(int expected) {
        return expected == generation && sheet != null && !closed
                && !activity.isFinishing() && !activity.isDestroyed();
    }

    private String name(Profile profile) {
        if (!profile.account.isEmpty()) return profile.account;
        if (profile.ownerId.isEmpty()) return t("Not set up", "尚未设置");
        if (!profile.relayHost.isEmpty()) return profile.relayHost;
        return t("Workspace", "工作台") + " " + ownerCode(profile.ownerId);
    }

    private String description(Profile profile) {
        List<String> labels = new ArrayList<>();
        if (profile.current) labels.add(t("Current account", "当前账号"));
        if (profile.signedOut) labels.add(t("Signed out", "已退出登录"));
        if (profile.machineOnly) labels.add(t("Machine only", "仅执行机器"));
        if (!profile.relayHost.isEmpty() && !profile.relayHost.equals(name(profile))) labels.add(profile.relayHost);
        if (profile.account.isEmpty() && !profile.relayHost.isEmpty() && !profile.ownerId.isEmpty()) {
            labels.add(ownerCode(profile.ownerId));
        }
        return String.join(" · ", labels);
    }

    private static String ownerCode(String ownerId) {
        return ownerId.substring(0, Math.min(ownerId.length(), 12));
    }

    static List<Profile> readProfiles(JSONObject response) throws JSONException {
        if (response == null) throw new JSONException("Missing response");
        JSONArray rows = response.getJSONArray("profiles");
        List<Profile> result = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        int currents = 0;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            String id = row.getString("id");
            if (id.isEmpty() || !ids.add(id)) throw new JSONException("Invalid profile list");
            Profile profile = new Profile(id, row.optString("ownerId"), row.optString("account"),
                    relayHost(row.optString("relayUrl")), row.optBoolean("current"), row.optBoolean("signedOut"),
                    row.optBoolean("machineOnly"));
            if (profile.current) {
                currents++;
                result.add(0, profile);
            } else if (profile.configured()) {
                result.add(profile);
            }
        }
        if (currents != 1) throw new JSONException("Expected one active profile");
        return List.copyOf(result);
    }

    static boolean canAdd(List<Profile> profiles) {
        return !profiles.isEmpty() && profiles.get(0).current && profiles.get(0).configured();
    }

    private static String relayHost(String address) {
        try {
            URI uri = URI.create(address);
            String host = uri.getHost();
            if (host != null && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) {
                if (host.contains(":") && !host.startsWith("[")) host = "[" + host + "]";
                return uri.getPort() == -1 ? host : host + ":" + uri.getPort();
            }
        } catch (IllegalArgumentException ignored) {
            // An unusual relay value is not needed to identify this account.
        }
        return "";
    }

    static record Profile(String id, String ownerId, String account, String relayHost,
                          boolean current, boolean signedOut, boolean machineOnly) {
        boolean configured() { return !ownerId.isEmpty() || machineOnly; }
    }

    private String t(String en, String zh) { return ui.t(en, zh); }

    @Override public void close() {
        closed = true;
        if (sheet != null) sheet.dismiss();
    }
}
