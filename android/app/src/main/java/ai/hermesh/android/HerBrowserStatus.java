package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Handler;
import android.os.Looper;
import android.text.format.Formatter;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static ai.hermesh.android.HermeshUi.MATCH;
import static ai.hermesh.android.HermeshUi.MUTED;
import static ai.hermesh.android.HermeshUi.WRAP;

/** Browser settings for the Her computer already selected. */
final class HerBrowserStatus {
    interface Reader { void read(HerService.SettingsResult result); }
    interface Writer { void set(String action, String expected, String value, HerService.SettingsResult result); }
    interface Installer { void install(HerService.SettingsResult result); }
    record Access(boolean reachable, boolean supported, boolean settings, boolean install) {}

    private final Activity activity;
    private final HermeshUi ui;
    private final String computer;
    private final Reader reader;
    private final Writer writer;
    private final Installer installer;
    private final HerBrowserSites sites;
    private final LinearLayout body;
    private final AlertDialog dialog;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable poll = this::pollStatus;
    private Access access;
    private AlertDialog choice;
    private Snapshot snapshot;
    private boolean available, loading, failed, saving, installing;
    private String notice = "";
    private int generation;

    HerBrowserStatus(Activity activity, HermeshUi ui, String computer, boolean reachable, boolean supported, Reader reader) {
        this(activity, ui, computer, new Access(reachable, supported, false, false), reader, null, null);
    }

    HerBrowserStatus(Activity activity, HermeshUi ui, String computer, Access access, Reader reader, Writer writer, Installer installer) {
        this(activity, ui, computer, access, reader, writer, installer, null);
    }

    HerBrowserStatus(Activity activity, HermeshUi ui, String computer, Access access, Reader reader, Writer writer,
                     Installer installer, HerBrowserSites sites) {
        this.activity = activity;
        this.ui = ui;
        this.computer = computer;
        this.access = access;
        this.reader = reader;
        this.writer = writer;
        this.installer = installer;
        this.sites = sites;
        body = ui.column();
        ui.pad(body, 24, 8, 24, 12);
        dialog = new AlertDialog.Builder(activity)
                .setTitle(t("Browser", "浏览器"))
                .setView(ui.scroll(body))
                .setPositiveButton(t("Done", "完成"), null)
                .create();
        dialog.setOnDismissListener(ignored -> stop());
    }

    AlertDialog show() {
        dialog.show();
        load();
        return dialog;
    }

    void dismiss() {
        stop();
        dialog.dismiss();
    }

    void update(boolean online, boolean supports) {
        update(new Access(online, supports, access.settings(), access.install()));
    }

    void update(Access next) {
        if (!dialog.isShowing() || access.equals(next)) return;
        access = next;
        load();
    }

    private void load() {
        load("");
    }

    private void load(String message) {
        stop();
        notice = message;
        int request = generation;
        loading = access.reachable() && access.supported();
        available = access.supported();
        failed = false;
        render();
        if (!loading) return;
        reader.read((reply, error) -> {
            if (!dialog.isShowing() || generation != request) return;
            loading = false;
            available = !"unimplemented".equals(error);
            Snapshot next = error == null ? Snapshot.read(reply) : null;
            failed = available && next == null;
            if (next != null) snapshot = next;
            render();
            schedulePoll();
        });
    }

    private void stop() {
        generation++;
        saving = installing = false;
        main.removeCallbacks(poll);
        closeChoice();
        if (sites != null) sites.dismiss();
    }

    private void closeChoice() {
        AlertDialog old = choice;
        choice = null;
        if (old != null && old.isShowing()) old.dismiss();
    }

    private void schedulePoll() {
        main.removeCallbacks(poll);
        if (dialog.isShowing() && access.reachable() && access.supported() && access.install()
                && (installing || (snapshot != null && snapshot.received >= 0))) main.postDelayed(poll, 2500);
    }

    private void pollStatus() {
        int request = generation;
        reader.read((reply, error) -> {
            if (!dialog.isShowing() || generation != request) return;
            Snapshot read = error == null ? Snapshot.read(reply) : null;
            if (read != null) {
                snapshot = read;
                failed = false;
                render();
            }
            schedulePoll();
        });
    }

