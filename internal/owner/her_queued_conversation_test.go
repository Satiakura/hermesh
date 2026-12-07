package owner

import (
	"bytes"
	"crypto/sha256"
	"errors"
	"fmt"
	"strings"
	"testing"

	"connectrpc.com/connect"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel"
	"github.com/hermeshai/hermesh/pkg/identity"
	"google.golang.org/protobuf/types/known/timestamppb"
)

func TestAndroidReadAndDiscardQueuedHerConversation(t *testing.T) {
	ctx := t.Context()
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
	ownerID := identity.OwnerID(identity.MarshalPublicKey(key.Public()))
	o.mu.Lock()
	o.ownerID, o.rootPub = ownerID, key.Public()
	o.mu.Unlock()
	machine := "m_" + strings.Repeat("b", 24)
	base := MobileQueuedHerTarget{Owner: ownerID, Device: identity.KeyID(key.Public()), Machine: machine}
	nextID := func(n int) string { return fmt.Sprintf("s_%s_%026d", kernel.SessionPrefix(machine), n) }
	originalBytes := [][]byte{bytes.Repeat([]byte("abcdefghij"), 7), bytes.Repeat([]byte("The original notes.\n\n"), 2)}
	ref1 := &sessionv1.AttachmentRef{BlobSha256: fmt.Sprintf("%x", sha256.Sum256(originalBytes[0])),
		Name: "review.png", MimeType: "image/png", SizeBytes: uint64(len(originalBytes[0]))}
	ref2 := &sessionv1.AttachmentRef{BlobSha256: fmt.Sprintf("%x", sha256.Sum256(originalBytes[1])),
		Name: "private/path.txt", MimeType: "invalid MIME with a secret", SizeBytes: uint64(len(originalBytes[1]))}
	refs := []*sessionv1.AttachmentRef{ref1, ref2}
	writeBlobs := func() {
		t.Helper()
		for i, ref := range refs {
			if _, err := o.st.db.Exec(`INSERT OR REPLACE INTO sessions_blobs(sha256, name, mime_type, data, created_at)
				VALUES(?, 'a-different-blob-label', 'different/mime', ?, 1)`,
				ref.GetBlobSha256(), originalBytes[i]); err != nil {
				t.Fatal(err)
			}
		}
	}
	writeBlobs()
	insert := func(n int, provider string, entries ...*sessionv1.AttachmentRef) (MobileQueuedHerTarget, string) {
		t.Helper()
		target := base
		target.Session = nextID(n)
		command := fmt.Sprintf("queued-her-fixture-%d", n)
		if len(entries) == 0 {
			entries = refs
		}
		r := &sessionv1.StartSessionRequest{CommandId: command, MachineId: machine, ProjectId: kernel.ScratchProjectID,
			ModelSelection: &sessionv1.ModelSelection{InstanceId: provider}, Attachments: entries, InitialPrompt: "Exact original\nprompt"}
		if prior, err := o.claimSessionStart(r, machine); err != nil || prior != nil {
			t.Fatalf("claim: %v %v", prior, err)
		}
		now := timestamppb.Now()
		s := &sessionv1.Session{SessionId: target.Session, MachineId: machine, ProjectId: r.ProjectId,
			ModelSelection: r.ModelSelection, Agent: provider, Title: "Same conversation title", CreatedAt: now, UpdatedAt: now,
			OfflineQueued: true, Status: sessionv1.SessionStatus_SESSION_STATUS_QUEUED}
		run := &sessionv1.Run{RunId: "run-original", SessionId: target.Session, Ordinal: 1,
			Status: sessionv1.RunStatus_RUN_STATUS_QUEUED, Prompt: r.InitialPrompt, CreatedAt: now}
		projection := &sessionv1.SessionProjection{Session: s, Runs: []*sessionv1.Run{run}, Items: []*sessionv1.TurnItem{
			{ItemId: "original", SessionId: target.Session, RunId: run.RunId, Seq: 1,
				Kind: sessionv1.TurnItemKind_TURN_ITEM_KIND_USER_MESSAGE, Text: r.InitialPrompt, Attachments: entries},
			{ItemId: "other", SessionId: target.Session, RunId: "another-run", Seq: 2,
				Kind: sessionv1.TurnItemKind_TURN_ITEM_KIND_USER_MESSAGE, Text: "Never show other content", Attachments: refs},
		}}
		if _, err := o.queueSessionStart(r, &sessionv1.StartSessionResponse{Session: s, InitialRun: run, QueuedOffline: true}, projection); err != nil {
			t.Fatal(err)
		}
		return target, command
	}
	target, command := insert(1, "her")
	mapped, mappedCommand := insert(2, "her")
	terminal, terminalCommand := insert(3, "her")
	unconfirmed, unconfirmedCommand := insert(4, "her")
	coding, _ := insert(5, "codex")

	checkPending := func(target MobileQueuedHerTarget, status sessionv1.SessionStatus) {
		t.Helper()
		read, err := d.MobileReadQueuedHer(ctx, target)
		if err != nil || read.Session.GetSessionId() != target.Session || read.Session.GetStatus() != status ||
			!read.Session.GetOfflineQueued() || read.Session.GetProviderSessionRef() != "" || read.Session.GetError() != "" ||
			read.Pending == nil || read.Pending.Text != "Exact original\nprompt" || len(read.Pending.Attachments) != 2 {
			t.Fatalf("pending display: %+v, %v", read, err)
		}
		if ref := read.Pending.Attachments[0]; ref != (MobileQueuedHerAttachment{"review.png", "image/png", ref1.SizeBytes}) {
			t.Fatalf("exact original attachment order/metadata lost: %+v", ref)
		}
		if ref := read.Pending.Attachments[1]; ref != (MobileQueuedHerAttachment{"Attachment", "application/octet-stream", ref2.SizeBytes}) {
			t.Fatalf("private filename or malformed MIME escaped projection: %+v", ref)
		}
	}
	checkPending(target, sessionv1.SessionStatus_SESSION_STATUS_QUEUED)

	checkAttachment := func(target MobileQueuedHerTarget, index int, name, mime string) {
		t.Helper()
		got, err := d.MobileReadQueuedHerAttachment(ctx, target, index)
		if err != nil || got.GetSizeBytes() != uint64(len(originalBytes[index])) ||
			got.GetName() != name || got.GetMimeType() != mime || !bytes.Equal(got.GetData(), originalBytes[index]) {
			t.Fatalf("read selected queued attachment %d: %v %v", index, got, err)
		}
	}
	checkUnavailableAttachment := func(target MobileQueuedHerTarget, index int, code connect.Code) {
		t.Helper()
		if got, err := d.MobileReadQueuedHerAttachment(ctx, target, index); got != nil || connect.CodeOf(err) != code {
			t.Fatalf("queued attachment %d returned %v %v; expected %s", index, got, err, code)
		}
	}
	checkAttachment(target, 0, "review.png", "image/png")
	checkAttachment(target, 1, "Attachment", "application/octet-stream")
	checkUnavailableAttachment(target, -1, connect.CodeInvalidArgument)
	checkUnavailableAttachment(target, 2, connect.CodeNotFound)
	checkUnavailableAttachment(target, 10, connect.CodeInvalidArgument)

	// The provenance is the original first turn even if another turn and the
	// local blob store contain a different retrievable attachment.
	one, _ := insert(10, "her", ref1)
	checkUnavailableAttachment(one, 1, connect.CodeNotFound)

	badSize, _ := insert(11, "her", &sessionv1.AttachmentRef{
		BlobSha256: ref1.GetBlobSha256(), SizeBytes: ref1.GetSizeBytes() + 1})
	checkUnavailableAttachment(badSize, 0, connect.CodeFailedPrecondition)
	tooLarge, _ := insert(12, "her", &sessionv1.AttachmentRef{
		BlobSha256: ref1.GetBlobSha256(), SizeBytes: maxQueuedHerAttachmentBytes + 1})
	checkUnavailableAttachment(tooLarge, 0, connect.CodeResourceExhausted)
	if _, err := o.st.db.Exec(`UPDATE sessions_blobs SET data=zeroblob(?) WHERE sha256=?`,
		ref1.GetSizeBytes(), ref1.GetBlobSha256()); err != nil {
		t.Fatal(err)
	}
	checkUnavailableAttachment(target, 0, connect.CodeFailedPrecondition)
	if _, err := o.st.db.Exec(`UPDATE sessions_blobs SET data=zeroblob(?) WHERE sha256=?`,
		maxQueuedHerAttachmentBytes+1, ref1.GetBlobSha256()); err != nil {
		t.Fatal(err)
	}
	checkUnavailableAttachment(target, 0, connect.CodeResourceExhausted)
	if _, err := o.st.db.Exec(`DELETE FROM sessions_blobs WHERE sha256=?`, ref1.GetBlobSha256()); err != nil {
		t.Fatal(err)
	}
	checkUnavailableAttachment(target, 0, connect.CodeNotFound)
	writeBlobs()

	wrongOwner, wrongDevice, wrongMachine, neverQueued := target, target, target, target
	wrongOwner.Owner = "o_" + strings.Repeat("a", 24)
	wrongDevice.Device = strings.Repeat("a", 52)
	wrongMachine.Machine = machine[:len(machine)-1] + "c" // valid ID sharing the same routing prefix
	neverQueued.Session = nextID(9)
	for _, check := range []struct {
		label  string
		target MobileQueuedHerTarget
		code   connect.Code
	}{
		{"wrong owner", wrongOwner, connect.CodeFailedPrecondition},
		{"wrong device", wrongDevice, connect.CodeFailedPrecondition},
		{"wrong machine", wrongMachine, connect.CodeNotFound},
		{"no original receipt", neverQueued, connect.CodeNotFound},
		{"coding receipt", coding, connect.CodeNotFound},
	} {
		t.Run(check.label, func(t *testing.T) {
			if reply, err := d.MobileReadQueuedHer(ctx, check.target); reply != nil || connect.CodeOf(err) != check.code {
				t.Fatalf("mismatched read: %+v %v", reply, err)
			}
			if reply, err := d.MobileDiscardQueuedHer(ctx, check.target); reply != nil || connect.CodeOf(err) != check.code {
				t.Fatalf("mismatched discard: %+v %v", reply, err)
			}
			checkUnavailableAttachment(check.target, 0, check.code)
		})
	}

	real := nextID(8)
	// The replay receipt may land before any world/cache snapshot for the real ID.
	if err := o.finishSessionStart(mappedCommand, &sessionv1.StartSessionResponse{Session: &sessionv1.Session{
		SessionId: real, MachineId: machine, ProjectId: kernel.ScratchProjectID, Agent: "her",
		Status: sessionv1.SessionStatus_SESSION_STATUS_RUNNING,
	}}); err != nil {
		t.Fatal(err)
	}
	replacement, err := d.MobileReadQueuedHer(ctx, mapped)
	if err != nil || replacement.Session.GetSessionId() != real || replacement.Pending != nil {
		t.Fatalf("no exact replacement: %+v %v", replacement, err)
	}
	if _, err := d.MobileDiscardQueuedHer(ctx, mapped); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("old pending id must never delete the running replacement: %v", err)
	}
	canonical := mapped
	canonical.Session = real
	if _, err := d.MobileReadQueuedHer(ctx, canonical); connect.CodeOf(err) != connect.CodeNotFound {
		t.Fatalf("canonical session is not an original queued receipt: %v", err)
	}
	checkUnavailableAttachment(mapped, 0, connect.CodeNotFound)
	checkUnavailableAttachment(canonical, 0, connect.CodeNotFound)

	item := outboxRow{commandID: terminalCommand, machineID: machine, sessionID: terminal.Session, method: "StartSession"}
	if err := o.st.db.QueryRow(`SELECT seq FROM sessions_outbox WHERE command_id=?`, terminalCommand).Scan(&item.seq); err != nil {
		t.Fatal(err)
	}
	if err := o.recordOutboxFailure(ctx, nil, item, errors.New("PRIVATE host error details")); err != nil {
		t.Fatal(err)
	}
	checkPending(terminal, sessionv1.SessionStatus_SESSION_STATUS_CRASHED)
	checkAttachment(terminal, 0, "review.png", "image/png")

	o.sessionReplayMu.Lock()
	_, err = d.MobileDiscardQueuedHer(ctx, target)
	o.sessionReplayMu.Unlock()
	if connect.CodeOf(err) != connect.CodeAborted {
		t.Fatalf("discard could race replay: %v", err)
	}
	if _, err := o.st.db.Exec(`UPDATE sessions_outbox SET attempts=1 WHERE command_id=?`, unconfirmedCommand); err != nil {
		t.Fatal(err)
	}
	if _, err := d.MobileDiscardQueuedHer(ctx, unconfirmed); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("discard hid a possibly accepted request: %v", err)
	}
	checkPending(unconfirmed, sessionv1.SessionStatus_SESSION_STATUS_QUEUED)

	for _, selected := range []MobileQueuedHerTarget{target, terminal} {
		discard, err := d.MobileDiscardQueuedHer(ctx, selected)
		if err != nil || !discard.Discarded || discard.SessionID != selected.Session {
			t.Fatalf("discard exact original: %+v %v", discard, err)
		}
		if _, err := d.MobileReadQueuedHer(ctx, selected); connect.CodeOf(err) != connect.CodeNotFound {
			t.Fatalf("discard left original readable: %v", err)
		}
		checkUnavailableAttachment(selected, 0, connect.CodeNotFound)
	}
	if err := o.checkPendingSessionStart(command, machine); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("discard left replay eligible: %v", err)
	}
	checkPending(unconfirmed, sessionv1.SessionStatus_SESSION_STATUS_QUEUED)
}
