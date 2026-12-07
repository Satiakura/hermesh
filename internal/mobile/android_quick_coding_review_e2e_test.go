package mobile

import (
	"bytes"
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
	"google.golang.org/protobuf/types/known/timestamppb"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/owner"
	"github.com/hermeshai/hermesh/pkg/identity"
	"github.com/hermeshai/hermesh/pkg/relay"
)

// A sealed hint still has to match the live question on the authenticated coding machine.
func TestAndroidCodingQuickReviewViaSignedRelay(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 50*time.Second)
	t.Cleanup(cancel)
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
	d, err := owner.Open(owner.Config{DataDir: t.TempDir(), Logger: log, NoLocalMachine: true, HTTPClient: server.Client()})
	if err != nil {
		t.Fatal(err)
	}
	app := &Core{o: d, handler: d.LocalHandler(), log: log, streams: map[int64]*ffiStream{}}
	app.Resume()
	t.Cleanup(d.Close)
	t.Cleanup(app.Pause)
	startAndroidTestSigner(t, app)
	rpc := func(method string, req, reply proto.Message) {
		t.Helper()
		if err := androidTestJSONCall(app, method, req, reply); err != nil {
			t.Fatal(err)
		}
	}
	var setup localv1.SetupResponse
	rpc("Setup", &localv1.SetupRequest{RelayUrl: server.URL, ClaimCode: claim,
		RootLabel: "Android notification review fixture", RootPlatform: "android"}, &setup)
	var status localv1.GetStatusResponse
	rpc("GetStatus", &localv1.GetStatusRequest{}, &status)
	ownerID, deviceID := status.GetOwnerId(), status.GetDeviceKeyId()
	if ownerID != setup.GetOwnerId() || deviceID == "" {
		t.Fatal("expected the securely paired Android workspace")
	}
	host := androidGrantScopeHost(t, ctx, app, server.URL, ownerID, server.Client(), log)
	otherHost := androidGrantScopeHost(t, ctx, app, server.URL, ownerID, server.Client(), log)
	machineID := host.MachineID()

	const service = "/hermesh.session.v1.SessionService/"
	const review, submit = "AndroidReviewCodingQuickAnswer", "AndroidSubmitCodingQuickAnswer"
	var start sessionv1.StartSessionResponse
	rpc(service+"StartSession", &sessionv1.StartSessionRequest{
		MachineId: machineID, ProjectId: "scratch", CommandId: "android-notice-review-fixture",
		InitialPrompt:  "ask format|Report|Choose a report format|清单,Runbook\nask detail|Report|Choose length|Brief,Full",
		ModelSelection: &sessionv1.ModelSelection{InstanceId: "scripted", Model: "scripted-fast"},
		RuntimeMode:    identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED,
		Workspace:      &sessionv1.WorkspaceStrategy{Mode: identityv1.Workspace_WORKSPACE_IN_PLACE},
	}, &start)
	sessionID, runID := start.GetSession().GetSessionId(), start.GetInitialRun().GetRunId()
	if start.GetQueuedOffline() || sessionID == "" || runID == "" {
		t.Fatal("fixture did not start the one live coding turn")
	}
	wait := func(label string, ready func(*sessionv1.SessionProjection) bool) *sessionv1.SessionProjection {
		t.Helper()
		for {
			var got sessionv1.GetSessionResponse
			err := androidTestJSONCall(app, service+"GetSession",
				&sessionv1.GetSessionRequest{MachineId: machineID, SessionId: sessionID, ItemLimit: 30}, &got)
			if err == nil && !got.GetFromCache() && ready(got.GetProjection()) {
				return got.GetProjection()
			}
			select {
			case <-ctx.Done():
				t.Fatalf("%s: %v (last status %s)", label, err, got.GetProjection().GetSession().GetStatus())
			case <-time.After(35 * time.Millisecond):
			}
		}
	}
	pending := func(item string) *sessionv1.Question {
		t.Helper()
		got := wait("expected the live coding question "+item, func(p *sessionv1.SessionProjection) bool {
			s := p.GetSession()
			q := s.GetProgress().GetPendingQuestion()
			return s.GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_WAITING_INPUT &&
				s.GetActiveRunId() == runID && q.GetScopedQuickAnswerAvailable() &&
				s.GetPendingRequestId() != "" && q.GetQuestionId() == s.GetPendingRequestId() &&
				len(q.GetItems()) == 1 && q.GetItems()[0].GetId() == item
		})
		return got.GetSession().GetProgress().GetPendingQuestion()
	}

	type tap struct {
		Owner   string `json:"ownerId"`
		Device  string `json:"deviceKeyId"`
		Machine string `json:"machineId"`
		Session string `json:"sessionId"`
		Request string `json:"requestId"`
	}
	type noticeHint struct {
		Kind     string `json:"kind"`
		Machine  string `json:"machineId"`
		Session  string `json:"sessionId"`
		Question string `json:"questionId"`
	}
	secret := bytes.Repeat([]byte{27}, 32)
	public, err := NoticePublicKey(secret)
	if err != nil {
		t.Fatal(err)
	}
	open := func(q *sessionv1.Question) noticeHint {
		t.Helper()
		sealed, err := identity.SealNotice(public, &sessionv1.Notice{
			Kind: "question", At: timestamppb.Now(), MachineId: machineID, SessionId: sessionID,
			Title: "Fixture coding review", Question: q, Prompt: "PRIVATE_FIXTURE_NOTICE_PROMPT",
		})
		if err != nil {
			t.Fatal(err)
		}
		raw, err := OpenNoticeJSON(secret, sealed)
		var hint noticeHint
		if err != nil || json.Unmarshal(raw, &hint) != nil || hint.Kind != "question" || hint.Machine != machineID ||
			hint.Session != sessionID || bytes.Contains(raw, []byte("PRIVATE_FIXTURE_NOTICE_PROMPT")) ||
			bytes.Contains(raw, []byte(`"options"`)) || bytes.Contains(raw, []byte(`"items"`)) {
			t.Fatal("notification opening must expose only the authenticated route hint, not a question form or prompt")
		}
		return hint
	}
	body := func(hint noticeHint) tap { return tap{ownerID, deviceID, hint.Machine, hint.Session, hint.Question} }
	invoke := func(method string, args any) ([]byte, string, string) {
		t.Helper()
		wire, err := json.Marshal(args)
		if err != nil {
			t.Fatal(err)
		}
		return app.InvokeUnaryJSON(method, wire, 8*time.Second)
	}
	reject := func(args any, wanted string) {
		t.Helper()
		raw, code, detail := invoke(review, args)
		if code != wanted || len(raw) != 0 {
			t.Fatalf("review should fail with %s and no session or controls, got %q (%s)", wanted, code, detail)
		}
	}
	show := func(hint noticeHint, item string, expected ...string) *sessionv1.Session {
		t.Helper()
		raw, code, detail := invoke(review, body(hint))
		if code != "" {
			t.Fatalf("live notification review did not open: %s (%s)", code, detail)
		}
		var result map[string]json.RawMessage
		var row sessionv1.Session
		if json.Unmarshal(raw, &result) != nil || len(result) != 1 || protojson.Unmarshal(result["session"], &row) != nil {
			t.Fatal("review must return only a minimal session for the explicit notification")
		}
		q := row.GetProgress().GetPendingQuestion()
		if row.GetMachineId() != machineID || row.GetSessionId() != sessionID || row.GetActiveRunId() != runID ||
			row.GetAgent() == "" || row.GetPendingRequestId() != hint.Question ||
			row.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_WAITING_INPUT ||
			q.GetQuestionId() != hint.Question || !q.GetLocalAnswerAvailable() || !q.GetScopedQuickAnswerAvailable() ||
			len(q.GetItems()) != 1 || q.GetItems()[0].GetId() != item || q.GetItems()[0].GetText() == "" {
			t.Fatal("review did not authorize the exact current machine, session, request and choice item")
		}
		choice := q.GetItems()[0]
		labels := make([]string, 0, len(choice.GetOptions()))
		for _, option := range choice.GetOptions() {
			if option.GetDescription() != "" || option.GetId() != "" {
				t.Fatal("review must return only safe option labels")
			}
			labels = append(labels, option.GetLabel())
		}
		if choice.GetSecret() || choice.GetMultiSelect() || choice.GetOptional() || choice.GetAllowOther() ||
			!slices.Equal(labels, expected) {
			t.Fatal("the review exposed unsafe or different controls from that live question")
		}
		var safeFields map[string]json.RawMessage
		if json.Unmarshal(result["session"], &safeFields) != nil ||
			len(safeFields) != 7 {
			t.Fatal("the review exposed full session or workspace metadata")
		}
		for _, key := range []string{"machineId", "sessionId", "status", "activeRunId", "pendingRequestId", "agent", "progress"} {
			if _, ok := safeFields[key]; !ok {
				t.Fatalf("the review did not preserve an exact validated %s", key)
			}
		}
		return &row
	}
	answer := func(row *sessionv1.Session, label string) {
		t.Helper()
		item := row.GetProgress().GetPendingQuestion().GetItems()[0].GetId()
		command := &sessionv1.AnswerQuickCodingQuestionRequest{
			Target: &sessionv1.QuickCodingQuestionTarget{
				MachineId: row.GetMachineId(), SessionId: row.GetSessionId(), RunId: row.GetActiveRunId(),
				RequestId: row.GetPendingRequestId(), ItemId: item,
			}, OptionLabel: label,
		}
		request, err := protojson.Marshal(command)
		if err != nil {
			t.Fatal(err)
		}
		raw, code, detail := invoke(submit, map[string]any{"ownerId": ownerID, "deviceKeyId": deviceID, "request": json.RawMessage(request)})
		var receipt sessionv1.RespondRuntimeRequestResponse
		if code != "" || protojson.Unmarshal(raw, &receipt) != nil {
			t.Fatalf("explicit reviewed answer failed: %s (%s)", code, detail)
		}
		q := receipt.GetRequest()
		if receipt.GetQueuedOffline() || q.GetRunId() != runID || q.GetRequestId() != row.GetPendingRequestId() ||
			q.GetResolvedBy().GetKind() != sessionv1.ActorKind_ACTOR_KIND_OWNER ||
			!slices.Equal(q.GetResolvedAnswers()[item].GetSelectedOptions(), []string{label}) {
			t.Fatal("explicit answer must settle only the selected live question and option")
		}
	}

	first := pending("format")
	hint := open(first)
	if hint.Question != first.GetQuestionId() {
		t.Fatal("the sealed tap didn't preserve the exact pending request ID")
	}
	legacy := proto.CloneOf(first)
	legacy.ScopedQuickAnswerAvailable = false
	if open(legacy).Question != "" {
		t.Fatal("an older notice without the scoped marker should have no quick-review hint")
	}
	for _, edit := range []func(*tap){
		func(v *tap) { v.Owner = identity.OwnerID([]byte("other Android workspace")) },
		func(v *tap) { v.Device = strings.Repeat("z", 52) },
		func(v *tap) { v.Machine = otherHost.MachineID() },
		func(v *tap) { v.Request += "-unrelated" },
	} {
		wrong := body(hint)
		edit(&wrong)
		reject(wrong, "failed_precondition")
	}
	reject(map[string]any{"ownerId": ownerID, "deviceKeyId": deviceID,
		"machineId": machineID, "sessionId": sessionID, "requestId": hint.Question, "optionLabel": "Runbook"}, "invalid_argument")

	app.Pause()
	reject(body(hint), "unavailable")
	app.Resume()
	if err := host.SetMeshPaused(true); err != nil {
		t.Fatal(err)
	}
	defer func() { _ = host.SetMeshPaused(false) }()
	reject(body(hint), "unavailable")
	if err := host.SetMeshPaused(false); err != nil {
		t.Fatal(err)
	}
	if pending("format").GetQuestionId() != hint.Question {
		t.Fatal("wrong or inactive review did not preserve the original pending question")
	}
	approved := show(hint, "format", "清单", "Runbook")
	show(hint, "format", "清单", "Runbook")
	if pending("format").GetQuestionId() != hint.Question {
		t.Fatal("opening a notification or rereviewing its choices implicitly answered it")
	}
	answer(approved, "清单")
	second := pending("detail")
	if second.GetQuestionId() == hint.Question {
		t.Fatal("fixture did not replace the first question")
	}
	reject(body(hint), "failed_precondition")
	replacement := open(second)
	if replacement.Question != second.GetQuestionId() {
		t.Fatal("the second notification does not bind its own request")
	}
	secondReview := show(replacement, "detail", "Brief", "Full")
	if pending("detail").GetQuestionId() != replacement.Question {
		t.Fatal("an old notification modified the replacement question")
	}
	answer(secondReview, "Brief")
	finished := wait("the single original turn didn't settle", func(p *sessionv1.SessionProjection) bool {
		s := p.GetSession()
		return s.GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_IDLE && s.GetPendingRequestId() == "" &&
			s.GetActiveRunId() == ""
	})
	reject(body(replacement), "failed_precondition")
	var text strings.Builder
	for _, item := range finished.GetItems() {
		if item.GetRunId() == runID && item.GetKind() == sessionv1.TurnItemKind_TURN_ITEM_KIND_ASSISTANT_MESSAGE {
			text.WriteString(item.GetText())
		}
	}
	var outbox sessionv1.ListOutboxResponse
	rpc(service+"ListOutbox", &sessionv1.ListOutboxRequest{MachineId: machineID}, &outbox)
	if len(outbox.GetEntries()) != 0 || len(finished.GetRuns()) != 1 || finished.GetSession().GetQueuedRunCount() != 0 ||
		finished.GetRuns()[0].GetStatus() != sessionv1.RunStatus_RUN_STATUS_COMPLETED ||
		strings.Count(text.String(), "answer=清单") != 1 || strings.Count(text.String(), "answer=Brief") != 1 ||
		strings.Contains(text.String(), "Runbook") {
		t.Fatal("notifications may not create work, enter the outbox, or submit an answer without a separate explicit call")
	}
}
