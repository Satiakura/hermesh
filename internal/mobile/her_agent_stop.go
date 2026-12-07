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

func (c *Core) herAgentStopRequest(input []byte, timeout time.Duration) ([]byte, string, string) {
	var target owner.MobileHerAgentStopTarget
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	if len(input) > 1536 || !utf8.Valid(input) || decoder.Decode(&target) != nil ||
		decoder.Decode(new(any)) != io.EOF || !target.Valid() {
		return nil, "invalid_argument", "Select an exact sub-agent task in the attached Her conversation."
	}
	const paused = "The workspace is paused or changing."
	lease := c.mobileForegroundLease()
	if lease == nil {
		return nil, "unavailable", paused
	}
	if timeout <= 0 || timeout > 20*time.Second {
		timeout = 20 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	result, err := c.o.StopMobileHerAgentTask(ctx, lease, target)
	if lease.Err() != nil {
		return nil, "unavailable", paused
	}
	const failed = "Could not confirm the stop. Check the task’s current status before trying again."
	if err != nil {
		return nil, connect.CodeOf(err).String(), failed
	}
	data, err := json.Marshal(result)
	if err != nil {
		return nil, "internal", failed
	}
	return data, "", ""
}
