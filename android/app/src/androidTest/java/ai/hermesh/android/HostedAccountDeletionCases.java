package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.net.Uri;

import org.json.JSONObject;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

final class HostedAccountDeletionCases {
    private static final String ORIGINS = "https://hermesh.io https://fixture.example.invalid:8443";

    private HostedAccountDeletionCases() {}

    static void verify(Instrumentation runner, Activity activity) {
        JSONObject initial = status("https://Hermesh.IO:443/overview?code=secret#frag", "owner-a", false);
        Uri expected = Uri.parse("https://hermesh.io/account/delete");
        require(expected.equals(HostedAccountDeletion.browserUri(initial, ORIGINS)));
        require(HostedAccountDeletion.browserUri(initial, "") == null);
        require(HostedAccountDeletion.browserUri(status("https://hermesh.io", "owner-a", true), ORIGINS) == null);
        for (String console : List.of("http://hermesh.io", "https://hermesh.io:", "https://hermesh.io:8443",
                "https://user@hermesh.io", "https://hermesh.io.evil.invalid", "https://hermesh.io@fixture.example.invalid:8443")) {
            require(HostedAccountDeletion.browserUri(status(console, "owner-a", false), ORIGINS) == null);
        }
        AtomicReference<JSONObject> current = new AtomicReference<>(initial);
        AtomicReference<Uri> opened = new AtomicReference<>();
        click(runner, activity, initial, current, opened, AlertDialog.BUTTON_NEGATIVE);
        require(opened.get() == null);
        current.set(status("https://hermesh.io", "owner-b", false));
        click(runner, activity, initial, current, opened, AlertDialog.BUTTON_POSITIVE);
        require(opened.get() == null);
        current.set(initial);
        click(runner, activity, initial, current, opened, AlertDialog.BUTTON_POSITIVE);
        require(expected.equals(opened.get()));
    }

    private static void click(Instrumentation runner, Activity activity, JSONObject initial,
                              AtomicReference<JSONObject> current, AtomicReference<Uri> opened, int button) {
        runner.runOnMainSync(() -> {
            AlertDialog dialog = HostedAccountDeletion.show(activity, initial, current::get, ORIGINS, opened::set);
            require(dialog != null && dialog.getButton(button).performClick());
        });
        runner.waitForIdleSync();
    }

    private static JSONObject status(String console, String owner, boolean signedOut) {
        return new JSONObject(Map.of("consoleUrl", console, "ownerId", owner, "deviceKeyId", "device",
                "initialized", true, "hosted", true, "signedOut", signedOut));
    }

    private static void require(boolean value) {
        if (!value) throw new AssertionError("Hosted account deletion must use only the confirmed, configured origin.");
    }
}
