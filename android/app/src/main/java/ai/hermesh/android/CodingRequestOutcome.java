package ai.hermesh.android;

import android.view.View;
import android.widget.LinearLayout;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashSet;

import static ai.hermesh.android.HermeshUi.*;

/** Read-only result of the exact question or plan recorded at a timeline item. */
final class CodingRequestOutcome {
    private static final String RESOLVED = "RUNTIME_REQUEST_STATUS_RESOLVED";
    private static final String DISMISSED = "RUNTIME_REQUEST_STATUS_DISMISSED";
    private static final String EXPIRED = "RUNTIME_REQUEST_STATUS_EXPIRED";
    private static final String QUESTION = "RUNTIME_REQUEST_KIND_USER_INPUT";
    private static final String PLAN = "RUNTIME_REQUEST_KIND_PLAN_REVIEW";

    private CodingRequestOutcome() {}

    static String requestId(String session, JSONObject item) {
        if (item == null || !session.equals(item.opt("sessionId")) || item.optString("runId").isEmpty()) return "";
        String kind = item.optString("kind");
        return "TURN_ITEM_KIND_RUNTIME_REQUEST".equals(kind) || "RUNTIME_REQUEST".equals(kind)
                ? item.optString("requestId") : "";
    }

    static boolean matches(String session, JSONObject item, JSONObject request) {
        String id = requestId(session, item);
        return request != null && !id.isEmpty() && id.equals(request.opt("requestId"))
                && session.equals(request.opt("sessionId")) && item.optString("runId").equals(request.opt("runId"));
    }

    static JSONObject project(String session, JSONObject item, JSONObject request) {
        if (!matches(session, item, request)) return null;
        String status = request.optString("status");
        if (PLAN.equals(request.opt("kind")) && RESOLVED.equals(status)) {
            String result = switch (request.optString("resolvedDecision")) {
                case "APPROVAL_DECISION_ACCEPT_ONCE", "APPROVAL_DECISION_ACCEPT_FOR_SESSION" -> "planApproved";
                case "APPROVAL_DECISION_DECLINE" -> "planChanges";
                default -> "";
            };
            JSONObject plan = request.optJSONObject("planReview");
            return result.isEmpty() ? null : HerService.fields("result", result,
                    "title", compact(plan, "title", 512));
        }
        if (!QUESTION.equals(request.opt("kind"))) return null;
        String result = switch (status) {
            case RESOLVED -> switch (request.optString("questionResolution")) {
                case "QUESTION_RESOLUTION_ANSWERED" -> "answered";
                case "QUESTION_RESOLUTION_DECLINED" -> "declined";
                case "QUESTION_RESOLUTION_TIMED_OUT" -> "expired";
                case "QUESTION_RESOLUTION_CANCELLED" -> "cancelled";
                case "", "QUESTION_RESOLUTION_UNSPECIFIED" ->
                        "APPROVAL_DECISION_DECLINE".equals(request.opt("resolvedDecision")) ? "declined" : "answered";
                default -> "";
            };
            case EXPIRED -> "expired";
            case DISMISSED -> "QUESTION_RESOLUTION_DECLINED".equals(request.opt("questionResolution"))
                    ? "declined" : "cancelled";
            default -> "";
        };
        if (result.isEmpty()) return null;
        JSONObject input = request.optJSONObject("userInput");
        JSONArray questions = input == null ? null : input.optJSONArray("questions");
        JSONObject answers = "answered".equals(result) ? request.optJSONObject("resolvedAnswers") : null;
        JSONArray rows = new JSONArray();
        HashSet<String> used = new HashSet<>();
        HashSet<String> hide = new HashSet<>();
        for (int i = 0; questions != null && i < questions.length(); i++) {
            JSONObject q = questions.optJSONObject(i);
            if (q != null && (!used.add(q.optString("id")) || q.optBoolean("secret")))
                hide.add(q.optString("id"));
        }
        for (int i = 0; questions != null && i < Math.min(questions.length(), 20); i++) {
            JSONObject q = questions.optJSONObject(i);
            if (q == null) continue;
            String id = q.optString("id");
            if (id.isEmpty() || hide.contains(id)) continue;
            String prompt = compact(q, "text", 1024);
            if (prompt.isEmpty()) prompt = compact(q, "header", 512);
            JSONObject answer = answers == null ? null : answers.optJSONObject(id);
            JSONArray choices = answer == null ? null : answer.optJSONArray("selectedOptions");
            JSONArray labels = new JSONArray();
            for (int j = 0; choices != null && j < Math.min(choices.length(), 20); j++) {
                if (choices.opt(j) instanceof String label && allowedLabel(q, label))
                    labels.put(compact(label, 512));
            }
            String text = compact(answer, "customText", 2048);
            if (!prompt.isEmpty() || labels.length() != 0 || !text.isEmpty())
                rows.put(HerService.fields("prompt", prompt, "labels", labels, "text", text));
        }
        return HerService.fields("result", result, "rows", rows);
    }

    private static boolean allowedLabel(JSONObject question, String selected) {
        JSONArray options = question.optJSONArray("options");
        for (int i = 0; options != null && i < options.length(); i++) {
            JSONObject option = options.optJSONObject(i);
            if (option == null) continue;
            String label = option.optString("label");
            if (selected.equals(label.trim().isEmpty() ? option.optString("id") : label)) return true;
        }
        return false;
    }

    private static String compact(JSONObject value, String key, int limit) {
        return value != null && value.opt(key) instanceof String text ? compact(text, limit) : "";
    }

    private static String compact(String text, int limit) {
        int count = text.codePointCount(0, text.length());
        int end = count > limit ? text.offsetByCodePoints(0, limit) : text.length();
        return text.substring(0, end).trim() + (count > limit ? "…" : "");
    }

    static View view(HermeshUi ui, JSONObject outcome) {
        String label = switch (outcome.optString("result")) {
            case "answered" -> ui.t("Question answered", "提问已回答");
            case "declined" -> ui.t("Question declined", "提问已拒绝");
            case "expired" -> ui.t("Question expired", "提问已过期");
            case "cancelled" -> ui.t("Question cancelled", "提问已取消");
            case "planApproved" -> ui.t("Plan approved", "计划已批准");
            case "planChanges" -> ui.t("Changes requested", "已请求修改计划");
            default -> "";
        };
        if (label.isEmpty()) return null;
        LinearLayout card = ui.card(SURFACE, FAINT, 16);
        ui.add(card, ui.eyebrow(label, MUTED), MATCH, WRAP);
        line(ui, card, outcome.optString("title"), INK, true);
        JSONArray rows = outcome.optJSONArray("rows");
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            line(ui, card, row.optString("prompt"), INK, true);
            JSONArray labels = row.optJSONArray("labels");
            for (int j = 0; labels != null && j < labels.length(); j++)
                line(ui, card, labels.optString(j), MUTED, false);
            line(ui, card, row.optString("text"), MUTED, false);
        }
        return card;
    }

    private static void line(HermeshUi ui, LinearLayout card, String value, int color, boolean bold) {
        if (value.isEmpty()) return;
        ui.space(card, 6);
        ui.add(card, ui.text(value, 14, color, bold), MATCH, WRAP);
    }
}
