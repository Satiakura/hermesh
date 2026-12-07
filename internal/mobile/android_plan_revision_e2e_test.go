package mobile

import (
	"encoding/json"
	"testing"
	"time"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"google.golang.org/protobuf/encoding/protojson"
)

func verifyAndroidPlanRevision(t *testing.T, core *Core, machine string) {
	t.Helper()
	const svc = "/hermesh.session.v1.SessionService/"
	const plan = sessionv1.InteractionMode_INTERACTION_MODE_PLAN
	const supervised = identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED
	var profile localv1.GetStatusResponse
	if err := androidTestJSONCall(core, "GetStatus", &localv1.GetStatusRequest{}, &profile); err != nil {
		t.Fatal(err)
	}
	var started sessionv1.StartSessionResponse
	if err := androidTestJSONCall(core, svc+"StartSession", &sessionv1.StartSessionRequest{
		CommandId: "android-plan-revision-start", MachineId: machine, ProjectId: "scratch",
		ModelSelection: &sessionv1.ModelSelection{InstanceId: "scripted", Model: "scripted-fast"},
		RuntimeMode:    supervised, InteractionMode: plan,
		InitialPrompt: "propose-artifact README Plan|true|# Plan\\n\\n1. Outline the README",
	}, &started); err != nil {
		t.Fatal(err)
	}
	session := started.GetSession().GetSessionId()
	wait := func(ready func(*sessionv1.SessionProjection) bool) *sessionv1.SessionProjection {
		t.Helper()
		deadline := time.Now().Add(10 * time.Second)
		for {
			var response sessionv1.GetSessionResponse
			if err := androidTestJSONCall(core, svc+"GetSession", &sessionv1.GetSessionRequest{
				MachineId: machine, SessionId: session, Compact: true, ItemLimit: 30,
			}, &response); err != nil {
				t.Fatal(err)
			}
			if projection := response.GetProjection(); !response.GetFromCache() && ready(projection) {
				return projection
			}
			if time.Now().After(deadline) {
				t.Fatal("the execution machine did not reach the expected plan review state")
			}
			time.Sleep(40 * time.Millisecond)
		}
	}
	projection := wait(func(p *sessionv1.SessionProjection) bool {
		return p.GetSession().GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_WAITING_INPUT &&
			p.GetSession().GetPendingRequestId() != ""
	})
	pending := projection.GetSession().GetPendingRequestId()
	const feedback = "请补充回滚后如何验证。"
	invoke := func(device string, request map[string]any) (*sessionv1.RespondRuntimeRequestResponse, string) {
		t.Helper()
		data, err := json.Marshal(map[string]any{
			"ownerId": profile.OwnerId, "deviceKeyId": device, "request": request,
		})
		if err != nil {
			t.Fatal(err)
		}
		wire, code, message := core.InvokeUnaryJSON("AndroidReviseSessionPlan", data, 15*time.Second)
		if code != "" {
			t.Logf("Plan revision rejected: %s (%s)", code, message)
			return nil, code
		}
		var reply sessionv1.RespondRuntimeRequestResponse
		if err := protojson.Unmarshal(wire, &reply); err != nil {
			t.Fatal(err)
		}
		return &reply, ""
	}
	request := map[string]any{
		"commandId": "android-plan-revision-feedback", "machineId": machine, "sessionId": session,
		"requestId": pending, "feedback": feedback,
	}
	if _, code := invoke("other-device", request); code != "failed_precondition" {
		t.Fatalf("the scoped revision accepted a different device: %q", code)
	}
	request["machineId"] = "m_aaaaaaaaaaaaaaaaaaaaaaaa"
	if _, code := invoke(profile.DeviceKeyId, request); code != "not_found" {
		t.Fatalf("the scoped revision accepted a different execution machine: %q", code)
	}
	request["machineId"] = machine
	request["approvePlan"] = true
	if _, code := invoke(profile.DeviceKeyId, request); code != "invalid_argument" {
		t.Fatalf("the revision route accepted approval: %q", code)
	}
	delete(request, "approvePlan")
	receipt, code := invoke(profile.DeviceKeyId, request)
	if code != "" || receipt.GetRequest().GetRequestId() != pending ||
		receipt.GetRequest().GetResolvedFeedback() != feedback ||
		receipt.GetSession().GetInteractionMode() != plan || receipt.GetSession().GetRuntimeMode() != supervised {
		t.Fatalf("a revision should resolve the request without approving or changing modes: %v (%s)", receipt, code)
	}
	request["commandId"] = "android-plan-revision-duplicate"
	if _, code := invoke(profile.DeviceKeyId, request); code != "failed_precondition" {
		t.Fatalf("the scoped revision accepted a resolved review: %q", code)
	}
	result := wait(func(p *sessionv1.SessionProjection) bool {
		return p.GetSession().GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_IDLE && len(p.GetRuns()) == 2
	})
	for _, run := range result.GetRuns() {
		if run.GetPrompt() == "Please revise the plan: "+feedback && run.GetInteractionMode() == plan &&
			run.GetRuntimeMode() == supervised {
			return
		}
	}
	t.Fatal("the execution machine did not receive the exact plan feedback")
}
