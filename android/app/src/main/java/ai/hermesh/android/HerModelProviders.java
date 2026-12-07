package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.SearchView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static ai.hermesh.android.HermeshUi.MATCH;
import static ai.hermesh.android.HermeshUi.MUTED;
import static ai.hermesh.android.HermeshUi.WRAP;

/** The selected Her machine's model catalog and menu visibility. */
final class HerModelProviders {
    interface Reader { void read(HerService.SettingsResult result); }
    interface Writer {
        void set(String ref, boolean expected, boolean shown, HerService.SettingsResult result);
    }
    interface Disconnector { void disconnect(String ref, HerService.SettingsResult result); }
    interface Refresher { void check(String ref, HerService.SettingsResult result); }

    private final Activity activity;
    private final HermeshUi ui;
    private final String computer;
    private final Reader reader;
    private final Writer writer;
    private final Runnable changed;
    private final LinearLayout body;
    private final AlertDialog dialog;
    private AlertDialog detail, confirmation;
    private Catalog catalog;
    private boolean reachable, supported, visibilitySupported, loading, saving, failed;
    private boolean chatGptSupported, disconnectSupported, disconnecting, refreshSupported, refreshing;
    private Refresher refresher;
    private Consumer<BooleanSupplier> signIn;
    private Disconnector disconnect;
    private String saveStatus = "", statusProviderRef = "";
    private int generation;
    private HerModelKeySetup keySetup;
    private HerModelKeySetup.Request keyRequest;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean keySupported, keyEditing, modelReady, keyConfirmed;
    private HerModelKeySetup.Action readingKeyChange;
    private String keyStatus = "";
    private int keyGeneration;

    HerModelProviders(Activity activity, HermeshUi ui, String computer, boolean reachable, boolean supported,
                      boolean visibilitySupported, Reader reader, Writer writer, Runnable changed) {
        this.activity = activity;
        this.ui = ui;
        this.computer = computer;
        this.reachable = reachable;
        this.supported = supported;
        this.visibilitySupported = visibilitySupported;
        this.reader = reader;
        this.writer = writer;
        this.changed = changed;
        body = ui.column();
        ui.pad(body, 24, 8, 24, 12);
        dialog = new AlertDialog.Builder(activity).setTitle(t("Model providers", "模型服务"))
                .setView(ui.scroll(body)).setPositiveButton(t("Done", "完成"), null).create();
        dialog.setOnDismissListener(ignored -> {
            generation++;
            refreshing = false;
            disconnecting = false;
            onModelKeyBackground();
            dismissChildren();
        });
    }

    void show() {
        dialog.show();
        load();
    }

    boolean showing() { return dialog.isShowing(); }

    void setChatGptSignIn(boolean supported, Consumer<BooleanSupplier> signIn) {
        chatGptSupported = supported;
        this.signIn = signIn;
    }

    void refreshChatGpt() {
        if (dialog.isShowing() && !saving && !refreshing && !disconnecting && !keyBusy()) load();
    }

    void setChatGptDisconnect(boolean supported, Disconnector disconnect) {
        disconnectSupported = supported;
        this.disconnect = disconnect;
    }

    void setProviderRefresh(boolean supported, Refresher refresh) {
        refreshSupported = supported;
        refresher = refresh;
    }

    void setModelKeySetup(boolean supported, HerModelKeySetup.Request request) {
        keySupported = supported;
        keyRequest = request;
        keySetup = request == null ? null : new HerModelKeySetup(activity, ui, computer, request, () -> {
            if (dialog.isShowing()) render();
        });
    }

    void updateModelKeyState(boolean supported, boolean ready) {
        updateModelKeyState(supported, keyEditing, ready);
    }

    void updateModelKeyEditing(boolean supported) {
        updateModelKeyState(keySupported, supported, modelReady);
    }

    void updateModelKeyState(boolean supported, boolean editing, boolean ready) {
        if (keySupported == supported && keyEditing == editing && modelReady == ready) return;
        boolean becameSupported = !keySupported && supported || !keyEditing && editing;
        boolean lostEditing = keyEditing && !editing;
        keySupported = supported;
        keyEditing = editing;
        modelReady = ready;
        HerModelKeySetup.Action pending = keyAction();
        if (pending != null && !supportsKeyAction(pending)) onModelKeyBackground();
        if (lostEditing) dismissChildren();
        if (!dialog.isShowing()) return;
        if (becameSupported && !loading && !saving && !refreshing && !disconnecting && !keyBusy()) load();
        else render();
    }

