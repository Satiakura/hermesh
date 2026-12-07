package owner

import (
	"context"
	"encoding/json"
	"errors"
	"unicode/utf8"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/internal/herhost"
)

type MobileHerPermissionStatus struct {
	Bot          string `json:"bot"`
	Session      string `json:"session"`
	Mode         string `json:"mode"`
	PreviousMode string `json:"previousMode,omitempty"`
}

func (d *Device) ReadMobileHerPermissionMode(ctx, lease context.Context, target MobileHerReviewTarget) (*MobileHerPermissionStatus, error) {
	return d.mobileHerPermissionMode(ctx, lease, target, "")
}

// RestoreMobileHerPermissionMode requires the attached host to compare the
// reviewed state and switch to manual in one operation. It can only reduce
// permissions and never queues a change.
func (d *Device) RestoreMobileHerPermissionMode(ctx, lease context.Context, target MobileHerReviewTarget, expected string) (*MobileHerPermissionStatus, error) {
	if !herhost.ValidHerPermissionMode(expected) || expected == "manual" {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid permission mode review"))
	}
	return d.mobileHerPermissionMode(ctx, lease, target, expected)
}

func (d *Device) mobileHerPermissionMode(ctx, lease context.Context, target MobileHerReviewTarget, expected string) (*MobileHerPermissionStatus, error) {
	scope, active, err := d.boundMobileHerReview(ctx, lease, target)
	if err != nil {
		return nil, err
	}
	changed := connect.NewError(connect.CodeFailedPrecondition, errors.New("the attached Her conversation or permission mode changed"))
	callCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	defer context.AfterFunc(scope.ctx, cancel)()
	call := func(method, previous string) (state herhost.HerPermissionModeState, err error) {
		if !active() {
			return state, changed
		}
		params, _ := json.Marshal(herhost.HerPermissionModeRequest{BotID: target.Bot, SessionID: target.Session, ExpectedMode: previous})
		reply, err := scope.host.HerCall(callCtx, &herv1.CallRequest{ConnectionId: scope.connection.id,
			Request: &herv1.Request{Method: method, Params: params}})
		if !active() {
			return state, changed
		}
		if err != nil {
			return state, connect.NewError(connect.CodeOf(err), errors.New("could not verify the Her permission mode"))
		}
		response := reply.GetResponse()
		if response.GetError().GetCode() == -32601 {
			return state, connect.NewError(connect.CodeUnimplemented, errors.New("this Her version does not support reviewed permission mode changes"))
		}
		raw := response.GetResult()
		if response.GetError() != nil || len(raw) > 1024 || !utf8.Valid(raw) ||
			json.Unmarshal(raw, &state) != nil || !state.Matches(target.Session, previous) {
			return state, changed
		}
		return state, nil
	}
	if expected != "" {
		if _, err := call(herhost.HerPermissionModeAskMethod, expected); err != nil {
			return nil, err
		}
	}
	current, err := call(herhost.HerPermissionModeReadMethod, "")
	if err != nil {
		return nil, err
	}
	if expected != "" && current.Mode != "manual" {
		return nil, changed
	}
	return &MobileHerPermissionStatus{Bot: target.Bot, Session: target.Session, Mode: current.Mode, PreviousMode: expected}, nil
}
