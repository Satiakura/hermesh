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

func (c *Core) discardHerOutboxRequest(input []byte, timeout time.Duration) ([]byte, string, string) {
	var target owner.MobileHerOutboxTarget
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	if len(input) > 1536 || !utf8.Valid(input) || decoder.Decode(&target) != nil || decoder.Decode(new(any)) != io.EOF ||
		target.Owner == "" || target.Device == "" || target.Machine == "" || target.Bot == "" || target.Conversation == nil || target.ID == "" {
		return nil, "invalid_argument", "Select the exact waiting Her message."
	}
	lease := c.mobileForegroundLease()
	if lease == nil {
		return nil, "unavailable", "The workspace is paused or changing."
	}
	if timeout <= 0 || timeout > 5*time.Second {
		timeout = 5 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	if err := c.o.DiscardMobileHerWaiting(ctx, target); err != nil {
		code := connect.CodeOf(err)
		switch code {
		case connect.CodeAborted:
			return nil, code.String(), "Her is delivering waiting messages. Check this message again."
		case connect.CodeNotFound:
			return nil, code.String(), "The message is no longer waiting here."
		default:
			return nil, code.String(), "The waiting message could not be discarded."
		}
	}
	reply, _ := json.Marshal(struct {
		ID        string `json:"id"`
		Discarded bool   `json:"discarded"`
	}{target.ID, true})
	return reply, "", ""
}
