package machine

import (
	"context"
	"errors"

	"connectrpc.com/connect"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel"
)

func (s *messageRewindService) PreviewMessageRewindStop(ctx context.Context,
	request *sessionv1.PreviewMessageRewindStopRequest,
) (*sessionv1.MessageRewindStopReview, error) {
	target := request.GetTarget()
	if target == nil || target.GetMode() != "" || request.GetActiveRunId() == "" {
		return nil, invalidMessageRewindStop()
	}
	engine, principal, err := s.access(ctx, target)
	if err != nil {
		return nil, err
	}
	source := kernelMessageRewindTarget(target)
	review, err := engine.PrepareAndroidMessageRewindStop(ctx, principal, &source, request.GetActiveRunId())
	if err != nil {
		return nil, err
	}
	return messageRewindStopReview(review), nil
}

func (s *messageRewindService) RequestMessageRewindStop(ctx context.Context,
	request *sessionv1.RequestMessageRewindStopRequest,
) (*sessionv1.RequestMessageRewindStopResponse, error) {
	review := request.GetReview()
	target := review.GetTarget()
	if target == nil || target.GetMode() != "" || review.GetActiveRunId() == "" ||
		review.GetActiveRunOrdinal() == 0 || review.GetExpectedLastEventSeq() == 0 || request.GetCommandId() == "" {
		return nil, invalidMessageRewindStop()
	}
	engine, principal, err := s.access(ctx, target)
	if err != nil {
		return nil, err
	}
	receipt, err := engine.RequestAndroidMessageRewindStop(ctx, principal, &kernel.AndroidMessageRewindStopRequest{
		Review: kernel.AndroidMessageRewindStopReview{
			Target: kernelMessageRewindTarget(target), ActiveRunID: review.GetActiveRunId(),
			ActiveRunOrdinal: review.GetActiveRunOrdinal(), ExpectedLastEventSeq: review.GetExpectedLastEventSeq(),
		},
		CommandID: request.GetCommandId(),
	})
	if err != nil {
		return nil, err
	}
	return &sessionv1.RequestMessageRewindStopResponse{
		Review: messageRewindStopReview(&receipt.Review), StopRequested: receipt.StopRequested,
	}, nil
}

func invalidMessageRewindStop() error {
	return connect.NewError(connect.CodeInvalidArgument, errors.New("the exact reviewed message and active turn are required"))
}

func messageRewindStopReview(review *kernel.AndroidMessageRewindStopReview) *sessionv1.MessageRewindStopReview {
	return &sessionv1.MessageRewindStopReview{
		Target: &sessionv1.MessageRewindTarget{
			MachineId: review.Target.MachineID, SessionId: review.Target.SessionID, ItemId: review.Target.ItemID,
			RunId: review.Target.RunID, ItemSeq: review.Target.ItemSeq,
		},
		ActiveRunId: review.ActiveRunID, ActiveRunOrdinal: review.ActiveRunOrdinal, ExpectedLastEventSeq: review.ExpectedLastEventSeq,
	}
}
