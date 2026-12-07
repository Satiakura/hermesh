package owner

import (
	"context"
	"errors"

	"connectrpc.com/connect"
	"github.com/hermeshai/hermesh/pkg/identity"
)

// MobileHasComputer asks the authenticated relay. An empty cache or a warm
// replica which hasn't heard from the relay cannot prove there are no machines.
func (d *Device) MobileHasComputer(ctx context.Context, owner, device string) (bool, error) {
	if !screenID(owner, 'o') || len(device) != 52 {
		return false, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid workspace"))
	}
	o := d.owner()
	current := func() bool {
		if o == nil || ctx.Err() != nil || d.owner() != o {
			return false
		}
		o.mu.Lock()
		defer o.mu.Unlock()
		return o.ownerID == owner && o.rootPub != nil && identity.KeyID(o.rootPub) == device &&
			!o.signedOut && !o.removed && !o.wiping && o.leavingPhase == ""
	}
	changed := connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted workspace changed"))
	if !current() {
		return false, changed
	}
	machines, err := o.ListMachines(ctx)
	if !current() {
		return false, changed
	}
	if err != nil {
		return false, connect.NewError(connect.CodeUnavailable, errors.New("the relay did not confirm the workspace inventory"))
	}
	return len(machines) != 0 || o.Status().GetLocalMachineId() != "", nil
}
