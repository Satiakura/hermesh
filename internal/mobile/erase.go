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

	"github.com/hermeshai/hermesh/gen/go/hermesh/local/v1/localv1connect"
)

const scopedEraseRequired = "workspace reset requires the scoped Android flow"

func unscopedErase(path string) bool {
	switch path {
	case localv1connect.LocalServiceEraseStatusProcedure, localv1connect.LocalServiceEraseEverythingProcedure,
		localv1connect.LocalServiceFinishEraseProcedure:
		return true
	}
	return false
}

func (c *Core) eraseRequest(method string, body []byte, timeout time.Duration) ([]byte, string, string) {
	var req struct {
		Owner   string `json:"ownerId"`
		Device  string `json:"deviceKeyId"`
		Request *struct {
			Confirmation *string `json:"confirmation"`
			ID           string  `json:"eraseId"`
		} `json:"request"`
	}
	d := json.NewDecoder(bytes.NewReader(body))
	d.DisallowUnknownFields()
	if len(body) > 4096 || d.Decode(&req) != nil || d.Decode(new(any)) != io.EOF || req.Request == nil {
		return nil, "invalid_argument", "the trusted workspace and reset request are required"
	}
	if timeout <= 0 {
		timeout = 10 * time.Second
	}
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	scope, err := c.o.EraseForDevice(req.Owner, req.Device)
	if err != nil {
		return eraseFailure(err)
	}
	switch method {
	case "EraseStatusScoped":
		if req.Request.Confirmation != nil {
			return nil, "invalid_argument", "confirmation is not part of a reset preview"
		}
		status, confirmation, id, err := scope.Status(ctx, req.Request.ID)
		if err != nil {
			return eraseFailure(err)
		}
		raw, err := protojson.Marshal(status)
		if err != nil {
			return eraseFailure(err)
		}
		var fields map[string]any
		if err := json.Unmarshal(raw, &fields); err != nil {
			return eraseFailure(err)
		}
		if confirmation != "" {
			fields["confirmationText"] = confirmation
		}
		if id != "" {
			fields["eraseId"] = id
		}
		out, err := json.Marshal(fields)
		if err != nil {
			return eraseFailure(err)
		}
		return out, "", ""
	case "EraseEverythingScoped":
		if req.Request.Confirmation == nil || req.Request.ID != "" {
			return nil, "invalid_argument", "the typed reset confirmation is required"
		}
		id, err := scope.Submit(ctx, *req.Request.Confirmation)
		if err != nil {
			return eraseFailure(err)
		}
		out, err := json.Marshal(map[string]string{"eraseId": id})
		if err != nil {
			return eraseFailure(err)
		}
		return out, "", ""
	case "FinishEraseScoped":
		if req.Request.ID == "" || req.Request.Confirmation != nil {
			return nil, "invalid_argument", "the acknowledged reset id is required"
		}
		c.mu.Lock()
		c.screenTransition++
		c.closeScreenLocked()
		c.closeConnectorAuthLocked()
		c.closeHerDeliveryLocked()
		c.mu.Unlock()
		defer func() {
			c.mu.Lock()
			c.screenTransition--
			c.mu.Unlock()
		}()
		if err := scope.Finish(ctx, req.Request.ID); err != nil {
			return eraseFailure(err)
		}
		return []byte(`{}`), "", ""
	}
	return nil, "unimplemented", "unsupported reset request"
}

func eraseFailure(err error) ([]byte, string, string) {
	var connectErr *connect.Error
	if errors.As(err, &connectErr) {
		return nil, connectErr.Code().String(), connectErr.Message()
	}
	return nil, connect.CodeOf(err).String(), err.Error()
}
