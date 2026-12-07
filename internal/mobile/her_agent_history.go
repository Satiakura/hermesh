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

func mobileHerStreamSetup(body []byte) string {
	var selection struct {
		Open struct {
			Setup []struct{ Method string }
		}
	}
	if len(body) <= 8192 && json.Unmarshal(body, &selection) == nil && len(selection.Open.Setup) == 1 {
		return selection.Open.Setup[0].Method
	}
	return ""
}

// Called with c.mu held: close Android's conversation handles without
// disturbing other FFI watches, Her subscriptions, or binary/iOS streams.
func (c *Core) closeMobileHerHistoryStreams() {
	var history []int64
	c.streamsMu.Lock()
	for id, stream := range c.streams {
		if stream.mobileHerHistory {
			history = append(history, id)
		}
	}
	c.streamsMu.Unlock()
	for _, id := range history {
		c.CloseStream(id)
	}
}

func (c *Core) herAgentHistoryRequest(input []byte, timeout time.Duration) ([]byte, string, string) {
	var target owner.MobileHerAgentHistoryTarget
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	if len(input) > 2048 || !utf8.Valid(input) || decoder.Decode(&target) != nil || decoder.Decode(new(any)) != io.EOF ||
		target.Owner == "" || target.Device == "" || target.Machine == "" || target.Bot == "" ||
		target.Session == "" || target.Connection == "" || target.Agent == "" || target.Before == "" {
		return nil, "invalid_argument", "Select a sub-agent’s earlier steps."
	}
	c.mu.Lock()
	run := c.done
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
	data, err := c.o.ReadMobileHerAgentHistory(ctx, target)
	if err != nil {
		return nil, connect.CodeOf(err).String(), "Could not read these earlier steps."
	}
	c.mu.Lock()
	running = c.cancel != nil && c.done == run && c.screenTransition == 0
	c.mu.Unlock()
	if !running {
		return nil, "unavailable", "The workspace changed."
	}
	return data, "", ""
}
