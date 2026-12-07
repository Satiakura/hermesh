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

func (c *Core) herBrowserRequest(input []byte, timeout time.Duration) ([]byte, string, string) {
	var req owner.MobileHerModelTarget
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	if len(input) > 512 || decoder.Decode(&req) != nil || decoder.Decode(new(any)) != io.EOF {
		return nil, "invalid_argument", "Invalid browser environment."
	}
	lease := c.mobileForegroundLease()
	if lease == nil {
		return nil, "unavailable", "The workspace is paused."
	}
	if timeout <= 0 || timeout > 20*time.Second {
		timeout = 20 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	result, err := c.o.ReadScopedMobileHerBrowser(ctx, req)
	if lease.Err() != nil {
		return nil, "unavailable", "The workspace is paused or changing."
	}
	if err != nil {
		if connect.CodeOf(err) == connect.CodeUnimplemented {
			return nil, "unimplemented", "This version does not report Her browser status."
		}
		return nil, "unavailable", "Could not read Her browser status."
	}
	data, _ := json.Marshal(result)
	return data, "", ""
}

func (c *Core) herBrowserSettingsRequest(input []byte, timeout time.Duration) ([]byte, string, string) {
	var request struct {
		owner.MobileHerModelTarget
		Action, Expected, Value string
	}
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	if len(input) > 768 || !utf8.Valid(input) || decoder.Decode(&request) != nil || decoder.Decode(new(any)) != io.EOF ||
		request.Owner == "" || request.Device == "" || request.Machine == "" ||
		!owner.ValidMobileHerBrowserSettings(request.Action, request.Expected, request.Value) {
		return nil, "invalid_argument", "Select a supported setting on the current Her computer."
	}
	const paused = "The workspace is paused or changing."
	lease := c.mobileForegroundLease()
	if lease == nil {
		return nil, "unavailable", paused
	}
	if timeout <= 0 || timeout > 30*time.Second {
		timeout = 30 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	result, err := c.o.UpdateMobileHerBrowser(ctx, request.MobileHerModelTarget, request.Action, request.Expected, request.Value)
	if lease.Err() != nil {
		return nil, "unavailable", paused
	}
	const failure = "Could not verify the change. Refresh Her browser settings before trying again."
	if err != nil {
		code := connect.CodeOf(err)
		if code == connect.CodeUnimplemented {
			return nil, code.String(), "This version does not support updating Her browser settings."
		}
		return nil, code.String(), failure
	}
	data, err := json.Marshal(result)
	if err != nil {
		return nil, "internal", failure
	}
	return data, "", ""
}
