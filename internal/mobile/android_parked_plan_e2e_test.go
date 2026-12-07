package mobile

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/machine"
	"github.com/hermeshai/hermesh/pkg/identity"
)

func verifyAndroidParkedPlanApproval(t *testing.T, core *Core, host *machine.Machine) {
	const svc = "/hermesh.session.v1.SessionService/"
	const planMode = sessionv1.InteractionMode_INTERACTION_MODE_PLAN
	const codeMode = sessionv1.InteractionMode_INTERACTION_MODE_CODE
	const supervised = identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED
	machineID := host.MachineID()
	call := func(method string, req, reply proto.Message) {
		t.Helper()
		if err := androidTestJSONCall(core, method, req, reply); err != nil {
			t.Fatal(err)
		}
	}
	var profile localv1.GetStatusResponse
	call("GetStatus", &localv1.GetStatusRequest{}, &profile)
	var started sessionv1.StartSessionResponse
	call(svc+"StartSession", &sessionv1.StartSessionRequest{
		MachineId: machineID, ProjectId: "scratch", CommandId: "android-exact-plan-start",
		InitialPrompt:  "propose-artifact README 迁移|true|# Plan\\n\\n1. Update the example",
		ModelSelection: &sessionv1.ModelSelection{InstanceId: "scripted", Model: "scripted-fast"},
		RuntimeMode:    supervised, InteractionMode: planMode,
	}, &started)
	session := started.GetSession().GetSessionId()
	oldRun := started.GetInitialRun().GetRunId()
	if started.GetQueuedOffline() || session == "" || oldRun == "" {
		t.Fatal("expected a live coding session and initial turn")
	}
	read := func(ready func(*sessionv1.SessionProjection) bool) *sessionv1.SessionProjection {
		t.Helper()
		ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
		defer cancel()
		for {
			var response sessionv1.GetSessionResponse
			code, _ := androidScopedQueue(t, core, profile.GetOwnerId(), profile.GetDeviceKeyId(),
				"GetSessionQueueInlineScoped", &sessionv1.GetSessionRequest{
					MachineId: machineID, SessionId: session, Compact: true, ItemLimit: 30,
				}, &response)
			if code == "" && !response.GetFromCache() && ready(response.GetProjection()) {
				return response.GetProjection()
			}
			select {
			case <-ctx.Done():
				t.Fatalf("plan session did not reach expected state: %s %v", code, response.GetProjection())
			case <-time.After(40 * time.Millisecond):
			}
		}
	}
	var pending *sessionv1.RuntimeRequest
	before := read(func(p *sessionv1.SessionProjection) bool {
		s := p.GetSession()
		if s.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_WAITING_INPUT || s.GetInteractionMode() != planMode ||
			s.GetActiveRunId() != "" || s.GetPendingRequestId() == "" {
			return false
		}
		for _, row := range p.GetRequests() {
			if row.GetRequestId() == s.GetPendingRequestId() && row.GetRunId() == oldRun &&
				row.GetStatus() == sessionv1.RuntimeRequestStatus_RUNTIME_REQUEST_STATUS_PENDING &&
				row.GetKind() == sessionv1.RuntimeRequestKind_RUNTIME_REQUEST_KIND_PLAN_REVIEW &&
				row.GetResponseMode() == sessionv1.ResponseMode_RESPONSE_MODE_RESUME_TURN && row.GetPlanReview() != nil {
				pending = row
				return true
			}
		}
		return false
	})
	plan := pending.GetPlanReview()
	var anchor *sessionv1.TurnItem
	for _, item := range before.GetItems() {
		if item.GetRequestId() == pending.GetRequestId() && item.GetRunId() == oldRun &&
			item.GetKind() == sessionv1.TurnItemKind_TURN_ITEM_KIND_RUNTIME_REQUEST {
			anchor = item
		}
	}
	if anchor.GetItemId() == "" || plan.GetTitle() != "README 迁移" || plan.GetMarkdown() != "# Plan\n\n1. Update the example" {
		t.Fatal("missing the original reviewed plan and timeline anchor")
	}
	sum := sha256.Sum256([]byte(plan.GetPlanId() + "\x00" + plan.GetTitle() + "\x00" + plan.GetMarkdown()))
	request := &sessionv1.ApproveCodingPlanRequest{
		CommandId: "android-approve-one-exact-plan", MachineId: machineID, SessionId: session,
		RunId: oldRun, RequestId: pending.GetRequestId(), ExpectedPlanSha256: hex.EncodeToString(sum[:]),
	}
	invoke := func(owner, device string, req *sessionv1.ApproveCodingPlanRequest) ([]byte, string, string) {
		t.Helper()
		body, err := protojson.Marshal(req)
		if err != nil {
			t.Fatal(err)
		}
		envelope, err := json.Marshal(map[string]any{"ownerId": owner, "deviceKeyId": device, "request": json.RawMessage(body)})
		if err != nil {
			t.Fatal(err)
		}
		return core.InvokeUnaryJSON("AndroidApproveCodingPlan", envelope, 8*time.Second)
	}
	owner, device := profile.GetOwnerId(), profile.GetDeviceKeyId()
	expect := func(owner, device string, req *sessionv1.ApproveCodingPlanRequest, wanted string) {
		t.Helper()
		if body, code, message := invoke(owner, device, req); code != wanted || len(body) != 0 {
			t.Fatalf("invalid approval: wanted %q with no data, got %q (%s)", wanted, code, message)
		}
	}
	expect(identity.OwnerID([]byte("another plan workspace")), device, request, "failed_precondition")
	expect(owner, identity.Fingerprint([]byte("another plan device")), request, "failed_precondition")
	for _, alter := range []func(*sessionv1.ApproveCodingPlanRequest){
		func(r *sessionv1.ApproveCodingPlanRequest) { r.RunId += "_wrong" },
		func(r *sessionv1.ApproveCodingPlanRequest) { r.RequestId += "_wrong" },
		func(r *sessionv1.ApproveCodingPlanRequest) {
			updated := sha256.Sum256([]byte(plan.GetPlanId() + "\x00" + plan.GetTitle() + "\x00" + plan.GetMarkdown() + "."))
			r.ExpectedPlanSha256 = hex.EncodeToString(updated[:])
		},
	} {
		changed := proto.CloneOf(request)
		alter(changed)
		expect(owner, device, changed, "failed_precondition")
	}
	if err := host.SetMeshPaused(true); err != nil {
		t.Fatal(err)
	}
	defer func() { _ = host.SetMeshPaused(false) }()
	expect(owner, device, request, "unavailable")
	var outbox sessionv1.ListOutboxResponse
	call(svc+"ListOutbox", &sessionv1.ListOutboxRequest{MachineId: machineID}, &outbox)
	if len(outbox.GetEntries()) != 0 {
		t.Fatal("an offline approval entered the outbox")
	}
	if err := host.SetMeshPaused(false); err != nil {
		t.Fatal(err)
	}
	read(func(p *sessionv1.SessionProjection) bool {
		return p.GetSession().GetPendingRequestId() == pending.GetRequestId() &&
			p.GetSession().GetInteractionMode() == planMode && len(p.GetRuns()) == 1
	})
	approve := func() *sessionv1.RespondRuntimeRequestResponse {
		t.Helper()
		body, code, msg := invoke(owner, device, request)
		var receipt sessionv1.RespondRuntimeRequestResponse
		if code != "" || protojson.Unmarshal(body, &receipt) != nil {
			t.Fatalf("the exact live plan could not be approved: %q (%s)", code, msg)
		}
		r, s := receipt.GetRequest(), receipt.GetSession()
		if receipt.GetQueuedOffline() || s.GetOfflineQueued() || s.GetMachineId() != machineID ||
			s.GetSessionId() != session || s.GetInteractionMode() != codeMode || s.GetRuntimeMode() != supervised ||
			s.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_RUNNING ||
			s.GetActiveRunId() == "" || s.GetActiveRunId() == oldRun || s.GetPendingRequestId() != "" ||
			r.GetRequestId() != pending.GetRequestId() || r.GetSessionId() != session || r.GetRunId() != oldRun ||
			r.GetStatus() != sessionv1.RuntimeRequestStatus_RUNTIME_REQUEST_STATUS_RESOLVED ||
			r.GetKind() != pending.GetKind() || r.GetResponseMode() != pending.GetResponseMode() ||
			r.GetResolvedDecision() != sessionv1.ApprovalDecision_APPROVAL_DECISION_ACCEPT_ONCE ||
			r.GetResolvedBy().GetKind() != sessionv1.ActorKind_ACTOR_KIND_OWNER || r.GetResolvedBy().GetId() == "" ||
			r.GetResolvedBy().GetId() == device || !proto.Equal(r.GetPlanReview(), plan) {
			t.Fatalf("unexpected signed plan receipt: %v", &receipt)
		}
		return &receipt
	}
	receipt := approve()
	if !proto.Equal(receipt, approve()) {
		t.Fatal("replaying exact approval changed its receipt")
	}
	differentCommand := proto.CloneOf(request)
	differentCommand.CommandId += "_different"
	expect(owner, device, differentCommand, "failed_precondition")
	after := read(func(p *sessionv1.SessionProjection) bool {
		return p.GetSession().GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_IDLE
	})
	runs := after.GetRuns()
	if len(runs) != 2 || runs[0].GetRunId() != oldRun || runs[1].GetRunId() != receipt.GetSession().GetActiveRunId() ||
		runs[1].GetInteractionMode() != codeMode || runs[1].GetRuntimeMode() != supervised ||
		runs[1].GetPrompt() != "Plan approved. Proceed with implementation in Code mode." ||
		!proto.Equal(runs[1].GetAuthor(), receipt.GetRequest().GetResolvedBy()) {
		t.Fatal("the approval did not start exactly one scoped continuation in Code mode")
	}
	for _, item := range after.GetItems() {
		if item.GetItemId() == anchor.GetItemId() && item.GetSeq() == anchor.GetSeq() && item.GetRunId() == oldRun &&
			item.GetRequestId() == pending.GetRequestId() && item.GetStatus() == "completed" {
			return
		}
	}
	t.Fatal("the completed plan was not anchored on its original timeline item")
}

