package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.EditText;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/** Runs the real irreversible-action dialog against a recorder which cannot reach the core. */
final class WorkspaceEraseInstrumentation {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String OTHER_OWNER = "o_bbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String DEVICE = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String CONFIRMATION = "fixture@example.invalid";
    private static final String MACHINE = "Fixture machine";
    private static final String ERASE = "00112233445566778899aabbccddeeff";

    private record Call(String owner, String device, String method, JSONObject body) {}

    static void run(Instrumentation instrumentation, Activity activity) throws Exception {
        JSONObject preview = new JSONObject("""
                {"confirmationText":"fixture@example.invalid","items":[
                  {"kind":"device","name":"Fixture Android","thisDevice":true},
                  {"kind":"machine","name":"Fixture machine","online":true}
                ]}
                """);
        var calls = new ArrayList<Call>();
        var status = new AtomicReference<>(status(OWNER));
        var allowFakeSuccess = new AtomicBoolean();
        var finished = new CountDownLatch(1);
        JSONObject started = new JSONObject(Map.of("eraseId", ERASE));
        JSONObject done = new JSONObject("""
                {"items":[{"kind":"device","thisDevice":true},
                          {"kind":"machine","name":"Fixture machine","online":true,"done":true}]}
                """);
        var erase = new WorkspaceErase(activity, new HermeshUi(activity), status::get, (owner, device, method, body, result) -> {
            calls.add(new Call(owner, device, method, body));
            switch (method) {
                case "EraseStatusScoped" -> result.complete(body.has("eraseId") ? done : preview, null);
                case "EraseEverythingScoped" -> {
                    if (allowFakeSuccess.get()) result.complete(started, null);
                    else result.complete(null, "Fixture: workspace erase was denied.");
                }
                case "FinishEraseScoped" -> {
                    result.complete(new JSONObject(), null);
                    finished.countDown();
                }
                default -> throw new AssertionError("Unexpected RPC from workspace erase: " + method);
            }
        });
        try {
            instrumentation.runOnMainSync(erase::show);
            await(instrumentation, view -> view instanceof TextView text && text.getText().toString().contains(MACHINE),
                    "the preview to list the affected machine");
            EditText input = input(instrumentation);
            View confirm = confirm(instrumentation);
            instrumentation.runOnMainSync(() -> {
                input.setText("a different account");
                if (confirm.isEnabled()) confirm.performClick();
            });
            instrumentation.waitForIdleSync();
            require(calls.size() == 1, "Incorrect confirmation attempted to erase the workspace.");
            String cancel = activity.getString(android.R.string.cancel);
            View cancelAction = await(instrumentation,
                    view -> view.isClickable() && hasText(view, cancel, cancel), "the workspace erase Cancel action");
            instrumentation.runOnMainSync(cancelAction::performClick);
            instrumentation.waitForIdleSync();
            require(calls.size() == 1, "Cancel attempted to erase the workspace.");

            instrumentation.runOnMainSync(erase::show);
            EditText staleInput = input(instrumentation);
            View staleConfirm = confirm(instrumentation);
            instrumentation.runOnMainSync(() -> {
                staleInput.setText(CONFIRMATION);
                status.set(status(OTHER_OWNER));
                if (staleConfirm.isEnabled()) staleConfirm.performClick();
            });
            instrumentation.waitForIdleSync();
            require(calls.size() == 2, "The dialog submitted under a changed workspace.");

            status.set(status(OWNER));
            instrumentation.runOnMainSync(() -> {
                erase.dismiss();
                erase.show();
            });
            EditText validInput = input(instrumentation);
            submit(instrumentation, validInput);
            await(instrumentation, view -> hasText(view, "The erase was not confirmed. Reopen this page to check its status.",
                            "此次清除未得到确认。请重新打开页面查看状态。"),
                    "the signed operation denial to stay visible");
            require(calls.size() == 4, "Exact confirmation must issue exactly one destructive request.");
            for (int i = 0; i < 3; i++) {
                Call peek = calls.get(i);
                require(OWNER.equals(peek.owner()) && DEVICE.equals(peek.device())
                                && "EraseStatusScoped".equals(peek.method()) && peek.body().length() == 0,
                        "Expected a read-only preview scoped to the exact owner and signing device.");
            }
            Call submit = calls.get(3);
            require(OWNER.equals(submit.owner()) && DEVICE.equals(submit.device())
                            && "EraseEverythingScoped".equals(submit.method()) && submit.body().length() == 1
                            && CONFIRMATION.equals(submit.body().optString("confirmation")),
                    "The explicit confirmation did not carry the typed value for the same workspace and device.");

            allowFakeSuccess.set(true);
            instrumentation.runOnMainSync(erase::show);
            submit(instrumentation, input(instrumentation));
            require(finished.await(8, TimeUnit.SECONDS), "The synthetic acknowledgment never finished the erase.");
            require(calls.size() == 8, "A successful erase should preview, submit, poll, and reset exactly once.");
            require(scopedProgress(calls.get(6), "EraseStatusScoped")
                            && scopedProgress(calls.get(7), "FinishEraseScoped"),
                    "Readback and finish did not bind the exact workspace, device, and active erase ID.");
        } finally {
            instrumentation.runOnMainSync(erase::dismiss);
        }
    }

    private static void submit(Instrumentation instrumentation, EditText input) {
        View action = confirm(instrumentation);
        instrumentation.runOnMainSync(() -> {
            input.setText(CONFIRMATION);
            require(action.isEnabled() && action.performClick(), "Exact confirmation could not be submitted.");
        });
    }

    private static boolean scopedProgress(Call call, String method) {
        return OWNER.equals(call.owner()) && DEVICE.equals(call.device()) && method.equals(call.method())
                && call.body().length() == 1 && ERASE.equals(call.body().optString("eraseId"));
    }

    private static JSONObject status(String owner) {
        return new JSONObject(Map.of("initialized", true, "ownerId", owner, "deviceKeyId", DEVICE,
                "hosted", true, "relayConnected", true, "account", CONFIRMATION));
    }

    private static EditText input(Instrumentation instrumentation) {
        return (EditText) await(instrumentation, view -> view instanceof EditText edit && edit.getHint() != null
                        && ("Type the account or relay address".contentEquals(edit.getHint())
                        || "输入账号或中继地址".contentEquals(edit.getHint())),
                "the workspace confirmation field");
    }

    private static View confirm(Instrumentation instrumentation) {
        return await(instrumentation, view -> view.isClickable() && hasText(view, "Erase workspace", "清除工作台"),
                "the workspace erase confirmation action");
    }

    private static View await(Instrumentation instrumentation, Predicate<View> predicate, String description) {
        var match = new AtomicReference<View>();
        long deadline = SystemClock.uptimeMillis() + 8000;
        do {
            instrumentation.runOnMainSync(() -> {
                for (View window : WindowInspector.getGlobalWindowViews()) {
                    if (!window.isShown() || !window.hasWindowFocus()) continue;
                    View found = find(window, predicate);
                    if (found != null) {
                        match.set(found);
                        break;
                    }
                }
            });
            if (match.get() != null) return match.get();
            SystemClock.sleep(50);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Timed out waiting for " + description);
    }

    private static View find(View view, Predicate<View> predicate) {
        if (!view.isShown()) return null;
        if (predicate.test(view)) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = find(group.getChildAt(i), predicate);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static boolean hasText(View view, String english, String chinese) {
        return view instanceof TextView text
                && (english.contentEquals(text.getText()) || chinese.contentEquals(text.getText()));
    }

    private static void require(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }
}
