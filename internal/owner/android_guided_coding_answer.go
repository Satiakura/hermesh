package owner

import (
	"context"
	"errors"

	"connectrpc.com/connect"

	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel"
)

// AnswerAndroidCodingQuestion uses the signed machine service directly, not
// the owner's legacy response handler and its durable offline outbox.
func (d *Device) AnswerAndroidCodingQuestion(ctx context.Context, owner, device string,
	req *sessionv1.AnswerCodingQuestionRequest) (*sessionv1.RespondRuntimeRequestResponse, error) {
	if !ValidAndroidQuickCodingReview(owner, device, req.GetMachineId(), req.GetSessionId(), req.GetRequestId()) ||
		!kernel.ValidGuidedCodingAnswer(req) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("the trusted device, exact question, and ordinary answers are required"))
	}
	_, machine, current, err := d.mobileActiveTurn(ctx, owner, device,
		req.GetMachineId(), req.GetSessionId(), req.GetRunId())
	if err != nil {
		return nil, err
	}
	reply, err := machine.ActiveTurn.AnswerCodingQuestion(ctx, req)
	if err != nil {
		return nil, err
	}
	if err := current(); err != nil {
		return nil, err
	}
	if !kernel.ValidateGuidedCodingReceipt(req, reply) {
		return nil, unconfirmedActiveTurn()
	}
	return reply, nil
}
