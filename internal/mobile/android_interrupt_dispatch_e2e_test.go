package mobile

import (
	"context"
	"encoding/json"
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

func verifyAndroidInterruptAndDispatch(t *testing.T, core *Core, host *machine.Machine) {
	t.Helper()
	const svc = "/hermesh.session.v1.SessionService/"
	const check = "AndroidCheckInterruptAndDispatch"
	const send = "AndroidInterruptAndDispatch"
	machineID := host.MachineID()
	ctx, cancel := context.WithTimeout(t.Context(), 35*time.Second)
	defer cancel()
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
		MachineId: machineID, ProjectId: "scratch", CommandId: "android-active-turn-fixture-start",
		InitialPrompt: "say The first turn already finished", RuntimeMode: identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED,
		Workspace: &sessionv1.WorkspaceStrategy{Mode: identityv1.Workspace_WORKSPACE_IN_PLACE},
		// The shared test machine runs a separate non-steering scripted driver.
		ModelSelection: &sessionv1.ModelSelection{InstanceId: "fake", Model: "scripted-fast"},
	}, &started)
	id, previous := started.GetSession().GetSessionId(), started.GetInitialRun().GetRunId()
	if started.GetQueuedOffline() || id == "" || previous == "" {
		t.Fatal("could not start the exact-turn fixture")
	}
	wait := func(label string, until func(*sessionv1.SessionProjection) bool) *sessionv1.SessionProjection {
		t.Helper()
		for {
			var res sessionv1.GetSessionResponse
			err := androidTestJSONCall(core, svc+"GetSession", &sessionv1.GetSessionRequest{
				MachineId: machineID, SessionId: id, Compact: true, ItemLimit: 50,
			}, &res)
			if err == nil && !res.GetFromCache() && until(res.GetProjection()) {
				return res.GetProjection()
			}
			select {
			case <-ctx.Done():
				t.Fatalf("%s: %v, %v", label, err, res.GetProjection())
			case <-time.After(35 * time.Millisecond):
			}
		}
	}
	idle := func(want uint32) func(*sessionv1.SessionProjection) bool {
		return func(p *sessionv1.SessionProjection) bool {
			return p.GetSession().GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_IDLE &&
				p.GetSession().GetProgress().GetTurnCount() == want
		}
	}
	wait("first turn never settled", idle(1))
	var active sessionv1.DispatchMessageResponse
	const oldPrompt = "say Selected active turn\nsleep 60s\nsay This tail must never finish"
	rpc(svc+"DispatchMessage", &sessionv1.DispatchMessageRequest{
		MachineId: machineID, SessionId: id, CommandId: "android-active-turn-fixture-running", Text: oldPrompt,
	}, &active)
	runningID := active.GetRun().GetRunId()
	var itemID string
	wait("selected turn never began streaming", func(p *sessionv1.SessionProjection) bool {
		if runningID == "" || p.GetSession().GetActiveRunId() != runningID {
			return false
		}
		for _, it := range p.GetItems() {
			if it.GetRunId() == runningID && it.GetKind() == sessionv1.TurnItemKind_TURN_ITEM_KIND_USER_MESSAGE &&
				it.GetText() == oldPrompt {
				itemID = it.GetItemId()
			}
		}
		return itemID != "" && slices.ContainsFunc(p.GetItems(), func(it *sessionv1.TurnItem) bool {
			return it.GetRunId() == runningID && it.GetKind() == sessionv1.TurnItemKind_TURN_ITEM_KIND_ASSISTANT_MESSAGE &&
				it.GetText() == "Selected active turn"
		})
	})
	scope := func(run string) map[string]any {
		return map[string]any{"owner": profile.GetOwnerId(), "device": profile.GetDeviceKeyId(),
			"machine": machineID, "session": id, "run": run}
	}
	invoke := func(method string, req map[string]any, res proto.Message) (string, string) {
		t.Helper()
		body, err := json.Marshal(req)
		if err != nil {
			t.Fatal(err)
		}
		data, code, message := core.InvokeUnaryJSON(method, body, 4*time.Second)
		if code == "" && res != nil {
			if err := protojson.Unmarshal(data, res); err != nil {
				t.Fatal(err)
			}
		}
		return code, message
	}
	target := &sessionv1.InterruptAndDispatchTarget{MachineId: machineID, SessionId: id, RunId: runningID}
	verifyCheck := func() {
		t.Helper()
		for {
			var checked sessionv1.InterruptAndDispatchTarget
			code, msg := invoke(check, scope(runningID), &checked)
			if code == "" {
				if !proto.Equal(&checked, target) {
					t.Fatal("eligibility described a different turn")
				}
				return
			}
			select {
			case <-ctx.Done():
				t.Fatalf("remote host did not confirm the exact active turn: %s (%s)", code, msg)
			case <-time.After(50 * time.Millisecond):
			}
		}
	}
	verifyCheck()
	if code, _ := invoke(check, scope(previous), nil); code != "failed_precondition" {
		t.Fatalf("a completed prior turn appeared eligible: %s", code)
	}
	var queued sessionv1.DispatchMessageResponse
	rpc(svc+"DispatchMessage", &sessionv1.DispatchMessageRequest{
		MachineId: machineID, SessionId: id, CommandId: "android-active-turn-existing-queue",
		Text: "say Original queued follow-up", Intent: sessionv1.DispatchIntent_DISPATCH_INTENT_QUEUE,
	}, &queued)
	if queued.GetQueuedOffline() || queued.GetSession().GetActiveRunId() != runningID ||
		queued.GetRun().GetStatus() != sessionv1.RunStatus_RUN_STATUS_QUEUED {
		t.Fatal("the waiting prompt was not queued on the active machine")
	}
	checkOutbox := func() {
		t.Helper()
		var pending sessionv1.ListOutboxResponse
		rpc(svc+"ListOutbox", &sessionv1.ListOutboxRequest{MachineId: machineID}, &pending)
		if len(pending.GetEntries()) != 0 {
			t.Fatal("an exact-turn action was queued for offline delivery")
		}
	}
	if err := host.SetMeshPaused(true); err != nil {
		t.Fatal(err)
	}
	defer func() { _ = host.SetMeshPaused(false) }()
	offline := scope(runningID)
	offline["commandId"], offline["text"] = "android-active-turn-offline", "say Must never be sent offline"
	if code, msg := invoke(send, offline, nil); code != "unavailable" {
		t.Fatalf("offline host did not explicitly refuse sending: %s (%s)", code, msg)
	}
	checkOutbox()
	if err := host.SetMeshPaused(false); err != nil {
		t.Fatal(err)
	}
	verifyCheck()

	var uploaded sessionv1.UploadBlobResponse
	rpc(svc+"UploadBlob", &sessionv1.UploadBlobRequest{MachineId: machineID,
		Name: "interrupt.txt", MimeType: "text/plain", Data: []byte("Guarded fixture attachment")}, &uploaded)
	wireRef, err := protojson.Marshal(uploaded.GetAttachment())
	if err != nil || uploaded.GetAttachment().GetBlobSha256() == "" {
		t.Fatal("could not stage the replacement attachment")
	}
	const followUp = "say Confirmed replacement prompt"
	input := scope(runningID)
	input["commandId"], input["text"], input["locale"] = "android-active-turn-replacement", followUp, "en"
	input["attachments"] = []json.RawMessage{wireRef}
	input["quotes"] = []map[string]any{{"itemId": itemID, "text": "Selected active turn", "partial": true}}
	input["run"] = previous
	if code, _ := invoke(send, input, nil); code != "failed_precondition" {
		t.Fatalf("a stale confirmation was accepted: %s", code)
	}
	wait("a refused operation modified the active turn or queue", func(p *sessionv1.SessionProjection) bool {
		return p.GetSession().GetActiveRunId() == runningID && p.GetSession().GetQueuedRunCount() == 1 && len(p.GetRuns()) == 3
	})
	input["run"] = runningID
	var accepted sessionv1.InterruptAndDispatchResponse
	if code, msg := invoke(send, input, &accepted); code != "" {
		t.Fatalf("confirmed interrupt and send: %s (%s)", code, msg)
	}
	run := accepted.GetRun()
	if !proto.Equal(accepted.GetTarget(), target) || accepted.GetSession().GetSessionId() != id ||
		run.GetRunId() == "" || run.GetRunId() == runningID || run.GetStatus() != sessionv1.RunStatus_RUN_STATUS_QUEUED ||
		run.GetPrompt() != followUp || run.GetQueueOrder() >= queued.GetRun().GetQueueOrder() ||
		len(run.GetAttachments()) != 1 || !proto.Equal(run.GetAttachments()[0], uploaded.GetAttachment()) ||
		len(run.GetQuotes()) != 1 || run.GetQuotes()[0].GetItemId() != itemID {
		t.Fatal("the host did not acknowledge exactly one replacement with its content before earlier queued work")
	}
	final := wait("replacement and previous waiting work did not complete", idle(4))
	runs := final.GetRuns()
	if !slices.EqualFunc(runs, []string{previous, runningID, run.GetRunId(), queued.GetRun().GetRunId()},
		func(got *sessionv1.Run, want string) bool { return got.GetRunId() == want }) ||
		runs[1].GetStatus() != sessionv1.RunStatus_RUN_STATUS_INTERRUPTED ||
		runs[2].GetStatus() != sessionv1.RunStatus_RUN_STATUS_COMPLETED ||
		runs[3].GetStatus() != sessionv1.RunStatus_RUN_STATUS_COMPLETED {
		t.Fatalf("unexpected execution or stop order: %v", runs)
	}
	var replay sessionv1.InterruptAndDispatchResponse
	if code, msg := invoke(send, input, &replay); code != "" || !proto.Equal(&accepted, &replay) {
		t.Fatalf("lost-response replay did not return the original receipt: %s (%s)", code, msg)
	}
	input["text"] = "say A different draft must not reuse this receipt"
	if code, _ := invoke(send, input, nil); code != "invalid_argument" {
		t.Fatalf("modified payload reused a command receipt: %s", code)
	}
	wait("replay created another turn", idle(4))
	checkOutbox()
}
