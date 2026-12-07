package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

import static ai.hermesh.android.HermeshUi.*;

/** Her's side of New Session. The caller checks authority and commits the reviewed selection. */
final class HerStartForm {
    static final String TEXT_DRAFT = "her-new-session";

    interface Callbacks {
        boolean current(String machine);
        void readModels(String machine, Consumer<JSONObject> callback);
        void submit(HerStartForm form, String machine, String model, String exactDraft, SessionAttachments files);
        void coding(HerStartForm form);
        void dismissed(HerStartForm form);
    }

    private final Activity activity;
    private final HermeshUi ui;
    private final String owner;
    private final List<JSONObject> machines;
    private final Callbacks callbacks;
    private final EditText prompt;
    private final TextView where, modelButton, status, message, attach;
    private final LinearLayout photos;
    private final SessionAttachments files;
    private JSONObject machine, provider;
    private String model = "";
    private CodingDrafts drafts;
    private Function<String, String> defaultModels = id -> "";
    private AlertDialog dialog, picker;
    private Button start;
    private View codingRole;
    private int catalogVersion;
    private boolean loading, submitting, closed;

    HerStartForm(Activity activity, HermeshUi ui, String owner, List<JSONObject> machines,
                 String preferredMachine, Callbacks callbacks) {
        this.activity = activity;
        this.ui = ui;
        this.owner = owner;
        this.machines = new ArrayList<>(machines);
        this.callbacks = callbacks;
        for (JSONObject candidate : machines) {
            if (preferredMachine.equals(candidate.opt("machineId"))) {
                machine = candidate;
                break;
            }
        }
        if (machine == null && !machines.isEmpty()) machine = machines.get(0);
        prompt = ui.input(t("Message Her", "发消息给 Her"), true);
        prompt.setMinLines(3);
        prompt.setTag("her-new-message");
        where = ui.action("", false, this::pickMachine);
        where.setTag("launch-her-where");
        modelButton = ui.action("", false, this::pickModel);
        modelButton.setTag("thread-model");
        status = ui.text("", 13, MUTED, false);
        status.setGravity(Gravity.CENTER);
        message = ui.text("", 13, MUTED, false);
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        photos = ui.column();
        files = new SessionAttachments(activity, this::render, error -> {
            message.setText(error);
            render();
        });
        files.configure(HerService.fields("supportsImages", true, "supportsFiles", false));
        attach = ui.action(t("Attach photos…", "添加照片…"), false, () -> {
            if (interactive() && files.canPick()) files.pick(SessionAttachments.START_REQUEST);
        });
    }

    static String attachmentKey(String machine) { return "her-new:" + machine; }

    void bindDraft(CodingDrafts drafts) { this.drafts = drafts; }

    void bindDefaultModels(Function<String, String> source) { defaultModels = source; }

    String selectedMachine() { return machineId(); }

    void refresh(List<JSONObject> available) {
        if (!mounted() || machine == null) return;
        String id = machineId();
        JSONObject replacement = available.stream().filter(row -> id.equals(row.optString("machineId")))
                .findFirst().orElse(null);
        if (replacement == null) return;
        boolean connectionChanged = reachable(machine) != reachable(replacement);
        machine = replacement;
        if (picker == null || !picker.isShowing()) {
            machines.clear();
            machines.addAll(available);
        } else if (connectionChanged) picker.dismiss();
        if (connectionChanged && !submitting) loadModels(model);
        else render();
    }

