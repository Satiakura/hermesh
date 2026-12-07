package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.text.InputFilter;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

import static ai.hermesh.android.HermeshUi.MATCH;
import static ai.hermesh.android.HermeshUi.MUTED;
import static ai.hermesh.android.HermeshUi.RED;
import static ai.hermesh.android.HermeshUi.RED_LIGHT;
import static ai.hermesh.android.HermeshUi.WRAP;
import static ai.hermesh.android.HerService.fields;

/** Web search settings on the currently selected Her computer. */
final class HerWebSearch {
    enum Operation {
        STATUS("AndroidHerWebSearchStatus"),
        ENABLE("AndroidSetHerWebSearchEnabled"),
        PROVIDER("AndroidSetHerWebSearchProvider"),
        MOVE("AndroidMoveHerWebSearchProvider"),
        TEST("AndroidTestHerWebSearchProvider");

        final String method;
        Operation(String method) { this.method = method; }
    }

    record Access(boolean reachable, boolean status, boolean write, boolean test, boolean keys) {
        Access(boolean reachable, boolean status, boolean write, boolean test) {
            this(reachable, status, write, test, false);
        }
    }
    interface Request { void call(Operation operation, JSONObject params, HerService.SettingsResult result); }
    interface Keys {
        void offer(String source, String action, HerService.SettingsResult result);
        void update(KeyOffer offer, byte[] key, HerService.SettingsResult result);
    }
    record KeyOffer(String source, String action, String token) {}

    private final Activity activity;
    private final HermeshUi ui;
    private final String machine;
    private final Request call;
    private final Keys keys;
    private final LinearLayout body;
    private final AlertDialog dialog;
    private Access access;
    private Status value;
    private boolean busy, unavailable, editing;
    private String detail = "";
    private int generation;
    private AlertDialog keyDialog;
    private EditText keyInput;

    HerWebSearch(Activity activity, HermeshUi ui, String machine, Access access, Request call) {
        this(activity, ui, machine, access, call, null);
    }

    HerWebSearch(Activity activity, HermeshUi ui, String machine, Access access, Request call, Keys keys) {
        this.activity = activity;
        this.ui = ui;
        this.machine = machine;
        this.access = access;
        this.call = call;
        this.keys = keys;
        body = ui.column();
        ui.pad(body, 24, 8, 24, 12);
        dialog = new AlertDialog.Builder(activity)
                .setTitle(t("Web Search", "网页搜索"))
                .setView(ui.scroll(body))
                .setPositiveButton(t("Done", "完成"), null)
                .create();
        dialog.setOnDismissListener(ignored -> {
            generation++;
            closeKeyDialog();
        });
    }

    AlertDialog show() {
        dialog.show();
        refresh();
        return dialog;
    }

    boolean showing() { return dialog.isShowing(); }

    void dismiss() {
        generation++;
        closeKeyDialog();
        dialog.dismiss();
    }

    void update(Access next) {
        if (!showing() || access.equals(next)) return;
        boolean refresh = access.reachable() != next.reachable() || access.status() != next.status()
                || access.keys() != next.keys();
        access = next;
        if (refresh) refresh();
        else render();
    }

    private void refresh() {
        generation++;
        closeKeyDialog();
        value = null;
        detail = "";
        busy = false;
        editing = false;
        unavailable = !access.status();
        if (access.reachable() && !unavailable) request(Operation.STATUS, null, null);
        else render();
    }

    private void request(Operation action, JSONObject params, Status expected) {
        if (!showing() || !access.reachable() || unavailable || busy || expected != value
                || action == Operation.TEST && !access.test()
                || action != Operation.STATUS && action != Operation.TEST && !access.write()) return;
        int request = ++generation;
        busy = true;
        detail = "";
        render();
        call.call(action, params, (reply, error) -> {
            if (!showing() || request != generation) return;
            busy = false;
            if (action == Operation.TEST) {
                if (error == null && reply != null && reply.optBoolean("ok")) {
                    int count = Math.max(0, reply.optInt("count"));
                    detail = t("Test results: ", "测试结果数：") + count;
                } else {
                    detail = t("Search test failed: ", "搜索测试失败：")
                            + reason(reply == null ? "" : reply.optString("error"));
                }
            } else {
                if (action == Operation.STATUS && "unimplemented".equals(error)) unavailable = true;
                Status next = error == null ? Status.read(reply) : null;
                if (next != null) {
                    value = next;
                    if (!next.enabled()) editing = false;
                } else if (!unavailable) {
                    // A lost reply can follow a completed write. Refresh before any further changes.
                    value = null;
                    detail = action == Operation.STATUS
                            ? t("Could not read web search settings.", "无法读取网页搜索设置。")
                            : t("Could not verify the change. Refresh to check the current settings.",
                                    "无法确认更改。请刷新以查看当前设置。");
                }
            }
            render();
        });
    }

