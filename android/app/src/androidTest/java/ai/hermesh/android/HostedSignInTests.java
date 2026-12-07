package ai.hermesh.android;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.net.Uri;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

final class HostedSignInTests {
    private static final String CENTER = "https://signin.example.invalid";
    private static final String OWNER = "o_abcdefghijklmnopqrstuvwx";
    private static final String OTHER_OWNER = "o_bcdefghijklmnopqrstuvwxy";

    private HostedSignInTests() {}

    static void check(Context context) throws Exception {
        require(HostedSignIn.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk")
                .equals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"), "RFC 7636 challenge");
        require(CENTER.equals(HostedSignIn.centerFromConsole(CENTER + "/overview")), "console origin");
        require(HostedSignIn.centerFromConsole("http://signin.example.invalid/overview") == null,
                "cleartext hosted center rejected");

        File directory = Files.createTempDirectory(context.getCacheDir().toPath(), "hosted-sign-in-test-").toFile();
        Context testStore = new ContextWrapper(context) {
            @Override public File getNoBackupFilesDir() { return directory; }
        };
        HostedSignIn signIn = new HostedSignIn(testStore);
        Uri code = Uri.parse("hermesh://link?code=EXAMPLE-CODE&center=https://other.example.invalid");
        Uri join = Uri.parse("hermesh://join?owner=" + OWNER);
        try {
            for (Uri callback : List.of(code, join)) {
                Intent inbound = new Intent(Intent.ACTION_VIEW, callback)
                        .addCategory(Intent.CATEGORY_BROWSABLE).setPackage(context.getPackageName());
                var resolution = context.getPackageManager().resolveActivity(inbound, 0);
                require(resolution != null && resolution.activityInfo.exported,
                        "manifest accepts hosted browser callback");
                rejected(() -> signIn.consume(callback), "unsolicited callback");
            }

            Intent login = signIn.begin(CENTER, null, List.of(), false);
            require(Intent.ACTION_VIEW.equals(login.getAction()), "browser launch action");
            Uri target = login.getData();
            require(target != null && "/app-login".equals(target.getPath()), "browser login route");
            require(target.getQueryParameterNames().equals(java.util.Set.of("challenge")),
                    "verifier not disclosed to browser");

            // A newly created object sees the persisted transaction without any Activity state.
            HostedSignIn returning = new HostedSignIn(testStore);
            rejected(() -> returning.consume(Uri.parse("hermesh://link?code=ONE&code=TWO")),
                    "ambiguous callback");
            HostedSignIn.Callback result = returning.consume(code);
            require(result != null && CENTER.equals(result.center()), "origin pinned to initial browser launch");
            require("EXAMPLE-CODE".equals(result.code()), "claim code forwarded unchanged");
            require(HostedSignIn.challenge(result.verifier()).equals(target.getQueryParameter("challenge")),
                    "claim verifier matches the challenge sent to the browser");
            long remaining = result.expiresAtElapsed() - SystemClock.elapsedRealtime();
            require(remaining > 0 && remaining <= 15 * 60_000L,
                    "an in-memory callback cannot extend the original transaction");
            require(!result.toString().contains(result.code()) && !result.toString().contains(result.verifier()),
                    "callback diagnostics redact claim material");
            rejected(() -> returning.consume(code), "callback replay");

            login = signIn.begin(CENTER, OWNER, List.of(), false);
            require(OWNER.equals(login.getData().getQueryParameter("owners")), "resumed profile pinned");
            rejected(() -> returning.consume(Uri.parse("hermesh://link?code=EXAMPLE&owner=" + OTHER_OWNER)),
                    "different profile rejected when resuming");
            rejected(() -> returning.consume(join), "join hint cannot sign in an existing profile");
            require(OWNER.equals(returning.consume(code).resumeOwner()), "resumes the requested profile");

            signIn.begin(CENTER, null, List.of(), false);
            result = returning.consume(join);
            require(result != null && result.isJoin() && OWNER.equals(result.owner())
                    && result.verifier().isEmpty(), "join callback is a hint without a browser claim");

            Intent stale = signIn.begin(CENTER, OWNER, List.of(), false);
            var pending = new File(directory, "hosted-sign-in.json").toPath();
            JSONObject transaction = new JSONObject(new String(Files.readAllBytes(pending), StandardCharsets.UTF_8));
            transaction.put("startedAt", 0);
            Files.write(pending, transaction.toString().getBytes(StandardCharsets.UTF_8));
            rejected(() -> returning.consume(code), "expired transaction");
            require(!Files.exists(pending), "expired transaction is discarded");
            Intent retry = returning.begin(CENTER, OWNER, List.of(), false);
            String freshChallenge = retry.getData().getQueryParameter("challenge");
            require(!freshChallenge.equals(stale.getData().getQueryParameter("challenge")), "retry has fresh PKCE");
            result = signIn.consume(code);
            require(OWNER.equals(result.resumeOwner()) && freshChallenge.equals(HostedSignIn.challenge(result.verifier())),
                    "a fresh browser sign-in still resumes the exact saved workspace after expiry");
        } finally {
            signIn.cancel();
            Files.delete(directory.toPath());
        }
    }

    private static void rejected(Checked work, String description) throws Exception {
        try {
            work.run();
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("Expected rejection: " + description);
    }

    private static void require(boolean ok, String description) {
        if (!ok) throw new AssertionError("Hosted sign-in: " + description);
    }

    private interface Checked { void run() throws Exception; }
}
