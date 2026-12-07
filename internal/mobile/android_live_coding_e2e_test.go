package mobile

import (
	"context"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
)

// Android builds the phase row from typed data on the real conversation stream.
func verifyAndroidLiveCodingPhases(t *testing.T, core *Core, machine string) {
	t.Helper()
	const service = "/hermesh.session.v1.SessionService/"
	var started sessionv1.StartSessionResponse
	if err := androidTestJSONCall(core, service+"StartSession", &sessionv1.StartSessionRequest{
		MachineId: machine, ProjectId: "scratch", CommandId: "android-phase-start",
		InitialPrompt: "think-open fixture\nsleep 160ms\nthink-close\ntool-sleep 160ms\nstream ready|now",
		RuntimeMode:   identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED,
		ModelSelection: &sessionv1.ModelSelection{
			InstanceId: "scripted", Model: "scripted-fast",
		},
		Workspace: &sessionv1.WorkspaceStrategy{Mode: identityv1.Workspace_WORKSPACE_IN_PLACE},
	}, &started); err != nil {
		t.Fatal(err)
	}
	id, run := started.GetSession().GetSessionId(), started.GetInitialRun().GetRunId()
	if started.GetQueuedOffline() || id == "" || run == "" {
		t.Fatalf("missing active session or run: %v", &started)
	}
	payload, err := protojson.Marshal(&sessionv1.SubscribeSessionRequest{MachineId: machine, SessionId: id})
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(t.Context(), 12*time.Second)
	defer cancel()
	stream := core.OpenJSONStream(service+"SubscribeSession", payload)
	defer core.CloseStream(stream)
	stop := context.AfterFunc(ctx, func() { core.CloseStream(stream) })
	defer stop()
	var running, reasoning, tool, reply, idle bool
	for !(running && reasoning && tool && reply && idle) {
		data, done, code, message := core.NextStreamFrame(stream)
		if done || code != "" {
			t.Fatalf("phase stream closed: %v %v (%s %s): running=%t reasoning=%t tool=%t reply=%t idle=%t",
				ctx.Err(), done, code, message, running, reasoning, tool, reply, idle)
		}
		var event sessionv1.SessionEvent
		if err := protojson.Unmarshal(data, &event); err != nil {
			t.Fatal(err)
		}
		if event.GetSessionId() != id {
			t.Fatalf("event belongs to another session: %q", event.GetSessionId())
		}
		if s := event.GetSession(); s != nil {
			if s.GetSessionId() != id || s.GetMachineId() != machine {
				t.Fatal("received an unrelated live projection")
			}
			running = running || s.GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_RUNNING &&
				s.GetActiveRunId() == run
			idle = idle || s.GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_IDLE && s.GetActiveRunId() == ""
		}
		if item := event.GetItem(); item.GetSessionId() == id && item.GetRunId() == run {
			switch item.GetKind() {
			case sessionv1.TurnItemKind_TURN_ITEM_KIND_REASONING:
				reasoning = reasoning || item.GetStreaming()
			case sessionv1.TurnItemKind_TURN_ITEM_KIND_COMMAND_EXECUTION, sessionv1.TurnItemKind_TURN_ITEM_KIND_TOOL_CALL:
				tool = tool || item.GetStatus() == "running"
			case sessionv1.TurnItemKind_TURN_ITEM_KIND_ASSISTANT_MESSAGE:
				reply = reply || item.GetStreaming()
			}
		}
	}
}
