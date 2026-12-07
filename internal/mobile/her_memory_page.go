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

func (c *Core) herMemoryPageRequest(input []byte, timeout time.Duration) ([]byte, string, string) {
	var target owner.MobileHerMemoryPageTarget
	d := json.NewDecoder(bytes.NewReader(input))
	d.DisallowUnknownFields()
	if len(input) > 2048 || d.Decode(&target) != nil || d.Decode(new(any)) != io.EOF ||
		target.Owner == "" || target.Device == "" || target.Machine == "" || target.Bot == "" ||
		target.Session == "" || target.Connection == "" || target.Name == "" {
		return nil, "invalid_argument", "A selected memory page is required."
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
	data, err := c.o.ReadMobileHerMemoryPage(ctx, target)
	if err != nil {
		return nil, connect.CodeOf(err).String(), "Could not open this memory page."
	}
	return data, "", ""
}
