package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inspector.WindowInspector;
import android.widget.EditText;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static ai.hermesh.android.HerService.fields;

final class HerWebSearchTests {
    static void run(Instrumentation instrumentation, Activity activity) {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            try { check(activity); }
            catch (Throwable error) { failure.set(error); }
        });
        if (failure.get() != null) throw new AssertionError("Her web search controls", failure.get());
        verifyKeys(instrumentation, activity);
    }

    private record Review(String source, String action, HerService.SettingsResult result) {}
    private record Update(HerWebSearch.KeyOffer offer, byte[] key, byte[] request, HerService.SettingsResult result) {}

    private static void verifyKeys(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        String token = String.join("", Collections.nCopies(32, "ab")), name = "Brave";
        String add = ui.t("Add Key", "添加密钥") + " · " + name;
        String replace = ui.t("Replace Key", "替换密钥") + " · " + name;
        String remove = ui.t("Remove Key", "移除密钥") + " · " + name;
        String save = ui.t("Save and Test", "保存并测试");
        String saved = ui.t("Key tested and saved.", "密钥已测试并保存。");
        String removed = ui.t("Key removed.", "密钥已移除。");
        HerWebSearch.Access supported = new HerWebSearch.Access(true, true, true, true, true);
        HerWebSearch.Access legacy = new HerWebSearch.Access(true, true, true, true);
        HerService.ModelProviderScope scope = new HerService.ModelProviderScope("owner", "device", "machine", 3, 4);
        List<HerService.SettingsResult> reads = new ArrayList<>();
        List<Review> offers = new ArrayList<>();
        List<Update> updates = new ArrayList<>();
        AtomicReference<View> root = new AtomicReference<>();
        AtomicReference<HerWebSearch> panelRef = new AtomicReference<>();
        test.runOnMainSync(() -> panelRef.set(new HerWebSearch(activity, ui, "Fixture computer", legacy,
                (operation, params, result) -> {
                    require(operation == HerWebSearch.Operation.STATUS && params == null, "Key actions must use their dedicated methods");
                    reads.add(result);
                }, new HerWebSearch.Keys() {
                    @Override public void offer(String source, String action, HerService.SettingsResult result) {
                        offers.add(new Review(source, action, result));
                    }
                    @Override public void update(HerWebSearch.KeyOffer offer, byte[] key, HerService.SettingsResult result) {
                        updates.add(new Update(offer, key, HerService.webSearchKeyRequest(scope, "en-US", offer, key), result));
                    }
                })));
        HerWebSearch panel = panelRef.get();
        byte[] sample = "fixture-key-only".getBytes(StandardCharsets.UTF_8);
        try {
            test.runOnMainSync(() -> {
                root.set(panel.show().getWindow().getDecorView());
                status(reads, "none");
                require(find(root.get(), add) == null, "Do not offer mutations on a legacy computer.");
                panel.update(supported);
                status(reads, "none");
                require(find(root.get(), add) != null && find(root.get(), replace) == null && find(root.get(), remove) == null
                                && find(root.get(), ui.t("Remove Key", "移除密钥") + " · Environment") == null
                                && find(root.get(), ui.t("Add Key", "添加密钥") + " · Account") == null,
                        "Only the exact eligible missing-key provider offers Add.");
                click(root.get(), add);
                offer(offers, "add", token);
                EditText editor = editor(ui);
                require(editor != null && (editor.getInputType() & InputType.TYPE_MASK_VARIATION)
                                == InputType.TYPE_TEXT_VARIATION_PASSWORD && !editor.isSaveEnabled()
                                && editor.getImportantForAutofill() == View.IMPORTANT_FOR_AUTOFILL_NO
                                && editor.getImportantForContentCapture() == View.IMPORTANT_FOR_CONTENT_CAPTURE_NO
                                && editor.getRootView().getLayoutParams() instanceof WindowManager.LayoutParams window
                                && (window.flags & WindowManager.LayoutParams.FLAG_SECURE) != 0,
                        "The key sheet must mask the entry and block screenshots, saved state and autofill.");
                editor.setText("fixture-key-only");
                require(!editor.onTextContextMenuItem(android.R.id.copy) && updates.isEmpty(),
                        "The editor cannot copy the value or submit without confirmation.");
                click(null, activity.getString(android.R.string.cancel));
            });
            test.waitForIdleSync();
            test.runOnMainSync(() -> {
                require(updates.isEmpty() && editor(ui) == null && find(root.get(), add) != null, "Cancel leaves the key unchanged.");
                click(root.get(), add);
                offer(offers, "add", token);
                EditText editor = editor(ui);
                editor.setText("invalid key");
                click(null, save);
                require(updates.isEmpty() && editor(ui) == editor, "Do not send an invalid key.");
                editor.setText("fixture-key-only");
                View accept = find(null, save);
                require(accept != null && accept.performClick(), "Save and test the entered key.");
                accept.performClick();
                require(updates.size() == 1 && editor.getText().length() == 0, "Confirm once and clear the input.");
                Update addKey = updates.remove(0);
                require("brave".equals(addKey.offer.source()) && "add".equals(addKey.offer.action())
                                && Arrays.equals(addKey.key, new byte[sample.length]), "Pass a one-shot secret buffer and clear it.");
                verifyEnvelope(addKey.request, sample, "add", token);
                addKey.result.complete(fields("source", "brave", "action", "add", "updated", true), null);
                require(find(root.get(), saved) == null && find(root.get(), replace) == null,
                        "An update receipt does not replace the current host readback.");
                status(reads, "saved");
                require(find(root.get(), saved) != null && find(root.get(), replace) != null && find(root.get(), remove) != null,
                        "Show verified saved state and replace/remove actions.");
                click(root.get(), replace);
                offer(offers, "replace", token);
                EditText staleEditor = editor(ui);
                staleEditor.setText("fixture-key-only");
                View obsolete = find(null, save);
                panel.update(legacy);
                status(reads, "saved");
                obsolete.performClick();
                require(updates.isEmpty() && staleEditor.getText().length() == 0,
                        "A capability change clears the old editor and prevents writes.");
                panel.update(supported);
                status(reads, "saved");
                click(root.get(), replace);
                offer(offers, "replace", token);
                editor(ui).setText("fixture-key-only");
                click(null, save);
                Update replacement = updates.remove(0);
                verifyEnvelope(replacement.request, sample, "replace", token);
                replacement.result.complete(fields("source", "brave", "action", "replace", "updated", false), null);
                status(reads, "saved");
                require(find(root.get(), ui.t("The service did not accept this key. It was not saved.", "服务未接受此密钥，因此没有保存。")) != null
                                && find(root.get(), replace) != null, "Rejected replacement keeps the existing saved key.");
                click(root.get(), remove);
                offer(offers, "remove", token);
                require(updates.isEmpty() && find(null, ui.t("Remove the Brave key?", "移除 Brave 密钥？")) != null
                                && find(null, ui.t("The key is deleted from this computer’s credential store. Searches will skip this service.",
                                    "这台电脑的凭据存储将删除此密钥。搜索会跳过此服务。")) != null,
                        "Removal confirmation names the provider and explains the impact.");
                click(null, ui.t("Remove", "移除"));
                Update deletion = updates.remove(0);
                require(deletion.key == null, "Removal never sends a credential.");
                verifyEnvelope(deletion.request, null, "remove", token);
                deletion.result.complete(fields("source", "brave", "action", "remove", "updated", true), null);
                require(find(root.get(), removed) == null, "No optimistic removal.");
                status(reads, "none");
                require(find(root.get(), removed) != null && find(root.get(), add) != null && find(root.get(), remove) == null,
                        "The refreshed host state is authoritative after removal.");
            });
        } finally {
            test.runOnMainSync(panel::dismiss);
        }
    }

    private static void offer(List<Review> offers, String action, String token) {
        require(offers.size() == 1, "Expected one exact source offer.");
        Review review = offers.remove(0);
        require("brave".equals(review.source) && action.equals(review.action), "Wrong source or key action.");
        review.result.complete(fields("source", "brave", "action", action, "token", token), null);
    }

    private static void status(List<HerService.SettingsResult> reads, String state) {
        require(reads.size() == 1, "Expected dedicated host status readback.");
        reads.remove(0).complete(fields("enabled", true, "current", "", "sources", new JSONArray()
                .put(fields("id", "brave", "name", "Brave", "configured", "saved".equals(state), "needs", "key",
                        "keyState", state, "keyEditable", true))
                .put(fields("id", "tavily", "name", "Environment", "configured", true, "needs", "key",
                        "keyState", "env", "keyEditable", true))
                .put(fields("id", "deepseek", "name", "Account", "configured", false, "needs", "account",
                        "keyState", "account", "keyEditable", true))), null);
    }

    private static void verifyEnvelope(byte[] request, byte[] sample, String action, String token) {
        require(request != null, "Credited scope could not build an envelope.");
        try {
            int split = 0;
            while (split < request.length && request[split] != '\n') split++;
            JSONObject header = new JSONObject(new String(request, 0, split, StandardCharsets.UTF_8));
            require(header.length() == 7 && "owner".equals(header.opt("owner")) && "device".equals(header.opt("device"))
                            && "machine".equals(header.opt("machine")) && "en-US".equals(header.opt("locale"))
                            && "brave".equals(header.opt("source")) && action.equals(header.opt("action")) && token.equals(header.opt("token")),
                    "The byte request contains only the exact selected source and workspace metadata.");
            require(sample == null ? split == request.length : split < request.length
                    && Arrays.equals(sample, Arrays.copyOfRange(request, split + 1, request.length)),
                    "Only add and replace carry a raw credential suffix.");
        } catch (Exception error) {
            throw new AssertionError("Malformed key request", error);
        } finally {
            HerConnectorToken.clear(request);
        }
    }

    private static EditText editor(HermeshUi ui) {
        View found = find(null, ui.t("API Key", "API 密钥"));
        return found instanceof EditText edit ? edit : null;
    }

    private static void check(Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        JSONObject alpha = fields("id", "exa", "name", "Alpha", "enabled", true, "configured", true);
        JSONObject beta = fields("id", "brave", "name", "Beta", "enabled", true, "configured", false, "needs", "key");
        HerWebSearch.Access online = new HerWebSearch.Access(true, true, true, true);
        AtomicReference<HerService.SettingsResult> pending = new AtomicReference<>();
        boolean[] enabled = {false};
        JSONArray[] sources = {new JSONArray().put(alpha).put(beta)};
        int[] reads = {0};
        HerWebSearch panel = new HerWebSearch(activity, ui, "Fixture computer", online, (operation, params, result) -> {
            switch (operation) {
                case STATUS -> reads[0]++;
                case ENABLE -> enabled[0] = params.optBoolean("enabled");
                case PROVIDER -> {
                    require("exa".equals(params.optString("source")) && !params.optBoolean("enabled"), "wrong service change");
                    sources[0] = new JSONArray()
                            .put(fields("id", "exa", "name", "Alpha", "enabled", false, "configured", true)).put(beta);
                }
                case MOVE -> {
                    require("brave".equals(params.optString("source")) && "up".equals(params.optString("direction")),
                            "wrong service reorder");
                    sources[0] = new JSONArray().put(beta).put(sources[0].optJSONObject(0));
                }
                case TEST -> {
                    require("exa".equals(params.optString("source")), "wrong test provider");
                    pending.set(result);
                    return;
                }
            }
            result.complete(fields("enabled", enabled[0], "current", "", "sources", sources[0]), null);
        });
        View root = panel.show().getWindow().getDecorView();
        try {
            require(find(root, ui.t("Search queries are sent to the services below.", "搜索词将发送给下方的服务。")) != null,
                    "search disclosure missing");
            Switch global = (Switch) find(root, ui.t("Let the model search the web", "允许模型搜索网页"));
            require(global != null && !global.isChecked() && !find(root, "Alpha").isEnabled(), "initial state did not read back");
            global.performClick();
            require(enabled[0] && ((Switch) find(root, ui.t("Let the model search the web", "允许模型搜索网页"))).isChecked(),
                    "web search did not enable and read back");
            require(!find(root, "Beta").isEnabled(), "a provider missing a key should not be enabled here");
            find(root, "Alpha").performClick();
            require(!((Switch) find(root, "Alpha")).isChecked(), "provider switch did not read back");
            click(root, ui.t("Reorder", "排序"));
            click(root, ui.t("Move up: ", "上移：") + "Beta");
            require(find(root, ui.t("Move up: ", "上移：") + "Beta") == null, "reordered service still has an upper row");
            click(root, ui.t("Done reordering", "完成排序"));
            click(root, ui.t("Test ", "测试 ") + "Alpha");
            panel.update(new HerWebSearch.Access(false, true, true, true));
            pending.get().complete(fields("ok", true, "count", 4), null);
            require(find(root, ui.t("Test results: ", "测试结果数：") + "4") == null && find(root, "Alpha") == null,
                    "result leaked after the computer disconnected");
            panel.update(online);
            click(root, ui.t("Test ", "测试 ") + "Alpha");
            pending.get().complete(fields("ok", true, "count", 4), null);
            require(find(root, ui.t("Test results: ", "测试结果数：") + "4") != null && reads[0] == 2,
                    "active test result or reconnect read missing");
        } finally {
            panel.dismiss();
        }
    }

    private static void click(View root, String label) {
        View target = find(root, label);
        require(target != null && target.performClick(), "missing action: " + label);
    }

    private static View find(View root, String label) {
        if (root == null) {
            List<View> windows = WindowInspector.getGlobalWindowViews();
            for (int i = windows.size() - 1; i >= 0; i--) {
                View child = find(windows.get(i), label);
                if (child != null) return child;
            }
            return null;
        }
        if (root instanceof TextView text && (label.contentEquals(text.getText())
                || text.getContentDescription() != null && label.contentEquals(text.getContentDescription())
                || text.getHint() != null && label.contentEquals(text.getHint()))) return root;
        if (root instanceof ViewGroup group)
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = find(group.getChildAt(i), label);
                if (child != null) return child;
            }
        return null;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
