package kernel

import (
	"context"
	"errors"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel/policy"
	"github.com/hermeshai/hermesh/internal/kernel/store"
)

const GuidedCodingAnswerAbility = "session_coding_guided_answer"
const GuidedCodingResumeAbility = "session_coding_guided_resume"
const guidedCodingAnswerMethod = "AnswerCodingQuestion"
const guidedCodingAnswerPrefix = "android-guided-coding-answer/"
const maxGuidedCodingItems = 16

func ValidGuidedCodingAnswer(req *sessionv1.AnswerCodingQuestionRequest) bool {
	if req == nil || len(req.ProtoReflect().GetUnknown()) != 0 || proto.Size(req) > 48<<10 ||
		len(req.GetCommandId()) < 8 || !quickCodingToken.MatchString(req.GetCommandId()) ||
		!quickCodingToken.MatchString(req.GetMachineId()) || !quickCodingToken.MatchString(req.GetSessionId()) ||
		!quickCodingToken.MatchString(req.GetRunId()) || !quickCodingToken.MatchString(req.GetRequestId()) ||
		req.GetDecline() != (len(req.GetAnswers()) == 0) || len(req.GetAnswers()) > maxGuidedCodingItems {
		return false
	}
	for item, answer := range req.GetAnswers() {
		if !quickCodingText(item, 128) || answer == nil || len(answer.ProtoReflect().GetUnknown()) != 0 ||
			(len(answer.GetSelectedOptions()) == 0) == (answer.GetCustomText() == "") ||
			len(answer.GetSelectedOptions()) > 16 || !validGuidedAnswerText(answer.GetCustomText()) {
			return false
		}
		seen := make(map[string]bool, len(answer.GetSelectedOptions()))
		for _, choice := range answer.GetSelectedOptions() {
			if !quickCodingText(choice, 512) || seen[choice] {
				return false
			}
			seen[choice] = true
		}
	}
	return true
}

func validGuidedAnswerText(text string) bool {
	return len(text) <= 4096 && utf8.ValidString(text) &&
		(text == "" || strings.TrimSpace(text) != "") && !strings.ContainsFunc(text, func(r rune) bool {
		return unicode.IsControl(r) && r != '\n' && r != '\t' || unicode.Is(unicode.Cf, r)
	})
}

func (e *Engine) AnswerCodingQuestion(ctx context.Context, p *Principal,
	req *sessionv1.AnswerCodingQuestionRequest) (*sessionv1.RespondRuntimeRequestResponse, error) {
	if p == nil || p.Actor.GetId() == "" {
		return nil, connect.NewError(connect.CodeUnauthenticated, errors.New("a trusted owner device is required"))
	}
	if p.Actor.GetKind() != sessionv1.ActorKind_ACTOR_KIND_OWNER {
		return nil, connect.NewError(connect.CodePermissionDenied, errors.New("only a trusted owner device can answer here"))
	}
	if !ValidGuidedCodingAnswer(req) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("the exact coding question and ordinary answers are required"))
	}
	if req.GetMachineId() != e.currentMachineID() {
		return nil, connect.NewError(connect.CodeNotFound, errors.New("the selected session is not on this machine"))
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if cached, err := e.guidedCodingReceipt(p, req); cached != nil || err != nil {
		return cached, err
	}
	if req.GetResumeTurn() {
		return e.resumeGuidedCodingQuestion(ctx, p, req)
	}
	e.mu.Lock()
	gate := e.quickCodingGates[req.GetRequestId()]
	e.mu.Unlock()
	if gate != nil {
		result := make(chan quickCodingResult, 1)
		select {
		case gate.calls <- quickCodingCall{ctx: ctx, p: p, guided: req, response: result}:
			select {
			case reply := <-result:
				return reply.response, reply.err
			case <-ctx.Done():
				return nil, ctx.Err()
			}
		case <-gate.done:
		case <-ctx.Done():
			return nil, ctx.Err()
		}
	}
	if cached, err := e.guidedCodingReceipt(p, req); cached != nil || err != nil {
		return cached, err
	}
	return nil, quickCodingChanged()
}

func guidedCodingCommand(req *sessionv1.AnswerCodingQuestionRequest) string {
	return guidedCodingAnswerPrefix + req.GetSessionId() + "/" + req.GetRequestId() + "/" + req.GetCommandId()
}

