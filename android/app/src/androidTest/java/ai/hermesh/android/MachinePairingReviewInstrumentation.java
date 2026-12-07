package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.EditText;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/** Drives the real review dialog with a local transport; no device keys or relay are used. */
final class MachinePairingReviewInstrumentation {
    private static final String CODE = "A12B-C3DM-987Z", VERIFY = "Q2XB-JADM-123Z";
    private static final String MACHINE = "m_abcdefghijklmnopqrstuvwx", OTHER = "m_bcdefghijklmnopqrstuvwxy";

    private record Call(String method, JSONObject request, GrantsPage.Result result) {
        void ok(JSONObject reply) { result.complete(reply, null); }
    }

    static void run(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        JSONObject status = new JSONObject(Map.of("ownerId", "owner", "deviceKeyId", "key",
                "relayUrl", "https://relay.example.invalid", "initialized", true, "relayConnected", true));
        PairingApprovalScan.Scope trusted = PairingApprovalScan.Scope.from(status);
        JSONObject switched = new JSONObject(status.toString()).put("deviceKeyId", "other-key");
        AtomicReference<JSONObject> active = new AtomicReference<>(status);
        JSONObject pending = new JSONObject(Map.of("kind", "PAIRING_KIND_MACHINE", "code", CODE, "subjectId", MACHINE));
        JSONObject preview = new JSONObject(pending.toString()).put("label", "Build box")
                .put("hostname", "box\u202ehome").put("platform", "linux")
                .put("expiresAt", Instant.now().plusSeconds(360).toString()).put("verificationCode", VERIFY);
        JSONObject checked = new JSONObject(preview.toString()).put("confirmed", true);
        JSONObject wrong = new JSONObject(preview.toString()).put("subjectId", OTHER);
        JSONObject expired = new JSONObject(preview.toString()).put("expiresAt", "2000-01-01T00:00:00Z");
        List<Call> sent = new ArrayList<>();
        List<MachinePairingReview.Approved> receipts = new ArrayList<>();
        List<JSONObject> opened = new ArrayList<>();
        AtomicReference<JSONObject> world = new AtomicReference<>(world(status));
        MachineJoining joining = new MachineJoining(activity, ui, world::get, scope -> scope.matches(active.get()), opened::add);
        List<String> failures = new ArrayList<>();
        PairingDeferrals deferrals = new PairingDeferrals();
        MachinePairingReview review = new MachinePairingReview(activity, ui, scope -> scope.matches(active.get()), () -> true,
                (scope, method, body, result) -> {
                    require(trusted.equals(scope), "Review changed the owner, device or relay.");
                    sent.add(new Call(method, body, result));
                }, receipt -> {
                    receipts.add(receipt);
                    joining.show(receipt);
                }, failures::add, deferrals, deferrals::putOff);
        String title = ui.t("Approve pairing for ", "批准配对：") + "Build box";
        String approve = ui.t("Approve", "批准");
        try {
            onMain(test, () -> {
                review.show(trusted, pending);
                Call read = sent.get(sent.size() - 1);
                require(MachinePairingReview.PREVIEW.equals(read.method()) && read.request().length() == 2
                                && CODE.equals(read.request().optString("code"))
                                && MACHINE.equals(read.request().optString("expectedSubjectId")),
                        "Preview did not pin the exact displayed request.");
                read.ok(wrap(wrong));
                review.show(trusted, pending);
                sent.get(sent.size() - 1).ok(wrap(expired));
                require(failures.size() == 2 && sent.size() == 2, "Mismatched or expired preview was accepted.");
                review.show(trusted, pending);
                sent.get(sent.size() - 1).ok(wrap(preview));
            });
            View pendingWindow = awaitWindow(test, title);
            onMain(test, () -> require(text(pendingWindow, VERIFY) != null
                            && text(pendingWindow, ui.t("Reported by this machine, not yet verified: ",
                            "机器自报信息，尚未验证：") + "box home · linux") != null,
                    "Pending review hid its comparison code or displayed a remote direction control."));
            SessionModelInstrumentation.click(test, title, activity.getString(android.R.string.cancel));
            onMain(test, () -> {
                require(sent.size() == 3, "Cancel submitted pairing.");
                review.show(trusted, pending);
                active.set(switched);
                review.dismissIfChanged(switched);
                sent.get(sent.size() - 1).ok(wrap(checked));
                review.show(trusted, pending);
                require(sent.size() == 4 && receipts.isEmpty(), "A stale scope opened or approved a request.");
                active.set(status);
                review.show(trusted, pending);
                sent.get(sent.size() - 1).ok(wrap(checked));
            });
            View checkedWindow = awaitWindow(test, title);
            onMain(test, () -> {
                require(text(checkedWindow, CODE) != null && text(checkedWindow, VERIFY) == null,
                        "A manually verified code was presented as an unchecked comparison.");
                EditText input = input(checkedWindow);
                require(input != null && "Build box".contentEquals(input.getText()), "Reported name was not prefilled.");
                View button = text(checkedWindow, approve);
                require(button != null, "No approval action was shown.");
                input.setText("invalid/name");
                button.performClick();
                require(input.getError() != null && sent.size() == 5, "An invalid name was submitted.");
                input.setText("  Build   Laptop  ");
                button.performClick();
                button.performClick();
                require(sent.size() == 6 && receipts.isEmpty(), "Approval was repeated or shown before its reply.");
                Call apply = sent.get(sent.size() - 1);
                require(MachinePairingReview.APPROVE.equals(apply.method()) && apply.request().length() == 3
                                && CODE.equals(apply.request().optString("code"))
                                && MACHINE.equals(apply.request().optString("expectedSubjectId"))
                                && "Build Laptop".equals(apply.request().optString("machineName")),
                        "Approval did not submit the exact identity and chosen name.");
                apply.ok(new JSONObject(Map.of("machineId", MACHINE, "matchCode", "04")));
                require(receipts.equals(List.of(new MachinePairingReview.Approved(trusted, MACHINE, "Build Laptop", "04"))),
                        "Approval did not bind the receipt to the confirmed machine, name and workspace.");
            });
            verifyJoining(test, ui, joining, world, status, switched, receipts.get(0), opened);
            onMain(test, () -> {
                review.show(trusted, pending);
                sent.get(sent.size() - 1).ok(wrap(preview));
            });
            String deferTitle = ui.t("Put off this pairing request?", "暂缓处理这条配对请求？");
            String localOnlyCopy = ui.t("Hide this request on this device. Its approval status stays the same. Enter the same pairing code or open its link to review it again.",
                    "仅在此设备上隐藏该请求，审批状态不变。重新输入同一配对码或打开对应链接即可再次查看。");
            String deferHere = ui.t("Put off here", "在此设备上暂缓");
            SessionModelInstrumentation.click(test, title, PairingDeferrals.action(ui));
            View deferWindow = awaitWindow(test, deferTitle);
            onMain(test, () -> require(text(deferWindow, localOnlyCopy) != null && !deferrals.hidden(trusted, checked),
                    "Opening the local confirmation hid the request or did not explain the consequences."));
            clickReview(test, deferTitle, activity.getString(android.R.string.cancel));
            onMain(test, () -> require(!deferrals.hidden(trusted, checked) && sent.size() == 7,
                    "Cancel hid or submitted the request."));
            SessionModelInstrumentation.click(test, title, PairingDeferrals.action(ui));
            clickReview(test, deferTitle, deferHere);
            onMain(test, () -> {
                require(deferrals.hidden(trusted, checked) && sent.size() == 7 && receipts.size() == 1,
                        "The confirmed local deferral was not visible to the pending filter, or contacted the relay.");
                JSONObject located = PairingApprovalScan.details(CODE, wrap(checked));
                require(deferrals.reopen(trusted, located) && !deferrals.hidden(trusted, preview),
                        "Explicitly looking up the exact request did not reopen it.");
            });
            verifyIdentities(trusted, preview);
        } finally {
            onMain(test, () -> {
                joining.dismiss();
                review.dismiss();
            });
        }
    }

