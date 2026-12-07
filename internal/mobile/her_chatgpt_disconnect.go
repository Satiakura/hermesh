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

func (c *Core) herChatGPTDisconnectRequest(input []byte, timeout time.Duration) ([]byte, string, string) {
	var request struct {
		owner.MobileHerModelTarget
		DisconnectRef string `json:"disconnectRef"`
	}
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	if len(input) > 512 || !utf8.Valid(input) || decoder.Decode(&request) != nil ||
		decoder.Decode(new(any)) != io.EOF || !owner.ValidMobileHerChatGPTDisconnect(request.MobileHerModelTarget, request.DisconnectRef) {
		return nil, "invalid_argument", "Review the connected ChatGPT subscription."
	}
	const paused = "The workspace is paused or changing."
	lease := c.mobileForegroundLease()
	if lease == nil || lease.Err() != nil {
		return nil, "unavailable", paused
	}
	if timeout <= 0 || timeout > 45*time.Second {
		timeout = 45 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	receipt, err := c.o.DisconnectMobileHerChatGPT(ctx, request.MobileHerModelTarget, request.DisconnectRef)
	if lease.Err() != nil {
		return nil, "unavailable", paused
	}
	if err != nil {
		return nil, connect.CodeOf(err).String(), "Could not confirm the ChatGPT disconnect."
	}
	data, _ := json.Marshal(receipt)
	return data, "", ""
}
