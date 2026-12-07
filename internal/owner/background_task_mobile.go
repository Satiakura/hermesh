package owner

import (
	"context"
	"errors"
	"strings"

	"connectrpc.com/connect"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"google.golang.org/protobuf/proto"
)

func validMobileBackgroundTaskTarget(target *sessionv1.ExactBackgroundTaskTarget) bool {
	return target.GetStartedAt() != nil && target.GetStartedAt().CheckValid() == nil &&
		mobileConversationID(target.GetTaskId(), 128) &&
		mobileConversationID(strings.ReplaceAll(target.GetItemId(), ":", "_"), 320)
}

func invalidMobileBackgroundTaskTarget() error {
	return connect.NewError(connect.CodeInvalidArgument, errors.New("the exact background task is required"))
}

func (d *Device) CheckMobileStopBackgroundTask(ctx context.Context, owner, device string, target *sessionv1.ExactBackgroundTaskTarget) (*sessionv1.ExactBackgroundTaskTarget, error) {
	if !validMobileBackgroundTaskTarget(target) || target.GetProviderSessionId() != "" {
		return nil, invalidMobileBackgroundTaskTarget()
	}
	_, machine, current, err := d.mobileActiveTurn(ctx, owner, device, target.GetMachineId(), target.GetSessionId(), target.GetRunId())
	if err != nil {
		return nil, err
	}
	reply, err := machine.ActiveTurn.CheckStopBackgroundTask(ctx, target)
	if err != nil {
		return nil, err
	}
	if err := current(); err != nil {
		return nil, err
	}
	checked := proto.Clone(target).(*sessionv1.ExactBackgroundTaskTarget)
	checked.ProviderSessionId = reply.GetProviderSessionId()
	if !mobileConversationID(checked.ProviderSessionId, 128) || !proto.Equal(checked, reply) {
		return nil, unconfirmedActiveTurn()
	}
	return reply, nil
}

func (d *Device) MobileStopExactBackgroundTask(ctx context.Context, owner, device string, request *sessionv1.StopExactBackgroundTaskRequest) (*sessionv1.StopExactBackgroundTaskResponse, error) {
	target := request.GetTarget()
	if !validMobileBackgroundTaskTarget(target) || !mobileConversationID(target.GetProviderSessionId(), 128) ||
		len(request.GetCommandId()) < 8 || !mobileConversationID(request.GetCommandId(), 64) {
		return nil, invalidMobileBackgroundTaskTarget()
	}
	_, machine, current, err := d.mobileActiveTurn(ctx, owner, device, target.GetMachineId(), target.GetSessionId(), target.GetRunId())
	if err != nil {
		return nil, err
	}
	reply, err := machine.ActiveTurn.StopExactBackgroundTask(ctx, request)
	if err != nil {
		return nil, err
	}
	if err := current(); err != nil {
		return nil, err
	}
	if !reply.GetStopRequested() || !proto.Equal(target, reply.GetTarget()) {
		return nil, unconfirmedActiveTurn()
	}
	return reply, nil
}