    private void render() {
        body.removeAllViews();
        if (!computer.isBlank()) heading(computer);
        if (!available) {
            line(t("Update Her on this computer to read browser status.", "请更新这台电脑上的 Her 以查看浏览器状态。"));
        } else if (!access.reachable()) {
            line(t("Connect to this computer to read its browser status.", "连接这台电脑后可查看浏览器状态。"));
        } else if (failed) {
            line(t("Could not read browser status.", "无法读取浏览器状态。"));
        } else if (loading) {
            line(t("Reading browser status…", "正在读取浏览器状态…"));
        }
        if (saving) line(t("Saving browser settings…", "正在保存浏览器设置…"));
        if (!notice.isEmpty()) line(notice);
        if (snapshot != null) {
            Snapshot shown = snapshot;
            if (!available || !access.reachable() || failed || loading) line(t("Last read on this computer", "上次从这台电脑读取的状态"));
            heading(t("Browser control", "浏览器控制"));
            if (canEdit(shown, "control")) masterSwitch(shown);
            else line(switch (snapshot.control) {
                    case "on" -> t("Allowed on the Her computer", "已在 Her 电脑上允许");
                    case "off" -> t("Off", "已关闭");
                    default -> t("Current setting unavailable", "当前设置不可用");
                });
            heading(t("Default browser", "默认浏览器"));
            line(switch (snapshot.defaultBrowser) {
                case "builtin" -> t("Built-in browser", "内置浏览器");
                case "extension" -> t("Your browser on this computer", "这台电脑上的个人浏览器");
                default -> t("Current setting unavailable", "当前设置不可用");
            });
            if (canEdit(shown, "default")) button(t("Use built-in by default", "默认使用内置浏览器"),
                    () -> confirmSetting(shown, "default", "builtin"));
            heading(t("Browser extension", "浏览器扩展"));
            line(switch (snapshot.extension) {
                case "in_use" -> t("Connected and in use", "已连接并在使用");
                case "connected" -> t("Connected, not in use", "已连接，未使用");
                case "disconnected" -> t("Disconnected. On this computer, open the browser and check that the Hermesh extension is on.",
                        "连接已断开。请在这台电脑打开浏览器，检查 Hermesh 扩展是否开启。");
                case "update_her" -> t("Update Her on this computer.", "请更新这台电脑上的 Her。");
                case "update_extension" -> t("Update the Hermesh extension on this computer.", "请更新这台电脑上的 Hermesh 扩展。");
                case "incompatible" -> t("Check the extension and Her versions on this computer.", "请在这台电脑检查扩展及 Her 的版本。");
                default -> t("No extension connected", "没有已连接的扩展");
            });
            heading(t("Built-in browser", "内置浏览器"));
            if ("missing".equals(snapshot.program)) {
                line(t("No browser was found. Check browser setup on the Her computer.",
                        "未找到可用浏览器，请在运行 Her 的电脑上检查浏览器设置。"));
            } else if (!snapshot.program.isEmpty()) {
                line(program(snapshot.program) + " · " + (snapshot.window
                        ? t("Opens a window on this computer", "在这台电脑打开窗口")
                        : t("Runs without a window", "无窗口运行")));
            }
            if (snapshot.received >= 0) {
                String received = Formatter.formatShortFileSize(activity, snapshot.received);
                if (snapshot.total > 0) received += " / " + Formatter.formatShortFileSize(activity, snapshot.total);
                line(t("Installing on this computer: ", "正在这台电脑上安装：") + received);
            } else if (installing) {
                line(t("Waiting for this computer to start installing…", "正在等待这台电脑开始安装…"));
            } else if (canInstall(shown)) {
                button(t("Install Browser", "安装浏览器"), () -> confirmInstall(shown));
            }
            heading(t("Site permissions", "站点权限"));
            if (snapshot.sitePolicy.isEmpty()) {
                line(t("Current site policy unavailable", "当前站点策略不可用"));
            } else {
                line(t("All sites: ", "所有站点：") + policy(snapshot.sitePolicy));
                List<String> exceptions = new ArrayList<>();
                addException(exceptions, snapshot.ask, "ask");
                addException(exceptions, snapshot.navigate, "navigate");
                addException(exceptions, snapshot.act, "act");
                addException(exceptions, snapshot.deny, "deny");
                line(exceptions.isEmpty() ? t("No site exceptions", "没有站点例外")
                        : t("Site exceptions: ", "站点例外：") + String.join(" · ", exceptions));
            }
            if (canEdit(shown, "sitePolicy")) button(t("Ask first for all sites", "所有站点先询问"),
                    () -> confirmSetting(shown, "sitePolicy", "ask"));
            if (sites != null && access.settings() && current(shown)) {
                button(t("Review saved site permissions", "查看已保存的站点权限"), () -> {
                    if (access.settings() && current(shown) && choice == null) sites.show();
                });
            }
            line(t("Other browser settings are managed on the Her computer.", "其他浏览器设置由运行 Her 的电脑管理。"));
        }
        if (access.reachable() && access.supported() && !loading && !saving && !installing) {
            button(t("Refresh", "刷新"), this::load);
        }
    }

