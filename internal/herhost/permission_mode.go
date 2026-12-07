package herhost

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"unicode"
	"unicode/utf8"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
)

const (
	HerPermissionModeReadMethod = "session/permission_mode"
	HerPermissionModeAskMethod  = "session/permission_mode_ask"
)

type HerPermissionModeRequest struct {
	BotID        string `json:"bot_id"`
	SessionID    string `json:"session_id"`
	ExpectedMode string `json:"expected_mode,omitempty"`
}

type HerPermissionModeState struct {
	SessionID    string `json:"session_id"`
	Mode         string `json:"mode"`
	PreviousMode string `json:"previous_mode,omitempty"`
}

func ValidHerPermissionMode(mode string) bool {
	switch mode {
	case "manual", "accept-edits", "auto", "bypass-permissions":
		return true
	}
	return false
}

func (state HerPermissionModeState) Matches(session, expected string) bool {
	if state.SessionID != session || !ValidHerPermissionMode(state.Mode) {
		return false
	}
	if expected == "" {
		return state.PreviousMode == ""
	}
	return state.Mode == "manual" && state.PreviousMode == expected
}

func (h *Host) permissionModeCall(ctx context.Context, connection, method string, params []byte) (*herv1.CallResponse, error) {
	var req struct {
		BotID        string          `json:"bot_id"`
		SessionID    string          `json:"session_id"`
		ExpectedMode json.RawMessage `json:"expected_mode"`
	}
	restore := method == HerPermissionModeAskMethod
	var expected string
	decoder := json.NewDecoder(bytes.NewReader(params))
	decoder.DisallowUnknownFields()
	if len(params) > 1024 || !utf8.Valid(params) || decoder.Decode(&req) != nil || decoder.Decode(new(any)) != io.EOF ||
		!botID.MatchString(req.BotID) || req.SessionID == "" || len(req.SessionID) > 256 ||
		bytes.ContainsFunc([]byte(req.SessionID), func(c rune) bool { return unicode.IsControl(c) || unicode.IsSpace(c) }) ||
		restore && (json.Unmarshal(req.ExpectedMode, &expected) != nil || !ValidHerPermissionMode(expected) || expected == "manual") ||
		!restore && req.ExpectedMode != nil {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her permission mode review"))
	}
	changed := connect.NewError(connect.CodeFailedPrecondition, errors.New("the attached Her conversation or permission mode changed"))
	c := h.held(connection)
	if c == nil {
		return nil, changed
	}
	scope := c.memory.Load()
	if scope == nil || scope.BotID != req.BotID || scope.SessionID != req.SessionID {
		return nil, changed
	}
	active := func() bool {
		select {
		case <-c.done:
			return false
		default:
			return ctx.Err() == nil && h.held(connection) == c && c.memory.Load() == scope
		}
	}
	if !active() {
		return nil, changed
	}
	body, _ := json.Marshal(struct {
		SessionID    string `json:"session_id"`
		ExpectedMode string `json:"expected_mode,omitempty"`
	}{req.SessionID, expected})
	reply, err := c.call(ctx, method, body)
	if !active() {
		return nil, changed
	}
	if err != nil || reply == nil || len(reply.GetResult()) > 1024 || !utf8.Valid(reply.GetResult()) {
		return nil, connect.NewError(connect.CodeUnavailable, errors.New("could not verify the Her permission mode"))
	}
	if reply.GetError().GetCode() == -32601 {
		return nil, connect.NewError(connect.CodeUnimplemented, errors.New("this Her version does not support reviewed permission mode changes"))
	}
	var state HerPermissionModeState
	if reply.GetError() != nil || json.Unmarshal(reply.GetResult(), &state) != nil || !state.Matches(req.SessionID, expected) {
		return nil, changed
	}
	body, _ = json.Marshal(state)
	return &herv1.CallResponse{Response: &herv1.Response{Result: body}}, nil
}
