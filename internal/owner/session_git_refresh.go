package owner

import (
	"context"
	"errors"
	"time"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/proto"

	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
)

const maxScopedGitSessions = 20

// Unlike a physical network change, a manual Git refresh can reconnect only
// its originating workspace. Reconnect the captured owner, never a second
// lookup of the profile that happens to be active afterward.
func (d *Device) ReconnectForMobileGitRefresh(ctx context.Context, owner, device string) error {
	service := &ownerSessionService{d: d}
	o, err := service.scopedOwner(WithSessionScope(ctx, owner, device))
	if err != nil {
		return err
	}
	if ctx.Err() != nil {
		return connect.NewError(connect.CodeCanceled, ctx.Err())
	}
	o.reconnect(false)
	return nil
}

// A mobile refresh never falls back to scanning a machine or guessing from a
// session prefix. It can ask only the known host of existing session rows.
func (s *ownerSessionService) refreshScopedSessionGit(ctx context.Context, req *sessionv1.RefreshGitStatusRequest) (*sessionv1.RefreshGitStatusResponse, error) {
	o, err := s.scopedOwner(ctx)
	if err != nil {
		return nil, err
	}
	machine, ids := req.GetMachineId(), req.GetSessionIds()
	if machine == "" || len(ids) == 0 || len(ids) > maxScopedGitSessions {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("one machine and between one and twenty sessions are required"))
	}
	requested := make(map[string]*sessionv1.Session, len(ids))
	for _, id := range ids {
		if id == "" {
			return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("the requested sessions must be distinct"))
		}
		if _, exists := requested[id]; exists {
			return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("the requested sessions must be distinct"))
		}
		requested[id] = nil
	}

	engine, _ := o.localEngineFor(machine)
	for _, id := range ids {
		row := o.cachedSession(id)
		if engine != nil {
			row, _ = engine.Store().Session(id)
		}
		if row.GetSessionId() != id || row.GetMachineId() != machine || row.GetProjectId() == "" &&
			row.GetGitStatus().GetPrNumber() == 0 && row.GetGitStatus().GetPrUrl() == "" ||
			row.GetAgent() == "her" || row.GetModelSelection().GetInstanceId() == "her" ||
			row.GetOfflineQueued() || row.GetActiveRunId() != "" || row.GetActiveBackgroundCount() != 0 ||
			row.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_IDLE &&
				row.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_CRASHED {
			return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("one or more sessions are no longer available for Git refresh on this machine"))
		}
		requested[id] = row
	}
	if _, err := s.scopedOwner(ctx); err != nil {
		return nil, err
	}

	var response *sessionv1.RefreshGitStatusResponse
	if engine != nil {
		response, err = engine.RefreshGitStatusWithOptions(ctx, o.ownerPrincipal(), req)
	} else {
		timeout := 5 * time.Second
		if req.GetSyncRemote() {
			timeout = 8 * time.Second
		}
		rCtx, cancel := context.WithTimeout(ctx, timeout)
		defer cancel()
		remote, dialErr := o.dialRemoteSessionMachine(rCtx, machine)
		if dialErr != nil {
			return nil, dialErr
		}
		response, err = remote.Session.RefreshGitStatus(rCtx, req)
	}
	if err != nil {
		return nil, err
	}
	if _, err := s.scopedOwner(ctx); err != nil {
		return nil, err
	}
	exact := &sessionv1.RefreshGitStatusResponse{}
	for _, row := range response.GetSessions() {
		before := requested[row.GetSessionId()]
		if before == nil || row.GetMachineId() != machine {
			continue
		}
		delete(requested, row.GetSessionId())
		if engine == nil {
			o.mergeCachedGitRefresh(ctx, before, row)
		}
		exact.Sessions = append(exact.Sessions, row)
	}
	return exact, nil
}

func applyRefreshedGit(current, before, reply *sessionv1.Session) bool {
	if current == nil || current.GetSessionId() != reply.GetSessionId() ||
		current.GetMachineId() != reply.GetMachineId() || current.GetStatus() != reply.GetStatus() ||
		current.GetActiveRunId() != reply.GetActiveRunId() || current.GetActiveBackgroundCount() != reply.GetActiveBackgroundCount() ||
		current.GetProgress().GetLastEventSeq() > reply.GetProgress().GetLastEventSeq() ||
		!proto.Equal(current.GetGitStatus(), before.GetGitStatus()) || proto.Equal(current.GetGitStatus(), reply.GetGitStatus()) {
		return false
	}
	current.GitStatus = proto.CloneOf(reply.GetGitStatus())
	return true
}

// Only update the Git field. Compare the stored header as part of the write so
// a refresh cannot overwrite a concurrently changed session or resurrect it.
func (o *Owner) mergeCachedGitRefresh(ctx context.Context, before, reply *sessionv1.Session) {
	id, machine := reply.GetSessionId(), reply.GetMachineId()
	var stored []byte
	if err := o.st.db.QueryRowContext(ctx, `SELECT session_payload FROM sessions_cache WHERE session_id = ? AND machine_id = ?`,
		id, machine).Scan(&stored); err != nil {
		return
	}
	var current sessionv1.Session
	if proto.Unmarshal(stored, &current) != nil || !applyRefreshedGit(&current, before, reply) {
		return
	}
	updated, err := proto.Marshal(&current)
	if err != nil {
		return
	}
	result, err := o.st.db.ExecContext(ctx, `UPDATE sessions_cache SET session_payload = ?
		WHERE session_id = ? AND machine_id = ? AND session_payload = ?`, updated, id, machine, stored)
	if err != nil {
		return
	}
	if changed, err := result.RowsAffected(); err != nil || changed != 1 {
		return
	}
	o.projCacheMu.Lock()
	defer o.projCacheMu.Unlock()
	applyRefreshedGit(o.projCache[id].GetSession(), before, reply)
	applyRefreshedGit(o.projDirty[id].proj.GetSession(), before, reply)
}
