package owner

import (
	"context"
	"encoding/json"
	"errors"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/internal/herhost"
	"github.com/hermeshai/hermesh/pkg/identity"
)

type MobileHerMemoryPageTarget struct {
	Owner, Device, Machine, Bot, Session, Connection, Name string
}

func (d *Device) ReadMobileHerMemoryPage(ctx context.Context, target MobileHerMemoryPageTarget) ([]byte, error) {
	if !screenID(target.Owner, 'o') || !screenID(target.Machine, 'm') || len(target.Device) != 52 ||
		target.Bot == "" || len(target.Bot) > 64 || !validHerManualID(target.Connection) ||
		!validHerManualID(target.Session) || !herhost.ValidMemoryPageName(target.Name) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid memory page"))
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
		return nil, changed
	}
	h, err := o.herOn(ctx, target.Machine)
	if err != nil {
		return nil, err
	}
	if !active() {
		return nil, changed
	}
	params, _ := json.Marshal(herhost.MemoryPageRequest{BotID: target.Bot, SessionID: target.Session, Name: target.Name})
	response, err := h.HerCall(ctx, &herv1.CallRequest{
		ConnectionId: target.Connection,
		Request:      &herv1.Request{Method: herhost.MemoryPageReadMethod, Params: params},
	})
	if err != nil {
		return nil, err
	}
	if !active() {
		return nil, changed
	}
	res := response.GetResponse()
	var page struct {
		Name string  `json:"name"`
		Text *string `json:"text"`
	}
	if res.GetError().GetCode() == -32601 {
		return nil, connect.NewError(connect.CodeUnimplemented, errors.New("safe memory preview unavailable"))
	}
	if res == nil || res.GetError() != nil || len(res.GetResult()) > herhost.MemoryPageLimit*6+2048 ||
		json.Unmarshal(res.GetResult(), &page) != nil || page.Name != target.Name || page.Text == nil ||
		len(*page.Text) > herhost.MemoryPageLimit {
		return nil, connect.NewError(connect.CodeUnavailable, errors.New("the saved memory page could not be read"))
	}
	return json.Marshal(page)
}
