package owner

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"errors"
	"fmt"
	"image"
	"image/png"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
)

type offlineAttachmentRelay struct {
	http.RoundTripper
	disconnected atomic.Bool
	attempts     atomic.Int32
}

func (r *offlineAttachmentRelay) RoundTrip(req *http.Request) (*http.Response, error) {
	r.attempts.Add(1)
	if r.disconnected.Load() {
		return nil, errors.New("fixture owner has no network")
	}
	return r.RoundTripper.RoundTrip(req)
}

func trackAndroidAttachmentConversation(t *testing.T, ctx context.Context, d *Device, machine, expected string) (string, func()) {
	t.Helper()
	stream, cancel := context.WithCancel(WithMobileHerHistory(ctx))
	t.Cleanup(cancel)
	opened, ended := make(chan string, 1), make(chan error, 1)
	go func() {
		ended <- d.owner().HerOpen(stream, machine, &herv1.OpenRequest{Setup: []*herv1.Request{
			{Method: "bots/open", Params: []byte(fmt.Sprintf(`{"bot_id":%q,"history_limit":100}`, attachedBot))},
		}}, func(event *herv1.OpenEvent) error {
			if first := event.GetOpened(); first != nil {
				opened <- first.GetConnectionId()
			}
			return nil
		})
	}()
	select {
	case id := <-opened:
		if id != "attached-"+expected {
			t.Fatalf("host attached an unexpected conversation: %q, want %q", id, expected)
		}
		return id, func() {
			cancel()
			select {
			case <-ended:
			case <-ctx.Done():
				t.Fatal(ctx.Err())
			}
		}
	case err := <-ended:
		t.Fatalf("could not attach the signed TLS Her conversation: %v", err)
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	return "", cancel
}

func TestAndroidHerOfflineAttachmentsRequirePreviouslyVerifiedConversationTLS(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 25*time.Second)
	defer cancel()
	side := &androidHerAttachedSide{}
	first, target := androidWebSearchRelay(t, ctx, side)
	firstConnection, detach := trackAndroidAttachmentConversation(t, ctx, first, target.Machine, attachedMain)
	detach()

	// Reopen the real owner profile with no live streams and an unreachable relay.
	// Count even a failed network attempt, so a hidden upload or reconnect cannot pass.
	cfg := first.cfg
	client := *cfg.HTTPClient
	gate := &offlineAttachmentRelay{RoundTripper: client.Transport}
	if gate.RoundTripper == nil {
		gate.RoundTripper = http.DefaultTransport
	}
	gate.disconnected.Store(true)
	client.Transport, cfg.HTTPClient = gate, &client
	closeDevice := func(d *Device) {
		if peer := d.owner().liveClient(); peer != nil {
			_ = peer.Close()
		}
		d.Close()
	}
	closeDevice(first)
	var current *Device
	t.Cleanup(func() {
		if current != nil {
			closeDevice(current)
		}
	})
	reopen := func() *Device {
		t.Helper()
		if current != nil {
			closeDevice(current)
		}
		var err error
		current, err = Open(cfg)
		if err != nil {
			t.Fatal(err)
		}
		return current
	}
	d := reopen()
	activeProfile := d.current

	var picture bytes.Buffer
	if err := png.Encode(&picture, image.NewRGBA(image.Rect(0, 0, 2, 2))); err != nil {
		t.Fatal(err)
	}
	note := []byte("Fixture file bundled with an explicitly selected photo.")
	stage := t.TempDir()
	materialize := func(selector, name, kind string, data []byte) MobileHerAttachment {
		t.Helper()
		if err := os.WriteFile(filepath.Join(stage, selector), data, 0o600); err != nil {
			t.Fatal(err)
		}
		return MobileHerAttachment{StageID: selector, Name: name, Kind: kind, Size: int64(len(data)),
			SHA256: fmt.Sprintf("%x", sha256.Sum256(data))}
	}
	send := MobileHerAttachedSend{
		MobileHerQuotedSend: MobileHerQuotedSend{
			MobileHerModelTarget: target, Bot: attachedBot, Session: attachedMain,
			ID: "hw_offline_attachments_fixture", Text: "Read both items from this conversation.",
		},
		Attachments: []MobileHerAttachment{
			materialize(strings.Repeat("c", 32), "offline image.png", "photo", picture.Bytes()),
			materialize(strings.Repeat("d", 32), attachedFile, "file", note),
		},
	}
	stagesOpened := 0
	stageOpen := func(a MobileHerAttachment) (io.ReadCloser, error) {
		stagesOpened++
		return os.Open(filepath.Join(stage, a.StageID))
	}
	assertRefused := func(label string, candidate MobileHerAttachedSend) {
		t.Helper()
		before := stagesOpened
		if got, err := d.SendMobileHerAttachments(ctx, candidate, stageOpen); got != nil ||
			connect.CodeOf(err) != connect.CodeFailedPrecondition || stagesOpened != before {
			t.Fatalf("%s was not rejected before reading the stages: %v", label, err)
		}
	}
	binding := MobileHerAttachmentTarget{Owner: target.Owner, Device: target.Device, Machine: target.Machine,
		Bot: attachedBot, Conversation: &send.Conversation}
	if _, err := d.AddProfile(); err != nil {
		t.Fatal(err)
	}
	assertRefused("the previous workspace while another profile is selected", send)
	if _, err := d.MobileHerAttachmentBinding(ctx, binding); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("offline binding was visible from another profile: %v", err)
	}
	if err := d.SwitchProfile(activeProfile); err != nil {
		t.Fatal(err)
	}
	if got, err := d.MobileHerAttachmentBinding(ctx, binding); err != nil || got != attachedMain {
		t.Fatalf("restarted profile did not recover its exact verified offline target: got %q, %v", got, err)
	}
	unopened := binding
	route := attachedMain
	unopened.Conversation = &route
	if got, err := d.MobileHerAttachmentBinding(ctx, unopened); err != nil || got != "" {
		t.Fatalf("an unopened named lane unexpectedly inherited the main's binding: got %q, %v", got, err)
	}
	wrong := send
	wrong.Connection = firstConnection
	assertRefused("the closed live connection", wrong)
	const replacement = "new-main-must-not-receive-attachments"
	wrong = send
	wrong.Session = replacement
	assertRefused("a session that was never verified", wrong)
	wrong = send
	wrong.Conversation = attachedMain
	assertRefused("an unverified named lane for the same session", wrong)

	wrong = send
	wrong.Attachments = append([]MobileHerAttachment(nil), send.Attachments...)
	wrong.Attachments[1].SHA256 = strings.Repeat("0", 64)
	if got, err := d.SendMobileHerAttachments(ctx, wrong, stageOpen); got != nil ||
		connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("offline enqueue accepted an attachment with an incorrect digest: %v", err)
	}
	if rows, err := d.owner().st.herWaiting(target.Machine, attachedBot); err != nil || len(rows) != 0 {
		t.Fatal("an invalid staged digest left a waiting message")
	}
	before := stagesOpened
	result, err := d.SendMobileHerAttachments(ctx, send, stageOpen)
	if err != nil || result.GetDelivered() || result.GetWaiting().GetId() != send.ID ||
		result.GetWaiting().GetConversation() != attachedMain || stagesOpened-before != len(send.Attachments) {
		t.Fatalf("explicit offline send did not keep the exact verified conversation: %v", err)
	}
	if gate.attempts.Load() != 0 || side.uploadAttempts.Load() != 0 || side.opens.Load() != 1 {
		t.Fatal("enqueuing the offline message contacted the relay or machine")
	}
	for _, a := range send.Attachments {
		if err := os.Remove(filepath.Join(stage, a.StageID)); err != nil {
			t.Fatal(err)
		}
	}

	d = reopen()
	o := d.owner()
	rows, err := o.st.herWaiting(target.Machine, attachedBot)
	if err != nil || len(rows) != 1 || rows[0].GetId() != send.ID || rows[0].GetConversation() != attachedMain ||
		len(rows[0].GetLocalPaths()) != len(send.Attachments) {
		t.Fatalf("the offline message did not survive an owner restart: %v", err)
	}
	for i, path := range rows[0].GetLocalPaths() {
		data, err := os.ReadFile(path)
		if err != nil || fmt.Sprintf("%x", sha256.Sum256(data)) != send.Attachments[i].SHA256 {
			t.Fatal("the restarted outbox did not retain the exact staged bytes")
		}
	}
	before = stagesOpened
	if repeated, err := d.SendMobileHerAttachments(ctx, send, stageOpen); err != nil ||
		repeated.GetWaiting().GetId() != send.ID || repeated.GetDelivered() ||
		stagesOpened != before || gate.attempts.Load() != 0 {
		t.Fatalf("retry after restarting did not keep the original queued message locally: %v", err)
	}

	gate.disconnected.Store(false)
	_, closeReplacement := trackAndroidAttachmentConversation(t, ctx, d, target.Machine, replacement)
	if got, err := d.MobileHerAttachmentBinding(ctx, binding); err != nil || got != replacement {
		t.Fatalf("newly verified main did not replace the offline target: got %q, %v", got, err)
	}
	wrong = send
	wrong.ID = "hw_stale_previous_main"
	assertRefused("the previous main after opening the replacement", wrong)
	side.wrongConversation.Store(true)
	if !o.flushWaiting(ctx) || side.uploadAttempts.Load() != 0 {
		t.Fatal("a replacement or mismatched session received an offline attachment")
	}
	side.wrongConversation.Store(false)
	closeReplacement()
	// This fixture does not run the owner's delivery loop. Clear its prior
	// notification, then use the same wake channel an idle loop would wait on.
	// The same relay and machine stay live: only the Her stream is reopened.
	select {
	case <-o.herWake:
	default:
	}
	_, closeReconnect := trackAndroidAttachmentConversation(t, ctx, d, target.Machine, replacement)
	select {
	case <-o.herWake:
		if o.flushWaiting(ctx) {
			t.Fatal("the verified original conversation did not receive the queued message after Her reconnected")
		}
	case <-time.After(2 * time.Second):
		t.Fatal("an authenticated Her reconnect did not notify the idle outbox worker")
	}
	closeReconnect()
	side.mu.Lock()
	defer side.mu.Unlock()
	if len(side.uploaded) != 1 || !bytes.Equal(side.uploaded[0], note) || len(side.prompts) != 1 {
		t.Fatal("the original server did not receive one exact file and one prompt")
	}
	got := side.prompts[0]
	parts := got.Op.Input
	if got.Session != attachedMain || got.Op.ID != send.ID || len(parts) != 3 ||
		parts[0].Text != send.Text || parts[1].Type != "image" || parts[1].MIME != "image/png" ||
		parts[1].Data != base64.StdEncoding.EncodeToString(picture.Bytes()) ||
		parts[2].Text != "Attached files:\n"+attachedRemoteFile {
		t.Fatal("the queued prompt or its attachments were delivered with different content or destination")
	}
}
