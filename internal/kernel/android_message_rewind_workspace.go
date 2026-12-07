package kernel

import (
	"context"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"regexp"
	"strings"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel/store"
	"github.com/hermeshai/hermesh/internal/kernel/vcs"
)

var androidWorkspaceTokenPattern = regexp.MustCompile(`^[0-9a-f]{64}$`)
var androidWorkspaceTreeOID = regexp.MustCompile(`^(?:[0-9a-f]{40}|[0-9a-f]{64})$`)
var androidWorkspaceTokenKey = func() [32]byte {
	var key [32]byte
	_, _ = rand.Read(key[:])
	return key
}()

func (e *Engine) reviewAndroidWorkspaceRewind(ctx context.Context, p *Principal,
	review *AndroidMessageRewindReview, session *sessionv1.Session,
) (*vcs.AndroidWorkspaceRewind, error) {
	strategy := session.GetWorkspaceStrategy()
	if strategy.GetMode() != identityv1.Workspace_WORKSPACE_WORKTREE ||
		strategy.GetBranch() == "" || strategy.GetWorktreePath() == "" {
		return nil, workspaceRewindUnavailable(errors.New("file restore requires this session's managed Git worktree"))
	}
	workspace, err := e.st.Workspace(session.GetProjectId())
	if err != nil {
		return nil, workspaceRewindUnavailable(errors.New("the session's project is not available"))
	}
	checkpoints, err := e.st.Checkpoints(session.GetSessionId())
	if err != nil {
		return nil, err
	}
	var checkpoint *sessionv1.Checkpoint
	for _, cp := range checkpoints {
		if cp.GetRunOrdinal() == review.BeforeRunOrdinal-1 {
			if checkpoint != nil {
				return nil, workspaceRewindUnavailable(errors.New("the preceding checkpoint is ambiguous"))
			}
			checkpoint = cp
		}
	}
	if checkpoint.GetCheckpointId() == "" || checkpoint.GetSessionId() != session.GetSessionId() ||
		!androidWorkspaceTreeOID.MatchString(checkpoint.GetGitTreeOid()) {
		return nil, workspaceRewindUnavailable(errors.New("there is no exact Git checkpoint before this message"))
	}
	if checkpoint.GetRunOrdinal() > 0 {
		run, err := e.st.Run(checkpoint.GetRunId())
		if err != nil || run.GetSessionId() != session.GetSessionId() || run.GetOrdinal() != checkpoint.GetRunOrdinal() ||
			run.GetStatus() == sessionv1.RunStatus_RUN_STATUS_CANCELLED || run.GetStatus() == sessionv1.RunStatus_RUN_STATUS_ROLLED_BACK {
			return nil, workspaceRewindUnavailable(errors.New("the preceding checkpoint no longer belongs to this conversation"))
		}
	}
	history := messageRewindWorkspaceHistory(checkpoints, review)
	plan, err := e.vcs.InspectAndroidWorkspaceRewind(ctx, workspace.Path, strategy.GetWorktreePath(), session.GetSessionId(),
		strategy.GetBranch(), checkpoint.GetGitTreeOid(), history)
	if err != nil {
		return nil, workspaceRewindUnavailable(err)
	}
	review.CheckpointID = checkpoint.GetCheckpointId()
	review.WorkspaceChangedFiles = plan.ChangedFiles()
	review.WorkspaceTurnCount = session.GetProgress().GetTurnCount()
	restored, removed, removedPaths := plan.RestoredFiles(), plan.RemovedFiles(), plan.RemovedPaths()
	if !vcs.ValidAndroidRewindRemovedPaths(removedPaths, removed) {
		return nil, workspaceRewindUnavailable(errors.New("the exact paths to remove cannot be safely displayed"))
	}
	review.WorkspaceFileChanges = AndroidWorkspaceRewindFileChanges{
		Present:         true,
		ReplacedFiles:   review.WorkspaceChangedFiles - restored - removed,
		RestoredFiles:   restored,
		RemovedFiles:    removed,
		RemovedPathList: strings.Join(removedPaths, "\n"),
	}
	payload, err := json.Marshal(struct {
		Device string
		Review *AndroidMessageRewindReview
		Scope  [9]string
	}{
		Device: p.Actor.GetId(), Review: review,
		Scope: [9]string{workspace.Path, strategy.GetWorktreePath(), checkpoint.GetGitTreeOid(),
			history.BaselineTree, history.LatestTree, plan.Branch, plan.Head, plan.Fingerprint, plan.PlanDigest()},
	})
	if err != nil {
		return nil, err
	}
	mac := hmac.New(sha256.New, androidWorkspaceTokenKey[:])
	_, _ = mac.Write(payload)
	review.WorkspaceToken = hex.EncodeToString(mac.Sum(nil))
	return plan, nil
}

func (c AndroidWorkspaceRewindFileChanges) RemovedPaths() []string {
	if c.RemovedPathList == "" {
		return nil
	}
	return strings.Split(c.RemovedPathList, "\n")
}

func (c AndroidWorkspaceRewindFileChanges) valid() bool {
	if !c.Present {
		return c == (AndroidWorkspaceRewindFileChanges{})
	}
	return vcs.ValidAndroidRewindRemovedPaths(c.RemovedPaths(), c.RemovedFiles)
}

