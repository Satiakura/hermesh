package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

import static ai.hermesh.android.SessionModelPicker.models;

/** Model settings for the selected coding session, based on its execution machine's project catalog. */
final class SessionModelSettings {
    interface Result { void complete(JSONObject reply, String error); }
    interface Rpc { void call(String owner, String device, String method, JSONObject request, Result result); }
    interface Applied { void accept(String sessionId, JSONObject reply); }

    private final Activity activity;
    private final HermeshUi ui;
    private final Rpc rpc;
    private final Applied applied;
    private Form form;

    SessionModelSettings(Activity activity, HermeshUi ui, Rpc rpc, Applied applied) {
        this.activity = activity;
        this.ui = ui;
        this.rpc = rpc;
        this.applied = applied;
    }

    void show(String owner, String device, JSONObject session, JSONObject projection, JSONObject project) {
        if (owner.isEmpty() || device.isEmpty() || !eligible(session)
                || activity.isFinishing() || activity.isDestroyed()) return;
        dismiss();
        form = new Form(owner, device, session, projection, project);
        form.open();
    }

    void dismiss() {
        Form old = form;
        form = null;
        if (old == null) return;
        if (old.child != null) old.child.dismiss();
        if (old.dialog != null) old.dialog.dismiss();
    }

    private final class Form {
        private final String owner, device;
        private final JSONObject session, projection, project, initial;
        private final LinearLayout body = ui.column();
        private final TextView status = ui.text("", 13, HermeshUi.MUTED, false);
        private final TextView agentRow = setting(t("Agent", "编码代理"), this::chooseAgent);
        private final TextView modelRow = setting(t("Model", "模型"), this::chooseModel);
        private final TextView effortLabel = ui.text(t("Reasoning effort", "推理强度"), 13, HermeshUi.MUTED, true);
        private final TextView effortRow = ui.action("", false, this::chooseEffort);
        private final TextView reload = ui.action(t("Reload models", "重新加载模型"), false, () -> load(true));
        private AlertDialog dialog, child;
        private Button save;
        private List<JSONObject> providers = List.of();
        private JSONObject selected;
        private boolean loading, saving;
        private JSONObject pendingRequest;

        Form(String owner, String device, JSONObject session, JSONObject projection, JSONObject project) {
            this.owner = owner;
            this.device = device;
            this.session = session;
            this.projection = matchesTarget(session, object(projection, "session")) ? projection : new JSONObject();
            this.project = sameProject(session, project) ? project : new JSONObject();
            initial = currentSelection(session);
            selected = initial;
        }

        void open() {
            ui.pad(body, 24, 8, 24, 16);
            ui.add(body, effortLabel, HermeshUi.MATCH, HermeshUi.WRAP);
            ui.add(body, effortRow, HermeshUi.MATCH, HermeshUi.WRAP);
            ui.space(body, 10);
            ui.add(body, status, HermeshUi.MATCH, HermeshUi.WRAP);
            ui.add(body, reload, HermeshUi.MATCH, HermeshUi.WRAP);
            dialog = new AlertDialog.Builder(activity)
                    .setTitle(t("Model and reasoning", "模型与推理"))
                    .setView(ui.scroll(body))
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(t("Save", "保存"), null)
                    .create();
            dialog.setOnDismissListener(d -> {
                if (child != null) child.dismiss();
                if (form == this) form = null;
            });
            dialog.show();
            dialog.setCanceledOnTouchOutside(false);
            save = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            save.setOnClickListener(v -> confirmSave());
            load(false);
        }

        private TextView setting(String title, Runnable action) {
            ui.space(body, 8);
            ui.add(body, ui.text(title, 13, HermeshUi.MUTED, true), HermeshUi.MATCH, HermeshUi.WRAP);
            TextView row = ui.action("", false, action);
            ui.add(body, row, HermeshUi.MATCH, HermeshUi.WRAP);
            return row;
        }

        private void load(boolean refresh) {
            if (loading || saving) return;
            loading = true;
            status.setText(t("Reading models from the execution machine…", "正在从执行机器读取模型…"));
            render();
            rpc.call(owner, device, "ListProviders", catalogRequest(session, refresh), (reply, error) -> {
                if (!active()) return;
                loading = false;
                providers = new ArrayList<>(StartSessionDialog.readyProviders(reply, project));
                providers.removeIf(p -> models(p).isEmpty());
                status.setText(error != null ? error : providers.isEmpty()
                        ? t("No models are available for this project.", "此项目没有可用模型。") : "");
                render();
            });
        }

