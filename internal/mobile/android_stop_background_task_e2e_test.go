package mobile

import (
	"context"
	"encoding/json"
	"maps"
	"slices"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/machine"
)

func TestAndroidStopBackgroundTaskRejectsBroadOrPausedRequests(t *testing.T) {
	var core Core
	const check = "AndroidCheckStopBackgroundTask"
	const stop = "AndroidStopExactBackgroundTask"
	base := map[string]any{"owner": "o_abcdefghijklmnopqrstuvwx",
		"device":  "abcdefghijklmnopqrstuvwxyz234567abcdefghijklmnopqrst",
		"machine": "m_abcdefghijklmnopqrstuvwx", "session": "s_fixture", "task": "bg_1", "run": "run_fixture",
		"item": "tool_fixture", "startedAt": "2026-01-01T00:00:00Z"}
	ready := maps.Clone(base)
	ready["providerSessionId"], ready["commandId"] = "ps_fixture", "cmd_exact_task_fixture"
	call := func(method string, body map[string]any, want string) {
		t.Helper()
		wire, err := json.Marshal(body)
		if err != nil {
			t.Fatal(err)
		}
		data, code, message := core.InvokeUnaryJSON(method, wire, time.Second)
		if code != want || len(data) != 0 {
			t.Fatalf("%s: got %s (%s), want %s without a receipt", method, code, message, want)
		}
	}
	call(check, base, "unavailable")
	call(stop, ready, "unavailable")
	call(stop, base, "invalid_argument")
	call(check, ready, "invalid_argument")
	for _, fixture := range []struct {
		method string
		body   map[string]any
	}{
		{check, base}, {stop, ready},
	} {
		for _, field := range []string{"owner", "device", "machine", "session", "task", "run", "item", "startedAt"} {
			bad := maps.Clone(fixture.body)
			delete(bad, field)
			call(fixture.method, bad, "invalid_argument")
		}
		for field, wrong := range map[string]any{"all": true, "stopScope": "session", "task": []string{"bg_1"}, "startedAt": "invalid"} {
			bad := maps.Clone(fixture.body)
			bad[field] = wrong
			call(fixture.method, bad, "invalid_argument")
		}
	}
	for _, field := range []string{"providerSessionId", "commandId"} {
		bad := maps.Clone(ready)
		bad[field] = nil
		call(stop, bad, "invalid_argument")
		bad = maps.Clone(base)
		bad[field] = nil
		call(check, bad, "invalid_argument")
	}
}

