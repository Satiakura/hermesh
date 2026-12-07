package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.widget.Button;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Exercises the real prompt without requesting an OS permission or contacting a push provider. */
final class OnboardingNotificationsInstrumentation {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa", OTHER = "o_bbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String DEVICE = "cccccccccccccccccccccccccccccccccccccccccccccccccccc";

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        JSONObject newOwner = status(OWNER), joined = status(OTHER);
        List<PairingApprovalScan.Scope> enabledFor = new ArrayList<>();
        List<String> deferred = new ArrayList<>();
        class Fixture {
            boolean configured = true, enabled;
            JSONObject status = new JSONObject();
            final OnboardingNotifications flow = new OnboardingNotifications(activity, ui, () -> status,
                    () -> configured, () -> enabled, enabledFor::add, () -> deferred.add("later"));
        }
        Fixture unsupported = new Fixture(), existing = new Fixture(), active = new Fixture();
        try {
            test.runOnMainSync(() -> {
                boolean setting = PushSettings.enabled(activity);
                unsupported.configured = false;
                unsupported.status = newOwner;
                unsupported.flow.arm(newOwner);
                require(!unsupported.flow.maybeShow(), "an unconfigured build offered push");
                existing.enabled = true;
                existing.status = newOwner;
                existing.flow.arm(newOwner);
                require(!existing.flow.maybeShow(), "an existing device-wide opt-in asked again");
                require(enabledFor.isEmpty() && deferred.isEmpty(), "a skipped prompt took an action");

                active.flow.arm(newOwner);
                require(!active.flow.maybeShow(), "a completion callback used an unconfirmed workspace");
                active.status = newOwner;
                AlertDialog first = active.flow.prompt();
                require(first != null && first.isShowing(), "the first-owner notification choice is missing");
                Button stale = first.getButton(AlertDialog.BUTTON_POSITIVE);
                active.flow.dismiss();
                stale.performClick();
                require(enabledFor.isEmpty() && deferred.isEmpty(), "backgrounding accepted or declined notifications");
                AlertDialog resumed = active.flow.prompt();
                require(resumed != null && resumed != first && resumed.isShowing(), "foreground did not restore the choice");
                Button later = resumed.getButton(AlertDialog.BUTTON_NEGATIVE);
                require(ui.t("Not Now", "暂不开启").contentEquals(later.getText()) && later.performClick(), "Not Now was missing");
                require(!resumed.isShowing() && deferred.equals(List.of("later")) && enabledFor.isEmpty(),
                        "Not Now granted permission or failed to complete the step");
                active.flow.arm(newOwner);
                require(!active.flow.maybeShow(), "a duplicate completion asked the same device again");

                active.status = joined;
                active.flow.arm(joined);
                AlertDialog joining = active.flow.prompt();
                require(joining != null && joining.isShowing(), "a newly joined trusted device was not offered the choice");
                Button turnOn = joining.getButton(AlertDialog.BUTTON_POSITIVE);
                require(ui.t("Turn On Notifications", "开启通知").contentEquals(turnOn.getText()) && turnOn.performClick(),
                        "the opt-in button was missing");
                turnOn.performClick();
                require(enabledFor.equals(List.of(PairingApprovalScan.Scope.from(joined)))
                                && deferred.size() == 1 && !joining.isShowing(),
                        "opt-in did not dispatch exactly once for the joined workspace");
                require(setting == PushSettings.enabled(activity), "the prompt changed real notification preferences");

                existing.enabled = false;
                existing.status = joined;
                existing.flow.arm(joined);
                AlertDialog oldProfile = existing.flow.prompt();
                require(oldProfile != null, "could not establish a profile transition fixture");
                existing.status = newOwner;
                oldProfile.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
                require(enabledFor.size() == 1 && deferred.size() == 1 && !oldProfile.isShowing(),
                        "a stale opt-in applied to a different workspace");
            });
        } finally {
            test.runOnMainSync(() -> {
                unsupported.flow.cancel();
                existing.flow.cancel();
                active.flow.cancel();
            });
        }
    }

    private static JSONObject status(String owner) {
        return HerService.fields("ownerId", owner, "deviceKeyId", DEVICE, "initialized", true,
                "relayUrl", "https://relay.example.test");
    }

    private static void require(boolean ok, String why) {
        if (!ok) throw new AssertionError("Onboarding notifications: " + why);
    }
}
