package kernel

import (
	"context"
	"errors"
	"slices"
	"sync/atomic"
	"testing"
	"time"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"

	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/runtime"
	"github.com/hermeshai/hermesh/internal/runtime/scripted"
)

type exactBackgroundFixtureDriver struct {
	runtime.Driver
	failAck atomic.Bool
	calls   atomic.Int32
}

type exactBackgroundFixtureSession struct {
	runtime.Session
	runtime.ExactBackgroundController
	driver *exactBackgroundFixtureDriver
}

func (d *exactBackgroundFixtureDriver) StartSession(ctx context.Context, spec runtime.StartSpec) (runtime.Session, error) {
	sess, err := d.Driver.StartSession(ctx, spec)
	if err != nil {
		return nil, err
	}
	return &exactBackgroundFixtureSession{sess, sess.(runtime.ExactBackgroundController), d}, nil
}

func (s *exactBackgroundFixtureSession) StopExactBackgroundTask(ctx context.Context, task, item string) (bool, error) {
	s.driver.calls.Add(1)
	if s.driver.failAck.Load() {
		return false, errors.New("fixture lost provider response")
	}
	return s.ExactBackgroundController.StopExactBackgroundTask(ctx, task, item)
}

func TestAndroidExactBackgroundStopPreservesSiblingAndRequiresProviderAck(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
	defer cancel()
	driver := &exactBackgroundFixtureDriver{Driver: scripted.NewDriver()}
	eng, owner, _ := openLivenessTestEngine(t, Config{
		Drivers: map[string]runtime.Driver{"scripted": driver}, IncludeScripted: true,
	})
	defer eng.Close()
	start, err := eng.StartSession(ctx, owner, &sessionv1.StartSessionRequest{
		ProjectId: "repo", ModelSelection: &sessionv1.ModelSelection{InstanceId: "scripted"},
		InitialPrompt: "bg-daemon selected fixture|selected output\nbg-daemon untouched fixture|untouched output\nsay coding turn complete",
	})
	if err != nil {
		t.Fatal(err)
	}
	sid := start.GetSession().GetSessionId()
	first := waitForSessionStatus(t, eng, owner, sid, sessionv1.SessionStatus_SESSION_STATUS_IDLE)
	if first.GetSession().GetActiveDaemonCount() != 2 || len(first.GetBackgroundTasks()) != 2 {
		t.Fatalf("fixture did not leave two tasks: %v", first.GetBackgroundTasks())
	}
	selected := first.GetBackgroundTasks()[0]
	sibling := first.GetBackgroundTasks()[1]
	target := &sessionv1.ExactBackgroundTaskTarget{
		MachineId: start.GetSession().GetMachineId(), SessionId: sid, TaskId: selected.GetTaskId(),
		RunId: selected.GetRunId(), ItemId: selected.GetItemId(), StartedAt: selected.GetStartedAt(),
	}
	bound, err := eng.CheckStopBackgroundTask(ctx, owner, target)
	if err != nil || bound.GetProviderSessionId() != first.GetSession().GetActiveProviderSessionId() {
		t.Fatalf("exact provider not verified: %v %v", bound, err)
	}
	for i, alter := range []func(*sessionv1.ExactBackgroundTaskTarget){
		func(t *sessionv1.ExactBackgroundTaskTarget) { t.ItemId = sibling.GetItemId() },
		func(t *sessionv1.ExactBackgroundTaskTarget) { t.ProviderSessionId = "ps_different" },
		func(t *sessionv1.ExactBackgroundTaskTarget) {
			t.StartedAt = timestamppb.New(t.GetStartedAt().AsTime().Add(time.Second))
		},
	} {
		wrong := proto.Clone(bound).(*sessionv1.ExactBackgroundTaskTarget)
		alter(wrong)
		_, err := eng.StopExactBackgroundTask(ctx, owner, &sessionv1.StopExactBackgroundTaskRequest{Target: wrong, CommandId: "cmd_wrong_scope"})
		if connect.CodeOf(err) != connect.CodeFailedPrecondition {
			t.Fatalf("mismatch %d did not fail: %v", i, err)
		}
	}
	if driver.calls.Load() != 0 {
		t.Fatal("stale target reached the provider")
	}
	driver.failAck.Store(true)
	failed := &sessionv1.StopExactBackgroundTaskRequest{Target: bound, CommandId: "cmd_exact_no_ack"}
	for range 2 {
		res, err := eng.StopExactBackgroundTask(ctx, owner, failed)
		if res != nil || connect.CodeOf(err) != connect.CodeUnavailable {
			t.Fatalf("a missing provider ack reported stop: %v %v", res, err)
		}
	}
	if driver.calls.Load() != 1 {
		t.Fatal("unconfirmed stop command was transmitted again")
	}
	view, err := eng.GetSession(ctx, owner, sid)
	if err != nil || view.GetSession().GetActiveDaemonCount() != 2 {
		t.Fatalf("an unacknowledged stop mutated the projection: %v %v", view, err)
	}
	driver.failAck.Store(false)
	req := &sessionv1.StopExactBackgroundTaskRequest{Target: bound, CommandId: "cmd_exact_confirmed"}
	res, err := eng.StopExactBackgroundTask(ctx, owner, req)
	if err != nil || !res.GetStopRequested() || !proto.Equal(bound, res.GetTarget()) {
		t.Fatalf("exact stop not acknowledged: %v %v", res, err)
	}
	for {
		view, err = eng.GetSession(ctx, owner, sid)
		if err == nil && view.GetSession().GetActiveDaemonCount() == 1 {
			break
		}
		select {
		case <-ctx.Done():
			t.Fatalf("provider never settled the stopped task: %v %v", view, err)
		case <-time.After(10 * time.Millisecond):
		}
	}
	status := func(id string) sessionv1.BackgroundTaskStatus {
		i := slices.IndexFunc(view.GetBackgroundTasks(), func(task *sessionv1.BackgroundTask) bool { return task.GetTaskId() == id })
		if i < 0 {
			return sessionv1.BackgroundTaskStatus_BACKGROUND_TASK_STATUS_UNSPECIFIED
		}
		return view.GetBackgroundTasks()[i].GetStatus()
	}
	if status(selected.GetTaskId()) != sessionv1.BackgroundTaskStatus_BACKGROUND_TASK_STATUS_STOPPED ||
		status(sibling.GetTaskId()) != sessionv1.BackgroundTaskStatus_BACKGROUND_TASK_STATUS_RUNNING ||
		len(view.GetRuns()) != 1 || view.GetRuns()[0].GetStatus() != sessionv1.RunStatus_RUN_STATUS_COMPLETED {
		t.Fatalf("unrelated task or foreground run changed: %v %v", view.GetBackgroundTasks(), view.GetRuns())
	}
	replay, err := eng.StopExactBackgroundTask(ctx, owner, req)
	if err != nil || !proto.Equal(replay, res) || driver.calls.Load() != 2 {
		t.Fatalf("acknowledged stop did not return its original receipt: %v %v", replay, err)
	}
	if _, err := eng.StopExactBackgroundTask(ctx, OwnerPrincipal("other_owner", "Second device"), req); connect.CodeOf(err) != connect.CodeInvalidArgument {
		t.Fatalf("another device replayed the receipt: %v", err)
	}
}
