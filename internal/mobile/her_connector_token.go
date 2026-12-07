package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"time"

	"github.com/hermeshai/hermesh/internal/owner"
)

// Keep the token out of the lifetime metadata and JSON RPC dispatcher. The
// private Android request consists of a JSON descriptor, newline and bearer bytes.
func (c *Core) connectorTokenRequest(input []byte) ([]byte, string, string) {
	defer clear(input)
	header, token, found := bytes.Cut(input, []byte{'\n'})
	var request struct {
		ID string
		owner.MobileHerConnectorTokenTarget
	}
	decoder := json.NewDecoder(bytes.NewReader(header))
	decoder.DisallowUnknownFields()
	if !found || len(header) > 1536 || len(token) == 0 || len(token) > 4096 ||
		decoder.Decode(&request) != nil || decoder.Decode(new(any)) != io.EOF ||
		!connectorOperationID.MatchString(request.ID) {
		return nil, "invalid_argument", "Invalid connector setup."
	}
	c.mu.Lock()
	if c.connectorAuth != nil || c.cancel == nil || c.screenTransition != 0 {
		c.mu.Unlock()
		return nil, "failed_precondition", "A connector operation is already active or the workspace is paused."
	}
	ctx, cancel := context.WithTimeout(context.Background(), 65*time.Second)
	op := &mobileConnectorOp{id: request.ID, cancel: cancel}
	c.connectorAuth = op
	c.mu.Unlock()
	defer func() {
		c.mu.Lock()
		if c.connectorAuth == op {
			c.closeConnectorAuthLocked()
		}
		c.mu.Unlock()
	}()
	err := c.o.AddMobileHerConnectorToken(ctx, request.MobileHerConnectorTokenTarget, token)
	if err != nil {
		return nil, "failed_precondition", "Could not verify or save the connector."
	}
	return []byte(`{"saved":true}`), "", ""
}