    void onModelKeyBackground() {
        ++keyGeneration;
        handler.removeCallbacksAndMessages(null);
        boolean checking = readingKeyChange != null || keySetup != null && keySetup.submitting();
        readingKeyChange = null;
        if (checking) keyStatus = keyUnconfirmed();
        if (keySetup != null) keySetup.cancel();
        if (checking && dialog.isShowing()) render();
    }

    void dismiss() {
        generation++;
        onModelKeyBackground();
        dismissChildren();
        dialog.dismiss();
    }

    private void dismissChildren() {
        if (confirmation != null) confirmation.dismiss();
        confirmation = null;
        if (detail != null) detail.dismiss();
        detail = null;
    }

    void update(boolean online, boolean versionSupported, boolean visibility) {
        update(online, versionSupported, visibility, chatGptSupported);
    }

    void update(boolean online, boolean versionSupported, boolean visibility, boolean browserSignIn) {
        update(online, versionSupported, visibility, browserSignIn, refreshSupported);
    }

    void update(boolean online, boolean versionSupported, boolean visibility, boolean browserSignIn, boolean providerRefresh) {
        update(online, versionSupported, visibility, browserSignIn, providerRefresh, disconnectSupported);
    }

    void update(boolean online, boolean versionSupported, boolean visibility, boolean browserSignIn, boolean providerRefresh,
                boolean chatGptDisconnect) {
        if (!dialog.isShowing() || reachable == online && supported == versionSupported
                && visibilitySupported == visibility && chatGptSupported == browserSignIn
                && refreshSupported == providerRefresh && disconnectSupported == chatGptDisconnect) return;
        reachable = online;
        supported = versionSupported;
        visibilitySupported = visibility;
        chatGptSupported = browserSignIn;
        refreshSupported = providerRefresh;
        disconnectSupported = chatGptDisconnect;
        if (saving) saveStatus = saveFailed();
        if (refreshing) saveStatus = refreshFailed();
        if (disconnecting) saveStatus = disconnectFailed();
        saving = refreshing = disconnecting = false;
        onModelKeyBackground();
        dismissChildren();
        load();
    }

    private void load() {
        load(null, false, "", "");
    }

    private void load(Model changedModel, boolean confirmed, String refreshRef, String query) {
        int ticket = ++generation;
        loading = reachable && supported;
        failed = false;
        catalog = null;
        render();
        if (!loading) return;
        reader.read((reply, error) -> {
            if (!dialog.isShowing() || generation != ticket) return;
            loading = false;
            catalog = error == null ? read(reply) : null;
            failed = catalog == null;
            Provider updated = catalog == null ? null : !refreshRef.isEmpty() ? provider(catalog, refreshRef)
                    : changedModel == null ? null : catalog.providers.stream().filter(p -> p.models.stream()
                    .anyMatch(m -> m.visibilityRef.equals(changedModel.visibilityRef))).findFirst().orElse(null);
            if (confirmed && updated != null && updated.models.stream()
                    .anyMatch(m -> m.visibilityRef.equals(changedModel.visibilityRef) && m.shown == changedModel.shown)) {
                saveStatus = saveFailed();
            }
            render();
            if (updated != null) details(updated, query);
        });
    }

