package mobile

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"strings"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/machine"
	"github.com/hermeshai/hermesh/internal/owner"
)

func verifyAndroidInlinePlanResponse(t *testing.T, core *Core, host *machine.Machine) {
	const procedure = "/hermesh.session.v1.SessionService/"
	const planMode = sessionv1.InteractionMode_INTERACTION_MODE_PLAN
	const codeMode = sessionv1.InteractionMode_INTERACTION_MODE_CODE
	const supervised = identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED
	call := func(method string, args, out proto.Message) {
		t.Helper()
		if err := androidTestJSONCall(core, method, args, out); err != nil {
			t.Fatal(err)
		}
	}
	var profile localv1.GetStatusResponse
	call("GetStatus", &localv1.GetStatusRequest{}, &profile)
	check := func(session string, accept func(*sessionv1.SessionProjection) bool) *sessionv1.SessionProjection {
		t.Helper()
		ctx, cancel := context.WithTimeout(t.Context(), 12*time.Second)
		defer cancel()
		for {
			var read sessionv1.GetSessionResponse
			err := androidTestJSONCall(core, procedure+"GetSession", &sessionv1.GetSessionRequest{
				MachineId: host.MachineID(), SessionId: session, Compact: true, ItemLimit: 25,
			}, &read)
			if err == nil && !read.GetFromCache() && accept(read.GetProjection()) {
				return read.GetProjection()
			}
			select {
			case <-ctx.Done():
				t.Fatalf("exact host did not reach expected plan state: %v (%v)", read.GetProjection(), err)
			case <-time.After(35 * time.Millisecond):
			}
		}
	}
	for _, tc := range []struct {
		name, prompt    string
		approve, parked bool
	}{
		{"LiveApproval", "propose-plan 现场计划|# Étape\\n一步", true, false},
		{"LiveFeedback", "propose-plan 现场反馈|# Étape\\n第二步", false, false},
		{"ParkedFeedback", "propose-artifact 可修订方案|true|# Étape\\n第三步", false, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			var started sessionv1.StartSessionResponse
			call(procedure+"StartSession", &sessionv1.StartSessionRequest{
				MachineId: host.MachineID(), ProjectId: "scratch", CommandId: "android-inline-plan-" + tc.name,
				InteractionMode: planMode, RuntimeMode: supervised, InitialPrompt: tc.prompt,
				ModelSelection: &sessionv1.ModelSelection{InstanceId: "scripted", Model: "scripted-fast"},
			}, &started)
			session := started.GetSession().GetSessionId()
			run := started.GetInitialRun().GetRunId()
			var pending *sessionv1.RuntimeRequest
			wantPhase := sessionv1.ResponseMode_RESPONSE_MODE_LIVE_RPC
			if tc.parked {
				wantPhase = sessionv1.ResponseMode_RESPONSE_MODE_RESUME_TURN
			}
			waiting := func(p *sessionv1.SessionProjection) bool {
				if p.GetSession().GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_WAITING_INPUT {
					return false
				}
				for _, row := range p.GetRequests() {
					if row.GetRequestId() == p.GetSession().GetPendingRequestId() && row.GetRunId() == run &&
						row.GetKind() == sessionv1.RuntimeRequestKind_RUNTIME_REQUEST_KIND_PLAN_REVIEW &&
						row.GetResponseMode() == wantPhase && row.GetStatus() == sessionv1.RuntimeRequestStatus_RUNTIME_REQUEST_STATUS_PENDING {
						pending = row
						return true
					}
				}
				return false
			}
			check(session, waiting)
			plan := pending.GetPlanReview()
			sum := sha256.Sum256([]byte(plan.GetPlanId() + "\x00" + plan.GetTitle() + "\x00" + plan.GetMarkdown()))
			req := owner.AndroidInlinePlanRequest{Machine: host.MachineID(), Session: session, Run: run, ID: pending.GetRequestId(),
				Command: "android-inline-review-" + tc.name, PlanSHA: hex.EncodeToString(sum[:]), Approve: &tc.approve}
			if !tc.approve {
				req.Feedback = "请保留 É 字符并核对回滚。"
			}
			invoke := func(device string, action owner.AndroidInlinePlanRequest, expected string) []byte {
				t.Helper()
				body, err := json.Marshal(map[string]any{"ownerId": profile.GetOwnerId(), "deviceKeyId": device, "request": action})
				if err != nil {
					t.Fatal(err)
				}
				data, code, msg := core.InvokeUnaryJSON("AndroidRespondInlinePlan", body, 12*time.Second)
				if code != expected || expected != "" && len(data) != 0 {
					t.Fatalf("exact inline plan wanted %q, got %q (%s)", expected, code, msg)
				}
				return data
			}
			if tc.approve {
				invoke("other-android-device", req, "failed_precondition")
				stale := req
				stale.PlanSHA = strings.Repeat("0", 64)
				invoke(profile.GetDeviceKeyId(), stale, "failed_precondition")
				stale = req
				stale.Run += "-other"
				invoke(profile.GetDeviceKeyId(), stale, "failed_precondition")
				if err := host.SetMeshPaused(true); err != nil {
					t.Fatal(err)
				}
				defer func() { _ = host.SetMeshPaused(false) }()
				invoke(profile.GetDeviceKeyId(), req, "unavailable")
				var outbox sessionv1.ListOutboxResponse
				call(procedure+"ListOutbox", &sessionv1.ListOutboxRequest{MachineId: host.MachineID()}, &outbox)
				if len(outbox.GetEntries()) != 0 {
					t.Fatal("An offline plan action entered the outbox")
				}
				if err := host.SetMeshPaused(false); err != nil {
					t.Fatal(err)
				}
				check(session, waiting)
			}
			if tc.parked {
				wrong := req
				yes := true
				wrong.Approve, wrong.Feedback = &yes, ""
				invoke(profile.GetDeviceKeyId(), wrong, "failed_precondition")
			}
			var receipt sessionv1.RespondRuntimeRequestResponse
			if err := protojson.Unmarshal(invoke(profile.GetDeviceKeyId(), req, ""), &receipt); err != nil {
				t.Fatal(err)
			}
			result := receipt.GetRequest()
			wantMode, wantDecision := planMode, sessionv1.ApprovalDecision_APPROVAL_DECISION_DECLINE
			if tc.approve {
				wantMode, wantDecision = codeMode, sessionv1.ApprovalDecision_APPROVAL_DECISION_ACCEPT_ONCE
			}
			if receipt.GetQueuedOffline() || receipt.GetSession().GetInteractionMode() != wantMode ||
				result.GetResponseMode() != wantPhase || result.GetRunId() != run || result.GetRequestId() != req.ID ||
				result.GetResolvedDecision() != wantDecision || result.GetResolvedFeedback() != req.Feedback ||
				!proto.Equal(result.GetPlanReview(), plan) {
				t.Fatalf("Host did not confirm the exact plan decision: %v", &receipt)
			}
			req.Command += "-repeat"
			invoke(profile.GetDeviceKeyId(), req, "failed_precondition")
			settled := check(session, func(p *sessionv1.SessionProjection) bool {
				return p.GetSession().GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_IDLE
			})
			if tc.parked {
				if len(settled.GetRuns()) != 2 || settled.GetRuns()[1].GetPrompt() != "Please revise the plan: "+req.Feedback {
					t.Fatal("Parked feedback did not use the legacy exact revision path")
				}
			} else {
				marker := "plan_feedback=" + req.Feedback
				if tc.approve {
					marker = "plan_approved=true"
				}
				if len(settled.GetRuns()) != 1 || settled.GetRuns()[0].GetRunId() != run ||
					!strings.Contains(settled.GetSession().GetResult(), marker) {
					t.Fatalf("Live response did not reach only the original scripted run: %v", settled.GetSession().GetResult())
				}
			}
		})
	}
}

