package ai.hermesh.android;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

final class SessionQuotesCases {
    static void verify() throws Exception {
        JSONArray machines = new JSONArray().put(new JSONObject().put("machineId", "fixture")
                .put("status", new JSONObject().put("abilities", new JSONArray().put("session_quotes"))))
                .put(new JSONObject().put("machineId", "old").put("status", new JSONObject()));
        require(SessionQuotes.supported(machines, "fixture") && !SessionQuotes.supported(machines, "old")
                && !SessionQuotes.supported(null, "fixture"), "quote unsupported on legacy or unknown machines");

        String display = "Use rendered words, not **syntax**";
        int start = display.indexOf("rendered"), end = display.indexOf(',');
        SessionQuotes.Quote reply = SessionQuotes.selection("assistant-item", false, display, start, end, false);
        require(reply != null && reply.text().equals("rendered words") && reply.partial() && !reply.mark(),
                "wrong selected text");
        SessionQuotes.Quote whole = SessionQuotes.selection("owner", true, "上一条", 0, 3, false);
        require(whole != null && whole.own() && !whole.partial(), "whole displayed text lost its ownership");
        require(SessionQuotes.selection("owner", true, " \u00a0 ", 0, 3, false) == null,
                "a whitespace-only quote should not go into the draft");
        require(SessionQuotes.selection("owner", true, "上一条", 0, 3, true).partial(),
                "selecting one Markdown block does not quote its whole message");

        StringBuilder longSelection = new StringBuilder();
        for (int i = 0; i < 2002; i++) longSelection.append("😀");
        String longText = longSelection.toString();
        SessionQuotes.Quote cut = SessionQuotes.selection("assistant-item", false, longText, 0, longText.length(), false);
        require(cut != null && cut.partial() && cut.text().endsWith("…")
                        && cut.text().codePointCount(0, cut.text().length()) == 2000,
                "long quote should truncate without splitting supplementary characters");
        JSONArray justReply = new JSONArray().put(SessionQuotes.encode(reply));
        require(!SessionQuotes.canSend("", justReply) && SessionQuotes.canSend("Please check it", justReply),
                "reply needs text of its own");

        SessionQuotes.Quote mark = new SessionQuotes.Quote("assistant-item", false, "rendered\u00a0 words", true, "What about tablet?", true);
        JSONArray marksOnly = new JSONArray().put(SessionQuotes.encode(mark));
        require(SessionQuotes.canSend("", marksOnly), "a mark may be sent alone");
        JSONObject sent = marksOnly.getJSONObject(0);
        require(mark.equals(SessionQuotes.decode(sent)) && sent.length() == 6 && !sent.has("start")
                        && sent.getString("itemId").equals("assistant-item"),
                "wire JSON must only have MessageQuote fields");
        List<SessionQuotes.Draft> draft = new ArrayList<>();
        SessionQuotes.merge(draft, new SessionQuotes.Draft(reply, "Agent", 0, start, end));
        SessionQuotes.merge(draft, new SessionQuotes.Draft(whole, "You", 0, 0, 3));
        SessionQuotes.merge(draft, new SessionQuotes.Draft(mark, "Agent", 0, start, end));
        require(draft.size() == 2 && draft.get(0).quote().equals(mark) && draft.get(1).quote().equals(whole),
                "marking the same words again should update the existing entry in its place");
        SessionQuotes.merge(draft, new SessionQuotes.Draft(reply, "Agent", 0, start, end));
        require(draft.get(0).quote().equals(mark), "reply shouldn't unset an existing mark");
        for (int i = 0; i < 18; i++) require(SessionQuotes.merge(draft, draft(i)), "premature cap");
        require(!SessionQuotes.merge(draft, draft(18)) && draft.size() == 20, "too many places");
    }

    private static SessionQuotes.Draft draft(int number) {
        return new SessionQuotes.Draft(new SessionQuotes.Quote("fixture" + number, false, "words", true, "", false),
                "Agent", 0, 0, 5);
    }

    private static void require(boolean result, String message) {
        if (!result) throw new AssertionError(message);
    }
}
