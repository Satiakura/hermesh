package owner

import (
	"context"
	"errors"
	"strings"
	"unicode"
	"unicode/utf8"

	"connectrpc.com/connect"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
)

func ValidAndroidQuickCodingAnswer(req *sessionv1.AnswerQuickCodingQuestionRequest) bool {
	target := req.GetTarget()
	return screenID(target.GetMachineId(), 'm') && mobileConversationID(target.GetSessionId(), 128) &&
		mobileConversationID(target.GetRunId(), 128) && mobileConversationID(target.GetRequestId(), 128) &&
		validQuickCodingChoice(target.GetItemId(), 128) && validQuickCodingChoice(req.GetOptionLabel(), 512)
}

func validQuickCodingChoice(value string, limit int) bool {
	return len(value) <= limit && strings.TrimSpace(value) != "" && utf8.ValidString(value) &&
		!strings.ContainsFunc(value, func(r rune) bool {
			return unicode.IsControl(r) || unicode.Is(unicode.Cf, r) || unicode.Is(unicode.Zl, r) || unicode.Is(unicode.Zp, r)
		})
}

// AnswerAndroidQuickCodingQuestion uses a single exact live machine. Unlike a
// general session response this may not fall back to the owner's outbox.
func (d *Device) AnswerAndroidQuickCodingQuestion(ctx context.Context, owner, device string,
	req *sessionv1.AnswerQuickCodingQuestionRequest) (*sessionv1.RespondRuntimeRequestResponse, error) {
	if !ValidAndroidQuickCodingAnswer(req) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("the exact coding question and one listed option are required"))
	}
	target := req.GetTarget()
	_, machine, current, err := d.mobileActiveTurn(ctx, owner, device, target.GetMachineId(), target.GetSessionId(), target.GetRunId())
	if err != nil {
		return nil, err
	}
	reply, err := machine.ActiveTurn.AnswerQuickCodingQuestion(ctx, req)
	if err != nil {
		return nil, err
	}
	if err := current(); err != nil {
		return nil, err
	}
	q, session := reply.GetRequest(), reply.GetSession()
	answer := q.GetResolvedAnswers()[target.GetItemId()]
	selected := answer.GetSelectedOptions()
	if session.GetMachineId() != target.GetMachineId() || session.GetSessionId() != target.GetSessionId() ||
		session.GetOfflineQueued() || reply.GetQueuedOffline() ||
		q.GetSessionId() != target.GetSessionId() || q.GetRunId() != target.GetRunId() ||
		q.GetRequestId() != target.GetRequestId() || q.GetKind() != sessionv1.RuntimeRequestKind_RUNTIME_REQUEST_KIND_USER_INPUT ||
		q.GetStatus() != sessionv1.RuntimeRequestStatus_RUNTIME_REQUEST_STATUS_RESOLVED ||
		q.GetQuestionResolution() != sessionv1.QuestionResolution_QUESTION_RESOLUTION_ANSWERED ||
		len(q.GetResolvedAnswers()) != 1 || len(selected) != 1 || selected[0] != req.GetOptionLabel() ||
		answer.GetCustomText() != "" || len(answer.GetAttachments()) != 0 {
		return nil, unconfirmedActiveTurn()
	}
	// Watch remains authoritative; the idempotent receipt may predate newer
	// session state and must not overwrite it.
	return reply, nil
}
