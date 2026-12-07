package owner

import (
	"context"
	"errors"
	"slices"
	"strings"

	"connectrpc.com/connect"

	machinev1 "github.com/hermeshai/hermesh/gen/go/hermesh/machine/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel"
)

// RetryAndroidSessionTurn is an in-process request, not an owner network RPC.
// It accepts a reference to prior work and builds the continuation itself.
func (d *Device) RetryAndroidSessionTurn(ctx context.Context, owner, device, machine, session, run, locale string) (*sessionv1.DispatchMessageResponse, error) {
	if owner == "" || device == "" || machine == "" || session == "" || !strings.HasPrefix(run, "run_") ||
		strings.Contains(run, "/") || (locale != "en" && locale != "zh-CN") {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("a trusted workspace and failed coding turn are required"))
	}
	service := ownerSessionService{d: d}
	o, err := service.scopedOwner(WithSessionScope(ctx, owner, device))
	if err != nil {
		return nil, err
	}
	engine, resolved, err := o.resolveMachineForSession(ctx, session)
	if err != nil {
		return nil, err
	}
	if resolved != machine {
		return nil, connect.NewError(connect.CodeNotFound, errors.New("the session is not on the selected execution machine"))
	}
	request := kernel.AndroidCodingRetryRequest(machine, session, run, locale)
	if engine != nil {
		return engine.DispatchMessage(ctx, o.ownerPrincipal(), request)
	}

	pm, err := o.dialRemoteSessionMachine(ctx, machine)
	if err != nil {
		return nil, err
	}
	info, err := pm.Info.GetInfo(ctx, &machinev1.GetInfoRequest{})
	if err != nil {
		return nil, err
	}
	if !slices.Contains(info.GetStatus().GetAbilities(), kernel.AndroidCodingRetryAbility) {
		return nil, connect.NewError(connect.CodeFailedPrecondition,
			errors.New("the execution machine does not support safe turn retry"))
	}
	// The atomic machine check also recognizes an earlier receipt when the
	// original reply was lost. Revalidating the current run here would hide it.
	receipt, err := pm.Session.DispatchMessage(ctx, request)
	if err != nil {
		return nil, err
	}
	if receipt.GetSession().GetSessionId() != session || receipt.GetSession().GetMachineId() != machine ||
		receipt.GetRun().GetSessionId() != session || receipt.GetRun().GetRunId() == "" ||
		receipt.GetRun().GetRunId() == run || receipt.GetQueuedOffline() || receipt.GetSteeredActiveRun() {
		return nil, connect.NewError(connect.CodeUnavailable, errors.New("the execution machine did not confirm the retry"))
	}
	o.cacheSession(receipt.GetSession(), nil)
	return receipt, nil
}
