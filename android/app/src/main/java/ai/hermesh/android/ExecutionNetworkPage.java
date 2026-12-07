package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;

import static ai.hermesh.android.HermeshUi.*;

/** Proxy settings for workloads on one execution computer. */
final class ExecutionNetworkPage {
    private static final String READ = "ListMachines", SAVE = "SetNetworkProxy", TEST = "TestNetworkProxy";

    static Runnable show(Activity activity, JSONObject machine, EnvironmentSettings.Rpc rpc, BooleanSupplier current) {
        ExecutionNetworkPage page = new ExecutionNetworkPage(activity, machine, rpc, current);
        page.show();
        return page::dismiss;
    }

    private final Activity activity;
    private final HermeshUi ui;
    private final EnvironmentSettings.Rpc rpc;
    private final BooleanSupplier current;
    private final String machineId;
    private final LinearLayout content;
    private JSONObject machine;
    private AlertDialog page, picker;
    private Editor editor;
    private boolean fresh, loading;

    private ExecutionNetworkPage(Activity activity, JSONObject machine, EnvironmentSettings.Rpc rpc, BooleanSupplier current) {
        this.activity = activity;
        this.ui = new HermeshUi(activity);
        this.rpc = rpc;
        this.current = current;
        this.machine = machine;
        machineId = machine.optString("machineId");
        content = body();
    }

    private void show() {
        if (!current.getAsBoolean() || activity.isFinishing() || activity.isDestroyed()) return;
        page = new AlertDialog.Builder(activity).setTitle(networkTitle())
                .setView(ui.scroll(content)).setPositiveButton(android.R.string.ok, null).create();
        page.setOnDismissListener(d -> dismiss());
        page.show();
        if (ExecutionNetworkProxy.online(machine) && ExecutionNetworkProxy.supported(machine)) refresh();
        else render("");
    }

    private void dismiss() {
        AlertDialog oldPicker = picker, oldPage = page;
        Editor oldEditor = editor;
        page = picker = null;
        editor = null;
        if (oldPicker != null) oldPicker.dismiss();
        if (oldEditor != null) oldEditor.dismiss();
        if (oldPage != null) oldPage.dismiss();
    }

    private boolean active() {
        if (page == null || !page.isShowing()) return false;
        if (activity.isFinishing() || activity.isDestroyed() || !current.getAsBoolean()) {
            dismiss();
            return false;
        }
        return true;
    }

    private boolean editable() {
        return fresh && ExecutionNetworkProxy.supported(machine) && ExecutionNetworkProxy.online(machine);
    }

    private void refresh() {
        if (!active() || loading) return;
        loading = true;
        render(t("Reading this computer’s network settings…", "正在读取这台电脑的网络设置…"));
        read((next, error) -> {
            loading = false;
            fresh = error == null && next != null;
            if (fresh) machine = next;
            render(fresh ? "" : t("Could not read the current settings.", "无法读取当前设置。"));
        });
    }

    private void read(EnvironmentSettings.Result completed) {
        rpc.call(READ, json("machineId", machineId, "agent", ""), (response, error) -> activity.runOnUiThread(() -> {
            if (!active()) return;
            JSONObject exact = error == null ? ExecutionNetworkProxy.exactMachine(response, machineId) : null;
            completed.complete(exact, exact == null ? "Unavailable" : null);
        }));
    }

