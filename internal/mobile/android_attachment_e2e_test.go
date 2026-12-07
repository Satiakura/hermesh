package mobile

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"image"
	"image/png"
	"strings"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"

	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/session/v1/sessionv1connect"
	"github.com/hermeshai/hermesh/internal/machine"
)

// The Android composer gets a local attachment reference, then sends that
// reference in a separate RPC. The execution machine only sees it on send.
func verifyAndroidSessionAttachment(t *testing.T, ctx context.Context, core *Core, host *machine.Machine, machineID, sessionID string) {
	t.Helper()
	const service = "/hermesh.session.v1.SessionService/"
	const name = "android-test-attachment.txt"
	const mime = "text/plain"
	file := []byte("Attachment fixture:\n内容应逐字保留。\n")
	call := func(method string, req, res proto.Message) {
		t.Helper()
		if err := androidTestJSONCall(core, service+method, req, res); err != nil {
			t.Fatal(err)
		}
	}
	wait := func(check func(*sessionv1.SessionProjection) bool) {
		t.Helper()
		for {
			var view sessionv1.GetSessionResponse
			err := androidTestJSONCall(core, service+"GetSession",
				&sessionv1.GetSessionRequest{MachineId: machineID, SessionId: sessionID, Compact: true, ItemLimit: 40}, &view)
			if err == nil && !view.GetFromCache() && check(view.GetProjection()) {
				return
			}
			select {
			case <-ctx.Done():
				t.Fatalf("attachment conversation did not reach the expected state (%v): %v", err, &view)
			case <-time.After(50 * time.Millisecond):
			}
		}
	}
	wait(func(view *sessionv1.SessionProjection) bool {
		return view.GetSession() != nil && view.GetSession().GetActiveRunId() == ""
	})

	var upload sessionv1.UploadBlobResponse
	call("UploadBlob", &sessionv1.UploadBlobRequest{MachineId: machineID, Name: name, MimeType: mime, Data: file}, &upload)
	ref := upload.GetAttachment()
	if ref.GetBlobSha256() != fmt.Sprintf("%x", sha256.Sum256(file)) || ref.GetName() != name ||
		ref.GetMimeType() != mime || ref.GetSizeBytes() != uint64(len(file)) {
		t.Fatalf("the staged attachment reference did not match the original: %v", ref)
	}
	store := host.Sessions().Store()
	if _, _, _, err := store.GetBlob(ref.GetBlobSha256()); err == nil {
		t.Fatal("staging an attachment uploaded it to the execution machine before sending")
	}

	var sent sessionv1.DispatchMessageResponse
	call("DispatchMessage", &sessionv1.DispatchMessageRequest{
		CommandId: "android-fixture-attachment", MachineId: machineID, SessionId: sessionID,
		Text: "inspect", Attachments: []*sessionv1.AttachmentRef{ref},
	}, &sent)
	run := sent.GetRun()
	if sent.GetQueuedOffline() || run.GetRunId() == "" || len(run.GetAttachments()) != 1 ||
		!proto.Equal(run.GetAttachments()[0], ref) {
		t.Fatalf("the submitted turn did not retain its attachment: %v", &sent)
	}
	wait(func(view *sessionv1.SessionProjection) bool {
		var chip, received bool
		for _, item := range view.GetItems() {
			if item.GetRunId() != run.GetRunId() {
				continue
			}
			attachments := item.GetAttachments()
			switch item.GetKind() {
			case sessionv1.TurnItemKind_TURN_ITEM_KIND_USER_MESSAGE:
				chip = len(attachments) == 1 && proto.Equal(attachments[0], ref)
			case sessionv1.TurnItemKind_TURN_ITEM_KIND_ASSISTANT_MESSAGE:
				received = strings.Contains(item.GetText(), "attachments=["+name+"]")
			}
		}
		return chip && received && view.GetSession().GetActiveRunId() == ""
	})
	data, gotName, gotMime, err := store.GetBlob(ref.GetBlobSha256())
	if err != nil || !bytes.Equal(data, file) || gotName != name || gotMime != mime {
		t.Fatalf("the execution machine did not receive the verified attachment: %s (%s), %v", gotName, gotMime, err)
	}
	var download sessionv1.DownloadBlobResponse
	call("DownloadBlob", &sessionv1.DownloadBlobRequest{MachineId: machineID, SessionId: sessionID, BlobSha256: ref.GetBlobSha256()}, &download)
	if !bytes.Equal(download.GetData(), file) || download.GetName() != name || download.GetMimeType() != mime ||
		download.GetSizeBytes() != uint64(len(file)) {
		t.Fatalf("the Android preview did not receive the original attachment: %v", &download)
	}
	t.Run("ScopedAttachmentImage", func(t *testing.T) {
		verifyAndroidAttachmentImage(t, ctx, core, machineID, sessionID, ref.GetBlobSha256())
	})
}

