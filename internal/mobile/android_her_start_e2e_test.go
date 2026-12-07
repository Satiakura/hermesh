package mobile

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"image"
	"image/png"
	"log/slog"
	"net/http/httptest"
	"sync"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/connaddr"
	"github.com/hermeshai/hermesh/internal/machine"
	"github.com/hermeshai/hermesh/internal/owner"
	"github.com/hermeshai/hermesh/internal/runtime"
	runtimeher "github.com/hermeshai/hermesh/internal/runtime/her"
	"github.com/hermeshai/hermesh/pkg/identity"
	"github.com/hermeshai/hermesh/pkg/relay"
)

type androidHerStartObserved struct {
	native, model string
}

type androidHerPhotoPrompt struct {
	Native string
	Type   string `json:"type"`
	ID     string `json:"id"`
	Input  []struct {
		Type string `json:"type"`
		Text string `json:"text"`
		MIME string `json:"mime_type"`
		Data string `json:"data"`
	} `json:"input"`
}

// Only the Her daemon is replaced; the real Her driver still converts the
// initial Run to a native conversation plus a prompt, including the image.
type androidHerStartBridge struct {
	mu               sync.Mutex
	created, invoked int
	names            chan androidHerStartObserved
	prompts          chan androidHerPhotoPrompt
}

func (*androidHerStartBridge) Available() bool { return true }
func (*androidHerStartBridge) Models(context.Context) ([]*sessionv1.ModelCatalogEntry, error) {
	return []*sessionv1.ModelCatalogEntry{{Slug: "fixture/default", IsDefault: true},
		{Slug: "fixture/selected", Name: "Selected Model"}}, nil
}
func (b *androidHerStartBridge) NewConversation(ctx context.Context, model, _ string) (string, error) {
	b.mu.Lock()
	b.created++
	native := fmt.Sprintf("her_fixture_named_%d", b.created)
	b.mu.Unlock()
	select {
	case b.names <- androidHerStartObserved{native: native, model: model}:
		return native, nil
	case <-ctx.Done():
		return "", ctx.Err()
	}
}
func (b *androidHerStartBridge) Attach(_ context.Context, id string) (runtimeher.Conversation, error) {
	return &androidHerStartConversation{bridge: b, native: id, events: make(chan json.RawMessage, 4)}, nil
}
func (*androidHerStartBridge) Op(context.Context, string, any) error { return nil }
func (*androidHerStartBridge) DeleteConversation(context.Context, string) error {
	return nil
}

type androidHerStartConversation struct {
	bridge *androidHerStartBridge
	native string
	events chan json.RawMessage
	close  sync.Once
}

