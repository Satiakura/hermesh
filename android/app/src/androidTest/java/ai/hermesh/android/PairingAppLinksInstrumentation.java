package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

/** Exercises official HTTPS routing within the installed APK; domain verification is a separate check. */
final class PairingAppLinksInstrumentation {
    private static final String CENTER = "https://hermesh.io";
    private static final String CODE = "7ABC-DEFG-HJKM";
    private static final String FIELDS = "relay=https%3A%2F%2Fconnect.hermesh.io"
            + "&owner=o_abcdefghijklmnopqrstuvwx&key=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8";
    static final String INVITE = CENTER + "/j#" + FIELDS + "&name=Cold%20app%20link%20fixture";
    private static final String WARM_INVITE = CENTER + "/j#" + FIELDS + "&name=Warm%20app%20link%20fixture";
    private static final String APPROVAL = CENTER + "/p/" + CODE;

    private PairingAppLinksInstrumentation() {}

    static void verifyConfigured(Instrumentation test) {
        verifyParser();
        for (String link : List.of(INVITE, APPROVAL)) {
            require(resolvesToMain(test, link), "The official HTTPS route is missing from the installed APK.");
        }
        for (String link : List.of(
                "https://hermesh.io.example.invalid/j#" + FIELDS,
                "https://example.invalid/p/" + CODE,
                CENTER + "/jp",
                CENTER + "/j/extra#" + FIELDS,
                CENTER + "/p",
                CENTER + "/download")) {
            require(!resolvesToMain(test, link), "The APK accepted an unrelated web route.");
        }
    }

    static void verifyParser() {
        expect(INVITE, PairingAppLink.Kind.INVITE, INVITE);
        String centerRelay = INVITE.replace("connect.hermesh.io", "hermesh.io");
        expect(centerRelay, PairingAppLink.Kind.INVITE, centerRelay);
        expect(CENTER + "/p/7abc-defg-hjkm", PairingAppLink.Kind.APPROVAL, CODE);

        for (String link : List.of(
                "https://hermesh.io.example.invalid/p/" + CODE,
                "https://hermesh.io./p/" + CODE,
                "https://example.invalid/p/" + CODE,
                "https://hermesh.io:443/p/" + CODE,
                "https://someone@hermesh.io/p/" + CODE,
                "http://hermesh.io/p/" + CODE,
                "hermesh://pair?code=" + CODE,
                CENTER + "/j/other#" + FIELDS,
                CENTER + "/download")) {
            require(PairingAppLink.parse(link) == null, "An unrelated URI was accepted as an official App Link.");
        }
        for (String link : List.of(
                APPROVAL + "?code=ABCD",
                APPROVAL + "#anything",
                APPROVAL + "/extra",
                CENTER + "/p/%2F" + CODE,
                CENTER + "/p/7ABC%2DDEFG-HJKM")) {
            expect(link, PairingAppLink.Kind.APPROVAL, "");
        }
        for (String link : List.of(
                CENTER + "/j?" + FIELDS,
                CENTER + "/j?unexpected=1#" + FIELDS,
                CENTER + "/j",
                INVITE + "&%6Fwner=o_abcdefghijklmnopqrstuvwx",
                INVITE.replace("connect.hermesh.io", "connect.hermesh.io.example.invalid"),
                INVITE.replace("connect.hermesh.io", "connect.hermesh.io%2Fother"))) {
            expect(link, PairingAppLink.Kind.INVITE, "");
        }
    }

    private static void expect(String raw, PairingAppLink.Kind kind, String value) {
        PairingAppLink.Parsed link = PairingAppLink.parse(raw);
        require(link != null && kind == link.kind() && value.equals(link.value()),
                "The official App Link was not classified or validated as expected: " + kind);
    }

    /** Call only from the existing unpaired smoke branch. Never sends a join or approval request. */
    static void verifyWarm(Instrumentation test, Activity activity) {
        dispatch(test, activity, WARM_INVITE);
        await(test, activity, v -> v instanceof EditText edit && WARM_INVITE.contentEquals(edit.getText()),
                "the new HTTPS invitation shown in the current join form");

        dispatch(test, activity, APPROVAL + "?extra=1");
        await(test, activity, label("This pairing link is invalid.", "此配对链接无效。"),
                "an HTTPS approval with an unexpected query being rejected");
        dispatch(test, activity, APPROVAL);
        await(test, activity, label("Join or sign in to the workspace before reviewing this pairing request.",
                "请先加入工作台或登录，再查看这条配对请求。"), "the HTTPS approval sign-in gate");
        test.runOnMainSync(() -> require(!matchesTree(activity.getWindow().getDecorView(), label("Approve", "批准")),
                "An unpaired HTTPS link exposed an approval action."));
    }

    private static Intent browse(Instrumentation test, String link) {
        return new Intent(Intent.ACTION_VIEW, Uri.parse(link)).addCategory(Intent.CATEGORY_BROWSABLE)
                .setPackage(test.getTargetContext().getPackageName());
    }

    private static boolean resolvesToMain(Instrumentation test, String link) {
        ResolveInfo handler = test.getTargetContext().getPackageManager()
                .resolveActivity(browse(test, link), PackageManager.MATCH_DEFAULT_ONLY);
        return handler != null && handler.activityInfo.exported
                && MainActivity.class.getName().equals(handler.activityInfo.name);
    }

    private static void dispatch(Instrumentation test, Activity activity, String link) {
        require(resolvesToMain(test, link), "The official HTTPS intent does not resolve to Hermesh.");
        test.runOnMainSync(() -> activity.startActivity(browse(test, link)));
    }

    private static void await(Instrumentation test, Activity activity, Predicate<View> predicate, String expected) {
        long deadline = SystemClock.uptimeMillis() + 10000;
        AtomicBoolean found = new AtomicBoolean();
        do {
            test.runOnMainSync(() -> found.set(matchesTree(activity.getWindow().getDecorView(), predicate)));
            if (found.get()) return;
            SystemClock.sleep(25);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Did not see " + expected + ".");
    }

    private static Predicate<View> label(String en, String zh) {
        return view -> view instanceof TextView text &&
                (en.contentEquals(text.getText()) || zh.contentEquals(text.getText()));
    }

    private static boolean matchesTree(View view, Predicate<View> predicate) {
        if (view == null || view.getVisibility() != View.VISIBLE) return false;
        if (predicate.test(view)) return true;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                if (matchesTree(group.getChildAt(i), predicate)) return true;
            }
        }
        return false;
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
