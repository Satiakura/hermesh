package kernel

import (
	"context"
	"testing"
	"time"

	"connectrpc.com/connect"

	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
)

func TestAndroidMessageRewindStopHoldsQueueAndNeverStopsReplacement(t *testing.T) {
	ctx := context.Background()
	eng, _, _ := openTestEngine(t, t.TempDir(), time.Minute)
	defer eng.Close()
	owner := OwnerPrincipal("dev_owner", "Owner")
	first := startMessageRewindSession(t, eng, owner, ScratchProjectID)
	sid := first.GetSession().GetSessionId()
	target := messageRewindItem(t, first, first.GetRuns()[0].GetRunId())
	active := dispatchForMessageRewind(t, eng, owner, sid, "say reviewed active turn\nsleep 20s\nsay do not finish")
	preview := waitForAndroidRewindStopReview(t, eng, owner, target, active.GetRunId(), "reviewed active turn")
	if preview.ActiveRunOrdinal != 2 || preview.Target != target {
		t.Fatalf("wrong active context: %+v", preview)
	}
	queued, err := eng.DispatchMessage(ctx, owner, &sessionv1.DispatchMessageRequest{
		SessionId: sid, Text: "say queued and must not run", Intent: sessionv1.DispatchIntent_DISPATCH_INTENT_QUEUE,
	})
	if err != nil {
		t.Fatal(err)
	}
	confirm := &AndroidMessageRewindStopRequest{Review: *preview, CommandID: "stop_rewind_fixture"}
	afterQueue := queued.GetSession().GetProgress().GetLastEventSeq()
	if _, err := eng.RequestAndroidMessageRewindStop(ctx, owner, confirm); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("stop accepted a stale conversation revision: %v", err)
	}
	unchanged, err := eng.GetSession(ctx, owner, sid)
	if err != nil || unchanged.GetSession().GetActiveRunId() != active.GetRunId() ||
		unchanged.GetSession().GetQueueHeld() || unchanged.GetSession().GetProgress().GetLastEventSeq() != afterQueue {
		t.Fatalf("stale stop changed running or queued state: %v, %v", unchanged, err)
	}

	preview = waitForAndroidRewindStopReview(t, eng, owner, target, active.GetRunId(), "reviewed active turn")
	confirm.Review = *preview
	stop, err := eng.RequestAndroidMessageRewindStop(ctx, owner, confirm)
	if err != nil || !stop.StopRequested || stop.Review != *preview {
		t.Fatalf("exact reviewed stop was not accepted: %+v, %v", stop, err)
	}
	held := waitForSessionStatus(t, eng, owner, sid, sessionv1.SessionStatus_SESSION_STATUS_QUEUED)
	if !held.GetSession().GetQueueHeld() || held.GetSession().GetActiveRunId() != "" ||
		held.GetSession().GetQueuedRunCount() != 1 || held.GetSession().GetProgress().GetTurnCount() != 2 {
		t.Fatalf("stop started/unheld the queue or rewound existing turns: %v", held.GetSession())
	}
	finished, err := eng.st.Run(active.GetRunId())
	if err != nil || finished.GetStatus() != sessionv1.RunStatus_RUN_STATUS_INTERRUPTED {
		t.Fatalf("exact active run was not interrupted: %v, %v", finished, err)
	}
	queuedID := queued.GetRun().GetRunId()
	retained, err := eng.st.Run(queuedID)
	if err != nil || retained.GetStatus() != sessionv1.RunStatus_RUN_STATUS_QUEUED {
		t.Fatalf("different queued run changed: %v, %v", retained, err)
	}
	if _, err := eng.PrepareAndroidMessageRewind(ctx, owner, &target, "conversation"); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("ordinary rewind should remain unavailable with held queued work: %v", err)
	}
	if _, err := eng.ManageQueue(ctx, owner, &sessionv1.ManageQueueRequest{
		SessionId: sid, RunId: queuedID, Operation: sessionv1.QueueOperation_QUEUE_OPERATION_CANCEL,
	}); err != nil {
		t.Fatal(err)
	}
	waitForSessionStatus(t, eng, owner, sid, sessionv1.SessionStatus_SESSION_STATUS_IDLE)
	fresh, err := eng.PrepareAndroidMessageRewind(ctx, owner, &target, "conversation")
	if err != nil || fresh.ExpectedLastEventSeq <= preview.ExpectedLastEventSeq || fresh.LaterRunCount != 1 {
		t.Fatalf("fresh review did not follow the independent stop: %+v, %v", fresh, err)
	}

	replacement := dispatchForMessageRewind(t, eng, owner, sid, "say replacement turn\nsleep 15s")
	replacementReview := waitForAndroidRewindStopReview(t, eng, owner, target, replacement.GetRunId(), "replacement turn")
	stale := *confirm
	stale.CommandID = "replacement_fixture"
	stale.Review.ExpectedLastEventSeq = replacementReview.ExpectedLastEventSeq
	if _, err := eng.RequestAndroidMessageRewindStop(ctx, owner, &stale); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("old active identity accepted at a current session revision: %v", err)
	}
	replay, err := eng.RequestAndroidMessageRewindStop(ctx, owner, confirm)
	if err != nil || *replay != *stop {
		t.Fatalf("stop replay was not exact: %+v, %v", replay, err)
	}
	check, err := eng.PrepareAndroidMessageRewindStop(ctx, owner, &target, replacement.GetRunId())
	if err != nil || *check != *replacementReview {
		t.Fatalf("stale or repeated stop disturbed the replacement: %+v, %v", check, err)
	}
	if _, err := eng.RequestAndroidMessageRewindStop(ctx, owner,
		&AndroidMessageRewindStopRequest{Review: *replacementReview, CommandID: "explicit_stop_replacement"}); err != nil {
		t.Fatal(err)
	}
	empty := waitForSessionStatus(t, eng, owner, sid, sessionv1.SessionStatus_SESSION_STATUS_IDLE)
	if !empty.GetSession().GetQueueHeld() || empty.GetSession().GetQueuedRunCount() != 0 {
		t.Fatal("an accepted stop did not preserve the empty scheduler hold")
	}
	if _, err := eng.PrepareAndroidMessageRewind(ctx, owner, &target, "conversation"); err != nil {
		t.Fatalf("an idle empty hold prevented fresh rewind review: %v", err)
	}
}

func waitForAndroidRewindStopReview(t *testing.T, eng *Engine, owner *Principal,
	target AndroidMessageRewindTarget, activeRunID, marker string,
) *AndroidMessageRewindStopReview {
	t.Helper()
	var lastErr error
	for deadline := time.Now().Add(8 * time.Second); time.Now().Before(deadline); time.Sleep(30 * time.Millisecond) {
		projection, err := eng.GetSession(context.Background(), owner, target.SessionID)
		if err != nil {
			lastErr = err
			continue
		}
		var seen bool
		for _, item := range projection.GetItems() {
			seen = seen || (item.GetRunId() == activeRunID && item.GetKind() == sessionv1.TurnItemKind_TURN_ITEM_KIND_ASSISTANT_MESSAGE &&
				item.GetText() == marker)
		}
		if !seen {
			continue
		}
		review, err := eng.PrepareAndroidMessageRewindStop(context.Background(), owner, &target, activeRunID)
		if err == nil {
			return review
		}
		lastErr = err
		if connect.CodeOf(err) != connect.CodeFailedPrecondition {
			break
		}
	}
	t.Fatalf("the scripted provider never attached the exact run %s: %v", activeRunID, lastErr)
	return nil
}