func guidedCodingResponse(req *sessionv1.AnswerCodingQuestionRequest) *sessionv1.RespondRuntimeRequestRequest {
	reply := &sessionv1.RespondRuntimeRequestRequest{CommandId: guidedCodingCommand(req), MachineId: req.GetMachineId(),
		SessionId: req.GetSessionId(), RequestId: req.GetRequestId(), Decline: req.GetDecline()}
	if len(req.GetAnswers()) != 0 {
		reply.Answers = make(map[string]*sessionv1.QuestionAnswer, len(req.GetAnswers()))
		for id, answer := range req.GetAnswers() {
			reply.Answers[id] = &sessionv1.QuestionAnswer{SelectedOptions: answer.GetSelectedOptions(), CustomText: answer.GetCustomText()}
		}
	}
	return reply
}

// ValidateGuidedCodingReceipt is also used at the Android boundary to make
// sure this result cannot stand in for another request or different answers.
func ValidateGuidedCodingReceipt(req *sessionv1.AnswerCodingQuestionRequest, response *sessionv1.RespondRuntimeRequestResponse) bool {
	sess, row := response.GetSession(), response.GetRequest()
	if response.GetQueuedOffline() || sess.GetOfflineQueued() || sess.GetMachineId() != req.GetMachineId() ||
		sess.GetSessionId() != req.GetSessionId() || row.GetSessionId() != req.GetSessionId() ||
		row.GetRunId() != req.GetRunId() || row.GetRequestId() != req.GetRequestId() ||
		row.GetStatus() != sessionv1.RuntimeRequestStatus_RUNTIME_REQUEST_STATUS_RESOLVED ||
		row.GetKind() != sessionv1.RuntimeRequestKind_RUNTIME_REQUEST_KIND_USER_INPUT ||
		row.GetResolvedBy().GetId() == "" || row.GetResolvedBy().GetKind() != sessionv1.ActorKind_ACTOR_KIND_OWNER ||
		len(row.GetResolvedAnswers()) != len(req.GetAnswers()) {
		return false
	}
	if req.GetResumeTurn() {
		if row.GetResponseMode() != sessionv1.ResponseMode_RESPONSE_MODE_RESUME_TURN || sess.GetActiveRunId() == "" ||
			sess.GetActiveRunId() == req.GetRunId() || sess.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_RUNNING ||
			sess.GetPendingRequestId() != "" || sess.GetQueueHeld() || sess.GetQueuedRunCount() != 0 {
			return false
		}
	} else if row.GetResponseMode() != sessionv1.ResponseMode_RESPONSE_MODE_LIVE_RPC {
		return false
	}
	if req.GetDecline() {
		return row.GetQuestionResolution() == sessionv1.QuestionResolution_QUESTION_RESOLUTION_DECLINED
	}
	if row.GetQuestionResolution() != sessionv1.QuestionResolution_QUESTION_RESOLUTION_ANSWERED {
		return false
	}
	for id, expected := range guidedCodingResponse(req).GetAnswers() {
		if !proto.Equal(row.GetResolvedAnswers()[id], expected) {
			return false
		}
	}
	return true
}

func (e *Engine) guidedCodingReceipt(p *Principal, req *sessionv1.AnswerCodingQuestionRequest) (*sessionv1.RespondRuntimeRequestResponse, error) {
	var receipt sessionv1.RespondRuntimeRequestResponse
	found, err := e.st.GetReceipt(guidedCodingCommand(req), guidedCodingAnswerMethod, &receipt)
	if err != nil || !found {
		return nil, err
	}
	if !ValidateGuidedCodingReceipt(req, &receipt) || receipt.GetRequest().GetResolvedBy().GetId() != p.Actor.GetId() {
		return nil, quickCodingChanged()
	}
	return &receipt, nil
}

func guidedQuestionIsCurrent(sess *sessionv1.Session, row *sessionv1.RuntimeRequest, run *sessionv1.Run,
	req *sessionv1.AnswerCodingQuestionRequest, now time.Time) bool {
	if sess.GetMachineId() != req.GetMachineId() || sess.GetSessionId() != req.GetSessionId() || sess.GetOfflineQueued() ||
		isHerConversation(sess) || sess.GetPendingRequestId() != req.GetRequestId() ||
		sess.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_WAITING_INPUT ||
		row.GetRequestId() != req.GetRequestId() || row.GetSessionId() != req.GetSessionId() || row.GetRunId() != req.GetRunId() ||
		row.GetKind() != sessionv1.RuntimeRequestKind_RUNTIME_REQUEST_KIND_USER_INPUT ||
		row.GetStatus() != sessionv1.RuntimeRequestStatus_RUNTIME_REQUEST_STATUS_PENDING ||
		run.GetRunId() != req.GetRunId() || run.GetSessionId() != req.GetSessionId() ||
		!quickQuestionUnexpired(row.GetExpiresAt(), now) {
		return false
	}
	question := sess.GetProgress().GetPendingQuestion()
	return question.GetQuestionId() == req.GetRequestId() && question.GetLocalAnswerAvailable() &&
		run.GetOrdinal() == question.GetTurn() && proto.Equal(question.GetExpiresAt(), row.GetExpiresAt()) &&
		proto.Equal(&sessionv1.UserInputPayload{Questions: question.GetItems()}, row.GetUserInput()) &&
		guidedChoicesMatch(row.GetUserInput().GetQuestions(), req)
}

