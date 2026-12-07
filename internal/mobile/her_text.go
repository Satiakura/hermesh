package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"time"
	"unicode/utf8"

	"connectrpc.com/connect"
	"github.com/hermeshai/hermesh/internal/owner"
	"google.golang.org/protobuf/encoding/protojson"
)

func (c *Core) herTextSendRequest(input []byte, timeout time.Duration) ([]byte, string, string) {
	var send owner.MobileHerQuotedSend
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	if len(input) > 512<<10 || !utf8.Valid(input) || decoder.Decode(&send) != nil || decoder.Decode(new(any)) != io.EOF {
		return nil, "invalid_argument", "Select the current Her conversation and enter a message."
	}
	const unknown = "Could not confirm what happened to this Her message."
	lease := c.mobileForegroundLease()
	if lease == nil {
		return nil, "unavailable", unknown
	}
	if timeout <= 0 || timeout > 60*time.Second {
		timeout = 60 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	result, err := c.o.SendMobileHerText(ctx, send)
	if lease.Err() != nil {
		return nil, "unavailable", unknown
	}
	out := struct {
		ID        string          `json:"id"`
		Machine   string          `json:"machine"`
		Bot       string          `json:"bot"`
		Session   string          `json:"session"`
		Delivered bool            `json:"delivered,omitempty"`
		Refused   bool            `json:"refused,omitempty"`
		Waiting   json.RawMessage `json:"waiting,omitempty"`
	}{ID: send.ID, Machine: send.Machine, Bot: send.Bot, Session: send.Session}
	switch {
	case errors.Is(err, owner.ErrMobileHerTextRefused):
		out.Refused = true
	case err != nil:
		return nil, connect.CodeOf(err).String(), unknown
	case result.GetDelivered() && result.GetWaiting() == nil:
		out.Delivered = true
	case result.GetWaiting() != nil && !result.GetDelivered():
		row := result.GetWaiting()
		if row.Id != send.ID || row.MachineId != send.Machine || row.BotId != send.Bot || row.Conversation != send.Session ||
			row.Text != send.Text || len(row.LocalPaths) != 0 || len(row.Quotes) != 0 || row.Reply != nil {
			return nil, "internal", unknown
		}
		if row.Error != "" && row.Error != "offline" {
			row.Error = "Delivery has not been confirmed"
		}
		out.Waiting, err = protojson.Marshal(row)
		if err != nil {
			return nil, "internal", unknown
		}
	default:
		return nil, "internal", unknown
	}
	data, err := json.Marshal(out)
	if err != nil {
		return nil, "internal", unknown
	}
	return data, "", ""
}
