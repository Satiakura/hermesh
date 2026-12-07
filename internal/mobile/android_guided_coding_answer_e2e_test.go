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

func verifyAndroidGuidedCodingAnswer(t *testing.T, core *Core, host *machine.Machine) {
	const svc = "/hermesh.session.v1.SessionService/"
	const input = `ask-many {"questions":[{"id":"format","options":[{"label":"清单"},{"label":"Report"}]},{"id":"details","allow_other":true},{"id":"extras","optional":true,"multi_select":true,"options":[{"label":"A"},{"label":"B"}]},{"id":"skippable","optional":true}]}`
	const secret = `ask-many {"questions":[{"id":"secret","secret":true}]}`
	machineID := host.MachineID()
	call := func(method string, req, reply proto.Message) {
		t.Helper()
		if err := androidTestJSONCall(core, method, req, reply); err != nil {
			t.Fatal(err)
		}
	}
	var status localv1.GetStatusResponse
	call("GetStatus", &localv1.GetStatusRequest{}, &status)

	start := func(command, prompt string, timeout *uint32) *sessionv1.StartSessionResponse {
		t.Helper()
		var reply sessionv1.StartSessionResponse
		call(svc+"StartSession", &sessionv1.StartSessionRequest{
			MachineId: machineID, ProjectId: "scratch", CommandId: command, InitialPrompt: prompt, QuestionTimeoutSeconds: timeout,
			RuntimeMode:    identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED,
			ModelSelection: &sessionv1.ModelSelection{InstanceId: "scripted", Model: "scripted-fast"},
		}, &reply)
		if reply.GetQueuedOffline() || reply.GetSession().GetSessionId() == "" || reply.GetInitialRun().GetRunId() == "" {
			t.Fatal("expected one live coding turn")
		}
		return &reply
	}
	wait := func(id string, want func(*sessionv1.SessionProjection) bool) *sessionv1.SessionProjection {
		t.Helper()
		ctx, cancel := context.WithTimeout(t.Context(), 12*time.Second)
		defer cancel()
		for {
			var reply sessionv1.GetSessionResponse
			err := androidTestJSONCall(core, svc+"GetSession",
				&sessionv1.GetSessionRequest{MachineId: machineID, SessionId: id, Compact: true, ItemLimit: 24}, &reply)
			if err == nil && !reply.GetFromCache() && want(reply.GetProjection()) {
				return reply.GetProjection()
			}
			select {
			case <-ctx.Done():
				t.Fatalf("execution machine didn't reach the expected state: %v %v", err, reply.GetProjection().GetSession())
			case <-time.After(40 * time.Millisecond):
			}
		}
	}
	pending := func(start *sessionv1.StartSessionResponse, after string) *sessionv1.RuntimeRequest {
		t.Helper()
		var row *sessionv1.RuntimeRequest
		wait(start.GetSession().GetSessionId(), func(p *sessionv1.SessionProjection) bool {
			current := p.GetSession()
			if current.GetPendingRequestId() == "" || current.GetPendingRequestId() == after ||
				current.GetActiveRunId() != start.GetInitialRun().GetRunId() {
				return false
			}
			for _, candidate := range p.GetRequests() {
				if candidate.GetRequestId() == current.GetPendingRequestId() &&
					candidate.GetStatus() == sessionv1.RuntimeRequestStatus_RUNTIME_REQUEST_STATUS_PENDING {
					row = candidate
					return true
				}
			}
			return false
		})
		return row
	}
	send := func(owner, device string, req *sessionv1.AnswerCodingQuestionRequest, expect string) *sessionv1.RespondRuntimeRequestResponse {
		t.Helper()
		request, err := protojson.Marshal(req)
		if err != nil {
			t.Fatal(err)
		}
		body, err := json.Marshal(map[string]any{"ownerId": owner, "deviceKeyId": device, "request": json.RawMessage(request)})
		if err != nil {
			t.Fatal(err)
		}
		data, code, msg := core.InvokeUnaryJSON("AndroidAnswerCodingQuestion", body, 7*time.Second)
		if code != expect || code != "" && len(data) != 0 {
			t.Fatalf("answer returned %q (%s), wanted %q", code, msg, expect)
		}
		if expect != "" {
			return nil
		}
		var result sessionv1.RespondRuntimeRequestResponse
		if err := protojson.Unmarshal(data, &result); err != nil {
			t.Fatal(err)
		}
		return &result
	}

	first := start("guided-coding-start", input+"\n"+input+"\n"+secret, nil)
	row := pending(first, "")
	if len(row.GetUserInput().GetQuestions()) != 4 {
		t.Fatal("expected one actual multi-part question")
	}
	req := &sessionv1.AnswerCodingQuestionRequest{
		CommandId: "guided-coding-answer", MachineId: machineID, SessionId: row.GetSessionId(),
		RunId: row.GetRunId(), RequestId: row.GetRequestId(), Answers: map[string]*sessionv1.CodingQuestionAnswer{
			"format":  {SelectedOptions: []string{"清单"}},
			"details": {CustomText: "Only the updated requirements."},
			"extras":  {SelectedOptions: []string{"A", "B"}},
		},
	}
	owner, device := status.GetOwnerId(), status.GetDeviceKeyId()
	answer := func(req *sessionv1.AnswerCodingQuestionRequest, expect string) *sessionv1.RespondRuntimeRequestResponse {
		t.Helper()
		return send(owner, device, req, expect)
	}
	send(identity.OwnerID([]byte("other guided workspace")), device, req, "failed_precondition")
	send(owner, identity.Fingerprint([]byte("other guided device")), req, "failed_precondition")
	wrong := proto.CloneOf(req)
	wrong.RequestId += "-old"
	answer(wrong, "failed_precondition")
	wrong = proto.CloneOf(req)
	wrong.RunId += "-old"
	answer(wrong, "failed_precondition")
	wrong = proto.CloneOf(req)
	wrong.SessionId += "-old"
	answer(wrong, "not_found")
	wrong = proto.CloneOf(req)
	wrong.Answers["format"].SelectedOptions = []string{"not on this question"}
	answer(wrong, "failed_precondition")
	wrong = proto.CloneOf(req)
	delete(wrong.Answers, "details")
	answer(wrong, "failed_precondition")
	wrong = proto.CloneOf(req)
	wrong.Answers["format"].CustomText = "not both"
	answer(wrong, "invalid_argument")
	core.Pause()
	answer(req, "unavailable")
	core.Resume()
	if err := host.SetMeshPaused(true); err != nil {
		t.Fatal(err)
	}
	defer func() { _ = host.SetMeshPaused(false) }()
	answer(req, "unavailable")
	var outbox sessionv1.ListOutboxResponse
	call(svc+"ListOutbox", &sessionv1.ListOutboxRequest{MachineId: machineID}, &outbox)
	if len(outbox.GetEntries()) != 0 {
		t.Fatal("the disconnected inline answer entered the outbox")
	}
	if err := host.SetMeshPaused(false); err != nil {
		t.Fatal(err)
	}
	if pending(first, "").GetRequestId() != req.GetRequestId() {
		t.Fatal("a rejected or disconnected response advanced the question")
	}
	accepted := answer(req, "")
	if accepted.GetQueuedOffline() || accepted.GetRequest().GetStatus() != sessionv1.RuntimeRequestStatus_RUNTIME_REQUEST_STATUS_RESOLVED ||
		accepted.GetRequest().GetQuestionResolution() != sessionv1.QuestionResolution_QUESTION_RESOLUTION_ANSWERED ||
		len(accepted.GetRequest().GetResolvedAnswers()) != 3 {
		t.Fatal("the host did not confirm all ordinary answers")
	}
	second := pending(first, req.GetRequestId())
	if replay := answer(req, ""); !proto.Equal(replay, accepted) {
		t.Fatal("an exact replay must return its own confirmed result")
	}
	wrong = proto.CloneOf(req)
	wrong.CommandId += "-new"
	answer(wrong, "failed_precondition")
	decline := &sessionv1.AnswerCodingQuestionRequest{
		CommandId: "guided-coding-decline", MachineId: machineID, SessionId: second.GetSessionId(),
		RunId: second.GetRunId(), RequestId: second.GetRequestId(), Decline: true,
	}
	if got := answer(decline, "").GetRequest().GetQuestionResolution(); got != sessionv1.QuestionResolution_QUESTION_RESOLUTION_DECLINED {
		t.Fatal("the inline decline did not reach the host")
	}
	private := pending(first, second.GetRequestId())
	decline.CommandId += "-private"
	decline.RequestId = private.GetRequestId()
	answer(decline, "failed_precondition")
	if pending(first, second.GetRequestId()).GetRequestId() != private.GetRequestId() {
		t.Fatal("a secret-marked question changed")
	}
	var stop sessionv1.InterruptSessionResponse
	call(svc+"InterruptSession", &sessionv1.InterruptSessionRequest{
		MachineId: machineID, SessionId: first.GetSession().GetSessionId(), RunId: first.GetInitialRun().GetRunId(),
		CommandId: "guided-coding-test-cleanup",
	}, &stop)

	timeout := uint32(2)
	late := start("guided-coding-expiring", `ask late|Report|Choose a report|A,B`, &timeout)
	deadline := pending(late, "")
	wait(late.GetSession().GetSessionId(), func(p *sessionv1.SessionProjection) bool {
		for _, item := range p.GetRequests() {
			if item.GetRequestId() == deadline.GetRequestId() &&
				item.GetQuestionResolution() == sessionv1.QuestionResolution_QUESTION_RESOLUTION_TIMED_OUT {
				return true
			}
		}
		return false
	})
	answer(&sessionv1.AnswerCodingQuestionRequest{
		CommandId: "guided-coding-expired", MachineId: machineID, SessionId: deadline.GetSessionId(),
		RunId: deadline.GetRunId(), RequestId: deadline.GetRequestId(), Decline: true,
	}, "failed_precondition")
}