        private void render() {
            JSONObject provider = provider(providers, selected.optString("instanceId"));
            JSONObject model = model(providers, selected);
            StartSessionDialog.Reasoning effort = reasoning(providers, selected);
            boolean controls = !loading && !saving;
            String agent = selected.optString("instanceId");
            String slug = selected.optString("model");
            agentRow.setText(agent.isEmpty() ? "—" : provider == null ? agent : label(provider, "displayName", "instanceId"));
            agentRow.setEnabled(controls && (!providers.isEmpty() && (providers.size() > 1 || provider == null)));
            modelRow.setText(slug.isEmpty() ? t("Agent default", "代理默认模型")
                    : model == null ? slug : label(model, "name", "slug"));
            modelRow.setEnabled(controls && !providers.isEmpty());
            boolean multipleEfforts = effort != null && effort.choices().size() > 1;
            effortLabel.setVisibility(multipleEfforts ? View.VISIBLE : View.GONE);
            effortRow.setVisibility(multipleEfforts ? View.VISIBLE : View.GONE);
            if (multipleEfforts) effortRow.setText(effort.label(effort.value()));
            effortRow.setEnabled(controls && multipleEfforts);
            status.setVisibility(status.length() == 0 ? View.GONE : View.VISIBLE);
            reload.setVisibility(controls && providers.isEmpty() ? View.VISIBLE : View.GONE);
            save.setEnabled(controls && model != null && !sameSelection(initial, selected));
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(!saving);
            dialog.setCancelable(!saving);
        }

        private void chooseAgent() {
            JSONObject current = provider(providers, selected.optString("instanceId"));
            pickSearch(t("Coding agent", "编码代理"), providers, current, p -> label(p, "displayName", "instanceId"),
                    SessionPickerSearch::agentKeys, next -> {
                if (next == current || !providers.contains(next)) return;
                choose(next, StartSessionDialog.modelEntry(models(next), ""));
            });
        }

        private void chooseModel() {
            if (!active() || loading || saving || providers.isEmpty()) return;
            List<JSONObject> catalog = providers;
            String agent = selected.optString("instanceId");
            JSONObject model = model(catalog, selected);
            SessionModelPicker.Choice current = model == null ? null
                    : new SessionModelPicker.Choice(agent, model.optString("slug"));
            child = SessionModelPicker.show(activity, ui, catalog, current, null, choice -> {
                if (!active() || loading || saving || providers != catalog
                        || (selected.optString("instanceId").equals(choice.agent())
                            && selected.optString("model").equals(choice.slug()))) return;
                JSONObject target = provider(catalog, choice.agent());
                JSONObject entry = choice.slug().isEmpty() ? null : StartSessionDialog.modelEntry(models(target), choice.slug());
                if (entry != null) choose(target, entry);
            });
        }

        private void choose(JSONObject agent, JSONObject model) {
            if (model == null) return;
            StartSessionDialog.Reasoning previous = reasoning(providers, selected);
            selected = selectModel(providers, selected, agent.optString("instanceId"), model.optString("slug"));
            StartSessionDialog.Reasoning next = reasoning(providers, selected);
            status.setText(previous != null && next != null && !previous.value().equals(next.value())
                    ? t("This model uses reasoning level: ", "此模型的推理强度为：") + next.label(next.value()) : "");
            render();
        }

        private void chooseEffort() {
            StartSessionDialog.Reasoning effort = reasoning(providers, selected);
            if (effort == null) return;
            List<String> levels = new ArrayList<>();
            for (JSONObject level : effort.choices()) levels.add(level.optString("id"));
            pick(t("Reasoning effort", "推理强度"), levels, effort.value(), effort::label, level -> {
                if (level.equals(effort.value())) return;
                selected = withReasoning(providers, selected, level);
                status.setText("");
                render();
            });
        }

