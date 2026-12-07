package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.widget.LinearLayout;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static ai.hermesh.android.HermeshUi.MATCH;
import static ai.hermesh.android.HermeshUi.MUTED;
import static ai.hermesh.android.HermeshUi.WRAP;

/** View saved site allowances and restore Ask for one exact site on this Her computer. */
final class HerBrowserSites {
    interface Calls {
        void list(HerService.SettingsResult result);
        void revoke(String origin, String level, String version, HerService.SettingsResult result);
    }

    private record Site(String origin, String level) {}
    private record Listing(String version, List<Site> sites) {}
    private record Revoked(Site site, String version) {}
    private final Activity activity;
    private final HermeshUi ui;
    private final String computer;
    private final HerService.ModelProviderScope scope;
    private final Calls calls;
    private final LinearLayout body;
    private final AlertDialog dialog;
    private AlertDialog confirmation;
    private Listing listing;
    private int generation;
    private boolean reading, saving;
    private String notice;

    HerBrowserSites(Activity activity, HermeshUi ui, String computer, HerService.ModelProviderScope scope, Calls calls) {
        this.activity = activity;
        this.ui = ui;
        this.computer = computer;
        this.scope = scope;
        this.calls = calls;
        body = ui.column();
        ui.pad(body, 24, 8, 24, 12);
        dialog = new AlertDialog.Builder(activity).setTitle(t("Saved site permissions", "已保存的站点权限"))
                .setView(ui.scroll(body)).setPositiveButton(t("Done", "完成"), null).create();
        dialog.setOnDismissListener(ignored -> invalidate());
    }

    void show() {
        if (dialog.isShowing()) return;
        dialog.show();
        load("", null);
    }

    void dismiss() {
        invalidate();
        dialog.dismiss();
    }

    private void invalidate() {
        generation++;
        reading = saving = false;
        listing = null;
        closeConfirmation();
    }

    private void closeConfirmation() {
        AlertDialog old = confirmation;
        confirmation = null;
        if (old != null && old.isShowing()) old.dismiss();
    }

    private void load(String report, Revoked revoked) {
        closeConfirmation();
        int request = ++generation;
        reading = true;
        saving = false;
        listing = null;
        notice = report;
        render();
        calls.list((reply, error) -> {
            if (!dialog.isShowing() || generation != request) return;
            reading = false;
            listing = error == null ? read(reply) : null;
            if (revoked != null) {
                boolean matches = listing != null && revoked.version().equals(listing.version())
                        && listing.sites().stream().noneMatch(row -> row.origin().equals(revoked.site().origin()));
                notice = matches ? t("Site permission changed to Ask first.", "站点权限已改为先询问。") : unconfirmed();
            } else if (listing == null && notice.isEmpty()) {
                notice = "unimplemented".equals(error)
                        ? t("This computer does not support reading saved site permissions here.",
                                "此电脑不支持在这里读取已保存的站点权限。")
                        : t("Could not read saved site permissions.", "无法读取已保存的站点权限。");
            }
            render();
        });
    }

    private void render() {
        body.removeAllViews();
        line(computer);
        line(t("These are saved allowances. Site permissions already in use in a conversation are separate.",
                "这里显示已保存的允许规则。对话中已生效的权限另行管理。"));
        if (reading) line(t("Reading saved site permissions…", "正在读取已保存的站点权限…"));
        if (saving) line(t("Changing site permission…", "正在更改站点权限…"));
        if (!notice.isEmpty()) line(notice);
        Listing shown = listing;
        if (shown != null) {
            if (shown.sites().isEmpty()) line(t("No saved site allowances to revoke.", "没有可撤销的站点允许规则。"));
            for (Site site : shown.sites()) {
                ui.add(body, ui.title(site.origin(), 14), MATCH, WRAP);
                line("navigate".equals(site.level()) ? t("Open only", "仅打开") : t("Open and act", "打开并操作"));
                var restore = ui.action(t("Restore Ask", "恢复先询问"), false, () -> confirm(shown, site));
                restore.setContentDescription(t("Restore Ask for ", "恢复先询问：") + site.origin());
                ui.add(body, restore, MATCH, WRAP);
                ui.space(body, 8);
            }
        }
        if (!reading && !saving) ui.add(body, ui.action(t("Refresh", "刷新"), false, () -> load("", null)), MATCH, WRAP);
    }

