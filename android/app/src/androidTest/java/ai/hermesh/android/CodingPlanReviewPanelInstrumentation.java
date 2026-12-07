package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.text.Spanned;
import android.text.style.ClickableSpan;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.HermeshUi.*;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

final class CodingPlanReviewPanelInstrumentation {
    private static final Instant NOW = Instant.parse("2026-12-05T00:00:00Z");
    private static final String TITLE = "Fixture delivery plan";
    private static final String SOURCE = "# Add native preview\n\n[Reference](https://example.invalid)\n\n`fixture_symbol`";
    private record Sent(CodingPlanReviewPanel.Scope scope, boolean approve, String feedback, Consumer<Boolean> complete) {}

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        AtomicReference<Instant> time = new AtomicReference<>(NOW);
        boolean[] live = {true}, permitted = {false};
        CodingPlanReviewPanel panel = new CodingPlanReviewPanel(activity, ui, time::get);
        List<Sent> sent = new ArrayList<>();
        CodingPlanReviewPanel.Submit submit = (scope, approve, feedback, done) -> sent.add(new Sent(scope, approve, feedback, done));
        JSONObject plan = request(SOURCE, false);
        CodingPlanReviewPanel.Scope target = scope(plan, false);
        require(SessionAttachments.hash(("plan_1\0" + TITLE + "\0" + SOURCE).getBytes(StandardCharsets.UTF_8))
                .equals(target.planSha256()), "Expected the exact UTF-8 plan fingerprint.");
        LinearLayout[] parent = {null};
        AlertDialog[] dialog = {null};
        View[] card = {null};
        View[] longCard = {null};
        char[] large = new char[24_001];
        java.util.Arrays.fill(large, 'x');
        String exact = "First line.\n" + new String(large) + "\nLast line 😀";
        String full = ui.t("Full plan", "完整计划"), readFull = ui.t("Read full plan", "阅读完整计划");
        String approve = ui.t("Approve & Start", "批准并开始"), revise = ui.t("Request Changes", "请求修改");
        String send = ui.t("Send Feedback", "发送反馈"), cancel = ui.t("Cancel", "取消");
        try {
            onMain(test, () -> {
                parent[0] = ui.column();
                card[0] = panel.bind(target, "Fixture agent", true, plan, () -> live[0], () -> permitted[0], submit);
                require(card[0] != null, "The valid live plan did not bind.");
                ui.add(parent[0], card[0], MATCH, WRAP);
                dialog[0] = new AlertDialog.Builder(activity).setTitle("Inline plan fixture")
                        .setView(ui.scroll(parent[0])).show();
            });
            test.waitForIdleSync();
            onMain(test, () -> {
                View root = card[0];
                TextView title = (TextView) find(root, text(TITLE));
                TextView heading = (TextView) find(root, text("Add native preview"));
                TextView reference = (TextView) find(root, text("Reference"));
                require(root.isAttachedToWindow() && title != null && title.isAccessibilityHeading()
                                && heading != null && heading.isAccessibilityHeading() && reference != null
                                && (!(reference.getText() instanceof Spanned spans)
                                || spans.getSpans(0, spans.length(), ClickableSpan.class).length == 0)
                                && find(root, text(ui.t("Plan → Code", "计划 → 编码"))) != null,
                        "Plan was not presented inline with accessible headings and passive Markdown.");
                require(!button(root, approve).isEnabled() && button(root, revise).isEnabled(),
                        "Approval and revision lost independent availability.");
                verifyActions(ui, activity, button(root, approve), button(root, revise));
                click(root, revise);
                require(!button(root, send).isEnabled(), "Empty plan feedback is submittable.");
                edit(root).setText("Unsent text");
                click(root, cancel);
                require(find(root, view -> view instanceof EditText) == null && sent.isEmpty(),
                        "Cancel did not close inline feedback cleanly.");
                click(root, revise);
                require(edit(root).length() == 0, "Cancelled feedback leaked into a subsequent edit.");
                edit(root).setText("  Keep the implementation test local.  ");
                require(panel.bind(target, "Fixture agent", true, plan, () -> live[0], () -> permitted[0], submit) == root
                        && edit(root).length() > 0, "Repainting this exact plan dropped the feedback draft.");
                click(root, send);
                Sent change = sent.get(0);
                require(!change.approve && change.scope.equals(target) && "Keep the implementation test local.".equals(change.feedback)
                                && !button(root, send).isEnabled(),
                        "Feedback did not go once to the exact plan.");
                change.complete.accept(false);
                require(button(root, send).isEnabled() && edit(root).getText().toString().contains("implementation"),
                        "A failure discarded the retained feedback.");
                click(root, cancel);
                permitted[0] = true;
                panel.bind(target, "Fixture agent", true, plan, () -> live[0], () -> permitted[0], submit);
                click(root, approve);
                Sent approved = sent.get(1);
                require(approved.approve && approved.feedback.isEmpty() && approved.scope.equals(target)
                                && !button(root, approve).isEnabled(),
                        "Approval was not the explicit action on the displayed plan.");

                JSONObject parked = request(SOURCE + "\n\nA changed body.", true);
                CodingPlanReviewPanel.Scope parkedTarget = scope(parked, true);
                require(panel.bind(target, "Fixture agent", true, parked, () -> true, () -> true, submit) == null,
                        "The stale live scope accepted a changed parked plan.");
                View replacement = panel.bind(parkedTarget, "Fixture agent", true, parked,
                        () -> live[0], () -> permitted[0], submit);
                require(replacement != null && replacement != root, "A replacement plan reused stale draft state.");
                parent[0].removeAllViews();
                ui.add(parent[0], replacement, MATCH, WRAP);
                approved.complete.accept(true);
                require(find(replacement, text(ui.t("Plan approved.", "计划已批准。"))) == null
                                && find(replacement, text(ui.t("The agent is paused. Approving starts work in this session.",
                                "智能体已暂停。批准后会在此会话中开始工作。"))) != null,
                        "A stale receipt affected a newer plan, or the parked effect was not shown.");
                live[0] = false;
                panel.bind(parkedTarget, "Fixture agent", true, parked, () -> live[0], () -> permitted[0], submit);
                require(!button(replacement, approve).isEnabled() && !button(replacement, revise).isEnabled(),
                        "A detached live scope can still change a parked plan.");
                live[0] = true;
                time.set(NOW.plusSeconds(121));
                panel.bind(parkedTarget, "Fixture agent", true, parked, () -> live[0], () -> permitted[0], submit);
                require(!button(replacement, approve).isEnabled() && !button(replacement, revise).isEnabled()
                                && find(replacement, text(ui.t("This plan review expired.", "此计划审核已过期。"))) != null,
                        "Expired plan still has active actions.");
                button(replacement, approve).performClick();
                require(sent.size() == 2, "Expired action submitted despite being disabled.");

                time.set(NOW);
                JSONObject giant = request(exact, false);
                View limited = panel.bind(scope(giant, false), "Fixture agent", true, giant, () -> true, () -> true, submit);
                longCard[0] = limited;
                parent[0].removeAllViews();
                ui.add(parent[0], limited, MATCH, WRAP);
                require(!button(limited, approve).isEnabled() && button(limited, revise).isEnabled(),
                        "A long plan should require opening its own full text before approval.");
                click(limited, readFull);
            });
            inViewer(test, full, viewer -> {
                TextView words = (TextView) find(viewer, v -> v instanceof TextView label && label.isTextSelectable());
                require(words != null && !button(longCard[0], approve).isEnabled(), "Full review is not read-only.");
                String next = ui.t("Next page", "下一页");
                StringBuilder reviewed = new StringBuilder(words.getText());
                for (int i = 0; i < 100 && button(viewer, next).isEnabled(); i++) {
                    click(viewer, next);
                    reviewed.append(words.getText());
                }
                require(!button(viewer, next).isEnabled() && exact.contentEquals(reviewed),
                        "Paged full plan lost or changed some original text.");
                View close = viewer.findViewById(android.R.id.button1);
                require(close != null && close.performClick(), "Full plan did not offer a native Close action.");
            });
            test.waitForIdleSync();
            onMain(test, () -> {
                require(button(longCard[0], approve).isEnabled() && sent.size() == 2,
                        "Opening and closing this exact full plan did not enable explicit approval, or auto-submitted.");
                click(longCard[0], readFull);
                JSONObject changed = request(exact + "\nNewly changed.", false);
                View replacement = panel.bind(scope(changed, false), "Fixture agent", true, changed, () -> true, () -> true, submit);
                parent[0].removeAllViews();
                ui.add(parent[0], replacement, MATCH, WRAP);
                require(!button(replacement, approve).isEnabled(), "Readiness carried over to a different exact plan.");
            });
        } finally {
            onMain(test, () -> {
                panel.clear();
                if (dialog[0] != null) dialog[0].dismiss();
            });
        }
    }

    private static void verifyActions(HermeshUi ui, Activity activity, View primary, View secondary) {
        View actions = (View) primary.getParent();
        int free = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
        actions.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        actions.measure(View.MeasureSpec.makeMeasureSpec(ui.dp(560), View.MeasureSpec.EXACTLY), free);
        actions.layout(0, 0, actions.getMeasuredWidth(), actions.getMeasuredHeight());
        if (activity.getResources().getConfiguration().fontScale < 1.4f)
            require(secondary.getLeft() < primary.getLeft(), "Wide action row should put the secondary action first.");
        actions.measure(View.MeasureSpec.makeMeasureSpec(ui.dp(110), View.MeasureSpec.EXACTLY), free);
        actions.layout(0, 0, actions.getMeasuredWidth(), actions.getMeasuredHeight());
        require(primary.getTop() < secondary.getTop(), "Narrow action row should stack the primary action above the secondary.");
        actions.requestLayout();
    }

    private static void inViewer(Instrumentation test, String title, Consumer<View> operation) {
        long deadline = SystemClock.uptimeMillis() + 4000;
        boolean[] ready = {false};
        do {
            onMain(test, () -> {
                for (View window : WindowInspector.getGlobalWindowViews()) {
                    if (!window.isAttachedToWindow() || !window.isShown() || find(window, text(title)) == null
                            || find(window, view -> view instanceof TextView label && label.isTextSelectable()) == null) continue;
                    operation.accept(window);
                    ready[0] = true;
                    return;
                }
            });
            if (ready[0]) return;
            SystemClock.sleep(25);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Could not mount full plan viewer.");
    }

    private static JSONObject request(String body, boolean parked) {
        return fields("requestId", "request", "sessionId", "session", "runId", "run",
                "kind", "RUNTIME_REQUEST_KIND_PLAN_REVIEW", "status", "RUNTIME_REQUEST_STATUS_PENDING",
                "responseMode", parked ? "RESPONSE_MODE_RESUME_TURN" : "RESPONSE_MODE_LIVE_RPC",
                "expiresAt", NOW.plusSeconds(120).toString(), "planReview", fields("planId", "plan_1", "title", TITLE, "markdown", body));
    }

    private static CodingPlanReviewPanel.Scope scope(JSONObject plan, boolean parked) {
        return new CodingPlanReviewPanel.Scope("owner", "device", "machine", "session", "run", "request",
                parked, CodingPlanReviewPanel.fingerprint(plan));
    }

    private static EditText edit(View root) {
        View input = find(root, view -> view instanceof EditText);
        require(input instanceof EditText, "Missing inline feedback editor.");
        return (EditText) input;
    }

    private static View button(View root, String label) {
        View action = find(root, view -> view.isClickable() && text(label).test(view));
        require(action != null, "Missing action: " + label);
        return action;
    }

    private static void click(View root, String label) {
        View action = button(root, label);
        require(action.isEnabled() && action.performClick(), "Unexpected disabled action: " + label);
    }

    private static Predicate<View> text(String label) {
        return view -> view instanceof TextView text && label.contentEquals(text.getText());
    }

    private static View find(View root, Predicate<View> match) {
        if (match.test(root)) return root;
        if (root instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View child = find(group.getChildAt(i), match);
            if (child != null) return child;
        }
        return null;
    }

    private static void require(boolean valid, String message) { if (!valid) throw new AssertionError(message); }
}
