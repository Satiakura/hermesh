package owner

import (
	"context"
	"errors"
	"math"
	"regexp"
	"strings"
	"unicode/utf8"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
)

const androidForkDraftLimit = 32 << 10

var androidForkGitObject = regexp.MustCompile(`^(?:[a-f0-9]{40}|[a-f0-9]{64})$`)

type AndroidMessageFork struct {
	Session          *sessionv1.Session
	SourceItemID     string
	BeforeRunOrdinal uint32
	DraftText        string
}

// ForkAndroidFromMessage copies a confirmed historical prefix on its original
// machine. The selected message is returned as a local draft, never dispatched.
func (d *Device) ForkAndroidFromMessage(ctx context.Context, ownerID, device, machine, session, item, run, command string, seq uint64) (*AndroidMessageFork, error) {
	if ownerID == "" || device == "" || machine == "" || session == "" || item == "" || run == "" ||
		command == "" || seq == 0 || seq == math.MaxUint64 {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("the trusted workspace and exact source message are required"))
	}
	service := ownerSessionService{d: d}
	scope := WithSessionScope(ctx, ownerID, device)
	o, err := service.scopedOwner(scope)
	if err != nil {
		return nil, err
	}
	stillBound := func() error {
		active, err := service.scopedOwner(scope)
		if err != nil {
			return err
		}
		if active != o {
			return connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted workspace changed"))
		}
		return nil
	}
	engine, resolved, err := o.resolveMachineForSession(ctx, session)
	if err != nil {
		return nil, err
	}
	if resolved != machine {
		return nil, connect.NewError(connect.CodeNotFound, errors.New("the source session is not on the selected execution machine"))
	}

	var projection *sessionv1.SessionProjection
	var fork func(context.Context, *sessionv1.ForkSessionRequest) (*sessionv1.ForkSessionResponse, error)
	if engine != nil {
		principal := o.ownerPrincipal()
		projection, err = engine.GetSession(ctx, principal, session)
		fork = func(ctx context.Context, req *sessionv1.ForkSessionRequest) (*sessionv1.ForkSessionResponse, error) {
			return engine.ForkSession(ctx, principal, req)
		}
	} else {
		peer, err := o.dialRemoteSessionMachine(ctx, machine)
		if err != nil {
			return nil, err
		}
		reply, err := peer.Session.GetSession(ctx, &sessionv1.GetSessionRequest{
			MachineId: machine, SessionId: session, BeforeItemSeq: seq + 1, ItemLimit: 1, Compact: true,
		})
		if err != nil {
			return nil, err
		}
		projection = reply.GetProjection()
		fork = peer.Session.ForkSession
	}
	if err != nil {
		return nil, err
	}
	source := projection.GetSession()
	if source.GetSessionId() != session || source.GetMachineId() != machine ||
		source.GetCreatedBy() != "owner" || source.GetActor().GetKind() != sessionv1.ActorKind_ACTOR_KIND_OWNER ||
		source.GetAgent() == "her" || source.GetModelSelection().GetInstanceId() == "" ||
		source.GetModelSelection().GetInstanceId() == "her" || source.GetOfflineQueued() ||
		source.GetWorkspaceStrategy().GetMode() != identityv1.Workspace_WORKSPACE_WORKTREE ||
		source.GetRuntimeMode() != identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED ||
		source.GetEffectiveRuntimeMode() != identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED ||
		(source.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_IDLE &&
			source.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_ARCHIVED) ||
		source.GetActiveRunId() != "" || source.GetPendingRequestId() != "" ||
		source.GetQueuedRunCount() != 0 || source.GetActiveBackgroundCount() != 0 || source.GetActiveDaemonCount() != 0 {
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("only an idle or archived supervised worktree session created by the owner can be forked from a message"))
	}

	var selected *sessionv1.TurnItem
	for _, row := range projection.GetItems() {
		if row.GetItemId() == item && row.GetSeq() == seq && row.GetSessionId() == session && row.GetRunId() == run &&
			row.GetKind() == sessionv1.TurnItemKind_TURN_ITEM_KIND_USER_MESSAGE && !row.GetStreaming() &&
			row.GetStatus() == "completed" && row.GetActor().GetKind() == sessionv1.ActorKind_ACTOR_KIND_OWNER {
			selected = row
			break
		}
	}
	draft := selected.GetText()
	if strings.TrimSpace(draft) == "" || len(draft) > androidForkDraftLimit || !utf8.ValidString(draft) {
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("the selected message is unavailable or too large for a draft"))
	}
	var before uint32
	for _, candidate := range projection.GetRuns() {
		if candidate.GetRunId() == run && candidate.GetSessionId() == session &&
			candidate.GetStatus() == sessionv1.RunStatus_RUN_STATUS_COMPLETED && candidate.GetPrompt() == draft {
			before = candidate.GetOrdinal()
			break
		}
	}
	if before == 0 {
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("the selected message did not start a completed turn"))
	}
	checkpoint, prefix := androidMessageForkAnchor(projection, before-1)
	if checkpoint.GetRunOrdinal() != before-1 || !androidForkGitObject.MatchString(checkpoint.GetHeadOid()) ||
		!androidForkGitObject.MatchString(checkpoint.GetGitTreeOid()) {
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("no exact file checkpoint is available before this message"))
	}
	if err := stillBound(); err != nil {
		return nil, err
	}
	reply, err := fork(ctx, &sessionv1.ForkSessionRequest{
		CommandId: command, MachineId: machine, SourceSessionId: session, BeforeRunOrdinal: before,
		Workspace: &sessionv1.WorkspaceStrategy{
			Mode: identityv1.Workspace_WORKSPACE_WORKTREE, BaseRef: checkpoint.GetHeadOid(),
		},
	})
	if err != nil {
		return nil, err
	}
	dest := reply.GetSession()
	destWorktree := dest.GetWorkspaceStrategy().GetWorktreePath()
	if dest.GetSessionId() == "" || dest.GetSessionId() == session || dest.GetMachineId() != machine ||
		dest.GetProjectId() != source.GetProjectId() || dest.GetLineage().GetParentSessionId() != session ||
		dest.GetLineage().GetRelationship() != "fork" || dest.GetLineage().GetForkedFromRunOrdinal() != before-1 ||
		dest.GetWorkspaceStrategy().GetMode() != identityv1.Workspace_WORKSPACE_WORKTREE ||
		dest.GetWorkspaceStrategy().GetBaseRef() != checkpoint.GetHeadOid() ||
		destWorktree == "" || destWorktree == source.GetWorkspaceStrategy().GetWorktreePath() ||
		dest.GetRuntimeMode() != source.GetRuntimeMode() || dest.GetEffectiveRuntimeMode() != source.GetEffectiveRuntimeMode() ||
		dest.GetInteractionMode() != source.GetInteractionMode() || !proto.Equal(dest.GetModelSelection(), source.GetModelSelection()) ||
		dest.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_IDLE || dest.GetActiveRunId() != "" ||
		dest.GetProgress().GetTurnCount() != prefix {
		return nil, connect.NewError(connect.CodeUnavailable, errors.New("the execution machine did not confirm the exact isolated fork"))
	}
	if err := stillBound(); err != nil {
		return nil, err
	}
	o.cacheSession(dest, nil)
	return &AndroidMessageFork{Session: dest, SourceItemID: item, BeforeRunOrdinal: before, DraftText: draft}, nil
}

// Match the engine's included prefix and checkpoint selection, with no
// fallback to an older workspace snapshot.
func androidMessageForkAnchor(projection *sessionv1.SessionProjection, upTo uint32) (*sessionv1.Checkpoint, uint32) {
	included := map[string]bool{}
	for _, run := range projection.GetRuns() {
		if run.GetOrdinal() == 0 || run.GetOrdinal() > upTo {
			continue
		}
		switch run.GetStatus() {
		case sessionv1.RunStatus_RUN_STATUS_ROLLED_BACK, sessionv1.RunStatus_RUN_STATUS_CANCELLED,
			sessionv1.RunStatus_RUN_STATUS_QUEUED:
		default:
			included[run.GetRunId()] = true
		}
	}
	var best *sessionv1.Checkpoint
	for _, item := range projection.GetCheckpoints() {
		ordinal := item.GetRunOrdinal()
		if ordinal <= upTo && (ordinal == 0 || included[item.GetRunId()]) && (best == nil || ordinal >= best.GetRunOrdinal()) {
			best = item
		}
	}
	return best, uint32(len(included))
}
