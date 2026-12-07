package owner

import (
	"context"
	"crypto/sha256"
	"errors"
	"fmt"
	"net/http"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"connectrpc.com/connect"

	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/session/v1/sessionv1connect"
	"github.com/hermeshai/hermesh/internal/kernel"
)

type herStartRelaySide struct {
	sessionv1connect.UnimplementedSessionServiceHandler
	mode, catalogs, uploads, starts atomic.Int32
}

func (h *herStartRelaySide) ListProviders(_ context.Context, req *sessionv1.ListProvidersRequest) (*sessionv1.ListProvidersResponse, error) {
	h.catalogs.Add(1)
	if req.GetMachineId() == "" || req.GetProjectId() != kernel.ScratchProjectID || !req.GetRefresh() {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("expected exact fresh catalog"))
	}
	if h.mode.Load() == 0 {
		return nil, connect.NewError(connect.CodeUnavailable, errors.New("execution backend disconnected"))
	}
	return &sessionv1.ListProvidersResponse{Providers: []*sessionv1.ProviderInstance{{
		InstanceId: "her", Driver: "her", Enabled: true,
		Capabilities: &sessionv1.ProviderCapabilities{SupportsFiles: h.mode.Load() >= 2},
	}}}, nil
}

func (h *herStartRelaySide) UploadBlob(_ context.Context, req *sessionv1.UploadBlobRequest) (*sessionv1.UploadBlobResponse, error) {
	h.uploads.Add(1)
	key := fmt.Sprintf("%x", sha256.Sum256(req.GetData()))
	if h.mode.Load() == 3 {
		key = strings.Repeat("e", 64)
	}
	return &sessionv1.UploadBlobResponse{Attachment: &sessionv1.AttachmentRef{BlobSha256: key, SizeBytes: uint64(len(req.Data))}}, nil
}

func (h *herStartRelaySide) StartSession(_ context.Context, req *sessionv1.StartSessionRequest) (*sessionv1.StartSessionResponse, error) {
	h.starts.Add(1)
	if len(req.GetAttachments()) != 1 || req.GetMachineId() == "" {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("wrong fixture start payload"))
	}
	return &sessionv1.StartSessionResponse{Session: &sessionv1.Session{
		SessionId: "s_" + kernel.SessionPrefix(req.MachineId) + "_real_" + req.CommandId,
		MachineId: req.MachineId, ProjectId: kernel.ScratchProjectID, ModelSelection: req.GetModelSelection(),
		Agent: "her", Status: sessionv1.SessionStatus_SESSION_STATUS_RUNNING,
	}}, nil
}

