package mobile

import (
	"bytes"
	"context"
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

// Android assembles history cards from the request and its timeline anchor. Verify
// the same pair on the signed live stream and in the reopened, paginated session.
func verifyAndroidSettledCodingOutcomes(t *testing.T, core *Core, machine string) {
	const svc = "/hermesh.session.v1.SessionService/"
	const submittedSecret = "synthetic-android-ephemeral-secret-33a2130"
	var profile localv1.GetStatusResponse
	if err := androidTestJSONCall(core, "GetStatus", &localv1.GetStatusRequest{}, &profile); err != nil {
		t.Fatal(err)
	}
	type step struct {
		kind       sessionv1.RuntimeRequestKind
		resolution sessionv1.QuestionResolution
		decision   sessionv1.ApprovalDecision
		method     string
		reply      map[string]any
	}
	for _, test := range []struct {
		name, prompt string
		mode         sessionv1.InteractionMode
		steps        []step
	}{
		{
			name: "Questions", mode: sessionv1.InteractionMode_INTERACTION_MODE_CODE,
			prompt: "ask format|Report|Choose a format|清单,Runbook\n" +
				"ask length|Report|Choose a length|Brief,Full\nask-secret Temporary value|Only read into memory",
			steps: []step{
				{
					kind:       sessionv1.RuntimeRequestKind_RUNTIME_REQUEST_KIND_USER_INPUT,
					resolution: sessionv1.QuestionResolution_QUESTION_RESOLUTION_ANSWERED,
					method:     "AndroidSubmitCodingQuickAnswer",
					reply:      map[string]any{"optionLabel": "清单"},
				},
				{
					kind:       sessionv1.RuntimeRequestKind_RUNTIME_REQUEST_KIND_USER_INPUT,
					resolution: sessionv1.QuestionResolution_QUESTION_RESOLUTION_DECLINED,
					method:     svc + "RespondRuntimeRequest",
					reply:      map[string]any{"decline": true},
				},
				{
					kind:     sessionv1.RuntimeRequestKind_RUNTIME_REQUEST_KIND_SECRET_INPUT,
					decision: sessionv1.ApprovalDecision_APPROVAL_DECISION_ACCEPT_ONCE,
					method:   svc + "RespondRuntimeRequest",
					reply:    map[string]any{"secretValue": submittedSecret},
				},
			},
		},
		{
			name: "PlanChangesRequested", mode: sessionv1.InteractionMode_INTERACTION_MODE_PLAN,
			prompt: "propose-artifact README Plan|true|# Plan\\n\\n1. Outline the README",
			steps: []step{{
				kind:     sessionv1.RuntimeRequestKind_RUNTIME_REQUEST_KIND_PLAN_REVIEW,
				decision: sessionv1.ApprovalDecision_APPROVAL_DECISION_DECLINE,
				method:   "AndroidReviseSessionPlan",
				reply:    map[string]any{"feedback": "Add a verification step."},
			}},
		},
		{
			name: "PlanApproved", mode: sessionv1.InteractionMode_INTERACTION_MODE_PLAN,
			prompt: "propose-artifact README Plan|true|# Plan\\n\\n1. Outline the README",
			steps: []step{{
				kind:     sessionv1.RuntimeRequestKind_RUNTIME_REQUEST_KIND_PLAN_REVIEW,
				decision: sessionv1.ApprovalDecision_APPROVAL_DECISION_ACCEPT_ONCE,
				method:   svc + "RespondRuntimeRequest",
				reply:    map[string]any{"approvePlan": true},
			}},
		},
	} {
		t.Run(test.name, func(t *testing.T) {
			rpc := func(method string, request, response proto.Message) {
				t.Helper()
				if err := androidTestJSONCall(core, method, request, response); err != nil {
					t.Fatal(err)
				}
			}
			scope := func(request any) map[string]any {
				return map[string]any{"ownerId": profile.GetOwnerId(), "deviceKeyId": profile.GetDeviceKeyId(), "request": request}
			}
			invoke := func(method string, request map[string]any, response proto.Message) {
				t.Helper()
				body, err := json.Marshal(request)
				if err != nil {
					t.Fatal(err)
				}
				data, code, message := core.InvokeUnaryJSON(method, body, 12*time.Second)
				if code != "" {
					t.Fatalf("%s: %s (%s)", method, code, message)
				}
				if bytes.Contains(data, []byte(submittedSecret)) {
					t.Fatalf("%s exposed the one-time secret", method)
				}
				if err := protojson.Unmarshal(data, response); err != nil {
					t.Fatal(err)
				}
			}
			var start sessionv1.StartSessionResponse
			rpc(svc+"StartSession", &sessionv1.StartSessionRequest{
				CommandId: "android-settled-" + test.name, MachineId: machine, ProjectId: "scratch",
				ModelSelection:  &sessionv1.ModelSelection{InstanceId: "scripted", Model: "scripted-fast"},
				RuntimeMode:     identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED,
				InteractionMode: test.mode, InitialPrompt: test.prompt,
			}, &start)
			session, run := start.GetSession().GetSessionId(), start.GetInitialRun().GetRunId()
			if start.GetQueuedOffline() || session == "" || run == "" {
				t.Fatal("expected a live signed session")
			}
			request, err := protojson.Marshal(&sessionv1.SubscribeSessionRequest{MachineId: machine, SessionId: session})
			if err != nil {
				t.Fatal(err)
			}
			ctx, cancel := context.WithTimeout(t.Context(), 20*time.Second)
			defer cancel()
			stream := core.OpenJSONStream(svc+"SubscribeSession", request)
			defer core.CloseStream(stream)
			disarm := context.AfterFunc(ctx, func() { core.CloseStream(stream) })
			defer disarm()

			waitEvent := func(kind, id string) *sessionv1.SessionEvent {
				t.Helper()
				for {
					data, done, code, message := core.NextStreamFrame(stream)
					if done || code != "" {
						t.Fatalf("waiting for %s: %v (%s %s)", kind, ctx.Err(), code, message)
					}
					if bytes.Contains(data, []byte(submittedSecret)) {
						t.Fatal("session stream exposed the one-time secret")
					}
					var event sessionv1.SessionEvent
					if err := protojson.Unmarshal(data, &event); err != nil {
						t.Fatal(err)
					}
					if event.GetSessionId() != session {
						t.Fatal("received an event for another session")
					}
					if event.GetType() == kind && (id == "" || event.GetRequest().GetRequestId() == id) {
						return &event
					}
				}
			}
			checkAnchor := func(item *sessionv1.TurnItem, request *sessionv1.RuntimeRequest) {
				t.Helper()
				if item.GetKind() != sessionv1.TurnItemKind_TURN_ITEM_KIND_RUNTIME_REQUEST ||
					item.GetSeq() == 0 || item.GetItemId() == "" || item.GetRequestId() != request.GetRequestId() ||
					item.GetSessionId() != session || item.GetRunId() != run ||
					request.GetSessionId() != session || request.GetRunId() != run {
					t.Fatalf("request and timeline anchor must share the exact session and original run: %v %v", item, request)
				}
			}
			var settled []*sessionv1.SessionEvent
			for i, step := range test.steps {
				created := waitEvent("request.created", "")
				pending := created.GetRequest()
				id := pending.GetRequestId()
				checkAnchor(created.GetItem(), pending)
				if id == "" || pending.GetKind() != step.kind || pending.GetStatus() != sessionv1.RuntimeRequestStatus_RUNTIME_REQUEST_STATUS_PENDING {
					t.Fatal("expected the provider's original pending request")
				}
				choice := step.method == "AndroidSubmitCodingQuickAnswer"
				body := map[string]any{}
				for k, v := range step.reply {
					body[k] = v
				}
				if choice {
					body["target"] = map[string]string{"machineId": machine, "sessionId": session,
						"runId": run, "requestId": id, "itemId": "format"}
				} else {
					body["machineId"], body["sessionId"], body["requestId"] = machine, session, id
					body["commandId"] = "android-settled-response-" + id
				}
				if step.method != svc+"RespondRuntimeRequest" {
					body = scope(body)
				}
				var receipt sessionv1.RespondRuntimeRequestResponse
				invoke(step.method, body, &receipt)
				resolved := waitEvent("request.resolved", id)
				row, anchor := resolved.GetRequest(), resolved.GetItem()
				checkAnchor(anchor, row)
				if receipt.GetQueuedOffline() || !proto.Equal(row, receipt.GetRequest()) ||
					row.GetStatus() != sessionv1.RuntimeRequestStatus_RUNTIME_REQUEST_STATUS_RESOLVED ||
					row.GetResolvedBy().GetKind() != sessionv1.ActorKind_ACTOR_KIND_OWNER ||
					row.GetResolvedAt() == nil || row.GetQuestionResolution() != step.resolution ||
					row.GetResolvedDecision() != step.decision || anchor.GetStatus() != "completed" ||
					anchor.GetItemId() != created.GetItem().GetItemId() || anchor.GetSeq() != created.GetItem().GetSeq() {
					t.Fatalf("step %d did not settle at its original anchor: %v", i, row)
				}
				if choice {
					answer := row.GetResolvedAnswers()["format"]
					if len(row.GetResolvedAnswers()) != 1 || !slices.Equal(answer.GetSelectedOptions(), []string{"清单"}) ||
						answer.GetCustomText() != "" || len(answer.GetAttachments()) != 0 {
						t.Fatal("ordinary answer did not preserve its displayed option")
					}
				} else if len(row.GetResolvedAnswers()) != 0 {
					t.Fatal("a declined question, plan or secret acquired an answer payload")
				}
				settled = append(settled, resolved)
			}
			if completed := waitEvent("run.completed", ""); completed.GetSession().GetPendingRequestId() != "" {
				t.Fatal("the provider did not finish following the final reviewed request")
			}
			// The UI detaches its live observer before opening this session again.
			core.CloseStream(stream)
			var reopened sessionv1.GetSessionResponse
			invoke(svc+"GetSession", map[string]any{
				"machineId": machine, "sessionId": session, "compact": true, "itemLimit": 2,
			}, &reopened)
			if reopened.GetFromCache() || !reopened.GetHasEarlierItems() {
				t.Fatal("expected the live first page of the reopened session with earlier history")
			}
			byAnchor := make(map[string]*sessionv1.SessionEvent, len(settled))
			for _, event := range settled {
				byAnchor[event.GetItem().GetItemId()] = event
			}
			page := &reopened
			var before uint64
			for len(byAnchor) != 0 {
				got := page.GetProjection()
				items := got.GetItems()
				if got.GetSession().GetSessionId() != session || got.GetSession().GetMachineId() != machine ||
					len(items) == 0 || before != 0 && items[len(items)-1].GetSeq() >= before {
					t.Fatal("expected a page from the exact session, strictly before its cursor")
				}
				for _, item := range items {
					event := byAnchor[item.GetItemId()]
					if event == nil {
						continue
					}
					want := event.GetRequest()
					checkAnchor(item, want)
					if item.GetStatus() != "completed" || item.GetSeq() != event.GetItem().GetSeq() ||
						!slices.ContainsFunc(got.GetRequests(), func(row *sessionv1.RuntimeRequest) bool { return proto.Equal(row, want) }) {
						t.Fatalf("history did not preserve the exact settled result at its original anchor: %q", want.GetRequestId())
					}
					delete(byAnchor, item.GetItemId())
				}
				if len(byAnchor) == 0 {
					break
				}
				if !page.GetHasEarlierItems() {
					t.Fatalf("history lost %d settled request anchors", len(byAnchor))
				}
				before = items[0].GetSeq()
				page = &sessionv1.GetSessionResponse{}
				invoke(svc+"GetSessionScoped", scope(map[string]any{
					"machineId": machine, "sessionId": session, "compact": true, "itemLimit": 2, "beforeItemSeq": before,
				}), page)
			}
		})
	}
}
