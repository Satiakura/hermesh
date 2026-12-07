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

func (c *Core) herBrowserSitePermissionsRequest(revoke bool, input []byte, timeout time.Duration) ([]byte, string, string) {
	var req struct {
		owner.MobileHerModelTarget
		Origin  *string `json:"origin"`
		Level   *string `json:"level"`
		Version *string `json:"version"`
	}
	decode := json.NewDecoder(bytes.NewReader(input))
	decode.DisallowUnknownFields()
	const invalid = "Select an exact saved permission on this Her computer."
	if len(input) > 1024 || !utf8.Valid(input) || decode.Decode(&req) != nil || decode.Decode(new(any)) != io.EOF {
		return nil, "invalid_argument", invalid
	}
	if revoke {
		if req.Origin == nil || req.Level == nil || req.Version == nil ||
			!owner.ValidMobileHerBrowserSiteRevocation(*req.Origin, *req.Level, *req.Version) {
			return nil, "invalid_argument", invalid
		}
	} else if req.Origin != nil || req.Level != nil || req.Version != nil {
		return nil, "invalid_argument", invalid
	}
	const paused = "The workspace is paused or changing."
	lease := c.mobileForegroundLease()
	if lease == nil || lease.Err() != nil {
		return nil, "unavailable", paused
	}
	if timeout <= 0 || timeout > 25*time.Second {
		timeout = 25 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	var reply any
	var err error
	if revoke {
		reply, err = c.o.RevokeMobileHerBrowserSitePermission(ctx, req.MobileHerModelTarget, *req.Origin, *req.Level, *req.Version)
	} else {
		reply, err = c.o.ListMobileHerBrowserSitePermissions(ctx, req.MobileHerModelTarget)
	}
	if lease.Err() != nil {
		return nil, "unavailable", paused
	}
	const failure = "Could not verify Her’s site permissions. Refresh before trying again."
	if err != nil {
		return nil, connect.CodeOf(err).String(), failure
	}
	result, err := json.Marshal(reply)
	if err != nil {
		return nil, "internal", failure
	}
	if lease.Err() != nil {
		return nil, "unavailable", paused
	}
	return result, "", ""
}