// Uses the native Android JSON entry, authenticated relay and engine. Only
// the scripted provider is fake; its daemon directives launch no processes.
func verifyAndroidStopsExactBackgroundTask(t *testing.T, core *Core, host *machine.Machine) {
	t.Helper()
	const (
		svc   = "/hermesh.session.v1.SessionService/"
		check = "AndroidCheckStopBackgroundTask"
		apply = "AndroidStopExactBackgroundTask"
	)
	const running = sessionv1.BackgroundTaskStatus_BACKGROUND_TASK_STATUS_RUNNING
	const stopped = sessionv1.BackgroundTaskStatus_BACKGROUND_TASK_STATUS_STOPPED
	ctx, cancel := context.WithTimeout(t.Context(), 35*time.Second)
	defer cancel()
	machineID := host.MachineID()
	rpc := func(method string, req, res proto.Message) {
		t.Helper()
		if err := androidTestJSONCall(core, method, req, res); err != nil {
			t.Fatal(err)
		}
	}
	var profile localv1.GetStatusResponse
	rpc("GetStatus", &localv1.GetStatusRequest{}, &profile)
	var started sessionv1.StartSessionResponse
	rpc(svc+"StartSession", &sessionv1.StartSessionRequest{
		MachineId: machineID, ProjectId: "scratch", CommandId: "android-stop-one-task-fixture",
		ModelSelection: &sessionv1.ModelSelection{InstanceId: "scripted", Model: "scripted-fast"},
		RuntimeMode:    identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED,
		Workspace:      &sessionv1.WorkspaceStrategy{Mode: identityv1.Workspace_WORKSPACE_IN_PLACE},
		InitialPrompt:  "bg-daemon Selected fixture task|fixture output\nbg-daemon Sibling fixture task|independent fixture output\nsay Foreground finished",
	}, &started)
	sessionID, origin := started.GetSession().GetSessionId(), started.GetInitialRun().GetRunId()
	if sessionID == "" || origin == "" || started.GetQueuedOffline() {
		t.Fatal("could not start the background-task fixture")
	}
	wait := func(label string, until func(*sessionv1.SessionProjection) bool) *sessionv1.SessionProjection {
		t.Helper()
		for {
			var res sessionv1.GetSessionResponse
			err := androidTestJSONCall(core, svc+"GetSession", &sessionv1.GetSessionRequest{
				MachineId: machineID, SessionId: sessionID, ItemLimit: 40, Compact: true,
			}, &res)
			if err == nil && !res.GetFromCache() && until(res.GetProjection()) {
				return res.GetProjection()
			}
			select {
			case <-ctx.Done():
				t.Fatalf("%s: %v (%v)", label, res.GetProjection(), err)
			case <-time.After(40 * time.Millisecond):
			}
		}
	}
	live := wait("two independent tasks never outlived the foreground run", func(p *sessionv1.SessionProjection) bool {
		return p.GetSession().GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_IDLE &&
			p.GetSession().GetActiveDaemonCount() == 2 && len(p.GetBackgroundTasks()) == 2
	})
	find := func(p *sessionv1.SessionProjection, match func(*sessionv1.BackgroundTask) bool) *sessionv1.BackgroundTask {
		i := slices.IndexFunc(p.GetBackgroundTasks(), match)
		if i < 0 {
			return nil
		}
		return p.GetBackgroundTasks()[i]
	}
	selected := find(live, func(task *sessionv1.BackgroundTask) bool { return task.GetTitle() == "Selected fixture task" })
	sibling := find(live, func(task *sessionv1.BackgroundTask) bool { return task.GetTitle() == "Sibling fixture task" })
	provider := live.GetSession().GetActiveProviderSessionId()
	if selected.GetStatus() != running || sibling.GetStatus() != running ||
		selected.GetTaskId() == sibling.GetTaskId() || selected.GetItemId() == "" || sibling.GetItemId() == "" ||
		selected.GetRunId() != origin || provider == "" ||
		len(live.GetRuns()) != 1 || live.GetRuns()[0].GetProviderSessionId() != provider ||
		live.GetRuns()[0].GetStatus() != sessionv1.RunStatus_RUN_STATUS_COMPLETED {
		t.Fatal("the device did not see two running tasks on the proven original provider")
	}
	stamp, err := protojson.Marshal(selected.GetStartedAt())
	var startedAt string
	if err != nil || json.Unmarshal(stamp, &startedAt) != nil || startedAt == "" {
		t.Fatal("the selected task has no immutable start time")
	}
	request := map[string]any{
		"owner": profile.GetOwnerId(), "device": profile.GetDeviceKeyId(), "machine": machineID,
		"session": sessionID, "task": selected.GetTaskId(), "run": origin,
		"item": selected.GetItemId(), "startedAt": startedAt,
	}
	invoke := func(method string, req map[string]any, out proto.Message) (string, string) {
		t.Helper()
		body, err := json.Marshal(req)
		if err != nil {
			t.Fatal(err)
		}
		data, code, msg := core.InvokeUnaryJSON(method, body, 4*time.Second)
		if code == "" && out != nil {
			if err := protojson.Unmarshal(data, out); err != nil {
				t.Fatal(err)
			}
		} else if code != "" && len(data) != 0 {
			t.Fatal("a rejected stop request returned a receipt")
		}
		return code, msg
	}
	want := &sessionv1.ExactBackgroundTaskTarget{
		MachineId: machineID, SessionId: sessionID, TaskId: selected.GetTaskId(), RunId: origin,
		ItemId: selected.GetItemId(), ProviderSessionId: provider, StartedAt: selected.GetStartedAt(),
	}
	verifyCheck := func() {
		t.Helper()
		for {
			var reviewed sessionv1.ExactBackgroundTaskTarget
			code, msg := invoke(check, request, &reviewed)
			if code == "" {
				if !proto.Equal(&reviewed, want) {
					t.Fatal("review did not echo the exact projected background task")
				}
				return
			}
			select {
			case <-ctx.Done():
				t.Fatalf("the host did not confirm this background task for review: %s (%s)", code, msg)
			case <-time.After(40 * time.Millisecond):
			}
		}
	}
	for _, wrong := range []struct{ field, value string }{
		{"item", sibling.GetItemId()},
		{"task", sibling.GetTaskId()},
		{"run", "run_other_fixture"},
		{"startedAt", selected.GetStartedAt().AsTime().Add(time.Second).Format(time.RFC3339Nano)},
	} {
		previous := request[wrong.field]
		request[wrong.field] = wrong.value
		if code, _ := invoke(check, request, nil); code != "failed_precondition" {
			t.Fatalf("review accepted another %s: %s", wrong.field, code)
		}
		request[wrong.field] = previous
	}
	verifyCheck()
	request["providerSessionId"] = "ps_other_fixture"
	request["commandId"] = "android-stop-task-exact-command"
	if code, _ := invoke(apply, request, nil); code != "failed_precondition" {
		t.Fatalf("stop accepted the wrong provider session: %s", code)
	}
	request["providerSessionId"] = provider
	request["device"] = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
	if code, _ := invoke(apply, request, nil); code != "failed_precondition" {
		t.Fatalf("stop accepted another device: %s", code)
	}
	request["device"] = profile.GetDeviceKeyId()
	request["startedAt"] = selected.GetStartedAt().AsTime().Add(time.Second).Format(time.RFC3339Nano)
	if code, _ := invoke(apply, request, nil); code != "failed_precondition" {
		t.Fatalf("stop accepted a stale task incarnation: %s", code)
	}
	request["startedAt"] = startedAt
	checkOutbox := func() {
		t.Helper()
		var pending sessionv1.ListOutboxResponse
		rpc(svc+"ListOutbox", &sessionv1.ListOutboxRequest{MachineId: machineID}, &pending)
		if len(pending.GetEntries()) != 0 {
			t.Fatal("the stop was placed in the owner's offline outbox")
		}
	}
	if err := host.SetMeshPaused(true); err != nil {
		t.Fatal(err)
	}
	defer func() { _ = host.SetMeshPaused(false) }()
	if code, msg := invoke(apply, request, nil); code != "unavailable" {
		t.Fatalf("offline stop did not fail explicitly: %s (%s)", code, msg)
	}
	checkOutbox()
	if err := host.SetMeshPaused(false); err != nil {
		t.Fatal(err)
	}
	delete(request, "providerSessionId")
	delete(request, "commandId")
	verifyCheck()
	request["providerSessionId"], request["commandId"] = provider, "android-stop-task-exact-command"
	before := wait("rejected attempts changed the live background task or its sibling", func(p *sessionv1.SessionProjection) bool {
		return find(p, func(task *sessionv1.BackgroundTask) bool { return task.GetTaskId() == selected.GetTaskId() }).GetStatus() == running &&
			find(p, func(task *sessionv1.BackgroundTask) bool { return task.GetTaskId() == sibling.GetTaskId() }).GetStatus() == running
	})
	payload, err := protojson.Marshal(&sessionv1.SubscribeSessionRequest{MachineId: machineID, SessionId: sessionID,
		AfterSeq: before.GetSession().GetProgress().GetLastEventSeq()})
	if err != nil {
		t.Fatal(err)
	}
	stream := core.OpenJSONStream(svc+"SubscribeSession", payload)
	defer core.CloseStream(stream)
	stopStream := context.AfterFunc(ctx, func() { core.CloseStream(stream) })
	defer stopStream()
	var ack sessionv1.StopExactBackgroundTaskResponse
	if code, msg := invoke(apply, request, &ack); code != "" || !ack.GetStopRequested() || !proto.Equal(ack.GetTarget(), want) {
		t.Fatalf("the host did not acknowledge exactly the selected stop request: %s (%s)", code, msg)
	}
	for {
		data, done, code, msg := core.NextStreamFrame(stream)
		if done || code != "" {
			t.Fatalf("the provider never published the terminal update: %s (%s), %v", code, msg, ctx.Err())
		}
		var event sessionv1.SessionEvent
		if err := protojson.Unmarshal(data, &event); err != nil {
			t.Fatal(err)
		}
		task := event.GetBackgroundTask()
		if task.GetTaskId() == sibling.GetTaskId() && task.GetStatus() != running {
			t.Fatal("a different task was stopped alongside the requested one")
		}
		if event.GetType() == "background_task.updated" && task.GetTaskId() == selected.GetTaskId() && task.GetStatus() == stopped {
			if task.GetSessionId() != sessionID || task.GetRunId() != origin || task.GetItemId() != selected.GetItemId() ||
				!proto.Equal(task.GetStartedAt(), selected.GetStartedAt()) {
				t.Fatal("terminal event belonged to another incarnation of the task")
			}
			break
		}
	}
	var replay sessionv1.StopExactBackgroundTaskResponse
	if code, msg := invoke(apply, request, &replay); code != "" || !proto.Equal(&replay, &ack) {
		t.Fatalf("the same command did not replay its exact acknowledgement: %s (%s)", code, msg)
	}
	wait("stopping one task did not preserve the other task and the completed turn", func(p *sessionv1.SessionProjection) bool {
		return p.GetSession().GetActiveDaemonCount() == 1 && len(p.GetRuns()) == 1 &&
			p.GetRuns()[0].GetStatus() == sessionv1.RunStatus_RUN_STATUS_COMPLETED &&
			find(p, func(task *sessionv1.BackgroundTask) bool { return task.GetTaskId() == selected.GetTaskId() }).GetStatus() == stopped &&
			find(p, func(task *sessionv1.BackgroundTask) bool { return task.GetTaskId() == sibling.GetTaskId() }).GetStatus() == running
	})
	checkOutbox()
}
