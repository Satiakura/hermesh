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
	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"
)

func (c *Core) androidMachinePairing(input []byte, approve bool, timeout time.Duration) ([]byte, string, string) {
	var body struct {
		Owner   string `json:"ownerId"`
		Device  string `json:"deviceKeyId"`
		Request struct {
			Code    string  `json:"code"`
			Subject string  `json:"expectedSubjectId"`
			Name    *string `json:"machineName"`
		} `json:"request"`
	}
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	const invalid = "Review the exact computer and its current pairing request."
	if len(input) > 2048 || !utf8.Valid(input) || decoder.Decode(&body) != nil || decoder.Decode(new(any)) != io.EOF ||
		body.Owner == "" || body.Device == "" || body.Request.Code == "" || body.Request.Subject == "" ||
		approve != (body.Request.Name != nil) {
		return nil, "invalid_argument", invalid
	}
	const unavailable = "The workspace is paused or changing."
	lease := c.mobileForegroundLease()
	if lease == nil {
		return nil, "unavailable", unavailable
	}
	if timeout <= 0 || timeout > 2*time.Minute {
		timeout = 2 * time.Minute
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	target := owner.AndroidMachinePairingTarget{Owner: body.Owner, Device: body.Device,
		Code: body.Request.Code, Subject: body.Request.Subject}
	var result proto.Message
	var err error
	if approve {
		result, err = c.o.ApproveAndroidMachinePairing(ctx, target, *body.Request.Name)
	} else {
		result, err = c.o.PreviewAndroidMachinePairing(ctx, target)
	}
	if err != nil {
		return nil, connect.CodeOf(err).String(), "The computer's pairing request could not be verified or approved."
	}
	if lease.Err() != nil {
		return nil, "unavailable", unavailable
	}
	data, err := protojson.Marshal(result)
	if err != nil {
		return nil, "internal", invalid
	}
	return data, "", ""
}
