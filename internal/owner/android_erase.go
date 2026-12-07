package owner

import (
	"context"
	"errors"
	"net/url"
	"strings"

	"connectrpc.com/connect"

	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	relayv1 "github.com/hermeshai/hermesh/gen/go/hermesh/relay/v1"
	"github.com/hermeshai/hermesh/pkg/identity"
)

// ScopedErase is constructed for the currently selected trusted
// device. All stages use that same profile pointer; no later lookup can
// accidentally apply the request to a different workspace.
type ScopedErase struct {
	device *Device
	owner  *Owner
	id     string
	scope  eraseScope
}

type eraseScope struct{ owner, device string }

func (d *Device) EraseForDevice(owner, device string) (*ScopedErase, error) {
	d.mu.Lock()
	id, o := d.current, d.profiles[d.current]
	d.mu.Unlock()
	scope := eraseScope{owner, device}
	if owner == "" || device == "" || o == nil || !o.matchesEraseScope(scope) {
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted workspace changed"))
	}
	return &ScopedErase{device: d, owner: o, id: id, scope: scope}, nil
}

// Status returns either a read-only preview or an already acknowledged
// erase. Submitting and finishing are separate operations.
func (e *ScopedErase) Status(ctx context.Context, id string) (*localv1.EraseStatusResponse, string, string, error) {
	o := e.owner
	changed := connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted workspace changed"))
	if id == "" {
		o.mu.Lock()
		if run := o.erasing; run != nil && !run.finishAt.IsZero() {
			id = run.id
		}
		o.mu.Unlock()
	}
	if id != "" {
		res, err := o.EraseStatus(ctx, id)
		if err == nil && !o.matchesEraseScope(e.scope) {
			return nil, "", "", changed
		}
		return res, "", id, err
	}
	text, account, err := o.eraseConfirmation(ctx)
	if err != nil {
		return nil, "", "", err
	}
	run, err := o.eraseItems(ctx)
	if err != nil {
		return nil, "", "", err
	}
	if !o.matchesEraseScope(e.scope) {
		return nil, "", "", changed
	}
	return &localv1.EraseStatusResponse{Items: run.items, Account: account}, text, "", nil
}

func (e *ScopedErase) Submit(ctx context.Context, confirmation string) (string, error) {
	return e.owner.eraseEverything(context.WithValue(ctx, eraseScope{}, e.scope), &confirmation)
}

func (e *ScopedErase) Finish(ctx context.Context, eraseID string) error {
	if eraseID == "" {
		return connect.NewError(connect.CodeInvalidArgument, errors.New("the acknowledged reset id is required"))
	}
	if !e.owner.matchesEraseScope(e.scope) {
		return connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted workspace changed"))
	}
	return e.device.finishErase(ctx, e.id, e.owner, eraseID)
}

func (o *Owner) matchesEraseScope(scope eraseScope) bool {
	o.mu.Lock()
	defer o.mu.Unlock()
	return o.matchesEraseScopeLocked(scope)
}

func (o *Owner) matchesEraseScopeLocked(scope eraseScope) bool {
	return o.ownerID == scope.owner && o.rootPub != nil && identity.KeyID(o.rootPub) == scope.device &&
		!o.signedOut && !o.wiping && o.leavingPhase == ""
}

func eraseTextMatches(expected, entered string) bool {
	return expected != "" && strings.EqualFold(expected, strings.TrimSpace(entered))
}

func (o *Owner) eraseConfirmation(ctx context.Context) (text, account string, err error) {
	o.mu.Lock()
	id, relay, ready := o.ownerID, o.relayURL, !o.signedOut && !o.removed && o.leavingPhase == ""
	o.mu.Unlock()
	if id == "" || !ready {
		return "", "", connect.NewError(connect.CodeFailedPrecondition, errors.New("this workspace cannot start a reset"))
	}
	info, err := o.publicClient(relay).GetInfo(ctx, &relayv1.GetInfoRequest{OwnerId: id})
	if err != nil {
		return "", "", err
	}
	if info.GetOwnerId() != id {
		return "", "", connect.NewError(connect.CodeFailedPrecondition, errors.New("the relay no longer serves this workspace"))
	}
	if info.GetHosted() {
		ctl, _, err := o.control(ctx)
		if err != nil {
			return "", "", err
		}
		got, err := ctl.GetAccount(ctx, &relayv1.GetAccountRequest{})
		if err != nil {
			return "", "", err
		}
		if got.GetAccount() == "" {
			return "", "", connect.NewError(connect.CodeFailedPrecondition, errors.New("the account confirmation is unavailable"))
		}
		return got.Account, got.Account, nil
	}
	address, err := url.Parse(relay)
	if err != nil || address.Host == "" || address.User != nil {
		return "", "", connect.NewError(connect.CodeFailedPrecondition, errors.New("the configured relay address is unavailable"))
	}
	return address.Host, "", nil
}
