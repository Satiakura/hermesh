package ai.hermesh.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.text.Spanned;
import android.text.style.ClickableSpan;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;

final class SessionInfoInstrumentation {
    private static final String MACHINE = "m_abcd2345efgh2345ijkl2345";
    private static final String OWN = "s_abcd2345_01arnz3ndektsv4rrffq69g5fa";
    private static final String PARENT = "s_abcd2345_01arnz3ndektsv4rrffq69g5fb";
    private static final String INBOX = MACHINE + "/" + PARENT;

    private SessionInfoInstrumentation() {}

    static void run(Instrumentation instrumentation, Activity activity) {
        AtomicReference<Throwable> problem = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            try {
                verify(activity);
            } catch (Throwable error) {
                problem.set(error);
            }
        });
        if (problem.get() != null) throw new AssertionError("Session info and inbox smoke failed", problem.get());
    }

    private static void verify(Activity activity) throws Exception {
        HermeshUi ui = new HermeshUi(activity);
        List<SessionInfoPage.Ref> opened = new ArrayList<>();
        SessionInfoPage.Ref parent = new SessionInfoPage.Ref(PARENT, "");
        SessionInfoPage.Ref inbox = new SessionInfoPage.Ref(PARENT, MACHINE);
        require(inbox.equals(SessionInfoPage.Ref.parse(INBOX)) && parent.equals(SessionInfoPage.Ref.parse(PARENT)),
                "Protocol session references do not parse.");
        for (String unsafe : List.of("http://example.org/" + PARENT, "hermesh://" + INBOX, "client/" + PARENT,
                MACHINE + "/../" + PARENT, MACHINE + "/" + PARENT + "#view",
                MACHINE + "/" + PARENT + "?cmd", " " + PARENT, "s_arbitrary", "m_xxx/" + PARENT)) {
            require(SessionInfoPage.Ref.parse(unsafe) == null, "Non-session target was routed: " + unsafe);
        }

        SessionInfoPage page = new SessionInfoPage(activity, ui);
        JSONObject summary = new JSONObject(Map.of(
                "sessionId", OWN, "machineId", MACHINE, "title", "Inspect release notes", "projectId", "docs",
                "agent", "codex", "createdBy", "owner",
                "status", "SESSION_STATUS_WAITING_INPUT", "effort", "high",
                "lineage", new JSONObject(Map.of("parentSessionId", PARENT, "forkedFromRunOrdinal", 2, "relationship", "fork")),
                "modelSelection", new JSONObject(Map.of("model", "sample-model"))))
                .put("progress", new JSONObject(Map.of("diffStat",
                        new JSONObject(Map.of("filesChanged", 2, "insertions", 7, "deletions", 1)))));
        boolean[] diffOpened = {false};
        View details = page.content(summary, "Fixture machine", "", opened::add, () -> diffOpened[0] = true);
        require(text(details, "Inspect release notes").isTextSelectable(), "Full session title is not selectable.");
        text(details, ui.t("Environment", "运行环境"));
        text(details, "Fixture machine / docs");
        text(details, "codex");
        text(details, "sample-model");
        text(details, "high");
        text(details, "+7 / −1");
        text(details, MACHINE + "/" + OWN);
        require(text(details, ui.t("Copy inbox address", "复制收件地址")).hasOnClickListeners(),
                "Session inbox copy action is missing.");
        text(details, ui.t("Open parent session", "打开上游会话")).performClick();
        text(details, ui.t("View workspace changes", "查看工作区差异")).performClick();
        require(opened.equals(List.of(parent)) && diffOpened[0], "Session details routed the wrong action.");

        TranscriptViews transcript = new TranscriptViews(ui);
        transcript.setSessionLinks(opened::add);
        View incoming = transcript.item(new JSONObject(Map.of("kind", "TURN_ITEM_KIND_MESSAGE_RECEIVED",
                "sessionId", OWN, "mailAddress", INBOX, "mailName", "Review Agent", "mailDelivered", "queued",
                "text", "**Check the notes.**")));
        text(incoming, ui.t("Message from ", "消息来自 ") + "Review Agent");
        text(incoming, ui.t("Queued for next turn", "等待下一轮"));
        text(incoming, "Check the notes.");
        text(incoming, ui.t("Open linked session", "打开关联会话")).performClick();
        require(opened.equals(List.of(parent, inbox)), "Inbox chatter did not preserve its session and machine.");

        String clientOnly = "c_abcd2345efgh2345ijkl2345/device";
        View external = transcript.item(new JSONObject(Map.of("kind", "TURN_ITEM_KIND_MESSAGE_SENT",
                "sessionId", OWN, "mailAddress", clientOnly, "mailName", "External", "text", "Summary")));
        require(find(external, ui.t("Open linked session", "打开关联会话")) == null,
                "External inbox addresses should remain plain text.");
        View reply = transcript.item(new JSONObject(Map.of("kind", "TURN_ITEM_KIND_ASSISTANT_MESSAGE",
                "text", "[Follow up](" + PARENT + ") [Arbitrary](hermesh://example.org/" + PARENT + ")")));
        TextView line = text(reply, "Follow up Arbitrary");
        Spanned words = (Spanned) line.getText();
        ClickableSpan[] links = words.getSpans(0, words.length(), ClickableSpan.class);
        require(links.length == 1 && opened.size() == 2, "Session Markdown linked an unsafe target or navigated automatically.");
        links[0].onClick(line);
        require(opened.equals(List.of(parent, inbox, parent)), "Markdown link did not open the exact typed session.");
    }

    private static TextView text(View root, String message) {
        TextView match = find(root, message);
        if (match == null) throw new AssertionError("Missing view text: " + message);
        return match;
    }

    private static TextView find(View root, String message) {
        if (root instanceof TextView text && message.contentEquals(text.getText())) return text;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                TextView result = find(group.getChildAt(i), message);
                if (result != null) return result;
            }
        }
        return null;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
