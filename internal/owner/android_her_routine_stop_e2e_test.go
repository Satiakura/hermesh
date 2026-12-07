package owner

import (
	"context"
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

type androidHerRoutineStopSide struct {
	herv1connect.UnimplementedHerServiceHandler
	calls   atomic.Int32
	stopped chan struct{}
	nextRun string
}

func (s *androidHerRoutineStopSide) Open(ctx context.Context, req *herv1.OpenRequest,
	stream *connect.ServerStream[herv1.OpenEvent]) error {
	if len(req.GetSetup()) != 1 || req.GetSetup()[0].GetMethod() != "bots/subscribe" {
		return connect.NewError(connect.CodeInvalidArgument, nil)
	}
	if err := stream.Send(&herv1.OpenEvent{Kind: &herv1.OpenEvent_Opened{Opened: &herv1.Opened{
		ConnectionId: "fixture-subscription",
		Responses: []*herv1.Response{{Result: []byte(`{"bots":[
			{"id":"her","default":true,"routines":[{"id":"task-1","running":true,"state":"active","next_run":"` +
			s.nextRun + `"},{"id":"idle","running":false}]},
			{"id":"other","default":false,"routines":[{"id":"task-1","running":true}]}]}`)}},
	}}}); err != nil {
		return err
	}
	select {
	case <-ctx.Done():
		return nil
	case <-s.stopped:
	}
	if err := stream.Send(&herv1.OpenEvent{Kind: &herv1.OpenEvent_Notification{Notification: &herv1.Notification{
		Method: "bots/changed", Params: []byte(`{"bots":[{"id":"her","default":true,"routines":[` +
			`{"id":"task-1","state":"active","next_run":"` + s.nextRun + `","last_run":{"outcome":"interrupted"}}]}]}`),
	}}}); err != nil {
		return err
	}
	<-ctx.Done()
	return nil
}

func (s *androidHerRoutineStopSide) Call(_ context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	count := s.calls.Add(1)
	if count != 1 || req.GetConnectionId() != "fixture-subscription" || req.GetLocale() != "en" ||
		req.GetRequest().GetMethod() != "bots/routine_stop" ||
		string(req.GetRequest().GetParams()) != `{"bot_id":"her","routine_id":"task-1"}` {
		return nil, connect.NewError(connect.CodeInvalidArgument, nil)
	}
	close(s.stopped)
	return &herv1.CallResponse{Response: &herv1.Response{Result: []byte(`{}`)}}, nil
}

func TestAndroidHerRoutineStopUsesTheLiveDefaultBotAndLeavesScheduleAlone(t *testing.T) {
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
	target := MobileHerRoutineStopTarget{
		Owner: o.ownerID, Device: identity.KeyID(key.Public()), Machine: identity.MachineID([]byte("routine machine")),
		Bot: "her", Routine: "task-1", Connection: "fixture-subscription", Locale: "en",
	}
	ctx, cancel := context.WithTimeout(t.Context(), 8*time.Second)
	defer cancel()
	lease, revoke := context.WithCancel(ctx)
	defer revoke()
	otherLease, closeOtherLease := context.WithCancel(ctx)
	defer closeOtherLease()
	side := &androidHerRoutineStopSide{stopped: make(chan struct{}), nextRun: "2040-01-02T08:00:00Z"}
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
		if id != target.Machine {
			return nil, connect.NewError(connect.CodeNotFound, nil)
		}
		return herRemote{her: herv1connect.NewHerServiceClient(h2, "https://routine-fixture", transport.ClientNoCompression)}, nil
	}
	reject := func(asked MobileHerRoutineStopTarget, withLease context.Context) {
		t.Helper()
		if result, err := d.StopMobileHerRoutine(ctx, asked, withLease); result != nil || connect.CodeOf(err) != connect.CodeFailedPrecondition {
			t.Fatalf("invalid stop was accepted for %+v: %+v %v", asked, result, err)
		}
	}
	reject(target, lease)
	streamCtx, closeStream := context.WithCancel(WithMobileHerRoutineSubscription(ctx, lease))
	defer closeStream()
	events := make(chan *herv1.OpenEvent, 2)
	done := make(chan error, 1)
	go func() {
		done <- o.HerOpen(streamCtx, target.Machine, &herv1.OpenRequest{
			Setup: []*herv1.Request{{Method: "bots/subscribe", Params: []byte(`{}`)}},
		}, func(e *herv1.OpenEvent) error {
			events <- e
			return nil
		})
	}()
	next := func() *herv1.OpenEvent {
		t.Helper()
		select {
		case e := <-events:
			return e
		case err := <-done:
			t.Fatalf("subscription ended early: %v", err)
		case <-ctx.Done():
			t.Fatal(ctx.Err())
		}
		return nil
	}
	opened := next().GetOpened()
	if opened.GetConnectionId() != target.Connection || len(opened.GetResponses()) != 1 ||
		!strings.Contains(string(opened.GetResponses()[0].GetResult()), `"running":true,"state":"active","next_run":"`+side.nextRun+`"`) {
		t.Fatal("Her did not open the selected subscription")
	}
	reject(target, otherLease)
	for _, change := range []func(*MobileHerRoutineStopTarget){
		func(x *MobileHerRoutineStopTarget) { x.Owner = identity.OwnerID([]byte("another owner")) },
		func(x *MobileHerRoutineStopTarget) { x.Device = strings.Repeat("z", 52) },
		func(x *MobileHerRoutineStopTarget) { x.Machine = identity.MachineID([]byte("another machine")) },
		func(x *MobileHerRoutineStopTarget) { x.Bot = "other" },
		func(x *MobileHerRoutineStopTarget) { x.Routine = "idle" },
		func(x *MobileHerRoutineStopTarget) { x.Routine = "unknown" },
		func(x *MobileHerRoutineStopTarget) { x.Connection = "another-subscription" },
	} {
		asked := target
		change(&asked)
		reject(asked, lease)
	}
	if side.calls.Load() != 0 {
		t.Fatal("a rejected request reached the Her peer")
	}
	if got, err := d.StopMobileHerRoutine(ctx, target, lease); err != nil || got == nil || !got.StopRequested || got.Routine != target.Routine {
		t.Fatalf("wanted exact stop acknowledgment, got %+v %v", got, err)
	}
	changed := next().GetNotification()
	if changed.GetMethod() != "bots/changed" ||
		!strings.Contains(string(changed.GetParams()), `{"id":"task-1","state":"active","next_run":"`+side.nextRun+`","last_run":{"outcome":"interrupted"}}`) {
		t.Fatalf("unexpected stop projection: %s", changed.GetParams())
	}
	reject(target, lease)
	revoke()
	reject(target, lease)
	closeStream()
	select {
	case <-done:
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	reject(target, otherLease)
	if side.calls.Load() != 1 {
		t.Fatal("the native adapter retried or sent a different Her operation")
	}
}
