package ai.hermesh.android;

import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.graphics.Rect;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static ai.hermesh.android.SessionModelInstrumentation.onMain;

/** Real Her transcript and cards over a private stream/world fixture; no native connection or app navigation. */
final class HerCodingSessionInstrumentation {
    private static final String OWNER = "o_aaaaaaaaaaaaaaaaaaaaaaaa", OTHER_OWNER = "o_dddddddddddddddddddddddd";
    private static final String DEVICE = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String OTHER_DEVICE = "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee";
    private static final String HER = "m_cccccccccccccccccccccccc", CODING = "m_ffffffffffffffffffffffff";
    private static final String OTHER_HOST = "m_gggggggggggggggggggggggg";
    private static final String SESSION = "s_01arz3ndektsv4rrffq69g5fav";
    private static final String OTHER_SESSION = "s_01arz3ndektsv4rrffq69g5fax";
    private static final String NAMED = "s_01arz3ndektsv4rrffq69g5fay";
    private static final String MAIN_NATIVE = "her-native-main", NAMED_NATIVE = "her-native-named";
    private static final String DIRECT = "Fix pagination in the dashboard", WRAPPED = "Review the archive index";
    private static final String UNAVAILABLE = "Unknown build workspace";
    private static final String QUESTION = "How detailed should the archive report be?";
    private static final String SHORT = "Short update", DETAILED = "Detailed report";
    private static final String RUN = "run_01arz3ndektsv4rrffq69g5faa", REQUEST = "req_01arz3ndektsv4rrffq69g5fab";
    private static final String NEWS_SESSION = "s_ffffffff_01arz3ndektsv4rrffq69g5faz";
    private static final String NEWS_TITLE = "Synchronize the nightly fixture", REPORT = "The nightly fixture is ready.";

    private record Navigation(String owner, String device, String session, String machine) {}
    private record QuickAttempt(HerReplyDraft.Target source, HerCodingQuickAnswer.Offer offer,
                                String label, Consumer<Boolean> completion) {}

