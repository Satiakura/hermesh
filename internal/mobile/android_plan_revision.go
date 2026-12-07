package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"time"
	"unicode/utf8"

	"connectrpc.com/connect"
	"github.com/hermeshai/hermesh/internal/owner"
	"google.golang.org/protobuf/encoding/protojson"
)

func (c *Core) respondAndroidInlinePlan(payload []byte, timeout time.Duration) ([]byte, string, string) {
	var envelope struct {
		Owner   string                         `json:"ownerId"`
		Device  string                         `json:"deviceKeyId"`
		Request owner.AndroidInlinePlanRequest `json:"request"`
	}
	decoder := json.NewDecoder(bytes.NewReader(payload))
	decoder.DisallowUnknownFields()
	if len(payload) > 32<<10 || !utf8.Valid(payload) || decoder.Decode(&envelope) != nil ||
		decoder.Decode(&struct{}{}) != io.EOF || envelope.Owner == "" || envelope.Device == "" || !envelope.Request.Valid() {
		return nil, "invalid_argument", "only the exact reviewed plan action and trusted workspace may be supplied"
	}
	const paused = "the workspace is paused or changing"
	lease := c.mobileForegroundLease()
	if lease == nil {
		return nil, "unavailable", paused
	}
	if timeout <= 0 || timeout > 25*time.Second {
		timeout = 25 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	receipt, err := c.o.RespondAndroidInlinePlan(ctx, envelope.Owner, envelope.Device, envelope.Request)
	if lease.Err() != nil {
		return nil, "unavailable", paused
	}
	if err != nil {
		return nil, connect.CodeOf(err).String(), "the execution machine did not confirm the reviewed plan action"
	}
	result, err := protojson.Marshal(receipt)
	if err != nil {
		return nil, "internal", "could not read the reviewed plan receipt"
	}
	return result, "", ""
}

func (c *Core) reviseAndroidSessionPlan(payload []byte, timeout time.Duration) ([]byte, string, string) {
	var envelope struct {
		Owner   string `json:"ownerId"`
		Device  string `json:"deviceKeyId"`
		Request struct {
			Machine  string `json:"machineId"`
			Session  string `json:"sessionId"`
			ID       string `json:"requestId"`
			Command  string `json:"commandId"`
			Feedback string `json:"feedback"`
		} `json:"request"`
	}
	decoder := json.NewDecoder(bytes.NewReader(payload))
	decoder.DisallowUnknownFields()
	if len(payload) > 32<<10 || !utf8.Valid(payload) || decoder.Decode(&envelope) != nil || decoder.Decode(&struct{}{}) != io.EOF {
		return nil, "invalid_argument", "only the trusted workspace, plan request, and feedback may be supplied"
	}
	if timeout <= 0 {
		timeout = 25 * time.Second
	}
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	r := envelope.Request
	receipt, err := c.o.ReviseAndroidSessionPlan(ctx, envelope.Owner, envelope.Device, r.Machine, r.Session, r.ID, r.Command, r.Feedback)
	if err != nil {
		var rpcError *connect.Error
		if errors.As(err, &rpcError) {
			return nil, rpcError.Code().String(), rpcError.Message()
		}
		return nil, "unavailable", "the execution machine did not confirm the plan feedback"
	}
	result, err := protojson.Marshal(receipt)
	if err != nil {
		return nil, "internal", "could not read the plan feedback receipt"
	}
	return result, "", ""
}
