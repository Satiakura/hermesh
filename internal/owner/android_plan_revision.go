package owner

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	"connectrpc.com/connect"

	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
)

type AndroidInlinePlanRequest struct {
	Machine  string `json:"machineId"`
	Session  string `json:"sessionId"`
	Run      string `json:"runId"`
	ID       string `json:"requestId"`
	Command  string `json:"commandId"`
	PlanSHA  string `json:"expectedPlanSha256"`
	Approve  *bool  `json:"approve"`
	Feedback string `json:"feedback"`
}

func (r AndroidInlinePlanRequest) Valid() bool {
	if r.Approve == nil || r.Machine == "" || r.Session == "" || r.Run == "" || r.ID == "" || r.Command == "" {
		return false
	}
	if hash, err := hex.DecodeString(r.PlanSHA); err != nil || len(hash) != sha256.Size || hex.EncodeToString(hash) != r.PlanSHA {
		return false
	}
	if *r.Approve {
		return r.Feedback == ""
	}
	return validAndroidPlanFeedback(strings.TrimSpace(r.Feedback))
}

func validAndroidPlanFeedback(feedback string) bool {
	return feedback != "" && len(feedback) <= 4096 && utf8.ValidString(feedback) &&
		!strings.ContainsFunc(feedback, func(r rune) bool { return unicode.IsControl(r) && r != '\n' && r != '\t' })
}

func androidInlinePlanSHA(plan *sessionv1.PlanReviewPayload) string {
	id, title, body := plan.GetPlanId(), plan.GetTitle(), plan.GetMarkdown()
	if id == "" || strings.TrimSpace(body) == "" || len(id) > 512 || len(title) > 4096 || len(body) > 256<<10 {
		return ""
	}
	for _, field := range []string{id, title, body} {
		if !utf8.ValidString(field) || strings.ContainsRune(field, '\x00') {
			return ""
		}
	}
	sum := sha256.Sum256([]byte(id + "\x00" + title + "\x00" + body))
	return hex.EncodeToString(sum[:])
}

// ReviseAndroidSessionPlan uses the bound owner's existing permission to ask
// for changes. It cannot approve requests and does not put feedback in the outbox.
func (d *Device) ReviseAndroidSessionPlan(ctx context.Context, owner, device, machine, session, request, command, feedback string) (*sessionv1.RespondRuntimeRequestResponse, error) {
	return d.respondAndroidSessionPlan(ctx, owner, device, AndroidInlinePlanRequest{
		Machine: machine, Session: session, ID: request, Command: command, Feedback: feedback,
	})
}

// RespondAndroidInlinePlan uses the old host's authenticated single-request RPC.
// A legacy host may approve an existing live gate, but must never be used to
// approve a parked plan (which requires transactional continuation support).
func (d *Device) RespondAndroidInlinePlan(ctx context.Context, owner, device string, req AndroidInlinePlanRequest) (*sessionv1.RespondRuntimeRequestResponse, error) {
	if !req.Valid() {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid reviewed plan action"))
	}
	return d.respondAndroidSessionPlan(ctx, owner, device, req)
}

