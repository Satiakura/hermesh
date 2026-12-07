package owner

import (
	"context"
	"errors"

	"connectrpc.com/connect"

	"github.com/hermeshai/hermesh/internal/screen"
)

// ViewScreen is the in-process, read-only equivalent of consuming an
// OpenScreenTicket. It never creates a listener or accepts viewer input.
func (d *Device) ViewScreen(ctx context.Context, expectedOwner, machineID string,
	keyframes <-chan struct{}, send func(screen.Kind, []byte)) error {
	return d.MobileScreen(ctx, expectedOwner, machineID, keyframes, nil, send)
}

// MobileScreen consumes the same physical-presence authorization as
// OpenScreenTicket. An interactive mailbox has to be explicitly provided;
// the read-only path has no input to consume.
func (d *Device) MobileScreen(ctx context.Context, expectedOwner, machineID string,
	keyframes <-chan struct{}, controls *ScreenControls, send func(screen.Kind, []byte)) error {
	if !screenID(expectedOwner, 'o') || !screenID(machineID, 'm') {
		return connect.NewError(connect.CodeInvalidArgument, errors.New("invalid workspace or machine"))
	}
	o := d.owner()
	if !d.screenOwnerActive(o, expectedOwner) {
		return connect.NewError(connect.CodeFailedPrecondition, errors.New("this device is not signed in to the selected trusted workspace"))
	}
	if err := o.screenViewTarget(machineID, true, controls != nil); err != nil {
		return err
	}
	if err := o.authorizeScreen(ctx, expectedOwner, machineID); err != nil {
		return err
	}
	if !d.screenOwnerActive(o, expectedOwner) {
		return connect.NewError(connect.CodeFailedPrecondition, errors.New("the workspace changed"))
	}
	if err := o.screenViewTarget(machineID, true, controls != nil); err != nil {
		return err
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	active := func() bool {
		if ctx.Err() != nil {
			return false
		}
		ok := d.screenOwnerActive(o, expectedOwner)
		if !ok {
			cancel()
		}
		return ok
	}
	name := "Hermesh for Android (view only)"
	if controls != nil {
		name = "Hermesh for Android"
		defer controls.connection(false)
	}
	d.runScreen(ctx, o, machineID, name, true, active, controls, func(kind screen.Kind, data []byte) {
		if active() {
			send(kind, data)
		}
	}, nil, keyframes)
	return nil
}

func (d *Device) screenOwnerActive(o *Owner, expected string) bool {
	if o == nil || d.owner() != o {
		return false
	}
	o.mu.Lock()
	defer o.mu.Unlock()
	return o.ownerID == expected && o.rootPub != nil && !o.removed && !o.signedOut && o.leavingPhase == ""
}

func screenID(id string, prefix byte) bool {
	if len(id) != 26 || id[0] != prefix || id[1] != '_' {
		return false
	}
	for _, c := range id[2:] {
		if !('a' <= c && c <= 'z' || '2' <= c && c <= '7') {
			return false
		}
	}
	return true
}

func (o *Owner) screenViewTarget(machineID string, opening, interactive bool) error {
	known, online, allowed, occupied, blocked, canControl := false, false, false, false, false, false
	o.rep.feeds(func(feeds map[string]*feed) {
		if f := feeds[machineID]; f != nil && !f.local {
			known, online = true, f.online
			s := f.status.GetScreen()
			allowed = s.GetAvailable() && !s.GetOff()
			occupied = s.GetViewer() != ""
			blocked = s.GetError() != ""
			canControl = s.GetCanControl()
		}
	})
	switch {
	case !known:
		return connect.NewError(connect.CodeNotFound, errors.New("the machine is not in the current workspace"))
	case !online:
		return connect.NewError(connect.CodeUnavailable, errors.New("the machine is offline"))
	case !allowed:
		return connect.NewError(connect.CodeFailedPrecondition, errors.New("remote desktop is not available on this machine"))
	case blocked:
		return connect.NewError(connect.CodePermissionDenied, errors.New("the machine reports that its desktop cannot be viewed"))
	case interactive && !canControl:
		return connect.NewError(connect.CodePermissionDenied, errors.New("the machine does not allow remote input"))
	case opening && occupied:
		return connect.NewError(connect.CodeFailedPrecondition, errors.New("the machine already has a remote desktop viewer"))
	default:
		return nil
	}
}
