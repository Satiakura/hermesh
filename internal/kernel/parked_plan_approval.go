package kernel

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"strings"
	"time"
	"unicode/utf8"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel/policy"
	"github.com/hermeshai/hermesh/internal/kernel/store"
)

const ParkedPlanApprovalAbility = "session_parked_plan_approval"
const parkedPlanApprovalMethod = "ApproveCodingPlan"
const parkedPlanApprovalPrefix = "android-parked-plan-approval/"
const approvedPlanPrompt = "Plan approved. Proceed with implementation in Code mode."

func ValidParkedPlanApproval(req *sessionv1.ApproveCodingPlanRequest) bool {
	if req == nil || len(req.ProtoReflect().GetUnknown()) != 0 ||
		len(req.GetCommandId()) < 8 || !quickCodingToken.MatchString(req.GetCommandId()) ||
		!quickCodingToken.MatchString(req.GetMachineId()) || !quickCodingToken.MatchString(req.GetSessionId()) ||
		!quickCodingToken.MatchString(req.GetRunId()) || !quickCodingToken.MatchString(req.GetRequestId()) {
		return false
	}
	digest := req.GetExpectedPlanSha256()
	if len(digest) != 64 || strings.ToLower(digest) != digest {
		return false
	}
	_, err := hex.DecodeString(digest)
	return err == nil
}

func parkedPlanDigest(plan *sessionv1.PlanReviewPayload) string {
	if plan == nil || len(plan.ProtoReflect().GetUnknown()) != 0 ||
		strings.TrimSpace(plan.GetPlanId()) == "" || strings.TrimSpace(plan.GetMarkdown()) == "" {
		return ""
	}
	for _, field := range []struct {
		text string
		max  int
	}{{plan.GetPlanId(), 512}, {plan.GetTitle(), 4096}, {plan.GetMarkdown(), 256 << 10}} {
		if len(field.text) > field.max || !utf8.ValidString(field.text) || strings.ContainsRune(field.text, 0) {
			return ""
		}
	}
	digest := sha256.Sum256([]byte(plan.GetPlanId() + "\x00" + plan.GetTitle() + "\x00" + plan.GetMarkdown()))
	return hex.EncodeToString(digest[:])
}

func parkedPlanMatches(req *sessionv1.ApproveCodingPlanRequest, row *sessionv1.RuntimeRequest) bool {
	return row.GetRequestId() == req.GetRequestId() && row.GetSessionId() == req.GetSessionId() &&
		row.GetRunId() == req.GetRunId() && row.GetKind() == sessionv1.RuntimeRequestKind_RUNTIME_REQUEST_KIND_PLAN_REVIEW &&
		row.GetResponseMode() == sessionv1.ResponseMode_RESPONSE_MODE_RESUME_TURN &&
		row.GetUserInput() == nil && row.GetSecretInput() == nil && row.GetApproval() == nil &&
		row.GetResolvedFeedback() == "" && len(row.GetResolvedAnswers()) == 0 &&
		row.GetQuestionResolution() == sessionv1.QuestionResolution_QUESTION_RESOLUTION_UNSPECIFIED &&
		parkedPlanDigest(row.GetPlanReview()) == req.GetExpectedPlanSha256()
}

// ValidateParkedPlanApprovalReceipt requires the approved original request and
// the new immediate Code turn, including when a command receipt is replayed.
func ValidateParkedPlanApprovalReceipt(req *sessionv1.ApproveCodingPlanRequest, reply *sessionv1.RespondRuntimeRequestResponse) bool {
	if !ValidParkedPlanApproval(req) {
		return false
	}
	sess, row := reply.GetSession(), reply.GetRequest()
	return !reply.GetQueuedOffline() && !sess.GetOfflineQueued() &&
		sess.GetSessionId() == req.GetSessionId() && sess.GetMachineId() == req.GetMachineId() &&
		sess.GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_RUNNING &&
		sess.GetInteractionMode() == sessionv1.InteractionMode_INTERACTION_MODE_CODE &&
		quickCodingToken.MatchString(sess.GetActiveRunId()) && sess.GetActiveRunId() != req.GetRunId() &&
		sess.GetPendingRequestId() == "" && sess.GetProgress().GetPendingQuestion() == nil &&
		!sess.GetQueueHeld() && sess.GetQueuedRunCount() == 0 && parkedPlanMatches(req, row) &&
		row.GetStatus() == sessionv1.RuntimeRequestStatus_RUNTIME_REQUEST_STATUS_RESOLVED &&
		row.GetResolvedDecision() == sessionv1.ApprovalDecision_APPROVAL_DECISION_ACCEPT_ONCE &&
		row.GetResolvedBy().GetKind() == sessionv1.ActorKind_ACTOR_KIND_OWNER && row.GetResolvedBy().GetId() != "" &&
		row.GetResolvedAt() != nil && row.GetResolvedAt().IsValid()
}