func (d *Device) respondAndroidSessionPlan(ctx context.Context, owner, device string, req AndroidInlinePlanRequest) (*sessionv1.RespondRuntimeRequestResponse, error) {
	machine, session, request := req.Machine, req.Session, req.ID
	feedback := strings.TrimSpace(req.Feedback)
	exact := req.Approve != nil
	approve := exact && *req.Approve
	if owner == "" || device == "" || machine == "" || session == "" || request == "" || req.Command == "" ||
		(!approve && !validAndroidPlanFeedback(feedback)) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("the trusted workspace, plan request, and up to 4 KB of plain feedback are required"))
	}
	service := ownerSessionService{d: d}
	scopeCtx := WithSessionScope(ctx, owner, device)
	o, err := service.scopedOwner(scopeCtx)
	if err != nil {
		return nil, err
	}
	stillBound := func() error {
		if err := ctx.Err(); err != nil {
			return err
		}
		active, err := service.scopedOwner(scopeCtx)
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
		return nil, connect.NewError(connect.CodeNotFound, errors.New("the session is not on the selected execution machine"))
	}

	var projection *sessionv1.SessionProjection
	var respond func(context.Context, *sessionv1.RespondRuntimeRequestRequest) (*sessionv1.RespondRuntimeRequestResponse, error)
	if engine != nil {
		principal := o.ownerPrincipal()
		projection, err = engine.GetSession(ctx, principal, session)
		respond = func(ctx context.Context, req *sessionv1.RespondRuntimeRequestRequest) (*sessionv1.RespondRuntimeRequestResponse, error) {
			return engine.RespondRuntimeRequest(ctx, principal, req)
		}
	} else {
		peer, dialErr := o.dialRemoteSessionMachine(ctx, machine)
		if dialErr != nil {
			return nil, dialErr
		}
		latest, readErr := peer.Session.GetSession(ctx, &sessionv1.GetSessionRequest{
			MachineId: machine, SessionId: session, Compact: true, ItemLimit: 1,
		})
		projection, err = latest.GetProjection(), readErr
		if exact && latest.GetFromCache() && err == nil {
			err = connect.NewError(connect.CodeUnavailable, errors.New("the plan is only available in cache"))
		}
		respond = peer.Session.RespondRuntimeRequest
	}
	if err != nil {
		return nil, err
	}
	current := projection.GetSession()
	if current.GetSessionId() != session || current.GetMachineId() != machine ||
		current.GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_ARCHIVED ||
		current.GetAgent() == "her" || current.GetModelSelection().GetInstanceId() == "her" {
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("the coding session cannot receive plan feedback"))
	}
	var pending *sessionv1.RuntimeRequest
	matched := false
	for _, target := range projection.GetRequests() {
		if target.GetRequestId() != request || target.GetSessionId() != session {
			continue
		}
		expiry := target.GetExpiresAt()
		if exact && matched {
			return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("the reviewed plan is ambiguous"))
		}
		matched = true
		if target.GetKind() == sessionv1.RuntimeRequestKind_RUNTIME_REQUEST_KIND_PLAN_REVIEW &&
			target.GetStatus() == sessionv1.RuntimeRequestStatus_RUNTIME_REQUEST_STATUS_PENDING &&
			(expiry == nil || expiry.IsValid() && time.Now().Before(expiry.AsTime())) {
			pending = target
		}
		if !exact {
			break
		}
	}
	if pending == nil {
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("the plan is no longer waiting for feedback"))
	}
	if exact {
		live := pending.GetResponseMode() == sessionv1.ResponseMode_RESPONSE_MODE_LIVE_RPC && current.GetActiveRunId() == req.Run
		parked := pending.GetResponseMode() == sessionv1.ResponseMode_RESPONSE_MODE_RESUME_TURN && current.GetActiveRunId() == "" &&
			!current.GetQueueHeld() && current.GetQueuedRunCount() == 0
		if current.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_WAITING_INPUT || current.GetOfflineQueued() ||
			current.GetPendingRequestId() != request || pending.GetRunId() != req.Run ||
			androidInlinePlanSHA(pending.GetPlanReview()) != req.PlanSHA ||
			(!live && !parked) || (approve && (!live || current.GetInteractionMode() != sessionv1.InteractionMode_INTERACTION_MODE_PLAN)) {
			return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("the exact reviewed plan or run changed"))
		}
	}
	if err := stillBound(); err != nil {
		return nil, err
	}
	result, err := respond(ctx, &sessionv1.RespondRuntimeRequestRequest{
		CommandId: req.Command, MachineId: machine, SessionId: session, RequestId: request,
		Feedback: feedback, ApprovePlan: approve,
	})
	if err != nil {
		return nil, err
	}
	receipt := result.GetRequest()
	decision := sessionv1.ApprovalDecision_APPROVAL_DECISION_DECLINE
	if approve {
		decision = sessionv1.ApprovalDecision_APPROVAL_DECISION_ACCEPT_ONCE
	}
	if result.GetQueuedOffline() || result.GetSession().GetMachineId() != machine ||
		result.GetSession().GetSessionId() != session || receipt.GetSessionId() != session ||
		receipt.GetRequestId() != request || receipt.GetResolvedFeedback() != feedback ||
		receipt.GetKind() != sessionv1.RuntimeRequestKind_RUNTIME_REQUEST_KIND_PLAN_REVIEW ||
		receipt.GetStatus() != sessionv1.RuntimeRequestStatus_RUNTIME_REQUEST_STATUS_RESOLVED ||
		receipt.GetResolvedDecision() != decision {
		return nil, connect.NewError(connect.CodeUnavailable, errors.New("the execution machine did not confirm the plan feedback"))
	}
	if exact {
		expectedMode := current.GetInteractionMode()
		if approve {
			expectedMode = sessionv1.InteractionMode_INTERACTION_MODE_CODE
		}
		after := result.GetSession()
		if receipt.GetRunId() != req.Run || receipt.GetResponseMode() != pending.GetResponseMode() ||
			androidInlinePlanSHA(receipt.GetPlanReview()) != req.PlanSHA ||
			receipt.GetResolvedBy().GetKind() != sessionv1.ActorKind_ACTOR_KIND_OWNER || receipt.GetResolvedBy().GetId() == "" ||
			after.GetInteractionMode() != expectedMode || after.GetRuntimeMode() != current.GetRuntimeMode() ||
			after.GetEffectiveRuntimeMode() != current.GetEffectiveRuntimeMode() ||
			after.GetPendingRequestId() != "" ||
			(pending.GetResponseMode() == sessionv1.ResponseMode_RESPONSE_MODE_LIVE_RPC && after.GetActiveRunId() != req.Run) {
			return nil, connect.NewError(connect.CodeUnavailable, errors.New("the execution machine did not confirm the reviewed plan action"))
		}
	}
	if err := stillBound(); err != nil {
		return nil, err
	}
	o.cacheSession(result.GetSession(), nil)
	return result, nil
}
