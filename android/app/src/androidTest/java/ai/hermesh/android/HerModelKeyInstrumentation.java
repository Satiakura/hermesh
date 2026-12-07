package ai.hermesh.android;

import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inspector.WindowInspector;
import android.widget.EditText;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Operates the real Android model setup dialogs without using a real provider or credential store. */
final class HerModelKeyInstrumentation {
    private static final String PROVIDER = "DeepSeek fixture";
    private static final String SECRET = "fixture-model-key_!.42";
    private static final String REF = "a".repeat(64), OTHER_REF = "b".repeat(64), TOKEN = "c".repeat(64);
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String DEVICE = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String FIRST = "m_cccccccccccccccccccccccc", SECOND = "m_dddddddddddddddddddddddd";

    private record Review(String ref, HerService.SettingsResult result) {}
    private record Write(HerModelKeySetup.Offer offer, byte[] key, HerService.SettingsResult result) {}

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        String heading = ui.t("Model providers", "模型服务");
        String add = ui.t("Add API Key", "添加 API 密钥");
        String enter = ui.t("Enter an API Key", "输入 API 密钥");
        String rejected = ui.t("The provider rejected this key. It was not saved.", "服务未接受此密钥，因此没有保存。");
        String waiting = ui.t("Key verified and saved. Waiting for Her’s models to be ready.", "密钥已验证并保存，正在等待 Her 模型就绪。");
        String ready = ui.t("Key verified and saved. You can now chat with Her.", "密钥已验证并保存，现在可以和 Her 对话。");
        Fixture[] old = {null}, selected = {null};
        try {
            onMain(test, () -> {
                old[0] = new Fixture(activity, ui, FIRST, "First fixture computer", REF, false);
                old[0].catalogReply(false);
            });
            View providerList = await(test, () -> window(heading), "the real model provider panel");
            onMain(test, () -> {
                require(action(providerList, add) == null && old[0].reviews.isEmpty(),
                        "An older computer must not offer credential setup even when its list reports an eligible row.");
                old[0].panel.updateModelKeyState(true, false);
                old[0].supplyPendingCatalog(false);
            });

            offer(test, old[0], heading, add, REF);
            onMain(test, () -> old[0].replyToReview(REF));
            View cancelled = await(test, () -> window(enter), "the masked model key entry");
            EditText cancelledEditor = onMainValue(test, () -> editor(cancelled));
            onMain(test, () -> {
                require(cancelledEditor != null && (cancelledEditor.getInputType() & InputType.TYPE_MASK_VARIATION)
                                == InputType.TYPE_TEXT_VARIATION_PASSWORD && !cancelledEditor.isSaveEnabled()
                                && cancelledEditor.getImportantForAutofill() == View.IMPORTANT_FOR_AUTOFILL_NO
                                && cancelledEditor.getImportantForContentCapture() == View.IMPORTANT_FOR_CONTENT_CAPTURE_NO
                                && cancelled.getLayoutParams() instanceof WindowManager.LayoutParams params
                                && (params.flags & WindowManager.LayoutParams.FLAG_SECURE) != 0,
                        "Credential input must be masked and excluded from screenshots, saved state, autofill, and capture.");
                cancelledEditor.setText(SECRET);
                require(!cancelledEditor.onTextContextMenuItem(android.R.id.copy) && !visibleOutsideEditor(cancelledEditor),
                        "The synthetic credential must not appear outside its secure editor or be copyable.");
                click(cancelled.findViewById(android.R.id.button2), "Cancel a model key before saving");
            });
            awaitAbsent(test, enter);
            onMain(test, () -> require(old[0].writes.isEmpty() && cancelledEditor.getText().length() == 0,
                    "Cancelling clears the editor and sends no credential."));

            offer(test, old[0], heading, add, REF);
            onMain(test, () -> old[0].replyToReview(REF));
            View background = await(test, () -> window(enter), "the model key entry before backgrounding");
            onMain(test, () -> {
                EditText value = editor(background);
                View save = background.findViewById(android.R.id.button1);
                value.setText(SECRET);
                old[0].panel.onModelKeyBackground();
                if (save != null) save.performClick();
                require(value.getText().length() == 0 && old[0].writes.isEmpty(),
                        "Backgrounding clears the entered key and invalidates a stale Save button.");
            });
            awaitAbsent(test, enter);

            offer(test, old[0], heading, add, REF);
            onMain(test, () -> {
                // Same display name on a different computer has a different scoped reference.
                old[0].current = false;
                old[0].panel.dismiss();
                selected[0] = new Fixture(activity, ui, SECOND, "Second fixture computer", OTHER_REF, true);
                selected[0].catalogReply(false);
                old[0].replyToReview(REF);
                require(old[0].writes.isEmpty(), "A review from the previous computer cannot submit a credential.");
            });
            awaitAbsent(test, enter);

            offer(test, selected[0], heading, add, OTHER_REF);
            onMain(test, () -> selected[0].replyToReview(OTHER_REF));
            View bad = await(test, () -> window(enter), "the selected provider’s password field");
            onMain(test, () -> {
                submit(selected[0], bad);
                selected[0].writes.get(0).result.complete(null, "permission_denied");
            });
            await(test, () -> showing(rejected), "the classified rejection");
            onMain(test, () -> {
                require(!showing(ready) && !showing(waiting) && selected[0].changes == 0
                                && !visibleOutsideEditor(null),
                        "A refused credential is not reported saved, applied to chat, or rendered.");
                selected[0].supplyPendingCatalog(false);
            });

            offer(test, selected[0], heading, add, OTHER_REF);
            onMain(test, () -> selected[0].replyToReview(OTHER_REF));
            View good = await(test, () -> window(enter), "a fresh review after provider rejection");
            onMain(test, () -> {
                submit(selected[0], good);
                selected[0].writes.get(1).result.complete(
                        fields("keyRef", OTHER_REF, "added", true, "verified", true, "verification", "verified", "modelCount", 1),
                        null);
                require(!showing(waiting) && !showing(ready), "The write receipt alone cannot confirm a saved key.");
            });
            await(test, () -> !selected[0].reads.isEmpty(), "the fresh models catalog request");
            onMain(test, () -> {
                selected[0].catalogReply(true, REF);
                require(selected[0].changes == 0 && !showing(waiting) && !showing(ready),
                        "A same-name stored provider with the previous machine’s reference cannot confirm readback.");
            });
            await(test, () -> !selected[0].reads.isEmpty(), "the retry after a mismatched catalog");
            onMain(test, () -> selected[0].catalogReply(true));
            await(test, () -> showing(waiting), "exact provider readback while Her is still unready");
            onMain(test, () -> {
                require(!showing(ready) && !visibleOutsideEditor(null),
                        "Stored credential state must not claim chat can start before the selected computer reports ready.");
                selected[0].panel.updateModelKeyState(true, true);
            });
            await(test, () -> showing(ready), "the same computer becomes ready for chat");
            onMain(test, () -> require(action(window(heading), add) == null && selected[0].changes == 1 && selected[0].writes.size() == 2
                            && old[0].writes.isEmpty() && !visibleOutsideEditor(null),
                    "The confirmed stored provider no longer offers first-time setup; no credential is shown."));
        } finally {
            onMain(test, () -> {
                if (old[0] != null) old[0].panel.dismiss();
                if (selected[0] != null) selected[0].panel.dismiss();
            });
        }
        verifyChatReadiness(test, activity, ui);
    }

    private static void verifyChatReadiness(Instrumentation test, Activity activity, HermeshUi ui) {
        String setup = ui.t("Set up a model", "配置 Her 模型");
        String send = ui.t("Send", "发送");
        HerChatGptAuth[] auth = {null};
        HerPage[] page = {null};
        Dialog[] host = {null};
        try {
            onMain(test, () -> {
                auth[0] = new HerChatGptAuth(activity, ui, ignored -> false, () -> {},
                        (method, params, timeout) -> { throw new AssertionError("Unexpected login call"); },
                        ignored -> { throw new AssertionError("Unexpected browser"); }, ignored -> {});
                page[0] = new HerPage(activity, () -> {}, null, auth[0], ignored -> {}, ignored -> {},
                        (owner, device, session, machine) -> {}, (machine, task) -> {});
                host[0] = new Dialog(activity);
                host[0].setContentView(page[0].view());
                host[0].show();
                host[0].getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
                page[0].showSession(world(false, true), FIRST, "");
                page[0].onHerState(fields("machineId", FIRST, "sessionId", "", "online", false,
                        "bot", fields("id", "fixture-model-bot")));
            });
            await(test, () -> action(page[0].view(), setup), "the real Her first-time model setup entry");
            onMain(test, () -> {
                View composer = find(page[0].view(), candidate -> candidate instanceof EditText);
                View sendButton = find(page[0].view(), text(send));
                require(composer instanceof EditText && !composer.isEnabled() && sendButton != null && !sendButton.isEnabled(),
                        "A ready model on the other computer cannot enable chat on the selected machine.");
                page[0].updateWorld(world(true, false));
                require(!composer.isEnabled() && !sendButton.isEnabled() && action(page[0].view(), setup) == null,
                        "The selected model is ready, but the first message must wait for the open conversation.");
                page[0].onHerState(fields("machineId", FIRST, "sessionId", "", "online", true,
                        "bot", fields("id", "fixture-model-bot"),
                        "snapshot", fields("session", fields("session_id", "fixture-model-conversation"))));
                require(composer.isEnabled() && sendButton.isEnabled() && action(page[0].view(), setup) == null,
                        "The selected computer's open conversation enables the real Her composer.");
            });
        } finally {
            onMain(test, () -> {
                if (page[0] != null) page[0].close();
                if (host[0] != null) host[0].dismiss();
                if (auth[0] != null) auth[0].close();
            });
        }
    }

    private static JSONObject world(boolean firstReady, boolean secondReady) {
        return fields("status", fields("ownerId", OWNER, "deviceKeyId", DEVICE, "initialized", true, "relayConnected", true),
                "machines", new JSONArray()
                        .put(machine(FIRST, "First fixture computer", firstReady))
                        .put(machine(SECOND, "Second fixture computer", secondReady)));
    }

    private static JSONObject machine(String id, String name, boolean ready) {
        return fields("machineId", id, "machineName", name, "online", true,
                "her", fields("enabled", true, "running", true, "modelReady", ready,
                        "methods", new JSONArray().put("models/list").put("auth/keyOffer").put("auth/addKey")));
    }

    private static final class Fixture implements HerModelKeySetup.Request {
        final HerModelProviders panel;
        final HerService.ModelProviderScope scope;
        final String ref;
        final List<HerService.SettingsResult> reads = new ArrayList<>();
        final List<Review> reviews = new ArrayList<>();
        final List<Write> writes = new ArrayList<>();
        boolean current = true;
        int changes;

        Fixture(Activity activity, HermeshUi ui, String machine, String name, String ref, boolean supported) {
            scope = new HerService.ModelProviderScope(OWNER, DEVICE, machine, 3, 7);
            this.ref = ref;
            panel = new HerModelProviders(activity, ui, name, true, true, false,
                    reads::add, null, () -> changes++);
            panel.setModelKeySetup(supported, this);
            panel.show();
        }

        @Override public void offer(String providerRef, HerService.SettingsResult result) {
            reviews.add(new Review(providerRef, result));
        }

        @Override public void add(HerModelKeySetup.Offer offer, byte[] key, HerService.SettingsResult result) {
            byte[] request = HerService.modelKeyRequest(scope, "en-US", offer, key);
            require(request != null, "The production request builder accepts the reviewed scope.");
            try {
                int separator = 0;
                while (separator < request.length && request[separator] != '\n') separator++;
                require(separator < request.length, "The header and raw secret have separate segments.");
                String head = new String(request, 0, separator, StandardCharsets.UTF_8);
                JSONObject header = new JSONObject(head);
                require(header.length() == 6 && OWNER.equals(header.opt("owner")) && DEVICE.equals(header.opt("device"))
                                && scope.machine().equals(header.opt("machine")) && "en-US".equals(header.opt("locale"))
                                && ref.equals(header.opt("keyRef")) && TOKEN.equals(header.opt("token")) && !head.contains(SECRET),
                        "Native write carries only the reviewed machine, workspace, device, and provider metadata.");
                byte[] expected = SECRET.getBytes(StandardCharsets.UTF_8);
                try {
                    require(request.length == separator + 1 + expected.length, "Raw credential length does not match.");
                    for (int i = 0; i < expected.length; i++) {
                        require(request[separator + 1 + i] == expected[i], "The raw credential does not match.");
                    }
                } finally {
                    Arrays.fill(expected, (byte) 0);
                }
                require(HerService.modelKeyRequest(scope, "en-US", offer, new byte[]{'\n'}) == null
                                && HerService.modelKeyRequest(scope, "en-US", offer, new byte[4097]) == null,
                        "Control bytes and oversized credentials cannot construct a native request.");
            } catch (org.json.JSONException malformed) {
                throw new AssertionError("Malformed non-secret model key header.");
            } finally {
                Arrays.fill(request, (byte) 0);
            }
            writes.add(new Write(offer, key, result));
        }

        @Override public boolean current() { return current; }

        void replyToReview(String seenRef) {
            require(reviews.size() == 1 && seenRef.equals(reviews.get(0).ref()),
                    "One review must select the exact scoped provider.");
            reviews.remove(0).result().complete(fields("keyRef", seenRef, "token", TOKEN, "providerName", PROVIDER), null);
        }

        void supplyPendingCatalog(boolean stored) {
            while (!reads.isEmpty()) catalogReply(stored);
        }

        void catalogReply(boolean stored) {
            catalogReply(stored, ref);
        }

        void catalogReply(boolean stored, String shownRef) {
            require(!reads.isEmpty(), "Expected a model provider catalog request.");
            reads.remove(0).complete(fields("subscription", "unsupported", "providers", new JSONArray()
                    .put(fields("name", PROVIDER, "kind", "api", "credential", stored ? "stored" : "missing",
                            "keyRef", shownRef, "keyAddable", !stored, "models", new JSONArray()))
                    .put(fields("name", "Custom fixture provider", "kind", "custom", "credential", "missing",
                            "keyRef", "e".repeat(64), "keyAddable", true, "models", new JSONArray()))
                    .put(fields("name", "Environment fixture provider", "kind", "api", "credential", "env",
                            "keyRef", "d".repeat(64), "keyAddable", true, "models", new JSONArray()))), null);
        }
    }

    private static void offer(Instrumentation test, Fixture fixture, String heading, String add, String ref) {
        View chooser = await(test, () -> {
            View root = window(heading);
            return action(root, add) == null ? null : root;
        }, "the eligible provider’s Add API Key action");
        onMain(test, () -> {
            require(countActions(chooser, add) == 1,
                    "Only the unconfigured eligible API provider offers Add; custom and environment keys do not.");
            click(action(chooser, add), "Request reviewed authorization for the selected provider");
            require(fixture.reviews.size() == 1 && ref.equals(fixture.reviews.get(0).ref()),
                    "The mounted action is bound to the current computer’s provider.");
        });
    }

    private static void submit(Fixture fixture, View dialog) {
        EditText entry = editor(dialog);
        View save = dialog.findViewById(android.R.id.button1);
        int before = fixture.writes.size();
        require(entry != null && save != null, "The model key entry is usable.");
        entry.setText("fixture invalid whitespace");
        save.performClick();
        require(fixture.writes.size() == before, "No write for an invalid key.");
        entry.setText(SECRET);
        click(save, "Save a reviewed synthetic key");
        save.performClick();
        Write write = fixture.writes.get(before);
        require(fixture.writes.size() == before + 1 && fixture.ref.equals(write.offer().keyRef())
                        && entry.getText().length() == 0 && Arrays.equals(write.key(), new byte[write.key().length])
                        && !visibleOutsideEditor(entry),
                "One selected write clears the input and the one-shot secret buffer.");
    }

    static View window(String title) {
        for (View root : WindowInspector.getGlobalWindowViews()) {
            if (!root.isAttachedToWindow() || !root.isShown()) continue;
            int id = root.getResources().getIdentifier("alertTitle", "id", "android");
            View nativeTitle = id == 0 ? null : root.findViewById(id);
            if (nativeTitle == null) nativeTitle = root.findViewById(android.R.id.title);
            if (nativeTitle != null && text(title).test(nativeTitle)) return root;
            if (nativeTitle == null && find(root, candidate -> !candidate.isClickable() && text(title).test(candidate)) != null) {
                return root;
            }
        }
        return null;
    }

    static boolean showing(String label) {
        for (View root : WindowInspector.getGlobalWindowViews()) {
            if (root.isAttachedToWindow() && find(root, text(label)) != null) return true;
        }
        return false;
    }

    static EditText editor(View root) {
        View edit = find(root, view -> view instanceof EditText field
                && (field.getInputType() & InputType.TYPE_MASK_VARIATION) == InputType.TYPE_TEXT_VARIATION_PASSWORD);
        return edit instanceof EditText value ? value : null;
    }

    private static boolean visibleOutsideEditor(EditText editor) {
        for (View root : WindowInspector.getGlobalWindowViews()) {
            if (root.isAttachedToWindow() && find(root, view -> view != editor && (view instanceof TextView words
                    && words.getText().toString().contains(SECRET) || view.getContentDescription() != null
                    && view.getContentDescription().toString().contains(SECRET))) != null) return true;
        }
        return false;
    }

    static View action(View root, String label) {
        return find(root, view -> view.isEnabled() && view.isClickable() && text(label).test(view));
    }

    private static int countActions(View root, String label) {
        if (root == null || !root.isShown()) return 0;
        int count = root.isClickable() && root.isEnabled() && text(label).test(root) ? 1 : 0;
        if (root instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            count += countActions(group.getChildAt(i), label);
        }
        return count;
    }

    private static Predicate<View> text(String label) {
        return view -> view instanceof TextView words && label.contentEquals(words.getText());
    }

    private static View find(View root, Predicate<View> match) {
        if (root == null || !root.isShown()) return null;
        if (match.test(root)) return root;
        if (root instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View child = find(group.getChildAt(i), match);
            if (child != null) return child;
        }
        return null;
    }

    static void awaitAbsent(Instrumentation test, String title) {
        await(test, () -> window(title) == null, "dismissal of the old credential form");
    }

    static void await(Instrumentation test, java.util.function.BooleanSupplier condition, String phase) {
        await(test, () -> condition.getAsBoolean() ? Boolean.TRUE : null, phase);
    }

    static <T> T await(Instrumentation test, Supplier<T> ready, String phase) {
        long cutoff = SystemClock.uptimeMillis() + 5000;
        do {
            T value = onMainValue(test, ready);
            if (value != null) return value;
            SystemClock.sleep(25);
        } while (SystemClock.uptimeMillis() < cutoff);
        throw new AssertionError("Could not observe " + phase + ".");
    }

    private static <T> T onMainValue(Instrumentation test, Supplier<T> task) {
        java.util.concurrent.atomic.AtomicReference<T> value = new java.util.concurrent.atomic.AtomicReference<>();
        onMain(test, () -> value.set(task.get()));
        return value.get();
    }

    static void click(View button, String action) {
        require(button != null && button.isEnabled() && button.performClick(), action);
    }

    static void require(boolean valid, String message) { if (!valid) throw new AssertionError(message); }
}
