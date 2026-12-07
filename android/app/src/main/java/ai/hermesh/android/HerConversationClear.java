package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;

import org.json.JSONObject;

import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/** Destructive reset for a reviewed main conversation, after the host verifies its replacement. */
final class HerConversationClear {
    static final String PREPARE = "bots/clear_prepare";
    static final String COMMIT = "bots/clear_commit";
    private static final Pattern TOKEN = Pattern.compile("[0-9a-f]{64}");

    interface Connection {
        boolean current();
        void prepare(HerService.SettingsResult completion);
        void commit(String token, HerService.SettingsResult completion);
    }

    interface Target {
        Connection connect(String machine, String bot);
    }

    record Offer(String bot, String oldSession, String token, long messages) {}

    private HerConversationClear() {}

    static boolean validToken(String token) { return token != null && TOKEN.matcher(token).matches(); }

    private static boolean sessionId(String id) {
        return !id.isEmpty() && id.length() <= 256 && id.codePoints().noneMatch(c ->
                Character.isISOControl(c) || Character.isWhitespace(c) || Character.isSpaceChar(c));
    }

    static boolean advertised(JSONObject her) {
        return her.optJSONArray("methods") != null && her.optJSONArray("methods").length() > 0
                && HerEnvironment.supports(her, PREPARE) && HerEnvironment.supports(her, COMMIT);
    }

    static Offer offer(JSONObject reply, String bot, String oldSession) {
        if (reply == null || reply.length() != 4 || !bot.equals(reply.opt("bot"))
                || !sessionId(oldSession) || !oldSession.equals(reply.opt("oldSession"))
                || !(reply.opt("token") instanceof String token) || !validToken(token)) return null;
        Object value = reply.opt("messageCount");
        if (!(value instanceof Integer || value instanceof Long)) return null;
        long count = ((Number)value).longValue();
        return count >= 0 ? new Offer(bot, oldSession, token, count) : null;
    }

    static boolean verifiedClear(JSONObject reply, Offer reviewed) {
        return reply != null && reply.length() == 3 && reviewed.bot.equals(reply.opt("bot"))
                && reviewed.oldSession.equals(reply.opt("oldSession")) && Boolean.TRUE.equals(reply.opt("cleared"));
    }

    static boolean freshMain(Offer reviewed, JSONObject bot, JSONObject session) {
        String id = session.optString("session_id");
        return reviewed.bot.equals(bot.opt("id")) && sessionId(id) && !reviewed.oldSession.equals(id);
    }

    static AlertDialog review(Activity activity, HermeshUi ui, Offer offer, String bot, String machine,
                              BooleanSupplier current, Runnable confirm) {
        if (!current.getAsBoolean()) return null;
        String detail = ui.t("Assistant: " + bot + "\nComputer: " + machine + "\nMessages: " + offer.messages,
                "助手：" + bot + "\n电脑：" + machine + "\n消息数：" + offer.messages);
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(ui.t("Clear this main conversation?", "清空此主对话？"))
                .setMessage(detail + ui.t("\n\nThis idle chat moves to Her’s trash and a fresh main conversation opens."
                                + " Her keeps its memory, files, scheduled tasks, settings and other conversations.",
                        "\n\n当前空闲的聊天会移到 Her 的废纸篓，然后打开新的主对话。Her 的记忆、文件、定时任务、设置及其他对话都会保留。"))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(ui.t("Clear conversation", "清空对话"), null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(ui.color(HermeshUi.RED));
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            if (current.getAsBoolean()) confirm.run();
            dialog.dismiss();
        });
        return dialog;
    }
}