    static void run(Instrumentation test, Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        List<Navigation> opened = new ArrayList<>();
        List<List<String>> selections = new ArrayList<>();
        AtomicReference<HerPage> ref = new AtomicReference<>();
        AtomicReference<Dialog> window = new AtomicReference<>();
        AtomicReference<HerChatGptAuth> chatAuth = new AtomicReference<>();
        AtomicReference<View> oldMainAction = new AtomicReference<>(), oldWorkspaceAction = new AtomicReference<>();
        JSONObject firstWorld = world(OWNER, DEVICE);
        JSONObject otherWorld = world(OTHER_OWNER, OTHER_DEVICE);
        JSONObject direct = snapshot("", MAIN_NATIVE, call("exact", false),
                receipt("exact", "exact", "session_start", false, SESSION, CODING, DIRECT));
        JSONObject wrapped = snapshot("", MAIN_NATIVE, call("via-wrapper", true),
                receipt("via-wrapper", "via-wrapper", "call_tool", false, OTHER_SESSION, CODING, WRAPPED));
        JSONObject named = snapshot(NAMED, NAMED_NATIVE, call("same-destination", true),
                receipt("same-destination", "same-destination", "call_tool", false, OTHER_SESSION, CODING, WRAPPED));
        JSONObject unavailable = snapshot("", MAIN_NATIVE, call("wrong-machine", false),
                receipt("wrong-machine", "wrong-machine", "session_start", false, OTHER_SESSION, OTHER_HOST, UNAVAILABLE));
        JSONObject rejected = snapshot("", MAIN_NATIVE,
                call("failed", false), receipt("failed", "failed", "session_start", true, SESSION, CODING, DIRECT),
                call("wrong-call", false), receipt("wrong-call", "other-call", "session_start", false, SESSION, CODING, DIRECT),
                call("wrong-tool", false), receipt("wrong-tool", "wrong-tool", "session_send", false, SESSION, CODING, DIRECT),
                call("duplicate", false), receipt("duplicate", "duplicate", "session_start", false, OTHER_SESSION, CODING, WRAPPED),
                receipt("duplicate", "duplicate", "session_start", false, OTHER_SESSION, CODING, WRAPPED));
        JSONObject repeatedSession = snapshot("", MAIN_NATIVE,
                call("first-start", false), receipt("first-start", "first-start", "session_start", false, SESSION, CODING, DIRECT),
                call("second-start", true), receipt("second-start", "second-start", "call_tool", false, SESSION, CODING, DIRECT));

        try {
            onMain(test, () -> {
                HerChatGptAuth auth = new HerChatGptAuth(activity, ui, ignored -> false, () -> {},
                        (method, args, timeout) -> { throw new AssertionError("Unexpected sign-in request"); },
                        url -> { throw new AssertionError("Unexpected browser launch"); }, notice -> {});
                chatAuth.set(auth);
                HerPage page = new HerPage(activity, () -> { throw new AssertionError("Unexpected environment action"); },
                        null, auth, picker -> { throw new AssertionError("Unexpected skill archive picker"); },
                        picker -> { throw new AssertionError("Unexpected composer file picker"); },
                        (owner, device, session, machine) -> opened.add(new Navigation(owner, device, session, machine)),
                        (machine, session) -> selections.add(List.of(machine, session)));
                ref.set(page);
                Dialog dialog = new Dialog(activity);
                window.set(dialog);
                dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
                dialog.setContentView(page.view());
                dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
                dialog.show();
                dialog.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
                page.showSession(firstWorld, HER, "");
                page.onHerState(direct);
            });
            test.waitForIdleSync();
            onMain(test, () -> {
                HerPage page = ref.get();
                check(found(page.view(), ui.t("Running", "运行中")).size() == 1,
                        "A successful direct result should show the current coding status");
                View action = visibleAction(page.view(), DIRECT);
                check(opened.isEmpty() && action.performClick() && opened.equals(
                        List.of(new Navigation(OWNER, DEVICE, SESSION, CODING))),
                        "A real card should open the exact trusted coding session on its own host");
                page.onHerState(unavailable);
            });
            test.waitForIdleSync();
            onMain(test, () -> {
                HerPage page = ref.get();
                List<TextView> card = found(page.view(), UNAVAILABLE);
                check(card.size() == 1 && found(page.view(), ui.t("Session unavailable", "会话不可用")).size() == 1
                                && actionIn(card.get(0), page.view()) == null && opened.size() == 1,
                        "The same session ID on a different host cannot supply an action or a replacement status");
                page.onHerState(rejected);
                check(found(page.view(), DIRECT).isEmpty() && found(page.view(), WRAPPED).isEmpty()
                                && found(page.view(), ui.t("Session unavailable", "会话不可用")).isEmpty(),
                        "Fail closed on failed, mismatched, or duplicate receipt evidence");
                page.onHerState(repeatedSession);
                check(found(page.view(), DIRECT).size() == 1, "Repeated valid starts of one exact session should not duplicate its card");
                page.onHerState(wrapped);
            });
            test.waitForIdleSync();
            onMain(test, () -> {
                HerPage page = ref.get();
                View action = visibleAction(page.view(), WRAPPED);
                check(action.performClick() && opened.size() == 2
                                && opened.get(1).equals(new Navigation(OWNER, DEVICE, OTHER_SESSION, CODING)),
                        "A supported call_tool wrapper opens only the exact coding session in its receipt");
                oldMainAction.set(action);
                page.showSession(firstWorld, HER, NAMED);
                page.onHerState(wrapped); // late callback still labeled as the old main selection
                check(found(page.view(), WRAPPED).isEmpty(), "A late main frame cannot appear in a newly selected Her conversation");
                page.onHerState(named);
            });
            test.waitForIdleSync();
            onMain(test, () -> {
                HerPage page = ref.get();
                View action = visibleAction(page.view(), WRAPPED);
                check(action != oldMainAction.get(), "Selection should replace the old card view");
                oldMainAction.get().performClick();
                check(opened.size() == 2 && action.performClick() && opened.size() == 3
                                && opened.get(2).equals(new Navigation(OWNER, DEVICE, OTHER_SESSION, CODING)),
                        "An old card can no longer act after the Her conversation changes");
                oldWorkspaceAction.set(action);
                page.showSession(otherWorld, HER, NAMED);
                page.onHerState(named);
            });
            test.waitForIdleSync();
            onMain(test, () -> {
                HerPage page = ref.get();
                View action = visibleAction(page.view(), WRAPPED);
                check(action != oldWorkspaceAction.get(), "Workspace change should replace the old card view");
                oldWorkspaceAction.get().performClick();
                check(opened.size() == 3 && action.performClick() && opened.size() == 4
                                && opened.get(3).equals(new Navigation(OTHER_OWNER, OTHER_DEVICE, OTHER_SESSION, CODING)),
                        "An old card must not act in another workspace even when it holds the same session pair");
                check(selections.equals(List.of(List.of(HER, ""), List.of(HER, NAMED), List.of(HER, NAMED))),
                        "The isolated stream selection received only the three explicit opens");
            });
            verifyQuestion(test, ref.get(), ui, opened);
            verifyNews(test, ref.get(), opened);
        } finally {
            onMain(test, () -> {
                if (ref.get() != null) ref.get().close();
                if (chatAuth.get() != null) chatAuth.get().close();
                if (window.get() != null) window.get().dismiss();
            });
        }
    }

