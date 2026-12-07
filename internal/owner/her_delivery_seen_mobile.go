package owner

import (
	"context"
	"encoding/json"
	"errors"

	"connectrpc.com/connect"
)

type MobileHerDeliverySeenTarget struct {
	Owner   string `json:"owner"`
	Device  string `json:"device"`
	Machine string `json:"machine"`
	Bot     string `json:"bot"`
	Seq     int64  `json:"seq"`
}

type MobileHerDeliverySeenReceipt struct {
	Bot  string `json:"bot"`
	Seen int64  `json:"seen"`
}

type mobileDeliveryHead struct {
	Seen  *int64 `json:"seen"`
	Files []struct {
		Versions []struct {
			Seq int64 `json:"seq"`
		} `json:"versions"`
	} `json:"files"`
}

func (p mobileDeliveryHead) containsThrough(seq int64) bool {
	return p.Seen != nil && *p.Seen >= 0 && len(p.Files) == 1 &&
		len(p.Files[0].Versions) > 0 && p.Files[0].Versions[0].Seq >= seq
}

// MarkMobileHerDeliveriesSeen advances the selected assistant's shared
// watermark only through the supplied, currently valid delivery ceiling.
func (d *Device) MarkMobileHerDeliveriesSeen(ctx context.Context, target MobileHerDeliverySeenTarget) (*MobileHerDeliverySeenReceipt, error) {
	if !validHerManualID(target.Bot) || len(target.Bot) > 64 || target.Seq <= 0 {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her delivery watermark"))
	}
	o := d.owner()
	h, current, err := d.mobileHerEnvironmentMachine(ctx, MobileHerModelTarget{
		Owner: target.Owner, Device: target.Device, Machine: target.Machine,
	})
	if err != nil {
		return nil, err
	}
	active := func() bool {
		return current() && o != nil && d.owner() == o && o.st.herBotID(target.Machine) == target.Bot
	}
	if !active() {
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("the selected Her assistant changed"))
	}
	call := mobileHerBoundCall(h, active, "")
	params, _ := json.Marshal(map[string]any{"bot_id": target.Bot, "limit": 1})
	verify := func() (mobileDeliveryHead, error) {
		var state mobileDeliveryHead
		if err := call(ctx, "deliveries/list", params, &state); err != nil {
			return state, err
		}
		if !state.containsThrough(target.Seq) {
			return state, connect.NewError(connect.CodeFailedPrecondition, errors.New("Her did not confirm the delivery ceiling"))
		}
		return state, nil
	}
	before, err := verify()
	if err != nil {
		return nil, err
	}
	seen := *before.Seen
	if seen < target.Seq {
		mark, _ := json.Marshal(map[string]any{"bot_id": target.Bot, "seq": target.Seq})
		if err := call(ctx, "deliveries/seen", mark, nil); err != nil {
			return nil, err
		}
		after, err := verify()
		if err != nil {
			return nil, err
		}
		seen = *after.Seen
		if seen < target.Seq {
			return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("Her did not confirm the delivery watermark"))
		}
	}
	if !active() {
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("the selected Her assistant changed"))
	}
	if err := o.st.seeHerDeliveries(target.Machine, seen); err != nil && o.log != nil {
		o.log.Warn("keeping Her's confirmed file watermark", "machine", target.Machine, "err", err)
	}
	return &MobileHerDeliverySeenReceipt{Bot: target.Bot, Seen: seen}, nil
}
