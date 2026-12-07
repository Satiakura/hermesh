package owner

import (
	"context"
	"errors"
	"strings"

	"connectrpc.com/connect"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel"
)

type inlineQueueScope struct{}

// WithInlineQueueScope is only used by Android's in-process queue viewer.
// Machine RPCs remain ordinary SessionService calls.
func WithInlineQueueScope(ctx context.Context, owner, device string) context.Context {
	return context.WithValue(WithSessionScope(ctx, owner, device), inlineQueueScope{}, true)
}

func (s *ownerSessionService) manageInlineQueue(ctx context.Context, req *sessionv1.ManageQueueRequest) (*sessionv1.ManageQueueResponse, error) {
	o, err := s.scopedOwner(ctx)
	if err != nil {
		return nil, err
	}
	const (
		edit    = sessionv1.QueueOperation_QUEUE_OPERATION_EDIT
		cancel  = sessionv1.QueueOperation_QUEUE_OPERATION_CANCEL
		reorder = sessionv1.QueueOperation_QUEUE_OPERATION_REORDER
		promote = sessionv1.QueueOperation_QUEUE_OPERATION_PROMOTE_TO_STEER
		resume  = sessionv1.QueueOperation_QUEUE_OPERATION_RESUME_QUEUE
	)
	invalid := connect.NewError(connect.CodeInvalidArgument, errors.New("invalid inline session queue operation"))
	changed := connect.NewError(connect.CodeFailedPrecondition, errors.New("the selected workspace or queue changed"))
	if req.GetMachineId() == "" || req.GetSessionId() == "" || req.GetCommandId() == "" ||
		len(req.GetCommandId()) > 128 || len(req.GetRunId()) > 256 || len(req.GetBeforeRunId()) > 256 {
		return nil, invalid
	}
	run, before, op := req.GetRunId(), req.GetBeforeRunId(), req.GetOperation()
	switch op {
	case edit:
		if run == "" || before != "" {
			return nil, invalid
		}
		actor := o.ownerPrincipal().Actor
		if _, isShell := kernel.ParseShellShortcut(actor, req.GetText()); isShell {
			return nil, invalid
		}
	case cancel, promote, reorder, resume:
		if req.GetText() != "" || len(req.GetAttachments()) != 0 || (op != resume && run == "") ||
			(op == resume && run != "") || (op != reorder && before != "") || run != "" && run == before {
			return nil, invalid
		}
	default:
		return nil, invalid
	}
	local := strings.HasPrefix(run, "offline_")
	if local && op != edit && op != cancel || strings.HasPrefix(before, "offline_") {
		return nil, invalid
	}
	current := func() bool {
		selected, err := s.scopedOwner(ctx)
		return ctx.Err() == nil && err == nil && selected == o
	}
	var receipt *sessionv1.ManageQueueResponse
	if local {
		if !o.sessionReplayMu.TryLock() {
			return nil, changed
		}
		defer o.sessionReplayMu.Unlock()
		var attempts int
		projection := o.cachedProjection(req.GetSessionId())
		session := projection.GetSession()
		if !current() || session.GetMachineId() != req.GetMachineId() || session.GetSessionId() != req.GetSessionId() ||
			session.GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_ARCHIVED || !inlineQueueEligible(projection, req) {
			return nil, changed
		}
		if err := o.st.db.QueryRowContext(ctx, `SELECT attempts FROM sessions_outbox
			WHERE machine_id=? AND session_id=? AND command_id=? AND method='DispatchMessage'`,
			req.GetMachineId(), req.GetSessionId(), strings.TrimPrefix(run, "offline_")).Scan(&attempts); err != nil || attempts != 0 {
			return nil, changed
		}
		receipt, err = o.manageOfflineOutboxRun(req)
	} else {
		engine, machine, resolveErr := o.resolveMachineForSession(ctx, req.GetSessionId())
		if resolveErr != nil {
			return nil, resolveErr
		}
		if !current() || machine != req.GetMachineId() {
			return nil, changed
		}
		var projection *sessionv1.SessionProjection
		if engine != nil {
			projection, err = engine.GetSession(ctx, o.ownerPrincipal(), req.GetSessionId())
			if err != nil || !current() || !inlineQueueEligible(projection, req) {
				return nil, changed
			}
			receipt, err = engine.ManageQueue(ctx, o.ownerPrincipal(), req)
		} else {
			peer, dialErr := o.dialRemoteSessionMachine(ctx, machine)
			if dialErr != nil {
				return nil, dialErr
			}
			read, readErr := peer.Session.GetSession(ctx, &sessionv1.GetSessionRequest{
				SessionId: req.GetSessionId(), MachineId: machine, Compact: true, ItemLimit: 1,
			})
			if readErr != nil {
				return nil, readErr
			}
			if !current() || !inlineQueueEligible(read.GetProjection(), req) {
				return nil, changed
			}
			// Never enqueue a host queue mutation, even on an ambiguous connection failure.
			receipt, err = peer.Session.ManageQueue(ctx, req)
		}
	}
	if err != nil {
		return nil, err
	}
	session := receipt.GetSession()
	if !current() || session.GetMachineId() != req.GetMachineId() || session.GetSessionId() != req.GetSessionId() {
		return nil, changed
	}
	if !local {
		o.cacheSession(session, nil)
	}
	return receipt, nil
}

func inlineQueueEligible(projection *sessionv1.SessionProjection, req *sessionv1.ManageQueueRequest) bool {
	session := projection.GetSession()
	if session.GetSessionId() != req.GetSessionId() || session.GetMachineId() != req.GetMachineId() ||
		session.GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_ARCHIVED {
		return false
	}
	var head *sessionv1.Run
	found := req.GetRunId() == ""
	for _, run := range projection.GetRuns() {
		if run.GetSessionId() != req.GetSessionId() || run.GetStatus() != sessionv1.RunStatus_RUN_STATUS_QUEUED {
			continue
		}
		if head == nil || run.GetQueueOrder() < head.GetQueueOrder() {
			head = run
		}
		if run.GetRunId() == req.GetRunId() {
			_, shell := kernel.ParseShellShortcut(run.GetAuthor(), run.GetPrompt())
			if shell {
				return false
			}
			found = true
		}
	}
	if req.GetOperation() == sessionv1.QueueOperation_QUEUE_OPERATION_RESUME_QUEUE {
		if !session.GetQueueHeld() || head == nil {
			return false
		}
		_, shell := kernel.ParseShellShortcut(head.GetAuthor(), head.GetPrompt())
		return !shell
	}
	return found
}