    private void confirm(Listing expected, Site site) {
        if (!dialog.isShowing() || listing != expected || reading || saving || confirmation != null) return;
        AlertDialog prompt = new AlertDialog.Builder(activity)
                .setTitle(t("Restore Ask for this site?", "此站点恢复先询问？"))
                .setMessage(String.format(Locale.ROOT,
                        t("On %s, set the saved permission for %s to Ask first. This does not change permissions already granted in a conversation.",
                                "在 %s 上，将 %s 的已保存权限改为先询问。此操作不会更改已在对话中授予的权限。"),
                        computer, site.origin()))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Restore Ask", "恢复先询问"), (d, which) -> {
                    if (confirmation != d || !dialog.isShowing() || listing != expected || reading || saving) return;
                    closeConfirmation();
                    revoke(expected, site);
                }).create();
        confirmation = prompt;
        prompt.setOnDismissListener(ignored -> { if (confirmation == prompt) confirmation = null; });
        prompt.show();
    }

    private void revoke(Listing expected, Site site) {
        int request = ++generation;
        saving = true;
        listing = null;
        notice = "";
        render();
        calls.revoke(site.origin(), site.level(), expected.version(), (reply, error) -> {
            if (!dialog.isShowing() || generation != request) return;
            Revoked saved = error == null ? readReceipt(reply, expected, site) : null;
            load(saved == null ? unconfirmed() : "", saved);
        });
    }

    private String unconfirmed() {
        return t("Could not confirm the site change. Check the refreshed permissions.",
                "无法确认站点权限变更。请查看刷新后的权限。");
    }

    private Listing read(JSONObject reply) {
        if (!matchesScope(reply) || reply.length() != 5 || !(reply.opt("version") instanceof String version)) return null;
        JSONArray values = reply.optJSONArray("sites");
        if (values == null || values.length() > 128 || !validVersion(version) && !("absent".equals(version) && values.length() == 0)) {
            return null;
        }
        List<Site> sites = new ArrayList<>();
        String previous = "";
        for (int i = 0; i < values.length(); i++) {
            JSONObject row = values.optJSONObject(i);
            if (row == null || row.length() != 2 || !(row.opt("origin") instanceof String origin)
                    || !(row.opt("level") instanceof String level) || !validOrigin(origin) || !validLevel(level)
                    || previous.compareTo(origin) >= 0) return null;
            sites.add(new Site(origin, level));
            previous = origin;
        }
        return new Listing(version, List.copyOf(sites));
    }

    private Revoked readReceipt(JSONObject reply, Listing expected, Site site) {
        if (!matchesScope(reply) || reply.length() != 6 || !site.origin().equals(reply.opt("origin"))
                || !"ask".equals(reply.opt("level")) || !(reply.opt("version") instanceof String version)
                || !validVersion(version) || expected.version().equals(version)) return null;
        return new Revoked(site, version);
    }

    private boolean matchesScope(JSONObject reply) {
        return reply != null && scope.owner().equals(reply.opt("owner")) && scope.device().equals(reply.opt("device"))
                && scope.machine().equals(reply.opt("machine"));
    }

    static boolean validLevel(String level) { return "navigate".equals(level) || "act".equals(level); }
    static boolean validVersion(String value) { return value != null && value.matches("[0-9a-f]{16}"); }

    static boolean validOrigin(String origin) {
        if (origin == null || origin.length() > 267
                || !origin.matches("https://(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?(?::[1-9][0-9]{0,4})?")) {
            return false;
        }
        int portStart = origin.indexOf(':', 8);
        int hostEnd = portStart < 0 ? origin.length() : portStart;
        String suffix = origin.substring(origin.lastIndexOf('.', hostEnd - 1) + 1, hostEnd);
        if (hostEnd > 261 || "local".equals(suffix) || "localhost".equals(suffix) || "localdomain".equals(suffix)) return false;
        if (portStart < 0) return true;
        int port = Integer.parseInt(origin.substring(portStart + 1));
        return port <= 65535 && port != 443;
    }

    private void line(String text) {
        ui.add(body, ui.text(text, 14, MUTED, false), MATCH, WRAP);
        ui.space(body, 6);
    }

    private String t(String en, String zh) { return ui.t(en, zh); }
}
