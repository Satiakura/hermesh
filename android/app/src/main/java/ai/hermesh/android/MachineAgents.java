package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static ai.hermesh.android.HermeshUi.*;

/** Settings for coding agents already listed by one execution machine. */
final class MachineAgents {
    private static final String UNSPECIFIED = "AGENT_SPEED_UNSPECIFIED";
    private static final String STANDARD = "AGENT_SPEED_STANDARD";
    private static final String FAST = "AGENT_SPEED_FAST";

    static void show(Activity activity, JSONObject machine, EnvironmentSettings.Rpc rpc) {
        if (!machine.optString("machineId").isEmpty()) new MachineAgents(activity, machine, rpc).show();
    }

    private final Activity activity;
    private final HermeshUi ui;
    private final EnvironmentSettings.Rpc rpc;
    private final CodingAgentLoginGuide loginGuide;
    private final String machineId;
    private final LinearLayout content;
    private JSONObject machine;
    private AlertDialog dialog, editor, picker;
    private boolean busy, fresh;

    private MachineAgents(Activity activity, JSONObject machine, EnvironmentSettings.Rpc rpc) {
        this.activity = activity;
        this.machine = machine;
        this.rpc = rpc;
        ui = new HermeshUi(activity);
        loginGuide = new CodingAgentLoginGuide(activity);
        machineId = machine.optString("machineId");
        content = body();
    }

    private void show() {
        dialog = new AlertDialog.Builder(activity).setTitle(t("Coding agents", "编码智能体"))
                .setView(ui.scroll(content)).setPositiveButton(android.R.string.ok, null).show();
        dialog.setOnDismissListener(d -> {
            loginGuide.dismiss();
            if (picker != null) picker.dismiss();
            if (editor != null) editor.dismiss();
        });
        refresh();
    }

    private void refresh() {
        busy = true;
        render("");
        read((result, error) -> finishRead(result, error));
    }

    private void finishRead(JSONObject result, String error) {
        if (result != null) machine = result;
        fresh = error == null && live(result);
        busy = false;
        render(error == null ? "" : error);
    }

    private void read(EnvironmentSettings.Result result) {
        rpc.call("ListMachines", new JSONObject(), (response, error) -> {
            if (!active()) return;
            JSONObject next = findMachine(response, machineId);
            if (next == null && error == null) error = t("This machine is no longer listed.", "这台机器已不在列表中。");
            result.complete(next, error);
        });
    }

    private void render(String message) {
        content.removeAllViews();
        line(content, machineName(), INK);
        if (busy) line(content, t("Reading machine settings…", "正在读取机器设置…"), MUTED);
        if (!message.isEmpty()) line(content, message, AMBER);
        if (!fresh && !busy) line(content, live(machine)
                ? t("Refresh coding agents before changing their settings.", "请先刷新编码智能体，再更改设置。")
                : t("Connect this machine to change its coding agent settings.", "机器连接后才能更改编码智能体设置。"), MUTED);
        List<Agent> agents = agents(machine);
        if (agents.isEmpty() && !busy) line(content,
                t("This machine hasn’t reported any existing coding agents.", "这台机器尚未报告已有的编码智能体。"), MUTED);
        for (Agent agent : agents) {
            ui.space(content, 14);
            ui.add(content, ui.title(title(agent.id()), 17), MATCH, WRAP);
            line(content, state(agent), agent.available() && !agent.disabled() ? GREEN : MUTED);
            if (agent.available() && !agent.disabled()) {
                line(content, agent.loggedIn() ? t("Signed in", "已登录") : t("Not signed in", "未登录"), MUTED);
            }
            if (fresh && !busy && agent.needsLogin()) {
                action(content, t("Sign in to " + title(agent.id()), "登录 " + title(agent.id())),
                        () -> signIn(agent.id()));
            }
            if (agent.available() || !agent.defaults().equals(Defaults.EMPTY)) {
                String model = agent.defaults().model();
                String effort = agent.defaults().effort();
                line(content, t("Default model", "默认模型") + ": " + modelLabel(agent, model), MUTED);
                if (!effort.isEmpty() || !agent.efforts(model).isEmpty()) {
                    line(content, t("Reasoning effort", "推理强度") + ": " + effortLabel(agent, model, effort), MUTED);
                }
            }
            if (fresh && !busy && agent.canEdit()) {
                action(content, t("Edit defaults", "编辑默认设置"), () -> edit(agent));
            }
            if (fresh && !busy && agent.canToggle()) {
                action(content, agent.disabled() ? t("Enable", "启用") : t("Disable", "停用"), () -> confirmToggle(agent));
            }
        }
        if (!busy) action(content, t("Refresh coding agents", "刷新编码智能体"), this::refresh);
    }