    private static JSONObject world(String owner, String device) {
        return world(owner, device, new JSONObject(), session(OTHER_SESSION, CODING, WRAPPED, "codex", "SESSION_STATUS_IDLE"));
    }

    private static JSONObject world(String owner, String device, JSONObject capabilities, JSONObject wrapped) {
        JSONObject host = object("machineId", HER, "name", "Her fixture computer", "online", true,
                "her", object("enabled", true, "running", true, "modelReady", true));
        JSONObject coding = object("machineId", CODING, "name", "Coding fixture computer", "online", true,
                "status", capabilities);
        return object("status", object("initialized", true, "relayConnected", true, "ownerId", owner, "deviceKeyId", device),
                "machines", new JSONArray().put(host).put(coding), "sessions", new JSONArray()
                        .put(session(SESSION, CODING, DIRECT, "codex", "SESSION_STATUS_RUNNING"))
                        .put(wrapped)
                        .put(session(NAMED, HER, "Named fixture conversation", "her", "SESSION_STATUS_IDLE")));
    }

    private static void verifyQuestion(Instrumentation test, HerPage page, HermeshUi ui, List<Navigation> opened)
            throws JSONException {
        List<QuickAttempt> attempts = new ArrayList<>();
        String fallback = ui.t("Open to answer", "打开并回答");
        JSONObject legacy = waitingWorld(false, true, false), noMarker = waitingWorld(true, false, false);
        JSONObject multi = waitingWorld(true, true, true), quick = waitingWorld(true, true, false);
        onMain(test, () -> {
            page.setCodingQuickAnswer((source, offer, label, complete) ->
                    attempts.add(new QuickAttempt(source, offer, label, complete)));
            page.updateWorld(legacy);
        });
        test.waitForIdleSync();
        onMain(test, () -> {
            View root = page.view();
            check(found(root, QUESTION).size() == 1 && found(root, SHORT).isEmpty() && attempts.isEmpty(),
                    "An older host should preview the question without a quick answer");
            int count = opened.size();
            check(visibleText(root, fallback).performClick() && opened.size() == count + 1
                            && opened.get(count).equals(new Navigation(OTHER_OWNER, OTHER_DEVICE, OTHER_SESSION, CODING)),
                    "The fallback should open the same coding-session page without submitting an answer");
            page.updateWorld(noMarker);
            check(found(root, fallback).size() == 1 && found(root, SHORT).isEmpty(),
                    "A capable machine still needs an exact quick-answer readiness marker");
            page.updateWorld(multi);
            check(found(root, fallback).size() == 1 && found(root, QUESTION).size() == 1
                            && found(root, SHORT).isEmpty() && attempts.isEmpty(),
                    "A multi-select question must retain the fallback even on a capable host");
            page.updateWorld(quick);
        });
        test.waitForIdleSync();
        onMain(test, () -> {
            View root = page.view();
            check(found(root, QUESTION).size() == 1 && attempts.isEmpty(), "Showing an eligible question does not send an answer");
            TextView detailed = visibleText(root, DETAILED);
            check(detailed.performClick() && attempts.size() == 1, "A visible option should submit once");
            QuickAttempt attempt = attempts.get(0);
            check(attempt.source.equals(new HerReplyDraft.Target(OTHER_OWNER, OTHER_DEVICE, HER, NAMED,
                            "fixture-bot", NAMED_NATIVE, NAMED_NATIVE))
                            && attempt.offer.equals(new HerCodingQuickAnswer.Offer(CODING, OTHER_SESSION, RUN, REQUEST,
                                    "q1", QUESTION, List.of(SHORT, DETAILED)))
                            && DETAILED.equals(attempt.label),
                    "The request uses the exact reviewed source, offer, and selected label");
            detailed.performClick();
            check(attempts.size() == 1 && found(root, ui.t("Sending answer…", "正在发送回答…")).size() == 1
                            && !selectable(root, SHORT) && !selectable(root, DETAILED),
                    "Pending state cannot submit another answer to the same question");
            attempt.completion.accept(true);
            check(attempts.size() == 1 && found(root, ui.t("Answer sent", "已发送回答")).size() == 1
                            && !selectable(root, SHORT) && !selectable(root, DETAILED),
                    "A confirmed answer stays non-actionable until the world advances");
            page.updateWorld(world(OTHER_OWNER, OTHER_DEVICE));
            check(found(root, QUESTION).isEmpty() && found(root, SHORT).isEmpty()
                            && found(root, DETAILED).isEmpty() && found(root, ui.t("Answer sent", "已发送回答")).isEmpty()
                            && attempts.size() == 1,
                    "The new world status replaces the answered question");
        });
    }

