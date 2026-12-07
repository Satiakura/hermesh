package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"time"
	"unicode/utf8"

	"connectrpc.com/connect"
	"github.com/hermeshai/hermesh/internal/owner"
)

func (c *Core) herDeliverySeenRequest(input []byte, timeout time.Duration) ([]byte, string, string) {
	var target owner.MobileHerDeliverySeenTarget
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	if len(input) > 768 || !utf8.Valid(input) || decoder.Decode(&target) != nil ||
		decoder.Decode(new(any)) != io.EOF || target.Owner == "" || target.Device == "" ||
		target.Machine == "" || target.Bot == "" || target.Seq <= 0 {
		return nil, "invalid_argument", "A trusted Her file list and positive delivery sequence are required."
	}
	const unavailable = "The workspace is paused or changing."
	lease := c.mobileForegroundLease()
	if lease == nil {
		return nil, "unavailable", unavailable
	}
	if timeout <= 0 || timeout > 15*time.Second {
		timeout = 15 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	receipt, err := c.o.MarkMobileHerDeliveriesSeen(ctx, target)
	if lease.Err() != nil {
		return nil, "unavailable", unavailable
	}
	if err != nil {
		return nil, connect.CodeOf(err).String(), "The machine did not confirm which Her files were seen."
	}
	raw, err := json.Marshal(receipt)
	if err != nil {
		return nil, "internal", "The machine did not confirm which Her files were seen."
	}
	return raw, "", ""
}