    private void render() {
        body.removeAllViews();
        if (!computer.isBlank()) heading(body, computer);
        if (!reachable) line(body, t("Connect to this computer to read its model providers.", "连接这台电脑后可查看模型服务。"));
        else if (!supported) line(body, t("Update Her on this computer to read its model providers.", "请更新这台电脑上的 Her 以查看模型服务。"));
        else if (loading) line(body, t("Reading model provider status…", "正在读取模型服务状态…"));
        else if (failed) line(body, t("Could not read model provider status.", "无法读取模型服务状态。"));
        if (saving) line(body, t("Saving model menu visibility…", "正在保存模型菜单显示设置…"));
        if (refreshing) line(body, t("Refreshing…", "正在刷新…"));
        if (disconnecting) line(body, t("Disconnecting ChatGPT…", "正在断开 ChatGPT…"));
        if (!saveStatus.isEmpty()) line(body, saveStatus);
        if (readingKeyChange != null || keySetup != null && keySetup.submitting()) {
            line(body, keyAction() == HerModelKeySetup.Action.REMOVE
                    ? t("Removing the API key…", "正在移除 API 密钥…") : t("Checking the API key…", "正在验证 API 密钥…"));
        } else if (keySetup != null && keySetup.waitingForOffer()) {
            line(body, keyAction() == HerModelKeySetup.Action.ADD
                    ? t("Checking whether a key can be added…", "正在检查是否可添加密钥…")
                    : t("Checking whether the key can be changed…", "正在检查是否可更改密钥…"));
        } else if (keyConfirmed) {
            line(body, modelReady ? t("Key verified and saved. You can now chat with Her.", "密钥已验证并保存，现在可以和 Her 对话。")
                    : t("Key verified and saved. Waiting for Her’s models to be ready.", "密钥已验证并保存，正在等待 Her 模型就绪。"));
        } else if (!keyStatus.isEmpty()) line(body, keyStatus);
        if (catalog != null) {
            heading(body, t("ChatGPT subscription", "ChatGPT 订阅"));
            line(body, switch (catalog.subscription) {
                case "connected" -> t("Connected", "已连接");
                case "idle", "cancelled" -> t("Not connected", "未连接");
                case "pending" -> t("Sign-in is in progress on this computer", "这台电脑正在登录");
                case "failed" -> t("Sign-in failed on this computer", "这台电脑登录失败");
                case "unsupported" -> t("This Her version does not report subscription status", "此版本的 Her 不提供订阅状态");
                default -> t("Subscription status unavailable", "订阅状态不可用");
            });
            if (canSignIn()) ui.add(body, ui.action(t("Sign in to ChatGPT", "登录 ChatGPT"), false, () -> {
                if (!canSignIn()) return;
                signIn.accept(this::canSignIn);
            }), MATCH, WRAP);
            if (canDisconnect(catalog)) ui.add(body, ui.action(t("Disconnect ChatGPT", "断开 ChatGPT"),
                    false, this::confirmDisconnect), MATCH, WRAP);
            providerGroup(t("Configured", "已配置"), "configured");
            providerGroup(t("Needs setup", "待配置"), "missing");
            providerGroup(t("Status unavailable", "状态不可用"), "unknown");
            if (catalog.providers.isEmpty()) line(body, t("No model providers were reported.", "未报告任何模型服务。"));
            line(body, keyEditing
                    ? t("Manage the API key from the supported service’s page. API usage is billed separately.",
                            "支持的服务可在详情页管理 API 密钥。API 用量单独计费。")
                    : keySupported
                    ? t("Add an API key for a supported service, or use a ChatGPT subscription. API usage is billed separately.",
                            "可为支持的服务添加 API 密钥，或连接 ChatGPT 订阅。API 用量单独计费。")
                    : visibilitySupported
                    ? t("Select a provider to manage its model menu. Provider credentials are managed on the Her computer.",
                            "选择服务可管理它的模型菜单。服务凭据需在运行 Her 的电脑上管理。")
                    : t("Manage provider credentials and model visibility on the Her computer.",
                            "可在运行 Her 的电脑上管理服务凭据和模型菜单。"));
        }
        if (reachable && supported && !loading && !saving && !refreshing && !disconnecting && !keyBusy()) {
            ui.add(body, ui.action(t("Refresh status", "刷新状态"), false, () -> {
                saveStatus = "";
                statusProviderRef = "";
                keyStatus = "";
                load();
            }), MATCH, WRAP);
        }
    }

    private boolean canSignIn() {
        return dialog.isShowing() && reachable && supported && chatGptSupported && signIn != null && !loading
                && !saving && !refreshing && !disconnecting && !keyBusy() && catalog != null && catalog.subscriptionCanSignIn;
    }

    private boolean canDisconnect(Catalog expected) {
        return dialog.isShowing() && reachable && supported && disconnectSupported && disconnect != null
                && !loading && !saving && !refreshing && !disconnecting && !keyBusy() && expected != null && expected == catalog
                && "connected".equals(expected.subscription) && !expected.subscriptionDisconnectRef.isEmpty();
    }

    private void confirmDisconnect() {
        Catalog reviewed = catalog;
        if (!canDisconnect(reviewed) || confirmation != null && confirmation.isShowing()) return;
        AlertDialog review = new AlertDialog.Builder(activity)
                .setTitle(t("Disconnect ChatGPT?", "断开 ChatGPT？"))
                .setMessage(t("Her will stop using this ChatGPT subscription on " + computer
                                + ". Conversations and model providers on other computers will stay as they are.",
                        "Her 将停止在 " + computer + " 上使用此 ChatGPT 订阅。其他电脑上的对话和模型服务不受影响。"))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(t("Disconnect ChatGPT", "断开 ChatGPT"), (dialog, which) -> {
                    if (confirmation == dialog && canDisconnect(reviewed)) disconnect(reviewed.subscriptionDisconnectRef);
                }).create();
        confirmation = review;
        review.setOnDismissListener(ignored -> { if (confirmation == review) confirmation = null; });
        review.show();
    }

