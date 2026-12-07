package mobile

import (
	"encoding/json"
	"slices"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
)

func verifyAndroidSessionModel(t *testing.T, core *Core, original *sessionv1.Session) {
	t.Helper()
	const svc = "/hermesh.session.v1.SessionService/"
	var status localv1.GetStatusResponse
	if err := androidTestJSONCall(core, "GetStatus", &localv1.GetStatusRequest{}, &status); err != nil {
		t.Fatal(err)
	}
	invoke := func(method, owner, device string, request, into proto.Message, expected string) {
		t.Helper()
		payload, err := protojson.Marshal(request)
		if err != nil {
			t.Fatal(err)
		}
		envelope, err := json.Marshal(map[string]any{
			"ownerId": owner, "deviceKeyId": device, "request": json.RawMessage(payload),
		})
		if err != nil {
			t.Fatal(err)
		}
		response, code, message := core.InvokeUnaryJSON(svc+method+"Scoped", envelope, 15*time.Second)
		if code != expected {
			t.Fatalf("%s: got %q (%s), want %q", method, code, message, expected)
		}
		if code == "" && into != nil {
			if err := protojson.Unmarshal(response, into); err != nil {
				t.Fatal(err)
			}
		}
	}
	catalogRequest := &sessionv1.ListProvidersRequest{MachineId: original.MachineId, ProjectId: original.ProjectId}
	invoke("ListProviders", "other-owner", status.DeviceKeyId, catalogRequest, nil, "failed_precondition")
	var catalog sessionv1.ListProvidersResponse
	invoke("ListProviders", status.OwnerId, status.DeviceKeyId, catalogRequest, &catalog, "")
	scripted := slices.IndexFunc(catalog.Providers, func(p *sessionv1.ProviderInstance) bool { return p.InstanceId == "scripted" })
	if scripted == -1 || !slices.ContainsFunc(catalog.Providers[scripted].Models, func(m *sessionv1.ModelCatalogEntry) bool {
		return m.Slug == "scripted-pro" && slices.ContainsFunc(m.OptionDescriptors, func(option *sessionv1.OptionDescriptor) bool {
			return option.Id == "effort" && slices.ContainsFunc(option.Choices, func(choice *sessionv1.OptionChoice) bool {
				return choice.Id == "medium"
			})
		})
	}) {
		t.Fatal("the paired machine did not advertise the new model and effort")
	}

	req := &sessionv1.UpdateSessionRequest{
		CommandId: "android-session-model", MachineId: original.MachineId, SessionId: original.SessionId,
		ModelSelection: &sessionv1.ModelSelection{InstanceId: "scripted", Model: "scripted-pro",
			Options: map[string]*sessionv1.OptionValue{"effort": {Kind: &sessionv1.OptionValue_StringValue{StringValue: "medium"}}}},
	}
	invoke("UpdateSession", status.OwnerId, "other-device", req, nil, "failed_precondition")
	incorrect := proto.Clone(req).(*sessionv1.UpdateSessionRequest)
	incorrect.MachineId = "m_aaaaaaaaaaaaaaaaaaaaaaaa"
	invoke("UpdateSession", status.OwnerId, status.DeviceKeyId, incorrect, nil, "not_found")
	incorrect.MachineId = req.MachineId
	incorrect.RuntimeMode = identityv1.RuntimeMode_RUNTIME_MODE_AUTO_EDITS
	invoke("UpdateSession", status.OwnerId, status.DeviceKeyId, incorrect, nil, "invalid_argument")

	var updated sessionv1.UpdateSessionResponse
	invoke("UpdateSession", status.OwnerId, status.DeviceKeyId, req, &updated, "")
	got := updated.GetSession()
	if got.GetSessionId() != original.SessionId || got.GetMachineId() != original.MachineId ||
		got.GetRuntimeMode() != original.RuntimeMode || got.GetInteractionMode() != original.InteractionMode ||
		got.GetEffectiveRuntimeMode() != original.EffectiveRuntimeMode || got.GetMaxRuntimeMode() != original.MaxRuntimeMode ||
		!proto.Equal(got.GetModelSelection(), req.ModelSelection) || updated.TransitionApplied == "queued_offline" {
		t.Fatalf("model settings did not apply to the selected session without changing permissions: %v", &updated)
	}
	var next sessionv1.DispatchMessageResponse
	if err := androidTestJSONCall(core, svc+"DispatchMessage", &sessionv1.DispatchMessageRequest{
		CommandId: "android-session-after-model", MachineId: original.MachineId, SessionId: original.SessionId,
		Text: "Read the same workspace again.",
	}, &next); err != nil {
		t.Fatal(err)
	}
	if next.GetRun().GetRunId() == "" {
		t.Fatalf("the updated session did not start a follow-up turn: %v", &next)
	}
	deadline := time.Now().Add(10 * time.Second)
	for time.Now().Before(deadline) {
		var latest sessionv1.GetSessionResponse
		if err := androidTestJSONCall(core, svc+"GetSession", &sessionv1.GetSessionRequest{
			MachineId: original.MachineId, SessionId: original.SessionId, Compact: true,
		}, &latest); err != nil {
			t.Fatal(err)
		}
		runs := latest.GetProjection().GetRuns()
		newTurn := slices.IndexFunc(runs, func(run *sessionv1.Run) bool { return run.RunId == next.GetRun().GetRunId() })
		if !latest.GetFromCache() && newTurn >= 0 && runs[newTurn].Status == sessionv1.RunStatus_RUN_STATUS_COMPLETED {
			if runs[newTurn].GetModelSelection().GetModel() != "scripted-pro" ||
				runs[newTurn].GetModelSelection().GetOptions()["effort"].GetStringValue() != "medium" ||
				!slices.ContainsFunc(runs, func(run *sessionv1.Run) bool {
					return run.Ordinal == 1 && run.GetModelSelection().GetModel() == "scripted-fast"
				}) {
				t.Fatalf("new turn did not inherit the new settings or mutated the earlier turn: %v", runs)
			}
			var transition, prompt *sessionv1.TurnItem
			for _, item := range latest.GetProjection().GetItems() {
				if item.GetRunId() != next.GetRun().GetRunId() {
					continue
				}
				switch item.GetKind() {
				case sessionv1.TurnItemKind_TURN_ITEM_KIND_MODEL_SWITCH:
					transition = item
				case sessionv1.TurnItemKind_TURN_ITEM_KIND_USER_MESSAGE:
					prompt = item
				}
			}
			if transition.GetSessionId() != original.SessionId || transition.GetText() != "" ||
				transition.GetFromSelection().GetInstanceId() != "scripted" ||
				transition.GetFromSelection().GetModel() != "scripted-fast" ||
				!proto.Equal(transition.GetToSelection(), req.ModelSelection) ||
				prompt.GetSeq() <= transition.GetSeq() {
				t.Fatalf("the compact Android timeline did not expose a structured transition before its prompt: %v", transition)
			}
			return
		}
		time.Sleep(50 * time.Millisecond)
	}
	t.Fatal("the follow-up turn did not complete on the paired machine")
}
