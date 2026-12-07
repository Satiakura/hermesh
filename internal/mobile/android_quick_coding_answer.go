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
	"github.com/hermeshai/hermesh/internal/owner"
	"google.golang.org/protobuf/encoding/protojson"
)

func (c *Core) androidSubmitCodingQuickAnswer(payload []byte, timeout time.Duration) ([]byte, string, string) {
	var args struct {
		Owner   string          `json:"ownerId"`
		Device  string          `json:"deviceKeyId"`
		Request json.RawMessage `json:"request"`
	}
	const invalid = "Select the exact coding question and one listed option."
	decoder := json.NewDecoder(bytes.NewReader(payload))
	decoder.DisallowUnknownFields()
	if len(payload) > 8192 || !utf8.Valid(payload) || decoder.Decode(&args) != nil ||
		decoder.Decode(new(any)) != io.EOF || args.Owner == "" || args.Device == "" {
		return nil, "invalid_argument", invalid
	}
	var req sessionv1.AnswerQuickCodingQuestionRequest
	if protojson.Unmarshal(args.Request, &req) != nil || !owner.ValidAndroidQuickCodingAnswer(&req) {
		return nil, "invalid_argument", invalid
	}

	const paused = "The workspace is paused or changing."
	lease := c.mobileForegroundLease()
	if lease == nil {
		return nil, "unavailable", paused
	}
	if timeout <= 0 || timeout > 35*time.Second {
		timeout = 35 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	reply, err := c.o.AnswerAndroidQuickCodingQuestion(ctx, args.Owner, args.Device, &req)
	if lease.Err() != nil {
		return nil, "unavailable", paused
	}
	if err != nil {
		switch code := connect.CodeOf(err); code {
		case connect.CodeUnimplemented:
			return nil, code.String(), "Update Hermesh on this computer to answer here, or open the coding session."
		case connect.CodeFailedPrecondition, connect.CodeNotFound, connect.CodeAborted:
			return nil, code.String(), "The question changed. Open the coding session to check its current state."
		default:
			return nil, code.String(), "Could not confirm the answer. Check the coding session before trying again."
		}
	}
	data, err := protojson.Marshal(reply)
	if err != nil {
		return nil, "internal", "Could not read the execution machine’s confirmation."
	}
	return data, "", ""
}
