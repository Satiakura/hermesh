package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import static ai.hermesh.android.HermeshUi.MATCH;
import static ai.hermesh.android.HermeshUi.WRAP;
import static ai.hermesh.android.HerService.fields;
import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Mounts request history and the live response area from the same conversation projection. */
final class CodingRequestOutcomeInstrumentation {
    private static final String SESSION = "s_request_outcomes", MACHINE = "m_fixture";
    private static final String RUN = "run-question", NEXT_RUN = "run-next";
    private static final String QUESTION = "Which fixture option should be used?";
    private static final String LABEL = "Use the reviewed fixture";
    private static final String TEXT = "Normal follow-up from the owner";
    private static final String SECRET_PROMPT = "Private fixture prompt", SECRET_VALUE = "secret-fixture-marker";
    private static final String NEXT_PROMPT = "What should the fixture do next?";
    private static final String PENDING = "RUNTIME_REQUEST_STATUS_PENDING", RESOLVED = "RUNTIME_REQUEST_STATUS_RESOLVED";
    private static final String QUESTION_KIND = "RUNTIME_REQUEST_KIND_USER_INPUT";

    static void run(Instrumentation test, Activity activity) {
        Fixture[] mounted = {null};
        try {
            onMain(test, () -> mounted[0] = new Fixture(activity));
            test.waitForIdleSync();
            onMain(test, () -> {
                Fixture f = mounted[0];
                check(f.dialog.isShowing() && f.transcript.isAttachedToWindow(), "The actual transcript was not mounted");
                f.conversation.resetTail(fields("session", fields("sessionId", SESSION, "machineId", MACHINE),
                        "items", rows(anchor("question-item", "question", RUN, 100)),
                        "requests", rows(question("question", SESSION, RUN, PENDING, QUESTION))), true);
                f.refresh();
                check(f.outcomes.length() == 0 && f.transcript.getChildCount() == 0
                                && contains(f.pending, QUESTION),
                        "The pending question must appear only in the live request area");

                JSONObject answered = answer("question", SESSION, RUN, QUESTION, true);
                f.conversation.apply(fields("sessionId", "foreign-session", "seq", "110", "type", "request.resolved", "request", answered));
                f.refresh();
                check(f.outcomes.length() == 0 && contains(f.pending, QUESTION),
                        "A foreign session's delta must not settle the live question");
                f.conversation.apply(fields("sessionId", SESSION, "seq", "111", "type", "request.resolved", "request", answered));
                f.refresh();
                View card = f.timeline.get("question-item");
                check(card != null && contains(card, f.answered) && contains(card, QUESTION) && contains(card, LABEL)
                                && contains(card, TEXT) && !clickable(card)
                                && f.snapshot.optJSONArray("requests").length() == 0 && f.pending.getChildCount() == 0,
                        "The same-id terminal delta must replace live actions with a read-only result at the exact original anchor");
                noPrivateResult(f);

                JSONObject secret = fields("requestId", "secret", "sessionId", SESSION, "runId", RUN,
                        "kind", "RUNTIME_REQUEST_KIND_SECRET_INPUT", "status", RESOLVED,
                        "secretInput", fields("label", SECRET_PROMPT, "reason", SECRET_VALUE),
                        "resolvedAnswers", fields("engine-key", fields("customText", SECRET_VALUE)));
                f.add(anchor("secret-item", "secret", RUN, 112), secret, 112);
                f.add(anchor("foreign-item", "foreign", RUN, 113),
                        answer("foreign", "foreign-session", RUN, "Another session's question", false), 113);
                f.add(anchor("other-run-item", "other-run", RUN, 114),
                        answer("other-run", SESSION, NEXT_RUN, "Another run's question", false), 114);
                f.add(anchor("approved-item", "plan-approved", RUN, 115),
                        plan("plan-approved", "Fixture implementation plan", "APPROVAL_DECISION_ACCEPT_ONCE"), 115);
                f.add(anchor("revision-item", "plan-revision", RUN, 116),
                        plan("plan-revision", "Fixture revision plan", "APPROVAL_DECISION_DECLINE"), 116);
                f.add(anchor("next-item", "next", NEXT_RUN, 117),
                        question("next", SESSION, NEXT_RUN, PENDING, NEXT_PROMPT), 117);
                f.refresh();
                check(f.outcomes.length() == 3 && !f.outcomes.has("secret-item")
                                && !f.outcomes.has("foreign-item") && !f.outcomes.has("other-run-item")
                                && !contains(f.transcript, "Another session's question")
                                && !contains(f.transcript, "Another run's question"),
                        "Only exact terminal questions and plans can settle anchors in this conversation");
                View accepted = f.timeline.get("approved-item"), revision = f.timeline.get("revision-item");
                check(contains(accepted, f.eyebrow("Plan approved", "计划已批准"))
                                && contains(accepted, "Fixture implementation plan") && !clickable(accepted)
                                && contains(revision, f.eyebrow("Changes requested", "已请求修改计划"))
                                && contains(revision, "Fixture revision plan") && !clickable(revision),
                        "Plan approval and a request for changes must be separate read-only results");
                f.assertNextPending();
                noPrivateResult(f);

                // The page overlaps a live anchor and contains an older terminal copy of its
                // request. It can fill history without replacing the exact current pending row.
                JSONObject earlier = anchor("earlier-item", "earlier", "run-earlier", 40);
                f.conversation.addEarlier(rows(earlier, anchor("next-item", "next", NEXT_RUN, 41)),
                        rows(answer("earlier", SESSION, "run-earlier", "What did the older fixture ask?", false),
                                answer("next", SESSION, NEXT_RUN, "Stale earlier copy of the active question", false)),
                        false, 100);
                f.refresh();
                View older = f.timeline.get("earlier-item");
                check(f.snapshot.optJSONArray("items").optJSONObject(0).optString("itemId").equals("earlier-item")
                                && f.transcript.getChildAt(0) == older
                                && contains(older, f.answered) && contains(older, "What did the older fixture ask?")
                                && contains(older, LABEL) && contains(older, TEXT) && !clickable(older)
                                && !contains(f.transcript, "Stale earlier copy of the active question"),
                        "Earlier terminal requests must repopulate their own chronological anchors only");
                f.assertNextPending();

                JSONObject legacy = question("legacy", SESSION, RUN, RESOLVED, "Legacy fixture");
                JSONObject option = legacy.optJSONObject("userInput").optJSONArray("questions").optJSONObject(0);
                put(option, "options", rows(fields("id", "legacy-choice")));
                put(legacy, "resolvedAnswers", fields("main", fields("selectedOptions", new JSONArray().put("legacy-choice"))));
                f.add(anchor("legacy-item", "legacy", RUN, 118), legacy, 118);
                f.add(anchor("expired-item", "expired", RUN, 119),
                        question("expired", SESSION, RUN, "RUNTIME_REQUEST_STATUS_EXPIRED", "Expired fixture"), 119);
                f.refresh();
                check(contains(f.timeline.get("legacy-item"), f.answered)
                                && contains(f.timeline.get("legacy-item"), "legacy-choice")
                                && contains(f.timeline.get("expired-item"), f.eyebrow("Question expired", "提问已过期")),
                        "Older host results derive status and still show the original option label fallback");
                f.assertNextPending();
            });
        } finally {
            onMain(test, () -> { if (mounted[0] != null) mounted[0].dialog.dismiss(); });
        }
    }

