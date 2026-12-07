package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.HermeshUi.*;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

final class CodingQuestionPanelInstrumentation {
    private static final Instant TIME = Instant.parse("2026-12-01T00:00:00Z");
    private record Sent(CodingQuestionPanel.Scope scope, JSONObject answer, boolean declined, Consumer<Boolean> done) {}

    static void run(Instrumentation test, Activity activity) {
        HermeshUi ui = new HermeshUi(activity);
        AtomicReference<Instant> time = new AtomicReference<>(TIME);
        CodingQuestionPanel.Scope scope = new CodingQuestionPanel.Scope("owner", "device", "machine", "session", "run", "request");
        JSONObject survey = request(scope, new JSONArray()
                .put(question("q0", "An optional choice", true, false, false, option("Skip alternative")))
                .put(question("q1", "Choose a build flavor", false, false, false, option("Release")))
                .put(question("q2", "Choose checks", false, true, false, option("Lint"), option("Unit tests")))
                .put(question("q3", "Write or pick", false, false, true, option("Standard"))));
        List<Sent> submitted = new ArrayList<>();
        boolean[] live = {true};
        CodingQuestionPanel panel = new CodingQuestionPanel(activity, ui, time::get);
        CodingQuestionPanel.Submit submit = (target, answers, decline, completion) ->
                submitted.add(new Sent(target, answers, decline, completion));
        AlertDialog[] window = {null};
        LinearLayout[] parent = {null};
        View[] card = {null};
        String answer = ui.t("Answer", "提交答案"), decline = ui.t("Don’t Answer", "不回答");
        String previous = ui.t("Previous", "上一题"), next = ui.t("Next", "下一题");
        try {
            onMain(test, () -> {
                parent[0] = ui.column();
                card[0] = panel.bind(scope, "Fixture agent", survey, () -> live[0], submit);
                require(card[0] != null, "Question did not bind.");
                ui.add(parent[0], card[0], MATCH, WRAP);
                window[0] = new AlertDialog.Builder(activity).setTitle("Coding question fixture")
                        .setView(ui.scroll(parent[0])).show();
            });
            test.waitForIdleSync();
            onMain(test, () -> {
                View root = card[0];
                require(root.isAttachedToWindow()
                        && find(root, text("An optional choice")) != null
                        && find(root, text("Choose checks")) == null && find(root, text("1/4")) != null,
                        "Question panel did not mount exactly one item.");
                click(root, ui.t("Skip", "跳过"));
                require(find(root, text("2/4")) != null && !button(root, answer).isEnabled(),
                        "Skip did not advance or a required unanswered item is submittable.");
                click(root, "Release");
                require(find(root, text("3/4")) != null && submitted.isEmpty(), "Single choice did not advance locally.");
                click(root, "Unit tests");
                click(root, "Lint");
                click(root, ui.t("Continue", "继续"));
                click(root, "Standard");
                EditText text = (EditText) find(root, view -> view instanceof EditText);
                require(text != null, "A custom answer was not offered.");
                text.setText("  Build with feature flags  ");
                require(!((CompoundButton) button(root, "Standard")).isChecked(), "Text and a selected option coexist.");
                require(panel.bind(scope, "Fixture agent", survey, () -> live[0], submit) == root
                                && text.getText().toString().contains("feature flags"), "A repaint discarded the draft.");
                click(root, previous);
                require(((CompoundButton) button(root, "Lint")).isChecked()
                        && ((CompoundButton) button(root, "Unit tests")).isChecked(), "Returning to a previous step lost the choices.");
                click(root, next);
                require(button(root, answer).isEnabled() && submitted.isEmpty(), "A step tap submitted or form never enabled.");
                click(root, answer);
                Sent first = submitted.get(0);
                JSONArray checks = first.answer.optJSONObject("q2").optJSONArray("selectedOptions");
                JSONObject custom = first.answer.optJSONObject("q3");
                require(first.scope.equals(scope) && !first.declined && submitted.size() == 1 && first.answer.length() == 3
                                && "Release".equals(first.answer.optJSONObject("q1").optJSONArray("selectedOptions").optString(0))
                                && checks.length() == 2 && "Lint".equals(checks.optString(0)) && "Unit tests".equals(checks.optString(1))
                                && !custom.has("selectedOptions") && "Build with feature flags".equals(custom.optString("customText")),
                        "The submitted answer did not preserve exact IDs, labels, exclusivity or order.");
                button(root, answer).performClick();
                require(submitted.size() == 1, "A second in-flight tap submitted twice.");
                first.done.accept(false);
                require(((EditText) find(root, view -> view instanceof EditText)).getText().toString().contains("feature flags"),
                        "A failed send dropped the draft.");
                live[0] = false;
                panel.bind(scope, "Fixture agent", survey, () -> live[0], submit);
                require(!button(root, answer).isEnabled() && !button(root, decline).isEnabled(),
                        "A disconnected/non-authoritative request is still actionable.");
                live[0] = true;
                panel.bind(scope, "Fixture agent", survey, () -> live[0], submit);
                click(root, decline);
                Sent second = submitted.get(1);
                require(second.declined && second.answer.length() == 0, "Decline carried user answers.");
                CodingQuestionPanel.Scope newer = new CodingQuestionPanel.Scope("owner", "device", "machine", "session", "new-run", "new-request");
                JSONObject replacement = request(newer, new JSONArray().put(question("fresh", "New request", false, false, false)));
                View newCard = panel.bind(newer, "Fixture agent", replacement, () -> true, submit);
                require(newCard != null && newCard != root, "A new request reused the old card.");
                parent[0].removeAllViews();
                ui.add(parent[0], newCard, MATCH, WRAP);
                second.done.accept(true);
                require(((EditText) find(newCard, view -> view instanceof EditText)).length() == 0,
                        "A replacement request inherited an old answer.");
                time.set(TIME.plusSeconds(121));
                panel.bind(newer, "Fixture agent", replacement, () -> true, submit);
                require(find(newCard, text(ui.t("This question expired.", "此问题已过期。"))) != null
                                && !button(newCard, decline).isEnabled(), "Expiry did not close the form.");
                button(newCard, decline).performClick();
                require(submitted.size() == 2, "An expired question sent a response.");
                JSONObject secret = request(newer, new JSONArray().put(fields("id", "secret", "text", "Hidden", "secret", true)));
                require(panel.bind(newer, "Fixture agent", secret, () -> true, submit) == null,
                        "A secret question created a text entry.");
                time.set(TIME);
                JSONObject optional = request(newer, new JSONArray().put(question("optional", "Can be skipped", true, false, false)));
                View optionalCard = panel.bind(newer, "Fixture agent", optional, () -> true, submit);
                parent[0].removeAllViews();
                ui.add(parent[0], optionalCard, MATCH, WRAP);
                require(!button(optionalCard, answer).isEnabled() && button(optionalCard, decline).isEnabled(),
                        "An empty all-optional form may be declined but cannot send an empty answer.");
                CodingQuestionPanel.Scope parked = new CodingQuestionPanel.Scope(
                        newer.owner(), newer.device(), newer.machine(), newer.session(), newer.run(), newer.request(), true);
                JSONArray steps = new JSONArray()
                        .put(question("p0", "Review the earlier build", false, false, false, option("Reviewed")))
                        .put(question("p1", "Choose an output", false, false, false, option("Summary")));
                JSONObject parkedRequest = request(parked, steps);
                require(panel.bind(newer, "Fixture agent", parkedRequest, () -> true, submit) == null,
                        "A live scope offered actions for the same request in resume mode.");
                View parkedCard = panel.bind(parked, "Fixture agent", parkedRequest, () -> true, submit);
                require(parkedCard != null && parkedCard != optionalCard, "The parked request did not get its own draft.");
                parent[0].removeAllViews();
                ui.add(parent[0], parkedCard, MATCH, WRAP);
                String resume = ui.t("Answer and resume", "提交答案并继续");
                String declineAndResume = ui.t("Decline and resume", "不回答并继续");
                require(find(parkedCard, text(ui.t("Agent paused for your answer", "智能体已暂停，等待你的答案"))) != null
                                && find(parkedCard, text(ui.t("Submitting or declining resumes the agent in this session.",
                                "提交答案或选择不回答，都会让智能体在此会话中继续。"))) != null
                                && !button(parkedCard, resume).isEnabled() && button(parkedCard, declineAndResume).isEnabled(),
                        "The parked request did not disclose what answering or declining does.");
                click(parkedCard, "Reviewed");
                click(parkedCard, "Summary");
                require(find(parkedCard, text("2/2")) != null && submitted.size() == 2,
                        "The parked question should still use local steps without automatically resuming.");
                click(parkedCard, resume);
                Sent resumed = submitted.get(2);
                require(parked.equals(resumed.scope) && resumed.scope.resumeTurn() && !resumed.declined
                                && resumed.answer.length() == 2, "The answer did not use the parked scope and all selected steps.");
                resumed.done.accept(false);
                click(parkedCard, declineAndResume);
                Sent declinedParked = submitted.get(3);
                require(parked.equals(declinedParked.scope) && declinedParked.declined && declinedParked.answer.length() == 0,
                        "Declining did not preserve the resume scope or included prior draft answers.");
            });
        } finally {
            onMain(test, () -> {
                panel.clear();
                if (window[0] != null) window[0].dismiss();
            });
        }
    }

