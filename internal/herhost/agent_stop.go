package herhost

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"regexp"
	"strconv"
	"unicode"
	"unicode/utf8"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
)

const HerAgentStopMethod = "session/agent_stop_exact"

var exactAgentID = regexp.MustCompile(`^[a-f0-9]{8}-[a-f0-9]{4}-7[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}$`)

func ValidHerAgentTask(agent, task string) bool {
	if !exactAgentID.MatchString(agent) || len(task) < 2 || len(task) > 11 || task[0] != 't' {
		return false
	}
	n, err := strconv.ParseUint(task[1:], 10, 32)
	return err == nil && n > 0 && "t"+strconv.FormatUint(n, 10) == task
}

type HerAgentStopRequest struct {
	BotID     string `json:"bot_id"`
	SessionID string `json:"session_id"`
	AgentID   string `json:"agent_id"`
	TaskID    string `json:"task_id"`
}

type HerAgentStopResult struct {
	SessionID     string `json:"session_id"`
	AgentID       string `json:"agent_id"`
	TaskID        string `json:"task_id"`
	StopRequested bool   `json:"stop_requested"`
}

func (r HerAgentStopResult) Matches(target HerAgentStopRequest) bool {
	return r.StopRequested && r.SessionID == target.SessionID && r.AgentID == target.AgentID && r.TaskID == target.TaskID
}

func (h *Host) agentStopCall(ctx context.Context, connection string, params []byte) (*herv1.CallResponse, error) {
	var req HerAgentStopRequest
	decoder := json.NewDecoder(bytes.NewReader(params))
	decoder.DisallowUnknownFields()
	if len(params) > 1024 || !utf8.Valid(params) || decoder.Decode(&req) != nil || decoder.Decode(new(any)) != io.EOF ||
		!botID.MatchString(req.BotID) || req.SessionID == "" || len(req.SessionID) > 256 ||
		bytes.ContainsFunc([]byte(req.SessionID), func(c rune) bool { return unicode.IsControl(c) || unicode.IsSpace(c) }) ||
		!ValidHerAgentTask(req.AgentID, req.TaskID) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid exact sub-agent task"))
	}
	changed := connect.NewError(connect.CodeFailedPrecondition, errors.New("the attached Her conversation or sub-agent task changed"))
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
	// The attached Rust hub already knows the bot. Send only the identities it must compare.
	body, _ := json.Marshal(struct {
		SessionID string `json:"session_id"`
		AgentID   string `json:"agent_id"`
		TaskID    string `json:"task_id"`
	}{req.SessionID, req.AgentID, req.TaskID})
	reply, err := c.call(ctx, HerAgentStopMethod, body)
	if !active() {
		return nil, changed
	}
	if err != nil || reply == nil {
		return nil, connect.NewError(connect.CodeUnavailable, errors.New("could not verify the Her sub-agent stop"))
	}
	if reply.GetError().GetCode() == -32601 {
		return nil, connect.NewError(connect.CodeUnimplemented, errors.New("this Her version does not support stopping an exact sub-agent task"))
	}
	var result HerAgentStopResult
	raw := reply.GetResult()
	if reply.GetError() != nil || len(raw) > 1024 || !utf8.Valid(raw) || json.Unmarshal(raw, &result) != nil || !result.Matches(req) {
		return nil, changed
	}
	body, _ = json.Marshal(result)
	return &herv1.CallResponse{Response: &herv1.Response{Result: body}}, nil
}
