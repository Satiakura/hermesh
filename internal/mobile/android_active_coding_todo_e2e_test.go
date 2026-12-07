package mobile

import (
	"context"
	"fmt"
	"strings"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel"
	"github.com/hermeshai/hermesh/internal/machine"
	"github.com/hermeshai/hermesh/internal/runtime"
	"github.com/hermeshai/hermesh/internal/runtime/scripted"
)

const (
	androidFirstTodoPrompt = "Draft the release notes"
	androidNextTodoPrompt  = "Review the translation"
)

type androidTodoDriver struct {
	*scripted.Driver
	update, finishFirst, startNext, finishNext chan struct{}
}

func newAndroidTodoDriver() *androidTodoDriver {
	return &androidTodoDriver{
		Driver: scripted.NewNamed("android-todo-fixture"),
		update: make(chan struct{}), finishFirst: make(chan struct{}),
		startNext: make(chan struct{}), finishNext: make(chan struct{}),
	}
}

func (d *androidTodoDriver) StartSession(ctx context.Context, spec runtime.StartSpec) (runtime.Session, error) {
	underlying, err := d.Driver.StartSession(ctx, spec)
	if err != nil {
		return nil, err
	}
	events := make(chan runtime.Event, 8)
	events <- <-underlying.Events() // Retain the scripted provider's normal startup event.
	return &androidTodoSession{Session: underlying, driver: d, events: events}, nil
}

type androidTodoSession struct {
	runtime.Session
	driver *androidTodoDriver
	events chan runtime.Event
}

func (s *androidTodoSession) Events() <-chan runtime.Event { return s.events }

func (s *androidTodoSession) StartTurn(ctx context.Context, in runtime.TurnInput) error {
	first := strings.Contains(in.Prompt, androidFirstTodoPrompt)
	if !first && !strings.Contains(in.Prompt, androidNextTodoPrompt) {
		return fmt.Errorf("unexpected TODO fixture turn")
	}
	wait := func(gate <-chan struct{}) bool {
		select {
		case <-gate:
			return true
		case <-ctx.Done():
			return false
		}
	}
	send := func(event runtime.Event) bool {
		select {
		case s.events <- event:
			return true
		case <-ctx.Done():
			return false
		}
	}
	todo := func(focus string, steps ...*sessionv1.TodoStep) bool {
		return send(runtime.Event{
			Kind: runtime.EventTodoUpdated, ItemID: "todo", HasFocus: true, Text: focus, TodoSteps: steps,
		})
	}
	go func() {
		d := s.driver
		if first {
			if !todo("Collect changes",
				&sessionv1.TodoStep{Id: "collect", Text: "Collect changes", Status: "in_progress"},
				&sessionv1.TodoStep{Id: "write", Text: "Write release notes", Status: "pending"},
			) || !wait(d.update) || !todo("Write release notes",
				&sessionv1.TodoStep{Id: "collect", Text: "Collect changes", Status: "completed"},
				&sessionv1.TodoStep{Id: "write", Text: "Write release notes", Status: "in_progress"},
			) || !wait(d.finishFirst) {
				return
			}
		} else if !wait(d.startNext) || !todo("Proofread",
			&sessionv1.TodoStep{Id: "proofread", Text: "Proofread", Status: "in_progress"},
		) || !wait(d.finishNext) {
			return
		}
		send(runtime.Event{Kind: runtime.EventTurnCompleted})
	}()
	return nil
}

