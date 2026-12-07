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

func (c *Core) herPermissionModeRequest(restore bool, input []byte, timeout time.Duration) ([]byte, string, string) {
	var request struct {
		owner.MobileHerReviewTarget
		ExpectedMode json.RawMessage `json:"expectedMode"`
		Mode         json.RawMessage `json:"mode"`
	}
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	var expected, next string
	if len(input) > 1536 || !utf8.Valid(input) || decoder.Decode(&request) != nil ||
		decoder.Decode(new(any)) != io.EOF || !request.Valid() ||
		restore && (json.Unmarshal(request.ExpectedMode, &expected) != nil ||
			!herhost.ValidHerPermissionMode(expected) || expected == "manual" ||
			json.Unmarshal(request.Mode, &next) != nil || next != "manual") ||
		!restore && (request.ExpectedMode != nil || request.Mode != nil) {
		return nil, "invalid_argument", "Select an attached Her conversation and the Ask Me permission mode."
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
	var result *owner.MobileHerPermissionStatus
	var err error
	if restore {
		result, err = c.o.RestoreMobileHerPermissionMode(ctx, lease, request.MobileHerReviewTarget, expected)
	} else {
		result, err = c.o.ReadMobileHerPermissionMode(ctx, lease, request.MobileHerReviewTarget)
	}
	if lease.Err() != nil {
		return nil, "unavailable", paused
	}
	const failed = "Could not verify the Her permission mode. Refresh before trying again."
	if err != nil {
		code := connect.CodeOf(err)
		if code == connect.CodeUnimplemented {
			return nil, code.String(), "This computer does not support reviewed permission mode changes."
		}
		return nil, code.String(), failed
	}
	data, err := json.Marshal(result)
	if err != nil {
		return nil, "internal", failed
	}
	return data, "", ""
}
