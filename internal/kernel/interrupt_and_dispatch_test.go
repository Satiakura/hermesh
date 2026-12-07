package kernel

import (
	"context"
	"slices"
	"testing"
	"time"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/runtime"
	"github.com/hermeshai/hermesh/internal/runtime/scripted"
)

func TestAndroidInterruptAndDispatchOnlyStopsExactActiveRun(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 18*time.Second)
	defer cancel()
	driver := scripted.NewNamed("acp")
	driver.DisableSteer = true
	eng, owner, _ := openLivenessTestEngine(t, Config{Drivers: map[string]runtime.Driver{"acp": driver}})
	defer eng.Close()
	_, err := eng.UpsertProviderInstance(ctx, owner, &sessionv1.ProviderInstanceConfig{
		InstanceId: "fixture-android-acp", Driver: "acp", AcpFlavor: "antigravity", Enabled: true,
	})
	if err != nil {
		t.Fatal(err)
	}
	started, err := eng.StartSession(ctx, owner, &sessionv1.StartSessionRequest{
		ProjectId: "repo", ModelSelection: &sessionv1.ModelSelection{InstanceId: "fixture-android-acp", Model: "fixture"},
		RuntimeMode: identityv1.RuntimeMode_RUNTIME_MODE_AUTO_EDITS, InitialPrompt: "sleep 12s\nsay original should not finish",
	})
	if err != nil {
		t.Fatal(err)
	}
	target := &sessionv1.InterruptAndDispatchTarget{
		MachineId: started.GetSession().GetMachineId(), SessionId: started.GetSession().GetSessionId(), RunId: started.GetSession().GetActiveRunId(),
	}
	for deadline := time.Now().Add(5 * time.Second); ; {
		err = eng.CheckInterruptAndDispatch(ctx, owner, target)
		if err == nil {
			break
		}
		if time.Now().After(deadline) || ctx.Err() != nil {
			t.Fatalf("active turn never qualified: %v", err)
		}
		time.Sleep(10 * time.Millisecond)
	}
	tail, err := eng.DispatchMessage(ctx, owner, &sessionv1.DispatchMessageRequest{
		SessionId: target.GetSessionId(), Text: "say this stays behind", Intent: sessionv1.DispatchIntent_DISPATCH_INTENT_QUEUE,
	})
	if err != nil || tail.GetRun().GetStatus() != sessionv1.RunStatus_RUN_STATUS_QUEUED {
		t.Fatalf("queue older follow-up: %v %v", tail, err)
	}
	proj, err := eng.GetSession(ctx, owner, target.GetSessionId())
	if err != nil {
		t.Fatal(err)
	}
	var quoteID string
	for _, item := range proj.GetItems() {
		if item.GetRunId() == target.GetRunId() && item.GetKind() == sessionv1.TurnItemKind_TURN_ITEM_KIND_USER_MESSAGE {
			quoteID = item.GetItemId()
			break
		}
	}
	if quoteID == "" {
		t.Fatal("no user message available to quote")
	}
	ref, err := eng.st.PutBlob("note.md", "text/markdown", []byte("fixture note"))
	if err != nil {
		t.Fatal(err)
	}
	req := &sessionv1.InterruptAndDispatchRequest{
		Target: target, CommandId: "cmd_android_interrupt_and_dispatch", Text: "say review the report",
		Locale: "en", Attachments: []*sessionv1.AttachmentRef{ref},
		Quotes: []*sessionv1.MessageQuote{{ItemId: quoteID, Text: "original", Partial: true, Own: false}},
	}
	undesired := proto.Clone(req).(*sessionv1.InterruptAndDispatchRequest)
	undesired.Target.RunId = tail.GetRun().GetRunId()
	if _, err := eng.InterruptAndDispatch(ctx, owner, undesired); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("accepted stale/queued run: %v", err)
	}
	missing := proto.Clone(req).(*sessionv1.InterruptAndDispatchRequest)
	missing.Attachments[0].BlobSha256 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
	if _, err := eng.InterruptAndDispatch(ctx, owner, missing); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("accepted a missing attachment: %v", err)
	}
	shell := proto.Clone(req).(*sessionv1.InterruptAndDispatchRequest)
	shell.Text = "! echo blocked"
	if _, err := eng.InterruptAndDispatch(ctx, owner, shell); connect.CodeOf(err) != connect.CodeInvalidArgument {
		t.Fatalf("accepted direct shell shortcut: %v", err)
	}
	client := GrantPrincipal(&identityv1.Grant{ClientId: "fixture_client"})
	if _, err := eng.InterruptAndDispatch(ctx, client, req); connect.CodeOf(err) != connect.CodePermissionDenied {
		t.Fatalf("accepted external caller: %v", err)
	}
	uncommitted, err := eng.GetSession(ctx, owner, target.GetSessionId())
	if err != nil || uncommitted.GetSession().GetQueuedRunCount() != 1 ||
		uncommitted.GetSession().GetActiveRunId() != target.GetRunId() {
		t.Fatalf("rejected operations changed the active run/queue: %v %v", uncommitted.GetSession(), err)
	}
	accepted, err := eng.InterruptAndDispatch(ctx, owner, req)
	next := accepted.GetRun()
	if err != nil || !proto.Equal(accepted.GetTarget(), target) || next.GetRunId() == "" || next.GetRunId() == target.GetRunId() ||
		next.GetStatus() != sessionv1.RunStatus_RUN_STATUS_QUEUED || next.GetQueueOrder() >= tail.GetRun().GetQueueOrder() ||
		accepted.GetSession().GetQueuedRunCount() != 2 || accepted.GetSession().GetQueueHeld() ||
		next.GetRuntimeMode() != identityv1.RuntimeMode_RUNTIME_MODE_AUTO_EDITS ||
		len(next.GetAttachments()) != 1 || !proto.Equal(next.Attachments[0], ref) || len(next.GetQuotes()) != 1 || !next.Quotes[0].GetOwn() {
		t.Fatalf("invalid exact interrupt receipt: %v %v", accepted, err)
	}
	ended := waitForSessionStatus(t, eng, owner, target.GetSessionId(), sessionv1.SessionStatus_SESSION_STATUS_IDLE)
	var completed []string
	var interrupted bool
	for _, run := range ended.GetRuns() {
		switch run.GetStatus() {
		case sessionv1.RunStatus_RUN_STATUS_INTERRUPTED:
			interrupted = interrupted || run.GetRunId() == target.GetRunId()
		case sessionv1.RunStatus_RUN_STATUS_COMPLETED:
			completed = append(completed, run.GetRunId())
		}
	}
	if !interrupted || !slices.Equal(completed, []string{next.GetRunId(), tail.GetRun().GetRunId()}) {
		t.Fatalf("did not interrupt only the exact run and preserve follow-up order: %v", ended.GetRuns())
	}
	replay, err := eng.InterruptAndDispatch(ctx, owner, req)
	if err != nil || !proto.Equal(accepted, replay) {
		t.Fatalf("lost-response replay changed the receipt: %v %v", replay, err)
	}
	revised := proto.Clone(req).(*sessionv1.InterruptAndDispatchRequest)
	revised.Text = "say modified request"
	if _, err := eng.InterruptAndDispatch(ctx, owner, revised); connect.CodeOf(err) != connect.CodeInvalidArgument {
		t.Fatalf("same command id accepted a different prompt: %v", err)
	}
	if _, err := eng.InterruptAndDispatch(ctx, OwnerPrincipal("other_owner_device", "Another device"), req); connect.CodeOf(err) != connect.CodeInvalidArgument {
		t.Fatalf("same command id revealed the earlier device's receipt: %v", err)
	}
	revised.CommandId = "cmd_fresh_against_interrupted_turn"
	if _, err := eng.InterruptAndDispatch(ctx, owner, revised); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("stale active run unexpectedly started on an idle session: %v", err)
	}
}