    private void disconnect(String ref) {
        int ticket = ++generation;
        disconnecting = true;
        saveStatus = statusProviderRef = "";
        render();
        disconnect.disconnect(ref, (reply, error) -> {
            if (!dialog.isShowing() || generation != ticket) return;
            disconnecting = false;
            if (error == null && reply != null && reply.length() == 3 && ref.equals(reply.opt("disconnectRef"))
                    && Boolean.TRUE.equals(reply.opt("disconnected")) && reply.opt("revocationConfirmed") instanceof Boolean revoked) {
                saveStatus = revoked ? t("ChatGPT disconnected.", "已断开 ChatGPT。")
                        : t("ChatGPT disconnected on this computer. Revocation at ChatGPT could not be confirmed.",
                                "已在此电脑上断开 ChatGPT，但无法确认 ChatGPT 端是否已撤销授权。");
                changed.run();
            } else {
                saveStatus = disconnectFailed();
            }
            load();
        });
    }

    private String disconnectFailed() {
        return t("Could not confirm the disconnect. Check the current subscription status before trying again.",
                "无法确认是否已断开。请先查看当前订阅状态，再重试。");
    }

    private void providerGroup(String title, String group) {
        if (catalog.providers.stream().noneMatch(p -> p.group().equals(group))) return;
        heading(body, title);
        for (Provider p : catalog.providers) {
            if (!p.group().equals(group)) continue;
            ui.add(body, ui.action(p.name, false, () -> details(p)), MATCH, WRAP);
            line(body, credential(p) + " · " + counts(p));
            Catalog reviewed = catalog;
            if (!keyBusy() && canOfferKey(reviewed, p, HerModelKeySetup.Action.ADD)) {
                TextView addKey = ui.action(t("Add API Key", "添加 API 密钥"), false,
                        () -> beginKey(reviewed, p, HerModelKeySetup.Action.ADD));
                addKey.setContentDescription(t("Add API key · ", "添加 API 密钥 · ") + p.name);
                ui.add(body, addKey, MATCH, WRAP);
            }
            if ("failed".equals(p.refresh)) line(body, t("Last catalog refresh failed", "上次更新模型目录失败"));
        }
    }

    private boolean keyBusy() {
        return keyAction() != null;
    }

    private HerModelKeySetup.Action keyAction() {
        return readingKeyChange != null ? readingKeyChange : keySetup == null ? null : keySetup.action();
    }

    private boolean supportsKeyAction(HerModelKeySetup.Action action) {
        return action == HerModelKeySetup.Action.ADD ? keySupported : keyEditing;
    }

    private boolean canOfferKey(Catalog reviewed, Provider provider, HerModelKeySetup.Action action) {
        return dialog.isShowing() && reachable && supported && supportsKeyAction(action) && keyRequest != null && keySetup != null
                && !loading && !saving && !refreshing && !disconnecting && reviewed != null && reviewed == catalog
                && keyProvider(reviewed, provider.keyRef) == provider
                && switch (action) {
                    case ADD -> provider.keyAddable;
                    case REPLACE -> provider.keyReplaceable;
                    case REMOVE -> provider.keyRemovable;
                };
    }

    private void beginKey(Catalog reviewed, Provider provider, HerModelKeySetup.Action action) {
        if (keyBusy() || !canOfferKey(reviewed, provider, action) || !keyRequest.current()) return;
        if (action != HerModelKeySetup.Action.ADD) dismissChildren();
        keyStatus = "";
        keyConfirmed = false;
        int ticket = ++keyGeneration;
        keySetup.open(provider.keyRef, provider.name, action,
                () -> ticket == keyGeneration && canOfferKey(reviewed, provider, action),
                result -> {
                    if (ticket != keyGeneration) return;
                    if (result == HerModelKeySetup.Result.CHANGED) {
                        readingKeyChange = action;
                        render();
                        readKeyChange(ticket, provider.keyRef, action, 0);
                        return;
                    }
                    keyStatus = switch (result) {
                        case REJECTED -> switch (action) {
                            case ADD -> t("The provider rejected this key. It was not saved.", "服务未接受此密钥，因此没有保存。");
                            case REPLACE -> t("The provider rejected the new key. The previous key was kept.",
                                    "服务未接受新密钥，原密钥已保留。");
                            case REMOVE -> keyUnconfirmed();
                        };
                        case STALE -> t("The model service changed. Refresh and start again.", "模型服务状态已变化。请刷新后重试。");
                        case UNSUPPORTED -> action == HerModelKeySetup.Action.ADD
                                ? t("Update Her on this computer to add this key.", "请更新这台电脑上的 Her 后再添加密钥。")
                                : t("Update Her on this computer to change its saved key.", "请更新这台电脑上的 Her 后再更改已保存的密钥。");
                        default -> keyUnconfirmed();
                    };
                    render();
                });
    }

