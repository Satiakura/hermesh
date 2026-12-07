package owner

import (
	"context"
	"encoding/json"
	"errors"
	"strings"
	"unicode"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/pkg/identity"
)

type MobileHerManualTarget struct {
	Owner, Device, Machine, Connection, Session, Locale string
}

// RestoreMobileHerApprovalPrompts only lowers the permission mode on the
// existing attached session; it never creates a connection or queues an op.
func (d *Device) RestoreMobileHerApprovalPrompts(ctx context.Context, target MobileHerManualTarget) error {
	if !screenID(target.Owner, 'o') || !screenID(target.Machine, 'm') ||
		!validHerManualID(target.Connection) || !validHerManualID(target.Session) || len(target.Locale) > 64 {
		return connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her conversation"))
	}
	o := d.owner()
	active := func() bool {
		if ctx.Err() != nil || o == nil || d.owner() != o {
			return false
		}
		o.mu.Lock()
		defer o.mu.Unlock()
		return o.ownerID == target.Owner && o.rootPub != nil && identity.KeyID(o.rootPub) == target.Device &&
			!o.signedOut && !o.removed && !o.wiping && o.leavingPhase == ""
	}
	changed := connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted workspace changed"))
	if !active() {
		return changed
	}
	h, err := o.herOn(ctx, target.Machine)
	if err != nil {
		return err
	}
	if !active() {
		return changed
	}
	params, _ := json.Marshal(map[string]any{
		"session_id": target.Session,
		"op":         map[string]string{"type": "set_permission_mode", "mode": "manual"},
	})
	res, err := h.HerCall(ctx, &herv1.CallRequest{
		ConnectionId: target.Connection, Locale: target.Locale,
		Request: &herv1.Request{Method: "session/op", Params: params},
	})
	if err != nil {
		return err
	}
	if !active() {
		return changed
	}
	if res.GetResponse() == nil {
		return connect.NewError(connect.CodeUnavailable, errors.New("no Her response"))
	}
	_, err = herResult(res.GetResponse())
	return err
}

func validHerManualID(id string) bool {
	return id != "" && len(id) <= 256 && !strings.ContainsFunc(id, func(c rune) bool {
		return unicode.IsControl(c) || unicode.IsSpace(c)
	})
}
