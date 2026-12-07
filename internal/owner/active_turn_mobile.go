package owner

import (
	"context"
	"errors"

	"connectrpc.com/connect"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/peer"
	"google.golang.org/protobuf/proto"
)

// These actions must never find a different machine or enter the
// owner's durable outbox. The selected live host alone can accept it.
func (d *Device) mobileActiveTurn(ctx context.Context, owner, device, machineID, sessionID, runID string) (*Owner, *peer.Machine, func() error, error) {
	if !screenID(owner, 'o') || len(device) != 52 || !screenID(machineID, 'm') ||
		!mobileConversationID(sessionID, 128) || !mobileConversationID(runID, 128) {
		return nil, nil, nil, connect.NewError(connect.CodeInvalidArgument, errors.New("the trusted device and exact active turn are required"))
	}
	service := &ownerSessionService{d: d}
	scoped := WithSessionScope(ctx, owner, device)
	o, err := service.scopedOwner(scoped)
	if err != nil {
		return nil, nil, nil, err
	}
	current := func() error {
		if err := ctx.Err(); err != nil {
			return err
		}
		active, err := service.scopedOwner(scoped)
		if err != nil {
			return err
		}
		o.mu.Lock()
		changed := o.wiping || o.leavingPhase != ""
		o.mu.Unlock()
		if active != o || changed {
			return connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted workspace changed"))
		}
		return nil
	}
	if err := current(); err != nil {
		return nil, nil, nil, err
	}
	machine, err := o.dialRemoteSessionMachine(ctx, machineID)
	if err != nil {
		return nil, nil, nil, err
	}
	if machine.MachineID != machineID || machine.ActiveTurn == nil {
		return nil, nil, nil, connect.NewError(connect.CodeUnimplemented, errors.New("guarded active-turn actions are unavailable"))
	}
	if err := current(); err != nil {
		return nil, nil, nil, err
	}
	return o, machine, current, nil
}

func (d *Device) CheckMobileInterruptAndDispatch(ctx context.Context, owner, device string, target *sessionv1.InterruptAndDispatchTarget) (*sessionv1.InterruptAndDispatchTarget, error) {
	_, machine, current, err := d.mobileActiveTurn(ctx, owner, device, target.GetMachineId(), target.GetSessionId(), target.GetRunId())
	if err != nil {
		return nil, err
	}
	reply, err := machine.ActiveTurn.CheckInterruptAndDispatch(ctx, target)
	if err != nil {
		return nil, err
	}
	if err := current(); err != nil {
		return nil, err
	}
	if !proto.Equal(target, reply) {
		return nil, unconfirmedActiveTurn()
	}
	return reply, nil
}

func (d *Device) MobileInterruptAndDispatch(ctx context.Context, owner, device string, req *sessionv1.InterruptAndDispatchRequest) (*sessionv1.InterruptAndDispatchResponse, error) {
	target := req.GetTarget()
	if len(req.GetCommandId()) < 8 || !mobileConversationID(req.GetCommandId(), 64) ||
		len(req.GetText()) > 128<<10 || len(req.GetLocale()) > 64 || len(req.GetAttachments()) > 24 || len(req.GetQuotes()) > 24 {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid follow-up message"))
	}
	for _, ref := range req.GetAttachments() {
		if ref.GetBlobSha256() == "" {
			return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("missing attachment"))
		}
	}
	o, machine, current, err := d.mobileActiveTurn(ctx, owner, device, target.GetMachineId(), target.GetSessionId(), target.GetRunId())
	if err != nil {
		return nil, err
	}
	if err := o.syncBlobsToRemote(ctx, machine, req.GetAttachments()); err != nil {
		return nil, err
	}
	if err := current(); err != nil {
		return nil, err
	}
	reply, err := machine.ActiveTurn.InterruptAndDispatch(ctx, req)
	if err != nil {
		return nil, err
	}
	if err := current(); err != nil {
		return nil, err
	}
	run, session := reply.GetRun(), reply.GetSession()
	if !proto.Equal(target, reply.GetTarget()) || session.GetSessionId() != target.GetSessionId() ||
		session.GetMachineId() != target.GetMachineId() || session.GetOfflineQueued() ||
		run.GetSessionId() != target.GetSessionId() || run.GetRunId() == "" || run.GetRunId() == target.GetRunId() ||
		run.GetStatus() != sessionv1.RunStatus_RUN_STATUS_QUEUED {
		return nil, unconfirmedActiveTurn()
	}
	return reply, nil
}

func unconfirmedActiveTurn() error {
	return connect.NewError(connect.CodeUnavailable, errors.New("the selected execution machine did not confirm the exact active-turn action"))
}