    private void signIn(String id) {
        if (!active() || busy || !fresh || !live(machine)
                || agents(machine).stream().noneMatch(agent -> id.equals(agent.id()) && agent.needsLogin())) return;
        loginGuide.show(machineName(), title(id), id, this::active,
                (pending, finished) -> checkLogin(id, pending, finished));
    }

    private void checkLogin(String id, BooleanSupplier pending, Consumer<CodingAgentLoginGuide.Result> finished) {
        if (!active() || !pending.getAsBoolean()) return;
        if (!fresh || !live(machine)) {
            finished.accept(CodingAgentLoginGuide.Result.UNAVAILABLE);
            return;
        }
        rpc.call("CheckAgents", fields("machineId", machineId, "limits", false), (response, error) -> {
            if (!active() || !pending.getAsBoolean()) return;
            if (response == null || response.length() != 0 || error != null) {
                finished.accept(CodingAgentLoginGuide.Result.UNAVAILABLE);
                return;
            }
            read((next, failure) -> {
                if (!pending.getAsBoolean()) return;
                Agent latest = agents(next).stream().filter(agent -> id.equals(agent.id())).findFirst().orElse(null);
                if (failure != null || !live(next) || latest == null || !latest.available()
                        || latest.disabled() || latest.checking()) {
                    if (next != null) finishRead(next, failure);
                    finished.accept(CodingAgentLoginGuide.Result.UNAVAILABLE);
                    return;
                }
                finishRead(next, null);
                finished.accept(latest.loggedIn() ? CodingAgentLoginGuide.Result.READY : CodingAgentLoginGuide.Result.SIGNED_OUT);
            });
        });
    }

    private void confirmToggle(Agent agent) {
        boolean enable = agent.disabled();
        String title = title(agent.id());
        String machineName = machineName();
        picker = new AlertDialog.Builder(activity)
                .setTitle(enable ? t("Enable " + title + "?", "启用 " + title + "？")
                        : t("Disable " + title + "?", "停用 " + title + "？"))
                .setMessage(enable ? t("It can accept new coding sessions on " + machineName + " when signed in.",
                                "登录后，它可以在 " + machineName + " 上接收新的编码会话。")
                        : t("It will be hidden from model pickers and cannot accept new tasks on " + machineName + ".",
                                "它将从模型选择器中隐藏，且不能在 " + machineName + " 上接收新任务。"))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(enable ? t("Enable", "启用") : t("Disable", "停用"), (d, which) ->
                        write(agent.id(), "SetAgentEnabled",
                                current -> current.canToggle() && current.disabled() == agent.disabled()
                                        ? fields("machineId", machineId, "agent", agent.id(), "enabled", enable) : null,
                                current -> current.disabled() != enable))
                .show();
    }

