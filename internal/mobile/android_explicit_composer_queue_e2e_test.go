package mobile

import (
	"context"
	"testing"
	"time"

	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
)

// A long-press Send uses the same Android dispatch, with Queue chosen instead
// of Auto. Exercise a host that can actually receive messages during a turn.
func verifyAndroidExplicitComposerQueue(t *testing.T, core *Core, machine string) {
	t.Helper()
	const service = "/hermesh.session.v1.SessionService/"
	call := func(method string, req, res proto.Message) {
		t.Helper()
		if err := androidTestJSONCall(core, service+method, req, res); err != nil {
			t.Fatal(err)
		}
	}
	var file sessionv1.UploadBlobResponse
	call("UploadBlob", &sessionv1.UploadBlobRequest{MachineId: machine,
		Name: "composer-queue.txt", MimeType: "text/plain", Data: []byte("Queued attachment\n")}, &file)
	if file.GetAttachment().GetBlobSha256() == "" {
		t.Fatal("UploadBlob returned no attachment")
	}
	var start sessionv1.StartSessionResponse
	call("StartSession", &sessionv1.StartSessionRequest{
		MachineId: machine, ProjectId: "scratch", CommandId: "android-explicit-queue-start",
		InitialPrompt: "stream Original output| continues\nsleep 6s\nsay Original turn completed",
		RuntimeMode:   identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED,
		ModelSelection: &sessionv1.ModelSelection{
			InstanceId: "scripted", Model: "scripted-fast",
		},
		Workspace: &sessionv1.WorkspaceStrategy{Mode: identityv1.Workspace_WORKSPACE_IN_PLACE},
	}, &start)
	session, original := start.GetSession().GetSessionId(), start.GetInitialRun().GetRunId()
	if start.GetQueuedOffline() || session == "" || original == "" {
		t.Fatalf("start returned no active turn: %v", &start)
	}
	ctx, cancel := context.WithTimeout(t.Context(), 22*time.Second)
	defer cancel()
	wait := func(label string, ready func(*sessionv1.SessionProjection) bool) {
		t.Helper()
		for {
			var read sessionv1.GetSessionResponse
			err := androidTestJSONCall(core, service+"GetSession", &sessionv1.GetSessionRequest{
				MachineId: machine, SessionId: session, Compact: true, ItemLimit: 40,
			}, &read)
			if err == nil && !read.GetFromCache() && ready(read.GetProjection()) {
				return
			}
			select {
			case <-ctx.Done():
				t.Fatalf("%s: %v (%v), %v", label, ctx.Err(), err, read.GetProjection())
			case <-time.After(50 * time.Millisecond):
			}
		}
	}
	var source string
	wait("original turn did not start streaming", func(p *sessionv1.SessionProjection) bool {
		for _, item := range p.GetItems() {
			if item.GetRunId() == original && item.GetKind() == sessionv1.TurnItemKind_TURN_ITEM_KIND_ASSISTANT_MESSAGE &&
				item.GetText() == "Original output continues" {
				source = item.GetItemId()
			}
		}
		return source != "" && p.GetSession().GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_RUNNING &&
			p.GetSession().GetActiveRunId() == original
	})

	quote := &sessionv1.MessageQuote{ItemId: source, Text: "Original output", Partial: true}
	const next = "Next turn with the attachment and quotation."
	var queued sessionv1.DispatchMessageResponse
	call("DispatchMessage", &sessionv1.DispatchMessageRequest{
		CommandId: "android-explicit-queue-send", MachineId: machine, SessionId: session,
		Intent: sessionv1.DispatchIntent_DISPATCH_INTENT_QUEUE, Text: next,
		Attachments: []*sessionv1.AttachmentRef{file.GetAttachment()}, Quotes: []*sessionv1.MessageQuote{quote},
	}, &queued)
	run := queued.GetRun()
	if queued.GetQueuedOffline() || queued.GetSteeredActiveRun() ||
		queued.GetSession().GetActiveRunId() != original || queued.GetSession().GetSessionId() != session ||
		run.GetRunId() == "" || run.GetRunId() == original || run.GetStatus() != sessionv1.RunStatus_RUN_STATUS_QUEUED ||
		run.GetIntent() != sessionv1.DispatchIntent_DISPATCH_INTENT_QUEUE || run.GetPrompt() != next ||
		len(run.GetAttachments()) != 1 || !proto.Equal(run.GetAttachments()[0], file.GetAttachment()) ||
		len(run.GetQuotes()) != 1 || !proto.Equal(run.GetQuotes()[0], quote) {
		t.Fatalf("explicit queue changed the active turn or lost its own draft: %v", &queued)
	}
	var auto sessionv1.DispatchMessageResponse
	call("DispatchMessage", &sessionv1.DispatchMessageRequest{
		CommandId: "android-auto-composer-send", MachineId: machine, SessionId: session, Text: "Default send fixture",
	}, &auto)
	if !auto.GetSteeredActiveRun() || auto.GetRun().GetRunId() != original {
		t.Fatalf("this fixture did not have live steering available for a default send: %v", &auto)
	}
	checkAndroidInlineQueue(t, core, machine, session, original, run, file.GetAttachment())
	wait("explicitly queued message did not become a separate next turn", func(p *sessionv1.SessionProjection) bool {
		for _, item := range p.GetItems() {
			if item.GetRunId() == run.GetRunId() && item.GetKind() == sessionv1.TurnItemKind_TURN_ITEM_KIND_USER_MESSAGE {
				return item.GetText() == androidInlineEdited && len(item.GetAttachments()) == 1 && len(item.GetQuotes()) == 1 &&
					proto.Equal(item.GetAttachments()[0], file.GetAttachment()) && proto.Equal(item.GetQuotes()[0], quote)
			}
		}
		return false
	})
}
