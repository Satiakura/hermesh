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

func (c *Core) readKeptHerMainForDisplay(data []byte, timeout time.Duration) ([]byte, string, string) {
	const unavailable = "The selected Her history isn't available on this device."
	var req owner.MobileKeptHerMainTarget
	decode := json.NewDecoder(bytes.NewReader(data))
	decode.DisallowUnknownFields()
	if len(data) > 1024 || !utf8.Valid(data) || decode.Decode(&req) != nil ||
		decode.Decode(new(any)) != io.EOF || !req.Valid() {
		return nil, "invalid_argument", "The exact workspace, device and computer are required."
	}
	lease := c.mobileForegroundLease()
	if lease == nil || lease.Err() != nil {
		return nil, "unavailable", unavailable
	}
	if timeout <= 0 || timeout > 5*time.Second {
		timeout = 5 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	reply, err := c.o.MobileReadKeptHerMainForDisplay(ctx, req)
	if ctx.Err() != nil {
		return nil, "unavailable", unavailable
	}
	if err != nil {
		return nil, connect.CodeOf(err).String(), unavailable
	}
	result, err := json.Marshal(reply)
	if err != nil {
		return nil, "internal", unavailable
	}
	if ctx.Err() != nil {
		return nil, "unavailable", unavailable
	}
	return result, "", ""
}
