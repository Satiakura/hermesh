package kernel

import (
	"context"
	"crypto/sha256"
	"fmt"
	"strings"
	"testing"
	"time"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel/store"
)

func TestAndroidParkedPlanApprovalIsOneExactCodeTurn(t *testing.T) {
	ctx := context.Background()
	eng, _, _ := openTestEngine(t, t.TempDir(), time.Minute)
	t.Cleanup(func() { _ = eng.Close() })
	owner := OwnerPrincipal("dev_owner", "Phone")
	repo := initGitProject(t)
	if err := eng.SyncWorkspace("proj", repo, "main", identityv1.Workspace_WORKSPACE_IN_PLACE, "", nil); err != nil {
		t.Fatal(err)
	}
	start := func(prompt string) *sessionv1.SessionProjection {
		t.Helper()
		launched, err := eng.StartSession(ctx, owner, &sessionv1.StartSessionRequest{
			ProjectId: "proj", RuntimeMode: identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED,
			InteractionMode: sessionv1.InteractionMode_INTERACTION_MODE_PLAN, InitialPrompt: prompt,
		})
		if err != nil {
			t.Fatal(err)
		}
		return waitForSessionStatus(t, eng, owner, launched.GetSession().GetSessionId(), sessionv1.SessionStatus_SESSION_STATUS_WAITING_INPUT)
	}
	review := func(p *sessionv1.SessionProjection) (*sessionv1.ApproveCodingPlanRequest, *sessionv1.RuntimeRequest) {
		t.Helper()
		for _, row := range p.GetRequests() {
			if row.GetRequestId() == p.GetSession().GetPendingRequestId() && row.GetPlanReview() != nil {
				plan := row.GetPlanReview()
				return &sessionv1.ApproveCodingPlanRequest{
					CommandId: "android_plan_test_command", MachineId: p.GetSession().GetMachineId(),
					SessionId: row.GetSessionId(), RunId: row.GetRunId(), RequestId: row.GetRequestId(),
					ExpectedPlanSha256: fmt.Sprintf("%x", sha256.Sum256([]byte(plan.GetPlanId()+"\x00"+plan.GetTitle()+"\x00"+plan.GetMarkdown()))),
				}, row
			}
		}
		t.Fatal("no exact pending plan")
		return nil, nil
	}
	anchor := func(p *sessionv1.SessionProjection, id string) *sessionv1.TurnItem {
		t.Helper()
		for _, it := range p.GetItems() {
			if it.GetRequestId() == id && it.GetKind() == sessionv1.TurnItemKind_TURN_ITEM_KIND_RUNTIME_REQUEST {
				return it
			}
		}
		t.Fatal("no original plan request item")
		return nil
	}
	requireCode := func(p *Principal, r *sessionv1.ApproveCodingPlanRequest, want connect.Code) {
		t.Helper()
		reply, err := eng.ApproveCodingPlan(ctx, p, r)
		if reply != nil || connect.CodeOf(err) != want {
			t.Fatalf("expected %v without a receipt, got %v / %v", want, reply, err)
		}
	}

	parked := start("propose-artifact Reviewed Plan|true|# Reviewed Plan\\n\\n1. verify ordinary changes")
	req, oldRow := review(parked)
	beforeItem := anchor(parked, req.GetRequestId())
	if parked.GetSession().GetActiveRunId() != "" || len(parked.GetRuns()) != 1 ||
		oldRow.GetResponseMode() != sessionv1.ResponseMode_RESPONSE_MODE_RESUME_TURN || beforeItem.GetSeq() == 0 {
		t.Fatal("fixture did not establish a parked review and original timeline item")
	}
	changed := proto.CloneOf(req)
	changed.ExpectedPlanSha256 = strings.Repeat("a", 64)
	requireCode(owner, changed, connect.CodeFailedPrecondition)
	changed = proto.CloneOf(req)
	changed.RunId = "run_another_exact_id"
	requireCode(owner, changed, connect.CodeFailedPrecondition)
	changed = proto.CloneOf(req)
	changed.MachineId = "m_other"
	requireCode(owner, changed, connect.CodeNotFound)
	grant := &Principal{Actor: &sessionv1.Actor{Kind: sessionv1.ActorKind_ACTOR_KIND_EXTERNAL_AGENT, Id: "client_test"}}
	requireCode(grant, req, connect.CodePermissionDenied)
	cancelled, cancel := context.WithCancel(ctx)
	cancel()
	if reply, err := eng.ApproveCodingPlan(cancelled, owner, req); reply != nil || err != context.Canceled {
		t.Fatalf("cancelled approval wrote a receipt: %v / %v", reply, err)
	}
	unchanged, err := eng.GetSession(ctx, owner, req.GetSessionId())
	if err != nil || unchanged.GetSession().GetPendingRequestId() != req.GetRequestId() ||
		len(unchanged.GetRuns()) != 1 || !proto.Equal(unchanged.GetRequests()[0], oldRow) {
		t.Fatalf("rejected actions altered the original review: %v", err)
	}

	// A transaction-time failure preserves the review and stores no receipt, so
	// the same verified command can later succeed exactly once.
	originalAnchor := proto.CloneOf(beforeItem)
	_, err = eng.st.Mutate(func(tx *store.Tx) error {
		broken := proto.CloneOf(beforeItem)
		broken.RequestId = "req_changed"
		return tx.PutTurnItem(broken)
	})
	if err != nil {
		t.Fatal(err)
	}
	requireCode(owner, req, connect.CodeFailedPrecondition)
	_, err = eng.st.Mutate(func(tx *store.Tx) error { return tx.PutTurnItem(originalAnchor) })
	if err != nil {
		t.Fatal(err)
	}
	type result struct {
		reply *sessionv1.RespondRuntimeRequestResponse
		err   error
	}
	results := make(chan result, 2)
	for i := 0; i < 2; i++ {
		go func() {
			reply, err := eng.ApproveCodingPlan(ctx, owner, proto.CloneOf(req))
			results <- result{reply, err}
		}()
	}
	first, replay := <-results, <-results
	if first.err != nil || replay.err != nil || !ValidateParkedPlanApprovalReceipt(req, first.reply) ||
		!proto.Equal(first.reply, replay.reply) {
		t.Fatalf("concurrent same-command requests did not return one correct receipt: %v / %v", first.err, replay.err)
	}
	settled := waitForSessionStatus(t, eng, owner, req.GetSessionId(), sessionv1.SessionStatus_SESSION_STATUS_IDLE)
	afterItem := anchor(settled, req.GetRequestId())
	if len(settled.GetRuns()) != 2 || len(settled.GetRequests()) != 1 {
		t.Fatalf("expected one original review and one continuation, got %d requests and %d runs",
			len(settled.GetRequests()), len(settled.GetRuns()))
	}
	oldRun, newRun := settled.GetRuns()[0], settled.GetRuns()[1]
	if !proto.Equal(oldRun, parked.GetRuns()[0]) ||
		newRun.GetRunId() != first.reply.GetSession().GetActiveRunId() || newRun.GetOrdinal() != oldRun.GetOrdinal()+1 ||
		newRun.GetInteractionMode() != sessionv1.InteractionMode_INTERACTION_MODE_CODE ||
		newRun.GetRuntimeMode() != identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED ||
		!SelectionsEqual(oldRun.GetModelSelection(), newRun.GetModelSelection()) ||
		newRun.GetAuthor().GetId() != owner.Actor.GetId() ||
		newRun.GetPrompt() != "Plan approved. Proceed with implementation in Code mode." ||
		len(newRun.GetAttachments()) != 0 || len(newRun.GetQuotes()) != 0 ||
		afterItem.GetItemId() != beforeItem.GetItemId() || afterItem.GetSeq() != beforeItem.GetSeq() ||
		afterItem.GetRunId() != beforeItem.GetRunId() || afterItem.GetStatus() != "completed" ||
		!proto.Equal(settled.GetRequests()[0], first.reply.GetRequest()) {
		t.Fatalf("plan review or Code continuation lost its exact lineage: %v", settled)
	}
	requireCode(OwnerPrincipal("dev_second", "Other phone"), req, connect.CodeFailedPrecondition)
	next := proto.CloneOf(req)
	next.CommandId = "android_another_command"
	requireCode(owner, next, connect.CodeFailedPrecondition)
	changed = proto.CloneOf(req)
	changed.ExpectedPlanSha256 = strings.Repeat("b", 64)
	requireCode(owner, changed, connect.CodeFailedPrecondition)

	live := start("propose-plan Live Proposal|# Plan awaiting live RPC")
	liveReq, liveRow := review(live)
	if live.GetSession().GetActiveRunId() == "" || liveRow.GetResponseMode() != sessionv1.ResponseMode_RESPONSE_MODE_LIVE_RPC {
		t.Fatal("fixture did not establish a live review")
	}
	requireCode(owner, liveReq, connect.CodeFailedPrecondition)
	stillLive, err := eng.GetSession(ctx, owner, liveReq.GetSessionId())
	if err != nil || stillLive.GetSession().GetActiveRunId() != liveReq.GetRunId() ||
		stillLive.GetSession().GetPendingRequestId() != liveReq.GetRequestId() ||
		stillLive.GetSession().GetInteractionMode() != sessionv1.InteractionMode_INTERACTION_MODE_PLAN {
		t.Fatalf("unsupported live path changed the running review: %v", err)
	}
}