    private void render(String message) {
        if (!active()) return;
        content.removeAllViews();
        line(content, machineName(), INK);
        line(content, machineId, MUTED);
        ui.space(content, 9);
        line(content, t("These settings apply to coding tools, installs, and Git on this computer. "
                        + "They do not change Android’s connection to the relay.",
                "设置适用于这台电脑上的编码工具、安装和 Git，不会改变 Android 与中继的连接。"), MUTED);
        if (!message.isEmpty()) {
            ui.space(content, 9);
            line(content, message, AMBER);
        }
        if (machine.optJSONObject("status") == null) {
            ui.space(content, 12);
            line(content, t("Connect to this computer to read its network settings.", "请连接这台电脑以读取网络设置。"), MUTED);
            if (!loading) action(content, t("Refresh Settings", "刷新设置"), this::refresh);
            return;
        }
        boolean supported = ExecutionNetworkProxy.supported(machine);
        if (!supported) {
            ui.space(content, 12);
            line(content, t("Update Hermesh on this computer to configure its network proxy.",
                    "更新这台电脑上的 Hermesh 后即可配置网络代理。"), MUTED);
            return;
        }
        if (!editable() && !loading) {
            ui.space(content, 12);
            line(content, t("Connect to this computer and refresh before changing these settings.",
                    "请连接这台电脑并刷新后再更改设置。"), MUTED);
        }

        ExecutionNetworkProxy.State defaults = ExecutionNetworkProxy.state(machine, "");
        LinearLayout defaultCard = card(content);
        action(defaultCard, defaultTitle(), () -> open(""));
        if (defaults != null) summary(defaultCard, defaults, false);

        LinearLayout exceptions = card(content);
        ui.add(exceptions, ui.title(t("Provider Exceptions", "智能体例外"), 17), MATCH, WRAP);
        line(exceptions, t("These settings override the default connection.", "例外优先于默认连接。"), MUTED);
        List<String> available = new ArrayList<>();
        boolean hasOverrides = false;
        for (String agent : ExecutionNetworkProxy.agents(machine)) {
            ExecutionNetworkProxy.State state = ExecutionNetworkProxy.state(machine, agent);
            if (state == null) continue;
            if (state.mode() == ExecutionNetworkProxy.Mode.INHERIT) {
                available.add(agent);
                continue;
            }
            hasOverrides = true;
            action(exceptions, agentName(agent), () -> open(agent));
            summary(exceptions, state, true);
        }
        if (!hasOverrides) line(exceptions, t("All providers follow the default connection.", "所有智能体均跟随默认连接。"), MUTED);
        if (!available.isEmpty() && editable() && !loading) {
            action(exceptions, t("Add Exception", "添加例外"), () -> chooseAgent(available));
        }
        if (!loading) action(content, t("Refresh Settings", "刷新设置"), this::refresh);
    }

    private void chooseAgent(List<String> agents) {
        if (!active() || !editable() || editor != null || picker != null) return;
        String[] labels = agents.stream().map(ExecutionNetworkPage::agentName).toArray(String[]::new);
        AlertDialog selection = new AlertDialog.Builder(activity).setTitle(t("Add Exception", "添加例外"))
                .setItems(labels, (d, index) -> open(agents.get(index)))
                .setNegativeButton(android.R.string.cancel, null).create();
        picker = selection;
        selection.setOnDismissListener(d -> { if (picker == selection) picker = null; });
        selection.show();
    }

    private void open(String agent) {
        if (!active() || loading || editor != null) return;
        ExecutionNetworkProxy.State state = ExecutionNetworkProxy.state(machine, agent);
        if (state == null) return;
        editor = new Editor(agent, state);
        editor.show();
    }

