package owner

import (
	"context"
	"fmt"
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

const (
	mobileRoutineActionConnection = "fixture-action-subscription"
	mobileRoutineActionIdleStart  = "2026-11-25T08:00:00Z"
	mobileRoutineActionRunStart   = "2026-11-25T09:00:00Z"
	mobileRoutineActionPauseStart = "2026-11-25T08:30:00Z"
	mobileRoutineActionNext       = "2040-01-02T08:00:00Z"
)

type androidHerRoutineActionSide struct {
	herv1connect.UnimplementedHerServiceHandler
	calls      atomic.Int32
	runEntered chan struct{}
	release    chan struct{}
	changes    chan []byte
}

func mobileRoutineActionSnapshot(idleRunning, scheduleResumed bool) []byte {
	idle, paused := `{"id":"idle-task","state":"active","next_run":"`+mobileRoutineActionNext+`",`+
		`"last_run":{"started":"`+mobileRoutineActionIdleStart+`","outcome":"quiet"}}`,
		`{"id":"paused-task","state":"paused","running":true,"last_run":{"started":"`+mobileRoutineActionPauseStart+`"}}`
	if idleRunning {
		idle = `{"id":"idle-task","state":"active","running":true,"next_run":"` + mobileRoutineActionNext +
			`","last_run":{"started":"` + mobileRoutineActionRunStart + `"}}`
	}
	if scheduleResumed {
		paused = `{"id":"paused-task","state":"active","running":true,"next_run":"` + mobileRoutineActionNext +
			`","last_run":{"started":"` + mobileRoutineActionPauseStart + `"}}`
	}
	return []byte(`{"bots":[{"id":"her","default":true,"routines":[` + idle + `,` + paused +
		`]},{"id":"other","default":false,"routines":[` + idle + `,` + paused + `]}]}`)
}

func (s *androidHerRoutineActionSide) Open(ctx context.Context, req *herv1.OpenRequest,
	stream *connect.ServerStream[herv1.OpenEvent]) error {
	if len(req.GetSetup()) != 1 || req.GetSetup()[0].GetMethod() != "bots/subscribe" {
		return connect.NewError(connect.CodeInvalidArgument, nil)
	}
	if err := stream.Send(&herv1.OpenEvent{Kind: &herv1.OpenEvent_Opened{Opened: &herv1.Opened{
		ConnectionId: mobileRoutineActionConnection,
		Responses:    []*herv1.Response{{Result: mobileRoutineActionSnapshot(false, false)}},
	}}}); err != nil {
		return err
	}
	for {
		select {
		case <-ctx.Done():
			return nil
		case state := <-s.changes:
			if err := stream.Send(&herv1.OpenEvent{Kind: &herv1.OpenEvent_Notification{Notification: &herv1.Notification{
				Method: "bots/changed", Params: state,
			}}}); err != nil {
				return err
			}
		}
	}
}

func (s *androidHerRoutineActionSide) Call(ctx context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	call := s.calls.Add(1)
	if req.GetConnectionId() != mobileRoutineActionConnection || req.GetLocale() != "zh-CN" {
		return nil, connect.NewError(connect.CodeInvalidArgument, nil)
	}
	method, params := req.GetRequest().GetMethod(), string(req.GetRequest().GetParams())
	switch {
	case call == 1 && method == "bots/routine_run_now" && params == `{"bot_id":"her","routine_id":"idle-task"}`:
		close(s.runEntered)
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		case <-s.release:
		}
		s.changes <- mobileRoutineActionSnapshot(true, false)
	case call == 2 && method == "bots/routine_set_enabled" &&
		params == `{"bot_id":"her","routine_id":"paused-task","enabled":true}`:
		s.changes <- mobileRoutineActionSnapshot(true, true)
	default:
		return nil, connect.NewError(connect.CodeInvalidArgument, nil)
	}
	return &herv1.CallResponse{Response: &herv1.Response{Result: []byte(`{}`)}}, nil
}

