package ai.hermesh.android;

import org.json.JSONObject;

final class HerConversationPermissionsTests {
    public static void main(String[] args) throws Exception { run(); }

    static void run() throws Exception {
        for (String mode : new String[]{"accept-edits", "auto", "bypass-permissions"}) {
            require(HerService.canRestorePermission(mode), "a known permissive mode can be reduced");
        }
        for (String mode : new String[]{"manual", "", "future"}) {
            require(!HerService.canRestorePermission(mode), "manual, missing and unknown modes offer no change");
        }
        JSONObject input = HerService.permissionRequest("workspace", "device", "computer", "live", "conversation", "zh-CN");
        require(input.length() == 6 && "workspace".equals(input.getString("owner"))
                        && "device".equals(input.getString("device")) && "computer".equals(input.getString("machine"))
                        && "live".equals(input.getString("connection")) && "conversation".equals(input.getString("session"))
                        && "zh-CN".equals(input.getString("locale")),
                "the typed action carries the reviewed scope and has no caller-selected mode, op, or grant");
        try {
            HerService.permissionRequest("workspace", "device", "computer", "", "conversation", "en");
            throw new AssertionError("a permission change cannot fall back to a new connection");
        } catch (IllegalArgumentException expected) { }
        JSONObject snapshot = new JSONObject("""
                {"session":{"session_id":"conversation","model":"demo/sample","permission_mode":"bypass-permissions"}}
                """);
        HerService.reduce(snapshot, new JSONObject("""
                {"seq":1,"type":"settings_changed","model":"demo/sample","permission_mode":"manual"}
                """));
        require("manual".equals(snapshot.getJSONObject("session").getString("permission_mode"))
                        && !HerService.canRestorePermission(snapshot.getJSONObject("session").getString("permission_mode")),
                "the live mode event retires the downgrade action");
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