func guidedQuestionIsLive(sess *sessionv1.Session, row *sessionv1.RuntimeRequest, run *sessionv1.Run,
	req *sessionv1.AnswerCodingQuestionRequest, now time.Time) bool {
	return !req.GetResumeTurn() && sess.GetActiveRunId() == req.GetRunId() &&
		row.GetResponseMode() == sessionv1.ResponseMode_RESPONSE_MODE_LIVE_RPC &&
		run.GetStatus() == sessionv1.RunStatus_RUN_STATUS_WAITING_REQUEST &&
		sess.GetProgress().GetPendingQuestion().GetScopedQuickAnswerAvailable() &&
		guidedQuestionIsCurrent(sess, row, run, req, now)
}

func guidedQuestionIsParked(sess *sessionv1.Session, row *sessionv1.RuntimeRequest, run *sessionv1.Run,
	req *sessionv1.AnswerCodingQuestionRequest, now time.Time) bool {
	return req.GetResumeTurn() && sess.GetActiveRunId() == "" &&
		!sess.GetQueueHeld() && sess.GetQueuedRunCount() == 0 &&
		row.GetResponseMode() == sessionv1.ResponseMode_RESPONSE_MODE_RESUME_TURN &&
		(run.GetStatus() == sessionv1.RunStatus_RUN_STATUS_COMPLETED ||
			run.GetStatus() == sessionv1.RunStatus_RUN_STATUS_INTERRUPTED) &&
		run.GetOrdinal() > 0 && run.GetOrdinal() == sess.GetProgress().GetTurnCount() &&
		guidedQuestionIsCurrent(sess, row, run, req, now)
}

func (e *Engine) resumeGuidedCodingQuestion(ctx context.Context, p *Principal,
	req *sessionv1.AnswerCodingQuestionRequest) (*sessionv1.RespondRuntimeRequestResponse, error) {
	// Lock and recheck before Dispatch resolves a provider, and verify again in
	// its SQLite transaction. Only the dispatch's immediate-start branch may
	// run with this scope; ordinary dispatch and legacy answers keep their behavior.
	action := &parkedCodingContinuation{
		method: guidedCodingAnswerMethod,
		findReceipt: func() (*sessionv1.RespondRuntimeRequestResponse, error) {
			return e.guidedCodingReceipt(p, req)
		},
		prepare: func(ctx context.Context, sess *sessionv1.Session, message *sessionv1.DispatchMessageRequest) error {
			return e.prepareGuidedCodingResume(ctx, sess, req, message)
		},
		settle: func(ctx context.Context, tx *store.Tx, sess *sessionv1.Session, selection *sessionv1.ModelSelection,
			effective identityv1.RuntimeMode, mode sessionv1.InteractionMode) (*sessionv1.RuntimeRequest, *sessionv1.TurnItem, error) {
			return e.settleGuidedCodingResume(ctx, tx, p, sess, req, selection, effective, mode)
		},
		changed: quickCodingChanged,
	}
	dispatch := &sessionv1.DispatchMessageRequest{
		CommandId: guidedCodingCommand(req), MachineId: req.GetMachineId(), SessionId: req.GetSessionId(),
		Intent: sessionv1.DispatchIntent_DISPATCH_INTENT_START,
	}
	_, err := e.dispatchMessage(ctx, p, dispatch, nil, action)
	if err != nil {
		return nil, err
	}
	return action.receipt, nil
}

func (e *Engine) prepareGuidedCodingResume(ctx context.Context, sess *sessionv1.Session, req *sessionv1.AnswerCodingQuestionRequest,
	dispatch *sessionv1.DispatchMessageRequest) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	run, _ := e.st.Run(req.GetRunId())
	rows, err := e.st.RuntimeRequests(req.GetSessionId())
	if err != nil {
		return err
	}
	var row *sessionv1.RuntimeRequest
	for _, candidate := range rows {
		if candidate.GetRequestId() == req.GetRequestId() {
			row = candidate
			break
		}
	}
	if !guidedQuestionIsParked(sess, row, run, req, time.Now()) {
		return quickCodingChanged()
	}
	dispatch.Text = guidedCodingResumePrompt(row, req)
	dispatch.QuestionTimeoutSeconds = run.QuestionTimeoutSeconds
	return nil
}

