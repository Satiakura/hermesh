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

func (c *Core) androidProjectGrantDisclosure(data []byte, timeout time.Duration) ([]byte, string, string) {
	var req struct {
		Owner   string `json:"owner"`
		Device  string `json:"device"`
		Machine string `json:"machine"`
		Project string `json:"project"`
	}
	decode := json.NewDecoder(bytes.NewReader(data))
	decode.DisallowUnknownFields()
	if len(data) > 1024 || !utf8.Valid(data) || decode.Decode(&req) != nil || decode.Decode(new(any)) != io.EOF ||
		!owner.ValidAndroidProjectGrantTarget(req.Owner, req.Device, req.Machine, req.Project) {
		return nil, "invalid_argument", "The exact workspace, computer, and project ID are required."
	}
	lease := c.mobileForegroundLease()
	const unavailable = "Could not verify current agent grants."
	if lease == nil {
		return nil, "unavailable", unavailable
	}
	if timeout <= 0 || timeout > 15*time.Second {
		timeout = 15 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	reply, err := c.o.ReadAndroidProjectGrantDisclosure(ctx, req.Owner, req.Device, req.Machine, req.Project)
	if lease.Err() != nil {
		return nil, "unavailable", unavailable
	}
	if err != nil {
		return nil, connect.CodeOf(err).String(), unavailable
	}
	result, err := json.Marshal(reply)
	if err != nil {
		return nil, "internal", unavailable
	}
	return result, "", ""
}
