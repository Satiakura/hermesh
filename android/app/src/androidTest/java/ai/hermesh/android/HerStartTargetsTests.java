package ai.hermesh.android;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;

final class HerStartTargetsTests {
    private static final String MAC = "m_aaaaaaaaaaaaaaaaaaaaaaaa", STUDIO = "m_bbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String OTHER = "m_cccccccccccccccccccccccc";
    private static final String TASK = "s_aaaa2222_00000000000000000000000000";
    private static final String CHOSEN = "openai/gpt-5.4";

    static void verify() throws Exception {
        JSONObject mac = machine(MAC, "A Mac", true);
        JSONObject studio = machine(STUDIO, "Z Studio", false).put("unreachable", "offline");
        JSONObject paused = machine(OTHER, "Paused", true).put("status", new JSONObject().put("paused", true));
        require(HerStartTargets.machines(world(studio, paused, mac)).equals(List.of(mac, studio)),
                "ready online and previously ready offline machines should appear by name");
        require(HerStartTargets.machines(world(mac, machine(MAC, "Duplicate", false), studio)).equals(List.of(studio)),
                "the same advertised ID cannot point to two rows");
        for (JSONObject refused : List.of(
                machine(OTHER, "Unreachable", true).put("unreachable", "unavailable"),
                machine(OTHER, "Catching up", true).put("syncing", true),
                machine(OTHER, "Unknown", true).put("status", JSONObject.NULL),
                machine("", "Wrong ID", true),
                machine(OTHER, "Unsupported", false).put("her", her().put("unsupported", "windows")),
                machine(OTHER, "Unknown readiness", false).put("her", new JSONObject().put("enabled", true)),
                machine(OTHER, "Unconfigured", true).put("her", her().put("modelReady", false)),
                machine(OTHER, "Malformed", true).put("her", her().put("modelReady", "true")))) {
            require(HerStartTargets.machines(world(refused)).isEmpty(), "ineligible host appeared");
        }

        JSONObject official = provider(new JSONObject().put("slug", CHOSEN),
                new JSONObject().put("slug", "provider/legacy").put("isLegacy", true));
        JSONObject unrelated = new JSONObject().put("instanceId", "codex").put("driver", "codex");
        require(HerStartTargets.provider(new JSONObject().put("providers", list(unrelated, official))) == official,
                "could not find Her's actual provider without borrowing another provider's catalog");
        require(HerStartTargets.provider(new JSONObject().put("providers", list(official, provider()))) == null,
                "duplicate Her catalog was accepted");
        JSONObject impostor = provider().put("driver", "acp");
        require(HerStartTargets.provider(new JSONObject().put("providers", list(impostor))) == null,
                "non-Her runtime was accepted");
        require(HerStartTargets.selection(null, "").getString("instanceId").equals("her")
                        && HerStartTargets.selection(null, "").length() == 1,
                "the default must leave Her's current model unspecified");
        JSONObject selection = HerStartTargets.selection(official, CHOSEN);
        require(selection != null && CHOSEN.equals(selection.opt("model")) && selection.length() == 2,
                "the exact user-selected model did not survive");
        require(HerStartTargets.selection(null, CHOSEN) == null
                        && HerStartTargets.selection(official, "mock/not-listed") == null
                        && HerStartTargets.selection(official, "provider/legacy") == null
                        && HerStartTargets.selection(provider(new JSONObject().put("slug", CHOSEN),
                        new JSONObject().put("slug", CHOSEN)), CHOSEN) == null,
                "nonunique or unavailable model selection was accepted");

        JSONObject request = HerStartTargets.request(MAC, selection, " Hello, Her 🌿 ", "en-US", "valid-command");
        require(request != null && "Hello, Her 🌿".equals(request.opt("initialPrompt"))
                        && MAC.equals(request.opt("machineId")) && "scratch".equals(request.opt("projectId"))
                        && CHOSEN.equals(request.optJSONObject("modelSelection").opt("model"))
                        && "WORKSPACE_IN_PLACE".equals(request.optJSONObject("workspace").opt("mode"))
                        && "RUNTIME_MODE_SUPERVISED".equals(request.opt("runtimeMode"))
                        && "INTERACTION_MODE_CODE".equals(request.opt("interactionMode"))
                        && !request.has("conversation") && !request.has("parentSessionId") && !request.has("attachments"),
                "first message attempted to change workspace, mode, or conversation");
        require(HerStartTargets.request(MAC, selection.put("options", new JSONObject()), "Hello", "en-US", "valid-command") == null
                        && HerStartTargets.request("", HerStartTargets.selection(null, ""), "Hello", "en-US", "valid-command") == null
                        && HerStartTargets.request(MAC, HerStartTargets.selection(null, ""), "\0", "en-US", "valid-command") == null,
                "a caller could bypass the exact request shape");
        JSONObject session = new JSONObject().put("sessionId", TASK).put("machineId", MAC).put("agent", "her")
                .put("projectId", "scratch").put("modelSelection", new JSONObject().put("instanceId", "her"));
        JSONObject reply = new JSONObject().put("session", session);
        require(HerStartTargets.receipt(reply, MAC) && !HerStartTargets.receipt(reply, STUDIO), "receipt did not bind exact machine");
        require(!HerStartTargets.her(new JSONObject().put("agent", "her").put("modelSelection", new JSONObject().put("instanceId", "codex")))
                        && !HerStartTargets.her(new JSONObject().put("agent", true))
                        && HerStartTargets.her(new JSONObject().put("agent", "her")),
                "Her identity allowed conflicts or refused an older single identity");
        reply.put("queuedOffline", true);
        require(!HerStartTargets.receipt(reply, MAC), "inconsistent offline receipt");
        session.put("offlineQueued", true).put("status", "SESSION_STATUS_QUEUED");
        require(HerStartTargets.receipt(reply, MAC), "valid offline acceptance should navigate to the exact queued task");
        session.put("projectId", "other");
        require(!HerStartTargets.receipt(reply, MAC), "another project could stand in for the named conversation");
    }

    private static JSONObject machine(String id, String name, boolean online) throws Exception {
        JSONObject machine = new JSONObject().put("machineId", id).put("machineName", name).put("online", online).put("her", her());
        return online ? machine.put("status", new JSONObject()) : machine;
    }

    private static JSONObject her() throws Exception {
        return new JSONObject().put("enabled", true).put("running", true).put("modelReady", true);
    }

    private static JSONObject provider(JSONObject... models) throws Exception {
        return new JSONObject().put("instanceId", "her").put("driver", "her").put("enabled", true)
                .put("installed", true).put("authenticated", true).put("models", new JSONArray(List.of(models)));
    }

    private static JSONObject world(JSONObject... machines) throws Exception {
        return new JSONObject().put("machines", new JSONArray(List.of(machines)));
    }

    private static JSONArray list(JSONObject... options) { return new JSONArray(List.of(options)); }

    private static void require(boolean ok, String reason) {
        if (!ok) throw new AssertionError("New Her targets: " + reason);
    }
}