    private static final class Fixture {
        final HermeshUi ui;
        final AlertDialog dialog;
        final LinearLayout transcript, pending;
        final TranscriptViews views;
        final RequestsUi requests;
        final String answered;
        final HermeshClient.Conversation conversation = new HermeshClient.Conversation(SESSION, MACHINE, 1);
        final Map<String, View> timeline = new LinkedHashMap<>();
        JSONObject snapshot, outcomes;

        Fixture(Activity activity) {
            ui = new HermeshUi(activity);
            answered = eyebrow("Question answered", "提问已回答");
            views = new TranscriptViews(ui);
            requests = new RequestsUi(activity, ui, null, unused -> feedback -> {
                throw new AssertionError("Reading a historical request must not send plan feedback");
            });
            LinearLayout body = ui.column();
            transcript = ui.column();
            pending = ui.column();
            ui.add(body, transcript, MATCH, WRAP);
            ui.add(body, pending, MATCH, WRAP);
            dialog = new AlertDialog.Builder(activity).setTitle("Coding request history fixture").setView(ui.scroll(body)).show();
        }

        String eyebrow(String en, String zh) { return ui.t(en, zh).toUpperCase(Locale.ROOT); }

        void add(JSONObject item, JSONObject request, long seq) {
            conversation.apply(fields("sessionId", SESSION, "seq", Long.toString(seq), "item", item, "request", request));
        }