func guidedCodingResumePrompt(row *sessionv1.RuntimeRequest, req *sessionv1.AnswerCodingQuestionRequest) string {
	if req.GetDecline() {
		return declinedQuestionMessage
	}
	// Use the question's original order, a fixed text prefix (never a shell
	// shortcut) and only the exact plain answers verified against host options.
	var prompt strings.Builder
	prompt.WriteString("Answers to previous questions:")
	for _, item := range row.GetUserInput().GetQuestions() {
		answer := req.GetAnswers()[item.GetId()]
		if answer == nil {
			continue
		}
		prompt.WriteString("\n" + item.GetId() + ": ")
		if answer.GetCustomText() != "" {
			prompt.WriteString(answer.GetCustomText())
		} else {
			prompt.WriteString(strings.Join(answer.GetSelectedOptions(), ", "))
		}
	}
	return prompt.String()
}

func (e *Engine) settleGuidedCodingResume(ctx context.Context, tx *store.Tx, p *Principal, sess *sessionv1.Session,
	req *sessionv1.AnswerCodingQuestionRequest, selection *sessionv1.ModelSelection, effective identityv1.RuntimeMode, mode sessionv1.InteractionMode,
) (*sessionv1.RuntimeRequest, *sessionv1.TurnItem, error) {
	if err := ctx.Err(); err != nil {
		return nil, nil, err
	}
	row, _ := tx.GetRuntimeRequest(req.GetRequestId())
	run, _ := tx.GetRun(req.GetRunId())
	if !guidedQuestionIsParked(sess, row, run, req, time.Now()) || (e.cfg.IsPaused != nil && e.cfg.IsPaused()) ||
		!SelectionsEqual(run.GetModelSelection(), selection) || run.GetInteractionMode() != mode ||
		policy.Rank(effective) == 0 || policy.Rank(effective) > policy.Rank(run.GetRuntimeMode()) {
		return nil, nil, quickCodingChanged()
	}
	row.Status = sessionv1.RuntimeRequestStatus_RUNTIME_REQUEST_STATUS_RESOLVED
	row.ResolvedBy = proto.CloneOf(p.Actor)
	row.ResolvedAt = timestamppb.Now()
	if req.GetDecline() {
		row.QuestionResolution = sessionv1.QuestionResolution_QUESTION_RESOLUTION_DECLINED
	} else {
		row.QuestionResolution = sessionv1.QuestionResolution_QUESTION_RESOLUTION_ANSWERED
		row.ResolvedAnswers = guidedCodingResponse(req).GetAnswers()
	}
	item := &sessionv1.TurnItem{ItemId: "reqitm_" + row.GetRequestId(), SessionId: row.GetSessionId(), RunId: row.GetRunId(),
		Kind: sessionv1.TurnItemKind_TURN_ITEM_KIND_RUNTIME_REQUEST, Status: "completed", RequestId: row.GetRequestId()}
	return completeParkedCodingRequest(tx, sess, row, item)
}

func completeParkedCodingRequest(tx *store.Tx, sess *sessionv1.Session, row *sessionv1.RuntimeRequest, item *sessionv1.TurnItem,
) (*sessionv1.RuntimeRequest, *sessionv1.TurnItem, error) {
	if err := tx.PutRuntimeRequest(row); err != nil {
		return nil, nil, err
	}
	if err := tx.PutTurnItem(item); err != nil {
		return nil, nil, err
	}
	sess.PendingRequestId = ""
	sess.Progress.PendingQuestion = nil
	return row, item, nil
}

func guidedChoicesMatch(items []*sessionv1.QuestionItem, req *sessionv1.AnswerCodingQuestionRequest) bool {
	if len(items) == 0 || len(items) > maxGuidedCodingItems {
		return false
	}
	seen := make(map[string]bool, len(items))
	for _, item := range items {
		id := item.GetId()
		if item == nil || item.GetSecret() || !quickCodingText(id, 128) || seen[id] || len(item.GetOptions()) > 64 {
			return false
		}
		seen[id] = true
		answer := req.GetAnswers()[id]
		if answer == nil {
			if !req.GetDecline() && !item.GetOptional() {
				return false
			}
			continue
		}
		if answer.GetCustomText() != "" && !item.GetAllowOther() && len(item.GetOptions()) != 0 ||
			!item.GetMultiSelect() && len(answer.GetSelectedOptions()) > 1 {
			return false
		}
		for _, selected := range answer.GetSelectedOptions() {
			n := 0
			for _, choice := range item.GetOptions() {
				label := choice.GetLabel()
				if strings.TrimSpace(label) == "" {
					label = choice.GetId()
				}
				if selected == label {
					n++
				}
			}
			if n != 1 {
				return false
			}
		}
	}
	for id := range req.GetAnswers() {
		if !seen[id] {
			return false
		}
	}
	return true
}
