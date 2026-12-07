package owner

import (
	"context"
	"errors"
	"slices"
	"strings"

	"connectrpc.com/connect"
	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/runtime"
	"github.com/hermeshai/hermesh/pkg/identity"
	"google.golang.org/protobuf/proto"
)

type MobileHerConversationTarget struct {
	Owner, Device, Machine, Session, Action, Title, Command string
}

// MobileHerConversation is an in-process Android path. It uses the existing
// host session APIs and never accepts a caller-provided session mutation.
func (d *Device) MobileHerConversation(ctx context.Context, t MobileHerConversationTarget, before *sessionv1.SessionCursor) (proto.Message, error) {
	const archived = sessionv1.SessionStatus_SESSION_STATUS_ARCHIVED
	o := d.owner()
	active := func() bool {
		if ctx.Err() != nil || o == nil || d.owner() != o {
			return false
		}
		o.mu.Lock()
		defer o.mu.Unlock()
		return o.ownerID == t.Owner && o.rootPub != nil && identity.KeyID(o.rootPub) == t.Device &&
			!o.removed && !o.signedOut && !o.wiping && o.leavingPhase == ""
	}
	changed := connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted workspace changed"))
	if !screenID(t.Owner, 'o') || !screenID(t.Machine, 'm') || !mobileConversationID(t.Session, 128) && t.Action != "archived" ||
		len(t.Device) != 52 || strings.ContainsFunc(t.Device, func(c rune) bool {
		return !(c >= 'a' && c <= 'z' || c >= '2' && c <= '7')
	}) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her conversation scope"))
	}
	if t.Action != "read" && t.Action != "archived" && !mobileConversationID(t.Command, 64) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her conversation confirmation"))
	}
	if !active() {
		return nil, changed
	}
	if t.Action == "read" {
		// Follow a locally recorded offline start, but never redirect a mutation.
		real, err := o.completedSessionStart(t.Session, t.Machine)
		if err != nil {
			return nil, err
		}
		if real != "" {
			t.Session = real
		}
	}
	eng, _ := o.localEngineFor(t.Machine)
	principal := o.ownerPrincipal()
	if t.Action == "archived" {
		req := &sessionv1.ListSessionsRequest{MachineId: t.Machine, Status: archived, IncludeArchived: true,
			View: sessionv1.SessionView_SESSION_VIEW_BASIC, Limit: 40, Before: before}
		var rows *sessionv1.ListSessionsResponse
		var err error
		if eng != nil {
			rows, err = eng.ListSessions(ctx, principal, req)
		} else if pm, dialErr := o.dialRemoteSessionMachine(ctx, t.Machine); dialErr == nil {
			rows, err = pm.Session.ListSessions(ctx, req)
		} else {
			return nil, dialErr
		}
		if err != nil {
			return nil, err
		}
		if !active() {
			return nil, changed
		}
		out := &sessionv1.ListSessionsResponse{Next: rows.GetNext()}
		for _, row := range rows.GetSessions()[:min(len(rows.GetSessions()), 40)] {
			if mobileHerConversation(row, t.Machine, row.GetSessionId()) && row.GetStatus() == archived {
				out.Sessions = append(out.Sessions, mobileHerConversationSummary(row, ""))
			}
		}
		return out, nil
	}

	var current *sessionv1.Session
	var providers []*sessionv1.ProviderSession
	var update func(*sessionv1.UpdateSessionRequest) (*sessionv1.UpdateSessionResponse, error)
	if eng != nil {
		record, err := eng.GetSessionRecord(ctx, principal, t.Session)
		if err != nil {
			return nil, err
		}
		current = record
		if current.GetProviderSessionRef() == "" {
			providers, _ = eng.Store().ProviderSessions(t.Session)
		}
		update = func(req *sessionv1.UpdateSessionRequest) (*sessionv1.UpdateSessionResponse, error) {
			return eng.UpdateSession(ctx, principal, req)
		}
	} else if pm, err := o.dialRemoteSessionMachine(ctx, t.Machine); err == nil {
		res, err := pm.Session.GetSession(ctx, &sessionv1.GetSessionRequest{MachineId: t.Machine,
			SessionId: t.Session, Compact: true, ItemLimit: 1})
		if err != nil && (t.Action != "read" || !isOfflineErr(err)) {
			return nil, err
		}
		current = res.GetProjection().GetSession()
		providers = res.GetProjection().GetProviderSessions()
		update = func(req *sessionv1.UpdateSessionRequest) (*sessionv1.UpdateSessionResponse, error) {
			return pm.Session.UpdateSession(ctx, req)
		}
	} else if t.Action != "read" || !isOfflineErr(err) {
		return nil, err
	}
	if current == nil && t.Action == "read" {
		p := o.cachedProjection(t.Session)
		current, providers = p.GetSession(), p.GetProviderSessions()
	}
	if !active() {
		return nil, changed
	}
	if !mobileHerConversation(current, t.Machine, t.Session) {
		return nil, connect.NewError(connect.CodeNotFound, errors.New("this Her conversation was not found on the selected machine"))
	}
	ref := current.GetProviderSessionRef()
	if ref == "" {
		// Older hosts put the Her ID on the provider session only.
		for _, p := range slices.Backward(providers) {
			if p.GetInstanceId() != "her" && p.GetDriver() != "her" || p.GetNativeSessionId() == "" {
				continue
			}
			if ref == "" || p.GetProviderSessionId() == current.GetActiveProviderSessionId() {
				ref = p.GetNativeSessionId()
			}
		}
	}
	if t.Action == "read" {
		return &sessionv1.UpdateSessionResponse{Session: mobileHerConversationSummary(current, ref)}, nil
	}
	req := &sessionv1.UpdateSessionRequest{CommandId: t.Command, MachineId: t.Machine, SessionId: t.Session}
	switch t.Action {
	case "rename":
		req.Title = runtime.CleanTitle(t.Title)
		if req.Title == "" {
			return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("enter a conversation title"))
		}
	case "archive":
		if current.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_IDLE &&
			current.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_CRASHED ||
			current.GetActiveRunId() != "" || current.GetPendingRequestId() != "" ||
			current.GetQueuedRunCount() != 0 || current.GetActiveBackgroundCount() != 0 || current.GetActiveDaemonCount() != 0 ||
			current.GetWorkspaceStrategy().GetWorktreePath() != "" ||
			current.GetWorkspaceStrategy().GetMode() == identityv1.Workspace_WORKSPACE_WORKTREE ||
			current.GetWorkspaceStrategy().GetMode() == identityv1.Workspace_WORKSPACE_IN_PLACE {
			return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("finish conversation work before archiving"))
		}
		req.HasArchived, req.Archived = true, true
	case "restore":
		if current.GetStatus() != archived {
			return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("this conversation is already active"))
		}
		req.HasArchived = true
	default:
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("unknown Her conversation action"))
	}
	if !active() {
		return nil, changed
	}
	res, err := update(req)
	if err != nil {
		return nil, err
	}
	if !active() {
		return nil, changed
	}
	row := res.GetSession()
	if !mobileHerConversation(row, t.Machine, t.Session) ||
		t.Action == "rename" && (row.GetTitle() != req.Title || !row.GetTitleRenamed()) ||
		req.HasArchived && (row.GetStatus() == archived) != req.Archived {
		return nil, connect.NewError(connect.CodeUnavailable, errors.New("the machine did not confirm the conversation change"))
	}
	o.cacheSession(row, nil)
	return &sessionv1.UpdateSessionResponse{Session: mobileHerConversationSummary(row, ref)}, nil
}

func mobileConversationID(value string, max int) bool {
	return value != "" && len(value) <= max && !strings.ContainsFunc(value, func(r rune) bool {
		return !(r >= '0' && r <= '9' || r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z' || r == '_' || r == '-')
	})
}

func mobileHerConversation(row *sessionv1.Session, machine, session string) bool {
	return mobileConversationID(session, 128) && row.GetSessionId() == session && row.GetMachineId() == machine &&
		!row.GetOfflineQueued() && (row.GetAgent() == "her" || row.GetModelSelection().GetInstanceId() == "her")
}

func mobileHerConversationSummary(row *sessionv1.Session, ref string) *sessionv1.Session {
	return &sessionv1.Session{
		SessionId: row.GetSessionId(), MachineId: row.GetMachineId(), Agent: "her", Title: row.GetTitle(),
		Status: row.GetStatus(), ProviderSessionRef: ref, UpdatedAt: row.GetUpdatedAt(),
		ActiveRunId: row.GetActiveRunId(), PendingRequestId: row.GetPendingRequestId(),
		QueuedRunCount: row.GetQueuedRunCount(), ActiveBackgroundCount: row.GetActiveBackgroundCount(),
		ActiveDaemonCount: row.GetActiveDaemonCount(),
	}
}