        void refresh() {
            snapshot = conversation.snapshot();
            outcomes = snapshot.optJSONObject("requestOutcomes");
            timeline.clear();
            transcript.removeAllViews();
            pending.removeAllViews();
            JSONArray items = snapshot.optJSONArray("items"), live = snapshot.optJSONArray("requests");
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                String id = item.optString("itemId");
                View view = views.item(item, outcomes.optJSONObject(id));
                if (view != null) {
                    timeline.put(id, view);
                    ui.add(transcript, view, MATCH, WRAP);
                }
            }
            for (int i = 0; i < live.length(); i++) {
                View card = requests.card(live.optJSONObject(i), true);
                if (card != null) ui.add(pending, card, MATCH, WRAP);
            }
        }

        void assertNextPending() {
            JSONArray active = snapshot.optJSONArray("requests");
            View action = find(pending, ui.t("Answer", "回答"));
            check(active.length() == 1 && "next".equals(active.optJSONObject(0).optString("requestId"))
                            && !outcomes.has("next-item") && !contains(transcript, NEXT_PROMPT)
                            && contains(pending, NEXT_PROMPT) && action != null && action.isEnabled() && action.isClickable(),
                    "The newer pending question must retain its only real Answer control");
        }
    }

    private static JSONObject anchor(String id, String request, String run, long seq) {
        return fields("itemId", id, "requestId", request, "runId", run, "sessionId", SESSION,
                "kind", "TURN_ITEM_KIND_RUNTIME_REQUEST", "seq", Long.toString(seq));
    }

    private static JSONObject question(String id, String session, String run, String status, String prompt) {
        return fields("requestId", id, "sessionId", session, "runId", run, "kind", QUESTION_KIND, "status", status,
                "userInput", fields("questions", rows(fields("id", "main", "text", prompt,
                        "options", rows(fields("label", LABEL))))));
    }

    private static JSONObject answer(String id, String session, String run, String prompt, boolean withSecretItem) {
        JSONObject request = question(id, session, run, RESOLVED, prompt);
        JSONObject answers = fields("main", fields("selectedOptions", new JSONArray().put(LABEL).put("Unlisted fixture label"),
                "customText", TEXT));
        if (withSecretItem) {
            request.optJSONObject("userInput").optJSONArray("questions").put(fields("id", "engine-key",
                    "text", SECRET_PROMPT, "secret", true, "options", rows(fields("label", SECRET_VALUE))));
            put(answers, "engine-key", fields("selectedOptions", new JSONArray().put(SECRET_VALUE), "customText", SECRET_VALUE));
        }
        put(request, "questionResolution", "QUESTION_RESOLUTION_ANSWERED");
        put(request, "resolvedAnswers", answers);
        return request;
    }

    private static JSONObject plan(String id, String title, String decision) {
        return fields("requestId", id, "sessionId", SESSION, "runId", RUN, "status", RESOLVED,
                "kind", "RUNTIME_REQUEST_KIND_PLAN_REVIEW", "resolvedDecision", decision,
                "planReview", fields("title", title));
    }

    private static JSONArray rows(JSONObject... values) {
        JSONArray result = new JSONArray();
        for (JSONObject value : values) result.put(value);
        return result;
    }

    private static void put(JSONObject object, String key, Object value) {
        try { object.put(key, value); }
        catch (org.json.JSONException invalid) { throw new AssertionError(invalid); }
    }

    private static void noPrivateResult(Fixture f) {
        for (String suppressed : new String[]{SECRET_PROMPT, SECRET_VALUE, "Unlisted fixture label"}) {
            check(!f.outcomes.toString().contains(suppressed) && !contains(f.transcript, suppressed),
                    "Private or unlisted answer content crossed into the read-only transcript");
        }
    }

    private static boolean contains(View view, String label) { return find(view, label) != null; }

    private static View find(View view, String label) {
        if (view == null || view.getVisibility() != View.VISIBLE) return null;
        if (view instanceof TextView text && label.contentEquals(text.getText())) return view;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View child = find(group.getChildAt(i), label);
            if (child != null) return child;
        }
        return null;
    }

    private static boolean clickable(View view) {
        if (view == null) return false;
        if (view.isClickable()) return true;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++)
            if (clickable(group.getChildAt(i))) return true;
        return false;
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
