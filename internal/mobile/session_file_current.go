package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"time"
	"unicode/utf8"

	"connectrpc.com/connect"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"google.golang.org/protobuf/encoding/protojson"
)

func (c *Core) readCurrentSessionFile(body []byte, timeout time.Duration) ([]byte, string, string) {
	var envelope struct {
		Owner   string `json:"ownerId"`
		Device  string `json:"deviceKeyId"`
		Request struct {
			Machine string `json:"machineId"`
			Session string `json:"sessionId"`
			Path    string `json:"path"`
		} `json:"request"`
	}
	decoder := json.NewDecoder(bytes.NewReader(body))
	decoder.DisallowUnknownFields()
	const invalid = "Select the exact coding session and a relative file."
	if len(body) > 4096 || !utf8.Valid(body) || decoder.Decode(&envelope) != nil || decoder.Decode(new(any)) != io.EOF ||
		envelope.Owner == "" || envelope.Device == "" || envelope.Request.Machine == "" ||
		envelope.Request.Session == "" || envelope.Request.Path == "" {
		return nil, "invalid_argument", invalid
	}
	const paused = "The workspace is paused or changing."
	lease := c.mobileForegroundLease()
	if lease == nil || lease.Err() != nil {
		return nil, "unavailable", paused
	}
	if timeout <= 0 || timeout > 30*time.Second {
		timeout = 30 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	req := &sessionv1.ReadFileRequest{MachineId: envelope.Request.Machine,
		SessionId: envelope.Request.Session, Path: envelope.Request.Path}
	result, err := c.o.ReadMobileCurrentSessionFile(ctx, envelope.Owner, envelope.Device, req)
	if lease.Err() != nil {
		return nil, "unavailable", paused
	}
	if err != nil {
		switch code := connect.CodeOf(err); code {
		case connect.CodeInvalidArgument:
			return nil, code.String(), invalid
		case connect.CodeNotFound:
			return nil, code.String(), "The current workspace file is unavailable."
		case connect.CodeFailedPrecondition:
			return nil, code.String(), "The selected coding workspace changed."
		default:
			return nil, code.String(), "Could not read the current version from the selected computer."
		}
	}
	data, err := protojson.Marshal(result)
	if err != nil {
		return nil, "internal", "Could not read the current file."
	}
	if lease.Err() != nil {
		return nil, "unavailable", paused
	}
	return data, "", ""
}
