package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"time"
	"unicode/utf8"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/encoding/protojson"
)

func (c *Core) forkAndroidWholeSession(payload []byte, timeout time.Duration) ([]byte, string, string) {
	var req struct {
		Owner     string `json:"owner"`
		Device    string `json:"device"`
		Machine   string `json:"machine"`
		Session   string `json:"session"`
		CommandID string `json:"commandId"`
		Locale    string `json:"locale"`
	}
	decoder := json.NewDecoder(bytes.NewReader(payload))
	decoder.DisallowUnknownFields()
	if len(payload) > 768 || !utf8.Valid(payload) || decoder.Decode(&req) != nil || decoder.Decode(new(any)) != io.EOF ||
		req.Owner == "" || req.Device == "" || req.Machine == "" || req.Session == "" || req.CommandID == "" {
		return nil, "invalid_argument", "Select the trusted workspace, execution machine, and source session."
	}
	lease := c.mobileForegroundLease()
	if lease == nil {
		return nil, "unavailable", "The workspace is paused or changing."
	}
	if timeout <= 0 || timeout > time.Minute {
		timeout = time.Minute
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	reply, err := c.o.ForkAndroidWholeSession(ctx, req.Owner, req.Device, req.Machine, req.Session, req.CommandID, req.Locale)
	if err != nil || lease.Err() != nil {
		code := connect.CodeOf(err)
		if lease.Err() != nil {
			code = connect.CodeUnavailable
		}
		return nil, code.String(), "The execution machine could not confirm the conversation fork."
	}
	data, err := protojson.Marshal(reply)
	if err != nil {
		return nil, "internal", "Could not read the fork receipt."
	}
	return data, "", ""
}