func TestAndroidInlinePlanRequiresExactForegroundScope(t *testing.T) {
	const alias = "AndroidRespondInlinePlan"
	core := &Core{}
	scope := `{"ownerId":"o_aaaaaaaaaaaaaaaaaaaaaaaa","deviceKeyId":"` + strings.Repeat("a", 52) +
		`","request":{"machineId":"m_aaaaaaaaaaaaaaaaaaaaaaaa","sessionId":"s_fixture","runId":"run_fixture",` +
		`"requestId":"req_fixture","commandId":"review-fixture","expectedPlanSha256":"` + strings.Repeat("a", 64) + `"`
	for _, suffix := range []string{`}}`, `,"approve":false}}`, `,"approve":true,"feedback":"mixed"}}`,
		`,"approve":true,"approvePlan":true}}`, `,"approve":true,"answers":{}}}`} {
		if _, code, _ := core.InvokeUnaryJSON(alias, []byte(scope+suffix), time.Second); code != "invalid_argument" {
			t.Errorf("accepted a malformed inline action: %q", code)
		}
	}
	if _, code, _ := core.InvokeUnaryJSON(alias, []byte(scope+`,"approve":true}}`), time.Second); code != "unavailable" {
		t.Fatalf("an exact request must still require the foreground workspace: %q", code)
	}
}