func TestAndroidParkedPlanApprovalRequiresExactForegroundContract(t *testing.T) {
	core := &Core{}
	const request = `{"machineId":"machine","sessionId":"session","runId":"run","requestId":"request","commandId":"command1","expectedPlanSha256":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}`
	for _, tc := range []struct{ body, code string }{
		{request, "unavailable"},
		{request[:len(request)-1] + `,"approvePlan":true}`, "invalid_argument"},
		{request[:len(request)-1] + `,"feedback":"add another action"}`, "invalid_argument"},
		{request[:len(request)-1] + `,"expectedPlanSha256":"replacement"}`, "invalid_argument"},
		{`null`, "invalid_argument"},
	} {
		envelope := `{"ownerId":"owner","deviceKeyId":"device","request":` + tc.body + `}`
		if data, code, _ := core.InvokeUnaryJSON("AndroidApproveCodingPlan", []byte(envelope), time.Second); code != tc.code || len(data) != 0 {
			t.Errorf("wanted %s, got %s", tc.code, code)
		}
	}
	for _, envelope := range []string{
		`{"ownerId":"owner","ownerId":"other","deviceKeyId":"device","request":` + request + `}`,
		`{"OwnerId":"owner","deviceKeyId":"device","request":` + request + `}`,
		`{"ownerId":"owner","deviceKeyId":"device","request":` + request + `} null`,
	} {
		if data, code, _ := core.InvokeUnaryJSON("AndroidApproveCodingPlan", []byte(envelope), time.Second); code != "invalid_argument" || len(data) != 0 {
			t.Errorf("ambiguous approval envelope was accepted: %q", code)
		}
	}
}
