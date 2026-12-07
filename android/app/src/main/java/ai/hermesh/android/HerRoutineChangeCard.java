package ai.hermesh.android;

import android.view.Gravity;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.DateFormat;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static ai.hermesh.android.HermeshUi.*;

/** A historical receipt for one change Her made to a scheduled task. */
final class HerRoutineChangeCard {
    private static final String TOOL = "manage_routine";
    private static final Set<String> ACTIONS = Set.of("create", "update", "pause", "resume", "delete");
    private static final Pattern MACHINE = Pattern.compile("m_[a-z2-7]{24}");
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final Pattern NON_PRINTING = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]+");
    private static final Pattern CALL = Pattern.compile("[^\\p{Cc}\\p{Cf}\\p{Z}\\s]{1,192}");

    private HerRoutineChangeCard() {}

    record Change(String key, String machine, String bot, String session, String action,
                  String routineId, String name, String when, Instant nextRun) {
        boolean deleted() { return action.equals("delete"); }
    }

    private record Entry(int position, JSONObject body) {}

    /** Only unique assistant calls with unique later results in the same transcript can make a card. */
    static Map<String, Change> project(JSONArray items, String machine, String bot, String nativeSession) {
        if (items == null || !scope(machine, bot, nativeSession)) return Map.of();
        Map<String, Entry> calls = new HashMap<>(), results = new HashMap<>();
        Set<String> seenCalls = new HashSet<>(), duplicate = new HashSet<>();
        for (int i = 0; i < items.length(); i++) {
            JSONObject entry = items.optJSONObject(i);
            if (entry == null) continue;
            if ("tool_result".equals(entry.opt("type"))) {
                String id = string(entry, "call_id");
                JSONObject body = entry.optJSONObject("result");
                String claimed = body == null ? "" : string(body, "call_id");
                if (!id.equals(claimed) && CALL.matcher(claimed).matches()) duplicate.add(claimed);
                if (CALL.matcher(id).matches() && results.putIfAbsent(id,
                        new Entry(i, body)) != null) duplicate.add(id);
            } else if ("message".equals(entry.opt("type"))) {
                JSONObject message = entry.optJSONObject("message");
                if (message == null || !"assistant".equals(message.opt("role"))) continue;
                JSONArray content = message.optJSONArray("content");
                if (content == null) continue;
                for (int j = 0; j < content.length(); j++) {
                    JSONObject block = content.optJSONObject(j);
                    if (block == null || !"tool_call".equals(block.opt("type"))) continue;
                    String id = string(block, "id");
                    if (!CALL.matcher(id).matches()) continue;
                    if (!seenCalls.add(id)) duplicate.add(id);
                    if (TOOL.equals(block.opt("name"))) calls.put(id, new Entry(i, block));
                }
            }
        }
        Map<String, Change> cards = new HashMap<>();
        calls.forEach((id, call) -> {
            Entry result = results.get(id);
            if (duplicate.contains(id) || result == null || result.position() <= call.position()) return;
            Change change = from(call.body(), result.body(), machine, bot, nativeSession);
            if (change != null) cards.put(id, change);
        });
        return Map.copyOf(cards);
    }

    static Change from(JSONObject toolCall, JSONObject result, String machine, String bot, String nativeSession) {
        if (!scope(machine, bot, nativeSession) || toolCall == null || result == null
                || !"tool_call".equals(toolCall.opt("type")) || !TOOL.equals(toolCall.opt("name"))
                || !TOOL.equals(result.opt("tool_name")) || !Boolean.FALSE.equals(result.opt("is_error"))) return null;
        String call = string(toolCall, "id");
        JSONObject details = result.optJSONObject("details");
        JSONObject args = toolCall.optJSONObject("arguments");
        if (!CALL.matcher(call).matches() || !call.equals(result.opt("call_id")) || details == null || args == null
                || !toolCall.isNull("arguments_error")) return null;
        String action = string(details, "action"), id = string(details, "routine_id");
        if (!ACTIONS.contains(action) || !action.equals(args.opt("action")) || !ID.matcher(id).matches()
                || (!action.equals("create") && !id.equals(string(args, "id").trim()))) return null;
        return new Change("routine:" + call, machine, bot, nativeSession, action, id,
                label(string(details, "name"), 160), label(string(details, "when"), 120),
                date(string(details, "next_run")));
    }

    static View create(HermeshUi ui, Change change, Runnable open) {
        String name = change.name().isEmpty() ? change.routineId() : change.name();
        String text = switch (change.action()) {
            case "create" -> ui.t("Created the scheduled task “", "创建了定时任务“") + name + "”";
            case "update" -> ui.t("Changed the scheduled task “", "修改了定时任务“") + name + "”";
            case "pause" -> ui.t("Paused the scheduled task “", "暂停了定时任务“") + name + "”";
            case "resume" -> ui.t("Resumed the scheduled task “", "恢复了定时任务“") + name + "”";
            case "delete" -> ui.t("Deleted the scheduled task “", "删除了定时任务“") + name + "”";
            default -> name;
        };
        if (!change.deleted() && !change.action().equals("pause")) {
            String when = change.nextRun() == null ? change.when()
                    : DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date.from(change.nextRun()));
            if (!when.isEmpty()) text += " · " + when;
        }
        LinearLayout line = ui.row(), pill = ui.row();
        line.setGravity(Gravity.CENTER);
        ui.pad(line, 12, 2, 12, 2);
        ui.pad(pill, 12, 6, 10, 6);
        pill.setMinimumHeight(ui.dp(44));
        pill.setBackground(open == null ? ui.shape(LIGHT, 22, 0) : ui.ripple(LIGHT, 22, 0, 0x183d5bff));
        TextView clock = ui.text("◷", 17, MUTED, false);
        clock.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        ui.add(pill, clock, WRAP, WRAP);
        ui.space(pill, 6);
        TextView label = ui.text(text, 13, MUTED, false);
        pill.addView(label, new LinearLayout.LayoutParams(WRAP, WRAP, 1));
        if (open != null) {
            ui.add(pill, ui.icon("next", null, MUTED, LIGHT, null), 16, 20);
            pill.setFocusable(true);
            pill.setContentDescription(text);
            label.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            pill.setOnClickListener(v -> open.run());
            pill.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                @Override public void onInitializeAccessibilityNodeInfo(View view, AccessibilityNodeInfo info) {
                    super.onInitializeAccessibilityNodeInfo(view, info);
                    info.setClassName(Button.class.getName());
                }
            });
        }
        ui.add(line, pill, WRAP, WRAP);
        return line;
    }

    private static boolean scope(String machine, String bot, String session) {
        return machine != null && bot != null && session != null && MACHINE.matcher(machine).matches()
                && ID.matcher(bot).matches() && ID.matcher(session).matches();
    }

    private static String string(JSONObject object, String key) {
        return object.opt(key) instanceof String value ? value : "";
    }

    private static String label(String value, int limit) {
        if (value.length() > 4096) return "";
        String text = NON_PRINTING.matcher(value).replaceAll(" ").trim();
        int length = text.codePointCount(0, text.length());
        return length <= limit ? text : text.substring(0, text.offsetByCodePoints(0, limit - 1)) + "…";
    }

    private static Instant date(String value) {
        if (value.isEmpty() || value.length() > 64) return null;
        try {
            OffsetDateTime date = OffsetDateTime.parse(value);
            return date.getYear() >= 1 && date.getYear() <= 9999 ? date.toInstant() : null;
        } catch (DateTimeParseException invalid) {
            return null;
        }
    }
}
