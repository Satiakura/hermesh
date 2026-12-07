package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.Button;
import android.widget.RadioButton;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** The notification review itself has no authority to send until its real controls are used. */
final class CodingNoticeAnswerInstrumentation {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String DEVICE = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String MACHINE = "m_cccccccccccccccccccccccc";
    private static final String SESSION = "s_0ddddddddddddddddddddddddd", RUN = "run-notice", REQUEST = "request-notice";
    private static final String ITEM = "q1", QUESTION = "Which fixture is preferred?";
    private static final String FIRST = "Short fixture", SECOND = "Detailed fixture";

    private record Review(CodingNoticeAnswer.Target target, BooleanSupplier lease, BiConsumer<JSONObject, String> completion) {}
    private record Answer(CodingNoticeAnswer.Target target, HerCodingQuickAnswer.Offer offer, String label,
                          BooleanSupplier lease, BiConsumer<JSONObject, String> completion) {}

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        String title = ui.t("Review coding question", "查看编码提问");
        String send = ui.t("Send answer", "发送答案");
        String open = ui.t("Open session", "打开会话");
        String sent = ui.t("Answer sent.", "答案已发送。");
        String uncertain = ui.t("Could not confirm the answer. Open the session to check before retrying.",
                "无法确认答案是否已送达。请先打开会话核对。");
        String unavailable = ui.t("This question is no longer available here. Open the session to continue.",
                "无法在这里回答这条提问。请打开会话继续。");
        AtomicBoolean current = new AtomicBoolean(true);
        List<Review> reviews = new ArrayList<>();
        List<Answer> answers = new ArrayList<>();
        List<CodingNoticeAnswer.Target> opened = new ArrayList<>();
        CodingNoticeAnswer panel = new CodingNoticeAnswer(activity, ui, new CodingNoticeAnswer.Calls() {
            @Override public void review(CodingNoticeAnswer.Target target, BooleanSupplier lease,
                                         BiConsumer<JSONObject, String> result) {
                check(lease.getAsBoolean(), "Review should have a live notification lease");
                reviews.add(new Review(target, lease, result));
            }

            @Override public void answer(CodingNoticeAnswer.Target target, HerCodingQuickAnswer.Offer offer, String label,
                                         BooleanSupplier lease, BiConsumer<JSONObject, String> result) {
                check(lease.getAsBoolean(), "Send should have a live notification lease");
                answers.add(new Answer(target, offer, label, lease, result));
            }
        });
        CodingNoticeAnswer.Target target = target(Instant.now().getEpochSecond() + 120);
        JSONObject live = fields("machineId", MACHINE, "online", true,
                "status", fields("abilities", new JSONArray().put("session_quick_coding_answer")));
        Runnable openSession = () -> opened.add(target);
        try {
            onMain(test, () -> {
                check(!panel.open(target(Instant.now().getEpochSecond() - 1), () -> live, current::get, openSession)
                                && reviews.isEmpty(), "An expired notification cannot even look up its question");
                check(panel.open(target, () -> live, current::get, openSession), "Mounted notice review did not open");
                check(last(reviews).target().equals(target) && reviews.size() == 1 && answers.isEmpty(),
                        "Opening a notice only reads the exact target");
                last(reviews).completion().accept(waiting("new-request"), null);
            });
            View fallback = awaitButton(test, title, unavailable, android.R.id.button3, open);
            onMain(test, () -> {
                View root = fallback.getRootView();
                View submit = findButton(root, send);
                if (submit == null) submit = root.findViewById(android.R.id.button1);
                check(text(root, FIRST) == null && (submit == null || !submit.isShown() || !submit.isEnabled())
                        && answers.isEmpty(), "A replaced question cannot supply selectable answers");
                check(fallback.isShown() && fallback.isEnabled() && fallback.performClick(),
                        "The unavailable question must still offer opening its session");
            });
            test.waitForIdleSync();
            onMain(test, () -> {
                check(opened.equals(List.of(target)) && answers.isEmpty(), "Open session must navigate without sending");
                check(panel.open(target, () -> live, current::get, openSession), "Profile race review did not open");
                Review stale = last(reviews);
                current.set(false);
                stale.completion().accept(waiting(REQUEST), null);
                check(!stale.lease().getAsBoolean() && answers.isEmpty(), "Old-workspace readback must revoke its review");
                current.set(true);
            });
            await(test, title, null);

            // Let the entered review visibly present a choice, then let the actual notice lease expire.
            long[] expiresAt = {0};
            onMain(test, () -> {
                expiresAt[0] = Instant.now().getEpochSecond() + 3;
                check(panel.open(target(expiresAt[0]), () -> live, current::get, openSession), "Short-lived review did not open");
                last(reviews).completion().accept(waiting(REQUEST), null);
            });
            View expiringSend = awaitButton(test, title, QUESTION, android.R.id.button1, send);
            onMain(test, () -> {
                choose(expiringSend.getRootView(), SECOND);
                check(expiringSend.isEnabled() && last(reviews).lease().getAsBoolean(),
                        "The selected option should be actionable before the lease expires");
            });
            SystemClock.sleep(Math.max(0, expiresAt[0] * 1000 - System.currentTimeMillis()) + 30);
            onMain(test, () -> {
                expiringSend.performClick();
                check(!last(reviews).lease().getAsBoolean() && answers.isEmpty(),
                        "An expired notice cannot send the previously selected answer");
                panel.refresh();
            });
            await(test, title, null);

            for (boolean right : new boolean[]{false, true}) {
                onMain(test, () -> {
                    check(panel.open(target, () -> live, current::get, openSession), "Live notice review did not reopen");
                    last(reviews).completion().accept(waiting(REQUEST), null);
                });
                View submit = awaitButton(test, title, QUESTION, android.R.id.button1, send);
                onMain(test, () -> {
                    int alreadySent = answers.size();
                    View root = submit.getRootView();
                    check(!submit.isEnabled() && !radio(root, FIRST).isChecked() && !radio(root, SECOND).isChecked(),
                            "Neither a fetched question nor a default selection can send");
                    choose(root, SECOND);
                    check(submit.isShown() && submit.isEnabled() && answers.size() == alreadySent,
                            "Selecting a radio only stages the answer");
                    check(submit.performClick(), "The selected answer must have a real Send action");
                    submit.performClick();
                    Answer answer = last(answers);
                    check(answers.size() == alreadySent + 1 && !submit.isEnabled() && answer.target().equals(target)
                                    && answer.offer().equals(new HerCodingQuickAnswer.Offer(MACHINE, SESSION, RUN,
                                            REQUEST, ITEM, QUESTION, List.of(FIRST, SECOND)))
                                    && SECOND.equals(answer.label()), "One explicit Send must submit exactly the reviewed option and scope");
                    answer.completion().accept(receipt(right ? SECOND : FIRST), null);
                    submit.performClick();
                    check(answers.size() == alreadySent + 1 && !submit.isEnabled(),
                            "Closed confirmation cannot send again after a response");
                });
                await(test, title, right ? sent : uncertain);
                if (!right) onMain(test, () -> check(window(title, sent) == null,
                        "A receipt for a different option cannot report success"));
            }
        } finally {
            onMain(test, panel::dismiss);
        }
    }

    private static CodingNoticeAnswer.Target target(long expiry) {
        return new CodingNoticeAnswer.Target(OWNER, DEVICE, MACHINE, SESSION, REQUEST, expiry);
    }

    private static JSONObject waiting(String request) {
        var choices = new JSONArray().put(fields("label", FIRST)).put(fields("label", SECOND));
        var item = fields("id", ITEM, "text", QUESTION, "options", choices);
        var pending = fields("questionId", request, "localAnswerAvailable", true, "scopedQuickAnswerAvailable", true,
                "items", new JSONArray().put(item));
        return fields("session", fields("sessionId", SESSION, "machineId", MACHINE, "agent", "codex",
                "status", "SESSION_STATUS_WAITING_INPUT", "activeRunId", RUN, "pendingRequestId", request,
                "progress", fields("pendingQuestion", pending)));
    }

    private static JSONObject receipt(String label) {
        return fields("session", fields("sessionId", SESSION, "machineId", MACHINE),
                "request", fields("sessionId", SESSION, "runId", RUN, "requestId", REQUEST,
                        "kind", "RUNTIME_REQUEST_KIND_USER_INPUT", "status", "RUNTIME_REQUEST_STATUS_RESOLVED",
                        "questionResolution", "QUESTION_RESOLUTION_ANSWERED",
                        "resolvedAnswers", fields(ITEM, fields("selectedOptions", new JSONArray().put(label)))));
    }

    private static <T> T last(List<T> rows) {
        check(!rows.isEmpty(), "Expected a recorded review or answer");
        return rows.get(rows.size() - 1);
    }

    private static void choose(View root, String label) {
        RadioButton choice = radio(root, label);
        choice.performClick();
        check(choice.isChecked(), "Radio did not select " + label);
    }

    private static RadioButton radio(View root, String label) {
        View result = text(root, label);
        check(result instanceof RadioButton, "Missing actual radio for " + label);
        return (RadioButton) result;
    }

    private static Button findButton(View view, String label) {
        if (view instanceof Button button && label.contentEquals(button.getText())) return button;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                Button child = findButton(group.getChildAt(i), label);
                if (child != null) return child;
            }
        }
        return null;
    }

    private static View window(String title, String body) {
        List<View> roots = WindowInspector.getGlobalWindowViews();
        View mounted = null;
        for (int i = roots.size() - 1; i >= 0; i--) {
            View root = roots.get(i);
            if (!root.isAttachedToWindow() || text(root, title) == null || (body != null && text(root, body) == null)) continue;
            if (root.hasWindowFocus()) return root;
            if (mounted == null) mounted = root;
        }
        return mounted;
    }

    private static View awaitButton(Instrumentation test, String title, String body, int id, String label) {
        long end = SystemClock.uptimeMillis() + 5000;
        View[] found = {null};
        String[] last = {""};
        do {
            onMain(test, () -> {
                View root = window(title, body);
                if (root == null) {
                    last[0] = "no mounted window with the expected title and body";
                    return;
                }
                View standard = root.findViewById(id);
                found[0] = standard instanceof Button button && label.contentEquals(button.getText())
                        ? button : findButton(root, label);
                last[0] = "focus=" + root.hasWindowFocus() + ", standard button="
                        + (standard instanceof TextView text ? text.getText() : standard);
            });
            if (found[0] != null) return found[0];
            SystemClock.sleep(25);
        } while (SystemClock.uptimeMillis() < end);
        throw new AssertionError("Missing " + label + " in " + title + " at " + body + " (" + last[0] + ")");
    }

    private static View text(View view, String label) {
        if (view == null || !view.isShown()) return null;
        if (view instanceof TextView text && label.contentEquals(text.getText())) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = text(group.getChildAt(i), label);
                if (child != null) return child;
            }
        }
        return null;
    }

    private static void await(Instrumentation test, String title, String label) {
        long end = SystemClock.uptimeMillis() + 5000;
        boolean[] found = {false};
        do {
            onMain(test, () -> found[0] = label == null ? window(title, null) == null : window(title, label) != null);
            if (found[0]) return;
            SystemClock.sleep(25);
        } while (SystemClock.uptimeMillis() < end);
        throw new AssertionError(label == null ? "The review dialog stayed open" : "Missing in " + title + ": " + label);
    }

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }
}
