package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"regexp"
	"time"
	"unicode/utf8"

	"connectrpc.com/connect"
	"github.com/hermeshai/hermesh/internal/owner"
)

var herWebSearchKeyToken = regexp.MustCompile(`^[0-9a-f]{64}$`)

type mobileHerWebSearchKeyRequest struct {
	owner.MobileHerModelTarget
	Source string `json:"source"`
	Action string `json:"action"`
	Token  string `json:"token,omitempty"`
}

type mobileHerWebSearchKeyProof struct {
	request mobileHerWebSearchKeyRequest
	lease   context.Context
}

func (c *Core) herWebSearchKeyRequest(update bool, input []byte, timeout time.Duration) ([]byte, string, string) {
	// The secret is appended as raw bytes only to the explicit update alias.
	// It never enters a JSON object in the Java layer or a Go string here.
	header := input
	var key []byte
	var split bool
	if update {
		defer clear(input)
		header, key, split = bytes.Cut(input, []byte{'\n'})
	}
	const invalid = "Select a supported search provider and confirm the key action."
	var wire struct {
		owner.MobileHerModelTarget
		Source string          `json:"source"`
		Action string          `json:"action"`
		Token  json.RawMessage `json:"token"`
	}
	decoder := json.NewDecoder(bytes.NewReader(header))
	decoder.DisallowUnknownFields()
	if len(header) > 768 || !utf8.Valid(header) || decoder.Decode(&wire) != nil || decoder.Decode(new(any)) != io.EOF ||
		wire.Owner == "" || wire.Device == "" || wire.Machine == "" || !herSearchSourceID.MatchString(wire.Source) {
		return nil, "invalid_argument", invalid
	}
	request := mobileHerWebSearchKeyRequest{MobileHerModelTarget: wire.MobileHerModelTarget, Source: wire.Source, Action: wire.Action}
	switch request.Action {
	case "add", "replace", "remove":
	default:
		return nil, "invalid_argument", invalid
	}
	if update {
		remove := request.Action == "remove"
		if json.Unmarshal(wire.Token, &request.Token) != nil || !herWebSearchKeyToken.MatchString(request.Token) || split == remove ||
			!remove && (len(key) == 0 || len(key) > 4096 || bytes.IndexFunc(key, func(r rune) bool { return r < 0x21 || r > 0x7e }) >= 0) {
			return nil, "invalid_argument", invalid
		}
	} else if wire.Token != nil {
		return nil, "invalid_argument", invalid
	}
	const unavailable = "The workspace is paused or changing."
	lease := c.mobileForegroundLease()
	if lease == nil {
		return nil, "unavailable", unavailable
	}
	if timeout <= 0 || timeout > 45*time.Second {
		timeout = 45 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	var result any
	var err error
	if update {
		if !c.takeHerWebSearchKeyProof(lease, request) {
			return nil, "failed_precondition", "This key review expired. Review the provider again."
		}
		result, err = c.o.UpdateMobileHerWebSearchKey(ctx, request.MobileHerModelTarget, request.Source, request.Action, request.Token, key)
	} else {
		offer, readErr := c.o.PrepareMobileHerWebSearchKey(ctx, request.MobileHerModelTarget, request.Source, request.Action)
		if readErr == nil {
			request.Token = offer.Token
			c.mu.Lock()
			if c.foregroundLease == lease && lease.Err() == nil {
				c.herWebSearchKey = &mobileHerWebSearchKeyProof{request: request, lease: lease}
			}
			c.mu.Unlock()
		}
		result, err = offer, readErr
	}
	if lease.Err() != nil {
		return nil, "unavailable", unavailable
	}
	const failure = "Could not verify the search key operation. Refresh before trying again."
	if err != nil {
		code := connect.CodeOf(err)
		if code == connect.CodeUnimplemented {
			return nil, code.String(), "This machine does not support protected search key changes."
		}
		return nil, code.String(), failure
	}
	data, err := json.Marshal(result)
	if err != nil {
		return nil, "internal", failure
	}
	return data, "", ""
}

func (c *Core) takeHerWebSearchKeyProof(lease context.Context, request mobileHerWebSearchKeyRequest) bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	proof := c.herWebSearchKey
	if proof == nil || c.foregroundLease != lease || lease.Err() != nil || proof.lease != lease || proof.request != request {
		return false
	}
	c.herWebSearchKey = nil
	return true
}
