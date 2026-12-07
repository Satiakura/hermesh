package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"time"
	"unicode/utf8"

	"connectrpc.com/connect"
	"github.com/hermeshai/hermesh/internal/herhost"
	"github.com/hermeshai/hermesh/internal/owner"
)

func (c *Core) herRoutineRemoveRequest(commit bool, input []byte, timeout time.Duration) ([]byte, string, string) {
	var request struct {
		owner.MobileHerRoutineRemoveTarget
		Token json.RawMessage `json:"token"`
	}
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	var token string
	if len(input) > 1536 || !utf8.Valid(input) || decoder.Decode(&request) != nil || decoder.Decode(new(any)) != io.EOF ||
		!request.Valid() || commit && (json.Unmarshal(request.Token, &token) != nil || !herhost.ValidMemoryClearToken(token)) ||
		!commit && request.Token != nil {
		return nil, "invalid_argument", "Select an attached Her conversation and review the exact scheduled task."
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
	var result any
	var err error
	if commit {
		result, err = c.o.CommitMobileHerRoutineRemove(ctx, lease, request.MobileHerRoutineRemoveTarget, token)
	} else {
		result, err = c.o.PrepareMobileHerRoutineRemove(ctx, lease, request.MobileHerRoutineRemoveTarget)
	}
	if lease.Err() != nil {
		return nil, "unavailable", paused
	}
	const failure = "Could not verify the Her task operation. Refresh before trying again."
	if err != nil {
		code := connect.CodeOf(err)
		if code == connect.CodeUnimplemented {
			return nil, code.String(), "This computer does not support reviewed task removal."
		}
		return nil, code.String(), failure
	}
	data, err := json.Marshal(result)
	if err != nil {
		return nil, "internal", failure
	}
	return data, "", ""
}
