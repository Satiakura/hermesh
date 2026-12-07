package owner

import (
	"context"
	"errors"

	"connectrpc.com/connect"

	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel"
	"github.com/hermeshai/hermesh/pkg/identity"
)

// ApproveAndroidCodingPlan calls only the exact, signed machine's guarded
// method. It never calls a generic request responder or enqueues an approval.
func (d *Device) ApproveAndroidCodingPlan(ctx context.Context, owner, device string,
	req *sessionv1.ApproveCodingPlanRequest) (*sessionv1.RespondRuntimeRequestResponse, error) {
	if !ValidAndroidQuickCodingReview(owner, device, req.GetMachineId(), req.GetSessionId(), req.GetRequestId()) ||
		!kernel.ValidParkedPlanApproval(req) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("the trusted owner and exact reviewed coding plan are required"))
	}
	o, machine, current, err := d.mobileActiveTurn(ctx, owner, device,
		req.GetMachineId(), req.GetSessionId(), req.GetRunId())
	if err != nil {
		return nil, err
	}
	// Local profile scope names the root signer; the machine attributes
	// the action to the separate day-to-day key in the owner-device cert.
	o.mu.Lock()
	signer := o.device
	o.mu.Unlock()
	if signer == nil {
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted device changed"))
	}
	reply, err := machine.ActiveTurn.ApproveCodingPlan(ctx, req)
	if err != nil {
		return nil, err
	}
	if err := current(); err != nil {
		return nil, err
	}
	if !kernel.ValidateParkedPlanApprovalReceipt(req, reply) ||
		reply.GetRequest().GetResolvedBy().GetId() != identity.KeyID(signer.Public()) {
		return nil, unconfirmedActiveTurn()
	}
	return reply, nil
}
