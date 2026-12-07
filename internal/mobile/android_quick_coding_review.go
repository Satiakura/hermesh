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
)

func (c *Core) androidReviewCodingQuickAnswer(input []byte, timeout time.Duration) ([]byte, string, string) {
	var req struct {
		Owner   string `json:"ownerId"`
		Device  string `json:"deviceKeyId"`
		Machine string `json:"machineId"`
		Session string `json:"sessionId"`
		Request string `json:"requestId"`
	}
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	const invalid = "Select the exact coding question."
	if len(input) > 1024 || !utf8.Valid(input) || decoder.Decode(&req) != nil ||
		decoder.Decode(new(any)) != io.EOF || !owner.ValidAndroidQuickCodingReview(req.Owner, req.Device, req.Machine, req.Session, req.Request) {
		return nil, "invalid_argument", invalid
	}
	const paused = "The workspace is paused or changing."
	lease := c.mobileForegroundLease()
	if lease == nil || lease.Err() != nil {
		return nil, "unavailable", paused
	}
	if timeout <= 0 || timeout > 12*time.Second {
		timeout = 12 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	session, err := c.o.ReviewAndroidQuickCodingQuestion(ctx, req.Owner, req.Device, req.Machine, req.Session, req.Request)
	if lease.Err() != nil {
		return nil, "unavailable", paused
	}
	if err != nil {
		return nil, connect.CodeOf(err).String(), "The question is no longer available to answer here."
	}
	data, err := protojson.Marshal(session)
	if err != nil {
		return nil, "internal", "Could not read the coding question."
	}
	result, err := json.Marshal(struct {
		Session json.RawMessage `json:"session"`
	}{data})
	if err != nil {
		return nil, "internal", "Could not read the coding question."
	}
	if lease.Err() != nil {
		return nil, "unavailable", paused
	}
	return result, "", ""
}
