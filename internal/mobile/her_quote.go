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
	"google.golang.org/protobuf/encoding/protojson"
)

func (c *Core) herQuotedSendRequest(input []byte, timeout time.Duration) ([]byte, string, string) {
	var send owner.MobileHerQuotedSend
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	if len(input) > 512<<10 || !utf8.Valid(input) || decoder.Decode(&send) != nil ||
		decoder.Decode(new(any)) != io.EOF || !send.Valid() {
		return nil, "invalid_argument", "Select a delivered message and enter a reply or mark."
	}
	const paused = "The workspace is paused or changing."
	lease := c.mobileForegroundLease()
	if lease == nil {
		return nil, "unavailable", paused
	}
	if timeout <= 0 || timeout > 60*time.Second {
		timeout = 60 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	result, err := c.o.SendMobileHerQuotes(ctx, send)
	if lease.Err() != nil {
		return nil, "unavailable", paused
	}
	if err != nil {
		code := connect.CodeOf(err)
		switch code {
		case connect.CodeUnimplemented:
			return nil, code.String(), "This version of Her cannot verify the quoted message."
		case connect.CodeFailedPrecondition:
			return nil, code.String(), "Could not verify this reply in the current conversation."
		default:
			return nil, code.String(), "Could not confirm that Her received this reply."
		}
	}
	data, err := protojson.Marshal(result)
	if err != nil {
		return nil, "internal", "Could not confirm that Her received this reply."
	}
	return data, "", ""
}