    private void edit(Agent agent) {
        LinearLayout options = body();
        line(options, title(agent.id()), INK);
        line(options, t("These settings apply to new sessions that don’t name a model. The agent’s own configuration stays as it is.",
                "这些设置用于未指定模型的新会话。智能体自身的配置不会改变。"), MUTED);
        Defaults[] chosen = {agent.defaults()};
        TextView model = ui.action("", false, null);
        TextView effort = ui.action("", false, null);
        TextView warning = ui.text("", 14, RED, false);
        Runnable draw = () -> {
            String selectedModel = chosen[0].model(), selectedEffort = chosen[0].effort();
            model.setText(t("Default model", "默认模型") + ": " + modelLabel(agent, selectedModel));
            effort.setText(t("Reasoning effort", "推理强度") + ": " + effortLabel(agent, selectedModel, selectedEffort));
            effort.setVisibility(agent.efforts(selectedModel).isEmpty() && selectedEffort.isEmpty() ? View.GONE : View.VISIBLE);
            warning.setText("");
        };
        List<String> models = agent.models().stream().map(Model::id).collect(Collectors.toList());
        model.setOnClickListener(v -> pick(t("Default model", "默认模型"), models,
                chosen[0].model(), value -> modelLabel(agent, value), value -> {
                    chosen[0] = agent.selectModel(chosen[0], value);
                    draw.run();
                }));
        effort.setOnClickListener(v -> pick(t("Reasoning effort", "推理强度"), agent.efforts(chosen[0].model()),
                chosen[0].effort(), value -> effortLabel(agent, chosen[0].model(), value), value -> {
                    chosen[0] = new Defaults(chosen[0].model(), value, chosen[0].speed());
                    draw.run();
                }));
        ui.add(options, model, MATCH, WRAP);
        ui.add(options, effort, MATCH, WRAP);
        draw.run();
        ui.add(options, warning, MATCH, WRAP);
        editor = new AlertDialog.Builder(activity).setTitle(t("Coding agent defaults", "编码智能体默认设置"))
                .setView(ui.scroll(options)).setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Save", "保存"), null).show();
        editor.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            Defaults next = chosen[0];
            if (!next.equals(agent.defaults()) && !agent.supports(next)) {
                warning.setText(t("Choose a model and effort currently offered by this coding agent.",
                        "请选择此编码智能体目前提供的模型与推理强度。"));
                return;
            }
            editor.dismiss();
            if (next.equals(agent.defaults())) return;
            write(agent.id(), "SetAgentDefaults", current ->
                            current.canEdit() && current.defaults().equals(agent.defaults()) && current.supports(next)
                                    && (!next.model().isEmpty() || current.own().equals(agent.own()))
                                    ? defaultsRequest(machineId, agent.id(), next) : null,
                    current -> current.defaults().equals(next));
        });
    }

    private void pick(String title, List<String> values, String chosen, Function<String, String> label,
                      Consumer<String> select) {
        List<String> options = new ArrayList<>();
        options.add("");
        options.addAll(values);
        picker = new AlertDialog.Builder(activity).setTitle(title)
                .setSingleChoiceItems(options.stream().map(label).toArray(String[]::new), options.indexOf(chosen), (d, i) -> {
                    d.dismiss();
                    if (active() && editor != null && editor.isShowing()) select.accept(options.get(i));
                })
                .setNegativeButton(android.R.string.cancel, null).show();
    }

    private void write(String id, String method, Function<Agent, JSONObject> request, Predicate<Agent> confirmed) {
        if (!active() || busy || !fresh) return;
        busy = true;
        render("");
        read((next, error) -> {
            Agent current = agents(next).stream().filter(agent -> id.equals(agent.id())).findFirst().orElse(null);
            JSONObject body = error == null && live(next) && current != null ? request.apply(current) : null;
            if (body == null) {
                finishRead(next, error != null ? error : t("The machine’s coding agent settings changed. Refresh and try again.",
                        "机器的编码智能体设置已变化。请刷新后重试。"));
                return;
            }
            rpc.call(method, body, (response, failure) -> {
                if (!active()) return;
                if (failure != null) finishRead(next, failure);
                else readBack(id, confirmed);
            });
        });
    }

    private void readBack(String id, Predicate<Agent> confirmed) {
        // The setting RPC refreshes the owner's replicated machine status before returning.
        read((next, error) -> {
            if (live(next) && agents(next).stream().anyMatch(agent -> id.equals(agent.id()) && confirmed.test(agent))) {
                finishRead(next, null);
            } else {
                finishRead(next, t("Saved. Refresh coding agents to see the updated settings.",
                        "已保存。请刷新编码智能体以查看更新后的设置。"));
            }
        });
    }

    record Defaults(String model, String effort, String speed) {
        static final Defaults EMPTY = new Defaults("", "", "");

        static Defaults read(JSONObject row) {
            if (row == null) return EMPTY;
            String speed = row.optString("speed");
            return new Defaults(row.optString("model"), row.optString("effort"), UNSPECIFIED.equals(speed) ? "" : speed);
        }
    }

    record Model(String id, String name, List<String> efforts) {}

    record Agent(String id, boolean available, boolean disabled, boolean loggedIn, boolean checking, boolean currentModels,
                 List<Model> models, Defaults defaults, Defaults own) {
        boolean canToggle() { return disabled || (available && !checking); }

        boolean needsLogin() { return available && !disabled && !loggedIn && !checking; }

        boolean canEdit() {
            return available && !disabled && loggedIn && !checking && currentModels && !models.isEmpty()
                    && (defaults.speed().isEmpty() || ("codex".equals(id) &&
                        (STANDARD.equals(defaults.speed()) || FAST.equals(defaults.speed()))));
        }

        String modelName(String model) {
            return models.stream().filter(entry -> model.equals(entry.id())).findFirst().map(Model::name).orElse(model);
        }

        List<String> efforts(String model) {
            String effective = model.isEmpty() ? own.model() : model;
            for (Model entry : models) if (effective.equals(entry.id())) return entry.efforts();
            if (!model.isEmpty()) return List.of();
            return models.stream().map(Model::efforts).filter(efforts -> !efforts.isEmpty()).findFirst().orElse(List.of());
        }

        Defaults selectModel(Defaults chosen, String model) {
            String effort = efforts(model).contains(chosen.effort()) ? chosen.effort() : "";
            return new Defaults(model, effort, chosen.speed());
        }

        boolean supports(Defaults next) {
            return (next.model().isEmpty() || models.stream().anyMatch(entry -> next.model().equals(entry.id())))
                    && (next.effort().isEmpty() || efforts(next.model()).contains(next.effort()))
                    && next.speed().equals(defaults.speed());
        }
    }

    static List<Agent> agents(JSONObject machine) {
        JSONObject status = machine == null ? null : machine.optJSONObject("status");
        Map<String, Agent> result = new LinkedHashMap<>();
        for (JSONObject row : rows(status, "agents")) {
            String id = row.optString("name"), problem = row.optString("problem");
            boolean available = row.optBoolean("available"), disabled = row.optBoolean("disabled");
            boolean checking = row.optBoolean("checking");
            String modelState = row.optString("modelsState");
            Defaults defaults = Defaults.read(row.optJSONObject("defaults"));
            boolean problemKnown = !problem.isEmpty() && !"AGENT_PROBLEM_UNSPECIFIED".equals(problem)
                    && !"AGENT_PROBLEM_NOT_FOUND".equals(problem);
            if (id.isEmpty() || "her".equals(id) || (!available && !disabled && !checking && !problemKnown
                    && defaults.equals(Defaults.EMPTY))) continue;
            Map<String, Model> models = new LinkedHashMap<>();
            for (JSONObject entry : rows(row, "models")) {
                String slug = entry.optString("id"), name = entry.optString("name");
                if (slug.isEmpty()) continue;
                JSONArray choices = entry.optJSONArray("efforts");
                List<String> efforts = new ArrayList<>();
                for (int i = 0; choices != null && i < choices.length(); i++) {
                    String effort = choices.optString(i);
                    if (!effort.isEmpty() && !efforts.contains(effort)) efforts.add(effort);
                }
                models.putIfAbsent(slug, new Model(slug, name.isEmpty() ? slug : name, efforts));
            }
            result.putIfAbsent(id, new Agent(id, available, disabled, row.optBoolean("loggedIn"), checking,
                    modelState.isEmpty() || "known".equals(modelState),
                    new ArrayList<>(models.values()), defaults, Defaults.read(row.optJSONObject("own"))));
        }
        return new ArrayList<>(result.values());
    }

    static JSONObject defaultsRequest(String machine, String agent, Defaults next) {
        JSONObject values = next.speed().isEmpty()
                ? fields("agent", agent, "model", next.model(), "effort", next.effort())
                : fields("agent", agent, "model", next.model(), "effort", next.effort(), "speed", next.speed());
        return fields("machineId", machine, "defaults", values);
    }

    static boolean live(JSONObject machine) {
        return machine != null && (machine.optBoolean("online") || machine.optBoolean("local"))
                && machine.optJSONObject("status") != null;
    }

    private static JSONObject findMachine(JSONObject response, String id) {
        for (JSONObject machine : rows(response, "machines")) if (id.equals(machine.optString("machineId"))) return machine;
        return null;
    }

    private static List<JSONObject> rows(JSONObject root, String key) {
        List<JSONObject> result = new ArrayList<>();
        JSONArray list = root == null ? null : root.optJSONArray(key);
        for (int i = 0; list != null && i < list.length(); i++) {
            JSONObject record = list.optJSONObject(i);
            if (record != null) result.add(record);
        }
        return result;
    }

    private static JSONObject fields(Object... values) {
        JSONObject result = new JSONObject();
        try {
            for (int i = 0; i < values.length; i += 2) result.put((String) values[i], values[i + 1]);
        } catch (JSONException e) {
            throw new IllegalArgumentException(e);
        }
        return result;
    }

    private String state(Agent agent) {
        if (agent.disabled()) return t("Disabled", "已停用");
        if (agent.checking()) return t("Checking", "正在检查");
        if (agent.available()) return t("Enabled", "已启用");
        return t("Unavailable", "不可用");
    }

    private String modelLabel(Agent agent, String model) {
        return !model.isEmpty() ? agent.modelName(model) : follow(agent.modelName(agent.own().model()));
    }

    private String effortLabel(Agent agent, String model, String effort) {
        if (!effort.isEmpty()) return effortName(effort);
        String own = agent.own().effort();
        return follow(agent.efforts(model).contains(own) ? effortName(own) : "");
    }

    private String follow(String known) {
        return t("Follow agent settings", "跟随智能体设置") + (known.isEmpty() ? "" : " · " + known);
    }

    private String effortName(String effort) {
        return switch (effort) {
            case "low" -> t("Low", "低");
            case "medium" -> t("Medium", "中");
            case "high" -> t("High", "高");
            case "xhigh" -> t("Extra high", "很高");
            case "max" -> t("Max", "最高");
            case "ultra" -> t("Ultra", "极高");
            default -> effort;
        };
    }

    private static String title(String id) {
        return switch (id) {
            case "claude" -> "Claude Code";
            case "codex" -> "Codex";
            case "copilot" -> "GitHub Copilot";
            case "opencode" -> "OpenCode";
            default -> id.substring(0, 1).toUpperCase(Locale.ROOT) + id.substring(1);
        };
    }

    private LinearLayout body() {
        LinearLayout layout = ui.column();
        ui.pad(layout, 24, 8, 24, 12);
        return layout;
    }

    private void line(LinearLayout container, String label, int color) {
        ui.add(container, ui.text(label, 14, color, false), MATCH, WRAP);
    }

    private void action(LinearLayout container, String label, Runnable action) {
        ui.space(container, 6);
        ui.add(container, ui.action(label, false, action), MATCH, WRAP);
    }

    private boolean active() {
        return dialog != null && dialog.isShowing() && !activity.isFinishing() && !activity.isDestroyed();
    }

    private String machineName() { return machine.optString("machineName", machineId); }

    private String t(String en, String zh) { return ui.t(en, zh); }
}
