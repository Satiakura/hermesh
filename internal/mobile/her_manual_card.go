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

func (c *Core) herManualCardRequest(decline bool, input []byte, timeout time.Duration) ([]byte, string, string) {
	var request struct {
		owner.MobileHerManualCardTarget
		Digest json.RawMessage `json:"digest"`
	}
	const invalid = "Review the exact login request in this Her conversation."
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	var digest string
	if len(input) > 1536 || !utf8.Valid(input) || decoder.Decode(&request) != nil ||
		decoder.Decode(new(any)) != io.EOF || !request.Valid() ||
		decline && (json.Unmarshal(request.Digest, &digest) != nil || !herhost.ValidHerManualCardDigest(digest)) ||
		!decline && request.Digest != nil {
		return nil, "invalid_argument", invalid
	}

	const paused = "The workspace is paused or changing."
	lease := c.mobileForegroundLease()
	if lease == nil {
		return nil, "unavailable", paused
	}
	if timeout <= 0 || timeout > 20*time.Second {
		timeout = 20 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	var reply any
	var err error
	if decline {
		reply, err = c.o.DeclineMobileHerManualCard(ctx, lease, request.MobileHerManualCardTarget, digest)
	} else {
		reply, err = c.o.ReviewMobileHerManualCard(ctx, lease, request.MobileHerManualCardTarget)
	}
	if lease.Err() != nil {
		return nil, "unavailable", paused
	}
	const failure = "Could not confirm the login request. Refresh the conversation before trying again."
	if err != nil {
		if code := connect.CodeOf(err); code == connect.CodeUnimplemented {
			return nil, code.String(), "This computer does not support deferring a login request here."
		} else {
			return nil, code.String(), failure
		}
	}
	data, err := json.Marshal(reply)
	if err != nil {
		return nil, "internal", failure
	}
	return data, "", ""
}
