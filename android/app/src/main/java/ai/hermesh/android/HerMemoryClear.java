package ai.hermesh.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.text.format.Formatter;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/** The owner reviews an opaque offer for one assistant before moving its memory to the trash. */
final class HerMemoryClear {
    private static final Pattern TOKEN = Pattern.compile("[0-9a-f]{64}");

    record Offer(String bot, String token, long count, long bytes) {
        boolean confirmed(JSONObject receipt) {
            return receipt != null && receipt.length() == 3 && bot.equals(receipt.opt("bot"))
                    && Boolean.TRUE.equals(receipt.opt("cleared")) && number(receipt, "fileCount") == count;
        }
    }

    private HerMemoryClear() {}

    static boolean validToken(String token) { return token != null && TOKEN.matcher(token).matches(); }

    static boolean advertised(JSONObject machine) {
        JSONObject her = machine.optJSONObject("her");
        JSONArray methods = her == null ? null : her.optJSONArray("methods");
        boolean prepare = false, commit = false;
        for (int i = 0; methods != null && i < methods.length(); i++) {
            prepare |= HerService.PREPARE_MEMORY_CLEAR.equals(methods.opt(i));
            commit |= HerService.COMMIT_MEMORY_CLEAR.equals(methods.opt(i));
        }
        return prepare && commit;
    }

    static Offer offer(JSONObject response, String bot) {
        if (response == null || !bot.equals(response.opt("bot"))) return null;
        long count = number(response, "fileCount"), bytes = number(response, "totalBytes");
        if (count == 0 && bytes == 0 && response.length() == 3) return new Offer(bot, "", 0, 0);
        if (count <= 0 || count > 4096 || bytes < 0 || bytes > (64L << 20) || response.length() != 4
                || !(response.opt("token") instanceof String token) || !validToken(token)) return null;
        return new Offer(bot, token, count, bytes);
    }

    private static long number(JSONObject response, String key) {
        Object value = response.opt(key);
        return value instanceof Integer || value instanceof Long ? ((Number)value).longValue() : -1;
    }

    static boolean knownMemory(JSONObject response) {
        return response != null && response.opt("text") instanceof String
                && (!response.has("pages") || response.opt("pages") instanceof JSONArray);
    }

    static boolean empty(JSONObject response) {
        return knownMemory(response) && response.optString("text").isBlank()
                && (!response.has("pages") || response.optJSONArray("pages").length() == 0);
    }

    static AlertDialog review(Activity activity, HermeshUi ui, Offer offer, String assistant, String machine,
                              BooleanSupplier current, Runnable confirm) {
        if (offer.count == 0 || !current.getAsBoolean()) return null;
        String bytes = Formatter.formatShortFileSize(activity, offer.bytes);
        String details = ui.t("Assistant: " + assistant + "\nComputer: " + machine + "\nSaved files: " + offer.count + " · " + bytes
                + "\n\nThe saved memory moves to Her’s trash, and the assistant stops using it. The chat stays.",
                "助手：" + assistant + "\n电脑：" + machine + "\n保存的文件：" + offer.count + " · " + bytes
                        + "\n\n保存的记忆将移至 Her 的废纸篓，助手将不再使用这些记忆。聊天记录会保留。");
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(ui.t("Clear this assistant’s memory?", "清除这位助手的记忆？"))
                .setMessage(details).setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(ui.t("Clear Memory", "清除记忆"), null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(ui.color(HermeshUi.RED));
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            if (current.getAsBoolean()) confirm.run();
            dialog.dismiss();
        });
        return dialog;
    }
}