    private boolean mayReadKey(int ticket, HerModelKeySetup.Action action) {
        if (ticket != keyGeneration || readingKeyChange != action) return false;
        if (dialog.isShowing() && reachable && supported && supportsKeyAction(action)
                && keyRequest != null && keyRequest.current()) {
            return true;
        }
        onModelKeyBackground();
        return false;
    }

    private void readKeyChange(int ticket, String keyRef, HerModelKeySetup.Action action, int attempt) {
        if (!mayReadKey(ticket, action)) return;
        reader.read((reply, error) -> {
            if (!mayReadKey(ticket, action)) return;
            Catalog fresh = error == null ? read(reply) : null;
            Provider provider = keyProvider(fresh, keyRef);
            String expected = action == HerModelKeySetup.Action.REMOVE ? "missing" : "stored";
            if (provider != null && expected.equals(provider.credential)) {
                catalog = fresh;
                readingKeyChange = null;
                keyConfirmed = action == HerModelKeySetup.Action.ADD;
                keyStatus = switch (action) {
                    case ADD -> "";
                    case REPLACE -> t("API key replaced.", "API 密钥已更换。");
                    case REMOVE -> t("API key removed.", "API 密钥已移除。");
                };
                render();
                changed.run();
            } else if (attempt < 2) {
                handler.postDelayed(() -> readKeyChange(ticket, keyRef, action, attempt + 1), attempt == 0 ? 350 : 1_000);
            } else {
                if (fresh != null) catalog = fresh;
                readingKeyChange = null;
                keyStatus = keyUnconfirmed();
                render();
            }
        });
    }

    private static Provider keyProvider(Catalog catalog, String ref) {
        if (catalog == null || !HerModelKeySetup.validRef(ref)) return null;
        Provider match = null;
        for (Provider row : catalog.providers) if (ref.equals(row.keyRef)) {
            if (match != null) return null;
            match = row;
        }
        return match;
    }

    private String keyUnconfirmed() {
        return t("Could not verify the key change. Refresh to check the current model service status.",
                "无法确认密钥更改。请刷新以查看当前模型服务状态。");
    }

    private void details(Provider p) {
        details(p, "");
    }