    private static void verifyJoining(Instrumentation test, HermeshUi ui, MachineJoining joining,
                                      AtomicReference<JSONObject> world, JSONObject status, JSONObject switched,
                                      MachinePairingReview.Approved receipt, List<JSONObject> opened) throws Exception {
        String title = ui.t("Computer pairing", "电脑配对");
        String waiting = ui.t("Waiting for “Build Laptop” to connect…", "正在等待“Build Laptop”连接…");
        String open = ui.t("Open Build Laptop", "打开 Build Laptop");
        JSONObject other = new JSONObject(Map.of("machineId", OTHER, "machineName", receipt.name(), "online", true));
        JSONObject offline = new JSONObject(Map.of("machineId", MACHINE, "machineName", receipt.name(), "online", false));
        JSONObject online = new JSONObject(offline.toString()).put("online", true);
        JSONObject disconnected = new JSONObject(status.toString()).put("relayConnected", false);
        View card = awaitWindow(test, title);
        onMain(test, () -> {
            world.set(world(status, other, offline));
            joining.update();
            require(text(card, waiting) != null && text(card, "04") != null && text(card, open) == null,
                    "A same-name online machine was mistaken for the approved computer.");
            world.set(world(status, other, online));
            joining.update();
            View button = text(card, open);
            require(button != null && text(card, "04") == null && opened.isEmpty(),
                    "The approved computer did not replace the code with an explicit open action.");
            world.set(world(disconnected, other, online));
            button.performClick();
            require(opened.isEmpty() && text(card, waiting) != null && text(card, open) == null,
                    "A stale button opened a machine from a disconnected snapshot.");
            world.set(world(status, other, online));
            joining.update();
        });
        SessionModelInstrumentation.click(test, title, open);
        onMain(test, () -> {
            require(opened.equals(List.of(online)), "Open did not select exactly the newly approved live row.");
            world.set(world(status, other, offline));
            joining.show(new MachinePairingReview.Approved(receipt.scope(), receipt.machine(), receipt.name(), ""));
        });
        View codeFree = awaitWindow(test, title);
        onMain(test, () -> {
            require(text(codeFree, waiting) != null && text(codeFree, "04") == null,
                    "A preverified approval displayed a previous verification code.");
            world.set(world(switched, online));
            joining.update();
            require(!codeFree.isAttachedToWindow() && opened.size() == 1,
                    "The pending pairing confirmation leaked into another trusted device.");
            world.set(world(status));
        });
    }