func TestAndroidDeferredHerStartVerifiesBlobsAndCurrentHostCapabilityTLS(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 20*time.Second)
	defer cancel()
	side := new(herStartRelaySide)
	mux := http.NewServeMux()
	mux.Handle(sessionv1connect.NewSessionServiceHandler(side))
	d, target := androidOwnerSignedRelay(t, ctx, mux)
	scoped := WithSessionScope(ctx, target.Owner, target.Device)
	svc := &ownerSessionService{d: d}
	o := d.owner()
	newRequest := func(command, name, mime, data string) *sessionv1.StartSessionRequest {
		t.Helper()
		upload, err := svc.UploadBlob(scoped, &sessionv1.UploadBlobRequest{
			MachineId: target.Machine, Name: name, MimeType: mime, Data: []byte(data),
		})
		if err != nil {
			t.Fatal(err)
		}
		return &sessionv1.StartSessionRequest{CommandId: command, MachineId: target.Machine, ProjectId: kernel.ScratchProjectID,
			ModelSelection: &sessionv1.ModelSelection{InstanceId: "her"}, Attachments: []*sessionv1.AttachmentRef{upload.GetAttachment()}}
	}
	queue := func(req *sessionv1.StartSessionRequest) string {
		t.Helper()
		start, err := svc.StartSession(scoped, req)
		if err != nil || !start.GetQueuedOffline() || start.GetSession().GetSessionId() == "" {
			t.Fatalf("expected original provisional start: %v / %v", start, err)
		}
		return start.GetSession().GetSessionId()
	}

	file := newRequest("fixture-old-host", "original.txt", "text/plain", "first exact file")
	provisional := queue(file)
	side.mode.Store(1) // the same paired host answers, but does not support files in StartSession.
	if waiting := o.flushSessionOutboxOnce(ctx); waiting || side.uploads.Load() != 0 || side.starts.Load() != 0 {
		t.Fatalf("capability downgrade sent an attachment or a partial prompt: waiting=%v uploads=%d starts=%d",
			waiting, side.uploads.Load(), side.starts.Load())
	}
	saved := o.cachedProjectionOnly(provisional)
	if saved.GetSession().GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_CRASHED || !saved.GetSession().GetOfflineQueued() ||
		len(saved.GetItems()) != 1 || len(saved.GetItems()[0].GetAttachments()) != 1 ||
		saved.GetItems()[0].GetAttachments()[0].GetBlobSha256() != file.GetAttachments()[0].GetBlobSha256() {
		t.Fatalf("the original rejected session and its attachment were not retained: %v", saved)
	}
	if retry, err := svc.StartSession(scoped, file); retry != nil || connect.CodeOf(err) != connect.CodeFailedPrecondition ||
		!strings.Contains(connectMessage(err), "does not support files") {
		t.Fatalf("same command returned a stale queued receipt: %v / %v", retry, err)
	}
	if replacement, err := o.completedSessionStart(provisional, target.Machine); err != nil || replacement != "" {
		t.Fatalf("a refused provisional was replaced: %q / %v", replacement, err)
	}

	photo := newRequest("fixture-old-photo", "one.png", "image/png", "image fixture bytes")
	prevCatalog := side.catalogs.Load()
	if started, err := svc.StartSession(scoped, photo); err != nil || started.GetSession().GetSessionId() == "" ||
		started.GetQueuedOffline() || side.catalogs.Load() != prevCatalog || side.uploads.Load() != 1 || side.starts.Load() != 1 {
		t.Fatalf("legacy inline images should remain compatible: %v / %v", started, err)
	}

	side.mode.Store(0)
	corrupt := newRequest("fixture-missing", "lost.txt", "text/plain", "lost file")
	missing := queue(corrupt)
	if _, err := o.st.db.Exec(`UPDATE sessions_blobs SET data=? WHERE sha256=?`, []byte("bad file"), corrupt.GetAttachments()[0].GetBlobSha256()); err != nil {
		t.Fatal(err)
	}
	side.mode.Store(2)
	prevCatalog = side.catalogs.Load()
	if waiting := o.flushSessionOutboxOnce(ctx); waiting || side.catalogs.Load() != prevCatalog ||
		side.uploads.Load() != 1 || side.starts.Load() != 1 ||
		o.cachedSession(missing).GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_CRASHED {
		t.Fatalf("changed persisted blob did not fail closed before reaching the host")
	}

	side.mode.Store(3)
	wrongReply := newRequest("fixture-host-digest", "reply.txt", "text/plain", "other file")
	if started, err := svc.StartSession(scoped, wrongReply); started != nil || connect.CodeOf(err) != connect.CodeFailedPrecondition ||
		side.uploads.Load() != 2 || side.starts.Load() != 1 {
		t.Fatalf("an unverified upload receipt reached StartSession: %v / %v", started, err)
	}

	side.mode.Store(0)
	good := newRequest("fixture-fresh-host", "held.txt", "text/plain", "verified file")
	replaced := queue(good)
	side.mode.Store(2)
	if waiting := o.flushSessionOutboxOnce(ctx); waiting || side.uploads.Load() != 3 || side.starts.Load() != 2 {
		t.Fatalf("exact pending start was not delivered once: waiting=%v uploads=%d starts=%d", waiting, side.uploads.Load(), side.starts.Load())
	}
	replacement, err := o.completedSessionStart(replaced, target.Machine)
	if err != nil || replacement == "" || replacement == replaced || o.cachedSession(replaced) != nil {
		t.Fatalf("the new exact session did not replace the provisional one: %q / %v", replacement, err)
	}
	accepted, err := svc.StartSession(scoped, good)
	if err != nil || accepted.GetSession().GetSessionId() != replacement || side.starts.Load() != 2 {
		t.Fatalf("replay did not return the exact confirmed start: %v / %v", accepted, err)
	}
}
