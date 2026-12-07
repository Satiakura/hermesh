package ai.hermesh.android;

import static ai.hermesh.android.SessionModelInstrumentation.onMain;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.content.Intent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.json.JSONObject;

final class TrustedDeviceSetupInstrumentation {
    private static final String RELAY = "https://relay.example.invalid/team";
    private static final String OWNER = "o_abcdefghijklmnopqrstuvwx";
    private static final String OTHER_OWNER = "o_bcdefghijklmnopqrstuvwxy";
    private static final String ADDRESS = RELAY + "/" + OWNER;
    private static final String DEVICE = "device-fixture";

    private TrustedDeviceSetupInstrumentation() {}

    static void run(Instrumentation test, Activity activity) {
        onMain(test, () -> verify(activity));
    }

    private static void verify(Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        List<String> copies = new ArrayList<>();
        List<Intent> shares = new ArrayList<>();
        List<JSONObject> reviews = new ArrayList<>();
        int[] invites = {0};
        AtomicReference<JSONObject> current = new AtomicReference<>();
        TrustedDeviceSetup guide = new TrustedDeviceSetup(activity, ui, s -> s.matches(current.get()),
                (row, scope) -> {
                    require(scope.matches(current.get()), "Review escaped the active workspace.");
                    reviews.add(row);
                }, copies::add, shares::add, () -> invites[0]++);
        String share = ui.t("Send address…", "发送地址…");
        String copy = ui.t("Copy address", "复制地址");
        String wait = ui.t("Waiting for its request…", "正在等待另一台设备发来请求…");
        String review = ui.t("Review ", "核对：") + "Fixture laptop";
        String invite = ui.t("Show one-time invitation QR", "显示一次性邀请二维码");
        try {
            JSONObject hosted = profile(OWNER, ADDRESS, true, true);
            current.set(hosted);
            AlertDialog sheet = guide.show(hosted, List.of());
            require(find(sheet, ui.t("Install Hermesh and sign in with the same account.",
                            "安装 Hermesh，然后登录同一个账号。")) != null
                            && find(sheet, wait) != null && find(sheet, copy) == null && find(sheet, share) == null
                            && invites[0] == 0,
                    "Hosted setup did not use the same-account, no-invite path.");

            JSONObject machine = request("MACH-2345-6789", "MACHINE", "Fixture machine", true);
            JSONObject expired = request("PQRS-2345-6789", "DEVICE", "Expired device", false);
            JSONObject laptop = request("ABCD-2345-6789", "DEVICE", "Fixture laptop", true);
            guide.update(hosted, List.of(machine, laptop, expired));
            require(find(sheet, wait) == null && find(sheet, review) != null
                            && find(sheet, ui.t("Review ", "核对：") + "Fixture machine") == null
                            && find(sheet, ui.t("Review ", "核对：") + "Expired device") == null,
                    "Trusted-device guide did not show the exact live device request.");
            View staleReview = find(sheet, review);
            guide.update(hosted, List.of(machine));
            staleReview.performClick();
            require(reviews.isEmpty() && sheet.isShowing(), "An expired or removed device action was routed.");
            guide.update(hosted, List.of(laptop));
            click(sheet, review);
            require(reviews.equals(List.of(laptop)) && !sheet.isShowing() && invites[0] == 0,
                    "Review did not hand off only the selected request.");

            JSONObject self = profile(OWNER, ADDRESS, false, true);
            current.set(self);
            sheet = guide.show(self, List.of());
            require(find(sheet, ADDRESS) != null, "Self-host instructions did not show the actual address.");
            click(sheet, copy);
            click(sheet, share);
            require(copies.equals(List.of(ADDRESS)) && shares.size() == 1,
                    "Sharing or copy did not preserve the exact connection address.");
            Intent chooser = shares.get(0);
            @SuppressWarnings("deprecation") Intent target = chooser.getParcelableExtra(Intent.EXTRA_INTENT);
            String systemChooser = Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain"), null).getAction();
            require(systemChooser.equals(chooser.getAction()) && target != null
                            && Intent.ACTION_SEND.equals(target.getAction()) && "text/plain".equals(target.getType())
                            && ADDRESS.equals(target.getStringExtra(Intent.EXTRA_TEXT)) && target.getData() == null,
                    "Share created an external link action instead of an explicit text chooser.");

            View oldShare = find(sheet, share);
            JSONObject switched = profile(OTHER_OWNER, RELAY + "/" + OTHER_OWNER, false, true);
            current.set(switched);
            oldShare.performClick();
            guide.update(switched, List.of(laptop));
            require(shares.size() == 1 && !sheet.isShowing(), "A workspace switch left old sharing actions usable.");

            JSONObject foreign = profile(OWNER, RELAY + "/" + OTHER_OWNER, false, true);
            current.set(foreign);
            sheet = guide.show(foreign, List.of());
            require(find(sheet, share) == null && find(sheet, copy) == null && invites[0] == 0,
                    "A foreign address was exportable or created an invitation.");
            click(sheet, invite);
            require(invites[0] == 1 && !sheet.isShowing(), "The explicitly requested QR did not hand off once.");
        } finally {
            guide.dismiss();
        }
    }

    private static JSONObject profile(String owner, String address, boolean hosted, boolean connected) {
        return new JSONObject(Map.of("initialized", true, "ownerId", owner, "deviceKeyId", DEVICE,
                "relayUrl", RELAY, "connectAddress", address, "hosted", hosted, "relayConnected", connected));
    }

    private static JSONObject request(String code, String kind, String label, boolean live) {
        return new JSONObject(Map.of("code", code, "kind", "PAIRING_KIND_" + kind, "label", label,
                "subjectId", "fixture-subject-" + code, "expiresAt", Instant.now().plusSeconds(live ? 180 : -1).toString()));
    }

    private static void click(AlertDialog sheet, String label) {
        View control = find(sheet, label);
        require(control != null && control.performClick(), "Could not click " + label);
    }

    private static View find(AlertDialog sheet, String label) {
        require(sheet != null, "Missing trusted-device setup dialog.");
        return find(sheet.getWindow().getDecorView(), label);
    }

    private static View find(View root, String label) {
        if (root instanceof TextView text && label.contentEquals(text.getText())) return root;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = find(group.getChildAt(i), label);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