    private void details(Provider p, String query) {
        // Android can remove the old window just before its OnDismiss callback runs.
        if (detail != null && !detail.isShowing()) dismissChildren();
        if (detail != null || saving || refreshing || disconnecting || keyBusy()
                || !dialog.isShowing() || catalog == null || !catalog.providers.contains(p)) return;
        ListView list = new ListView(activity);
        list.setMinimumHeight(ui.dp(170));
        LinearLayout header = ui.column();
        ui.pad(header, 24, 8, 24, 8);
        line(header, credential(p) + " · " + counts(p));
        if ("refreshing".equals(p.refresh)) line(header, t("Catalog refresh in progress", "正在更新模型目录"));
        if ("failed".equals(p.refresh)) line(header, t("Last catalog refresh failed", "上次更新模型目录失败"));
        if (p.fetchedAt > 0) {
            line(header, t("Last updated: ", "最近更新：")
                    + DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(new Date(p.fetchedAt)));
        }
        heading(header, t("Model availability", "模型可用性"));
        if (!saveStatus.isEmpty() && (statusProviderRef.isEmpty() || statusProviderRef.equals(p.refreshRef))) {
            line(header, saveStatus);
        }
        if (p.models.isEmpty()) line(header, t("No models were reported for this provider.", "此服务未报告任何模型。"));
        if (p.modelsOmitted) line(header, t("The list from this provider is incomplete.", "此服务的模型列表不完整。"));
        list.addHeaderView(header, null, false);
        ArrayAdapter<Model> adapter = new ArrayAdapter<Model>(activity, android.R.layout.simple_list_item_1, new ArrayList<>()) {
            @Override public boolean areAllItemsEnabled() { return false; }
            @Override public boolean isEnabled(int position) {
                Model model = getItem(position);
                return model != null && canChange(model);
            }
            @Override public View getView(int position, View reuse, ViewGroup parent) {
                TextView row = (TextView) super.getView(position, reuse, parent);
                row.setText(modelRow(getItem(position)));
                return row;
            }
        };
        list.setAdapter(adapter);
        LinearLayout panel = ui.column();
        panel.setFocusableInTouchMode(true);
        SearchView search = new SearchView(activity);
        search.setIconifiedByDefault(false);
        search.setQueryHint(t("Search Models", "搜索模型"));
        search.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        TextView empty = ui.text(t("No matching models.", "没有匹配的模型。"), 14, MUTED, false);
        ui.pad(empty, 24, 4, 24, 4);
        Consumer<String> filter = phrase -> {
            String word = phrase.trim().toLowerCase(Locale.ROOT);
            List<Model> matches = new ArrayList<>();
            for (Model model : p.models)
                if (word.isEmpty() || model.name.toLowerCase(Locale.ROOT).contains(word)) matches.add(model);
            adapter.setNotifyOnChange(false);
            adapter.clear();
            adapter.addAll(matches);
            adapter.notifyDataSetChanged();
            empty.setVisibility(matches.isEmpty() && !p.models.isEmpty() ? View.VISIBLE : View.GONE);
        };
        search.setOnQueryTextListener(new SearchView.OnQueryTextListener() {
            @Override public boolean onQueryTextChange(String value) {
                filter.accept(value);
                return true;
            }
            @Override public boolean onQueryTextSubmit(String value) {
                search.clearFocus();
                return true;
            }
        });
        search.setQuery(query, false);
        filter.accept(query);
        if (!p.models.isEmpty()) ui.add(panel, search, MATCH, WRAP);
        ui.add(panel, empty, MATCH, WRAP);
        boolean refreshable = canRefresh(p);
        TextView refreshButton = refreshable || refreshSupported && !p.refreshRef.isEmpty() && "refreshing".equals(p.refresh)
                ? ui.action(refreshable ? t("Refresh the List", "刷新列表") : t("Refreshing…", "正在刷新…"), false, null)
                : null;
        if (refreshButton != null) {
            refreshButton.setEnabled(refreshable);
            ui.add(panel, refreshButton, MATCH, WRAP);
        }
        Catalog reviewed = catalog;
        if (canOfferKey(reviewed, p, HerModelKeySetup.Action.REPLACE)) {
            ui.add(panel, ui.action(t("Replace API Key", "更换 API 密钥"), false,
                    () -> beginKey(reviewed, p, HerModelKeySetup.Action.REPLACE)), MATCH, WRAP);
        }
        if (canOfferKey(reviewed, p, HerModelKeySetup.Action.REMOVE)) {
            TextView remove = ui.action(t("Remove API Key", "移除 API 密钥"), false,
                    () -> beginKey(reviewed, p, HerModelKeySetup.Action.REMOVE));
            remove.setTextColor(ui.color(HermeshUi.RED));
            ui.add(panel, remove, MATCH, WRAP);
        }
        ui.add(panel, list, MATCH, WRAP);
        detail = new AlertDialog.Builder(activity).setTitle(p.name).setView(panel)
                .setPositiveButton(t("Done", "完成"), null).create();
        AlertDialog shown = detail;
        if (refreshButton != null) refreshButton.setOnClickListener(ignored -> checkProvider(p, search, refreshButton, shown));
        shown.setOnDismissListener(ignored -> {
            if (detail != shown) return;
            if (confirmation != null) confirmation.dismiss();
            confirmation = null;
            detail = null;
        });
        list.setOnItemClickListener((parent, child, position, id) -> {
            int index = position - list.getHeaderViewsCount();
            if (index >= 0 && index < adapter.getCount())
                confirm(adapter.getItem(index), shown, search.getQuery().toString());
        });
        shown.show();
        panel.requestFocus();
    }

    private String modelRow(Model model) {
        String state = model.available ? t("Available", "可用") : t("Unavailable", "不可用");
        state += model.shown ? t(" · Shown in menu", " · 在模型菜单中显示") : t(" · Hidden from menu", " · 已从菜单隐藏");
        if (model.currentDefault) state += t(" · Environment default", " · 环境默认");
        if (model.deprecated) state += t(" · Retired", " · 已退役");
        return model.name + "\n" + state + (canChange(model)
                ? "\n" + (model.shown ? t("Hide in model menu", "从模型菜单隐藏")
                        : t("Show in model menu", "在模型菜单中显示")) : "");
    }

    private boolean canChange(Model model) {
        return reachable && supported && visibilitySupported && !saving && !refreshing && !keyBusy()
                && !model.visibilityRef.isEmpty();
    }