    private static JSONObject request(CodingQuestionPanel.Scope scope, JSONArray items) {
        return fields("sessionId", scope.session(), "runId", scope.run(), "requestId", scope.request(),
                "kind", "RUNTIME_REQUEST_KIND_USER_INPUT", "status", "RUNTIME_REQUEST_STATUS_PENDING",
                "responseMode", scope.resumeTurn() ? "RESPONSE_MODE_RESUME_TURN" : "RESPONSE_MODE_LIVE_RPC",
                "expiresAt", TIME.plusSeconds(120).toString(), "userInput", fields("questions", items));
    }

    private static JSONObject question(String id, String prompt, boolean optional, boolean multiple, boolean other, JSONObject... options) {
        return fields("id", id, "text", prompt, "optional", optional, "multiSelect", multiple, "allowOther", other,
                "options", new JSONArray(List.of(options)));
    }

    private static JSONObject option(String label) { return fields("id", "wire-option-id", "label", label); }

    private static Predicate<View> text(String label) { return view -> view instanceof TextView words && label.contentEquals(words.getText()); }
    private static View find(View root, Predicate<View> match) {
        if (match.test(root)) return root;
        if (root instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View hit = find(group.getChildAt(i), match);
            if (hit != null) return hit;
        }
        return null;
    }
    private static View button(View root, String label) {
        View target = find(root, view -> view.isClickable() && text(label).test(view));
        require(target != null, "Missing native button: " + label);
        return target;
    }
    private static void click(View root, String label) {
        View button = button(root, label);
        require(button.isEnabled() && button.performClick(), "Could not click: " + label);
    }
    private static void require(boolean valid, String message) { if (!valid) throw new AssertionError(message); }
}