func verifyAndroidAttachmentImage(t *testing.T, ctx context.Context, core *Core, machine, session, textDigest string) {
	const service = "/hermesh.session.v1.SessionService/"
	const route = sessionv1connect.SessionServiceDownloadBlobProcedure + "ImageScoped"
	var active localv1.GetStatusResponse
	call := func(method string, req, response proto.Message) {
		t.Helper()
		if err := androidTestJSONCall(core, method, req, response); err != nil {
			t.Fatal(err)
		}
	}
	call("GetStatus", &localv1.GetStatusRequest{}, &active)
	owner, device := active.GetOwnerId(), active.GetDeviceKeyId()
	if owner == "" || device == "" {
		t.Fatal("paired profile scope is unavailable")
	}
	var content bytes.Buffer
	if err := png.Encode(&content, image.NewRGBA(image.Rect(0, 0, 1, 1))); err != nil {
		t.Fatal(err)
	}
	var uploaded sessionv1.UploadBlobResponse
	call(service+"UploadBlob", &sessionv1.UploadBlobRequest{MachineId: machine, Name: "fixture.png",
		MimeType: "image/png", Data: content.Bytes()}, &uploaded)
	ref := uploaded.GetAttachment()
	read := func(owner, device, machine, session, digest, expected string) *sessionv1.DownloadBlobResponse {
		t.Helper()
		body, err := json.Marshal(map[string]any{"ownerId": owner, "deviceKeyId": device, "request": map[string]string{
			"machineId": machine, "sessionId": session, "blobSha256": digest,
		}})
		if err != nil {
			t.Fatal(err)
		}
		data, code, message := core.InvokeUnaryJSON(route, body, 15*time.Second)
		if code != expected || (code != "" && len(data) != 0) {
			t.Fatalf("scoped image result: got %q (%s), want %q", code, message, expected)
		}
		download := &sessionv1.DownloadBlobResponse{}
		if code == "" {
			if err := protojson.Unmarshal(data, download); err != nil {
				t.Fatal(err)
			}
		}
		return download
	}
	digest := ref.GetBlobSha256()
	read(owner, device, machine, session, digest, "failed_precondition") // draft-only bytes
	read(owner, device, machine, session, textDigest, "failed_precondition")
	var sent sessionv1.DispatchMessageResponse
	call(service+"DispatchMessage", &sessionv1.DispatchMessageRequest{
		CommandId: "android-fixture-scoped-image", MachineId: machine, SessionId: session,
		Text: "inspect", Attachments: []*sessionv1.AttachmentRef{ref},
	}, &sent)
	if sent.GetQueuedOffline() || sent.GetRun().GetRunId() == "" {
		t.Fatal("the image was not dispatched to the paired machine")
	}
	for {
		var view sessionv1.GetSessionResponse
		err := androidTestJSONCall(core, service+"GetSession", &sessionv1.GetSessionRequest{
			MachineId: machine, SessionId: session, Compact: true, ItemLimit: 40,
		}, &view)
		seen := false
		for _, item := range view.GetProjection().GetItems() {
			if item.GetRunId() == sent.GetRun().GetRunId() && len(item.GetAttachments()) == 1 &&
				item.GetAttachments()[0].GetBlobSha256() == digest {
				seen = true
				break
			}
		}
		if err == nil && seen && view.GetProjection().GetSession().GetActiveRunId() == "" {
			break
		}
		select {
		case <-ctx.Done():
			t.Fatalf("the verified image never reached the session cache: %v", err)
		case <-time.After(50 * time.Millisecond):
		}
	}
	got := read(owner, device, machine, session, digest, "")
	if !bytes.Equal(got.GetData(), content.Bytes()) || got.GetName() != ref.GetName() ||
		got.GetSizeBytes() != ref.GetSizeBytes() || got.GetMimeType() != "image/png" {
		t.Fatalf("verified attachment returned mismatched metadata: %q %q %d", got.GetName(), got.GetMimeType(), got.GetSizeBytes())
	}
	read("another-owner", device, machine, session, digest, "failed_precondition")
	read(owner, "another-device", machine, session, digest, "failed_precondition")
	read(owner, device, "another-machine", session, digest, "failed_precondition")
	read(owner, device, machine, "another-session", digest, "failed_precondition")
	read(owner, device, machine, session, strings.ToUpper(digest), "invalid_argument")
	read(owner, device, machine, session, "turn-item:fixture", "invalid_argument")
	read(owner, device, machine, session, strings.Repeat("0", 64), "failed_precondition")
	var paused Core
	body, err := json.Marshal(map[string]any{"ownerId": owner, "deviceKeyId": device, "request": map[string]string{
		"machineId": machine, "sessionId": session, "blobSha256": digest,
	}})
	if err != nil {
		t.Fatal(err)
	}
	if data, code, _ := paused.InvokeUnaryJSON(route, body, time.Second); code != "unavailable" || len(data) != 0 {
		t.Fatalf("a paused foreground lease exposed an attachment: %q", code)
	}
}
