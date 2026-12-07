package mobile

import (
	"context"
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

func verifyAndroidGuidedCodingResume(t *testing.T, core *Core, host *machine.Machine) {
	const svc = "/hermesh.session.v1.SessionService/"
	const prompt = `park-question {"questions":[{"id":"format","options":[{"label":"清单"},{"label":"Report"}]},{"id":"note","optional":true,"allow_other":true}]}`
	machineID := host.MachineID()
	call := func(method string, req, reply proto.Message) {
		t.Helper()
		if err := androidTestJSONCall(core, method, req, reply); err != nil {
			t.Fatal(err)
		}
	}
	var status localv1.GetStatusResponse
	call("GetStatus", &localv1.GetStatusRequest{}, &status)
	read := func(id string, ready func(*sessionv1.SessionProjection) bool) *sessionv1.SessionProjection {
		t.Helper()
		ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
		defer cancel()
		for {
			var reply sessionv1.GetSessionResponse
			err := androidTestJSONCall(core, svc+"GetSession",
				&sessionv1.GetSessionRequest{MachineId: machineID, SessionId: id, Compact: true, ItemLimit: 25}, &reply)
			if err == nil && !reply.GetFromCache() && ready(reply.GetProjection()) {
				return reply.GetProjection()
			}
			select {
			case <-ctx.Done():
				t.Fatalf("coding session did not reach expected state: %v %v", reply.GetProjection(), err)
			case <-time.After(40 * time.Millisecond):
			}
		}
	}
	start := func(command string) (*sessionv1.RuntimeRequest, *sessionv1.TurnItem) {
		t.Helper()
		var reply sessionv1.StartSessionResponse
		call(svc+"StartSession", &sessionv1.StartSessionRequest{
			MachineId: machineID, ProjectId: "scratch", CommandId: command, InitialPrompt: prompt,
			RuntimeMode:    identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED,
			ModelSelection: &sessionv1.ModelSelection{InstanceId: "scripted", Model: "scripted-fast"},
		}, &reply)
		if reply.GetQueuedOffline() || reply.GetSession().GetSessionId() == "" {
			t.Fatal("expected a signed coding session")
		}
		var row *sessionv1.RuntimeRequest
		p := read(reply.GetSession().GetSessionId(), func(p *sessionv1.SessionProjection) bool {
			s := p.GetSession()
			if s.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_WAITING_INPUT || s.GetActiveRunId() != "" ||
				s.GetPendingRequestId() == "" || !s.GetProgress().GetPendingQuestion().GetLocalAnswerAvailable() ||
				s.GetProgress().GetPendingQuestion().GetScopedQuickAnswerAvailable() {
				return false
			}
			for _, r := range p.GetRequests() {
				if r.GetRequestId() == s.GetPendingRequestId() && r.GetRunId() == reply.GetInitialRun().GetRunId() &&
					r.GetResponseMode() == sessionv1.ResponseMode_RESPONSE_MODE_RESUME_TURN &&
					r.GetStatus() == sessionv1.RuntimeRequestStatus_RUNTIME_REQUEST_STATUS_PENDING {
					row = r
					return true
				}
			}
			return false
		})
		for _, item := range p.GetItems() {
			if item.GetRequestId() == row.GetRequestId() && item.GetRunId() == row.GetRunId() && item.GetSeq() > 0 {
				return row, item
			}
		}
		t.Fatal("parked request has no original timeline anchor")
		return nil, nil
	}
	invoke := func(owner, device string, req *sessionv1.AnswerCodingQuestionRequest) ([]byte, string, string) {
		t.Helper()
		request, err := protojson.Marshal(req)
		if err != nil {
			t.Fatal(err)
		}
		body, err := json.Marshal(map[string]any{"ownerId": owner, "deviceKeyId": device, "request": json.RawMessage(request)})
		if err != nil {
			t.Fatal(err)
		}
		return core.InvokeUnaryJSON("AndroidAnswerCodingQuestion", body, 8*time.Second)
	}
	owner, device := status.GetOwnerId(), status.GetDeviceKeyId()
	reject := func(req *sessionv1.AnswerCodingQuestionRequest, expect string) {
		t.Helper()
		data, code, msg := invoke(owner, device, req)
		if code != expect || len(data) != 0 {
			t.Fatalf("wanted %q and no data, got %q (%s)", expect, code, msg)
		}
	}
	assertReceipt := func(body []byte, code, msg string, req *sessionv1.AnswerCodingQuestionRequest) *sessionv1.RespondRuntimeRequestResponse {
		t.Helper()
		if code != "" {
			t.Fatalf("parked guided answer failed: %q (%s)", code, msg)
		}
		var receipt sessionv1.RespondRuntimeRequestResponse
		if err := protojson.Unmarshal(body, &receipt); err != nil {
			t.Fatal(err)
		}
		r, s := receipt.GetRequest(), receipt.GetSession()
		if r.GetSessionId() != req.GetSessionId() || r.GetRunId() != req.GetRunId() || r.GetRequestId() != req.GetRequestId() ||
			r.GetStatus() != sessionv1.RuntimeRequestStatus_RUNTIME_REQUEST_STATUS_RESOLVED ||
			r.GetResponseMode() != sessionv1.ResponseMode_RESPONSE_MODE_RESUME_TURN ||
			r.GetResolvedBy().GetKind() != sessionv1.ActorKind_ACTOR_KIND_OWNER || r.GetResolvedBy().GetId() == "" ||
			receipt.GetQueuedOffline() || s.GetSessionId() != req.GetSessionId() || s.GetMachineId() != machineID ||
			s.GetActiveRunId() == "" || s.GetActiveRunId() == req.GetRunId() || s.GetPendingRequestId() != "" ||
			s.GetQueuedRunCount() != 0 || s.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_RUNNING {
			t.Fatalf("receipt did not confirm the original request and its one new turn: %v", &receipt)
		}
		return &receipt
	}
	reqFor := func(row *sessionv1.RuntimeRequest, decline bool) *sessionv1.AnswerCodingQuestionRequest {
		req := &sessionv1.AnswerCodingQuestionRequest{
			CommandId: "guided-resume-" + row.GetRequestId(), MachineId: machineID, SessionId: row.GetSessionId(),
			RunId: row.GetRunId(), RequestId: row.GetRequestId(), ResumeTurn: true, Decline: decline,
		}
		if !decline {
			req.Answers = map[string]*sessionv1.CodingQuestionAnswer{
				"format": {SelectedOptions: []string{"清单"}},
				"note":   {CustomText: "Only the revised sample."},
			}
		}
		return req
	}
	row, anchor := start("guided-real-park")
	req := reqFor(row, false)
	for _, id := range []struct{ owner, device string }{
		{identity.OwnerID([]byte("other parked guided workspace")), device},
		{owner, identity.Fingerprint([]byte("other parked guided device"))},
	} {
		if body, code, msg := invoke(id.owner, id.device, req); code != "failed_precondition" || len(body) != 0 {
			t.Fatalf("foreign scope returned %q (%s)", code, msg)
		}
	}
	bad := proto.CloneOf(req)
	bad.RunId += "-other"
	reject(bad, "failed_precondition")
	bad = proto.CloneOf(req)
	bad.RequestId += "-other"
	reject(bad, "failed_precondition")
	bad = proto.CloneOf(req)
	bad.ResumeTurn = false
	reject(bad, "failed_precondition")
	bad = proto.CloneOf(req)
	bad.Answers["format"].SelectedOptions = []string{"not listed"}
	reject(bad, "failed_precondition")
	if err := host.SetMeshPaused(true); err != nil {
		t.Fatal(err)
	}
	defer func() { _ = host.SetMeshPaused(false) }()
	reject(req, "unavailable")
	var outbox sessionv1.ListOutboxResponse
	call(svc+"ListOutbox", &sessionv1.ListOutboxRequest{MachineId: machineID}, &outbox)
	if len(outbox.GetEntries()) != 0 {
		t.Fatal("a paused continuation entered the outbox")
	}
	if err := host.SetMeshPaused(false); err != nil {
		t.Fatal(err)
	}
	read(req.GetSessionId(), func(p *sessionv1.SessionProjection) bool {
		return p.GetSession().GetPendingRequestId() == req.GetRequestId() && len(p.GetRuns()) == 1
	})
	type result struct {
		body      []byte
		code, msg string
	}
	taps := make(chan result, 2)
	go func() { body, code, msg := invoke(owner, device, req); taps <- result{body, code, msg} }()
	go func() { body, code, msg := invoke(owner, device, req); taps <- result{body, code, msg} }()
	first, second := <-taps, <-taps
	receipt := assertReceipt(first.body, first.code, first.msg, req)
	if replay := assertReceipt(second.body, second.code, second.msg, req); !proto.Equal(receipt, replay) {
		t.Fatal("two identical taps didn't share their one receipt")
	}
	bad = proto.CloneOf(req)
	bad.Answers["format"].SelectedOptions = []string{"Report"}
	reject(bad, "failed_precondition")
	bad = proto.CloneOf(req)
	bad.CommandId += "-other"
	reject(bad, "failed_precondition")
	idle := read(req.GetSessionId(), func(p *sessionv1.SessionProjection) bool {
		return p.GetSession().GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_IDLE
	})
	if len(idle.GetRuns()) != 2 || idle.GetRuns()[0].GetRunId() != req.GetRunId() ||
		idle.GetRuns()[1].GetRunId() != receipt.GetSession().GetActiveRunId() ||
		idle.GetRuns()[1].GetPrompt() != "Answers to previous questions:\nformat: 清单\nnote: Only the revised sample." ||
		!proto.Equal(idle.GetRuns()[1].GetAuthor(), receipt.GetRequest().GetResolvedBy()) {
		t.Fatal("expected one ordinary continuation in the same context and signed attribution")
	}
	var anchored bool
	for _, item := range idle.GetItems() {
		anchored = anchored || item.GetItemId() == anchor.GetItemId() && item.GetSeq() == anchor.GetSeq() &&
			item.GetRequestId() == row.GetRequestId() && item.GetRunId() == row.GetRunId() && item.GetStatus() == "completed"
	}
	if !anchored || len(idle.GetRequests()) != 1 || !proto.Equal(idle.GetRequests()[0], receipt.GetRequest()) {
		t.Fatal("the original request and anchor were not committed with the continuation")
	}

	declined, _ := start("guided-real-park-decline")
	d := reqFor(declined, true)
	body, code, msg := invoke(owner, device, d)
	dReceipt := assertReceipt(body, code, msg, d)
	if dReceipt.GetRequest().GetQuestionResolution() != sessionv1.QuestionResolution_QUESTION_RESOLUTION_DECLINED ||
		len(dReceipt.GetRequest().GetResolvedAnswers()) != 0 {
		t.Fatal("parked decline submitted content or failed to resume")
	}
}