    private void render() {
        body.removeAllViews();
        if (!machine.isBlank()) heading(machine);
        if (unavailable) line(t("Update Her on this computer to manage web search.", "请更新这台电脑上的 Her 以管理网页搜索。"));
        else if (!access.reachable()) line(t("Connect to this computer to manage web search.", "连接这台电脑后可管理网页搜索。"));
        else {
            if (busy) line(t("Waiting for Her…", "正在等待 Her…"));
            if (!detail.isEmpty()) line(detail);
            if (value != null) renderStatus(value);
            if (!busy) button(t("Refresh", "刷新"), this::refresh);
        }
    }

    private void renderStatus(Status status) {
        toggle(t("Let the model search the web", "允许模型搜索网页"), status.enabled(), !busy && access.write(),
                () -> request(Operation.ENABLE, fields("enabled", !status.enabled()), status));
        line(t("Search queries are sent to the services below.", "搜索词将发送给下方的服务。"));
        heading(t("Search Services", "搜索服务"));
        boolean available = !busy && status.enabled();
        if (available && access.write() && status.sources().size() > 1) {
            button(editing ? t("Done reordering", "完成排序") : t("Reorder", "排序"), () -> {
                editing = !editing;
                render();
            });
        }
        List<Source> sources = status.sources();
        for (int i = 0; i < sources.size(); i++) {
            Source src = sources.get(i);
            boolean configured = src.configured();
            String label = src.name() + (src.id().equals(status.current()) ? t(" · In use", " · 使用中") : "");
            toggle(label, src.enabled(), available && access.write() && !editing &&
                            (configured || !List.of("key", "account").contains(src.needs())),
                    () -> request(Operation.PROVIDER, fields("source", src.id(), "enabled", !src.enabled()), status));
            if ("saved".equals(src.keyState())) line(t("Key saved on this computer", "密钥已保存在这台电脑"));
            if ("env".equals(src.keyState())) line(t("Key supplied by this computer’s environment", "密钥由这台电脑的环境提供"));
            if (!configured && "key".equals(src.needs()) && !src.keyEditable())
                line(t("Add a key on the Her computer.", "请在 Her 电脑上添加密钥。"));
            if (!configured && "account".equals(src.needs()))
                line(t("Connect an account under Models first.", "请先在模型设置中连接账户。"));
            if (!src.failure().isEmpty()) line(reason(src.failure()));
            if (available && access.write() && editing) {
                if (i > 0) move(src, "up", status);
                if (i + 1 < sources.size()) move(src, "down", status);
            }
            if (available && !editing && access.test() && configured)
                button(t("Test ", "测试 ") + src.name(), () -> request(Operation.TEST, fields("source", src.id()), status));
            if (canManageKey(status, src, "add")) keyAction(status, src, "add", t("Add Key", "添加密钥"));
            if (canManageKey(status, src, "replace")) keyAction(status, src, "replace", t("Replace Key", "替换密钥"));
            if (canManageKey(status, src, "remove")) keyAction(status, src, "remove", t("Remove Key", "移除密钥"));
        }
        if (sources.isEmpty()) line(t("No search services reported.", "Her 未报告搜索服务。"));
        else line(t("Her tries enabled services from the top down.", "Her 会从上到下尝试已开启的服务。"));
    }

    private void move(Source src, String direction, Status status) {
        String label = "up".equals(direction) ? t("Move up: ", "上移：") : t("Move down: ", "下移：");
        button(label + src.name(), () -> request(Operation.MOVE, fields("source", src.id(), "direction", direction), status));
    }

    private boolean canManageKey(Status status, Source source, String action) {
        return showing() && access.reachable() && access.keys() && keys != null && !busy && !editing
                && status == value && status.enabled() && source.keyEditable() && !"account".equals(source.needs())
                && status.sources().stream().filter(row -> row.id().equals(source.id())).count() == 1
                && ("add".equals(action) ? "none".equals(source.keyState()) : "saved".equals(source.keyState()));
    }

    private void keyAction(Status status, Source source, String action, String label) {
        Runnable run = () -> offerKey(status, source, action);
        TextView control = "remove".equals(action) ? ui.action(label, RED, RED_LIGHT, 0, run) : ui.action(label, false, run);
        control.setContentDescription(label + " · " + source.name());
        ui.add(body, control, MATCH, WRAP);
    }

