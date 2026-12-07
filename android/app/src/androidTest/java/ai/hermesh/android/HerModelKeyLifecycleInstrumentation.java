package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.view.View;
import android.widget.EditText;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static ai.hermesh.android.HerModelKeyInstrumentation.*;
import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Drives the real provider details and confirmation dialogs, with synthetic host responses. */
final class HerModelKeyLifecycleInstrumentation {
    private static final String PROVIDER = "Fixture DeepSeek", OTHER = "Fixture other saved service";
    private static final String ENV = "Fixture environment service", CUSTOM = "Fixture custom service";
    private static final String FIRST_NAME = "First fixture computer", SECOND_NAME = "Second fixture computer";
    private static final String FIRST = "m_aaaaaaaaaaaaaaaaaaaaaaaa", SECOND = "m_bbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String OWNER = "o_cccccccccccccccccccccccc", DEVICE = "d".repeat(52);
    private static final String REF = "a".repeat(64), WRONG_REF = "b".repeat(64), OTHER_REF = "c".repeat(64);
    private static final String SECRET = "fixture-replacement_!4";

    private record Review(String ref, HerModelKeySetup.Action action, HerService.SettingsResult result) {}
    private record Write(HerModelKeySetup.Offer offer, byte[] key, HerService.SettingsResult result) {}

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        String heading = ui.t("Model providers", "模型服务");
        String replace = ui.t("Replace API Key", "更换 API 密钥");
        String remove = ui.t("Remove API Key", "移除 API 密钥");
        String removePrompt = ui.t("Remove API Key?", "移除 API 密钥？");
        String replaceRejected = ui.t("The provider rejected the new key. The previous key was kept.",
                "服务未接受新密钥，原密钥已保留。");
        String replaced = ui.t("API key replaced.", "API 密钥已更换。");
        String removed = ui.t("API key removed.", "API 密钥已移除。");
        Fixture[] first = {null}, second = {null};
        try {
            onMain(test, () -> first[0] = new Fixture(activity, ui, FIRST, FIRST_NAME, REF, false));
            verifyNoEdits(test, heading, PROVIDER, replace, remove);
            onMain(test, () -> {
                first[0].panel.updateModelKeyEditing(true);
                first[0].readPending();
            });
            verifyNoEdits(test, heading, ENV, replace, remove);
            verifyNoEdits(test, heading, CUSTOM, replace, remove);
            verifyNoEdits(test, heading, OTHER, replace, remove);

            requestReview(test, first[0], heading, remove, HerModelKeySetup.Action.REMOVE);
            onMain(test, () -> first[0].reviewed());
            View cancelled = await(test, () -> window(removePrompt), "the destructive removal confirmation");
            onMain(test, () -> {
                String warning = ui.t("Remove the saved API key for " + PROVIDER + " from " + FIRST_NAME
                        + "? Models from this service will become unavailable, and conversations using them may stop.",
                        "要从 " + FIRST_NAME + " 移除 " + PROVIDER
                                + " 已保存的 API 密钥吗？此服务的模型将不可用，使用这些模型的对话可能会停止。");
                require(showing(warning) && editor(cancelled) == null && first[0].writes.isEmpty(),
                        "Removal names the computer, explains the effect on conversations, and sends nothing before confirmation.");
                click(cancelled.findViewById(android.R.id.button2), "Cancel stored credential removal");
            });
            awaitAbsent(test, removePrompt);
            onMain(test, () -> require(first[0].writes.isEmpty(), "Cancel cannot remove the stored credential."));

            requestReview(test, first[0], heading, remove, HerModelKeySetup.Action.REMOVE);
            onMain(test, () -> first[0].reviewed());
            View oldPrompt = await(test, () -> window(removePrompt), "a second confirmable removal");
            onMain(test, () -> {
                View oldConfirm = oldPrompt.findViewById(android.R.id.button1);
                first[0].current = false;
                first[0].panel.dismiss();
                second[0] = new Fixture(activity, ui, SECOND, SECOND_NAME, WRONG_REF, true);
                if (oldConfirm != null) oldConfirm.performClick();
                require(first[0].writes.isEmpty() && second[0].writes.isEmpty(),
                        "An old confirmation cannot modify either computer after switching machines.");
            });
            awaitAbsent(test, removePrompt);

            requestReview(test, second[0], heading, replace, HerModelKeySetup.Action.REPLACE);
            onMain(test, () -> second[0].reviewed());
            View rejected = await(test, () -> window(replace), "secure replacement form");
            onMain(test, () -> {
                submitReplacement(second[0], rejected);
                second[0].writes.get(0).result().complete(null, "permission_denied");
            });
            await(test, () -> showing(replaceRejected), "a clear rejection that preserves the previous credential");
            onMain(test, () -> {
                require(second[0].changes == 0 && !showing(replaced),
                        "A rejected replacement cannot report a confirmed change.");
                second[0].readPending();
            });

            requestReview(test, second[0], heading, replace, HerModelKeySetup.Action.REPLACE);
            onMain(test, () -> second[0].reviewed());
            View valid = await(test, () -> window(replace), "a fresh secure replacement review");
            onMain(test, () -> {
                submitReplacement(second[0], valid);
                second[0].complete(true);
                require(!showing(replaced), "A replace receipt alone does not prove readback.");
            });
            await(test, () -> !second[0].reads.isEmpty(), "the post-replacement catalog read");
            onMain(test, () -> {
                second[0].read(REF); // Same display name but not the reviewed computer's ref.
                require(second[0].changes == 0 && !showing(replaced),
                        "A different provider row cannot confirm replacement.");
            });
            await(test, () -> !second[0].reads.isEmpty(), "the exact catalog retry after a different provider row");
            onMain(test, () -> second[0].read(WRONG_REF));
            await(test, () -> showing(replaced), "confirmation after exact provider readback");
            onMain(test, () -> require(second[0].changes == 1, "Replacement reports one confirmed edit."));

            requestReview(test, second[0], heading, remove, HerModelKeySetup.Action.REMOVE);
            onMain(test, () -> second[0].reviewed());
            View confirmed = await(test, () -> window(removePrompt), "a new confirmation on the selected computer");
            onMain(test, () -> {
                View button = confirmed.findViewById(android.R.id.button1);
                click(button, "Confirm removal on the selected computer");
                button.performClick();
                require(second[0].writes.size() == 3 && !showing(removed),
                        "Confirm is single-use and removal cannot succeed in the UI before readback.");
                second[0].complete(false);
                require(!showing(removed), "A removal receipt without readback does not report success.");
            });
            await(test, () -> !second[0].reads.isEmpty(), "the post-removal catalog read");
            onMain(test, () -> {
                second[0].read(WRONG_REF);
                require(!showing(removed) && second[0].changes == 1, "A still-stored credential cannot confirm removal.");
            });
            await(test, () -> !second[0].reads.isEmpty(), "the retry after the credential is still shown stored");
            onMain(test, () -> {
                second[0].stored = false;
                second[0].read(WRONG_REF);
            });
            await(test, () -> showing(removed), "the confirmed missing credential on the same computer");
            onMain(test, () -> require(second[0].changes == 2 && first[0].writes.isEmpty(),
                    "Only the reviewed stored credential changed, once for each successful action."));
            verifyNoEdits(test, heading, PROVIDER, replace, remove);
            verifyNoEdits(test, heading, OTHER, replace, remove);
        } finally {
            onMain(test, () -> {
                if (first[0] != null) first[0].panel.dismiss();
                if (second[0] != null) second[0].panel.dismiss();
            });
        }
    }

    private static void requestReview(Instrumentation test, Fixture fixture, String heading, String label,
                                      HerModelKeySetup.Action expected) {
        View detail = openDetail(test, heading, PROVIDER);
        await(test, () -> action(detail, label), "the " + expected + " action for an eligible saved model key");
        onMain(test, () -> {
            require(fixture.review == null, "The previous review must be consumed first.");
            click(action(detail, label), "Request exact key review");
            require(fixture.review != null && fixture.review.action() == expected && fixture.ref.equals(fixture.review.ref()),
                    "Review binds to the selected action, provider and computer.");
        });
    }

    private static void verifyNoEdits(Instrumentation test, String heading, String provider, String replace, String remove) {
        View detail = openDetail(test, heading, provider);
        onMain(test, () -> {
            require(action(detail, replace) == null && action(detail, remove) == null,
                    "No unsupported credential can offer Replace or Remove: " + provider);
            click(detail.findViewById(android.R.id.button1), "Close provider detail");
        });
        awaitAbsent(test, provider);
    }

    private static View openDetail(Instrumentation test, String heading, String provider) {
        View row = await(test, () -> action(window(heading), provider), "the provider row " + provider);
        onMain(test, () -> click(row, "Open provider detail"));
        return await(test, () -> window(provider), "details for " + provider);
    }

    private static void submitReplacement(Fixture fixture, View window) {
        EditText field = editor(window);
        require(field != null, "Replacement uses a masked editor.");
        View button = window.findViewById(android.R.id.button1);
        int previous = fixture.writes.size();
        field.setText(SECRET);
        click(button, "Submit synthetic replacement");
        button.performClick();
        require(fixture.writes.size() == previous + 1 && field.getText().length() == 0,
                "Double confirmation sends one request and clears the synthetic credential from the editor.");
        byte[] dispatched = fixture.writes.get(previous).key();
        require(dispatched != null && Arrays.equals(dispatched, new byte[dispatched.length]),
                "The synthetic key was scrubbed after dispatch.");
    }

    private static final class Fixture implements HerModelKeySetup.Request {
        private final HerModelProviders panel;
        private final HerService.ModelProviderScope scope;
        private final String ref;
        private final List<HerService.SettingsResult> reads = new ArrayList<>();
        private final List<Write> writes = new ArrayList<>();
        private boolean stored = true, current = true;
        private Review review;
        private int changes, reviews;
        private String token;

        Fixture(Activity activity, HermeshUi ui, String machine, String name, String ref, boolean editing) {
            this.ref = ref;
            scope = new HerService.ModelProviderScope(OWNER, DEVICE, machine, 3, 7);
            panel = new HerModelProviders(activity, ui, name, true, true, false, reads::add, null, () -> changes++);
            panel.setModelKeySetup(true, this);
            panel.updateModelKeyEditing(editing);
            panel.show();
            readPending();
        }

        @Override public void offer(String keyRef, HerService.SettingsResult result) {
            throw new AssertionError("Edits must not request an add review.");
        }

        @Override public void offer(String keyRef, HerModelKeySetup.Action action, HerService.SettingsResult result) {
            require(review == null, "Review submitted twice.");
            review = new Review(keyRef, action, result);
        }

        @Override public void add(HerModelKeySetup.Offer offer, byte[] key, HerService.SettingsResult result) {
            throw new AssertionError("Edits must not use the add request.");
        }

        @Override public void update(HerModelKeySetup.Offer offer, byte[] key, HerService.SettingsResult result) {
            require(writes.stream().noneMatch(w -> w.offer().token().equals(offer.token())),
                    "Every write is committed using its own one-use review token.");
            require(offer.keyRef().equals(ref) && offer.token().equals(token), "Credential write identifies the exact offer.");
            byte[] packet = HerService.modelKeyRequest(scope, "en-US", offer, key);
            require(packet != null, "Java produced the exact native credential packet.");
            try {
                checkPacket(packet, offer, key);
            } finally {
                Arrays.fill(packet, (byte) 0);
            }
            writes.add(new Write(offer, key, result));
        }

        @Override public boolean current() { return current; }

        void reviewed() {
            Review pending = review;
            require(pending != null, "Expected one pending review.");
            review = null;
            token = String.valueOf(++reviews).repeat(64);
            pending.result().complete(fields("keyRef", ref, "action", pending.action().wire,
                    "providerName", PROVIDER, "token", token), null);
        }

        void complete(boolean replace) {
            Write pending = writes.get(writes.size() - 1);
            require((pending.offer().action() == HerModelKeySetup.Action.REPLACE) == replace, "Wrong write action.");
            pending.result().complete(replace
                    ? fields("keyRef", ref, "action", "replace", "updated", true, "verified", true, "modelCount", 1)
                    : fields("keyRef", ref, "action", "remove", "updated", true), null);
        }

        void readPending() {
            while (!reads.isEmpty()) read(ref);
        }

        void read(String shownRef) {
            require(!reads.isEmpty(), "Expected a model catalog read.");
            reads.remove(0).complete(fields("subscription", "unsupported", "providers", new JSONArray()
                    .put(provider(PROVIDER, "api", stored ? "stored" : "missing", shownRef, stored))
                    .put(provider(OTHER, "api", "stored", OTHER_REF, false))
                    .put(provider(ENV, "api", "env", "e".repeat(64), true))
                    .put(provider(CUSTOM, "custom", "stored", "f".repeat(64), true))), null);
        }

        private static JSONObject provider(String name, String kind, String credential, String keyRef, boolean editable) {
            return fields("name", name, "kind", kind, "credential", credential, "keyRef", keyRef,
                    "keyAddable", "missing".equals(credential), "keyReplaceable", editable, "keyRemovable", editable,
                    "models", new JSONArray());
        }

        private void checkPacket(byte[] packet, HerModelKeySetup.Offer offer, byte[] key) {
            int split = 0;
            while (split < packet.length && packet[split] != '\n') split++;
            try {
                JSONObject header = new JSONObject(new String(packet, 0, split, StandardCharsets.UTF_8));
                require(header.length() == 7 && OWNER.equals(header.opt("owner")) && DEVICE.equals(header.opt("device"))
                                && scope.machine().equals(header.opt("machine")) && "en-US".equals(header.opt("locale"))
                                && ref.equals(header.opt("keyRef")) && token.equals(header.opt("token"))
                                && offer.action().wire.equals(header.opt("action")) && !header.has("key"),
                        "Only the selected machine, workspace, provider, action and offer enter the JSON header.");
                if (offer.action() == HerModelKeySetup.Action.REMOVE) {
                    require(key == null && split == packet.length
                                    && HerService.modelKeyRequest(scope, "en-US", offer, new byte[]{'x'}) == null,
                            "Removal must never carry key bytes, a separator, or accept an extra key.");
                } else {
                    require(key != null && split + 1 + SECRET.length() == packet.length
                                    && HerService.modelKeyRequest(scope, "en-US", offer, null) == null,
                            "Replacement requires bytes only after the envelope separator.");
                    for (int i = 0; i < SECRET.length(); i++) {
                        require(packet[split + 1 + i] == SECRET.charAt(i), "Unexpected synthetic key bytes.");
                    }
                }
            } catch (JSONException malformed) {
                throw new AssertionError("Malformed model key metadata.");
            }
        }
    }
}
