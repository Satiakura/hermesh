package mobile

import (
	"context"
	"encoding/json"
	"log/slog"
	"net/http/httptest"
	"slices"
	"strings"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/owner"
	"github.com/hermeshai/hermesh/pkg/relay"
)

// Exercise the actual Android JSON entry against two separately signed app
// devices and two authenticated machines over a local TLS relay.
func TestAndroidCodingQuickAnswerViaSignedRelay(t *testing.T) {
	log := slog.New(slog.DiscardHandler)
	rs, err := relay.New(relay.Config{DataDir: t.TempDir(), Logger: log})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = rs.Close() })
	server := httptest.NewTLSServer(rs.Handler())
	t.Cleanup(server.Close)
	claim, err := rs.ClaimCode()
	if err != nil {
		t.Fatal(err)
	}
	newDevice := func() *Core {
		t.Helper()
		o, err := owner.Open(owner.Config{DataDir: t.TempDir(), Logger: log, NoLocalMachine: true, HTTPClient: server.Client()})
		if err != nil {
			t.Fatal(err)
		}
		c := &Core{o: o, handler: o.LocalHandler(), log: log, streams: map[int64]*ffiStream{}}
		c.Resume()
		t.Cleanup(o.Close)
		t.Cleanup(c.Pause)
		startAndroidTestSigner(t, c)
		return c
	}
	rpc := func(c *Core, method string, req, res proto.Message) {
		t.Helper()
		if err := androidTestJSONCall(c, method, req, res); err != nil {
			t.Fatal(err)
		}
	}
	app, otherApp := newDevice(), newDevice()
	var setup localv1.SetupResponse
	rpc(app, "Setup", &localv1.SetupRequest{RelayUrl: server.URL, ClaimCode: claim,
		RootLabel: "Android answer fixture", RootPlatform: "android"}, &setup)
	var invited localv1.CreateJoinInviteResponse
	rpc(app, "CreateJoinInvite", &localv1.CreateJoinInviteRequest{}, &invited)
	invite, err := owner.ParseInviteLink(invited.GetLink())
	if err != nil {
		t.Fatal(err)
	}
	var joining localv1.RequestJoinResponse
	rpc(otherApp, "RequestJoin", &localv1.RequestJoinRequest{RelayUrl: invite.RelayURL, OwnerId: invite.OwnerID,
		InviteKey: invite.Key, RootLabel: "Other Android fixture", RootPlatform: "android"}, &joining)
	rpc(app, "ApproveDevicePairing", &localv1.ApproveDevicePairingRequest{Code: joining.GetCode()},
		&localv1.ApproveDevicePairingResponse{})
	var joined localv1.WaitJoinResponse
	rpc(otherApp, "WaitJoin", &localv1.WaitJoinRequest{Code: joining.GetCode()}, &joined)
	if !joined.GetDone() || joined.GetMatchRequired() {
		t.Fatal("the independently signed Android recipient did not join the workspace")
	}
	rpc(otherApp, "ConfirmJoin", &localv1.ConfirmJoinRequest{Code: joining.GetCode(), Accept: true},
		&localv1.ConfirmJoinResponse{})
	var status, otherStatus localv1.GetStatusResponse
	rpc(app, "GetStatus", &localv1.GetStatusRequest{}, &status)
	rpc(otherApp, "GetStatus", &localv1.GetStatusRequest{}, &otherStatus)
	ownerID, deviceID := status.GetOwnerId(), status.GetDeviceKeyId()
	if ownerID != setup.GetOwnerId() || ownerID != otherStatus.GetOwnerId() || deviceID == "" ||
		otherStatus.GetDeviceKeyId() == "" || deviceID == otherStatus.GetDeviceKeyId() {
		t.Fatal("expected two different signing devices in one verified owner workspace")
	}
	ctx, cancel := context.WithTimeout(t.Context(), 45*time.Second)
	defer cancel()
	host := androidGrantScopeHost(t, ctx, app, server.URL, ownerID, server.Client(), log)
	otherHost := androidGrantScopeHost(t, ctx, app, server.URL, ownerID, server.Client(), log)

	const service = "/hermesh.session.v1.SessionService/"
	const method = "AndroidSubmitCodingQuickAnswer"
	machineID := host.MachineID()
	var start sessionv1.StartSessionResponse
	rpc(app, service+"StartSession", &sessionv1.StartSessionRequest{
		MachineId: machineID, ProjectId: "scratch", CommandId: "android-quick-answer-fixture",
		InitialPrompt:  "ask format|Report|Choose a report format|清单,Runbook\nask detail|Report|Choose length|Brief,Full",
		ModelSelection: &sessionv1.ModelSelection{InstanceId: "scripted", Model: "scripted-fast"},
		RuntimeMode:    identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED,
		Workspace:      &sessionv1.WorkspaceStrategy{Mode: identityv1.Workspace_WORKSPACE_IN_PLACE},
	}, &start)
	sessionID, runID := start.GetSession().GetSessionId(), start.GetInitialRun().GetRunId()
	if start.GetQueuedOffline() || sessionID == "" || runID == "" {
		t.Fatal("fixture did not start one live coding turn")
	}
	wait := func(label string, ok func(*sessionv1.SessionProjection) bool) *sessionv1.SessionProjection {
		t.Helper()
		for {
			var reply sessionv1.GetSessionResponse
			err := androidTestJSONCall(app, service+"GetSession",
				&sessionv1.GetSessionRequest{MachineId: machineID, SessionId: sessionID, ItemLimit: 30}, &reply)
			if err == nil && !reply.GetFromCache() && ok(reply.GetProjection()) {
				return reply.GetProjection()
			}
			select {
			case <-ctx.Done():
				t.Fatalf("%s: %v; session=%v", label, err, reply.GetProjection().GetSession())
			case <-time.After(50 * time.Millisecond):
			}
		}
	}
	pending := func(item, label string) *sessionv1.RuntimeRequest {
		t.Helper()
		var row *sessionv1.RuntimeRequest
		wait("exact live question didn't appear", func(p *sessionv1.SessionProjection) bool {
			s := p.GetSession()
			if s.GetPendingRequestId() == "" || s.GetActiveRunId() != runID ||
				s.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_WAITING_INPUT ||
				!s.GetProgress().GetPendingQuestion().GetScopedQuickAnswerAvailable() {
				return false
			}
			for _, request := range p.GetRequests() {
				questions := request.GetUserInput().GetQuestions()
				if request.GetRequestId() == s.GetPendingRequestId() && request.GetRunId() == runID &&
					request.GetStatus() == sessionv1.RuntimeRequestStatus_RUNTIME_REQUEST_STATUS_PENDING &&
					len(questions) == 1 && questions[0].GetId() == item &&
					slices.ContainsFunc(questions[0].GetOptions(), func(o *sessionv1.QuestionOption) bool {
						return o.GetLabel() == label
					}) {
					row = request
					return true
				}
			}
			return false
		})
		return row
	}
	type target struct {
		Machine string `json:"machineId"`
		Session string `json:"sessionId"`
		Run     string `json:"runId"`
		Request string `json:"requestId"`
		Item    string `json:"itemId"`
	}
	body := func(device string, target target, option string) []byte {
		t.Helper()
		encoded, err := json.Marshal(map[string]any{"ownerId": ownerID, "deviceKeyId": device,
			"request": map[string]any{"target": target, "optionLabel": option}})
		if err != nil {
			t.Fatal(err)
		}
		return encoded
	}
	reject := func(c *Core, payload []byte, wanted string) {
		t.Helper()
		if _, code, detail := c.InvokeUnaryJSON(method, payload, 7*time.Second); code != wanted {
			t.Fatalf("answer should fail as %s, got %q (%s)", wanted, code, detail)
		}
	}
	first := pending("format", "清单")
	chosen := target{machineID, sessionID, runID, first.GetRequestId(), "format"}
	encoded := body(deviceID, chosen, "清单")
	stale := chosen
	stale.Request += "-stale"
	reject(app, body(deviceID, stale, "清单"), "failed_precondition")
	stale = chosen
	stale.Item = "different-item"
	reject(app, body(deviceID, stale, "清单"), "failed_precondition")
	stale = chosen
	stale.Run += "-stale"
	reject(app, body(deviceID, stale, "清单"), "failed_precondition")
	reject(app, body(deviceID, chosen, "Former option"), "failed_precondition")
	reject(otherApp, encoded, "failed_precondition")
	stale = chosen
	stale.Machine = otherHost.MachineID()
	reject(app, body(deviceID, stale, "清单"), "failed_precondition")
	if got := pending("format", "清单"); got.GetRequestId() != first.GetRequestId() {
		t.Fatal("a refused request changed the live question")
	}
	outboxEmpty := func() {
		t.Helper()
		var outbox sessionv1.ListOutboxResponse
		rpc(app, service+"ListOutbox", &sessionv1.ListOutboxRequest{MachineId: machineID}, &outbox)
		if len(outbox.GetEntries()) != 0 {
			t.Fatal("a quick answer entered the durable offline outbox")
		}
	}
	if err := host.SetMeshPaused(true); err != nil {
		t.Fatal(err)
	}
	defer func() { _ = host.SetMeshPaused(false) }()
	reject(app, encoded, "unavailable")
	outboxEmpty()
	if err := host.SetMeshPaused(false); err != nil {
		t.Fatal(err)
	}
	if got := pending("format", "清单"); got.GetRequestId() != first.GetRequestId() {
		t.Fatal("the disconnected answer affected the live question or was replayed after reconnecting")
	}

	type result struct {
		data         []byte
		code, detail string
	}
	receipts, ready := make(chan result, 2), make(chan struct{})
	for range 2 {
		go func() {
			<-ready
			data, code, detail := app.InvokeUnaryJSON(method, encoded, 15*time.Second)
			receipts <- result{data, code, detail}
		}()
	}
	close(ready)
	var author string
	checkReceipt := func(got result, target target, label string) *sessionv1.RespondRuntimeRequestResponse {
		t.Helper()
		var reply sessionv1.RespondRuntimeRequestResponse
		if got.code != "" {
			t.Fatalf("quick answer failed: %s (%s)", got.code, got.detail)
		}
		if err := protojson.Unmarshal(got.data, &reply); err != nil {
			t.Fatal(err)
		}
		request := reply.GetRequest()
		answer := request.GetResolvedAnswers()[target.Item]
		actor := request.GetResolvedBy()
		if reply.GetQueuedOffline() || reply.GetSession().GetMachineId() != target.Machine ||
			reply.GetSession().GetSessionId() != target.Session || request.GetRequestId() != target.Request ||
			request.GetRunId() != target.Run || request.GetStatus() != sessionv1.RuntimeRequestStatus_RUNTIME_REQUEST_STATUS_RESOLVED ||
			request.GetQuestionResolution() != sessionv1.QuestionResolution_QUESTION_RESOLUTION_ANSWERED ||
			actor.GetKind() != sessionv1.ActorKind_ACTOR_KIND_OWNER || len(actor.GetId()) != 52 ||
			author != "" && actor.GetId() != author ||
			len(request.GetResolvedAnswers()) != 1 || !slices.Equal(answer.GetSelectedOptions(), []string{label}) ||
			answer.GetCustomText() != "" || len(answer.GetAttachments()) != 0 {
			t.Fatalf("quick answer did not confirm only the exact live question and displayed option: %v", &reply)
		}
		// The machine attributes results to the signed link's delegated device key,
		// rather than the workspace root key returned by GetStatus.
		author = actor.GetId()
		return &reply
	}
	accepted := checkReceipt(<-receipts, chosen, "清单")
	if repeat := checkReceipt(<-receipts, chosen, "清单"); !proto.Equal(repeat, accepted) {
		t.Fatal("concurrent taps didn't receive the same confirmed receipt")
	}
	second := pending("detail", "Brief")
	if second.GetRequestId() == first.GetRequestId() {
		t.Fatal("fixture must have a distinct next question in the same run")
	}
	reject(app, body(deviceID, chosen, "Runbook"), "failed_precondition")
	reject(otherApp, body(otherStatus.GetDeviceKeyId(), chosen, "清单"), "failed_precondition")
	data, code, detail := app.InvokeUnaryJSON(method, encoded, 7*time.Second)
	if replay := checkReceipt(result{data, code, detail}, chosen, "清单"); !proto.Equal(replay, accepted) {
		t.Fatal("replaying a settled selection didn't return its original receipt")
	}
	if got := pending("detail", "Brief"); got.GetRequestId() != second.GetRequestId() {
		t.Fatal("old responses modified the replacement question")
	}
	next := target{machineID, sessionID, runID, second.GetRequestId(), "detail"}
	data, code, detail = app.InvokeUnaryJSON(method, body(deviceID, next, "Brief"), 7*time.Second)
	checkReceipt(result{data, code, detail}, next, "Brief")
	idle := wait("scripted provider never received the two attached answers", func(p *sessionv1.SessionProjection) bool {
		return p.GetSession().GetActiveRunId() == "" && p.GetSession().GetPendingRequestId() == "" &&
			p.GetSession().GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_IDLE
	})
	var spoken strings.Builder
	for _, item := range idle.GetItems() {
		if item.GetRunId() == runID && item.GetKind() == sessionv1.TurnItemKind_TURN_ITEM_KIND_ASSISTANT_MESSAGE {
			spoken.WriteString(item.GetText())
		}
	}
	if len(idle.GetRuns()) != 1 || idle.GetRuns()[0].GetStatus() != sessionv1.RunStatus_RUN_STATUS_COMPLETED ||
		idle.GetSession().GetQueuedRunCount() != 0 || strings.Count(spoken.String(), "answer=清单") != 1 ||
		strings.Count(spoken.String(), "answer=Brief") != 1 || strings.Contains(spoken.String(), "Runbook") {
		t.Fatalf("the provider did not receive one exact answer per question in the single original run: %q", spoken.String())
	}
	outboxEmpty()
}
