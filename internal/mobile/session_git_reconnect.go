package mobile

import (
	"bytes"
	"encoding/json"
	"io"
	"unicode/utf8"

	"connectrpc.com/connect"
)

func (c *Core) androidReconnectSessionGit(input []byte) ([]byte, string, string) {
	var target struct {
		Owner  string `json:"ownerId"`
		Device string `json:"deviceKeyId"`
	}
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	if len(input) > 256 || !utf8.Valid(input) || decoder.Decode(&target) != nil ||
		decoder.Decode(new(any)) != io.EOF || target.Owner == "" || target.Device == "" {
		return nil, "invalid_argument", "The trusted workspace and device are required."
	}
	lease := c.mobileForegroundLease()
	if lease == nil {
		return nil, "unavailable", "The workspace is paused or changing."
	}
	if err := c.o.ReconnectForMobileGitRefresh(lease, target.Owner, target.Device); err != nil {
		return nil, connect.CodeOf(err).String(), "The trusted workspace is no longer available."
	}
	return []byte(`{}`), "", ""
}
