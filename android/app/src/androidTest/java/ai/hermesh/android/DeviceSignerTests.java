package ai.hermesh.android;

import org.json.JSONArray;
import org.json.JSONObject;

import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;

/** Exercises what the actual signing dialog can display, without using or erasing an owner's key. */
final class DeviceSignerTests {
    private static final String IDENTITY = "hermesh.identity.v1.";

    private DeviceSignerTests() {}

    static void check() throws Exception {
        KeyPairGenerator keys = KeyPairGenerator.getInstance("EC");
        keys.initialize(new ECGenParameterSpec("secp256r1"));
        byte[] own = keys.generateKeyPair().getPublic().getEncoded();
        byte[] other = keys.generateKeyPair().getPublic().getEncoded();
        String ownId = DeviceSigner.fingerprint(own);
        String otherId = DeviceSigner.fingerprint(other);
        String owner = "o_" + ownId.substring(0, 24);
        String machine = "m_" + otherId.substring(0, 24);
        String agent = "c_" + otherId.substring(0, 24);
        JSONObject prior = new JSONObject().put("clientId", agent).put("label", "Old label")
                .put("grantVersion", "1").put("spec", new JSONObject()
                        .put("agents", new JSONArray().put("codex"))
                        .put("machineIds", new JSONArray().put("m_previous"))
                        .put("maxRuntimeMode", "RUNTIME_MODE_AUTO"));
        DeviceSigner.Hints hints = new DeviceSigner.Hints(Map.of(
                ownId, new JSONObject().put("label", "Android"),
                otherId, new JSONObject().put("label", "Test laptop").put("machineId", machine)),
                Map.of(machine, new JSONObject().put("machineName", "Test computer")),
                Map.of("g_test", prior));

        JSONObject first = root(owner, 1, key(own, "Android"));
        require(DeviceSigner.preview(IDENTITY + "RootCert", first, ownId, hints).contains(ownId), "initial owner key");
        JSONObject removing = root(owner, 2, key(own, "Android"));
        String preview = DeviceSigner.preview(IDENTITY + "RootCert", removing, ownId, hints);
        require(preview.contains("Test laptop") && preview.contains(otherId) && preview.contains(machine),
                "shows name, key, and machine of the removed trusted device");
        refused(() -> DeviceSigner.preview(IDENTITY + "RootCert",
                root(owner, 2, key(other, "Test laptop")), ownId, hints), "cannot sign its own removal");

        JSONObject policy = root(owner, 2, key(own, "Android"), key(other, "Test laptop"))
                .put("custodialPolicy", "CUSTODIAL_POLICY_DENIED");
        preview = DeviceSigner.preview(IDENTITY + "RootCert", policy, ownId, hints);
        require(preview.contains("MCP") && !preview.contains("→"), "MCP policy with devices unchanged");

        JSONObject credential = new JSONObject().put("ownerId", owner).put("machineId", machine)
                .put("machinePublicKey", b64(other));
        preview = DeviceSigner.preview(IDENTITY + "MachineCert", credential, ownId, hints);
        require(preview.contains("Test computer") && preview.contains(machine), "existing machine reissue");

        JSONObject grant = new JSONObject().put("ownerId", owner).put("grantId", "g_test")
                .put("clientId", agent).put("version", "2").put("clientLabel", "New label")
                .put("clientPublicKey", b64(other)).put("agents", new JSONArray().put("codex"))
                .put("machineIds", new JSONArray().put("m_selected"))
                .put("maxRuntimeMode", "RUNTIME_MODE_SUPERVISED");
        preview = DeviceSigner.preview(IDENTITY + "Grant", grant, ownId, hints);
        require(preview.contains("\"Old label\" → \"New label\"")
                        && preview.contains("\"m_previous\" → \"m_selected\""),
                "name and machine scope compared to the previous grant");

        require(new JSONObject(new String(NativeCore.signingBody(IDENTITY + "OwnerDeviceCert",
                new byte[]{0x1a, 1, 'x'}), java.nio.charset.StandardCharsets.UTF_8))
                .getString("label").equals("x"), "known canonical protobuf decoded");
        refused(() -> NativeCore.signingBody(IDENTITY + "OwnerDeviceCert",
                new byte[]{0x1a, 1, 'x', 0x1a, 1, 'y'}), "refuses noncanonical duplicate field");
        refused(() -> NativeCore.signingBody(IDENTITY + "RootCert", new byte[]{0x30, 99}),
                "refuses unknown MCP policy");
        refused(() -> NativeCore.signingBody(IDENTITY + "AdminCommand", new byte[0]), "no generic admin signing");
        // AdminCommand field 24 is an empty OpenScreen. Field 23 is a different operation.
        require(new JSONObject(new String(NativeCore.signingBody(IDENTITY + "AdminCommand",
                new byte[]{(byte) 0xc2, 0x01, 0}), java.nio.charset.StandardCharsets.UTF_8))
                .has("openScreen"), "screen command is readable for approval");
        refused(() -> NativeCore.signingBody(IDENTITY + "AdminCommand",
                new byte[]{(byte) 0xba, 0x01, 0}), "no screen-policy signing");
        Instant now = Instant.now();
        JSONObject screen = new JSONObject().put("ownerId", owner).put("targetMachineId", machine)
                .put("commandId", "0123456789ABCDEF").put("expiresAt", now.plusSeconds(30).toString())
                .put("openScreen", new JSONObject());
        var target = new DeviceSigner.ScreenApproval(owner, machine, "Fixture display", now.plusSeconds(60), false);
        require(DeviceSigner.screenPreview(screen, target, now).contains("Fixture display"), "shows local target name");
        require(!DeviceSigner.screenPreview(screen, target, now).equals(DeviceSigner.screenPreview(screen,
                new DeviceSigner.ScreenApproval(owner, machine, "Fixture display", now.plusSeconds(60), true), now)),
                "control and view-only prompts are distinct");
        refused(() -> DeviceSigner.screenPreview(screen, null, now), "requires an explicit local screen request");
        refused(() -> DeviceSigner.screenPreview(screen, target, now.plusSeconds(31)), "refuses expired screen request");
        refused(() -> DeviceSigner.screenPreview(
                new JSONObject(screen.toString()).put("targetMachineId", "m_" + ownId.substring(0, 24)), target, now),
                "refuses a different target machine");
        // AdminCommand field 16 is SetHer; an empty command means off, keeping data.
        require(new JSONObject(new String(NativeCore.signingBody(IDENTITY + "AdminCommand",
                new byte[]{(byte) 0x82, 0x01, 0}), java.nio.charset.StandardCharsets.UTF_8))
                .has("setHer"), "keep-data Her command is readable for approval");
        refused(() -> NativeCore.signingBody(IDENTITY + "AdminCommand",
                new byte[]{(byte) 0x82, 0x01, 2, 0x10, 1}), "Her data erasure is not supported");
        var power = new DeviceSigner.HerPowerApproval(owner, machine, "Fixture computer", now.plusSeconds(75), false);
        JSONObject her = new JSONObject().put("ownerId", owner).put("targetMachineId", machine)
                .put("commandId", "0123456789ABCDEF").put("expiresAt", now.plusSeconds(299).toString())
                .put("setHer", new JSONObject());
        require(DeviceSigner.herPowerPreview(her, power, now).contains("Fixture computer"), "Her preview shows target");
        refused(() -> DeviceSigner.herPowerPreview(her, null, now), "an unsolicited Her change");
        refused(() -> DeviceSigner.herPowerPreview(new JSONObject(her.toString()).put("ownerId", "o_other"), power, now),
                "a Her change in another workspace");
        refused(() -> DeviceSigner.herPowerPreview(new JSONObject(her.toString()).put("targetMachineId", "m_other"), power, now),
                "a Her change on a different machine");
        refused(() -> DeviceSigner.herPowerPreview(her, power, now.plusSeconds(76)), "an expired local Her request");
        refused(() -> DeviceSigner.herPowerPreview(new JSONObject(her.toString()).put("setHer", new JSONObject().put("enabled", true)),
                power, now), "turning on Her when the owner chose off");
        refused(() -> DeviceSigner.herPowerPreview(new JSONObject(her.toString()).put("setHer", new JSONObject().put("erase", true)),
                power, now), "turning off Her with erasure");
        require(new JSONObject(new String(NativeCore.signingBody(IDENTITY + "EraseOrder",
                new byte[]{0x12, 1, 'x'}), java.nio.charset.StandardCharsets.UTF_8)).getString("eraseId").equals("x"),
                "workspace erase order is readable for explicit approval");
        JSONObject erase = new JSONObject().put("ownerId", owner).put("eraseId", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
                .put("issuedAt", now.toString());
        var erasing = new DeviceSigner.EraseApproval(owner, ownId, now, now.plusSeconds(75));
        require(DeviceSigner.erasePreview(erase, ownId, erasing, now).contains(owner), "shows exact workspace to erase");
        refused(() -> DeviceSigner.erasePreview(erase, ownId, null, now), "an unsolicited workspace erase");
        refused(() -> DeviceSigner.erasePreview(erase, otherId, erasing, now), "erase under a different key");
        refused(() -> DeviceSigner.erasePreview(new JSONObject(erase.toString())
                .put("ownerId", "o_" + otherId.substring(0, 24)), ownId, erasing, now), "erase in another workspace");
        refused(() -> DeviceSigner.erasePreview(new JSONObject(erase.toString())
                .put("issuedAt", now.minusSeconds(10).toString()), ownId, erasing, now), "an old erase order");
        // AdminCommand field 22 contains the typed provider-maintenance operation.
        require(new JSONObject(new String(NativeCore.signingBody(IDENTITY + "AdminCommand",
                new byte[]{(byte) 0xb2, 0x01, 0}), java.nio.charset.StandardCharsets.UTF_8)).has("maintainProvider"),
                "provider maintenance command is readable for explicit approval");
        JSONObject operation = new JSONObject().put("requestId", "fixture-request").put("provider", "codex")
                .put("action", "update").put("expectedVersion", "1.2.3").put("targetVersion", "1.2.4");
        JSONObject maintain = new JSONObject().put("ownerId", owner).put("targetMachineId", machine)
                .put("commandId", "0123456789ABCDEF").put("expiresAt", now.plusSeconds(299).toString())
                .put("maintainProvider", operation);
        var updating = new DeviceSigner.MaintenanceApproval(owner, ownId, machine, "Fixture computer",
                "fixture-request", "codex", "update", "1.2.3", "1.2.4", now.plusSeconds(75));
        preview = DeviceSigner.maintenancePreview(maintain, ownId, updating, now);
        require(preview.contains("Fixture computer") && preview.contains("1.2.4"), "maintenance shows machine and version");
        refused(() -> DeviceSigner.maintenancePreview(maintain, otherId, updating, now), "maintenance under a different key");
        refused(() -> DeviceSigner.maintenancePreview(new JSONObject(maintain.toString())
                .put("targetMachineId", "m_" + ownId.substring(0, 24)), ownId, updating, now), "maintenance on another machine");
        operation.put("targetVersion", "9.0.0");
        refused(() -> DeviceSigner.maintenancePreview(maintain, ownId, updating, now), "a different release");
        operation.put("targetVersion", "1.2.4").put("action", "enable_auto");
        refused(() -> DeviceSigner.maintenancePreview(maintain, ownId, updating, now), "an unapproved operation");
        var enabling = new DeviceSigner.MaintenanceApproval(owner, ownId, machine, "Fixture computer",
                "fixture-request", "codex", "enable_auto", "1.2.3", "", now.plusSeconds(75));
        operation.remove("targetVersion");
        require(DeviceSigner.maintenancePreview(maintain, ownId, enabling, now).contains("Fixture computer"),
                "automatic updates are bound to the selected provider and computer");
        operation.put("action", "disable_auto");
        refused(() -> DeviceSigner.maintenancePreview(maintain, ownId, enabling, now), "the opposite automatic update setting");
    }

    private static JSONObject root(String owner, int version, JSONObject... keys) throws Exception {
        JSONArray entries = new JSONArray();
        for (JSONObject key : keys) entries.put(key);
        return new JSONObject().put("ownerId", owner).put("version", Integer.toString(version)).put("rootKeys", entries);
    }

    private static JSONObject key(byte[] publicKey, String label) throws Exception {
        return new JSONObject().put("publicKey", b64(publicKey)).put("label", label);
    }

    private static String b64(byte[] value) {
        return Base64.getEncoder().encodeToString(value);
    }

    private static void refused(Checked rejected, String detail) throws Exception {
        try {
            rejected.run();
        } catch (Exception expected) {
            return;
        }
        throw new AssertionError("Signer should refuse " + detail);
    }

    private static void require(boolean ok, String detail) {
        if (!ok) throw new AssertionError("Signer preview: " + detail);
    }

    private interface Checked { void run() throws Exception; }
}
