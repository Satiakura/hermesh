package owner

import (
	"context"
	"encoding/json"
	"errors"
	"strings"
	"testing"
	"time"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/internal/herhost"
	"github.com/hermeshai/hermesh/pkg/identity"
)

const agentStopFixtureID = "019374e5-01aa-71e3-921a-7fedcba98765"

type androidHerAgentStopSide struct {
	androidMemoryClearSide
	active string
	badAck bool
}

func (side *androidHerAgentStopSide) Call(_ context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	side.mu.Lock()
	defer side.mu.Unlock()
	side.writes++
	call := req.GetRequest()
	var fields map[string]string
	if req.GetConnectionId() != "fixture-memory-connection" || call.GetMethod() != herhost.HerAgentStopMethod ||
		json.Unmarshal(call.GetParams(), &fields) != nil || len(fields) != 4 ||
		fields["bot_id"] != "bot-memory" || fields["session_id"] != "fixture-memory-session" ||
		fields["agent_id"] != agentStopFixtureID || fields["task_id"] != side.active || side.active == "" {
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("private fixture detail"))
	}
	result := herhost.HerAgentStopResult{SessionID: fields["session_id"], AgentID: fields["agent_id"],
		TaskID: fields["task_id"], StopRequested: true}
	if side.badAck {
		result.TaskID = "t99"
	} else {
		side.active = ""
	}
	raw, _ := json.Marshal(result)
	return &herv1.CallResponse{Response: &herv1.Response{Result: raw}}, nil
}

func TestAndroidHerSubAgentStopRequiresExactAttachedTaskTLS(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 20*time.Second)
	defer cancel()
	side := &androidHerAgentStopSide{active: "t2"}
	d, joined := androidWebSearchRelay(t, ctx, side)
	o := d.owner()
	lease, pause := context.WithCancel(ctx)
	defer pause()
	opened, ended := make(chan string, 1), make(chan error, 1)
	go func() {
		ended <- o.HerOpen(WithMobileHerHistory(lease), joined.Machine, &herv1.OpenRequest{Setup: []*herv1.Request{
			{Method: "bots/open", Params: []byte(`{"bot_id":"bot-memory"}`)},
		}}, func(event *herv1.OpenEvent) error {
			if attached := event.GetOpened(); attached != nil {
				opened <- attached.GetConnectionId()
			}
			return nil
		})
	}()
	target := MobileHerAgentStopTarget{
		MobileHerReviewTarget: MobileHerReviewTarget{Owner: joined.Owner, Device: joined.Device, Machine: joined.Machine,
			Bot: "bot-memory", Session: "fixture-memory-session"},
		Agent: agentStopFixtureID, Task: "t2",
	}
	select {
	case target.Connection = <-opened:
	case err := <-ended:
		t.Fatalf("could not attach to the exact conversation: %v", err)
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	verifyRefusal := func(bad MobileHerAgentStopTarget, code connect.Code) {
		t.Helper()
		if _, err := d.StopMobileHerAgentTask(ctx, lease, bad); connect.CodeOf(err) != code ||
			strings.Contains(err.Error(), "private fixture detail") {
			t.Fatalf("exact stop admission/response check: %v", err)
		}
	}
	for _, change := range []func(*MobileHerAgentStopTarget){
		func(s *MobileHerAgentStopTarget) { s.Owner = identity.OwnerID([]byte("other owner")) },
		func(s *MobileHerAgentStopTarget) { s.Device = strings.Repeat("z", 52) },
		func(s *MobileHerAgentStopTarget) { s.Machine = identity.MachineID([]byte("other machine")) },
		func(s *MobileHerAgentStopTarget) { s.Bot = "other-bot" },
		func(s *MobileHerAgentStopTarget) { s.Session = "other-session" },
		func(s *MobileHerAgentStopTarget) { s.Connection = "other-connection" },
	} {
		wrong := target
		change(&wrong)
		verifyRefusal(wrong, connect.CodeFailedPrecondition)
	}
	wrong := target
	wrong.Agent = "friendly-agent-name"
	verifyRefusal(wrong, connect.CodeInvalidArgument)
	wrong = target
	wrong.Task = "t02"
	verifyRefusal(wrong, connect.CodeInvalidArgument)
	side.mu.Lock()
	sent := side.writes
	side.mu.Unlock()
	if sent != 0 {
		t.Fatal("wrong Android scope reached the authenticated host")
	}

	wrong = target
	wrong.Task = "t1"
	verifyRefusal(wrong, connect.CodeFailedPrecondition)
	side.mu.Lock()
	side.badAck = true
	side.mu.Unlock()
	verifyRefusal(target, connect.CodeFailedPrecondition)
	side.mu.Lock()
	side.badAck = false
	side.mu.Unlock()
	got, err := d.StopMobileHerAgentTask(ctx, lease, target)
	if err != nil || got == nil || got.Session != target.Session || got.Agent != target.Agent ||
		got.Task != target.Task || !got.StopRequested {
		t.Fatalf("authenticated scope did not receive the exact acknowledgement: %v, %v", got, err)
	}
	verifyRefusal(target, connect.CodeFailedPrecondition)
	pause()
	select {
	case <-ended:
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	verifyRefusal(target, connect.CodeFailedPrecondition)
	rows, err := o.st.herWaiting(target.Machine, target.Bot)
	side.mu.Lock()
	defer side.mu.Unlock()
	if err != nil || len(rows) != 0 || side.writes != 4 || side.active != "" {
		t.Fatalf("unexpected repeat or queued stop: %d calls, %d queued (%v)", side.writes, len(rows), err)
	}
}
