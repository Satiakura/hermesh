package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"time"

	"connectrpc.com/connect"
	"github.com/hermeshai/hermesh/internal/owner"
)

type mobileHerChatGPTRequest struct {
	ID string `json:"id"`
	owner.MobileHerChatGPTTarget
}

func (c *Core) herChatGPTRequest(method string, input []byte) ([]byte, string, string) {
	var req mobileHerChatGPTRequest
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	if len(input) > 512 || decoder.Decode(&req) != nil || decoder.Decode(new(any)) != io.EOF ||
		!connectorOperationID.MatchString(req.ID) || req.Owner == "" || req.Device == "" || req.Machine == "" {
		return nil, "invalid_argument", "The reviewed ChatGPT sign-in is required."
	}
	c.mu.Lock()
	op := c.connectorAuth
	switch method {
	case "AndroidHerChatGPTCancel":
		if op != nil && op.chatGPTScope == req {
			c.closeConnectorAuthLocked()
		}
		c.mu.Unlock()
		return []byte("{}"), "", ""
	case "AndroidHerChatGPTPoll":
		if op == nil || op.chatGPTScope != req || op.chatGPT == nil || op.polling {
			c.mu.Unlock()
			return nil, "failed_precondition", "This ChatGPT sign-in is no longer active."
		}
		op.polling = true
		c.mu.Unlock()
		ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
		pending, err := op.chatGPT.Wait(ctx)
		cancel()
		c.mu.Lock()
		if c.connectorAuth != op {
			c.mu.Unlock()
			return nil, "cancelled", "ChatGPT sign-in ended."
		}
		op.polling = false
		if !pending {
			c.closeConnectorAuthLocked()
		}
		c.mu.Unlock()
		if err != nil {
			return nil, connect.CodeOf(err).String(), "Could not finish ChatGPT sign-in."
		}
		if pending {
			return []byte(`{"pending":true}`), "", ""
		}
		return []byte(`{"connected":true}`), "", ""
	case "AndroidHerChatGPTBegin":
		if op != nil || c.cancel == nil || c.screenTransition != 0 {
			c.mu.Unlock()
			return nil, "failed_precondition", "Another sign-in is active or the workspace is paused."
		}
	default:
		c.mu.Unlock()
		return nil, "invalid_argument", "Unknown ChatGPT sign-in operation."
	}
	lifetime, stop := context.WithTimeout(context.Background(), 5*time.Minute)
	op = &mobileConnectorOp{cancel: stop, chatGPTScope: req}
	c.connectorAuth = op
	c.mu.Unlock()
	release := func() {
		c.mu.Lock()
		if c.connectorAuth == op {
			c.closeConnectorAuthLocked()
		}
		c.mu.Unlock()
	}
	go func() {
		<-lifetime.Done()
		release()
	}()
	keep := false
	defer func() {
		if !keep {
			release()
		}
	}()
	ctx, cancel := context.WithTimeout(lifetime, 35*time.Second)
	defer cancel()
	login, page, err := c.o.BeginMobileHerChatGPT(ctx, lifetime, req.MobileHerChatGPTTarget)
	if err != nil {
		return nil, connect.CodeOf(err).String(), "Could not start ChatGPT sign-in."
	}
	c.mu.Lock()
	if c.connectorAuth != op {
		c.mu.Unlock()
		login.Close()
		return nil, "cancelled", "ChatGPT sign-in ended."
	}
	op.chatGPT = login
	keep = true
	c.mu.Unlock()
	data, _ := json.Marshal(map[string]string{"page": page})
	return data, "", ""
}
