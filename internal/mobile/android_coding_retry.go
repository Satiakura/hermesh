package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"time"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/encoding/protojson"
)

func (c *Core) retryAndroidSessionTurn(payload []byte, timeout time.Duration) ([]byte, string, string) {
	var envelope struct {
		Owner   string `json:"ownerId"`
		Device  string `json:"deviceKeyId"`
		Request struct {
			Machine string `json:"machineId"`
			Session string `json:"sessionId"`
			Run     string `json:"runId"`
			Locale  string `json:"locale"`
		} `json:"request"`
	}
	decoder := json.NewDecoder(bytes.NewReader(payload))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(&envelope); err != nil || decoder.Decode(&struct{}{}) != io.EOF {
		return nil, "invalid_argument", "only the trusted workspace and failed coding turn may be supplied"
	}
	if timeout <= 0 {
		timeout = 35 * time.Second
	}
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	r := envelope.Request
	response, err := c.o.RetryAndroidSessionTurn(ctx, envelope.Owner, envelope.Device, r.Machine, r.Session, r.Run, r.Locale)
	if err != nil {
		var rpcError *connect.Error
		if errors.As(err, &rpcError) {
			return nil, rpcError.Code().String(), rpcError.Message()
		}
		return nil, "unavailable", "the execution machine did not confirm the retry"
	}
	result, err := protojson.Marshal(response)
	if err != nil {
		return nil, "internal", "could not read the retry receipt"
	}
	return result, "", ""
}
