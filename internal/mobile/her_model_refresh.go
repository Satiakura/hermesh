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

func (c *Core) herModelRefreshRequest(input []byte, timeout time.Duration) ([]byte, string, string) {
	var request struct {
		owner.MobileHerModelTarget
		RefreshRef string `json:"refreshRef"`
	}
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	if len(input) > 512 || !utf8.Valid(input) || decoder.Decode(&request) != nil ||
		decoder.Decode(new(any)) != io.EOF || request.Owner == "" || request.Device == "" ||
		request.Machine == "" || !owner.ValidMobileHerModelRefreshRef(request.RefreshRef) {
		return nil, "invalid_argument", "Select one Her model provider."
	}
	const paused = "The workspace is paused or changing."
	lease := c.mobileForegroundLease()
	if lease == nil || lease.Err() != nil {
		return nil, "unavailable", paused
	}
	if timeout <= 0 || timeout > 60*time.Second {
		timeout = 60 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	receipt, err := c.o.RefreshMobileHerModelProvider(ctx, request.MobileHerModelTarget, request.RefreshRef)
	if lease.Err() != nil {
		return nil, "unavailable", paused
	}
	if err != nil {
		return nil, connect.CodeOf(err).String(), "Could not confirm this provider's model list."
	}
	data, _ := json.Marshal(receipt)
	return data, "", ""
}
