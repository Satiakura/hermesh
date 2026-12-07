package owner

import (
	"context"
	"encoding/json"
	"errors"
	"unicode/utf8"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/internal/herhost"
)

type MobileHerAgentStopTarget struct {
	MobileHerReviewTarget
	Agent, Task string
}

func (target MobileHerAgentStopTarget) Valid() bool {
	return target.MobileHerReviewTarget.Valid() && herhost.ValidHerAgentTask(target.Agent, target.Task)
}

type MobileHerAgentStopReceipt struct {
	Session       string `json:"session"`
	Agent         string `json:"agent"`
	Task          string `json:"task"`
	StopRequested bool   `json:"stopRequested"`
}

// StopMobileHerAgentTask forwards exactly one guarded request on the attached Her
// stream. It never opens another conversation, queues a stop, or retries it.
func (d *Device) StopMobileHerAgentTask(ctx, lease context.Context, target MobileHerAgentStopTarget) (*MobileHerAgentStopReceipt, error) {
	if !target.Valid() {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid exact sub-agent task"))
	}
	scope, active, err := d.boundMobileHerReview(ctx, lease, target.MobileHerReviewTarget)
	if err != nil {
		return nil, err
	}
	changed := connect.NewError(connect.CodeFailedPrecondition, errors.New("the attached Her conversation or sub-agent task changed"))
	callCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	defer context.AfterFunc(scope.ctx, cancel)()
	req := herhost.HerAgentStopRequest{BotID: target.Bot, SessionID: target.Session, AgentID: target.Agent, TaskID: target.Task}
	params, _ := json.Marshal(req)
	if !active() {
		return nil, changed
	}
	reply, err := scope.host.HerCall(callCtx, &herv1.CallRequest{ConnectionId: scope.connection.id,
		Request: &herv1.Request{Method: herhost.HerAgentStopMethod, Params: params}})
	if !active() {
		return nil, changed
	}
	if err != nil {
		return nil, connect.NewError(connect.CodeOf(err), errors.New("could not verify the sub-agent stop"))
	}
	response := reply.GetResponse()
	if response.GetError().GetCode() == -32601 {
		return nil, connect.NewError(connect.CodeUnimplemented, errors.New("this Her version does not support stopping an exact sub-agent task"))
	}
	raw := response.GetResult()
	var receipt herhost.HerAgentStopResult
	if response.GetError() != nil || len(raw) > 1024 || !utf8.Valid(raw) || json.Unmarshal(raw, &receipt) != nil || !receipt.Matches(req) {
		return nil, changed
	}
	return &MobileHerAgentStopReceipt{Session: target.Session, Agent: target.Agent, Task: target.Task, StopRequested: true}, nil
}
