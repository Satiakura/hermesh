package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"time"
	"unicode/utf8"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/encoding/protojson"

	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
)

func (c *Core) androidAnswerCodingQuestion(payload []byte, timeout time.Duration) ([]byte, string, string) {
	var args struct {
		Owner   string          `json:"ownerId"`
		Device  string          `json:"deviceKeyId"`
		Request json.RawMessage `json:"request"`
	}
	const invalid = "Select the exact coding question and enter ordinary answers."
	decoder := json.NewDecoder(bytes.NewReader(payload))
	decoder.DisallowUnknownFields()
	var req sessionv1.AnswerCodingQuestionRequest
	if len(payload) > 64<<10 || !utf8.Valid(payload) || decoder.Decode(&args) != nil ||
		decoder.Decode(new(any)) != io.EOF || args.Owner == "" || args.Device == "" ||
		protojson.Unmarshal(args.Request, &req) != nil {
		return nil, "invalid_argument", invalid
	}
	const paused = "The workspace is paused or changing."
	lease := c.mobileForegroundLease()
	if lease == nil || lease.Err() != nil {
		return nil, "unavailable", paused
	}
	if timeout <= 0 || timeout > 25*time.Second {
		timeout = 25 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	reply, err := c.o.AnswerAndroidCodingQuestion(ctx, args.Owner, args.Device, &req)
	if lease.Err() != nil {
		return nil, "unavailable", paused
	}
	if err != nil {
		switch code := connect.CodeOf(err); code {
		case connect.CodeInvalidArgument:
			return nil, code.String(), invalid
		case connect.CodeUnimplemented:
			return nil, code.String(), "Update Hermesh on this computer to answer here."
		case connect.CodeFailedPrecondition, connect.CodeNotFound, connect.CodeAborted:
			return nil, code.String(), "The question or its available answers changed."
		default:
			return nil, code.String(), "Could not confirm the answer. Recheck the question before trying again."
		}
	}
	data, err := protojson.Marshal(reply)
	if err != nil {
		return nil, "internal", "Could not read the execution machine’s confirmation."
	}
	return data, "", ""
}