func (e *Engine) ApproveCodingPlan(ctx context.Context, p *Principal,
	req *sessionv1.ApproveCodingPlanRequest) (*sessionv1.RespondRuntimeRequestResponse, error) {
	if p == nil || p.Actor.GetId() == "" {
		return nil, connect.NewError(connect.CodeUnauthenticated, errors.New("a trusted owner device is required"))
	}
	if p.Actor.GetKind() != sessionv1.ActorKind_ACTOR_KIND_OWNER || !p.CanApproveRequest {
		return nil, connect.NewError(connect.CodePermissionDenied, errors.New("only a trusted owner device can approve this plan"))
	}
	if !ValidParkedPlanApproval(req) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("the exact coding plan and digest are required"))
	}
	if req.GetMachineId() != e.currentMachineID() {
		return nil, connect.NewError(connect.CodeNotFound, errors.New("the selected session is not on this machine"))
	}
	command := parkedPlanApprovalPrefix + req.GetSessionId() + "/" + req.GetRequestId() + "/" + req.GetCommandId()
	action := &parkedCodingContinuation{
		method:  parkedPlanApprovalMethod,
		changed: parkedPlanChanged,
		findReceipt: func() (*sessionv1.RespondRuntimeRequestResponse, error) {
			var reply sessionv1.RespondRuntimeRequestResponse
			found, err := e.st.GetReceipt(command, parkedPlanApprovalMethod, &reply)
			if err != nil || !found {
				return nil, err
			}
			if !ValidateParkedPlanApprovalReceipt(req, &reply) || reply.GetRequest().GetResolvedBy().GetId() != p.Actor.GetId() {
				return nil, parkedPlanChanged()
			}
			return &reply, nil
		},
		prepare: func(ctx context.Context, sess *sessionv1.Session, dispatch *sessionv1.DispatchMessageRequest) error {
			if err := ctx.Err(); err != nil {
				return err
			}
			run, _ := e.st.Run(req.GetRunId())
			rows, err := e.st.RuntimeRequests(req.GetSessionId())
			if err != nil {
				return err
			}
			for _, row := range rows {
				if parkedPlanIsCurrent(req, sess, row, run, time.Now()) {
					if _, _, err := e.resolveInstanceConfig(p, sess.GetProjectId(), run.GetModelSelection().GetInstanceId()); err != nil {
						return err
					}
					dispatch.QuestionTimeoutSeconds = run.QuestionTimeoutSeconds
					return nil
				}
			}
			return parkedPlanChanged()
		},
		settle: func(ctx context.Context, tx *store.Tx, sess *sessionv1.Session, selection *sessionv1.ModelSelection,
			effective identityv1.RuntimeMode, mode sessionv1.InteractionMode) (*sessionv1.RuntimeRequest, *sessionv1.TurnItem, error) {
			return e.settleParkedPlan(ctx, tx, p, req, sess, selection, effective, mode)
		},
	}
	_, err := e.dispatchMessage(ctx, p, &sessionv1.DispatchMessageRequest{
		CommandId: command, MachineId: req.GetMachineId(), SessionId: req.GetSessionId(),
		Intent:          sessionv1.DispatchIntent_DISPATCH_INTENT_START,
		InteractionMode: sessionv1.InteractionMode_INTERACTION_MODE_CODE,
		Text:            approvedPlanPrompt,
	}, nil, action)
	if err != nil {
		return nil, err
	}
	return action.receipt, nil
}

