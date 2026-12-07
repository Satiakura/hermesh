package kernel

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"strings"
	"time"

	"connectrpc.com/connect"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"google.golang.org/protobuf/proto"
)

// SessionArchiveReviewAbility advertises the host-side archive comparison.
const SessionArchiveReviewAbility = "session_archive_review_v1"

// SessionArchiveReview identifies the current state to archive, or the particular
// archive generation to restore. Unrelated edits to an archived row don't
// invalidate undo; restoring and archiving it again always does.
func SessionArchiveReview(s *sessionv1.Session) string {
	if s == nil {
		return ""
	}
	review := &sessionv1.Session{
		MachineId: s.GetMachineId(), SessionId: s.GetSessionId(), Status: s.GetStatus(), ArchivedAt: s.GetArchivedAt(),
	}
	if s.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_ARCHIVED {
		review.ProjectId, review.Agent, review.Lineage, review.UpdatedAt, review.Title =
			s.GetProjectId(), s.GetAgent(), s.GetLineage(), s.GetUpdatedAt(), s.GetTitle()
		review.ActiveRunId, review.PendingRequestId, review.QueuedRunCount =
			s.GetActiveRunId(), s.GetPendingRequestId(), s.GetQueuedRunCount()
		review.ActiveBackgroundCount, review.ActiveDaemonCount, review.OfflineQueued =
			s.GetActiveBackgroundCount(), s.GetActiveDaemonCount(), s.GetOfflineQueued()
		review.ModelSelection = &sessionv1.ModelSelection{InstanceId: s.GetModelSelection().GetInstanceId()}
	}
	wire, err := (proto.MarshalOptions{Deterministic: true}).Marshal(review)
	if err != nil {
		return ""
	}
	sum := sha256.Sum256(wire)
	return hex.EncodeToString(sum[:])
}

func (e *Engine) reviewedArchiveMethod(p *Principal, req *sessionv1.UpdateSessionRequest) (string, error) {
	if req.GetArchiveReview() == "" {
		return "UpdateSession", nil
	}
	if p.Actor.GetKind() != sessionv1.ActorKind_ACTOR_KIND_OWNER || p.Actor.GetId() == "" {
		return "", connect.NewError(connect.CodePermissionDenied, errors.New("reviewed archive requires the workspace owner"))
	}
	proof := req.GetArchiveReview()
	_, hexErr := hex.DecodeString(proof)
	only := &sessionv1.UpdateSessionRequest{
		MachineId: req.GetMachineId(), SessionId: req.GetSessionId(), CommandId: req.GetCommandId(),
		HasArchived: true, Archived: req.GetArchived(), ArchiveGraceSeconds: req.GetArchiveGraceSeconds(), ArchiveReview: proof,
	}
	grace := req.GetArchiveGraceSeconds()
	if len(proof) != sha256.Size*2 || hexErr != nil || proof != strings.ToLower(proof) ||
		req.GetMachineId() != e.currentMachineID() || req.GetSessionId() == "" || req.GetCommandId() == "" ||
		(req.GetArchived() && (grace == 0 || grace > uint32(MaxArchiveGrace.Seconds()))) ||
		(!req.GetArchived() && grace != 0) || !proto.Equal(req, only) {
		return "", connect.NewError(connect.CodeInvalidArgument, errors.New("invalid reviewed archive request"))
	}
	wire, err := (proto.MarshalOptions{Deterministic: true}).Marshal(req)
	if err != nil {
		return "", connect.NewError(connect.CodeInvalidArgument, err)
	}
	sum := sha256.Sum256(append([]byte(p.Actor.GetId()+"\x00"), wire...))
	return "ReviewedArchive:" + hex.EncodeToString(sum[:]), nil
}

func checkReviewedArchive(req *sessionv1.UpdateSessionRequest, s *sessionv1.Session) error {
	if s.GetMachineId() == req.GetMachineId() && s.GetSessionId() == req.GetSessionId() &&
		SessionArchiveReview(s) == req.GetArchiveReview() {
		if !req.GetArchived() {
			deadline := s.GetWorkspaceStrategy().GetArchiveCleanupNotBefore()
			if s.GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_ARCHIVED && s.GetArchivedAt() != nil &&
				s.GetArchivedAt().IsValid() && s.GetWorkspaceStrategy().GetArchiveCleanupPending() &&
				deadline != nil && deadline.IsValid() && time.Now().Before(deadline.AsTime()) {
				return nil
			}
		} else if (s.GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_IDLE || s.GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_CRASHED) &&
			s.GetArchivedAt() == nil && !s.GetOfflineQueued() && s.GetActiveRunId() == "" && s.GetPendingRequestId() == "" &&
			s.GetQueuedRunCount() == 0 && s.GetActiveBackgroundCount() == 0 && s.GetActiveDaemonCount() == 0 {
			return nil
		}
	}
	return connect.NewError(connect.CodeFailedPrecondition, errors.New("session changed since it was reviewed for archive"))
}
