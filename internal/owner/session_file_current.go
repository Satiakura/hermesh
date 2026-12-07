package owner

import (
	"context"
	"errors"

	"connectrpc.com/connect"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
)

// ReadMobileCurrentSessionFile reads only the live workspace of an exact
// session. It bypasses the owner's offline copies and rejects a host's
// last-checkpoint fallback when the worktree has been released.
func (d *Device) ReadMobileCurrentSessionFile(ctx context.Context, owner, device string, req *sessionv1.ReadFileRequest) (*sessionv1.ReadFileResponse, error) {
	machine, session, path := req.GetMachineId(), req.GetSessionId(), req.GetPath()
	if owner == "" || device == "" || !mobileConversationID(machine, 256) ||
		!mobileConversationID(session, 256) || req.GetRunId() != "" || !validScopedSessionFilePath(path) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("select a relative file in the exact coding session"))
	}
	s := &ownerSessionService{d: d}
	ctx = WithSessionScope(ctx, owner, device)
	o, err := s.scopedOwner(ctx)
	if err != nil {
		return nil, err
	}
	engine, actual, err := o.resolveMachineForSession(ctx, session)
	if err != nil {
		return nil, err
	}
	changed := connect.NewError(connect.CodeFailedPrecondition, errors.New("the selected coding workspace changed"))
	if actual != machine || !s.currentFileReadOwner(ctx, o) {
		return nil, changed
	}

	var row *sessionv1.Session
	var read func() (*sessionv1.ReadFileResponse, error)
	if engine != nil {
		row, err = engine.GetSessionRecord(ctx, o.ownerPrincipal(), session)
		read = func() (*sessionv1.ReadFileResponse, error) {
			return engine.ReadFile(ctx, o.ownerPrincipal(), req)
		}
	} else {
		pm, dialErr := o.dialRemoteSessionMachine(ctx, machine)
		if dialErr != nil {
			return nil, dialErr
		}
		if pm.MachineID != machine || !s.currentFileReadOwner(ctx, o) {
			return nil, changed
		}
		var reply *sessionv1.GetSessionResponse
		reply, err = pm.Session.GetSession(ctx, &sessionv1.GetSessionRequest{
			MachineId: machine, SessionId: session, Compact: true, ItemLimit: 1,
		})
		if reply.GetFromCache() {
			return nil, changed
		}
		row = reply.GetProjection().GetSession()
		read = func() (*sessionv1.ReadFileResponse, error) { return pm.Session.ReadFile(ctx, req) }
	}
	if err != nil {
		return nil, err
	}
	if row.GetMachineId() != machine || row.GetSessionId() != session || row.GetOfflineQueued() ||
		row.GetAgent() == "her" || row.GetModelSelection().GetInstanceId() == "her" || !s.currentFileReadOwner(ctx, o) {
		return nil, changed
	}
	result, err := read()
	if !s.currentFileReadOwner(ctx, o) {
		return nil, changed
	}
	if err != nil {
		return nil, err
	}
	if result.GetTurn() != 0 {
		return nil, connect.NewError(connect.CodeNotFound, errors.New("the current workspace file is unavailable"))
	}
	if result.GetPath() != path || result.GetNow() != sessionv1.FileNow_FILE_NOW_UNSPECIFIED ||
		result.GetKind() == sessionv1.FileContentKind_FILE_CONTENT_KIND_UNSPECIFIED {
		return nil, changed
	}
	result.Folder = ""
	return result, nil
}
