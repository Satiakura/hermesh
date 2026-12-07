package owner

import (
	"context"
	"errors"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
)

type sessionModeScope struct{}

// WithSessionModeScope selects the in-process Android mode update, which never
// increases runtime permissions or queues an unconfirmed permission change.
func WithSessionModeScope(ctx context.Context, owner, device string) context.Context {
	return context.WithValue(WithSessionScope(ctx, owner, device), sessionModeScope{}, true)
}

func (s *ownerSessionService) updateSessionMode(ctx context.Context, req *sessionv1.UpdateSessionRequest) (*sessionv1.UpdateSessionResponse, error) {
	o, err := s.scopedOwner(ctx)
	if err != nil {
		return nil, err
	}
	if err := validateSessionModeRequest(req); err != nil {
		return nil, err
	}
	engine, machine, err := o.resolveMachineForSession(ctx, req.SessionId)
	if err != nil {
		return nil, err
	}
	if machine != req.MachineId {
		return nil, connect.NewError(connect.CodeNotFound, errors.New("the session is not on the selected execution machine"))
	}
	if engine != nil {
		principal := o.ownerPrincipal()
		session, err := engine.GetSessionRecord(ctx, principal, req.SessionId)
		if err != nil {
			return nil, err
		}
		if err := validateSessionModeTarget(req, session); err != nil {
			return nil, err
		}
		return engine.UpdateSession(ctx, principal, req)
	}

	pm, err := o.dialRemoteSessionMachine(ctx, machine)
	if err != nil {
		return nil, err
	}
	current, err := pm.Session.GetSession(ctx, &sessionv1.GetSessionRequest{
		MachineId: machine, SessionId: req.SessionId, Compact: true, ItemLimit: 1,
	})
	if err != nil {
		return nil, err
	}
	if err := validateSessionModeTarget(req, current.GetProjection().GetSession()); err != nil {
		return nil, err
	}
	updated, err := pm.Session.UpdateSession(ctx, req)
	if err != nil {
		return nil, err
	}
	if err := validateSessionModeTarget(req, updated.GetSession()); err != nil {
		return nil, err
	}
	o.cacheSession(updated.GetSession(), nil)
	return updated, nil
}

func validateSessionModeRequest(req *sessionv1.UpdateSessionRequest) error {
	interaction, runtime := req.InteractionMode, req.RuntimeMode
	if req.CommandId == "" || req.SessionId == "" || req.MachineId == "" ||
		(interaction == 0 && runtime == 0) ||
		(interaction != 0 && interaction != sessionv1.InteractionMode_INTERACTION_MODE_CODE &&
			interaction != sessionv1.InteractionMode_INTERACTION_MODE_PLAN) ||
		(runtime != 0 && runtime != identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED) ||
		!proto.Equal(req, &sessionv1.UpdateSessionRequest{
			CommandId: req.CommandId, MachineId: req.MachineId, SessionId: req.SessionId,
			InteractionMode: interaction, RuntimeMode: runtime,
		}) {
		return connect.NewError(connect.CodeInvalidArgument, errors.New("only Code, Plan or supervised permissions may be set"))
	}
	return nil
}

func validateSessionModeTarget(req *sessionv1.UpdateSessionRequest, session *sessionv1.Session) error {
	if session.GetSessionId() != req.SessionId || session.GetMachineId() != req.MachineId {
		return connect.NewError(connect.CodeNotFound, errors.New("the session is not on the selected execution machine"))
	}
	if session.GetAgent() == "her" || session.GetModelSelection().GetInstanceId() == "her" ||
		session.GetOfflineQueued() || session.GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_ARCHIVED {
		return connect.NewError(connect.CodeFailedPrecondition, errors.New("this coding session cannot change modes"))
	}
	if session.GetQueuedRunCount() > 0 {
		return connect.NewError(connect.CodeFailedPrecondition, errors.New("finish or remove queued messages before changing modes"))
	}
	return nil
}
