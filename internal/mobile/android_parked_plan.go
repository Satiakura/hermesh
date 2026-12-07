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

func (c *Core) androidApproveCodingPlan(payload []byte, timeout time.Duration) ([]byte, string, string) {
	const invalid = "Select the exact coding plan before approving it."
	if len(payload) > 4<<10 || !utf8.Valid(payload) {
		return nil, "invalid_argument", invalid
	}
	decoder := json.NewDecoder(bytes.NewReader(payload))
	var owner, device string
	var request json.RawMessage
	fields := map[string]any{"ownerId": &owner, "deviceKeyId": &device, "request": &request}
	if open, err := decoder.Token(); err != nil || open != json.Delim('{') {
		return nil, "invalid_argument", invalid
	}
	for decoder.More() {
		key, err := decoder.Token()
		name, valid := key.(string)
		field := fields[name]
		if err != nil || !valid || field == nil || decoder.Decode(field) != nil {
			return nil, "invalid_argument", invalid
		}
		delete(fields, name)
	}
	var req sessionv1.ApproveCodingPlanRequest
	if close, err := decoder.Token(); err != nil || close != json.Delim('}') || len(fields) != 0 ||
		decoder.Decode(new(any)) != io.EOF || owner == "" || device == "" || protojson.Unmarshal(request, &req) != nil {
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
	reply, err := c.o.ApproveAndroidCodingPlan(ctx, owner, device, &req)
	if lease.Err() != nil {
		return nil, "unavailable", paused
	}
	if err != nil {
		switch code := connect.CodeOf(err); code {
		case connect.CodeInvalidArgument:
			return nil, code.String(), invalid
		case connect.CodeUnimplemented:
			return nil, code.String(), "Update Hermesh on this computer to approve this plan here."
		case connect.CodeFailedPrecondition, connect.CodeNotFound, connect.CodeAborted:
			return nil, code.String(), "The plan or its coding turn changed. Review it again."
		default:
			return nil, code.String(), "Could not confirm plan approval. Recheck the task before trying again."
		}
	}
	data, err := protojson.Marshal(reply)
	if err != nil {
		return nil, "internal", "Could not read the execution machine’s confirmation."
	}
	return data, "", ""
}