func parkedPlanIsCurrent(req *sessionv1.ApproveCodingPlanRequest, sess *sessionv1.Session, row *sessionv1.RuntimeRequest,
	run *sessionv1.Run, now time.Time) bool {
	return sess.GetSessionId() == req.GetSessionId() && sess.GetMachineId() == req.GetMachineId() &&
		!sess.GetOfflineQueued() && !isHerConversation(sess) &&
		sess.GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_WAITING_INPUT && sess.GetActiveRunId() == "" &&
		sess.GetInteractionMode() == sessionv1.InteractionMode_INTERACTION_MODE_PLAN &&
		sess.GetPendingRequestId() == req.GetRequestId() && sess.GetProgress().GetPendingQuestion() == nil &&
		!sess.GetQueueHeld() && sess.GetQueuedRunCount() == 0 &&
		parkedPlanMatches(req, row) && row.GetStatus() == sessionv1.RuntimeRequestStatus_RUNTIME_REQUEST_STATUS_PENDING &&
		row.GetResolvedDecision() == sessionv1.ApprovalDecision_APPROVAL_DECISION_UNSPECIFIED &&
		row.GetResolvedBy() == nil && row.GetResolvedAt() == nil && quickQuestionUnexpired(row.GetExpiresAt(), now) &&
		run.GetRunId() == req.GetRunId() && run.GetSessionId() == req.GetSessionId() &&
		(run.GetStatus() == sessionv1.RunStatus_RUN_STATUS_COMPLETED || run.GetStatus() == sessionv1.RunStatus_RUN_STATUS_INTERRUPTED) &&
		run.GetInteractionMode() == sessionv1.InteractionMode_INTERACTION_MODE_PLAN &&
		run.GetOrdinal() > 0 && run.GetOrdinal() == sess.GetProgress().GetTurnCount() &&
		run.GetModelSelection().GetInstanceId() != "" && SelectionsEqual(run.GetModelSelection(), sess.GetModelSelection())
}

func (e *Engine) settleParkedPlan(ctx context.Context, tx *store.Tx, p *Principal, req *sessionv1.ApproveCodingPlanRequest,
	sess *sessionv1.Session, selection *sessionv1.ModelSelection, effective identityv1.RuntimeMode, mode sessionv1.InteractionMode,
) (*sessionv1.RuntimeRequest, *sessionv1.TurnItem, error) {
	if err := ctx.Err(); err != nil {
		return nil, nil, err
	}
	row, _ := tx.GetRuntimeRequest(req.GetRequestId())
	run, _ := tx.GetRun(req.GetRunId())
	if !parkedPlanIsCurrent(req, sess, row, run, time.Now()) ||
		e.currentMachineID() != req.GetMachineId() || (e.cfg.IsPaused != nil && e.cfg.IsPaused()) ||
		!SelectionsEqual(run.GetModelSelection(), selection) ||
		mode != sessionv1.InteractionMode_INTERACTION_MODE_CODE ||
		effective != policy.EffectiveMode(e.machineMax(), p.GrantCeiling, sess.GetRuntimeMode()) ||
		policy.Rank(effective) == 0 || policy.Rank(effective) > policy.Rank(run.GetRuntimeMode()) {
		return nil, nil, parkedPlanChanged()
	}
	// A provider unable to transition in place can replace its lease when the
	// Code turn starts. Approval must not implicitly stop unrelated work.
	tasks, err := tx.BackgroundTasks(sess.GetSessionId())
	if err != nil {
		return nil, nil, err
	}
	for _, task := range tasks {
		if task.GetStatus() == sessionv1.BackgroundTaskStatus_BACKGROUND_TASK_STATUS_RUNNING {
			return nil, nil, parkedPlanChanged()
		}
	}
	anchor, err := tx.GetTurnItem(sess.GetSessionId(), "reqitm_"+row.GetRequestId())
	if err != nil && !errors.Is(err, store.ErrNotFound) {
		return nil, nil, err
	}
	if anchor.GetRequestId() != row.GetRequestId() || anchor.GetRunId() != row.GetRunId() ||
		anchor.GetKind() != sessionv1.TurnItemKind_TURN_ITEM_KIND_RUNTIME_REQUEST || anchor.GetSeq() == 0 {
		return nil, nil, parkedPlanChanged()
	}
	row.Status = sessionv1.RuntimeRequestStatus_RUNTIME_REQUEST_STATUS_RESOLVED
	row.ResolvedBy = proto.CloneOf(p.Actor)
	row.ResolvedAt = timestamppb.Now()
	row.ResolvedDecision = sessionv1.ApprovalDecision_APPROVAL_DECISION_ACCEPT_ONCE
	anchor.Status = "completed"
	return completeParkedCodingRequest(tx, sess, row, anchor)
}

func parkedPlanChanged() error {
	return connect.NewError(connect.CodeFailedPrecondition, errors.New("the exact parked coding plan is no longer awaiting this approval"))
}