// Only the unique initial and reviewed tail checkpoints can prove that an
// untracked path was captured during this session. Missing or ambiguous
// provenance leaves both values empty and cannot authorize such a removal.
func messageRewindWorkspaceHistory(checkpoints []*sessionv1.Checkpoint, review *AndroidMessageRewindReview) vcs.AndroidWorkspaceRewindHistory {
	var baseline, latest *sessionv1.Checkpoint
	for _, checkpoint := range checkpoints {
		switch checkpoint.GetRunOrdinal() {
		case 0:
			if baseline != nil {
				return vcs.AndroidWorkspaceRewindHistory{}
			}
			baseline = checkpoint
		case review.ExpectedTailOrdinal:
			if latest != nil {
				return vcs.AndroidWorkspaceRewindHistory{}
			}
			latest = checkpoint
		}
	}
	if baseline.GetCheckpointId() == "" || latest.GetCheckpointId() == "" ||
		baseline.GetSessionId() != review.Target.SessionID || latest.GetSessionId() != review.Target.SessionID ||
		latest.GetRunId() != review.ExpectedTailRunID || !androidWorkspaceTreeOID.MatchString(baseline.GetGitTreeOid()) ||
		!androidWorkspaceTreeOID.MatchString(latest.GetGitTreeOid()) {
		return vcs.AndroidWorkspaceRewindHistory{}
	}
	return vcs.AndroidWorkspaceRewindHistory{BaselineTree: baseline.GetGitTreeOid(), LatestTree: latest.GetGitTreeOid()}
}

type androidWorkspaceRewindChange struct {
	plan *vcs.AndroidWorkspaceRewind
	undo func() error
}

func (e *Engine) checkedAndroidWorkspaceRewind(ctx context.Context, p *Principal, req *AndroidMessageRewindConfirm,
	review *AndroidMessageRewindReview, session *sessionv1.Session,
) (*androidWorkspaceRewindChange, error) {
	if review.Mode == "both" {
		digest := sha256.Sum256([]byte(review.DraftText))
		if !hmac.Equal([]byte(req.ExpectedDraftSHA256), []byte(hex.EncodeToString(digest[:]))) {
			return nil, rewindReviewChanged()
		}
	}
	plan, err := e.reviewAndroidWorkspaceRewind(ctx, p, review, session)
	if err != nil {
		return nil, err
	}
	if review.CheckpointID != req.ExpectedCheckpointID ||
		!hmac.Equal([]byte(review.WorkspaceToken), []byte(req.ExpectedWorkspaceToken)) {
		return nil, workspaceRewindUnavailable(errors.New("the workspace changed; reopen and review this file restore"))
	}
	want, got := req.ExpectedWorkspaceFileChanges, review.WorkspaceFileChanges
	if want.Present && want != got || !want.Present && (got.RestoredFiles != 0 || got.RemovedFiles != 0) {
		return nil, workspaceRewindUnavailable(errors.New("review and confirm the exact file replacements, restorations and removals"))
	}
	if plan.ChangedFiles() == 0 {
		return nil, workspaceRewindUnavailable(errors.New("the selected checkpoint has no restorable file changes"))
	}
	return &androidWorkspaceRewindChange{plan: plan}, nil
}

func (change *androidWorkspaceRewindChange) apply(ctx context.Context, current, reviewed *sessionv1.Session,
	review *AndroidMessageRewindReview,
) error {
	if current.GetProgress().GetTurnCount() != review.WorkspaceTurnCount ||
		current.GetProjectId() != reviewed.GetProjectId() ||
		!proto.Equal(current.GetWorkspaceStrategy(), reviewed.GetWorkspaceStrategy()) {
		return rewindReviewChanged()
	}
	var err error
	change.undo, err = change.plan.Apply(ctx)
	if errors.Is(err, vcs.ErrAndroidRestoreRecovery) {
		return connect.NewError(connect.CodeDataLoss, err)
	}
	if err != nil {
		return workspaceRewindUnavailable(err)
	}
	return nil
}

func (change *androidWorkspaceRewindChange) compensate(cause error) error {
	if change.undo != nil {
		if err := change.undo(); err != nil {
			return connect.NewError(connect.CodeDataLoss, errors.Join(vcs.ErrAndroidRestoreRecovery, cause, err))
		}
	}
	return cause
}

func (e *Engine) applyAndroidWorkspaceRewind(ctx context.Context, p *Principal, req *AndroidMessageRewindConfirm,
	review *AndroidMessageRewindReview, session *sessionv1.Session, change *androidWorkspaceRewindChange,
) (*AndroidMessageRewindReceipt, error) {
	var receipt *AndroidMessageRewindReceipt
	events, err := e.st.Mutate(func(tx *store.Tx) error {
		current, err := tx.GetSession(session.GetSessionId())
		if err != nil {
			return err
		}
		if !e.androidMessageRewindIdle(review.Target, current) ||
			current.GetProgress().GetLastEventSeq() != review.ExpectedLastEventSeq {
			return rewindReviewChanged()
		}
		// Keep the DB writer and session lock through checked replacement. No
		// provider command, checkpoint pruning or turn change occurs.
		if err := change.apply(ctx, current, session, review); err != nil {
			return err
		}
		if err := tx.AppendEvent(&sessionv1.SessionEvent{
			SessionId: current.GetSessionId(), Type: "session.updated", Session: current,
		}); err != nil {
			return err
		}
		receipt = &AndroidMessageRewindReceipt{Review: *review, Session: current}
		return saveAndroidRewindReceipt(tx, p, req, review, current)
	})
	if err != nil {
		return nil, change.compensate(err)
	}
	e.publish(events, nil)
	return receipt, nil
}

func workspaceRewindUnavailable(err error) error {
	return connect.NewError(connect.CodeFailedPrecondition, err)
}