    private static JSONObject world(JSONObject status, JSONObject... machines) {
        return new JSONObject(Map.of("status", status, "machines", new JSONArray(List.of(machines))));
    }

    private static void verifyIdentities(PairingApprovalScan.Scope trusted, JSONObject machine) throws Exception {
        Instant beginning = Instant.parse("2026-01-01T00:00:00Z");
        AtomicReference<Instant> clock = new AtomicReference<>(beginning);
        PairingDeferrals deferrals = new PairingDeferrals(clock::get);
        JSONObject first = new JSONObject(machine.toString()).put("expiresAt", beginning.plusSeconds(60).toString());
        JSONObject newer = new JSONObject(first.toString()).put("expiresAt", beginning.plusSeconds(120).toString());
        JSONObject otherMachine = new JSONObject(first.toString()).put("subjectId", OTHER);
        JSONObject device = new JSONObject(first.toString()).put("kind", "PAIRING_KIND_DEVICE")
                .put("subjectId", "abcdefghijklmnopqrstuvwxyz234567abcdefghijklmnopqrst");
        JSONObject invalidClient = new JSONObject(device.toString()).put("kind", "PAIRING_KIND_CLIENT");
        JSONObject client = new JSONObject(invalidClient.toString()).put("subjectId", "c_" + "a".repeat(24));
        JSONObject unknownExpiry = new JSONObject(first.toString()).put("expiresAt", "");
        PairingApprovalScan.Scope otherDevice = new PairingApprovalScan.Scope(trusted.owner(), "other", trusted.relay());
        PairingApprovalScan.Scope otherOwner = new PairingApprovalScan.Scope("other", trusted.device(), trusted.relay());
        PairingApprovalScan.Scope otherRelay = new PairingApprovalScan.Scope(trusted.owner(), trusted.device(),
                "https://another-relay.example.invalid");
        require(deferrals.putOff(trusted, first) && deferrals.hidden(trusted, first), "Machine deferral was not recorded.");
        require(!deferrals.hidden(trusted, newer) && !deferrals.hidden(trusted, otherMachine)
                        && !deferrals.reopen(trusted, newer) && !deferrals.reopen(trusted, null)
                        && deferrals.hidden(trusted, first),
                "A reused code, later expiry or unresolved lookup was treated as the original request.");
        require(!deferrals.hidden(otherDevice, first) && !deferrals.hidden(otherOwner, first)
                        && !deferrals.hidden(otherRelay, first),
                "A local deferral crossed its workspace scope.");
        require(!deferrals.hidden(trusted, device) && deferrals.putOff(trusted, device)
                        && deferrals.reopen(trusted, device) && deferrals.hidden(trusted, first)
                        && !deferrals.putOff(trusted, invalidClient) && !deferrals.putOff(trusted, unknownExpiry),
                "Device deferral crossed pairing kinds or accepted an invalid subject or expiry.");
        require(!deferrals.hidden(trusted, client) && deferrals.putOff(trusted, client)
                        && deferrals.reopen(trusted, client) && deferrals.hidden(trusted, first),
                "Agent deferral crossed pairing kinds.");
        clock.set(beginning.plusSeconds(60));
        require(!deferrals.hidden(trusted, first) && !deferrals.putOff(trusted, first) && !deferrals.reopen(trusted, first)
                        && !deferrals.hidden(trusted, newer),
                "An expired request could suppress a later request.");
    }

