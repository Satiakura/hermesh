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

func (c *Core) herNotificationsRequest(input []byte, timeout time.Duration) ([]byte, string, string) {
	var target owner.MobileHerNotificationsTarget
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	if len(input) > 1536 || decoder.Decode(&target) != nil || decoder.Decode(new(any)) != io.EOF || target.Muted == nil {
		return nil, "invalid_argument", "A trusted Her notification preference is required."
	}
	c.mu.Lock()
	running := c.cancel != nil && c.screenTransition == 0
	c.mu.Unlock()
	if !running {
		return nil, "unavailable", "The workspace is paused."
	}
	if timeout <= 0 || timeout > 15*time.Second {
		timeout = 15 * time.Second
	}
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	receipt, err := c.o.SetMobileHerNotifications(ctx, target)
	if err != nil {
		return nil, connect.CodeOf(err).String(), "The machine could not confirm the Her notification preference."
	}
	data, _ := json.Marshal(receipt)
	return data, "", ""
}
