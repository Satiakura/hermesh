package ai.hermesh.android;

import org.json.JSONArray;
import org.json.JSONObject;

/** The shared read watermark and the highest version actually presented during one list visit. */
final class HerDeliverySeen {
    static final String METHOD = "deliveries/seen";

    interface Connection {
        boolean current();
        void mark(long ceiling, HerService.SettingsResult result);
    }

    private long seen, shown;

    void begin() { shown = 0; }

    void observed(JSONObject page) {
        if (page != null) seen = Math.max(seen, number(page.opt("seen")));
    }

    boolean displayed(JSONObject file) {
        long seq = latest(file);
        shown = Math.max(shown, seq);
        return seq > seen;
    }

    boolean unread(JSONObject file) { return latest(file) > seen; }

    long finish() {
        long watermark = shown > seen ? shown : 0;
        shown = 0;
        return watermark;
    }

    static boolean confirmed(JSONObject response, String bot, long ceiling) {
        return response != null && ceiling > 0 && bot.equals(response.opt("bot")) && number(response.opt("seen")) >= ceiling;
    }

    static long count(JSONObject bot) { return number(bot.opt("new_deliveries")); }

    private static long latest(JSONObject file) {
        JSONArray versions = file.optJSONArray("versions");
        JSONObject version = versions == null ? null : versions.optJSONObject(0);
        if (version == null || !(file.opt("path") instanceof String path) || path.isBlank()
                || !(version.opt("session_id") instanceof String session) || session.isBlank()
                || !(version.opt("call_id") instanceof String call) || call.isBlank()) return 0;
        return number(version.opt("seq"));
    }

    private static long number(Object raw) {
        return raw instanceof Integer || raw instanceof Long ? Math.max(0, ((Number) raw).longValue()) : 0;
    }
}
