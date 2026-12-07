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

func (c *Core) forkAndroidFromMessage(payload []byte, timeout time.Duration) ([]byte, string, string) {
	var envelope struct {
		Owner   string `json:"ownerId"`
		Device  string `json:"deviceKeyId"`
		Request struct {
			Machine string `json:"machineId"`
			Session string `json:"sessionId"`
			Item    string `json:"itemId"`
			Run     string `json:"runId"`
			Command string `json:"commandId"`
			Seq     uint64 `json:"itemSeq"`
		} `json:"request"`
	}
	decoder := json.NewDecoder(bytes.NewReader(payload))
	decoder.DisallowUnknownFields()
	if len(payload) > 8<<10 || decoder.Decode(&envelope) != nil || decoder.Decode(&struct{}{}) != io.EOF {
		return nil, "invalid_argument", "only the trusted workspace and exact source message may be supplied"
	}
	if timeout <= 0 {
		timeout = 60 * time.Second
	}
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	r := envelope.Request
	fork, err := c.o.ForkAndroidFromMessage(ctx, envelope.Owner, envelope.Device, r.Machine, r.Session, r.Item, r.Run, r.Command, r.Seq)
	if err != nil {
		var rpcError *connect.Error
		if errors.As(err, &rpcError) {
			return nil, rpcError.Code().String(), rpcError.Message()
		}
		return nil, "unavailable", "the execution machine did not confirm a fork"
	}
	session, err := protojson.Marshal(fork.Session)
	if err != nil {
		return nil, "internal", "could not read the fork receipt"
	}
	result, err := json.Marshal(struct {
		Session json.RawMessage `json:"session"`
		Item    string          `json:"sourceItemId"`
		Before  uint32          `json:"beforeRunOrdinal"`
		Draft   string          `json:"draftText"`
	}{session, fork.SourceItemID, fork.BeforeRunOrdinal, fork.DraftText})
	if err != nil {
		return nil, "internal", "could not read the fork receipt"
	}
	return result, "", ""
}
