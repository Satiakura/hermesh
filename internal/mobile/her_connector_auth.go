package mobile

import (
	"context"
	"encoding/json"
	"regexp"
	"time"

	"github.com/hermeshai/hermesh/internal/owner"
)

var connectorOperationID = regexp.MustCompile(`^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$`)

type mobileConnectorOp struct {
	id           string
	cancel       context.CancelFunc
	login        *owner.MobileHerConnectorLogin
	polling      bool
	chatGPT      *owner.MobileHerChatGPTLogin
	chatGPTScope mobileHerChatGPTRequest
}

func (c *Core) closeConnectorAuthLocked() {
	if c.connectorAuth != nil {
		c.connectorAuth.cancel()
		c.connectorAuth = nil
	}
}

func (c *Core) connectorRequest(method string, input []byte) ([]byte, string, string) {
	var req struct{ ID, Owner, Machine, Name, Origin, Scope string }
	if len(input) > 2048 || json.Unmarshal(input, &req) != nil || !connectorOperationID.MatchString(req.ID) {
		return nil, "invalid_argument", "Invalid connector operation."
	}
	c.mu.Lock()
	op := c.connectorAuth
	switch method {
	case "AndroidConnectorCancel":
		if op != nil && op.chatGPTScope.ID == "" && req.ID == op.id {
			c.closeConnectorAuthLocked()
		}
		c.mu.Unlock()
		return []byte("{}"), "", ""
	case "AndroidConnectorPoll":
		if op == nil || op.id != req.ID || op.login == nil || op.polling {
			c.mu.Unlock()
			return nil, "failed_precondition", "This connector sign-in is no longer active."
		}
		op.polling = true
		c.mu.Unlock()
		ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
		pending, err := op.login.Wait(ctx)
		cancel()
		c.mu.Lock()
		if c.connectorAuth != op {
			c.mu.Unlock()
			return nil, "cancelled", "Connector sign-in ended."
		}
		op.polling = false
		if !pending {
			c.closeConnectorAuthLocked()
		}
		c.mu.Unlock()
		if err != nil {
			return nil, "failed_precondition", "Could not finish connecting. Check the provider or try again."
		}
		if pending {
			return []byte(`{"pending":true}`), "", ""
		}
		return []byte(`{"connected":true}`), "", ""
	default:
		if op != nil || c.cancel == nil || c.screenTransition != 0 {
			c.mu.Unlock()
			return nil, "failed_precondition", "A connector operation is already active or the workspace is paused."
		}
	}
	lifetime, end := context.WithTimeout(context.Background(), 6*time.Minute)
	op = &mobileConnectorOp{id: req.ID, cancel: end}
	c.connectorAuth = op
	c.mu.Unlock()
	go func() {
		<-lifetime.Done()
		c.mu.Lock()
		if c.connectorAuth == op {
			c.closeConnectorAuthLocked()
		}
		c.mu.Unlock()
	}()
	keeping := false
	defer func() {
		if !keeping {
			c.mu.Lock()
			if c.connectorAuth == op {
				c.closeConnectorAuthLocked()
			}
			c.mu.Unlock()
		}
	}()
	ctx, cancel := context.WithTimeout(lifetime, 65*time.Second)
	defer cancel()
	target, err := c.o.FindMobileHerConnector(ctx, req.Owner, req.Machine, req.Name, req.Origin, req.Scope)
	if err != nil {
		return nil, "failed_precondition", "The connector changed or is not available on this computer."
	}
	if method == "AndroidConnectorSignOut" {
		if target.SignOut(ctx) != nil {
			return nil, "failed_precondition", "Could not sign out of this connector."
		}
		return []byte("{}"), "", ""
	}
	login, page, err := target.Begin(ctx, lifetime)
	if err != nil {
		return nil, "failed_precondition", "Could not start the connector's browser sign-in."
	}
	c.mu.Lock()
	if c.connectorAuth != op {
		c.mu.Unlock()
		login.Close()
		return nil, "cancelled", "Connector sign-in ended."
	}
	op.login = login
	keeping = true
	c.mu.Unlock()
	data, _ := json.Marshal(map[string]string{"page": page})
	return data, "", ""
}
