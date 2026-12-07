package mobile

import (
	"context"
	"encoding/json"
	"log/slog"
	"net/http/httptest"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/connaddr"
	"github.com/hermeshai/hermesh/internal/machine"
	"github.com/hermeshai/hermesh/internal/runtime"
	"github.com/hermeshai/hermesh/internal/runtime/scripted"
	"github.com/hermeshai/hermesh/pkg/identity"
	"github.com/hermeshai/hermesh/pkg/relay"
)

func TestAndroidRecoversOfflineSessionStartAcrossRestart(t *testing.T) {
	log := slog.New(slog.DiscardHandler)
	rs, err := relay.New(relay.Config{DataDir: t.TempDir(), Logger: log})
	if err != nil {
		t.Fatal(err)
	}
	defer rs.Close()
	server := httptest.NewServer(rs.Handler())
	defer server.Close()
	claim, err := rs.ClaimCode()
	if err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	phone, err := StartInProcess(dir, log)
	if err != nil {
		t.Fatal(err)
	}
	defer func() {
		phone.Pause()
		phone.o.Close()
	}()
	startAndroidTestSigner(t, phone)
	call := func(method string, req, res proto.Message) {
		t.Helper()
		if err := androidTestJSONCall(phone, method, req, res); err != nil {
			t.Fatal(err)
		}
	}
	var setup localv1.SetupResponse
	call("Setup", &localv1.SetupRequest{RelayUrl: server.URL, ClaimCode: claim, RootLabel: "Android"}, &setup)
	var status localv1.GetStatusResponse
	call("GetStatus", &localv1.GetStatusRequest{}, &status)

	driver := scripted.NewDriver()
	host, err := machine.Open(machine.Config{DataDir: t.TempDir(), Logger: log,
		Drivers: map[string]runtime.Driver{"scripted": driver}})
	if err != nil {
		t.Fatal(err)
	}
	defer host.Close()
	ctx, cancel := context.WithTimeout(t.Context(), 45*time.Second)
	defer cancel()
	codes, paired := make(pairingCodeWriter, 1), make(chan error, 1)
	go func() {
		paired <- host.Pair(ctx, connaddr.Format(server.URL, setup.OwnerId), "Fixture", codes, machine.PairOptions{})
	}()
	var pairing string
	select {
	case pairing = <-codes:
	case err := <-paired:
		t.Fatalf("machine did not ask to pair: %v", err)
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	var approved localv1.ApproveMachinePairingResponse
	call("ApproveMachinePairing", &localv1.ApproveMachinePairingRequest{Code: pairing}, &approved)
	if err := <-paired; err != nil {
		t.Fatal(err)
	}

	const service = "/hermesh.session.v1.SessionService/"
	scopedCall := func(method, ownerID, deviceID string, req, res proto.Message) (string, string) {
		t.Helper()
		raw, err := protojson.Marshal(req)
		if err != nil {
			t.Fatal(err)
		}
		body, err := json.Marshal(map[string]any{"ownerId": ownerID, "deviceKeyId": deviceID, "request": json.RawMessage(raw)})
		if err != nil {
			t.Fatal(err)
		}
		reply, code, message := phone.InvokeUnaryJSON(service+method+"Scoped", body, 15*time.Second)
		if code == "" && res != nil {
			if err := protojson.Unmarshal(reply, res); err != nil {
				t.Fatal(err)
			}
		}
		return code, message
	}
	attachment := &sessionv1.UploadBlobRequest{MachineId: approved.MachineId, Name: "notes.txt", Data: []byte("planned")}
	if code, message := scopedCall("UploadBlob", setup.OwnerId, "another-device", attachment, nil); code != "failed_precondition" {
		t.Fatalf("attachment crossed trusted device scope: %q %q", code, message)
	}
	var uploaded sessionv1.UploadBlobResponse
	if code, message := scopedCall("UploadBlob", setup.OwnerId, status.DeviceKeyId, attachment, &uploaded); code != "" {
		t.Fatalf("scoped attachment: %q %q", code, message)
	}
	req := &sessionv1.StartSessionRequest{CommandId: "offline-android-recovery", MachineId: approved.MachineId,
		ProjectId: "scratch", InitialPrompt: "Plan the README", RuntimeMode: identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED,
		ModelSelection: &sessionv1.ModelSelection{InstanceId: "scripted", Model: "scripted-fast"},
		Attachments:    []*sessionv1.AttachmentRef{uploaded.GetAttachment()}}
	if code, message := scopedCall("StartSession", identity.OwnerID([]byte("other owner")), status.DeviceKeyId, req, nil); code != "failed_precondition" {
		t.Fatalf("queued start crossed workspace scope: %q %q", code, message)
	}
	start := func() *sessionv1.StartSessionResponse {
		t.Helper()
		res := new(sessionv1.StartSessionResponse)
		if code, message := scopedCall("StartSession", setup.OwnerId, status.DeviceKeyId, req, res); code != "" {
			t.Fatalf("scoped start: %q %q", code, message)
		}
		return res
	}
	provisional := start()
	sid := provisional.GetSession().GetSessionId()
	if !provisional.QueuedOffline || sid == "" || provisional.GetInitialRun().GetRunId() == "" ||
		provisional.GetSession().GetRuntimeMode() != identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED ||
		provisional.GetSession().GetEffectiveRuntimeMode() != identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED {
		t.Fatalf("the offline machine did not produce a supervised provisional receipt: %v", provisional)
	}
	t.Run("InlineQueueWhileOffline", func(t *testing.T) {
		checkAndroidInlineOfflineQueue(t, phone, setup.OwnerId, status.DeviceKeyId, approved.MachineId, sid)
	})
	phone.Pause()
	phone.o.Close()
	reopened, err := StartInProcess(dir, log)
	if err != nil {
		t.Fatal(err)
	}
	phone = reopened
	if again := start(); !proto.Equal(again, provisional) {
		t.Fatalf("restarting the phone changed the durable provisional receipt: %v", again)
	}
	wrong := proto.CloneOf(req)
	wrong.MachineId = identity.MachineID([]byte("another machine"))
	if code, message := scopedCall("StartSession", setup.OwnerId, status.DeviceKeyId, wrong, nil); code != "invalid_argument" {
		t.Fatalf("the same command was not refused for another machine: %q %q", code, message)
	}
	var outbox sessionv1.ListOutboxResponse
	call(service+"ListOutbox", &sessionv1.ListOutboxRequest{MachineId: approved.MachineId}, &outbox)
	if len(outbox.Entries) != 1 || outbox.Entries[0].GetCommandId() != req.CommandId {
		t.Fatalf("expected exactly the original queued start: %v", &outbox)
	}

	go func() { _ = host.Run(ctx) }()
	var real string
	for tick := time.NewTicker(100 * time.Millisecond); real == ""; {
		var result sessionv1.GetSessionResponse
		call(service+"GetSession", &sessionv1.GetSessionRequest{MachineId: approved.MachineId, SessionId: sid, CachedOnly: true}, &result)
		if session := result.GetProjection().GetSession(); !session.GetOfflineQueued() &&
			session.GetMachineId() == approved.MachineId && session.GetSessionId() != sid {
			real = session.GetSessionId()
			tick.Stop()
			break
		}
		select {
		case <-tick.C:
		case <-ctx.Done():
			tick.Stop()
			t.Fatal("the original provisional ID never resolved to the replayed session")
		}
	}
	if again := start(); again.QueuedOffline || again.GetSession().GetSessionId() != real ||
		again.GetSession().GetRuntimeMode() != identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED ||
		again.GetSession().GetEffectiveRuntimeMode() != identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED ||
		again.GetInitialRun().GetRuntimeMode() != identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED {
		t.Fatalf("retry did not return a settled, supervised execution-machine receipt: %v", again)
	}
	list, err := host.Local().ListSessions(&sessionv1.ListSessionsRequest{})
	if err != nil || len(list.GetSessions()) != 1 || list.GetSessions()[0].GetSessionId() != real {
		t.Fatalf("the execution machine should have exactly one session: %v %v", list, err)
	}
}