    void show(boolean canChooseCoding) {
        if (closed || dialog != null) return;
        if (machine == null || !callbacks.current(machineId()) || activity.isFinishing() || activity.isDestroyed()) {
            finish();
            return;
        }
        LinearLayout body = ui.column();
        ui.pad(body, 24, 4, 24, 14);
        body.setFocusableInTouchMode(true);
        View roles = new NewSessionRolePicker(ui, true, canChooseCoding, () -> {
            if (interactive()) callbacks.coding(this);
        }, null).view();
        codingRole = roles.findViewWithTag("presence-agent");
        ui.add(body, roles, MATCH, WRAP);
        TextView heading = ui.title(t("What should Her do?", "要 Her 做什么？"), 24);
        heading.setGravity(Gravity.CENTER);
        heading.setTag("new-session-title");
        ui.add(body, heading, MATCH, WRAP);
        ui.space(body, 8);
        ui.add(body, where, MATCH, WRAP);
        ui.space(body, 5);
        ui.add(body, status, MATCH, WRAP);
        ui.space(body, 12);
        ui.add(body, modelButton, MATCH, WRAP);
        ui.space(body, 9);
        ui.add(body, prompt, MATCH, WRAP);
        ui.add(body, photos, MATCH, WRAP);
        ui.space(body, 6);
        ui.add(body, attach, MATCH, WRAP);
        ui.space(body, 4);
        ui.add(body, message, MATCH, WRAP);
        if (drafts != null) prompt.setText(drafts.get(owner, TEXT_DRAFT));
        prompt.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable text) {
                if (drafts != null && mounted()) drafts.put(owner, TEXT_DRAFT, text.toString());
                render();
            }
        });
        dialog = new AlertDialog.Builder(activity)
                .setTitle(t("New Session", "新建会话"))
                .setView(ui.scroll(body))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Start conversation", "开始对话"), null)
                .create();
        dialog.setOnDismissListener(ignored -> finish());
        dialog.show();
        body.requestFocus();
        start = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        start.setOnClickListener(view -> submit());
        bindMachine();
    }

    void dismiss() {
        if (dialog != null && dialog.isShowing()) dialog.dismiss();
        else finish();
    }

    boolean active(String machine, String model, String draft) {
        return mounted() && machineId().equals(machine) && this.model.equals(model)
                && draft.equals(prompt.getText().toString()) && callbacks.current(machine);
    }

    void submitting(boolean value, String status) {
        if (!mounted()) return;
        submitting = value;
        message.setText(status);
        render();
    }

    void attachmentPicked(Intent data) {
        files.receive(mounted() && callbacks.current(machineId()) ? data : null);
    }

    void dismissAttachmentPreview() { files.dismissPreview(); }

    private void bindMachine() {
        files.bindDraft(owner, attachmentKey(machineId()));
        loadModels(defaultModels.apply(machineId()));
    }

    private void loadModels(String preferredModel) {
        String id = machineId();
        int version = ++catalogVersion;
        provider = null;
        model = "";
        message.setText("");
        files.configure(HerService.fields("supportsImages", true, "supportsFiles", false));
        attach.setText(t("Attach photos…", "添加照片…"));
        loading = true;
        render();
        callbacks.readModels(id, value -> activity.runOnUiThread(() -> {
            if (!mounted() || version != catalogVersion || !id.equals(machineId()) || !callbacks.current(id)) return;
            provider = HerStartTargets.provider(value);
            boolean supportsFiles = HerStartTargets.supportsFiles(provider);
            files.configure(HerService.fields("supportsImages", true, "supportsFiles", supportsFiles));
            attach.setText(supportsFiles ? t("Attach files or photos…", "添加文件或照片…")
                    : t("Attach photos…", "添加照片…"));
            if (provider != null && HerStartTargets.selection(provider, preferredModel) != null) model = preferredModel;
            loading = false;
            render();
        }));
    }

    private void pickMachine() {
        if (!interactive() || machines.size() < 2 || picker != null && picker.isShowing()) return;
        String expected = machineId();
        String[] choices = machines.stream().map(candidate -> machineName(candidate) + (reachable(candidate) ? ""
                : t(" · Offline", " · 离线"))).toArray(String[]::new);
        int current = -1;
        for (int i = 0; i < machines.size(); i++) {
            if (expected.equals(machines.get(i).optString("machineId"))) current = i;
        }
        picker = new AlertDialog.Builder(activity).setTitle(t("Environment", "环境"))
                .setSingleChoiceItems(choices, current, (child, index) -> {
                    child.dismiss();
                    JSONObject selected = machines.get(index);
                    String id = selected.optString("machineId");
                    if (!interactive() || !expected.equals(machineId()) || expected.equals(id) || !callbacks.current(id)) return;
                    machine = selected;
                    bindMachine();
                }).setNegativeButton(android.R.string.cancel, null).show();
    }

    private void pickModel() {
        if (!interactive() || loading || picker != null && picker.isShowing()) return;
        if (provider == null) {
            if (reachable(machine)) loadModels(defaultModels.apply(machineId()));
            return;
        }
        String expected = machineId();
        JSONObject catalog = provider;
        List<SessionPickerSearch.Row<String>> options = new ArrayList<>();
        options.add(new SessionPickerSearch.Row<>("", defaultModel(), List.of("Her"), true));
        JSONArray models = catalog.optJSONArray("models");
        for (int i = 0; models != null && i < models.length(); i++) {
            JSONObject row = models.optJSONObject(i);
            String slug = row == null ? "" : row.optString("slug");
            if (!slug.isEmpty() && HerStartTargets.selection(catalog, slug) != null) {
                options.add(new SessionPickerSearch.Row<>(slug, name(row, slug), SessionPickerSearch.modelKeys(row, catalog), true));
            }
        }
        if (options.size() == 1) return;
        picker = SessionPickerSearch.show(activity, ui, t("Model", "模型"), SessionPickerSearch.Kind.MODEL,
                options, model, selected -> {
                    if (!interactive() || !expected.equals(machineId()) || provider != catalog
                            || HerStartTargets.selection(catalog, selected) == null) return;
                    model = selected;
                    render();
                });
    }

    private void submit() {
        String draft = prompt.getText().toString();
        if (!canSubmit() || draft.trim().isEmpty() && !files.hasItems()) return;
        callbacks.submit(this, machineId(), model, draft, files);
    }

    private void render() {
        if (!mounted() || start == null) return;
        boolean editable = !submitting && callbacks.current(machineId());
        String computer = machineName(machine);
        where.setText(t("Her on " + computer, "Her 在 " + computer));
        where.setEnabled(editable && !files.isReading() && machines.size() > 1);
        where.setClickable(machines.size() > 1);
        if (codingRole != null) codingRole.setEnabled(editable && !files.isReading());
        JSONObject her = machine.optJSONObject("her");
        boolean online = reachable(machine);
        status.setText(!online ? provider != null ? t("Computer offline · Last verified models", "电脑离线 · 使用上次验证的模型")
                : t("Computer offline · Her’s default model", "电脑离线 · 使用 Her 的默认模型")
                : her == null || !her.optBoolean("running") ? t("Her is starting on this machine…", "Her 正在此机器上启动…")
                : !her.optBoolean("modelReady") ? t("Her needs a model before you can chat.", "为 Her 配置模型后，即可开始对话。")
                : t("Ready", "已就绪"));
        modelButton.setText(loading ? t("Reading models…", "正在读取模型…") : provider == null && reachable(machine)
                ? t("Models unavailable", "模型暂不可用") : modelLabel());
        modelButton.setEnabled(editable && !files.isReading() && !loading && (online || provider != null));
        prompt.setEnabled(editable);
        attach.setEnabled(editable && files.canPick());
        files.render(photos, editable);
        start.setText(online ? t("Start conversation", "开始对话") : t("Queue Until It’s Online", "排队等待电脑上线"));
        start.setEnabled(canSubmit() && (!prompt.getText().toString().trim().isEmpty() || files.hasItems()));
    }

    private boolean canSubmit() {
        JSONObject her = machine.optJSONObject("her");
        return interactive() && !loading && her != null && her.optBoolean("running") && her.optBoolean("modelReady")
                && (!reachable(machine) || provider != null) && files.isCompatible()
                && HerStartTargets.selection(provider, model) != null;
    }

    private boolean mounted() { return !closed && dialog != null && dialog.isShowing(); }
    private boolean interactive() { return mounted() && !submitting && !files.isReading() && callbacks.current(machineId()); }
    private String machineId() { return machine == null ? "" : machine.optString("machineId"); }

    private String modelLabel() {
        if (model.isEmpty()) return defaultModel();
        JSONArray rows = provider == null ? null : provider.optJSONArray("models");
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row != null && model.equals(row.opt("slug"))) return name(row, model);
        }
        return model;
    }

    private String defaultModel() { return t("Her’s default", "Her 的默认模型"); }
    private String t(String en, String zh) { return ui.t(en, zh); }

    private static String name(JSONObject model, String slug) {
        String display = model.optString("name");
        return display.isEmpty() ? slug : display;
    }

    private static String machineName(JSONObject machine) {
        return machine.optString("machineName", machine.optString("machineId"));
    }

    private static boolean reachable(JSONObject machine) {
        return machine.optBoolean("online") || machine.optBoolean("local");
    }

    private void finish() {
        if (closed) return;
        closed = true;
        catalogVersion++;
        if (picker != null) picker.dismiss();
        files.close();
        callbacks.dismissed(this);
    }
}