    private void confirm(Model model, AlertDialog parent, String query) {
        if (detail != parent || confirmation != null || !canChange(model)) return;
        int offered = generation;
        boolean desired = !model.shown;
        AlertDialog prompt = new AlertDialog.Builder(activity)
                .setTitle(desired ? t("Show this model?", "显示此模型？") : t("Hide this model?", "隐藏此模型？"))
                .setMessage(model.name + (computer.isBlank() ? "" : " · " + computer) + "\n\n" + t(
                        "This changes Her’s model menu on this computer and can affect automatic model choices for new conversations. It does not change the model in the current conversation.",
                        "这会更改此电脑上的 Her 模型菜单，并可能影响新对话的自动模型选择。当前对话的模型不会更改。"))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(desired ? t("Show in model menu", "在模型菜单中显示")
                        : t("Hide in model menu", "从模型菜单隐藏"), (d, which) -> {
                    if (confirmation == d && detail == parent && generation == offered && canChange(model)) {
                        save(model, desired, query);
                    }
                }).create();
        confirmation = prompt;
        prompt.setOnDismissListener(ignored -> { if (confirmation == prompt) confirmation = null; });
        prompt.show();
    }

    private void save(Model model, boolean desired, String query) {
        int ticket = ++generation;
        saving = true;
        catalog = null;
        saveStatus = "";
        statusProviderRef = "";
        dismissChildren();
        render();
        writer.set(model.visibilityRef, model.shown, desired, (reply, error) -> {
            boolean confirmed = error == null && reply != null && reply.length() == 2
                    && model.visibilityRef.equals(reply.opt("visibilityRef"))
                    && reply.opt("shown") instanceof Boolean actual && actual == desired;
            if (confirmed) changed.run();
            if (!dialog.isShowing() || generation != ticket) return;
            saving = false;
            saveStatus = confirmed ? t("Model menu visibility saved.", "已保存模型菜单显示设置。") : saveFailed();
            load(model, confirmed, "", query);
        });
    }

    private boolean canRefresh(Provider expected) {
        return reachable && supported && refreshSupported && refresher != null && !saving && !refreshing && !loading && !keyBusy()
                && catalog != null && provider(catalog, expected.refreshRef) == expected && !"refreshing".equals(expected.refresh);
    }

    private void checkProvider(Provider selected, SearchView search, TextView button, AlertDialog expected) {
        if (expected == null || detail != expected || !expected.isShowing() || confirmation != null || !canRefresh(selected)) return;
        int ticket = ++generation;
        refreshing = true;
        saveStatus = "";
        statusProviderRef = selected.refreshRef;
        button.setEnabled(false);
        button.setText(t("Refreshing…", "正在刷新…"));
        render();
        refresher.check(selected.refreshRef, (reply, error) -> {
            if (generation != ticket || !dialog.isShowing()) return;
            refreshing = false;
            boolean reopen = detail == expected && expected.isShowing();
            String result = error == null ? refreshResult(reply, selected.refreshRef) : "";
            saveStatus = switch (result) {
                case "known" -> t("Model catalog checked.", "已核验模型目录。");
                case "failed" -> t("The provider could not refresh its model catalog.", "服务未能刷新模型目录。");
                case "refreshing" -> t("The model catalog is still refreshing on this computer.", "此电脑仍在刷新模型目录。");
                default -> refreshFailed();
            };
            if ("known".equals(result)) changed.run();
            if (reopen) dismissChildren();
            load(null, false, reopen ? selected.refreshRef : "", search.getQuery().toString());
        });
    }

    private String refreshFailed() {
        return t("Could not confirm the model catalog check.", "无法确认模型目录核验结果。");
    }

    private static String refreshResult(JSONObject reply, String ref) {
        if (reply == null || !ref.equals(reply.opt("refreshRef")) || !(reply.opt("refresh") instanceof String status)) return "";
        if (reply.has("fetchedAt")) {
            Object stamp = reply.opt("fetchedAt");
            if (reply.length() != 3 || !(stamp instanceof Long || stamp instanceof Integer)
                    || ((Number) stamp).longValue() <= 0) return "";
        } else if (reply.length() != 2) return "";
        return status;
    }

    private static Provider provider(Catalog catalog, String ref) {
        if (ref.isEmpty()) return null;
        Provider match = null;
        for (Provider row : catalog.providers) if (ref.equals(row.refreshRef)) {
            if (match != null) return null;
            match = row;
        }
        return match;
    }

    private String saveFailed() {
        return t("Could not confirm the change. Check the current model menu status before trying again.",
                "无法确认更改。重试前请检查当前模型菜单状态。");
    }