    private static JSONObject wrap(JSONObject details) { return new JSONObject(Map.of("details", details)); }

    private static View awaitWindow(Instrumentation test, String title) {
        long deadline = SystemClock.uptimeMillis() + 5_000;
        do {
            AtomicReference<View> match = new AtomicReference<>();
            test.runOnMainSync(() -> {
                List<View> windows = WindowInspector.getGlobalWindowViews();
                for (int i = windows.size() - 1; i >= 0; i--) {
                    View window = windows.get(i);
                    View label = text(window, title);
                    if (window.isAttachedToWindow() && window.isShown() && label != null && label.isShown()) {
                        match.set(window);
                        return;
                    }
                }
            });
            if (match.get() != null) return match.get();
            SystemClock.sleep(40);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Could not find review titled “" + title + "”.");
    }

    private static void clickReview(Instrumentation test, String title, String label) {
        View window = awaitWindow(test, title);
        onMain(test, () -> {
            View button = text(window, label);
            require(button != null && button.isShown() && button.isEnabled() && button.performClick(),
                    "Could not click “" + label + "” on “" + title + "”.");
        });
        test.waitForIdleSync();
    }

    private static View text(View root, String label) {
        if (root instanceof TextView value && label.contentEquals(value.getText())) return value;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = text(group.getChildAt(i), label);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static EditText input(View root) {
        if (root instanceof EditText found) return found;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                EditText found = input(group.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void onMain(Instrumentation test, Runnable action) {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        test.runOnMainSync(() -> {
            try { action.run(); }
            catch (Throwable error) { failure.set(error); }
        });
        if (failure.get() != null) throw new AssertionError("Machine pairing review fixture failed.", failure.get());
    }

    private static void require(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }
}
