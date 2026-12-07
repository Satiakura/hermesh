package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"time"
	"unicode/utf8"

	"connectrpc.com/connect"
	"github.com/hermeshai/hermesh/internal/owner"
)

func (c *Core) herSkillsRequest(read bool, input []byte, timeout time.Duration) ([]byte, string, string) {
	var request struct {
		owner.MobileHerModelTarget
		Ref *string `json:"ref"`
	}
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	if len(input) > 640 || !utf8.Valid(input) || decoder.Decode(&request) != nil || decoder.Decode(new(any)) != io.EOF ||
		request.Owner == "" || request.Device == "" || request.Machine == "" ||
		read && (request.Ref == nil || len(*request.Ref) != 64) || !read && request.Ref != nil {
		return nil, "invalid_argument", "Select a trusted Her environment or its listed skill."
	}
	c.mu.Lock()
	run := c.done
	running := c.cancel != nil && c.screenTransition == 0
	c.mu.Unlock()
	const unavailable = "The workspace is paused or changing."
	if !running {
		return nil, "unavailable", unavailable
	}
	if timeout <= 0 || timeout > 20*time.Second {
		timeout = 20 * time.Second
	}
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	var result any
	var err error
	if read {
		result, err = c.o.ReadMobileHerSkill(ctx, request.MobileHerModelTarget, *request.Ref)
	} else {
		result, err = c.o.ListMobileHerSkills(ctx, request.MobileHerModelTarget)
	}
	if err != nil {
		code := connect.CodeOf(err)
		if code == connect.CodeUnimplemented {
			return nil, code.String(), "This machine does not support reading Her skills."
		}
		return nil, code.String(), "Could not read Her skills."
	}
	c.mu.Lock()
	running = c.cancel != nil && c.done == run && c.screenTransition == 0
	c.mu.Unlock()
	if !running {
		return nil, "unavailable", unavailable
	}
	data, _ := json.Marshal(result)
	return data, "", ""
}

func (c *Core) herSkillUpdateRequest(input []byte, timeout time.Duration) ([]byte, string, string) {
	var request struct {
		owner.MobileHerModelTarget
		Ref      string `json:"ref"`
		Expected *bool  `json:"expectedEnabled"`
		Enabled  *bool  `json:"enabled"`
	}
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	if len(input) > 720 || !utf8.Valid(input) || decoder.Decode(&request) != nil || decoder.Decode(new(any)) != io.EOF ||
		request.Owner == "" || request.Device == "" || request.Machine == "" || len(request.Ref) != 64 ||
		request.Expected == nil || request.Enabled == nil || *request.Expected == *request.Enabled {
		return nil, "invalid_argument", "Confirm a skill from the current Her catalog."
	}
	lease := c.mobileForegroundLease()
	if lease == nil {
		return nil, "unavailable", "The workspace is paused or changing."
	}
	if timeout <= 0 || timeout > 20*time.Second {
		timeout = 20 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	result, err := c.o.SetMobileHerSkillEnabled(ctx, request.MobileHerModelTarget, request.Ref, *request.Expected, *request.Enabled)
	if err != nil {
		code := connect.CodeOf(err)
		if code == connect.CodeUnimplemented {
			return nil, code.String(), "This machine does not support changing Her skills."
		}
		if code == connect.CodeFailedPrecondition {
			return nil, code.String(), "The skill state changed or could not be confirmed. Review the current catalog."
		}
		return nil, code.String(), "Could not confirm the change to this Her skill."
	}
	data, _ := json.Marshal(result)
	return data, "", ""
}

func (c *Core) herSkillRemoveRequest(input []byte, timeout time.Duration) ([]byte, string, string) {
	var request struct {
		owner.MobileHerModelTarget
		Ref string `json:"ref"`
	}
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	if len(input) > 640 || !utf8.Valid(input) || decoder.Decode(&request) != nil || decoder.Decode(new(any)) != io.EOF ||
		request.Owner == "" || request.Device == "" || request.Machine == "" || len(request.Ref) != 64 {
		return nil, "invalid_argument", "Confirm the exact skill from the current Her catalog."
	}
	lease := c.mobileForegroundLease()
	if lease == nil {
		return nil, "unavailable", "The workspace is paused or changing."
	}
	if timeout <= 0 || timeout > 20*time.Second {
		timeout = 20 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	result, err := c.o.RemoveMobileHerSkill(ctx, request.MobileHerModelTarget, request.Ref)
	if err != nil {
		code := connect.CodeOf(err)
		if code == connect.CodeUnimplemented {
			return nil, code.String(), "This machine does not support removing Her skills."
		}
		return nil, code.String(), "Could not confirm that this Her skill moved to the Trash. Review the current catalog."
	}
	data, _ := json.Marshal(result)
	return data, "", ""
}
