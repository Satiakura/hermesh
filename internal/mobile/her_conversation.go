package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"time"

	"connectrpc.com/connect"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/owner"
	"google.golang.org/protobuf/encoding/protojson"
)

func (c *Core) herConversationRequest(input []byte, timeout time.Duration) ([]byte, string, string) {
	var req struct {
		owner.MobileHerConversationTarget
		Before json.RawMessage
	}
	const invalid = "Invalid Her conversation request."
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	if len(input) > 3072 || decoder.Decode(&req) != nil || decoder.Decode(new(any)) != io.EOF {
		return nil, "invalid_argument", invalid
	}
	var before *sessionv1.SessionCursor
	if req.Action == "archived" {
		if req.Session != "" || req.Title != "" || req.Command != "" {
			return nil, "invalid_argument", invalid
		}
		if len(req.Before) > 0 {
			before = new(sessionv1.SessionCursor)
			if protojson.Unmarshal(req.Before, before) != nil || !before.GetUpdatedAt().IsValid() ||
				before.GetSessionId() == "" || len(before.GetSessionId()) > 128 {
				return nil, "invalid_argument", invalid
			}
		}
	} else if len(req.Before) > 0 || req.Session == "" ||
		(req.Action == "read" && (req.Title != "" || req.Command != "")) ||
		(req.Action == "rename" && (req.Title == "" || len(req.Title) > 640 || req.Command == "")) ||
		((req.Action == "archive" || req.Action == "restore") && (req.Title != "" || req.Command == "")) ||
		(req.Action != "read" && req.Action != "rename" && req.Action != "archive" && req.Action != "restore") {
		return nil, "invalid_argument", invalid
	}
	c.mu.Lock()
	running := c.cancel != nil && c.screenTransition == 0
	c.mu.Unlock()
	if !running {
		return nil, "unavailable", "The workspace is paused."
	}
	if timeout <= 0 || timeout > 20*time.Second {
		timeout = 20 * time.Second
	}
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	result, err := c.o.MobileHerConversation(ctx, req.MobileHerConversationTarget, before)
	if err != nil {
		switch connect.CodeOf(err) {
		case connect.CodeNotFound:
			return nil, "not_found", "Her conversation unavailable."
		case connect.CodeFailedPrecondition:
			return nil, "failed_precondition", "The conversation or trusted workspace changed."
		default:
			return nil, connect.CodeOf(err).String(), "Could not complete the Her conversation request."
		}
	}
	data, err := protojson.Marshal(result)
	if err != nil {
		return nil, "internal", "Could not read the Her conversation result."
	}
	return data, "", ""
}
