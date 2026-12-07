package owner

import (
	"context"
	"errors"

	"connectrpc.com/connect"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"google.golang.org/protobuf/proto"
)

func (d *Device) PreviewAndroidMessageRewindStop(ctx context.Context, ownerID, device string,
	request *sessionv1.PreviewMessageRewindStopRequest,
) (*sessionv1.MessageRewindStopReview, error) {
	target := request.GetTarget()
	if target == nil || target.GetMode() != "" || !mobileConversationID(request.GetActiveRunId(), 128) {
		return nil, invalidAndroidMessageRewindStop()
	}
	_, client, current, err := d.androidMessageRewindRoute(ctx, ownerID, device, target)
	if err != nil {
		return nil, err
	}
	review, err := client.PreviewMessageRewindStop(ctx, request)
	if err != nil {
		return nil, err
	}
	if err := current(); err != nil {
		return nil, err
	}
	if !proto.Equal(review.GetTarget(), target) || review.GetActiveRunId() != request.GetActiveRunId() ||
		review.GetActiveRunOrdinal() == 0 || review.GetExpectedLastEventSeq() == 0 {
		return nil, unconfirmedAndroidMessageRewindStop()
	}
	return review, nil
}

func (d *Device) RequestAndroidMessageRewindStop(ctx context.Context, ownerID, device string,
	request *sessionv1.RequestMessageRewindStopRequest,
) (*sessionv1.RequestMessageRewindStopResponse, error) {
	review := request.GetReview()
	target := review.GetTarget()
	if target == nil || target.GetMode() != "" || !mobileConversationID(review.GetActiveRunId(), 128) ||
		review.GetActiveRunOrdinal() == 0 || review.GetExpectedLastEventSeq() == 0 ||
		len(request.GetCommandId()) < 8 || !mobileConversationID(request.GetCommandId(), 64) {
		return nil, invalidAndroidMessageRewindStop()
	}
	_, client, current, err := d.androidMessageRewindRoute(ctx, ownerID, device, target)
	if err != nil {
		return nil, err
	}
	receipt, err := client.RequestMessageRewindStop(ctx, request)
	if err != nil {
		return nil, err
	}
	if err := current(); err != nil {
		return nil, err
	}
	if !receipt.GetStopRequested() || !proto.Equal(receipt.GetReview(), review) {
		return nil, unconfirmedAndroidMessageRewindStop()
	}
	return receipt, nil
}

func invalidAndroidMessageRewindStop() error {
	return connect.NewError(connect.CodeInvalidArgument, errors.New("the exact reviewed message and active turn are required"))
}

func unconfirmedAndroidMessageRewindStop() error {
	return connect.NewError(connect.CodeUnavailable, errors.New("the machine did not confirm the selected active turn"))
}
