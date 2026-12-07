package ai.hermesh.android;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collections;

final class HerAuthoringTests {
    static void check() throws Exception {
        String cue = "Please update what you remember: ";
        require(HerPage.appendDraft("", cue).equals(cue), "a new draft is just an editable cue");
        require(HerPage.appendDraft("Unsent notes  ", cue).equals("Unsent notes  \n\n" + cue),
                "the prior unsent text stays intact");
        String label = HerWorkspacePanel.safeRoutineName("Morning note\n“notes”\u202e");
        require(label.equals("Morning note  notes"), "task labels cannot inject line breaks or escape their quotes");
        String longLabel = HerWorkspacePanel.safeRoutineName(String.join("", Collections.nCopies(161, "😀")));
        require(longLabel.codePointCount(0, longLabel.length()) == 160,
                "long task labels keep whole characters and have a fixed bound");

        JSONObject bot = new JSONObject("""
                {"routines":[{"id":"r1","state":"active","running":true},{"id":"r2","state":"paused"},
                 {"id":"r3","state":"finished"}]}
                """);
        require(HerService.canPauseRoutine(bot, "r1"), "an active task may be paused");
        require(!HerService.canPauseRoutine(bot, "r2") && !HerService.canPauseRoutine(bot, "r3")
                        && !HerService.canPauseRoutine(bot, "stale"),
                "paused, finished, and stale routines offer no mutation");

        JSONObject call = HerService.pauseRoutineCall("machine", "assistant", "r1", "zh-CN");
        JSONObject request = call.getJSONObject("call").getJSONObject("request");
        JSONObject parameters = new JSONObject(new String(Base64.getDecoder().decode(request.getString("params")),
                StandardCharsets.UTF_8));
        require(call.getString("machineId").equals("machine")
                        && request.getString("method").equals("bots/routine_set_enabled")
                        && parameters.length() == 3 && parameters.getString("bot_id").equals("assistant")
                        && parameters.getString("routine_id").equals("r1") && !parameters.getBoolean("enabled"),
                "the only write can pause the selected task and cannot start or run it");
    }

    public static void main(String[] ignored) throws Exception { check(); }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
