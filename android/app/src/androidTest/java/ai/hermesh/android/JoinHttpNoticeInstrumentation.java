package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

import static ai.hermesh.android.SessionModelInstrumentation.click;

/** Types into the real Join form; no pairing request, camera or account service is opened. */
final class JoinHttpNoticeInstrumentation {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String INVITE_KEY = "MDEyMzQ1Njc4OWFiY2RlZg";

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        String welcome = ui.t("Welcome to Hermesh", "欢迎使用 Hermesh");
        String options = ui.t("More options", "更多选项");
        String warning = ui.t("This relay uses unencrypted HTTP.", "此中继使用未加密的 HTTP。");
        String hint = "hermesh://invite?…";
        click(test, welcome, options);
        click(test, options, ui.t("Join an existing workspace", "加入现有工作台"));
        try {
            test.runOnMainSync(() -> {
                View form = activity.getWindow().getDecorView();
                EditText address = address(form, hint);
                require(address != null, "could not find the real invitation field");
                assertWarning(form, address, warning, "http://relay.example.test:8443/" + OWNER, true);
                assertWarning(form, address, warning, invite("hermesh://invite?", "http://relay.example.test"), true);
                assertWarning(form, address, warning, invite("https://hermesh.io/j#", "http://relay.example.test"), true);
                assertWarning(form, address, warning, invite("hermesh://invite?", "https://relay.example.test"), false);
                assertWarning(form, address, warning, "https://relay.example.test/" + OWNER, false);
                assertWarning(form, address, warning, "relay.example.test/" + OWNER, false);
                assertWarning(form, address, warning, "192.0.2.10/" + OWNER, false);
                assertWarning(form, address, warning, "http://localhost:7400/" + OWNER, false);
                assertWarning(form, address, warning, "http://127.12.0.1:7400/" + OWNER, false);
                assertWarning(form, address, warning, invite("hermesh://invite?", "http://[::1]:7400"), false);
                assertWarning(form, address, warning, "http://relay.example.test/not-an-owner", false);
                assertWarning(form, address, warning, "http://relay.example.test/" + OWNER + "?junk=1", false);
                assertWarning(form, address, warning, invite("hermesh://invite?", "http://relay.example.test")
                        .replace(INVITE_KEY, "x"), false);
            });
        } finally {
            test.runOnMainSync(activity::onBackPressed);
        }
    }

    private static String invite(String prefix, String relay) {
        return prefix + "relay=" + URLEncoder.encode(relay, StandardCharsets.UTF_8)
                + "&owner=" + OWNER + "&key=" + INVITE_KEY;
    }

    private static void assertWarning(View form, EditText address, String prefix, String value, boolean expected) {
        address.setText(value);
        TextView warning = warning(form, prefix);
        require(warning != null && warning.isShown() == expected, expected
                ? "recognized nonloopback HTTP had no warning" : "HTTPS, loopback or invalid input displayed a warning");
        require(!warning.getText().toString().contains(value) && !warning.getText().toString().contains(INVITE_KEY),
                "warning echoed the invitation or its key");
    }

    private static EditText address(View root, String hint) {
        if (root instanceof EditText edit && hint.contentEquals(edit.getHint())) return edit;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                EditText next = address(group.getChildAt(i), hint);
                if (next != null) return next;
            }
        }
        return null;
    }

    private static TextView warning(View root, String prefix) {
        if (root instanceof TextView text && text.getText().toString().startsWith(prefix)) return text;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                TextView next = warning(group.getChildAt(i), prefix);
                if (next != null) return next;
            }
        }
        return null;
    }

    private static void require(boolean ok, String why) {
        if (!ok) throw new AssertionError("Join HTTP notice: " + why);
    }
}
