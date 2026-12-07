package kernel

import (
	"context"
	"errors"
	"regexp"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"

	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
)

const QuickCodingAnswerAbility = "session_quick_coding_answer"
const quickCodingAnswerMethod = "AnswerQuickCodingQuestion"
const quickCodingAnswerPrefix = "android-quick-coding-answer/"

var quickCodingToken = regexp.MustCompile(`^[A-Za-z0-9_-]{1,128}$`)

type quickCodingGate struct {
	calls chan quickCodingCall
	done  chan struct{}
}

type quickCodingCall struct {
	ctx      context.Context
	p        *Principal
	request  *sessionv1.AnswerQuickCodingQuestionRequest
	guided   *sessionv1.AnswerCodingQuestionRequest
	response chan quickCodingResult
}

type quickCodingResult struct {
	response *sessionv1.RespondRuntimeRequestResponse
	err      error
}

func (e *Engine) AnswerQuickCodingQuestion(ctx context.Context, p *Principal, req *sessionv1.AnswerQuickCodingQuestionRequest) (*sessionv1.RespondRuntimeRequestResponse, error) {
	if p == nil || p.Actor.GetId() == "" {
		return nil, connect.NewError(connect.CodeUnauthenticated, errors.New("a trusted owner is required"))
	}
	if p.Actor.GetKind() != sessionv1.ActorKind_ACTOR_KIND_OWNER {
		return nil, connect.NewError(connect.CodePermissionDenied, errors.New("only a trusted owner can answer here"))
	}
	t := req.GetTarget()
	if !quickCodingToken.MatchString(t.GetMachineId()) || !quickCodingToken.MatchString(t.GetSessionId()) ||
		!quickCodingToken.MatchString(t.GetRunId()) || !quickCodingToken.MatchString(t.GetRequestId()) ||
		!quickCodingText(t.GetItemId(), 128) || !quickCodingText(req.GetOptionLabel(), 512) ||
		len(req.ProtoReflect().GetUnknown()) != 0 || len(t.ProtoReflect().GetUnknown()) != 0 {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("an exact question and one displayed option are required"))
	}
	if t.GetMachineId() != e.currentMachineID() {
		return nil, connect.NewError(connect.CodeNotFound, errors.New("the selected session is not on this machine"))
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if cached, err := e.quickCodingReceipt(p, req); cached != nil || err != nil {
		return cached, err
	}

	e.mu.Lock()
	gate := e.quickCodingGates[t.GetRequestId()]
	e.mu.Unlock()
	if gate != nil {
		result := make(chan quickCodingResult, 1)
		select {
		case gate.calls <- quickCodingCall{ctx: ctx, p: p, request: req, response: result}:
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
	// The live gate may have finished after the first lookup.
	if cached, err := e.quickCodingReceipt(p, req); cached != nil || err != nil {
		return cached, err
	}
	return nil, quickCodingChanged()
}

func quickCodingText(text string, max int) bool {
	return len(text) <= max && utf8.ValidString(text) && strings.TrimSpace(text) != "" &&
		!strings.ContainsFunc(text, func(r rune) bool {
			return unicode.IsControl(r) || unicode.Is(unicode.Cf, r) ||
				unicode.Is(unicode.Zl, r) || unicode.Is(unicode.Zp, r)
		})
}

func quickCodingChanged() error {
	return connect.NewError(connect.CodeFailedPrecondition, errors.New("the coding question or its available choices changed"))
}

func quickCodingCommand(t *sessionv1.QuickCodingQuestionTarget) string {
	return quickCodingAnswerPrefix + t.GetSessionId() + "/" + t.GetRequestId()
}

func (e *Engine) quickCodingReceipt(p *Principal, request *sessionv1.AnswerQuickCodingQuestionRequest) (*sessionv1.RespondRuntimeRequestResponse, error) {
	t := request.GetTarget()
	var receipt sessionv1.RespondRuntimeRequestResponse
	found, err := e.st.GetReceipt(quickCodingCommand(t), quickCodingAnswerMethod, &receipt)
	if err != nil || !found {
		return nil, err
	}
	r := receipt.GetRequest()
	answer := r.GetResolvedAnswers()[t.GetItemId()]
	selected := answer.GetSelectedOptions()
	if receipt.GetSession().GetMachineId() != t.GetMachineId() || receipt.GetSession().GetSessionId() != t.GetSessionId() ||
		r.GetRequestId() != t.GetRequestId() || r.GetRunId() != t.GetRunId() || r.GetSessionId() != t.GetSessionId() ||
		r.GetStatus() != sessionv1.RuntimeRequestStatus_RUNTIME_REQUEST_STATUS_RESOLVED ||
		r.GetKind() != sessionv1.RuntimeRequestKind_RUNTIME_REQUEST_KIND_USER_INPUT ||
		r.GetQuestionResolution() != sessionv1.QuestionResolution_QUESTION_RESOLUTION_ANSWERED ||
		r.GetResolvedBy().GetKind() != p.Actor.GetKind() || r.GetResolvedBy().GetId() != p.Actor.GetId() ||
		len(r.GetResolvedAnswers()) != 1 || len(selected) != 1 || selected[0] != request.GetOptionLabel() {
		return nil, quickCodingChanged()
	}
	return &receipt, nil
}

func quickCodingAnswerLive(sess *sessionv1.Session, request *sessionv1.RuntimeRequest, run *sessionv1.Run,
	review *sessionv1.AnswerQuickCodingQuestionRequest, now time.Time,
) bool {
	t := review.GetTarget()
	question := sess.GetProgress().GetPendingQuestion()
	if sess.GetMachineId() != t.GetMachineId() || sess.GetSessionId() != t.GetSessionId() || isHerConversation(sess) ||
		sess.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_WAITING_INPUT ||
		sess.GetActiveRunId() != t.GetRunId() || sess.GetPendingRequestId() != t.GetRequestId() ||
		!question.GetScopedQuickAnswerAvailable() || question.GetQuestionId() != t.GetRequestId() ||
		request.GetRequestId() != t.GetRequestId() || request.GetRunId() != t.GetRunId() || request.GetSessionId() != t.GetSessionId() ||
		request.GetStatus() != sessionv1.RuntimeRequestStatus_RUNTIME_REQUEST_STATUS_PENDING ||
		request.GetKind() != sessionv1.RuntimeRequestKind_RUNTIME_REQUEST_KIND_USER_INPUT ||
		request.GetResponseMode() != sessionv1.ResponseMode_RESPONSE_MODE_LIVE_RPC ||
		run.GetRunId() != t.GetRunId() || run.GetSessionId() != t.GetSessionId() ||
		run.GetStatus() != sessionv1.RunStatus_RUN_STATUS_WAITING_REQUEST || run.GetOrdinal() != question.GetTurn() ||
		!quickQuestionUnexpired(request.GetExpiresAt(), now) || !proto.Equal(question.GetExpiresAt(), request.GetExpiresAt()) {
		return false
	}
	items := request.GetUserInput().GetQuestions()
	return proto.Equal(&sessionv1.UserInputPayload{Questions: question.GetItems()}, request.GetUserInput()) &&
		quickCodingChoice(items, t.GetItemId(), review.GetOptionLabel())
}

func quickQuestionUnexpired(expiry *timestamppb.Timestamp, now time.Time) bool {
	return expiry == nil || expiry.IsValid() && now.Before(expiry.AsTime())
}

// QuickCodingNoticeChoice follows the notification UI's narrower shape: the
// first item is a nonsecret single choice and all later items are optional.
// The original question must satisfy this before any push-size truncation.
func QuickCodingNoticeChoice(q *sessionv1.Question, now time.Time) *sessionv1.QuestionItem {
	if !q.GetScopedQuickAnswerAvailable() || !q.GetLocalAnswerAvailable() ||
		!quickCodingToken.MatchString(q.GetQuestionId()) || !quickQuestionUnexpired(q.GetExpiresAt(), now) {
		return nil
	}
	items := q.GetItems()
	if len(items) == 0 || len(items) > 80 {
		return nil
	}
	item := items[0]
	if item == nil || item.GetSecret() || item.GetMultiSelect() || len(items) > 1 && item.GetOptional() || !quickCodingText(item.GetId(), 128) ||
		len(item.GetOptions()) == 0 || len(item.GetOptions()) > 8 {
		return nil
	}
	ids := map[string]bool{item.GetId(): true}
	for _, other := range items[1:] {
		if other == nil || !other.GetOptional() || !quickCodingText(other.GetId(), 128) || ids[other.GetId()] {
			return nil
		}
		ids[other.GetId()] = true
	}
	labels := map[string]bool{}
	for _, option := range item.GetOptions() {
		label := option.GetLabel()
		if !quickCodingText(label, 512) || labels[label] {
			return nil
		}
		labels[label] = true
	}
	return item
}

// QuickCodingNoticeReview checks a fresh (untrimmed) projection against the
// exact live request and waiting run using the same shape as the answer gate.
func QuickCodingNoticeReview(sess *sessionv1.Session, request *sessionv1.RuntimeRequest, run *sessionv1.Run, now time.Time) *sessionv1.QuestionItem {
	q := sess.GetProgress().GetPendingQuestion()
	item := QuickCodingNoticeChoice(q, now)
	if item == nil || sess.GetOfflineQueued() ||
		!quickCodingToken.MatchString(sess.GetMachineId()) || !quickCodingToken.MatchString(sess.GetSessionId()) ||
		!quickCodingToken.MatchString(sess.GetActiveRunId()) {
		return nil
	}
	review := &sessionv1.AnswerQuickCodingQuestionRequest{
		Target: &sessionv1.QuickCodingQuestionTarget{
			MachineId: sess.GetMachineId(), SessionId: sess.GetSessionId(), RunId: sess.GetActiveRunId(),
			RequestId: q.GetQuestionId(), ItemId: item.GetId(),
		},
		OptionLabel: item.GetOptions()[0].GetLabel(),
	}
	if !quickCodingAnswerLive(sess, request, run, review, now) {
		return nil
	}
	return item
}

func quickCodingChoice(items []*sessionv1.QuestionItem, id, label string) bool {
	// As on iPhone, a sole optional item is eligible; for multiple items,
	// exactly one must be required. No other required answer is synthesized.
	var choice *sessionv1.QuestionItem
	var exactID int
	for _, item := range items {
		if item == nil {
			return false
		}
		if item.GetId() == id {
			exactID++
		}
		if len(items) == 1 || !item.GetOptional() {
			if choice != nil {
				return false
			}
			choice = item
		}
	}
	if exactID != 1 || choice.GetId() != id || choice.GetMultiSelect() || choice.GetSecret() {
		return false
	}
	matches := 0
	for _, option := range choice.GetOptions() {
		if option.GetLabel() == label {
			matches++
		}
	}
	return matches == 1
}
