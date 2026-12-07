package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"time"
	"unicode/utf8"

	"connectrpc.com/connect"
)

func (c *Core) firstComputerRequest(input []byte, timeout time.Duration) ([]byte, string, string) {
	var target struct {
		Owner  string `json:"owner"`
		Device string `json:"device"`
	}
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	if len(input) > 256 || !utf8.Valid(input) || decoder.Decode(&target) != nil ||
		decoder.Decode(new(any)) != io.EOF || target.Owner == "" || target.Device == "" {
		return nil, "invalid_argument", "A trusted workspace and device are required."
	}
	const unavailable = "Could not verify the workspace’s computer list."
	lease := c.mobileForegroundLease()
	if lease == nil {
		return nil, "unavailable", unavailable
	}
	if timeout <= 0 || timeout > 10*time.Second {
		timeout = 10 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	hasComputer, err := c.o.MobileHasComputer(ctx, target.Owner, target.Device)
	if lease.Err() != nil {
		return nil, "unavailable", unavailable
	}
	if err != nil {
		return nil, connect.CodeOf(err).String(), unavailable
	}
	body, _ := json.Marshal(struct {
		Owner      string `json:"owner"`
		Device     string `json:"device"`
		HasMachine bool   `json:"hasMachine"`
	}{target.Owner, target.Device, hasComputer})
	return body, "", ""
}
