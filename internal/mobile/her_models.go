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

func (c *Core) herModelsRequest(input []byte, timeout time.Duration) ([]byte, string, string) {
	var target owner.MobileHerModelTarget
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	if len(input) > 512 || decoder.Decode(&target) != nil || decoder.Decode(new(any)) != io.EOF ||
		target.Owner == "" || target.Device == "" || target.Machine == "" {
		return nil, "invalid_argument", "A trusted Her environment is required."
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
	result, err := c.o.ReadMobileHerModels(ctx, target)
	if err != nil {
		return nil, connect.CodeOf(err).String(), "Could not read model providers."
	}
	data, _ := json.Marshal(result)
	return data, "", ""
}

func (c *Core) herModelVisibilityRequest(input []byte, timeout time.Duration) ([]byte, string, string) {
	var request struct {
		owner.MobileHerModelTarget
		VisibilityRef string `json:"visibilityRef"`
		ExpectedShown *bool  `json:"expectedShown"`
		Shown         *bool  `json:"shown"`
	}
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	if len(input) > 512 || decoder.Decode(&request) != nil || decoder.Decode(new(any)) != io.EOF ||
		request.Owner == "" || request.Device == "" || request.Machine == "" || len(request.VisibilityRef) != 64 ||
		request.ExpectedShown == nil || request.Shown == nil || *request.ExpectedShown == *request.Shown {
		return nil, "invalid_argument", "A reviewed model visibility change is required."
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
	if err := c.o.SetMobileHerModelVisibility(ctx, request.MobileHerModelTarget,
		request.VisibilityRef, *request.ExpectedShown, *request.Shown); err != nil {
		return nil, connect.CodeOf(err).String(), "Could not confirm this model menu change."
	}
	data, _ := json.Marshal(struct {
		VisibilityRef string `json:"visibilityRef"`
		Shown         bool   `json:"shown"`
	}{request.VisibilityRef, *request.Shown})
	return data, "", ""
}