func TestAndroidHerRoutineActionsUseExactLiveTaskState(t *testing.T) {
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
	runTarget := MobileHerRoutineStopTarget{
		Owner: o.ownerID, Device: identity.KeyID(key.Public()), Machine: identity.MachineID([]byte("routine action machine")),
		Bot: "her", Routine: "idle-task", Connection: mobileRoutineActionConnection, Locale: "zh-CN",
	}
	resumeTarget := runTarget
	resumeTarget.Routine = "paused-task"
	ctx, cancel := context.WithTimeout(t.Context(), 8*time.Second)
	defer cancel()
	lease, revoke := context.WithCancel(ctx)
	defer revoke()
	otherLease, closeOtherLease := context.WithCancel(ctx)
	defer closeOtherLease()
	side := &androidHerRoutineActionSide{
		runEntered: make(chan struct{}), release: make(chan struct{}), changes: make(chan []byte, 2),
	}
	mux := http.NewServeMux()
	mux.Handle(herv1connect.NewHerServiceHandler(side))
	hostEnd, ownerEnd := net.Pipe()
	go transport.ServeH2(ctx, hostEnd, mux)
	h2, err := transport.NewH2Client(ownerEnd)
	if err != nil {
		t.Fatal(err)
	}
	defer h2.Close()
	o.herReach = func(_ context.Context, machine string) (herMachine, error) {
		if machine != runTarget.Machine {
			return nil, connect.NewError(connect.CodeNotFound, nil)
		}
		return herRemote{her: herv1connect.NewHerServiceClient(h2, "https://routine-action-fixture", transport.ClientNoCompression)}, nil
	}
	reject := func(target MobileHerRoutineStopTarget, proof context.Context, action MobileHerRoutineAction, state, last string) {
		t.Helper()
		if got, err := d.ActOnMobileHerRoutine(ctx, target, proof, action, state, last); got != nil || connect.CodeOf(err) != connect.CodeFailedPrecondition {
			t.Fatalf("incorrect scope or state reached action %v: %+v, %v", action, got, err)
		}
	}
	reject(runTarget, lease, MobileHerRoutineRunNow, "active", mobileRoutineActionIdleStart)
	reject(resumeTarget, lease, MobileHerRoutineResume, "paused", mobileRoutineActionPauseStart)
	streamCtx, closeStream := context.WithCancel(WithMobileHerRoutineSubscription(ctx, lease))
	defer closeStream()
	events := make(chan *herv1.OpenEvent, 3)
	done := make(chan error, 1)
	go func() {
		done <- o.HerOpen(streamCtx, runTarget.Machine, &herv1.OpenRequest{
			Setup: []*herv1.Request{{Method: "bots/subscribe", Params: []byte(`{}`)}},
		}, func(event *herv1.OpenEvent) error {
			events <- event
			return nil
		})
	}()
	next := func() *herv1.OpenEvent {
		t.Helper()
		select {
		case e := <-events:
			return e
		case err := <-done:
			t.Fatalf("routine subscription ended early: %v", err)
		case <-ctx.Done():
			t.Fatal(ctx.Err())
		}
		return nil
	}
	if opened := next().GetOpened(); opened.GetConnectionId() != runTarget.Connection {
		t.Fatal("Her did not open the selected subscription")
	}
	for _, check := range []struct {
		target MobileHerRoutineStopTarget
		action MobileHerRoutineAction
		state  string
		last   string
	}{
		{runTarget, MobileHerRoutineRunNow, "active", mobileRoutineActionIdleStart},
		{resumeTarget, MobileHerRoutineResume, "paused", mobileRoutineActionPauseStart},
	} {
		reject(check.target, otherLease, check.action, check.state, check.last)
		reject(check.target, lease, check.action, "finished", check.last)
		reject(check.target, lease, check.action, check.state, mobileRoutineActionRunStart)
		for _, change := range []func(*MobileHerRoutineStopTarget){
			func(x *MobileHerRoutineStopTarget) { x.Owner = identity.OwnerID([]byte("another owner")) },
			func(x *MobileHerRoutineStopTarget) { x.Device = strings.Repeat("z", 52) },
			func(x *MobileHerRoutineStopTarget) { x.Machine = identity.MachineID([]byte("another machine")) },
			func(x *MobileHerRoutineStopTarget) { x.Bot = "other" },
			func(x *MobileHerRoutineStopTarget) { x.Routine = "another-task" },
			func(x *MobileHerRoutineStopTarget) { x.Connection = "another-subscription" },
		} {
			asked := check.target
			change(&asked)
			reject(asked, lease, check.action, check.state, check.last)
		}
	}
	reject(resumeTarget, lease, MobileHerRoutineRunNow, "paused", mobileRoutineActionPauseStart)
	reject(runTarget, lease, MobileHerRoutineResume, "active", mobileRoutineActionIdleStart)
	if side.calls.Load() != 0 {
		t.Fatal("a rejected request reached the Her peer")
	}

	runResult := make(chan error, 1)
	go func() {
		got, err := d.ActOnMobileHerRoutine(ctx, runTarget, lease, MobileHerRoutineRunNow, "active", mobileRoutineActionIdleStart)
		if err == nil && (got == nil || got.Routine != runTarget.Routine || !got.RunRequested || got.ResumeRequested || got.StopRequested) {
			err = fmt.Errorf("unexpected Run Now acknowledgment: %+v", got)
		}
		runResult <- err
	}()
	select {
	case <-side.runEntered:
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	reject(runTarget, lease, MobileHerRoutineRunNow, "active", mobileRoutineActionIdleStart)
	close(side.release)
	if err := <-runResult; err != nil {
		t.Fatalf("Run Now did not return its exact acknowledgment: %v", err)
	}
	changed := next().GetNotification()
	if changed.GetMethod() != "bots/changed" || string(changed.GetParams()) != string(mobileRoutineActionSnapshot(true, false)) {
		t.Fatalf("Run Now unexpectedly changed the schedule or other task: %s", changed.GetParams())
	}
	reject(runTarget, lease, MobileHerRoutineRunNow, "active", mobileRoutineActionRunStart)

	got, err := d.ActOnMobileHerRoutine(ctx, resumeTarget, lease, MobileHerRoutineResume, "paused", mobileRoutineActionPauseStart)
	if err != nil || got == nil || got.Routine != resumeTarget.Routine || !got.ResumeRequested || got.RunRequested || got.StopRequested {
		t.Fatalf("wanted exact Resume acknowledgment, got %+v, %v", got, err)
	}
	changed = next().GetNotification()
	if changed.GetMethod() != "bots/changed" || string(changed.GetParams()) != string(mobileRoutineActionSnapshot(true, true)) {
		t.Fatalf("Resume unexpectedly changed the current run or the other task: %s", changed.GetParams())
	}
	reject(resumeTarget, lease, MobileHerRoutineResume, "paused", mobileRoutineActionPauseStart)
	revoke()
	reject(runTarget, lease, MobileHerRoutineRunNow, "active", mobileRoutineActionRunStart)
	closeStream()
	select {
	case <-done:
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	if side.calls.Load() != 2 {
		t.Fatal("expected exactly one Run Now and one schedule-only Resume on the Her peer")
	}
}
