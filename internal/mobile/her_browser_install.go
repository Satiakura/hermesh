package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"time"

	"connectrpc.com/connect"
	"github.com/hermeshai/hermesh/internal/owner"
)

func (c *Core) herBrowserInstallRequest(input []byte, timeout time.Duration) ([]byte, string, string) {
	var req struct {
		Owner, Device, Machine string
		Confirmed              bool
	}
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	if len(input) > 512 || decoder.Decode(&req) != nil || decoder.Decode(new(any)) != io.EOF ||
		req.Owner == "" || req.Device == "" || req.Machine == "" || !req.Confirmed {
		return nil, "invalid_argument", "Confirm the built-in browser installation for this computer."
	}
	const paused = "The workspace is paused or changing."
	lease := c.mobileForegroundLease()
	if lease == nil {
		return nil, "unavailable", paused
	}
	c.mu.Lock()
	if c.foregroundLease != lease || lease.Err() != nil {
		c.mu.Unlock()
		return nil, "unavailable", paused
	}
	if c.herBrowserInstalling {
		c.mu.Unlock()
		return nil, "failed_precondition", "A browser installation request is already in progress."
	}
	c.herBrowserInstalling = true
	c.mu.Unlock()
	defer func() {
		c.mu.Lock()
		c.herBrowserInstalling = false
		c.mu.Unlock()
	}()

	if timeout <= 0 || timeout > 120*time.Second {
		timeout = 120 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	result, err := c.o.InstallMobileHerBrowser(ctx, owner.MobileHerModelTarget{
		Owner: req.Owner, Device: req.Device, Machine: req.Machine,
	})
	if lease.Err() != nil {
		return nil, "unavailable", paused
	}
	const unconfirmed = "Could not confirm browser installation. Refresh this computer’s browser status."
	if err != nil {
		switch code := connect.CodeOf(err); code {
		case connect.CodeUnimplemented:
			return nil, code.String(), "This machine does not support built-in browser installation."
		case connect.CodeInvalidArgument:
			return nil, code.String(), "Invalid browser environment."
		case connect.CodeFailedPrecondition:
			return nil, code.String(), "This computer’s browser state changed. Refresh before trying again."
		default:
			return nil, code.String(), unconfirmed
		}
	}
	data, err := json.Marshal(result)
	if err != nil {
		return nil, "internal", unconfirmed
	}
	return data, "", ""
}