        private <T> void pick(String title, List<T> values, T value, Function<T, String> name, Consumer<T> picked) {
            if (!active() || loading || saving || values.isEmpty()) return;
            String[] names = values.stream().map(name).toArray(String[]::new);
            child = new AlertDialog.Builder(activity)
                    .setTitle(title)
                    .setSingleChoiceItems(names, values.indexOf(value), (d, i) -> {
                        d.dismiss();
                        if (active()) picked.accept(values.get(i));
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
        }

        private <T> void pickSearch(String title, List<T> values, T current, Function<T, String> name,
                                    Function<T, List<String>> keys, Consumer<T> picked) {
            if (!active() || loading || saving || values.isEmpty()) return;
            child = SessionPickerSearch.show(activity, ui, title, SessionPickerSearch.Kind.MODEL,
                    SessionPickerSearch.rows(values, name, keys), current, next -> {
                        if (active() && !loading && !saving) picked.accept(next);
                    });
        }

        private void confirmSave() {
            if (!active() || saving || !save.isEnabled()) return;
            String next = selected.optString("instanceId");
            String from = providerSwitchFrom(session, projection, initial, next);
            if (from.isEmpty()) {
                save();
                return;
            }
            JSONObject target = provider(providers, next);
            String targetName = target == null ? next : label(target, "displayName", "instanceId");
            String notice = matchesTarget(session, object(projection, "session"))
                    ? t("Your workspace files stay in place. On the next message, the new agent receives a summary of the earlier conversation rather than all raw tool outputs.",
                        "工作区文件会保留。下次发送消息时，新代理会收到先前对话的摘要，不会收到全部原始工具输出。")
                    : t("Your workspace files stay in place. If another agent worked on this conversation, the new agent receives a summary rather than all raw tool outputs.",
                        "工作区文件会保留。如果此前有其他代理参与，新代理会收到对话摘要，不会收到全部原始工具输出。");
            if (session.optLong("activeBackgroundCount") > 0 || session.optLong("activeDaemonCount") > 0) {
                notice += "\n\n" + t("Switching agents can stop the previous agent’s running background tasks.",
                        "切换代理可能会停止上一代理正在运行的后台任务。");
            }
            child = new AlertDialog.Builder(activity)
                    .setTitle(t("Switch to ", "切换至 ") + targetName + "?")
                    .setMessage(notice)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(t("Switch agent", "切换代理"), (d, which) -> save())
                    .show();
        }

        private void save() {
            if (!active() || saving) return;
            if (pendingRequest == null || !sameSelection(object(pendingRequest, "modelSelection"), selected)) {
                pendingRequest = updateRequest(session, selected, UUID.randomUUID().toString());
            }
            JSONObject sent = pendingRequest;
            saving = true;
            status.setText(t("Saving model settings…", "正在保存模型设置…"));
            render();
            rpc.call(owner, device, "UpdateSession", sent, (reply, error) -> {
                if (!active()) return;
                JSONObject result = object(reply, "session");
                boolean queued = reply != null && "queued_offline".equals(reply.optString("transitionApplied"));
                if (error != null || !matchesTarget(session, result)
                        || (!queued && !sameSelection(object(sent, "modelSelection"), object(result, "modelSelection")))) {
                    saving = false;
                    status.setText(error == null ? t("The machine did not confirm these settings.", "机器未确认这些设置。") : error);
                    render();
                    return;
                }
                dismiss();
                if (queued) {
                    Toast.makeText(activity, t("Model settings will update when the machine reconnects.",
                            "机器重新连接后会更新模型设置。"), Toast.LENGTH_LONG).show();
                } else {
                    applied.accept(session.optString("sessionId"), reply);
                    if (!session.optString("activeRunId").isEmpty()) {
                        Toast.makeText(activity, t("Saved for the next turn. The current turn keeps its model.",
                                "已保存供下一轮使用；当前轮继续使用原模型。"), Toast.LENGTH_LONG).show();
                    }
                }
            });
        }

        private boolean active() {
            return form == this && dialog != null && dialog.isShowing() && !activity.isFinishing() && !activity.isDestroyed();
        }
    }

    static boolean eligible(JSONObject session) {
        return session != null && !session.optString("sessionId").isEmpty() && !session.optString("machineId").isEmpty()
                && !session.optBoolean("offlineQueued") && !"SESSION_STATUS_ARCHIVED".equals(session.optString("status"))
                && !"her".equals(session.optString("agent")) && !"her".equals(object(session, "modelSelection").optString("instanceId"));
    }

    private static JSONObject catalogRequest(JSONObject session, boolean refresh) {
        String project = session.optString("projectId");
        return new JSONObject(Map.of("machineId", session.optString("machineId"), "projectId",
                project.isEmpty() ? "scratch" : project, "refresh", refresh));
    }

    static JSONObject updateRequest(JSONObject session, JSONObject selection, String command) {
        return new JSONObject(Map.of("machineId", session.optString("machineId"), "sessionId", session.optString("sessionId"),
                "commandId", command, "modelSelection", selection));
    }

    static JSONObject selectModel(List<JSONObject> providers, JSONObject current, String instance, String slug) {
        JSONObject provider = provider(providers, instance);
        JSONObject model = StartSessionDialog.modelEntry(models(provider), slug);
        if (slug.isEmpty() || model == null) return current;
        JSONObject next = new JSONObject(Map.of("instanceId", instance, "model", slug));
        JSONObject defaults = new JSONObject();
        for (JSONObject descriptor : StartSessionDialog.rows(model, "optionDescriptors")) {
            String id = descriptor.optString("id");
            JSONObject value = descriptor.optJSONObject("currentValue");
            if (!id.isEmpty() && value != null
                    && (value.opt("stringValue") instanceof String || value.opt("boolValue") instanceof Boolean)) {
                put(defaults, id, value);
            }
        }
        if (defaults.length() != 0) put(next, "options", defaults);
        StartSessionDialog.Reasoning previous = reasoning(providers, current);
        StartSessionDialog.Reasoning updated = reasoning(providers, next);
        if (previous != null && updated != null && updated.has(previous.value())
                && !updated.value().equals(previous.value())) {
            return withReasoning(providers, next, previous.value());
        }
        return next;
    }

    static JSONObject withReasoning(List<JSONObject> providers, JSONObject current, String level) {
        StartSessionDialog.Reasoning effort = reasoning(providers, current);
        JSONObject m = model(providers, current);
        if (m == null || effort == null || !effort.has(level)) return current;
        JSONObject next = copy(current);
        JSONObject values = copy(object(current, "options"));
        put(values, effort.id(), new JSONObject(Map.of("stringValue", level)));
        put(next, "model", m.optString("slug"));
        put(next, "options", values);
        return next;
    }

    private static StartSessionDialog.Reasoning reasoning(List<JSONObject> providers, JSONObject selection) {
        JSONObject model = model(providers, selection);
        StartSessionDialog.Reasoning reasoning = StartSessionDialog.reasoning(model, "");
        if (reasoning == null) return null;
        return StartSessionDialog.reasoning(model, object(object(selection, "options"), reasoning.id()).optString("stringValue"));
    }

    static boolean sameSelection(JSONObject a, JSONObject b) {
        if (!a.optString("instanceId").equals(b.optString("instanceId")) || !a.optString("model").equals(b.optString("model"))) return false;
        JSONObject ao = object(a, "options"), bo = object(b, "options");
        if (ao.length() != bo.length()) return false;
        var keys = ao.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            JSONObject av = object(ao, key), bv = object(bo, key);
            if (!bo.has(key) || !java.util.Objects.equals(av.opt("stringValue"), bv.opt("stringValue"))
                    || !java.util.Objects.equals(av.opt("boolValue"), bv.opt("boolValue"))) return false;
        }
        return true;
    }

