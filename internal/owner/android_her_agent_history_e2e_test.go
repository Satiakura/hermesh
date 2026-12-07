package owner

import (
	"context"
	"encoding/json"
	"net"
	"net/http"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/her/v1/herv1connect"
	"github.com/hermeshai/hermesh/pkg/identity"
	"github.com/hermeshai/hermesh/pkg/transport"
)

type androidHerAgentHistorySide struct {
	herv1connect.UnimplementedHerServiceHandler
	calls  atomic.Int32
	detach chan struct{}
}

func (side *androidHerAgentHistorySide) Open(ctx context.Context, req *herv1.OpenRequest,
	stream *connect.ServerStream[herv1.OpenEvent]) error {
	var requested struct {
		Bot string `json:"bot_id"`
	}
	if len(req.GetSetup()) != 1 || req.GetSetup()[0].GetMethod() != "bots/open" ||
		json.Unmarshal(req.GetSetup()[0].GetParams(), &requested) != nil || requested.Bot != "her" {
		return connect.NewError(connect.CodeInvalidArgument, nil)
	}
	if err := stream.Send(&herv1.OpenEvent{Kind: &herv1.OpenEvent_Opened{Opened: &herv1.Opened{
		ConnectionId: "fixture-attachment",
		Responses: []*herv1.Response{{Result: []byte(`{"session_id":"main-her","snapshot":{"session":{"session_id":"main-her"},` +
			`"agents":[{"agent_id":"agent-1","transcript":{"items":[],"before":"agent-1/i88"}}]}}`)}},
	}}}); err != nil {
		return err
	}
	select {
	case <-ctx.Done():
		return nil
	case <-side.detach:
	}
	if err := stream.Send(&herv1.OpenEvent{Kind: &herv1.OpenEvent_Notification{Notification: &herv1.Notification{
		Method: "session/detached", Params: []byte(`{"session_id":"main-her"}`),
	}}}); err != nil {
		return err
	}
	<-ctx.Done()
	return nil
}

func (side *androidHerAgentHistorySide) Call(_ context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	if req.GetConnectionId() == "fixture-attachment" && req.GetRequest().GetMethod() == "session/detach" {
		// A normal explicit detach acknowledgment, without any notification.
		return &herv1.CallResponse{Response: &herv1.Response{Result: []byte(`{}`)}}, nil
	}
	side.calls.Add(1)
	var asked struct {
		Session string `json:"session_id"`
		Before  string
		Limit   int
	}
	if req.GetConnectionId() != "fixture-attachment" || req.GetRequest().GetMethod() != "session/history" ||
		json.Unmarshal(req.GetRequest().GetParams(), &asked) != nil || asked.Session != "main-her" || asked.Limit != 40 {
		return nil, connect.NewError(connect.CodeInvalidArgument, nil)
	}
	var result string
	switch asked.Before {
	case "agent-1/i88":
		result = `{"items":[
		  {"type":"message","message_id":"one","message":{"role":"user","content":[
		    {"type":"text","text":"PRIVATE SETUP <task>Verify the fixture.</task>"}]}},
		  {"type":"message","message_id":"two","message":{"role":"assistant","content":[
		    {"type":"thinking","text":"PRIVATE REASONING"},{"type":"tool_call","arguments":{"secret":"PRIVATE ARGUMENTS"}},
		    {"type":"text","text":"Verified the fixture."}]}},
		  {"type":"tool_result","call_id":"private","result":"PRIVATE OUTPUT"},
		  {"type":"task_end","task_id":"task-1","outcome":"completed","error":{"message":"PRIVATE ERROR"},"ts":12345}],
		  "before":"agent-1/i48","irrelevant":"PRIVATE METADATA"}`
	case "agent-1/i48":
		result = `{"items":[{"type":"tool_result","result":"PRIVATE OUTPUT"}]}`
	case "agent-1/i74":
		result = `{"items":[],"before":"another-agent/i22"}`
	case "agent-1/i60":
		result = `{"items":[],"before":"agent-1/i60"}`
	default:
		return nil, connect.NewError(connect.CodeInvalidArgument, nil)
	}
	return &herv1.CallResponse{Response: &herv1.Response{Result: []byte(result)}}, nil
}