    private final class Editor {
        private final String agent;
        private ExecutionNetworkProxy.State original;
        private final LinearLayout form = body();
        private final RadioGroup modes = new RadioGroup(activity);
        private final LinearLayout custom = ui.column(), creds = ui.column();
        private final EditText address = input(t("Proxy address", "代理地址"), false, InputType.TYPE_TEXT_VARIATION_URI);
        private final EditText username = input(t("Username", "用户名"), false, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        private final EditText password = input(t("Password", "密码"), false, InputType.TYPE_TEXT_VARIATION_PASSWORD);
        private final EditText bypass = input(t("Bypass list", "不走代理的地址"), true, InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        private final CheckBox auth = new CheckBox(activity);
        private final TextView detected = ui.text("", 14, MUTED, false);
        private final TextView message = ui.text("", 14, AMBER, false);
        private TextView test, reload;
        private AlertDialog dialog;
        private boolean busy, needsRefresh;
        private int attempt;

        Editor(String agent, ExecutionNetworkProxy.State original) {
            this.agent = agent;
            this.original = original;
        }

        void show() {
            line(form, machineName(), INK);
            line(form, machineId, MUTED);
            if (!agent.isEmpty()) {
                ui.space(form, 5);
                line(form, t("Coding agent: ", "编码智能体：") + agentName(agent) + " · " + agent, MUTED);
            }
            ui.space(form, 10);
            option(agent.isEmpty() ? ExecutionNetworkProxy.Mode.SYSTEM : ExecutionNetworkProxy.Mode.INHERIT);
            option(ExecutionNetworkProxy.Mode.DIRECT);
            option(ExecutionNetworkProxy.Mode.CUSTOM);
            ui.add(form, modes, MATCH, WRAP);
            ui.add(form, detected, MATCH, WRAP);
            ui.space(custom, 10);
            ui.add(custom, address, MATCH, WRAP);
            ui.space(custom, 4);
            line(custom, t("For example, http://127.0.0.1:7890. The address is reached from the computer.",
                    "例如 http://127.0.0.1:7890。代理地址由电脑访问。"), MUTED);
            auth.setText(t("Proxy authentication", "代理身份验证"));
            auth.setTextColor(ui.color(INK));
            ui.add(custom, auth, MATCH, WRAP);
            ui.add(creds, username, MATCH, WRAP);
            ui.space(creds, 8);
            ui.add(creds, password, MATCH, WRAP);
            ui.add(custom, creds, MATCH, WRAP);
            ui.space(custom, 8);
            ui.add(custom, bypass, MATCH, WRAP);
            line(custom, t("Separate hosts, domain suffixes, or CIDRs with commas or new lines.",
                    "主机、域名后缀或 CIDR 用逗号或换行分隔。"), MUTED);
            ui.add(form, custom, MATCH, WRAP);
            ui.space(form, 8);
            test = action(form, t("Test Connection", "测试连接"), () -> send(false));
            reload = action(form, t("Refresh Settings", "刷新设置"), this::reload);
            ui.space(form, 8);
            message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            ui.add(form, message, MATCH, WRAP);
            auth.setOnCheckedChangeListener((button, checked) -> updateControls());
            modes.setOnCheckedChangeListener((group, id) -> updateControls());
            dialog = new AlertDialog.Builder(activity).setTitle(agent.isEmpty() ? defaultTitle() : networkTitle() + " · " + agentName(agent))
                    .setView(ui.scroll(form)).setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(t("Save", "保存"), null).create();
            dialog.setOnDismissListener(d -> {
                password.getText().clear();
                if (editor == this) editor = null;
            });
            dialog.show();
            if (dialog.getWindow() != null) dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> send(true));
            fill(original);
        }

        void dismiss() {
            password.getText().clear();
            if (dialog != null) dialog.dismiss();
        }

        private void option(ExecutionNetworkProxy.Mode mode) {
            RadioButton choice = new RadioButton(activity);
            choice.setId(View.generateViewId());
            choice.setTag(mode);
            choice.setText(modeTitle(mode, !agent.isEmpty()));
            choice.setTextColor(ui.color(INK));
            choice.setMinHeight(ui.dp(45));
            modes.addView(choice);
        }

        private ExecutionNetworkProxy.Mode mode() {
            View checked = modes.findViewById(modes.getCheckedRadioButtonId());
            return checked == null ? original.mode() : (ExecutionNetworkProxy.Mode) checked.getTag();
        }

        private void fill(ExecutionNetworkProxy.State state) {
            for (int i = 0; i < modes.getChildCount(); i++) {
                View choice = modes.getChildAt(i);
                if (choice.getTag() == state.mode()) modes.check(choice.getId());
            }
            address.setText(state.url());
            username.setText(state.username());
            password.getText().clear();
            password.setHint(state.hasPassword() ? t("Password (saved, leave blank to keep)", "密码（留空可保留已保存的密码）")
                    : t("Password", "密码"));
            bypass.setText(String.join("\n", state.bypass()));
            auth.setChecked(state.hasPassword() || !state.username().isEmpty());
            updateControls();
        }

        private void updateControls() {
            if (dialog == null || !dialog.isShowing()) return;
            ExecutionNetworkProxy.Mode draftMode = mode();
            boolean isCustom = draftMode == ExecutionNetworkProxy.Mode.CUSTOM;
            custom.setVisibility(isCustom ? View.VISIBLE : View.GONE);
            creds.setVisibility(auth.isChecked() ? View.VISIBLE : View.GONE);
            detected.setVisibility(draftMode == ExecutionNetworkProxy.Mode.SYSTEM ? View.VISIBLE : View.GONE);
            detected.setText(t("Detected: ", "检测到：") + (original.detectedSystemUrl().isEmpty()
                    ? t("No proxy (Direct)", "无代理（直连）") : original.detectedSystemUrl()));
            boolean enabled = editable() && !busy && !needsRefresh;
            for (int i = 0; i < modes.getChildCount(); i++) modes.getChildAt(i).setEnabled(enabled);
            for (View control : List.of(address, username, password, bypass, auth)) control.setEnabled(enabled);
            // The host treats an unspecified test route as System; it cannot test
            // an inherited custom route with the agent's credential scope.
            test.setVisibility(draftMode == ExecutionNetworkProxy.Mode.INHERIT ? View.GONE : View.VISIBLE);
            test.setEnabled(enabled);
            test.setAlpha(enabled ? 1f : .6f);
            reload.setVisibility(needsRefresh ? View.VISIBLE : View.GONE);
            reload.setEnabled(!busy);
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(enabled);
        }

        private boolean shown() {
            return active() && editor == this && dialog != null && dialog.isShowing();
        }

        private void send(boolean save) {
            if (!shown() || !editable() || needsRefresh || busy || !save && mode() == ExecutionNetworkProxy.Mode.INHERIT) return;
            ExecutionNetworkProxy.Change change = ExecutionNetworkProxy.change(agent, original, mode(),
                    address.getText().toString(), auth.isChecked(), username.getText().toString(),
                    password.getText().toString(), bypass.getText().toString());
            if (change == null) {
                notice(t("Check the proxy address, authentication, and bypass list.",
                        "请检查代理地址、认证信息和不走代理的地址。"));
                return;
            }
            busy = true;
            int sent = ++attempt;
            updateControls();
            notice(save ? t("Saving and checking this computer…", "正在保存并核对这台电脑…")
                    : t("Testing the connection from this computer…", "正在从这台电脑测试连接…"));
            rpc.call(save ? SAVE : TEST, json("machineId", machineId, "agent", agent,
                    "config", change.config(), "expected", original.expected()), (reply, error) -> activity.runOnUiThread(() -> {
                if (!shown() || !busy || sent != attempt) return;
                busy = false;
                if (save) {
                    JSONObject exact = error == null ? ExecutionNetworkProxy.exactMachine(reply, machineId) : null;
                    ExecutionNetworkProxy.State actual = exact == null ? null : ExecutionNetworkProxy.state(exact, agent);
                    if (actual != null && ExecutionNetworkProxy.online(exact) && change.matches(actual)) {
                        machine = exact;
                        fresh = true;
                        dismiss();
                        render(t("Saved on this computer.", "已保存到这台电脑。"));
                        return;
                    }
                    needsRefresh = true;
                    password.getText().clear();
                    notice(t("Could not verify the saved settings. Refresh from the computer before trying again.",
                            "无法核实保存结果。请先从电脑刷新设置。"));
                } else {
                    ExecutionNetworkProxy.Probe verified = error == null && reply != null
                            && machineId.equals(reply.opt("machineId")) && agent.equals(reply.opt("agent"))
                            ? ExecutionNetworkProxy.probe(reply) : null;
                    notice(verified != null && verified.ok()
                            ? t("Connection worked", "连接成功") + " · " + verified.millis() + " ms"
                            : t("Connection could not be verified.", "无法验证连接。"));
                }
                updateControls();
            }));
        }

        private void reload() {
            if (!shown() || !needsRefresh || busy) return;
            busy = true;
            int sent = ++attempt;
            updateControls();
            notice(t("Reading this computer’s network settings…", "正在读取这台电脑的网络设置…"));
            read((next, error) -> {
                if (!shown() || !busy || sent != attempt) return;
                busy = false;
                ExecutionNetworkProxy.State latest = next == null ? null : ExecutionNetworkProxy.state(next, agent);
                if (latest == null || !ExecutionNetworkProxy.online(next)) {
                    notice(t("Could not read the current settings.", "无法读取当前设置。"));
                } else {
                    fresh = true;
                    machine = next;
                    original = latest;
                    needsRefresh = false;
                    fill(latest);
                    notice("");
                    render("");
                }
                updateControls();
            });
        }

        private void notice(String text) { message.setText(text); }

        private EditText input(String hint, boolean multiline, int variation) {
            EditText view = ui.input(hint, multiline);
            view.setInputType(InputType.TYPE_CLASS_TEXT | variation | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            view.setSaveEnabled(false);
            view.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
            return view;
        }
    }

    private void summary(LinearLayout layout, ExecutionNetworkProxy.State state, boolean agent) {
        line(layout, modeTitle(state.mode(), agent), INK);
        if (state.mode() == ExecutionNetworkProxy.Mode.SYSTEM) {
            line(layout, state.detectedSystemUrl().isEmpty() ? t("No proxy detected", "未检测到代理") : state.detectedSystemUrl(), MUTED);
        } else if (state.mode() == ExecutionNetworkProxy.Mode.CUSTOM) {
            line(layout, state.url(), MUTED);
            if (state.hasPassword()) line(layout, t("Password saved on this computer", "密码保存在这台电脑上"), MUTED);
        }
    }

    private String machineName() {
        String name = machine.optString("machineName");
        return name.isBlank() ? machineId : name;
    }

    private String networkTitle() { return t("Network", "网络"); }
    private String defaultTitle() { return t("Default Connection", "默认连接"); }

    private String modeTitle(ExecutionNetworkProxy.Mode mode, boolean agent) {
        return switch (mode) {
            case SYSTEM -> t("System", "系统");
            case DIRECT -> agent ? t("Always Direct", "始终直连") : t("Direct", "直连");
            case CUSTOM -> t("Custom Proxy", "自定义代理");
            case INHERIT -> t("Follow Default", "跟随默认连接");
        };
    }

    private static String agentName(String agent) {
        return switch (agent) {
            case "claude" -> "Claude Code";
            case "codex" -> "Codex";
            case "copilot" -> "GitHub Copilot";
            case "opencode" -> "OpenCode";
            case "deepseek" -> "DeepSeek";
            default -> agent.substring(0, 1).toUpperCase(Locale.ROOT) + agent.substring(1);
        };
    }

    private String t(String en, String zh) { return ui.t(en, zh); }

    private LinearLayout body() {
        LinearLayout layout = ui.column();
        ui.pad(layout, 22, 9, 22, 14);
        return layout;
    }

    private LinearLayout card(LinearLayout parent) {
        ui.space(parent, 12);
        LinearLayout card = ui.card(SURFACE, FAINT, 12);
        ui.add(parent, card, MATCH, WRAP);
        return card;
    }

    private void line(LinearLayout parent, CharSequence value, int color) {
        ui.space(parent, 5);
        ui.add(parent, ui.text(value, 14, color, false), MATCH, WRAP);
    }

    private TextView action(LinearLayout parent, String label, Runnable onClick) {
        ui.space(parent, 7);
        TextView view = ui.action(label, false, onClick);
        ui.add(parent, view, MATCH, WRAP);
        return view;
    }

    private static JSONObject json(Object... fields) {
        JSONObject body = new JSONObject();
        try {
            for (int i = 0; i < fields.length; i += 2) body.put((String) fields[i], fields[i + 1]);
        } catch (JSONException impossible) { throw new AssertionError(impossible); }
        return body;
    }
}