func (c *androidHerStartConversation) Events() <-chan json.RawMessage { return c.events }
func (c *androidHerStartConversation) Close() error {
	c.close.Do(func() { close(c.events) })
	return nil
}
func (c *androidHerStartConversation) Op(ctx context.Context, op any) error {
	var prompt androidHerPhotoPrompt
	wire, err := json.Marshal(op)
	if err != nil {
		return err
	}
	if err := json.Unmarshal(wire, &prompt); err != nil {
		return err
	}
	if prompt.Type != "prompt" {
		return nil
	}
	c.bridge.mu.Lock()
	c.bridge.invoked++
	c.bridge.mu.Unlock()
	prompt.Native = c.native
	select {
	case c.bridge.prompts <- prompt:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

func TestAndroidStartsNamedHerConversationViaRelay(t *testing.T) {
	verifyAndroidHerStartViaRelay(t, false)
}

func TestAndroidRecoversOfflineHerStartAcrossRestart(t *testing.T) {
	verifyAndroidHerStartViaRelay(t, true)
}

func verifyAndroidHerStartViaRelay(t *testing.T, offline bool) {
	t.Helper()
	log := slog.New(slog.DiscardHandler)
	rs, err := relay.New(relay.Config{DataDir: t.TempDir(), Logger: log})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = rs.Close() })
	server := httptest.NewTLSServer(rs.Handler())
	t.Cleanup(server.Close)
	claim, err := rs.ClaimCode()
	if err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	open := func() *Core {
		t.Helper()
		device, err := owner.Open(owner.Config{DataDir: dir, Logger: log, NoLocalMachine: true, HTTPClient: server.Client()})
		if err != nil {
			t.Fatal(err)
		}
		core := &Core{o: device, handler: device.LocalHandler(), log: log, streams: map[int64]*ffiStream{}}
		core.Resume()
		return core
	}
	core := open()
	t.Cleanup(func() {
		if core != nil {
			core.Pause()
			core.o.Close()
		}
	})
	startAndroidTestSigner(t, core)
	call := func(method string, req, reply proto.Message) {
		t.Helper()
		if err := androidTestJSONCall(core, method, req, reply); err != nil {
			t.Fatal(err)
		}
	}
	var setup localv1.SetupResponse
	call("Setup", &localv1.SetupRequest{RelayUrl: server.URL, ClaimCode: claim, RootLabel: "Android", RootPlatform: "android"}, &setup)
	var profile localv1.GetStatusResponse
	call("GetStatus", &localv1.GetStatusRequest{}, &profile)

	bridge := &androidHerStartBridge{names: make(chan androidHerStartObserved, 4), prompts: make(chan androidHerPhotoPrompt, 4)}
	host, err := machine.Open(machine.Config{DataDir: t.TempDir(), Logger: log, HTTPClient: server.Client(),
		Drivers: map[string]runtime.Driver{"her": runtimeher.NewDriver(bridge)}})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = host.Close() })
	ctx, cancel := context.WithTimeout(t.Context(), 40*time.Second)
	defer cancel()
	codes := make(pairingCodeWriter, 1)
	paired := make(chan error, 1)
	go func() {
		paired <- host.Pair(ctx, connaddr.Format(server.URL, setup.OwnerId), "Her host", codes, machine.PairOptions{})
	}()
	var code string
	select {
	case code = <-codes:
	case err := <-paired:
		t.Fatalf("no pairing code: %v", err)
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	var approved localv1.ApproveMachinePairingResponse
	call("ApproveMachinePairing", &localv1.ApproveMachinePairingRequest{Code: code, MachineName: "Her host"}, &approved)
	select {
	case err := <-paired:
		if err != nil {
			t.Fatal(err)
		}
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	machineID := approved.GetMachineId()
	hostCtx, stopHost := context.WithCancel(t.Context())
	done := make(chan struct{})
	go func() { defer close(done); _ = host.Run(hostCtx) }()
	t.Cleanup(func() { stopHost(); <-done })
	scoped := func(method string, req, reply proto.Message) {
		t.Helper()
		if code, msg := androidScopedQueue(t, core, profile.GetOwnerId(), profile.GetDeviceKeyId(), method+"Scoped", req, reply); code != "" {
			t.Fatalf("%s: %s (%s)", method, code, msg)
		}
	}
	var catalog sessionv1.ListProvidersResponse
	for {
		why, _ := androidScopedQueue(t, core, profile.GetOwnerId(), profile.GetDeviceKeyId(), "ListProvidersScoped",
			&sessionv1.ListProvidersRequest{MachineId: machineID, ProjectId: "scratch"}, &catalog)
		if why == "" {
			break
		}
		select {
		case <-ctx.Done():
			t.Fatalf("Her catalog unavailable: %s", why)
		case <-time.After(60 * time.Millisecond):
		}
	}
	var offered bool
	for _, p := range catalog.GetProviders() {
		for _, model := range p.GetModels() {
			if p.GetInstanceId() == "her" && p.GetDriver() == "her" && p.GetEnabled() && p.GetInstalled() &&
				p.GetAuthenticated() && model.GetSlug() == "fixture/selected" && !model.GetIsDefault() {
				offered = true
			}
		}
	}
	if !offered {
		t.Fatal("the signed model catalog missed Her's selected model")
	}
	var picture bytes.Buffer
	if err := png.Encode(&picture, image.NewRGBA(image.Rect(0, 0, 2, 2))); err != nil {
		t.Fatal(err)
	}
	var photo sessionv1.UploadBlobResponse
	scoped("UploadBlob", &sessionv1.UploadBlobRequest{
		MachineId: machineID, Name: "tiny.png", MimeType: "image/png", Data: picture.Bytes(),
	}, &photo)
	const prompt = "请用这张图开启新的对话。"
	request := &sessionv1.StartSessionRequest{
		MachineId: machineID, ProjectId: "scratch", CommandId: "android-fixture-new-her-with-photo", InitialPrompt: prompt,
		Locale: "zh-CN", ModelSelection: &sessionv1.ModelSelection{InstanceId: "her", Model: "fixture/selected"},
		Workspace:   &sessionv1.WorkspaceStrategy{Mode: identityv1.Workspace_WORKSPACE_IN_PLACE},
		RuntimeMode: identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED, InteractionMode: sessionv1.InteractionMode_INTERACTION_MODE_CODE,
		Attachments: []*sessionv1.AttachmentRef{photo.GetAttachment()},
	}
	code, _ = androidScopedQueue(t, core, profile.GetOwnerId(), identity.Fingerprint([]byte("another workspace device")), "StartSessionScoped", request, nil)
	if code != "failed_precondition" {
		t.Fatalf("another device reached the paired machine: %s", code)
	}
	var started, replay sessionv1.StartSessionResponse
	var provisionalID string
	var native androidHerStartObserved
	var replacement *sessionv1.Session
	if offline {
		if err := host.SetMeshPaused(true); err != nil {
			t.Fatal(err)
		}
		var waiting, same sessionv1.StartSessionResponse
		scoped("StartSession", request, &waiting)
		provisionalID = waiting.GetSession().GetSessionId()
		if provisionalID == "" || waiting.GetSession().GetMachineId() != machineID || waiting.GetSession().GetAgent() != "her" ||
			waiting.GetSession().GetProjectId() != "scratch" || !waiting.GetQueuedOffline() || !waiting.GetSession().GetOfflineQueued() ||
			waiting.GetSession().GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_QUEUED ||
			!proto.Equal(waiting.GetSession().GetModelSelection(), request.GetModelSelection()) {
			t.Fatal("the disconnected host did not return an exact Her provisional receipt")
		}
		target := owner.MobileQueuedHerTarget{Owner: profile.GetOwnerId(), Device: profile.GetDeviceKeyId(),
			Machine: machineID, Session: provisionalID}
		readQueue := func(method string, target owner.MobileQueuedHerTarget) ([]byte, string, string) {
			t.Helper()
			in, err := json.Marshal(target)
			if err != nil {
				t.Fatal(err)
			}
			return core.InvokeUnaryJSON(method, in, 5*time.Second)
		}
		const queuedRead = "AndroidReadQueuedHerConversation"
		const queuedAttachmentRead = "AndroidReadQueuedHerAttachment"
		attachmentRequest := func(target owner.MobileQueuedHerTarget, index int) []byte {
			t.Helper()
			raw, err := json.Marshal(struct {
				owner.MobileQueuedHerTarget
				Index int `json:"index"`
			}{target, index})
			if err != nil {
				t.Fatal(err)
			}
			return raw
		}
		readAttachment := func(req []byte) ([]byte, string, string) {
			t.Helper()
			return core.InvokeUnaryJSON(queuedAttachmentRead, req, 5*time.Second)
		}
		checkPhoto := func() {
			t.Helper()
			data, code, message := readAttachment(attachmentRequest(target, 0))
			var reply sessionv1.DownloadBlobResponse
			if code != "" || protojson.Unmarshal(data, &reply) != nil ||
				reply.GetName() != photo.GetAttachment().GetName() || reply.GetMimeType() != photo.GetAttachment().GetMimeType() ||
				reply.GetSizeBytes() != photo.GetAttachment().GetSizeBytes() || !bytes.Equal(reply.GetData(), picture.Bytes()) {
				t.Fatalf("queued photo preview did not return the exact staged file: %s %s", code, message)
			}
			if bytes.Contains(data, []byte(photo.GetAttachment().GetBlobSha256())) {
				t.Fatal("queued preview disclosed a reusable blob reference")
			}
		}
		type queuedDisplay struct {
			Session json.RawMessage               `json:"session"`
			Pending *owner.MobileQueuedHerPending `json:"pending"`
		}
		checkPending := func() {
			t.Helper()
			raw, code, message := readQueue(queuedRead, target)
			var row queuedDisplay
			var summary sessionv1.Session
			if code != "" || json.Unmarshal(raw, &row) != nil || protojson.Unmarshal(row.Session, &summary) != nil ||
				summary.GetSessionId() != provisionalID || summary.GetMachineId() != machineID ||
				summary.GetProjectId() != "scratch" || summary.GetAgent() != "her" || !summary.GetOfflineQueued() ||
				summary.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_QUEUED || summary.GetProviderSessionRef() != "" ||
				row.Pending == nil || row.Pending.Text != prompt || len(row.Pending.Attachments) != 1 ||
				row.Pending.Attachments[0] != (owner.MobileQueuedHerAttachment{
					Name: photo.GetAttachment().GetName(), MIMEType: "image/png", Size: photo.GetAttachment().GetSizeBytes(),
				}) {
				t.Fatalf("the scoped pending display did not retain the exact text and photo metadata: %s %s", code, message)
			}
			if bytes.Contains(raw, []byte(photo.GetAttachment().GetBlobSha256())) ||
				bytes.Contains(raw, []byte(base64.StdEncoding.EncodeToString(picture.Bytes()))) {
				t.Fatal("pending display disclosed a reusable blob reference or raw photo")
			}
		}
		checkPending()
		checkPhoto()
		wrongDevice := target
		wrongDevice.Device = identity.Fingerprint([]byte("unrelated account's Android device"))
		if data, code, _ := readQueue(queuedRead, wrongDevice); code != "failed_precondition" || len(data) != 0 {
			t.Fatalf("another device accessed the first prompt: %s", code)
		}
		if data, code, _ := readAttachment(attachmentRequest(wrongDevice, 0)); code != "failed_precondition" || len(data) != 0 {
			t.Fatalf("another device accessed the queued attachment: %s", code)
		}
		exact := attachmentRequest(target, 0)
		for name, malformed := range map[string][]byte{
			"missing index":   bytes.Replace(exact, []byte(`,"index":0`), nil, 1),
			"duplicate index": bytes.Replace(exact, []byte(`"index":0`), []byte(`"index":0,"index":1`), 1),
			"alternate key":   bytes.Replace(exact, []byte(`"index":0`), []byte(`"Index":0`), 1),
			"decimal":         bytes.Replace(exact, []byte(`"index":0`), []byte(`"index":0.0`), 1),
			"string":          bytes.Replace(exact, []byte(`"index":0`), []byte(`"index":"0"`), 1),
			"null":            bytes.Replace(exact, []byte(`"index":0`), []byte(`"index":null`), 1),
			"negative index":  attachmentRequest(target, -1),
			"outside limit":   attachmentRequest(target, 10),
			"extra blob key":  bytes.Replace(exact, []byte(`"index":0`), []byte(`"index":0,"blobSha256":"unsafe"`), 1),
			"trailing object": append(bytes.Clone(exact), []byte(` {}`)...),
		} {
			if data, code, _ := readAttachment(malformed); code != "invalid_argument" || len(data) != 0 {
				t.Fatalf("%s: malformed queued attachment request returned %q", name, code)
			}
		}
		if data, code, _ := readAttachment(attachmentRequest(target, 1)); code != "not_found" || len(data) != 0 {
			t.Fatalf("an absent attachment slot returned %q", code)
		}
		core.Pause()
		if data, code, _ := readAttachment(exact); code != "unavailable" || len(data) != 0 {
			t.Fatalf("the paused Android core returned queued attachment data: %q", code)
		}
		core.o.Close()
		core = nil
		core = open()
		checkPending()
		checkPhoto()
		scoped("StartSession", request, &same)
		if !proto.Equal(&waiting, &same) {
			t.Fatal("retry after restarting the Android core changed the provisional receipt")
		}
		modified := proto.CloneOf(request)
		modified.InitialPrompt += " 修改不能重用同一个命令。"
		if why, _ := androidScopedQueue(t, core, profile.GetOwnerId(), profile.GetDeviceKeyId(), "StartSessionScoped", modified, nil); why != "invalid_argument" {
			t.Fatalf("a modified first message reused the existing start command: %s", why)
		}
		var outbox sessionv1.ListOutboxResponse
		call(androidQueueService+"ListOutbox", &sessionv1.ListOutboxRequest{MachineId: machineID}, &outbox)
		if len(outbox.GetEntries()) != 1 || outbox.GetEntries()[0].GetSessionId() != provisionalID ||
			outbox.GetEntries()[0].GetCommandId() != request.GetCommandId() {
			t.Fatal("offline retry did not retain exactly the original outbox entry")
		}
		select {
		case <-bridge.names:
			t.Fatal("the disconnected Her host received an unapproved retry")
		default:
		}
		if err := host.SetMeshPaused(false); err != nil {
			t.Fatal(err)
		}
		// Wait for the actual named conversation before any user retry; the
		// durable owner outbox, not the second tap, must start it.
		select {
		case native = <-bridge.names:
		case <-ctx.Done():
			t.Fatal("the durable deferred Her start did not replay on reconnect")
		}
		body, err := json.Marshal(map[string]string{"owner": profile.GetOwnerId(), "device": profile.GetDeviceKeyId(),
			"machine": machineID, "session": provisionalID, "action": "read"})
		if err != nil {
			t.Fatal(err)
		}
		for {
			data, code, message := core.InvokeUnaryJSON("AndroidHerConversation", body, 8*time.Second)
			var result sessionv1.UpdateSessionResponse
			if code == "" && protojson.Unmarshal(data, &result) == nil && result.GetSession().GetProviderSessionRef() != "" {
				replacement = result.GetSession()
				break
			}
			select {
			case <-ctx.Done():
				t.Fatalf("provisional Her navigation did not resolve to its exact replacement: %s %s", code, message)
			case <-time.After(60 * time.Millisecond):
			}
		}
		data, code, message := readQueue(queuedRead, target)
		var row queuedDisplay
		var summary sessionv1.Session
		if code != "" || json.Unmarshal(data, &row) != nil || protojson.Unmarshal(row.Session, &summary) != nil ||
			row.Pending != nil || summary.GetOfflineQueued() ||
			summary.GetSessionId() != replacement.GetSessionId() || summary.GetSessionId() == provisionalID ||
			summary.GetMachineId() != machineID || summary.GetProjectId() != "scratch" ||
			summary.GetAgent() != "her" || summary.GetModelSelection().GetInstanceId() != "her" {
			t.Fatalf("queued read did not return the exact replacement receipt without pending private text: %s %s", code, message)
		}
		if data, code, _ := readQueue("AndroidDiscardQueuedHerConversation", target); code != "failed_precondition" || len(data) != 0 {
			t.Fatalf("the provisional ID could discard an already delivered Her start: %s", code)
		}
		if data, code, _ := readAttachment(exact); code != "not_found" || len(data) != 0 {
			t.Fatalf("the replaced provisional ID could preview an attachment: %s", code)
		}
		realTarget := target
		realTarget.Session = replacement.GetSessionId()
		if data, code, _ := readQueue(queuedRead, realTarget); code != "not_found" || len(data) != 0 {
			t.Fatalf("an active Her session could be reinterpreted as a pending local draft: %s", code)
		}
	}
	scoped("StartSession", request, &started)
	scoped("StartSession", request, &replay)
	s, r := started.GetSession(), started.GetInitialRun()
	if started.GetQueuedOffline() || s.GetOfflineQueued() || s.GetSessionId() == "" || s.GetMachineId() != machineID ||
		s.GetProjectId() != "scratch" || s.GetAgent() != "her" || !proto.Equal(s.GetModelSelection(), request.GetModelSelection()) ||
		r.GetPrompt() != prompt || len(r.GetAttachments()) != 1 || !proto.Equal(r.GetAttachments()[0], photo.GetAttachment()) ||
		replay.GetSession().GetSessionId() != s.GetSessionId() || replay.GetInitialRun().GetRunId() != r.GetRunId() {
		t.Fatal("did not receive the exact idempotent start receipt")
	}
	if offline {
		if provisionalID == s.GetSessionId() || replacement.GetSessionId() != s.GetSessionId() ||
			replacement.GetMachineId() != machineID || replacement.GetProviderSessionRef() != native.native ||
			replacement.GetAgent() != "her" {
			t.Fatal("the deferred receipt did not identify the exact real named Her conversation")
		}
	} else {
		select {
		case native = <-bridge.names:
		case <-ctx.Done():
			t.Fatal("a named native Her conversation was never created")
		}
	}
	if native.native != "her_fixture_named_1" || native.model != "fixture/selected" {
		t.Fatalf("wrong native conversation and model: %+v", native)
	}
	select {
	case actual := <-bridge.prompts:
		if actual.Native != native.native || actual.ID == "" || len(actual.Input) != 2 ||
			actual.Input[0].Type != "text" || actual.Input[0].Text != prompt || actual.Input[1].Type != "image" ||
			actual.Input[1].MIME != "image/png" || actual.Input[1].Data != base64.StdEncoding.EncodeToString(picture.Bytes()) {
			t.Fatalf("the native Her conversation did not receive the exact prompt and photo: %+v", actual)
		}
	case <-ctx.Done():
		t.Fatal("the first Her prompt never arrived")
	}
	var projection sessionv1.GetSessionResponse
	scopedRead := &sessionv1.GetSessionRequest{MachineId: machineID, SessionId: s.GetSessionId(), Compact: true, ItemLimit: 8}
	for {
		got, _ := androidScopedQueue(t, core, profile.GetOwnerId(), profile.GetDeviceKeyId(), "GetSessionQueueInlineScoped", scopedRead, &projection)
		if got == "" && !projection.GetFromCache() && projection.GetProjection().GetSession().GetProviderSessionRef() == native.native {
			break
		}
		select {
		case <-ctx.Done():
			t.Fatal("the new task did not become navigable to its own exact native conversation")
		case <-time.After(60 * time.Millisecond):
		}
	}
	if offline {
		list, err := host.Local().ListSessions(&sessionv1.ListSessionsRequest{MachineId: machineID})
		if err != nil || len(list.GetSessions()) != 1 || list.GetSessions()[0].GetSessionId() != s.GetSessionId() {
			t.Fatal("the signed host did not keep exactly one new Her task")
		}
		for {
			var outbox sessionv1.ListOutboxResponse
			call(androidQueueService+"ListOutbox", &sessionv1.ListOutboxRequest{MachineId: machineID}, &outbox)
			if len(outbox.GetEntries()) == 0 {
				break
			}
			select {
			case <-ctx.Done():
				t.Fatal("the delivered first message remained queued")
			case <-time.After(60 * time.Millisecond):
			}
		}
	}
	bridge.mu.Lock()
	starts, prompts := bridge.created, bridge.invoked
	bridge.mu.Unlock()
	if starts != 1 || prompts != 1 {
		t.Fatalf("retry started %d Her conversations and sent %d first prompts; wanted one of each", starts, prompts)
	}
}
