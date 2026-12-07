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

func (c *Core) herQueuedConversationRequest(discard bool, data []byte, timeout time.Duration) ([]byte, string, string) {
	const unavailable = "The original queued Her conversation isn't available."
	var req owner.MobileQueuedHerTarget
	dec := json.NewDecoder(bytes.NewReader(data))
	dec.DisallowUnknownFields()
	if len(data) > 1024 || !utf8.Valid(data) || dec.Decode(&req) != nil ||
		dec.Decode(new(any)) != io.EOF || !req.Valid() {
		return nil, "invalid_argument", "The exact workspace, device, computer and queued Her conversation are required."
	}
	lease := c.mobileForegroundLease()
	if lease == nil || lease.Err() != nil {
		return nil, "unavailable", unavailable
	}
	if timeout <= 0 || timeout > 5*time.Second {
		timeout = 5 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	var result []byte
	var err error
	if discard {
		var reply *owner.MobileQueuedHerDiscard
		reply, err = c.o.MobileDiscardQueuedHer(ctx, req)
		if err == nil {
			result, err = json.Marshal(reply)
		}
	} else {
		var reply *owner.MobileQueuedHerDisplay
		reply, err = c.o.MobileReadQueuedHer(ctx, req)
		if err == nil {
			var session []byte
			session, err = protojson.Marshal(reply.Session)
			if err == nil {
				result, err = json.Marshal(struct {
					Session json.RawMessage               `json:"session"`
					Pending *owner.MobileQueuedHerPending `json:"pending,omitempty"`
				}{Session: session, Pending: reply.Pending})
			}
		}
	}
	if ctx.Err() != nil {
		return nil, "unavailable", unavailable
	}
	if err != nil {
		return nil, connect.CodeOf(err).String(), unavailable
	}
	return result, "", ""
}

func (c *Core) herQueuedAttachmentRequest(data []byte, timeout time.Duration) ([]byte, string, string) {
	const (
		invalid     = "Select the exact queued Her attachment again."
		unavailable = "The queued Her attachment isn't available on this phone."
	)
	if len(data) > 1024 || !utf8.Valid(data) {
		return nil, "invalid_argument", invalid
	}
	var target owner.MobileQueuedHerTarget
	var index *int
	fields := map[string]any{
		"owner": &target.Owner, "device": &target.Device, "machine": &target.Machine, "session": &target.Session, "index": &index,
	}
	dec := json.NewDecoder(bytes.NewReader(data))
	if tok, err := dec.Token(); err != nil || tok != json.Delim('{') {
		return nil, "invalid_argument", invalid
	}
	for dec.More() {
		key, err := dec.Token()
		name, ok := key.(string)
		dst := fields[name]
		if err != nil || !ok || dst == nil || dec.Decode(dst) != nil {
			return nil, "invalid_argument", invalid
		}
		delete(fields, name)
	}
	if tok, err := dec.Token(); err != nil || tok != json.Delim('}') || len(fields) != 0 ||
		dec.Decode(new(any)) != io.EOF || !target.Valid() || index == nil || *index < 0 || *index >= 10 {
		return nil, "invalid_argument", invalid
	}
	lease := c.mobileForegroundLease()
	if lease == nil || lease.Err() != nil {
		return nil, "unavailable", unavailable
	}
	if timeout <= 0 || timeout > 5*time.Second {
		timeout = 5 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	reply, err := c.o.MobileReadQueuedHerAttachment(ctx, target, *index)
	if ctx.Err() != nil {
		return nil, "unavailable", unavailable
	}
	if err != nil {
		return nil, connect.CodeOf(err).String(), unavailable
	}
	result, err := protojson.Marshal(reply)
	if ctx.Err() != nil {
		return nil, "unavailable", unavailable
	}
	if err != nil {
		return nil, "internal", unavailable
	}
	return result, "", ""
}