    private static JSONObject waitingWorld(boolean supported, boolean ready, boolean multi) throws JSONException {
        JSONObject caps = object("abilities", supported ? new JSONArray().put("session_quick_coding_answer") : new JSONArray());
        JSONObject item = object("id", "q1", "text", QUESTION, "multiSelect", multi,
                "options", new JSONArray().put(object("label", SHORT)).put(object("label", DETAILED)));
        JSONObject waiting = session(OTHER_SESSION, CODING, WRAPPED, "codex", "SESSION_STATUS_WAITING_INPUT")
                .put("activeRunId", RUN).put("pendingRequestId", REQUEST).put("progress", object("pendingQuestion",
                        object("questionId", REQUEST, "localAnswerAvailable", true, "scopedQuickAnswerAvailable", ready,
                                "items", new JSONArray().put(item))));
        return world(OTHER_OWNER, OTHER_DEVICE, caps, waiting);
    }

    private static void verifyNews(Instrumentation test, HerPage page, List<Navigation> opened) {
        JSONObject workspace = world(OTHER_OWNER, OTHER_DEVICE);
        workspace.optJSONArray("sessions").put(session(NEWS_SESSION, CODING, NEWS_TITLE, "codex", "SESSION_STATUS_IDLE"));
        String markup = "<session_news session=\"" + NEWS_SESSION + "\" title=\"Forged news title\"/>";
        JSONObject spoof = object("type", "message", "message_id", "typed-markup", "message",
                object("role", "user", "content", new JSONArray().put(object("type", "text", "text", markup))));
        JSONObject typed = object("type", "message", "message_id", "authenticated-news",
                "mail", object("kind", "news", "from", object("id", NEWS_SESSION)), "message",
                object("role", "user", "content", new JSONArray().put(object("type", "text", "text", markup))));
        JSONObject sent = toolCall("reported-news", "send_to_user", object("text", REPORT));
        JSONObject sentReceipt = object("type", "tool_result", "call_id", "reported-news", "result",
                object("call_id", "reported-news", "tool_name", "send_to_user", "is_error", false));
        onMain(test, () -> {
            page.updateWorld(workspace);
            page.onHerState(snapshot(NAMED, NAMED_NATIVE, spoof, sent, sentReceipt));
            check(found(page.view(), NEWS_TITLE).isEmpty(),
                    "User-typed news markup cannot attach a coding session to a reply");
            page.onHerState(snapshot(NAMED, NAMED_NATIVE, typed, sent, sentReceipt));
        });
        test.waitForIdleSync();
        onMain(test, () -> {
            TextView reply = visibleText(page.view(), REPORT), title = visibleText(page.view(), NEWS_TITLE);
            int[] replyPosition = new int[2], titlePosition = new int[2];
            reply.getLocationOnScreen(replyPosition);
            title.getLocationOnScreen(titlePosition);
            check(titlePosition[1] > replyPosition[1] && found(page.view(), "Forged news title").isEmpty(),
                    "The related card follows the visible reply and uses the trusted session title");
            int count = opened.size();
            check(visibleAction(page.view(), NEWS_TITLE).performClick() && opened.size() == count + 1
                            && opened.get(count).equals(new Navigation(OTHER_OWNER, OTHER_DEVICE, NEWS_SESSION, CODING)),
                    "A typed news envelope can open only its exact signed-workspace session");
        });
    }

