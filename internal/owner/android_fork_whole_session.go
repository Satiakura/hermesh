package owner

import (
	"context"
	"errors"
	"unicode"
	"unicode/utf8"

	"connectrpc.com/connect"
	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
)

// ForkAndroidWholeSession uses the usual fork without a selected message,
// checkpoint, or workspace override. Only the selected execution host can act.
func (d *Device) ForkAndroidWholeSession(ctx context.Context, ownerID, device, machine, session, command, locale string) (*sessionv1.ForkSessionResponse, error) {
	if !screenID(ownerID, 'o') || len(device) != 52 || !screenID(machine, 'm') ||
		!mobileConversationID(session, 128) || len(command) < 8 || !mobileConversationID(command, 64) ||
		len(locale) > 64 || !utf8.ValidString(locale) || containsControl(locale) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("the trusted workspace, execution machine, and source session are required"))
	}
	service := ownerSessionService{d: d}
	scoped := WithSessionScope(ctx, ownerID, device)
	o, err := service.scopedOwner(scoped)
	if err != nil {
		return nil, err
	}
	current := func() error {
		active, err := service.scopedOwner(scoped)
		if err != nil {
			return err
		}
		o.mu.Lock()
		changing := o.wiping || o.leavingPhase != ""
		o.mu.Unlock()
		if active != o || changing {
			return connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted workspace changed"))
		}
		return ctx.Err()
	}
	if err := current(); err != nil {
		return nil, err
	}
	engine, resolved, err := o.resolveMachineForSession(ctx, session)
	if err != nil {
		return nil, err
	}
	if resolved != machine {
		return nil, connect.NewError(connect.CodeNotFound, errors.New("the source session is not on the selected execution machine"))
	}

	var source *sessionv1.Session
	var fork func(context.Context, *sessionv1.ForkSessionRequest) (*sessionv1.ForkSessionResponse, error)
	if engine != nil {
		p := o.ownerPrincipal()
		projection, err := engine.GetSession(ctx, p, session)
		if err != nil {
			return nil, err
		}
		source = projection.GetSession()
		fork = func(ctx context.Context, req *sessionv1.ForkSessionRequest) (*sessionv1.ForkSessionResponse, error) {
			return engine.ForkSession(ctx, p, req)
		}
	} else {
		peer, err := o.dialRemoteSessionMachine(ctx, machine)
		if err != nil {
			return nil, err
		}
		if peer.MachineID != machine {
			return nil, connect.NewError(connect.CodeNotFound, errors.New("the selected execution machine was not found"))
		}
		reply, err := peer.Session.GetSession(ctx, &sessionv1.GetSessionRequest{
			MachineId: machine, SessionId: session, ItemLimit: 1, Compact: true,
		})
		if err != nil {
			return nil, err
		}
		source = reply.GetProjection().GetSession()
		fork = peer.Session.ForkSession
	}
	if source.GetSessionId() != session || source.GetMachineId() != machine {
		return nil, connect.NewError(connect.CodeNotFound, errors.New("the source session is not on the selected execution machine"))
	}
	if source.GetOfflineQueued() || source.GetAgent() == "her" || source.GetModelSelection().GetInstanceId() == "her" ||
		source.GetProgress().GetTurnCount() == 0 {
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("only a coding session with conversation history can be forked"))
	}
	if err := current(); err != nil {
		return nil, err
	}
	reply, err := fork(ctx, &sessionv1.ForkSessionRequest{
		CommandId: command, MachineId: machine, SourceSessionId: session, Locale: locale,
	})
	if err != nil {
		return nil, err
	}
	if err := current(); err != nil {
		return nil, err
	}
	dest := reply.GetSession()
	workspace := dest.GetWorkspaceStrategy()
	if !mobileConversationID(dest.GetSessionId(), 128) || dest.GetSessionId() == session || dest.GetMachineId() != machine ||
		dest.GetProjectId() != source.GetProjectId() || dest.GetLineage().GetParentSessionId() != session ||
		dest.GetLineage().GetRelationship() != "fork" || dest.GetLineage().GetForkedFromRunOrdinal() == 0 ||
		dest.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_IDLE || dest.GetOfflineQueued() ||
		dest.GetActiveRunId() != "" || dest.GetPendingRequestId() != "" || dest.GetQueuedRunCount() != 0 ||
		workspace.GetMode() != source.GetWorkspaceStrategy().GetMode() ||
		(workspace.GetMode() == identityv1.Workspace_WORKSPACE_WORKTREE &&
			(workspace.GetWorktreePath() == "" || workspace.GetWorktreePath() == source.GetWorkspaceStrategy().GetWorktreePath())) {
		return nil, connect.NewError(connect.CodeUnavailable, errors.New("the execution machine did not confirm the exact conversation fork"))
	}
	o.cacheSession(dest, nil)
	return reply, nil
}

func containsControl(text string) bool {
	for _, r := range text {
		if unicode.IsControl(r) || unicode.Is(unicode.Cf, r) {
			return true
		}
	}
	return false
}