    private boolean current(Snapshot expected) {
        return dialog.isShowing() && available && access.reachable() && access.supported()
                && !loading && !failed && !saving && !installing && expected != null && snapshot == expected;
    }

    private boolean canEdit(Snapshot expected, String action) {
        if (!current(expected) || !access.settings() || writer == null || !expected.settingsWritable) return false;
        return "on".equals(expected.control) && switch (action) {
            case "control" -> List.of("on", "automatic").contains(expected.savedControl);
            case "default" -> "in_use".equals(expected.extension) && "extension".equals(expected.savedDefault);
            case "sitePolicy" -> expected.canAskFirst && List.of("navigate", "act").contains(expected.sitePolicy);
            default -> false;
        };
    }

    private void masterSwitch(Snapshot expected) {
        Switch toggle = new Switch(activity);
        toggle.setText(t("Allow Her to control browsers", "允许 Her 控制浏览器"));
        toggle.setMinHeight(ui.dp(46));
        toggle.setChecked(true);
        toggle.setOnClickListener(view -> {
            toggle.setChecked(true);
            if (canEdit(expected, "control")) confirmSetting(expected, "control", "off");
        });
        ui.add(body, toggle, MATCH, WRAP);
    }

    private void confirmSetting(Snapshot expected, String action, String value) {
        if (!canEdit(expected, action) || choice != null) return;
        String title = switch (action) {
            case "control" -> t("Turn off browser control?", "关闭浏览器控制？");
            case "default" -> t("Change default browser?", "更改默认浏览器？");
            default -> t("Ask first for all sites?", "所有站点先询问？");
        };
        String detail = switch (action) {
            case "control" -> t("Her will stop controlling browsers on %s. Your browser and site settings are kept.",
                    "Her 将停止控制 %s 上的浏览器。浏览器和站点设置会保留。");
            case "default" -> t("New pages will open in Her’s built-in browser on %s unless Her names another browser.",
                    "除非 Her 指定其他浏览器，新页面会在 %s 的 Her 内置浏览器中打开。");
            default -> t("On %s, Her will ask before first using a site unless it has its own rule. Existing site rules stay the same.",
                    "在 %s 上，Her 首次使用没有单独规则的站点前会询问。现有站点规则会保留。");
        };
        AlertDialog confirm = new AlertDialog.Builder(activity).setTitle(title)
                .setMessage(String.format(Locale.ROOT, detail, computer)).setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("control".equals(action) ? t("Turn off", "关闭") : t("Change", "更改"), (d, which) -> {
                    if (d != choice || !canEdit(expected, action)) return;
                    closeChoice();
                    saveSetting(expected, action, value);
                }).create();
        showChoice(confirm);
    }

    private void showChoice(AlertDialog next) {
        choice = next;
        next.setOnDismissListener(ignored -> { if (choice == next) choice = null; });
        next.show();
    }

    private void saveSetting(Snapshot expected, String action, String value) {
        int request = ++generation;
        saving = true;
        notice = "";
        render();
        String previous = switch (action) {
            case "control" -> expected.savedControl;
            case "default" -> expected.savedDefault;
            default -> expected.sitePolicy;
        };
        writer.set(action, previous, value, (reply, error) -> {
            if (!dialog.isShowing() || generation != request) return;
            saving = false;
            Snapshot next = error == null ? Snapshot.read(reply) : null;
            boolean verified = next != null && switch (action) {
                case "control" -> value.equals(next.savedControl) && value.equals(next.control);
                case "default" -> value.equals(next.savedDefault) && value.equals(next.defaultBrowser);
                default -> value.equals(next.sitePolicy);
            };
            if (!verified) {
                load(t("Could not confirm the browser setting. Check the refreshed status.", "无法确认浏览器设置。请查看刷新后的状态。"));
            } else {
                snapshot = next;
                notice = t("Browser setting saved.", "浏览器设置已保存。");
                render();
                schedulePoll();
            }
        });
    }