    private static JSONObject session(String id, String machine, String title, String agent, String status) {
        return object("sessionId", id, "machineId", machine, "title", title, "status", status, "agent", agent,
                "modelSelection", object("instanceId", agent));
    }

    private static JSONObject snapshot(String task, String nativeId, JSONObject... records) {
        return object("machineId", HER, "sessionId", task, "conversation", task.isEmpty() ? "" : nativeId,
                "online", true, "bot", object("id", "fixture-bot", "default", true),
                "snapshot", object("session", object("session_id", nativeId), "transcript",
                        object("items", new JSONArray(List.of(records)))));
    }

    private static JSONObject call(String id, boolean wrapper) {
        JSONObject args = wrapper ? object("name", "session_start", "arguments", new JSONObject()) : new JSONObject();
        return toolCall(id, wrapper ? "call_tool" : "session_start", args);
    }

    private static JSONObject toolCall(String id, String tool, JSONObject args) {
        return object("type", "message", "message_id", "message-" + id, "message",
                object("role", "assistant", "content", new JSONArray().put(object("type", "tool_call",
                        "id", id, "name", tool, "arguments", args))));
    }

    private static JSONObject receipt(String outer, String inner, String tool, boolean error,
                                      String id, String machine, String title) {
        return object("type", "tool_result", "call_id", outer, "result",
                object("call_id", inner, "tool_name", tool, "is_error", error, "details",
                        object("session", object("session_id", id, "machine_id", machine, "title", title,
                                "agent", "codex", "machine", "Fixture coding host"))));
    }

    private static JSONObject object(Object... fields) {
        JSONObject value = new JSONObject();
        try {
            for (int i = 0; i < fields.length; i += 2) value.put((String) fields[i], fields[i + 1]);
        } catch (JSONException invalid) {
            throw new AssertionError("Malformed fixture JSON", invalid);
        }
        return value;
    }

    private static View visibleAction(View root, String title) {
        TextView label = visibleText(root, title);
        View action = actionIn(label, root);
        check(action != null && action.isEnabled(), "Expected an active card for " + title);
        return action;
    }

    private static TextView visibleText(View root, String title) {
        List<TextView> labels = found(root, title);
        check(labels.size() == 1, "Expected one visible control for " + title);
        TextView label = labels.get(0);
        check(label.isShown() && label.getGlobalVisibleRect(new Rect()), "The control must be within the window: " + title);
        return label;
    }

    private static boolean selectable(View root, String title) {
        return found(root, title).stream().anyMatch(view -> view.isEnabled() && view.isClickable());
    }

    private static View actionIn(View child, View root) {
        View current = child;
        while (current != root) {
            CharSequence description = current.getContentDescription();
            if (current.isClickable() && description != null && child instanceof TextView label
                    && description.toString().startsWith(label.getText() + ", ")) return current;
            if (!(current.getParent() instanceof View parent)) return null;
            current = parent;
        }
        return null;
    }

    private static List<TextView> found(View root, String label) {
        List<TextView> found = new ArrayList<>();
        collect(root, label, found);
        return found;
    }

    private static void collect(View view, String label, List<TextView> found) {
        if (view.getVisibility() != View.VISIBLE) return;
        if (view instanceof TextView text && label.contentEquals(text.getText())) found.add(text);
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) collect(group.getChildAt(i), label, found);
        }
    }

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError("Her coding handoff: " + reason);
    }
}
