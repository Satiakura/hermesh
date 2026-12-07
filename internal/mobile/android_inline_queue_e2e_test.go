package mobile

import (
	"encoding/json"
	"strings"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"

	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
)

const androidInlineEdited = "Edited while still queued, with the attachment and quotation."
const androidQueueService = "/hermesh.session.v1.SessionService/"

func androidScopedQueue(t *testing.T, core *Core, owner, device, method string, req, res proto.Message) (string, string) {
	t.Helper()
	body, err := protojson.Marshal(req)
	if err != nil {
		t.Fatal(err)
	}
	envelope, _ := json.Marshal(map[string]any{"ownerId": owner, "deviceKeyId": device, "request": json.RawMessage(body)})
	reply, code, message := core.InvokeUnaryJSON(androidQueueService+method, envelope, 8*time.Second)
	if code == "" && res != nil && protojson.Unmarshal(reply, res) != nil {
		t.Fatalf("%s returned an invalid receipt", method)
	}
	return code, message
}

func checkAndroidInlineOfflineQueue(t *testing.T, core *Core, owner, device, machine, session string) {
	t.Helper()
	var waiting sessionv1.DispatchMessageResponse
	const command = "android-inline-waiting-followup"
	if err := androidTestJSONCall(core, androidQueueService+"DispatchMessage", &sessionv1.DispatchMessageRequest{
		CommandId: command, MachineId: machine, SessionId: session, Text: "Waiting only on this device",
	}, &waiting); err != nil || !waiting.GetQueuedOffline() || waiting.GetRun().GetRunId() != "offline_"+command {
		t.Fatalf("could not queue the disconnected follow-up: %v %v", err, &waiting)
	}
	get := &sessionv1.GetSessionRequest{MachineId: machine, SessionId: session, Compact: true, ItemLimit: 80}
	var read sessionv1.GetSessionResponse
	if code, msg := androidScopedQueue(t, core, owner, device, "GetSessionQueueInlineScoped", get, &read); code != "" ||
		!read.GetFromCache() || read.GetProjection().GetSession().GetSessionId() != session {
		t.Fatalf("could not read the exact cached queue: %s %s", code, msg)
	}
	host := &sessionv1.ManageQueueRequest{MachineId: machine, SessionId: session, RunId: "remote-queued-run",
		CommandId: "android-inline-should-not-queue-host-write", Text: "Must not get queued for a different time",
		Operation: sessionv1.QueueOperation_QUEUE_OPERATION_EDIT}
	if code, msg := androidScopedQueue(t, core, owner, device, "ManageQueueInlineScoped", host, nil); code != "unavailable" {
		t.Fatalf("a disconnected host mutation must not queue for later: %s %s", code, msg)
	}
	run := waiting.GetRun().GetRunId()
	edit := &sessionv1.ManageQueueRequest{MachineId: machine, SessionId: session, RunId: run,
		CommandId: "android-edit-local-inline", Text: "Edited locally", Operation: sessionv1.QueueOperation_QUEUE_OPERATION_EDIT}
	if code, msg := androidScopedQueue(t, core, owner, device, "ManageQueueInlineScoped", edit, nil); code != "" {
		t.Fatalf("could not explicitly edit local queued follow-up: %s %s", code, msg)
	}
	remove := &sessionv1.ManageQueueRequest{MachineId: machine, SessionId: session, RunId: run,
		CommandId: "android-remove-local-inline", Operation: sessionv1.QueueOperation_QUEUE_OPERATION_CANCEL}
	if code, msg := androidScopedQueue(t, core, owner, device, "ManageQueueInlineScoped", remove, nil); code != "" {
		t.Fatalf("could not explicitly remove local queued follow-up: %s %s", code, msg)
	}
	if code, msg := androidScopedQueue(t, core, owner, device, "ManageQueueInlineScoped", remove, nil); code != "failed_precondition" {
		t.Fatalf("stale queued follow-up still actionable: %s %s", code, msg)
	}
	var outbox sessionv1.ListOutboxResponse
	if err := androidTestJSONCall(core, androidQueueService+"ListOutbox", &sessionv1.ListOutboxRequest{MachineId: machine}, &outbox); err != nil ||
		len(outbox.GetEntries()) != 1 || outbox.GetEntries()[0].GetMethod() != "StartSession" ||
		strings.HasPrefix(outbox.GetEntries()[0].GetCommandId(), "android-inline-") {
		t.Fatalf("host mutation leaked into the outbox or original start was removed: %v %v", err, &outbox)
	}
}

func checkAndroidInlineQueue(t *testing.T, core *Core, machine, session, active string, run *sessionv1.Run, file *sessionv1.AttachmentRef) {
	t.Helper()
	var status localv1.GetStatusResponse
	if err := androidTestJSONCall(core, "GetStatus", &localv1.GetStatusRequest{}, &status); err != nil {
		t.Fatal(err)
	}
	get := &sessionv1.GetSessionRequest{MachineId: machine, SessionId: session, Compact: true, ItemLimit: 80}
	var shown sessionv1.GetSessionResponse
	if code, message := androidScopedQueue(t, core, status.GetOwnerId(), status.GetDeviceKeyId(), "GetSessionQueueInlineScoped", get, &shown); code != "" ||
		shown.GetFromCache() || shown.GetProjection().GetSession().GetActiveRunId() != active {
		t.Fatalf("fresh scoped live queue read: %s %s", code, message)
	}
	edit := &sessionv1.ManageQueueRequest{
		CommandId: "android-signed-inline-queue-edit", MachineId: machine, SessionId: session, RunId: run.GetRunId(),
		Operation: sessionv1.QueueOperation_QUEUE_OPERATION_EDIT, Text: androidInlineEdited, Attachments: []*sessionv1.AttachmentRef{file},
	}
	if code, _ := androidScopedQueue(t, core, status.GetOwnerId(), "different-device", "ManageQueueInlineScoped", edit, nil); code != "failed_precondition" {
		t.Fatalf("a different device reached live queue: %s", code)
	}
	var applied sessionv1.ManageQueueResponse
	if code, message := androidScopedQueue(t, core, status.GetOwnerId(), status.GetDeviceKeyId(), "ManageQueueInlineScoped", edit, &applied); code != "" ||
		applied.GetSession().GetActiveRunId() != active || len(applied.GetQueuedRuns()) != 1 ||
		applied.QueuedRuns[0].GetRunId() != run.GetRunId() || applied.QueuedRuns[0].GetPrompt() != androidInlineEdited ||
		len(applied.QueuedRuns[0].GetQuotes()) != 1 || !proto.Equal(applied.QueuedRuns[0].GetQuotes()[0], run.GetQuotes()[0]) {
		t.Fatalf("scoped edit was not applied to the exact still-waiting turn: %s %s %+v", code, message, &applied)
	}
}