    static String providerSwitchFrom(JSONObject session, JSONObject projection, JSONObject selected, String next) {
        String current = selected.optString("instanceId");
        if (next.isEmpty() || next.equals(current)) return "";
        if (object(session, "progress").optLong("turnCount") <= 0 && session.optString("activeProviderSessionId").isEmpty()) return "";
        if (matchesTarget(session, object(projection, "session"))) {
            JSONArray runs = projection.optJSONArray("runs");
            for (int i = runs == null ? -1 : runs.length() - 1; i >= 0; i--) {
                JSONObject run = runs.optJSONObject(i);
                if (run == null || "RUN_STATUS_QUEUED".equals(run.optString("status"))
                        || "RUN_STATUS_ROLLED_BACK".equals(run.optString("status"))) continue;
                String bound = object(run, "modelSelection").optString("instanceId");
                if (!bound.isEmpty()) return next.equals(bound) ? "" : bound;
            }
        }
        return current.isEmpty() ? session.optString("agent") : current;
    }

    static boolean matchesTarget(JSONObject session, JSONObject received) {
        return !session.optString("sessionId").isEmpty() && !session.optString("machineId").isEmpty()
                && session.optString("sessionId").equals(received.optString("sessionId"))
                && session.optString("machineId").equals(received.optString("machineId"));
    }

    private static boolean sameProject(JSONObject session, JSONObject project) {
        return project != null && session.optString("projectId").equals(project.optString("projectId"))
                && session.optString("machineId").equals(project.optString("machineId"));
    }

    private static JSONObject currentSelection(JSONObject session) {
        JSONObject selection = copy(object(session, "modelSelection"));
        if (selection.optString("instanceId").isEmpty()) put(selection, "instanceId", session.optString("agent"));
        return selection;
    }

    private static JSONObject provider(List<JSONObject> providers, String id) {
        for (JSONObject provider : providers) if (id.equals(provider.optString("instanceId"))) return provider;
        return null;
    }

    private static JSONObject model(List<JSONObject> providers, JSONObject selection) {
        return StartSessionDialog.modelEntry(models(provider(providers, selection.optString("instanceId"))), selection.optString("model"));
    }

    private static JSONObject object(JSONObject from, String name) {
        JSONObject found = from == null ? null : from.optJSONObject(name);
        return found == null ? new JSONObject() : found;
    }

    private static JSONObject copy(JSONObject original) {
        try { return new JSONObject(original.toString()); }
        catch (JSONException e) { throw new IllegalArgumentException(e); }
    }

    private static void put(JSONObject object, String key, Object value) {
        try { object.put(key, value); }
        catch (JSONException e) { throw new IllegalArgumentException(key, e); }
    }

    private static String label(JSONObject object, String field, String fallback) {
        String value = object.optString(field);
        return value.isEmpty() ? object.optString(fallback) : value;
    }

    private String t(String en, String zh) { return ui.t(en, zh); }
}
