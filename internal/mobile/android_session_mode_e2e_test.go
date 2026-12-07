package mobile

import (
	"encoding/json"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
)

func verifyAndroidSessionMode(t *testing.T, core *Core, original *sessionv1.Session) {
	t.Helper()
	const svc = "/hermesh.session.v1.SessionService/"
	const codeMode, planMode = sessionv1.InteractionMode_INTERACTION_MODE_CODE, sessionv1.InteractionMode_INTERACTION_MODE_PLAN
	const autoEdits, supervised = identityv1.RuntimeMode_RUNTIME_MODE_AUTO_EDITS, identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED
	var profile localv1.GetStatusResponse
	if err := androidTestJSONCall(core, "GetStatus", &localv1.GetStatusRequest{}, &profile); err != nil {
		t.Fatal(err)
	}
	var before sessionv1.UpdateSessionResponse
	if err := androidTestJSONCall(core, svc+"UpdateSession", &sessionv1.UpdateSessionRequest{
		CommandId: "android-mode-fixture-seed", SessionId: original.SessionId, MachineId: original.MachineId,
		RuntimeMode: autoEdits, InteractionMode: codeMode,
	}, &before); err != nil {
		t.Fatal(err)
	}
	invoke := func(device string, request *sessionv1.UpdateSessionRequest, wantCode string) *sessionv1.Session {
		t.Helper()
		payload, err := protojson.Marshal(request)
		if err != nil {
			t.Fatal(err)
		}
		envelope, err := json.Marshal(map[string]any{
			"ownerId": profile.OwnerId, "deviceKeyId": device, "request": json.RawMessage(payload),
		})
		if err != nil {
			t.Fatal(err)
		}
		data, code, message := core.InvokeUnaryJSON(svc+"UpdateSessionModeScoped", envelope, 20*time.Second)
		if code != wantCode {
			t.Fatalf("scoped mode update got %q (%s), want %q", code, message, wantCode)
		}
		if code != "" {
			return nil
		}
		var receipt sessionv1.UpdateSessionResponse
		if err := protojson.Unmarshal(data, &receipt); err != nil {
			t.Fatal(err)
		}
		if receipt.GetTransitionApplied() == "queued_offline" {
			t.Fatal("mode update returned an unconfirmed offline receipt")
		}
		return receipt.GetSession()
	}
	plan := &sessionv1.UpdateSessionRequest{
		CommandId: "android-mode-plan", MachineId: original.MachineId, SessionId: original.SessionId, InteractionMode: planMode,
	}
	invoke("other-device", plan, "failed_precondition")
	blocked := proto.Clone(plan).(*sessionv1.UpdateSessionRequest)
	blocked.MachineId = "m_aaaaaaaaaaaaaaaaaaaaaaaa"
	invoke(profile.DeviceKeyId, blocked, "not_found")
	blocked.MachineId = plan.MachineId
	blocked.RuntimeMode = identityv1.RuntimeMode_RUNTIME_MODE_FULL_ACCESS
	invoke(profile.DeviceKeyId, blocked, "invalid_argument")
	blocked.RuntimeMode = 0
	blocked.Title = "Rejected side effect"
	invoke(profile.DeviceKeyId, blocked, "invalid_argument")

	mode := invoke(profile.DeviceKeyId, plan, "")
	if mode.GetInteractionMode() != planMode || mode.GetRuntimeMode() != autoEdits ||
		mode.GetTitle() != before.GetSession().GetTitle() || !proto.Equal(mode.GetModelSelection(), before.GetSession().GetModelSelection()) {
		t.Fatalf("setting Plan modified other session settings: %v", mode)
	}
	tighten := &sessionv1.UpdateSessionRequest{
		CommandId: "android-mode-supervised", MachineId: original.MachineId, SessionId: original.SessionId, RuntimeMode: supervised,
	}
	restricted := invoke(profile.DeviceKeyId, tighten, "")
	if restricted.GetInteractionMode() != planMode || restricted.GetRuntimeMode() != supervised ||
		restricted.GetEffectiveRuntimeMode() != supervised || restricted.GetSessionId() != original.SessionId {
		t.Fatalf("tightening permissions did not preserve Plan on the exact session: %v", restricted)
	}
	var next sessionv1.DispatchMessageResponse
	if err := androidTestJSONCall(core, svc+"DispatchMessage", &sessionv1.DispatchMessageRequest{
		CommandId: "android-mode-next-turn", MachineId: original.MachineId, SessionId: original.SessionId,
		Text: "Describe the next change before making it.",
	}, &next); err != nil {
		t.Fatal(err)
	}
	if next.GetRun().GetRunId() == "" || next.GetRun().GetInteractionMode() != planMode ||
		next.GetRun().GetRuntimeMode() != supervised {
		t.Fatalf("the follow-up turn did not inherit Plan with supervised permissions: %v", &next)
	}
}
