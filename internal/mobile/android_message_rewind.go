package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"time"
	"unicode/utf8"

	"connectrpc.com/connect"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"
)

type androidMessageRewindEnvelope struct {
	Owner   string          `json:"ownerId"`
	Device  string          `json:"deviceKeyId"`
	Request json.RawMessage `json:"request"`
}

func parseAndroidMessageRewindEnvelope(input []byte) (androidMessageRewindEnvelope, bool) {
	var envelope androidMessageRewindEnvelope
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	ok := len(input) <= 8192 && utf8.Valid(input) && decoder.Decode(&envelope) == nil && decoder.Decode(new(any)) == io.EOF &&
		envelope.Owner != "" && envelope.Device != "" && len(envelope.Request) != 0
	return envelope, ok
}

func (c *Core) androidMessageRewind(input []byte, apply bool, timeout time.Duration) ([]byte, string, string) {
	const invalid = "Select the exact message and confirm its current rewind preview."
	envelope, ok := parseAndroidMessageRewindEnvelope(input)
	if !ok {
		return nil, "invalid_argument", invalid
	}
	preview, confirmation := new(sessionv1.MessageRewindTarget), new(sessionv1.ApplyMessageRewindRequest)
	var submitted proto.Message = preview
	if apply {
		submitted = confirmation
	}
	if protojson.Unmarshal(envelope.Request, submitted) != nil {
		return nil, "invalid_argument", invalid
	}
	mode := preview.GetMode()
	if apply {
		mode = confirmation.GetTarget().GetMode()
	}
	c.mu.Lock()
	run := c.done
	running := c.cancel != nil && c.screenTransition == 0
	c.mu.Unlock()
	const unavailable = "The workspace is paused or changing."
	if !running {
		return nil, "unavailable", unavailable
	}
	if timeout <= 0 || timeout > 60*time.Second {
		timeout = 60 * time.Second
	}
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	var receipt proto.Message
	var err error
	if apply {
		receipt, err = c.o.ApplyAndroidMessageRewind(ctx, envelope.Owner, envelope.Device, confirmation)
	} else {
		receipt, err = c.o.PreviewAndroidMessageRewind(ctx, envelope.Owner, envelope.Device, preview)
	}
	if err != nil {
		switch code := connect.CodeOf(err); code {
		case connect.CodeUnimplemented:
			if mode == "both" {
				return nil, code.String(), "This machine needs a newer Hermesh to rewind both the conversation and worktree files."
			}
			if mode == "workspace" {
				return nil, code.String(), "This machine needs a newer Hermesh to restore worktree files from a message."
			}
			return nil, code.String(), "This machine needs a newer Hermesh to rewind from a message."
		case connect.CodeFailedPrecondition:
			if mode == "workspace" || mode == "both" {
				return nil, code.String(), "The session, worktree, or trusted workspace changed. Open a new restore preview."
			}
			return nil, code.String(), "The session or trusted workspace changed. Open a new rewind preview."
		default:
			return nil, code.String(), "The selected message could not be rewound."
		}
	}
	c.mu.Lock()
	running = c.cancel != nil && c.done == run && c.screenTransition == 0
	c.mu.Unlock()
	if !running {
		return nil, "unavailable", unavailable
	}
	data, err := protojson.Marshal(receipt)
	if err != nil {
		return nil, "internal", "Could not read the machine’s rewind result."
	}
	return data, "", ""
}

func (c *Core) androidMessageRewindStop(input []byte, apply bool, timeout time.Duration) ([]byte, string, string) {
	const invalid = "Select the exact message and review its active turn before requesting a stop."
	envelope, ok := parseAndroidMessageRewindEnvelope(input)
	if !ok {
		return nil, "invalid_argument", invalid
	}
	preview, confirmation := new(sessionv1.PreviewMessageRewindStopRequest), new(sessionv1.RequestMessageRewindStopRequest)
	var submitted proto.Message = preview
	if apply {
		submitted = confirmation
	}
	if protojson.Unmarshal(envelope.Request, submitted) != nil {
		return nil, "invalid_argument", invalid
	}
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
	var response proto.Message
	var err error
	if apply {
		response, err = c.o.RequestAndroidMessageRewindStop(ctx, envelope.Owner, envelope.Device, confirmation)
	} else {
		response, err = c.o.PreviewAndroidMessageRewindStop(ctx, envelope.Owner, envelope.Device, preview)
	}
	if lease.Err() != nil {
		return nil, "unavailable", unavailable
	}
	if err != nil {
		switch code := connect.CodeOf(err); code {
		case connect.CodeUnimplemented:
			return nil, code.String(), "This machine needs a newer Hermesh to stop the selected turn from its rewind preview."
		case connect.CodeFailedPrecondition:
			return nil, code.String(), "The active turn, selected message, or trusted workspace changed. Open a new stop review."
		default:
			return nil, code.String(), "The machine did not confirm the selected active turn."
		}
	}
	raw, err := protojson.Marshal(response)
	if err != nil {
		return nil, "internal", "Could not read the selected stop response."
	}
	return raw, "", ""
}
