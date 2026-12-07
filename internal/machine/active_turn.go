package machine

import (
	"context"
	"errors"
	"slices"

	"connectrpc.com/connect"
	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel"
	"github.com/hermeshai/hermesh/pkg/identity"
)

type activeTurnService struct{ n *Machine }

func (n *Machine) ownerSessionAccess(ctx context.Context, machine string) (*kernel.Engine, *kernel.Principal, error) {
	caller := principalFrom(ctx)
	if caller == nil {
		return nil, nil, connect.NewError(connect.CodeUnauthenticated, errors.New("missing trusted device"))
	}
	trust := n.currentTrust()
	if caller.Kind != PrincipalOwner || caller.ownerDeviceKey == "" || caller.ownerRootKey == "" ||
		trust == nil || trust.OwnerID() != caller.ownerID ||
		!slices.ContainsFunc(trust.Root().GetRootKeys(), func(key *identityv1.RootKey) bool {
			return identity.Fingerprint(key.GetPublicKey()) == caller.ownerRootKey
		}) {
		return nil, nil, connect.NewError(connect.CodePermissionDenied, errors.New("owner device required"))
	}
	if machine != n.MachineID() {
		return nil, nil, connect.NewError(connect.CodeNotFound, errors.New("not the selected execution machine"))
	}
	engine := n.Sessions()
	if engine == nil {
		return nil, nil, connect.NewError(connect.CodeUnavailable, errors.New("sessions are unavailable"))
	}
	return engine, kernel.OwnerPrincipal(caller.ownerDeviceKey, "Owner"), nil
}

func (s *activeTurnService) CheckInterruptAndDispatch(ctx context.Context, target *sessionv1.InterruptAndDispatchTarget) (*sessionv1.InterruptAndDispatchTarget, error) {
	engine, principal, err := s.n.ownerSessionAccess(ctx, target.GetMachineId())
	if err != nil {
		return nil, err
	}
	if err := engine.CheckInterruptAndDispatch(ctx, principal, target); err != nil {
		return nil, err
	}
	return target, nil
}

func (s *activeTurnService) InterruptAndDispatch(ctx context.Context, request *sessionv1.InterruptAndDispatchRequest) (*sessionv1.InterruptAndDispatchResponse, error) {
	engine, principal, err := s.n.ownerSessionAccess(ctx, request.GetTarget().GetMachineId())
	if err != nil {
		return nil, err
	}
	return engine.InterruptAndDispatch(ctx, principal, request)
}

func (s *activeTurnService) CheckStopBackgroundTask(ctx context.Context, target *sessionv1.ExactBackgroundTaskTarget) (*sessionv1.ExactBackgroundTaskTarget, error) {
	engine, principal, err := s.n.ownerSessionAccess(ctx, target.GetMachineId())
	if err != nil {
		return nil, err
	}
	return engine.CheckStopBackgroundTask(ctx, principal, target)
}

func (s *activeTurnService) StopExactBackgroundTask(ctx context.Context, request *sessionv1.StopExactBackgroundTaskRequest) (*sessionv1.StopExactBackgroundTaskResponse, error) {
	engine, principal, err := s.n.ownerSessionAccess(ctx, request.GetTarget().GetMachineId())
	if err != nil {
		return nil, err
	}
	return engine.StopExactBackgroundTask(ctx, principal, request)
}

func (s *activeTurnService) RecoverCodingTurn(ctx context.Context, request *sessionv1.RecoverCodingTurnRequest) (*sessionv1.DispatchMessageResponse, error) {
	engine, _, err := s.n.ownerSessionAccess(ctx, request.GetMachineId())
	if err != nil {
		return nil, err
	}
	// The authenticated device writes as the same owner actor as an ordinary
	// session turn, including turns created before this guarded route existed.
	return engine.RecoverCodingTurn(ctx, s.n.sessionPrincipal(ctx), request)
}

func (s *activeTurnService) AnswerQuickCodingQuestion(ctx context.Context, request *sessionv1.AnswerQuickCodingQuestionRequest) (*sessionv1.RespondRuntimeRequestResponse, error) {
	engine, principal, err := s.n.ownerSessionAccess(ctx, request.GetTarget().GetMachineId())
	if err != nil {
		return nil, err
	}
	return engine.AnswerQuickCodingQuestion(ctx, principal, request)
}

func (s *activeTurnService) AnswerCodingQuestion(ctx context.Context, request *sessionv1.AnswerCodingQuestionRequest) (*sessionv1.RespondRuntimeRequestResponse, error) {
	engine, principal, err := s.n.ownerSessionAccess(ctx, request.GetMachineId())
	if err != nil {
		return nil, err
	}
	return engine.AnswerCodingQuestion(ctx, principal, request)
}

func (s *activeTurnService) ApproveCodingPlan(ctx context.Context, request *sessionv1.ApproveCodingPlanRequest) (*sessionv1.RespondRuntimeRequestResponse, error) {
	engine, principal, err := s.n.ownerSessionAccess(ctx, request.GetMachineId())
	if err != nil {
		return nil, err
	}
	return engine.ApproveCodingPlan(ctx, principal, request)
}
