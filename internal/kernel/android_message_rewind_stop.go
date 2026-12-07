package kernel

import (
	"context"
	"encoding/json"
	"errors"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/types/known/wrapperspb"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel/store"
)

const androidRewindStopMethod = "RequestMessageRewindStop"
const androidRewindStopReason = "interrupted by owner to review a rewind"

type AndroidMessageRewindStopReview struct {
	Target               AndroidMessageRewindTarget
	ActiveRunID          string
	ActiveRunOrdinal     uint32
	ExpectedLastEventSeq uint64
}

type AndroidMessageRewindStopRequest struct {
	Review    AndroidMessageRewindStopReview
	CommandID string
}

type AndroidMessageRewindStopReceipt struct {
	Review        AndroidMessageRewindStopReview
	StopRequested bool
}

type savedAndroidRewindStop struct {
	Device string
	Review AndroidMessageRewindStopReview
}

func (e *Engine) PrepareAndroidMessageRewindStop(ctx context.Context, p *Principal,
	target *AndroidMessageRewindTarget, activeRunID string,
) (*AndroidMessageRewindStopReview, error) {
	if err := e.authorizeAndroidMessageRewind(p, target); err != nil {
		return nil, err
	}
	if activeRunID == "" {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("the exact active turn is required"))
	}
	defer e.lockSession(target.SessionID)()
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	review, _, _, err := e.reviewAndroidRewindStopLocked(*target, activeRunID)
	return review, err
}

// RequestAndroidMessageRewindStop holds the queue and cancels the exact run's
// context. The run owns its provider cleanup; do not call a lease-wide Interrupt
// or schedule a force-detach after releasing the session lock.
func (e *Engine) RequestAndroidMessageRewindStop(ctx context.Context, p *Principal,
	req *AndroidMessageRewindStopRequest,
) (*AndroidMessageRewindStopReceipt, error) {
	if req == nil {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("the reviewed stop is required"))
	}
	expected := req.Review
	if err := e.authorizeAndroidMessageRewind(p, &expected.Target); err != nil {
		return nil, err
	}
	if !androidMessageRewindCommand.MatchString(req.CommandID) || expected.ActiveRunID == "" ||
		expected.ActiveRunOrdinal == 0 || expected.ExpectedLastEventSeq == 0 {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("the reviewed active turn, revision and command id are required"))
	}
	defer e.lockCommand(req.CommandID)()
	defer e.lockSession(expected.Target.SessionID)()
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	var cached wrapperspb.BytesValue
	if exists, err := e.st.GetReceipt(req.CommandID, androidRewindStopMethod, &cached); err != nil {
		return nil, connect.NewError(connect.CodeInvalidArgument, err)
	} else if exists {
		var saved savedAndroidRewindStop
		if err := json.Unmarshal(cached.Value, &saved); err != nil {
			return nil, err
		}
		if saved.Device != p.Actor.GetId() || saved.Review != expected {
			return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("this command id is bound to another stop"))
		}
		return &AndroidMessageRewindStopReceipt{Review: saved.Review, StopRequested: true}, nil
	}
	review, cancel, done, err := e.reviewAndroidRewindStopLocked(expected.Target, expected.ActiveRunID)
	if err != nil {
		return nil, err
	}
	if *review != expected {
		return nil, rewindReviewChanged()
	}
	body, err := json.Marshal(savedAndroidRewindStop{Device: p.Actor.GetId(), Review: expected})
	if err != nil {
		return nil, err
	}
	events, err := e.st.Mutate(func(tx *store.Tx) error {
		if err := ctx.Err(); err != nil {
			return err
		}
		current, err := tx.GetSession(expected.Target.SessionID)
		if err != nil {
			return err
		}
		if !e.androidRewindStopScope(expected.Target, current, expected.ActiveRunID) ||
			current.GetProgress().GetLastEventSeq() != expected.ExpectedLastEventSeq {
			return rewindReviewChanged()
		}
		awaited, daemon, err := tx.RefreshSessionBackgroundCounts(current)
		if err != nil {
			return err
		}
		if awaited != 0 || daemon != 0 {
			return rewindReviewChanged()
		}
		active, err := tx.GetRun(expected.ActiveRunID)
		if err != nil {
			return androidMessageRewindReadError(err)
		}
		if !androidRewindActiveRunMatches(active, current) || active.GetOrdinal() != expected.ActiveRunOrdinal || !rewindRunContextLive(done) {
			return rewindReviewChanged()
		}
		current.QueueHeld = true
		if err := putSessionSynced(tx, current); err != nil {
			return err
		}
		if err := tx.AppendEvent(&sessionv1.SessionEvent{
			SessionId: current.GetSessionId(), Type: "session.updated", Session: current,
		}); err != nil {
			return err
		}
		return tx.PutReceipt(req.CommandID, androidRewindStopMethod, wrapperspb.Bytes(body))
	})
	if err != nil {
		return nil, err
	}
	e.mu.Lock()
	if e.runDoneChs[expected.ActiveRunID] == done {
		e.runInterruptedBy[expected.ActiveRunID] = androidRewindStopReason
	}
	e.mu.Unlock()
	cancel()
	e.publish(events, nil)
	return &AndroidMessageRewindStopReceipt{Review: expected, StopRequested: true}, nil
}