// Follow Android's compact read and live JSON stream through the paired host and TLS relay.
func verifyAndroidActiveCodingTodo(t *testing.T, core *Core, host *machine.Machine, driver *androidTodoDriver) {
	t.Helper()
	const service = "/hermesh.session.v1.SessionService/"
	const todoKind = sessionv1.TurnItemKind_TURN_ITEM_KIND_TODO_LIST
	machineID := host.MachineID()
	ctx, cancel := context.WithTimeout(t.Context(), 20*time.Second)
	defer cancel()
	if _, err := host.Sessions().UpsertProviderInstance(ctx, kernel.OwnerPrincipal("android-todo-test", "Test"),
		&sessionv1.ProviderInstanceConfig{
			InstanceId: driver.Kind(), Driver: driver.Kind(), DisplayName: "Checklist fixture", Enabled: true,
		}); err != nil {
		t.Fatal(err)
	}
	var started sessionv1.StartSessionResponse
	if err := androidTestJSONCall(core, service+"StartSession", &sessionv1.StartSessionRequest{
		MachineId: machineID, ProjectId: "scratch", CommandId: "android-todo-start", InitialPrompt: androidFirstTodoPrompt,
		ModelSelection: &sessionv1.ModelSelection{InstanceId: driver.Kind(), Model: "scripted-fast"},
		RuntimeMode:    identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED,
		Workspace:      &sessionv1.WorkspaceStrategy{Mode: identityv1.Workspace_WORKSPACE_IN_PLACE},
	}, &started); err != nil {
		t.Fatal(err)
	}
	id, firstRun := started.GetSession().GetSessionId(), started.GetInitialRun().GetRunId()
	if started.GetQueuedOffline() || id == "" || firstRun == "" {
		t.Fatalf("expected an online coding turn: %v", &started)
	}
	payload, err := protojson.Marshal(&sessionv1.SubscribeSessionRequest{MachineId: machineID, SessionId: id})
	if err != nil {
		t.Fatal(err)
	}
	stream := core.OpenJSONStream(service+"SubscribeSession", payload)
	defer core.CloseStream(stream)
	stop := context.AfterFunc(ctx, func() { core.CloseStream(stream) })
	defer stop()
	next := func(label string, ready func(*sessionv1.SessionEvent) bool) *sessionv1.SessionEvent {
		t.Helper()
		for {
			data, done, code, message := core.NextStreamFrame(stream)
			if done || code != "" {
				t.Fatalf("%s: stream closed: %v (%s %s)", label, ctx.Err(), code, message)
			}
			var event sessionv1.SessionEvent
			if err := protojson.Unmarshal(data, &event); err != nil {
				t.Fatal(err)
			}
			if event.GetSessionId() != id || event.GetSession() != nil &&
				(event.GetSession().GetMachineId() != machineID || event.GetSession().GetSessionId() != id) {
				t.Fatalf("%s: mismatched session: %v", label, &event)
			}
			if ready(&event) {
				return &event
			}
		}
	}
	liveTodo := func(run, focus string) *sessionv1.SessionEvent {
		t.Helper()
		event := next(focus, func(ev *sessionv1.SessionEvent) bool {
			return ev.GetItem().GetKind() == todoKind && ev.GetItem().GetText() == focus
		})
		if s, item := event.GetSession(), event.GetItem(); s.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_RUNNING ||
			s.GetActiveRunId() != run || item.GetRunId() != run || item.GetSessionId() != id ||
			item.GetItemId() == "" || item.GetSeq() == 0 {
			t.Fatalf("TODO event lacks authoritative active-turn identity: %v", event)
		}
		return event
	}
	assertSteps := func(event *sessionv1.SessionEvent, expected ...[3]string) {
		t.Helper()
		actual := event.GetItem().GetTodoSteps()
		if len(actual) != len(expected) {
			t.Fatalf("incorrect step count: %v", actual)
		}
		for i, step := range actual {
			if got := [3]string{step.GetId(), step.GetText(), step.GetStatus()}; got != expected[i] {
				t.Fatalf("step %d: got %v, want %v", i, got, expected[i])
			}
		}
	}
	projection := func() *sessionv1.SessionProjection {
		t.Helper()
		var got sessionv1.GetSessionResponse
		if err := androidTestJSONCall(core, service+"GetSession", &sessionv1.GetSessionRequest{
			MachineId: machineID, SessionId: id, Compact: true, ItemLimit: 60,
		}, &got); err != nil {
			t.Fatal(err)
		}
		p := got.GetProjection()
		if got.GetFromCache() || p.GetSession().GetSessionId() != id || p.GetSession().GetMachineId() != machineID {
			t.Fatalf("expected a live compact projection for the exact selected session: %v", &got)
		}
		return p
	}
	checkProjection := func(active string, want ...*sessionv1.TurnItem) {
		t.Helper()
		p := projection()
		var rows []*sessionv1.TurnItem
		for _, item := range p.GetItems() {
			if item.GetKind() == todoKind {
				rows = append(rows, item)
			}
		}
		if p.GetSession().GetActiveRunId() != active || len(rows) != len(want) {
			t.Fatalf("unexpected live run or checklist rows: active=%q, items=%v", p.GetSession().GetActiveRunId(), rows)
		}
		for i, row := range rows {
			expected := want[i]
			if row.GetItemId() != expected.GetItemId() || row.GetRunId() != expected.GetRunId() ||
				row.GetText() != expected.GetText() ||
				!proto.Equal(&sessionv1.TurnItem{TodoSteps: row.GetTodoSteps()}, &sessionv1.TurnItem{TodoSteps: expected.GetTodoSteps()}) {
				t.Fatalf("compact TODO item changed or lost steps: got %v, want %v", row, expected)
			}
		}
	}
	initial := liveTodo(firstRun, "Collect changes")
	assertSteps(initial, [3]string{"collect", "Collect changes", "in_progress"}, [3]string{"write", "Write release notes", "pending"})
	checkProjection(firstRun, initial.GetItem())
	close(driver.update)
	updated := liveTodo(firstRun, "Write release notes")
	assertSteps(updated, [3]string{"collect", "Collect changes", "completed"}, [3]string{"write", "Write release notes", "in_progress"})
	if updated.GetItem().GetItemId() != initial.GetItem().GetItemId() ||
		updated.GetItem().GetSeq() != initial.GetItem().GetSeq() || updated.GetSeq() <= initial.GetSeq() {
		t.Fatalf("progress failed to update the same transcript item: %v, %v", initial, updated)
	}
	checkProjection(firstRun, updated.GetItem())
	idleAfter := func(seq uint64) {
		t.Helper()
		next("finished turn", func(ev *sessionv1.SessionEvent) bool {
			s := ev.GetSession()
			return ev.GetSeq() > seq && s.GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_IDLE && s.GetActiveRunId() == ""
		})
	}
	close(driver.finishFirst)
	idleAfter(updated.GetSeq())
	checkProjection("", updated.GetItem())

	var dispatched sessionv1.DispatchMessageResponse
	if err := androidTestJSONCall(core, service+"DispatchMessage", &sessionv1.DispatchMessageRequest{
		MachineId: machineID, SessionId: id, CommandId: "android-todo-next", Text: androidNextTodoPrompt,
	}, &dispatched); err != nil {
		t.Fatal(err)
	}
	nextRun := dispatched.GetRun().GetRunId()
	if dispatched.GetQueuedOffline() || nextRun == "" || nextRun == firstRun {
		t.Fatalf("expected a different active run: %v", &dispatched)
	}
	next("new active turn", func(ev *sessionv1.SessionEvent) bool {
		return ev.GetSession().GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_RUNNING && ev.GetSession().GetActiveRunId() == nextRun
	})
	// The unfinished first checklist remains in history; the new run has not written one yet.
	checkProjection(nextRun, updated.GetItem())
	close(driver.startNext)
	fresh := liveTodo(nextRun, "Proofread")
	assertSteps(fresh, [3]string{"proofread", "Proofread", "in_progress"})
	if fresh.GetItem().GetItemId() == updated.GetItem().GetItemId() {
		t.Fatal("provider's reusable checklist id collided with the previous run")
	}
	checkProjection(nextRun, updated.GetItem(), fresh.GetItem())
	close(driver.finishNext)
	idleAfter(fresh.GetSeq())
	checkProjection("", updated.GetItem(), fresh.GetItem())
}