    private void offerKey(Status status, Source source, String action) {
        if (keyDialog != null || !canManageKey(status, source, action)) return;
        int request = ++generation;
        busy = true;
        detail = "";
        render();
        keys.offer(source.id(), action, (reply, failure) -> {
            if (!showing() || generation != request) return;
            busy = false;
            KeyOffer offer = readKeyOffer(reply, source.id(), action);
            if (failure == null && offer != null && canManageKey(status, source, action)) {
                if ("remove".equals(action)) removeKey(status, source, offer);
                else enterKey(status, source, offer);
            } else {
                detail = t("Could not open key settings. Refresh and try again.", "无法打开密钥设置。请刷新后重试。");
            }
            render();
        });
    }

    static KeyOffer readKeyOffer(JSONObject reply, String source, String action) {
        if (reply == null || !source.equals(reply.opt("source")) || !action.equals(reply.opt("action"))
                || !(reply.opt("token") instanceof String token) || !token.matches("[0-9a-f]{64}")) return null;
        return new KeyOffer(source, action, token);
    }

    private void enterKey(Status status, Source source, KeyOffer offer) {
        String placeholder = t("API Key", "API 密钥");
        EditText input = new EditText(activity) {
            @Override public boolean onTextContextMenuItem(int id) {
                return (id == android.R.id.paste || id == android.R.id.pasteAsPlainText || id == android.R.id.selectAll)
                        && super.onTextContextMenuItem(id);
            }
        };
        input.setHint(placeholder);
        input.setTextSize(15);
        input.setTextColor(ui.color(HermeshUi.INK));
        input.setHintTextColor(ui.color(MUTED));
        input.setSingleLine(true);
        input.setMinimumHeight(ui.dp(52));
        input.setBackground(ui.shape(HermeshUi.SURFACE, 13, HermeshUi.FAINT));
        ui.pad(input, 14, 12, 14, 12);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        input.setImportantForContentCapture(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO);
        input.setSaveFromParentEnabled(false);
        input.setSaveEnabled(false);
        input.setFilters(new InputFilter[0]);
        LinearLayout form = ui.column();
        ui.pad(form, 24, 8, 24, 12);
        ui.add(form, ui.text(String.format(t("Kept in the credential store on %s.", "密钥保存在 %s 的凭据存储中。"), machine),
                14, MUTED, false), MATCH, WRAP);
        ui.space(form, 8);
        ui.add(form, input, MATCH, WRAP);
        String title = String.format("replace".equals(offer.action()) ? t("Replace %s Key", "替换 %s 密钥")
                : t("Add %s Key", "添加 %s 密钥"), source.name());
        AlertDialog asked = new AlertDialog.Builder(activity).setTitle(title).setView(form)
                .setNegativeButton(android.R.string.cancel, null).setPositiveButton(t("Save and Test", "保存并测试"), null).create();
        keyInput = input;
        openKeyDialog(asked, true);
        Runnable submit = () -> {
            if (keyDialog != asked || !canManageKey(status, source, offer.action())) return;
            byte[] key = HerConnectorToken.read(input.getText());
            if (key == null) {
                input.setError(t("Enter a valid API key.", "请输入有效的 API 密钥。"));
                return;
            }
            try {
                updateKey(status, source, offer, key);
            } finally {
                HerConnectorToken.clear(key);
            }
        };
        asked.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> submit.run());
        input.setOnEditorActionListener((view, id, event) -> {
            if (id != EditorInfo.IME_ACTION_DONE) return false;
            submit.run();
            return true;
        });
    }

    private void removeKey(Status status, Source source, KeyOffer offer) {
        AlertDialog asked = new AlertDialog.Builder(activity)
                .setTitle(String.format(t("Remove the %s key?", "移除 %s 密钥？"), source.name()))
                .setMessage("key".equals(source.needs())
                        ? t("The key is deleted from this computer’s credential store. Searches will skip this service.",
                            "这台电脑的凭据存储将删除此密钥。搜索会跳过此服务。")
                        : t("The key is deleted from this computer’s credential store. Searches can continue on the free tier.",
                            "这台电脑的凭据存储将删除此密钥。之后仍可使用免费搜索额度。"))
                .setNegativeButton(android.R.string.cancel, null).setPositiveButton(t("Remove", "移除"), null).create();
        openKeyDialog(asked, false);
        asked.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(ui.color(RED));
        asked.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            if (keyDialog == asked) updateKey(status, source, offer, null);
        });
    }

    private void openKeyDialog(AlertDialog asked, boolean secure) {
        keyDialog = asked;
        if (secure && asked.getWindow() != null) asked.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        asked.setOnDismissListener(ignored -> { if (keyDialog == asked) closeKeyDialog(); });
        asked.show();
    }

    private void closeKeyDialog() {
        AlertDialog asked = keyDialog;
        keyDialog = null;
        if (keyInput != null) keyInput.getText().clear();
        keyInput = null;
        if (asked != null && asked.isShowing()) asked.dismiss();
    }

    private void updateKey(Status status, Source source, KeyOffer offer, byte[] key) {
        if (!canManageKey(status, source, offer.action())) return;
        closeKeyDialog();
        int request = ++generation;
        busy = true;
        render();
        keys.update(offer, key, (reply, failure) -> {
            if (!showing() || generation != request) return;
            boolean matching = failure == null && reply != null && offer.source().equals(reply.opt("source"))
                    && offer.action().equals(reply.opt("action"));
            boolean updated = matching && Boolean.TRUE.equals(reply.opt("updated"));
            boolean rejected = matching && Boolean.FALSE.equals(reply.opt("updated"));
            call.call(Operation.STATUS, null, (fresh, readError) -> {
                if (!showing() || generation != request) return;
                busy = false;
                value = readError == null ? Status.read(fresh) : null;
                if (value == null || !value.enabled()) editing = false;
                boolean removal = "remove".equals(offer.action());
                boolean confirmed = value != null && value.sources().stream().anyMatch(row -> row.id().equals(offer.source())
                        && (removal ? "none" : "saved").equals(row.keyState()));
                detail = updated && confirmed ? removal ? t("Key removed.", "密钥已移除。") : t("Key tested and saved.", "密钥已测试并保存。")
                        : rejected ? t("The service did not accept this key. It was not saved.", "服务未接受此密钥，因此没有保存。")
                        : t("Could not verify the key change. Check the refreshed settings.", "无法确认密钥更改。请查看刷新后的设置。");
                render();
            });
        });
    }

    private void toggle(String label, boolean on, boolean allowed, Runnable toggle) {
        Switch view = new Switch(body.getContext());
        view.setText(label);
        view.setMinHeight(ui.dp(46));
        view.setChecked(on);
        view.setEnabled(allowed);
        view.setOnCheckedChangeListener((ignored, checked) -> toggle.run());
        ui.add(body, view, MATCH, WRAP);
    }

    private void button(String label, Runnable run) { ui.add(body, ui.action(label, false, run), MATCH, WRAP); }
    private void heading(String label) { ui.add(body, ui.title(label, 16), MATCH, WRAP); }
    private void line(String label) { ui.add(body, ui.text(label, 14, MUTED, false), MATCH, WRAP); }
    private String t(String en, String zh) { return ui.t(en, zh); }

    private String reason(String kind) {
        return switch (kind) {
            case "auth_failed" -> t("Key rejected", "密钥被拒绝");
            case "quota_exhausted" -> t("Out of quota", "额度已用完");
            case "rate_limited" -> t("Too many requests", "请求过于频繁");
            case "bad_response" -> t("Unreadable answer", "无法读取服务响应");
            default -> t("Service could not be reached", "无法连接该服务");
        };
    }

    private record Source(String id, String name, boolean enabled, boolean configured, String needs, String failure,
                          String keyState, boolean keyEditable) {}

    private record Status(boolean enabled, String current, List<Source> sources) {
        static Status read(JSONObject json) {
            if (json == null || !(json.opt("enabled") instanceof Boolean)) return null;
            JSONArray rows = json.optJSONArray("sources");
            if (rows == null) return null;
            List<Source> sources = new ArrayList<>();
            for (int i = 0; i < rows.length(); i++) {
                JSONObject src = rows.optJSONObject(i);
                if (src == null) continue;
                String id = src.optString("id");
                if (id.isBlank()) continue;
                JSONObject failure = src.optJSONObject("failure");
                sources.add(new Source(id, src.optString("name", id), src.optBoolean("enabled"),
                        src.optBoolean("configured"), src.optString("needs"), failure == null ? "" : failure.optString("kind"),
                        src.optString("keyState"), Boolean.TRUE.equals(src.opt("keyEditable"))));
            }
            return new Status(json.optBoolean("enabled"), json.optString("current"), List.copyOf(sources));
        }
    }
}