    private boolean canInstall(Snapshot expected) {
        return current(expected) && access.install() && installer != null && expected.canInstall
                && "on".equals(expected.control) && "missing".equals(expected.program) && expected.received < 0;
    }

    private void confirmInstall(Snapshot expected) {
        if (!canInstall(expected) || choice != null) return;
        AlertDialog confirm = new AlertDialog.Builder(activity)
                .setTitle(t("Install the built-in browser?", "安装内置浏览器？"))
                .setMessage(String.format(Locale.ROOT,
                        t("Her will download and install its own browser on %s. It will be separate from your personal browser.",
                                "Her 会在 %s 上下载并安装自己的浏览器。它与个人浏览器分开。"), computer))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Install", "安装"), (d, which) -> {
                    if (d != choice || !canInstall(expected)) return;
                    closeChoice();
                    install();
                }).create();
        showChoice(confirm);
    }

    private void install() {
        int request = ++generation;
        installing = true;
        notice = "";
        render();
        schedulePoll();
        installer.install((reply, error) -> {
            if (!dialog.isShowing() || generation != request) return;
            // Invalidate any read started during installation before displaying its receipt.
            generation++;
            installing = false;
            Snapshot next = error == null ? Snapshot.read(reply) : null;
            boolean finished = next != null && !next.program.isEmpty() && !"missing".equals(next.program);
            if (!finished && (next == null || next.received < 0)) {
                load(t("Could not confirm installation. Check the refreshed status.", "无法确认安装。请查看刷新后的状态。"));
            } else {
                snapshot = next;
                if (finished) notice = t("Built-in browser installed.", "内置浏览器已安装。");
                render();
                schedulePoll();
            }
        });
    }

    private void button(String label, Runnable run) { ui.add(body, ui.action(label, false, run), MATCH, WRAP); }

    private void addException(List<String> labels, int count, String rule) {
        if (count > 0) labels.add(policy(rule) + " (" + count + ")");
    }

    private String program(String code) {
        return switch (code) {
            case "chrome" -> "Google Chrome";
            case "chromium" -> "Chromium";
            case "edge" -> "Microsoft Edge";
            case "brave" -> "Brave";
            case "vivaldi" -> "Vivaldi";
            default -> t("Browser detected", "已检测到浏览器");
        };
    }

    private String policy(String code) {
        return switch (code) {
            case "navigate" -> t("Open only", "仅打开");
            case "act" -> t("Open and act", "打开并操作");
            case "deny" -> t("Deny", "不允许");
            default -> t("Ask first", "先询问");
        };
    }

    private void heading(String value) {
        ui.space(body, 8);
        ui.add(body, ui.title(value, 16), MATCH, WRAP);
    }

    private void line(String value) {
        ui.add(body, ui.text(value, 14, MUTED, false), MATCH, WRAP);
        ui.space(body, 5);
    }

    private String t(String en, String zh) { return ui.t(en, zh); }

    private record Snapshot(String control, String defaultBrowser, String extension, String program, boolean window,
                            boolean settingsWritable, String savedControl, String savedDefault, boolean canInstall, boolean canAskFirst,
                            String sitePolicy, int ask, int navigate, int act, int deny, long received, long total) {
        static Snapshot read(JSONObject value) {
            if (value == null || !value.has("program") || !value.has("extension")) return null;
            JSONObject counts = value.optJSONObject("exceptions"), install = value.optJSONObject("install");
            String sitePolicy = value.optString("sitePolicy");
            return new Snapshot(value.optString("control"), value.optString("default"), value.optString("extension"),
                    value.optString("program"), value.optBoolean("window"), Boolean.TRUE.equals(value.opt("settingsWritable")),
                    value.optString("savedControl"), value.optString("savedDefault"), Boolean.TRUE.equals(value.opt("canInstall")),
                    Boolean.TRUE.equals(value.opt("canAskFirst")),
                    "unknown".equals(sitePolicy) ? "" : sitePolicy,
                    count(counts, "ask"), count(counts, "navigate"),
                    count(counts, "act"), count(counts, "deny"), install == null ? -1 : install.optLong("received", -1),
                    install == null ? -1 : install.optLong("total", -1));
        }

        private static int count(JSONObject counts, String policy) {
            return counts == null ? 0 : Math.max(0, counts.optInt(policy));
        }
    }
}