func (e *Engine) androidRewindStopScope(target AndroidMessageRewindTarget, s *sessionv1.Session, activeRunID string) bool {
	return e.androidMessageRewindScope(target, s) && s.GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_RUNNING &&
		s.GetActiveRunId() == activeRunID && s.GetActiveProviderSessionId() != "" && s.GetProgress().GetLastEventSeq() > 0
}

func androidRewindActiveRunMatches(run *sessionv1.Run, s *sessionv1.Session) bool {
	return run.GetRunId() == s.GetActiveRunId() && run.GetSessionId() == s.GetSessionId() &&
		run.GetOrdinal() > 0 && run.GetOrdinal() == s.GetProgress().GetTurnCount() &&
		run.GetStatus() == sessionv1.RunStatus_RUN_STATUS_RUNNING &&
		run.GetRuntimeMode() == identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED &&
		run.GetAuthor().GetKind() == sessionv1.ActorKind_ACTOR_KIND_OWNER &&
		run.GetProviderSessionId() == s.GetActiveProviderSessionId()
}

func (e *Engine) reviewAndroidRewindStopLocked(target AndroidMessageRewindTarget, activeRunID string) (
	*AndroidMessageRewindStopReview, context.CancelFunc, <-chan struct{}, error,
) {
	sess, err := e.st.Session(target.SessionID)
	if err != nil {
		return nil, nil, nil, androidMessageRewindReadError(err)
	}
	if !e.androidRewindStopScope(target, sess, activeRunID) {
		return nil, nil, nil, rewindReviewChanged()
	}
	item, err := e.st.TurnItem(target.SessionID, target.ItemID)
	if err != nil {
		return nil, nil, nil, androidMessageRewindReadError(err)
	}
	source, err := e.st.Run(target.RunID)
	if err != nil {
		return nil, nil, nil, androidMessageRewindReadError(err)
	}
	active, err := e.st.Run(activeRunID)
	if err != nil {
		return nil, nil, nil, androidMessageRewindReadError(err)
	}
	if !messageRewindSourceMatches(item, target) || !messageRewindRunMatches(source, item) ||
		!rewindSourceBeforeActive(source, active) || !androidRewindActiveRunMatches(active, sess) {
		return nil, nil, nil, rewindReviewChanged()
	}
	if err := e.androidRewindNoOtherWork(target.SessionID); err != nil {
		return nil, nil, nil, err
	}
	lease := e.sup.Get(sess.GetActiveProviderSessionId())
	pump := e.getLeasePump(sess.GetActiveProviderSessionId())
	if lease == nil || pump == nil || pump.lease != lease || lease.SessionID != target.SessionID {
		return nil, nil, nil, rewindReviewChanged()
	}
	turn := pump.getActive()
	if turn == nil || turn.runID != activeRunID || !turn.sent.Load() || pump.isAwaitingWakeup(activeRunID) {
		return nil, nil, nil, rewindReviewChanged()
	}
	e.mu.Lock()
	cancel, done := e.runCancels[activeRunID], e.runDoneChs[activeRunID]
	e.mu.Unlock()
	if cancel == nil || !rewindRunContextLive(done) {
		return nil, nil, nil, rewindReviewChanged()
	}
	return &AndroidMessageRewindStopReview{Target: target, ActiveRunID: activeRunID,
		ActiveRunOrdinal: active.GetOrdinal(), ExpectedLastEventSeq: sess.GetProgress().GetLastEventSeq()}, cancel, done, nil
}

func rewindSourceBeforeActive(source, active *sessionv1.Run) bool {
	if source.GetOrdinal() == 0 || source.GetOrdinal() > active.GetOrdinal() {
		return false
	}
	if source.GetRunId() == active.GetRunId() {
		return true
	}
	switch source.GetStatus() {
	case sessionv1.RunStatus_RUN_STATUS_COMPLETED, sessionv1.RunStatus_RUN_STATUS_INTERRUPTED, sessionv1.RunStatus_RUN_STATUS_FAILED:
		return source.GetOrdinal() < active.GetOrdinal()
	default:
		return false
	}
}

func rewindRunContextLive(done <-chan struct{}) bool {
	if done == nil {
		return false
	}
	select {
	case <-done:
		return false
	default:
		return true
	}
}