func TestAndroidHerAgentHistoryRequiresTheExactLiveConnection(t *testing.T) {
	d, err := Open(Config{DataDir: t.TempDir(), NoLocalMachine: true})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(d.Close)
	key, err := identity.GenerateKey()
	if err != nil {
		t.Fatal(err)
	}
	o := d.owner()
	o.ownerID, o.rootPub = identity.OwnerID(identity.MarshalPublicKey(key.Public())), key.Public()
	machine := identity.MachineID([]byte("her agent history paired machine"))
	target := MobileHerAgentHistoryTarget{
		Owner: o.ownerID, Device: identity.KeyID(key.Public()), Machine: machine, Bot: "her",
		Session: "main-her", Connection: "fixture-attachment", Agent: "agent-1", Before: "agent-1/i88",
	}
	ctx, stop := context.WithTimeout(t.Context(), 8*time.Second)
	defer stop()
	side := &androidHerAgentHistorySide{detach: make(chan struct{}, 1)}
	mux := http.NewServeMux()
	mux.Handle(herv1connect.NewHerServiceHandler(side))
	hostEnd, ownerEnd := net.Pipe()
	go transport.ServeH2(ctx, hostEnd, mux)
	h2, err := transport.NewH2Client(ownerEnd)
	if err != nil {
		t.Fatal(err)
	}
	defer h2.Close()
	o.herReach = func(_ context.Context, id string) (herMachine, error) {
		if id != machine {
			return nil, connect.NewError(connect.CodeNotFound, nil)
		}
		return herRemote{her: herv1connect.NewHerServiceClient(h2, "https://history-fixture", transport.ClientNoCompression)}, nil
	}
	check := func(candidate MobileHerAgentHistoryTarget, want connect.Code) {
		t.Helper()
		if _, err := d.ReadMobileHerAgentHistory(ctx, candidate); connect.CodeOf(err) != want {
			t.Fatalf("wanted %v for %+v: %v", want, candidate, err)
		}
	}
	check(target, connect.CodeFailedPrecondition)
	badCtx, cancelBad := context.WithCancel(WithMobileHerHistory(ctx))
	wrongOpen := make(chan error, 1)
	go func() {
		wrongOpen <- o.HerOpen(badCtx, machine, &herv1.OpenRequest{
			Setup: []*herv1.Request{{Method: "bots/open", Params: []byte(`{"bot_id":"her","conversation":"wrong-session","session_id":"main-her"}`)}},
		}, func(event *herv1.OpenEvent) error {
			_, err := d.ReadMobileHerAgentHistory(ctx, target)
			if connect.CodeOf(err) != connect.CodeFailedPrecondition {
				return connect.NewError(connect.CodeInternal, err)
			}
			cancelBad()
			return nil
		})
	}()
	select {
	case err := <-wrongOpen:
		if connect.CodeOf(err) == connect.CodeInternal {
			t.Fatalf("a mismatched named conversation was enrolled: %v", err)
		}
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	cancelBad()
	start := func() (context.CancelFunc, <-chan *herv1.OpenEvent, <-chan error) {
		streamCtx, closeStream := context.WithCancel(WithMobileHerHistory(ctx))
		events := make(chan *herv1.OpenEvent, 2)
		done := make(chan error, 1)
		go func() {
			done <- o.HerOpen(streamCtx, machine, &herv1.OpenRequest{
				Setup: []*herv1.Request{{Method: "bots/open", Params: []byte(`{"bot_id":"her","conversation":"main-her","session_id":"main-her"}`)}},
			}, func(event *herv1.OpenEvent) error {
				events <- event
				return nil
			})
		}()
		return closeStream, events, done
	}
	closeStream, events, done := start()
	defer closeStream()
	nextEvent := func() *herv1.OpenEvent {
		t.Helper()
		select {
		case event := <-events:
			return event
		case err := <-done:
			t.Fatalf("history stream ended early: %v", err)
		case <-ctx.Done():
			t.Fatal(ctx.Err())
		}
		return nil
	}
	if nextEvent().GetOpened().GetConnectionId() != target.Connection {
		t.Fatal("wrong connection")
	}
	for _, mutate := range []func(*MobileHerAgentHistoryTarget){
		func(x *MobileHerAgentHistoryTarget) { x.Owner = identity.OwnerID([]byte("other owner")) },
		func(x *MobileHerAgentHistoryTarget) { x.Device = strings.Repeat("z", 52) },
		func(x *MobileHerAgentHistoryTarget) { x.Machine = identity.MachineID([]byte("other machine")) },
		func(x *MobileHerAgentHistoryTarget) { x.Bot = "other-bot" },
		func(x *MobileHerAgentHistoryTarget) { x.Session = "other-session" },
		func(x *MobileHerAgentHistoryTarget) { x.Connection = "other-attachment" },
	} {
		candidate := target
		mutate(&candidate)
		check(candidate, connect.CodeFailedPrecondition)
	}
	for _, bad := range []string{"88", "i88", "agent-2/i88", "agent-1/i0", "agent-1/i+2", "agent-1/i01", "agent-1/i88/x"} {
		candidate := target
		candidate.Before = bad
		check(candidate, connect.CodeInvalidArgument)
	}
	if side.calls.Load() != 0 {
		t.Fatal("bad target reached Her")
	}
	raw, err := d.ReadMobileHerAgentHistory(ctx, target)
	if err != nil {
		t.Fatal(err)
	}
	var page struct {
		Before string
		Items  []mobileHerHistoryItem
	}
	if err := json.Unmarshal(raw, &page); err != nil || page.Before != "agent-1/i48" || len(page.Items) != 3 ||
		page.Items[0].Message.Content[0].Text != "Verify the fixture." ||
		page.Items[1].Message.Content[0].Text != "Verified the fixture." ||
		page.Items[2].Outcome != "completed" || strings.Contains(string(raw), "PRIVATE") {
		t.Fatalf("history leaked or did not preserve the expected text and outcome: %s (%v)", raw, err)
	}
	target.Before = page.Before
	if raw, err := d.ReadMobileHerAgentHistory(ctx, target); err != nil || string(raw) != `{"items":[]}` {
		t.Fatalf("a sanitized empty final page should not be an error: %s (%v)", raw, err)
	}
	for _, bad := range []string{"agent-1/i74", "agent-1/i60"} {
		target.Before = bad
		check(target, connect.CodeUnavailable)
	}
	if _, err := o.HerCall(ctx, machine, &herv1.CallRequest{
		ConnectionId: target.Connection,
		Request:      &herv1.Request{Method: "session/detach", Params: []byte(`{"session_id":"main-her"}`)},
	}); err != nil {
		t.Fatal(err)
	}
	check(target, connect.CodeFailedPrecondition)
	closeStream()
	<-done
	closeStream, events, done = start()
	defer closeStream()
	if nextEvent().GetOpened().GetConnectionId() != target.Connection {
		t.Fatal("did not reopen a fresh connection")
	}
	target.Before = "agent-1/i88"
	if _, err := d.ReadMobileHerAgentHistory(ctx, target); err != nil {
		t.Fatalf("a new attached stream must have a new proof: %v", err)
	}
	side.detach <- struct{}{}
	if nextEvent().GetNotification().GetMethod() != "session/detached" {
		t.Fatal("the fixture did not detach")
	}
	check(target, connect.CodeFailedPrecondition)
	closeStream()
	<-done
}
