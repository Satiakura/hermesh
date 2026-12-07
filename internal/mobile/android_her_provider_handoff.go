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

	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
)

func (c *Core) androidStartHerProviderHandoff(data []byte, timeout time.Duration) ([]byte, string, string) {
	const invalid = "The selected computer and supervised Her handoff are required."
	const unavailable = "Could not confirm this Her handoff. Check the selected computer and conversation."
	if len(data) > 32<<10 || !utf8.Valid(data) {
		return nil, "invalid_argument", invalid
	}
	var owner, device string
	var request json.RawMessage
	fields := map[string]any{"ownerId": &owner, "deviceKeyId": &device, "request": &request}
	dec := json.NewDecoder(bytes.NewReader(data))
	if tok, err := dec.Token(); err != nil || tok != json.Delim('{') {
		return nil, "invalid_argument", invalid
	}
	for dec.More() {
		key, err := dec.Token()
		name, ok := key.(string)
		dest := fields[name]
		if err != nil || !ok || dest == nil || dec.Decode(dest) != nil {
			return nil, "invalid_argument", invalid
		}
		delete(fields, name)
	}
	var start sessionv1.StartSessionRequest
	if tok, err := dec.Token(); err != nil || tok != json.Delim('}') || len(fields) != 0 ||
		dec.Decode(new(any)) != io.EOF || owner == "" || device == "" || len(request) == 0 ||
		request[0] != '{' || protojson.Unmarshal(request, &start) != nil {
		return nil, "invalid_argument", invalid
	}
	lease := c.mobileForegroundLease()
	if lease == nil || lease.Err() != nil {
		return nil, "unavailable", unavailable
	}
	if timeout <= 0 || timeout > 30*time.Second {
		timeout = 30 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	response, err := c.o.StartAndroidHerProviderHandoff(ctx, owner, device, &start)
	if ctx.Err() != nil {
		return nil, "unavailable", unavailable
	}
	if err != nil {
		code := connect.CodeOf(err)
		if code == connect.CodeInvalidArgument {
			return nil, code.String(), invalid
		}
		return nil, code.String(), unavailable
	}
	reply, err := protojson.Marshal(response)
	if err != nil {
		return nil, "internal", unavailable
	}
	return reply, "", ""
}
