package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"time"

	"connectrpc.com/connect"
	"github.com/hermeshai/hermesh/internal/owner"
)

func (c *Core) herManualRequest(input []byte, timeout time.Duration) ([]byte, string, string) {
	var target owner.MobileHerManualTarget
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	if len(input) > 1536 || decoder.Decode(&target) != nil || decoder.Decode(new(any)) != io.EOF ||
		target.Owner == "" || target.Device == "" || target.Machine == "" ||
		target.Connection == "" || target.Session == "" {
		return nil, "invalid_argument", "A live Her conversation is required."
	}
	c.mu.Lock()
	running := c.cancel != nil && c.screenTransition == 0
	c.mu.Unlock()
	if !running {
		return nil, "unavailable", "The workspace is paused."
	}
	if timeout <= 0 || timeout > 20*time.Second {
		timeout = 20 * time.Second
	}
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	if err := c.o.RestoreMobileHerApprovalPrompts(ctx, target); err != nil {
		return nil, connect.CodeOf(err).String(), "Could not change the permission mode."
	}
	return []byte(`{"saved":true}`), "", ""
}
