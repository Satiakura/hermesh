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

func (c *Core) herRoutineStopRequest(input []byte, timeout time.Duration) ([]byte, string, string) {
	var target owner.MobileHerRoutineStopTarget
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	if len(input) > 1536 || !utf8.Valid(input) || decoder.Decode(&target) != nil || decoder.Decode(new(any)) != io.EOF ||
		target.Owner == "" || target.Device == "" || target.Machine == "" || target.Bot == "" ||
		target.Routine == "" || target.Connection == "" {
		return nil, "invalid_argument", "Select the exact running Her task."
	}
	lease := c.mobileForegroundLease()
	if lease == nil {
		return nil, "unavailable", "The workspace is paused or changing."
	}
	if timeout <= 0 || timeout > 15*time.Second {
		timeout = 15 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	receipt, err := c.o.StopMobileHerRoutine(ctx, target, lease)
	if err != nil {
		return nil, connect.CodeOf(err).String(), "The machine could not confirm the stop request."
	}
	data, _ := json.Marshal(receipt)
	return data, "", ""
}

func (c *Core) herRoutineActionRequest(input []byte, action owner.MobileHerRoutineAction, timeout time.Duration) ([]byte, string, string) {
	var request struct {
		owner.MobileHerRoutineStopTarget
		State       string  `json:"expectedState"`
		LastStarted *string `json:"lastStarted"`
	}
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	if len(input) > 1536 || !utf8.Valid(input) || decoder.Decode(&request) != nil || decoder.Decode(new(any)) != io.EOF ||
		request.Owner == "" || request.Device == "" || request.Machine == "" || request.Bot == "" ||
		request.Routine == "" || request.Connection == "" || request.State == "" || request.LastStarted == nil {
		return nil, "invalid_argument", "Confirm the exact Her task and its current state."
	}
	lease := c.mobileForegroundLease()
	if lease == nil {
		return nil, "unavailable", "The workspace is paused or changing."
	}
	if timeout <= 0 || timeout > 15*time.Second {
		timeout = 15 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	result, err := c.o.ActOnMobileHerRoutine(ctx, request.MobileHerRoutineStopTarget, lease, action,
		request.State, *request.LastStarted)
	if err != nil {
		return nil, connect.CodeOf(err).String(), "The machine could not confirm the task request."
	}
	data, _ := json.Marshal(result)
	return data, "", ""
}
