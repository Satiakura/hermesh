package owner

import (
	"context"
	"encoding/json"
	"errors"
	"regexp"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/pkg/identity"
)

type MobileHerNotificationsTarget struct {
	Owner, Device, Machine, Bot, Connection, Locale string
	Muted                                           *bool
}

type mobileHerNotificationsResult struct {
	BotID string `json:"botId"`
	Muted bool   `json:"muted"`
}

var mobileNotificationBotID = regexp.MustCompile(`^[A-Za-z0-9_-]{1,64}$`)

// SetMobileHerNotifications sends only the notification preference of the
// selected assistant on its existing subscription. It does not queue writes.
func (d *Device) SetMobileHerNotifications(ctx context.Context, target MobileHerNotificationsTarget) (*mobileHerNotificationsResult, error) {
	if !screenID(target.Owner, 'o') || !screenID(target.Machine, 'm') || len(target.Device) != 52 ||
		!mobileNotificationBotID.MatchString(target.Bot) || !validHerManualID(target.Connection) ||
		len(target.Locale) > 64 || target.Muted == nil {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her notification scope"))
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
	host, err := o.herOn(ctx, target.Machine)
	if err != nil {
		return nil, err
	}
	if !active() {
		return nil, changed
	}
	params, _ := json.Marshal(struct {
		Bot   string `json:"bot_id"`
		Muted bool   `json:"muted"`
	}{target.Bot, *target.Muted})
	response, err := host.HerCall(ctx, &herv1.CallRequest{ConnectionId: target.Connection, Locale: target.Locale,
		Request: &herv1.Request{Method: "bots/update", Params: params}})
	if err != nil {
		return nil, err
	}
	if !active() {
		return nil, changed
	}
	result := response.GetResponse()
	if result.GetError().GetCode() == -32601 {
		return nil, connect.NewError(connect.CodeUnimplemented, errors.New("Her does not support changing notifications"))
	}
	var wire struct {
		Bot struct {
			ID    string
			Muted json.RawMessage
		}
	}
	if result == nil || result.GetError() != nil || len(result.GetResult()) > 1<<20 ||
		json.Unmarshal(result.GetResult(), &wire) != nil || wire.Bot.ID != target.Bot {
		return nil, connect.NewError(connect.CodeUnavailable, errors.New("the machine did not confirm the preference"))
	}
	muted := string(wire.Bot.Muted)
	if *target.Muted && muted != "true" || !*target.Muted && muted != "" && muted != "false" {
		return nil, connect.NewError(connect.CodeUnavailable, errors.New("the machine did not confirm the preference"))
	}
	return &mobileHerNotificationsResult{BotID: target.Bot, Muted: *target.Muted}, nil
}
