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

var herSearchSourceID = regexp.MustCompile(`^[a-z][a-z0-9_-]{0,63}$`)

func (c *Core) herWebSearchRequest(method string, input []byte, timeout time.Duration) ([]byte, string, string) {
	var request struct {
		owner.MobileHerModelTarget
		Source    json.RawMessage `json:"source"`
		Enabled   json.RawMessage `json:"enabled"`
		Direction json.RawMessage `json:"direction"`
	}
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	const invalid = "Select a web search setting in the current Her environment."
	if len(input) > 768 || !utf8.Valid(input) || decoder.Decode(&request) != nil || decoder.Decode(new(any)) != io.EOF ||
		request.Owner == "" || request.Device == "" || request.Machine == "" {
		return nil, "invalid_argument", invalid
	}
	needsSource := method == "AndroidSetHerWebSearchProvider" || method == "AndroidMoveHerWebSearchProvider" || method == "AndroidTestHerWebSearchProvider"
	needsEnabled := method == "AndroidSetHerWebSearchEnabled" || method == "AndroidSetHerWebSearchProvider"
	needsDirection := method == "AndroidMoveHerWebSearchProvider"
	if (request.Source != nil) != needsSource || (request.Enabled != nil) != needsEnabled || (request.Direction != nil) != needsDirection {
		return nil, "invalid_argument", invalid
	}
	var source, direction string
	if needsSource && (json.Unmarshal(request.Source, &source) != nil || !herSearchSourceID.MatchString(source)) ||
		needsEnabled && string(request.Enabled) != "true" && string(request.Enabled) != "false" ||
		needsDirection && (json.Unmarshal(request.Direction, &direction) != nil || direction != "up" && direction != "down") {
		return nil, "invalid_argument", invalid
	}
	enabled := string(request.Enabled) == "true"
	const unavailable = "The workspace is paused or changing."
	lease := c.mobileForegroundLease()
	if lease == nil {
		return nil, "unavailable", unavailable
	}
	if timeout <= 0 || timeout > 30*time.Second {
		timeout = 30 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	var result any
	var err error
	switch method {
	case "AndroidHerWebSearchStatus":
		result, err = c.o.ReadMobileHerWebSearch(ctx, request.MobileHerModelTarget)
	case "AndroidSetHerWebSearchEnabled":
		result, err = c.o.SetMobileHerWebSearchEnabled(ctx, request.MobileHerModelTarget, enabled)
	case "AndroidSetHerWebSearchProvider":
		result, err = c.o.SetMobileHerWebSearchProvider(ctx, request.MobileHerModelTarget, source, enabled)
	case "AndroidMoveHerWebSearchProvider":
		result, err = c.o.MoveMobileHerWebSearchProvider(ctx, request.MobileHerModelTarget, source, direction)
	case "AndroidTestHerWebSearchProvider":
		result, err = c.o.TestMobileHerWebSearchProvider(ctx, request.MobileHerModelTarget, source)
	default:
		return nil, "invalid_argument", invalid
	}
	if lease.Err() != nil {
		return nil, "unavailable", unavailable
	}
	const failure = "The Her web search operation could not be verified."
	if err != nil {
		code := connect.CodeOf(err)
		if code == connect.CodeUnimplemented {
			return nil, code.String(), "This machine does not support the requested Her web search operation."
		}
		return nil, code.String(), failure
	}
	data, err := json.Marshal(result)
	if err != nil {
		return nil, "internal", failure
	}
	return data, "", ""
}