    private String credential(Provider p) {
        String source = switch (p.credential) {
            case "stored" -> t("Credential store", "凭据存储");
            case "env" -> t("Environment variable", "环境变量");
            case "config" -> t("Configuration file", "配置文件");
            case "connection" -> t("Connected account", "已连接账号");
            case "command" -> t("Provided by the computer", "由电脑提供");
            case "not_required" -> t("No credential required", "无需凭据");
            case "missing" -> t("No credential available", "缺少凭据");
            default -> t("Credential status unavailable", "凭据状态不可用");
        };
        return switch (p.kind) {
            case "plan" -> t("Token Plan", "Token 套餐") + " · " + source;
            case "custom" -> t("Custom service", "自定义服务") + " · " + source;
            default -> source;
        };
    }

    private String counts(Provider p) {
        return t(p.shown + " of " + p.total + " models shown", "菜单显示 " + p.shown + " / " + p.total + " 个模型");
    }

    private String t(String en, String zh) { return ui.t(en, zh); }

    private void heading(LinearLayout target, String text) {
        ui.space(target, 8);
        ui.add(target, ui.title(text, 16), MATCH, WRAP);
    }

    private void line(LinearLayout target, String text) {
        ui.add(target, ui.text(text, 14, MUTED, false), MATCH, WRAP);
        ui.space(target, 6);
    }

    record Model(String name, boolean available, boolean shown, boolean currentDefault, boolean deprecated,
                 String visibilityRef) {}
    record Provider(String name, String credential, String kind, int total, int shown, String refresh,
                    long fetchedAt, boolean modelsOmitted, List<Model> models, String refreshRef, String keyRef,
                    boolean keyAddable, boolean keyReplaceable, boolean keyRemovable) {
        String group() {
            return switch (credential) {
                case "missing", "unknown" -> credential;
                default -> "configured";
            };
        }
    }
    record Catalog(String subscription, List<Provider> providers, boolean subscriptionCanSignIn, String subscriptionDisconnectRef) {}

    static Catalog read(JSONObject data) {
        if (data == null) return null;
        JSONArray providers = data.optJSONArray("providers");
        if (providers == null) return null;
        List<Provider> rows = new ArrayList<>();
        for (int i = 0; i < providers.length(); i++) {
            JSONObject row = providers.optJSONObject(i);
            if (row == null || row.optString("name").isBlank()) continue;
            JSONArray models = row.optJSONArray("models");
            List<Model> listed = new ArrayList<>();
            for (int j = 0; models != null && j < models.length(); j++) {
                JSONObject model = models.optJSONObject(j);
                if (model == null || model.optString("name").isBlank()) continue;
                boolean available = model.optBoolean("available"), preferred = model.optBoolean("default"),
                        retired = model.optBoolean("deprecated");
                String ref = model.optString("visibilityRef");
                if (Boolean.TRUE != model.opt("available") || !(model.opt("shown") instanceof Boolean)
                        || preferred || retired || !ref.matches("[0-9a-f]{64}")) ref = "";
                listed.add(new Model(model.optString("name"), available, model.optBoolean("shown"), preferred, retired, ref));
            }
            String credential = row.optString("credential", "unknown"), kind = row.optString("kind");
            String keyRef = "api".equals(kind) && row.opt("keyRef") instanceof String ref
                    && HerModelKeySetup.validRef(ref) ? ref : "";
            boolean keyAddable = !keyRef.isEmpty() && "missing".equals(credential) && Boolean.TRUE.equals(row.opt("keyAddable"));
            boolean storedKey = !keyRef.isEmpty() && "stored".equals(credential);
            rows.add(new Provider(row.optString("name"), credential,
                    kind, row.optInt("total"), row.optInt("shown"), row.optString("refresh"),
                    row.optLong("fetchedAt"), row.optBoolean("modelsOmitted"), List.copyOf(listed),
                    row.opt("refreshRef") instanceof String ref && ref.matches("[0-9a-f]{64}") ? ref : "", keyRef, keyAddable,
                    storedKey && Boolean.TRUE.equals(row.opt("keyReplaceable")),
                    storedKey && Boolean.TRUE.equals(row.opt("keyRemovable"))));
        }
        String disconnectRef = data.optString("subscriptionDisconnectRef");
        return new Catalog(data.optString("subscription"), List.copyOf(rows), Boolean.TRUE.equals(data.opt("subscriptionCanSignIn")),
                disconnectRef.matches("[0-9a-f]{64}") ? disconnectRef : "");
    }
}
