package mobile

import (
	"context"
	"encoding/json"
	"log/slog"
	"net/http/httptest"
	"path/filepath"
	"runtime"
	"sync/atomic"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	"github.com/hermeshai/hermesh/internal/connaddr"
	"github.com/hermeshai/hermesh/internal/machine"
	"github.com/hermeshai/hermesh/internal/owner"
	"github.com/hermeshai/hermesh/pkg/identity"
	"github.com/hermeshai/hermesh/pkg/relay"
)

func TestAndroidMachinePairingReviewTLS(t *testing.T) {
	log := slog.New(slog.DiscardHandler)
	server, err := relay.New(relay.Config{DataDir: t.TempDir(), Logger: log})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = server.Close() })
	tls := httptest.NewTLSServer(server.Handler())
	t.Cleanup(tls.Close)
	claim, err := server.ClaimCode()
	if err != nil {
		t.Fatal(err)
	}
	dev, err := owner.Open(owner.Config{DataDir: t.TempDir(), Logger: log,
		NoLocalMachine: true, HTTPClient: tls.Client()})
	if err != nil {
		t.Fatal(err)
	}
	core := &Core{o: dev, handler: dev.LocalHandler(), log: log, streams: map[int64]*ffiStream{}}
	core.Resume()
	t.Cleanup(dev.Close)
	t.Cleanup(core.Pause)
	var certs atomic.Int32
	var lastCert atomic.Pointer[localv1.SigningRequest]
	var allowPairing atomic.Bool
	startAndroidTestSignerWithApproval(t, core, func(request *localv1.SigningRequest) bool {
		if request.Type != identity.MessageType(&identityv1.MachineCert{}) {
			return true
		}
		lastCert.Store(request)
		certs.Add(1)
		return allowPairing.Load()
	})
	var setup localv1.SetupResponse
	if err := androidTestJSONCall(core, "Setup", &localv1.SetupRequest{RelayUrl: tls.URL, ClaimCode: claim,
		RootLabel: "Test Android", RootPlatform: "android"}, &setup); err != nil {
		t.Fatal(err)
	}
	var status localv1.GetStatusResponse
	if err := androidTestJSONCall(core, "GetStatus", &localv1.GetStatusRequest{}, &status); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(t.Context(), 40*time.Second)
	defer cancel()
	const reported, chosen, other = "Reported fixture", "Lab fixture", "Other fixture"
	newMachine := func() *machine.Machine {
		t.Helper()
		host, err := machine.Open(machine.Config{DataDir: filepath.Join(t.TempDir(), "machine"),
			Logger: log, HTTPClient: tls.Client()})
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = host.Close() })
		return host
	}
	startPairing := func(host *machine.Machine, label string) (string, <-chan error) {
		t.Helper()
		done := make(chan error, 1)
		codes := make(pairingCodeWriter, 1)
		go func() {
			done <- host.Pair(ctx, connaddr.Format(tls.URL, setup.GetOwnerId()), label, codes, machine.PairOptions{})
		}()
		select {
		case code := <-codes:
			return code, done
		case err := <-done:
			t.Fatalf("machine did not publish a pairing code: %v", err)
		case <-ctx.Done():
			t.Fatal(ctx.Err())
		}
		return "", nil
	}
	awaitPair := func(done <-chan error) {
		t.Helper()
		select {
		case err := <-done:
			if err != nil {
				t.Fatal(err)
			}
		case <-ctx.Done():
			t.Fatal(ctx.Err())
		}
	}
	connectMachine := func(host *machine.Machine) {
		runCtx, stop := context.WithCancel(t.Context())
		done := make(chan struct{})
		go func() { defer close(done); _ = host.Run(runCtx) }()
		t.Cleanup(func() { stop(); <-done })
	}
	host, twin := newMachine(), newMachine()
	code, pairing := startPairing(host, reported)

	const preview, approve = "PreviewMachinePairingScoped", "ApproveMachinePairingScoped"
	call := func(method, pairingCode, ownerID, deviceID, machineID, want string, out proto.Message) {
		t.Helper()
		request := map[string]string{"code": pairingCode, "expectedSubjectId": machineID}
		if method == approve {
			request["machineName"] = chosen
			if pairingCode != code {
				request["machineName"] = other
			}
		}
		body, err := json.Marshal(map[string]any{"ownerId": ownerID, "deviceKeyId": deviceID, "request": request})
		if err != nil {
			t.Fatal(err)
		}
		response, got, message := core.InvokeUnaryJSON(method, body, 15*time.Second)
		if want == "any-error" && got == "" || want != "any-error" && got != want {
			t.Fatalf("%s: got %q (%s), want %q", method, got, message, want)
		}
		if out != nil && got == "" {
			if err := protojson.Unmarshal(response, out); err != nil {
				t.Fatal(err)
			}
		}
	}
	ownerID, deviceID, machineID := setup.GetOwnerId(), status.GetDeviceKeyId(), host.MachineID()
	pending := func() {
		t.Helper()
		row, err := server.Store().GetPairing(code)
		if err != nil || row == nil || row.Result != nil || row.OwnerID != ownerID {
			t.Fatalf("review changed or consumed the relay pairing: row=%v err=%v", row, err)
		}
	}
	verify := identity.VerificationCode(identityv1.PairingKind_PAIRING_KIND_MACHINE, host.PublicKeySPKI(), ownerID)
	checkPreview := func() {
		t.Helper()
		var response localv1.LookupPairingResponse
		call(preview, code, ownerID, deviceID, machineID, "", &response)
		if d := response.GetDetails(); d.GetKind() != identityv1.PairingKind_PAIRING_KIND_MACHINE ||
			d.GetSubjectId() != machineID || d.GetCode() != code || d.GetConfirmed() ||
			d.GetLabel() != reported || d.GetPlatform() != runtime.GOOS+"/"+runtime.GOARCH ||
			d.GetVerificationCode() != verify || !d.GetExpiresAt().AsTime().After(time.Now()) {
			t.Fatalf("preview did not preserve the exact unchecked signed request: %v", d)
		}
		pending()
	}
	checkPreview()
	for _, method := range []string{preview, approve} {
		call(method, code, identity.OwnerID([]byte("another owner")), deviceID, machineID, "failed_precondition", nil)
		call(method, code, ownerID, identity.Fingerprint([]byte("another trusted device")), machineID, "failed_precondition", nil)
		call(method, code, ownerID, deviceID, identity.MachineID([]byte("another machine")), "failed_precondition", nil)
	}
	if certs.Load() != 0 {
		t.Fatal("unchecked preview or wrong scope reached the signer")
	}
	pending()

	call(approve, code, ownerID, deviceID, machineID, "any-error", nil)
	if certs.Load() != 1 {
		t.Fatal("the valid request did not reach the fake signer")
	}
	checkPreview()

	// Exercise the exact authenticated Watch stream MainActivity uses, applying
	// reset and delta frames by machine ID. An independently enrolled host
	// whose name will later match must remain distinct from the selected machine.
	stream := core.OpenJSONStream("Watch", nil)
	defer core.CloseStream(stream)
	closeWatch := context.AfterFunc(ctx, func() { core.CloseStream(stream) })
	defer closeWatch()
	machines := map[string]*localv1.Machine{}
	var trusted bool
	awaitWorld := func(label string, ready func() bool) {
		t.Helper()
		for !trusted || !ready() {
			data, done, code, msg := core.NextStreamFrame(stream)
			if done || code != "" {
				t.Fatalf("%s: watch ended (%s %s, %v)", label, code, msg, ctx.Err())
			}
			var frame localv1.WatchResponse
			if err := protojson.Unmarshal(data, &frame); err != nil {
				t.Fatal(err)
			}
			if frame.GetReset_() {
				if frame.GetStatus() == nil {
					t.Fatal("workspace reset omitted its authenticated identity")
				}
				clear(machines)
			}
			if s := frame.GetStatus(); s != nil {
				if !s.GetInitialized() || s.GetSignedOut() || s.GetRemoved() ||
					s.GetOwnerId() != ownerID || s.GetDeviceKeyId() != deviceID || s.GetRelayUrl() != status.GetRelayUrl() {
					t.Fatal("machine observation crossed the trusted Android workspace")
				}
				trusted = s.GetRelayConnected()
			}
			for _, id := range frame.GetRemovedMachineIds() {
				delete(machines, id)
			}
			for _, row := range frame.GetMachines() {
				machines[row.GetMachineId()] = row
			}
		}
	}
	allowPairing.Store(true)
	twinID := twin.MachineID()
	twinCode, twinPair := startPairing(twin, other)
	var twinApproved localv1.ApproveMachinePairingResponse
	call(approve, twinCode, ownerID, deviceID, twinID, "", &twinApproved)
	if twinApproved.GetMachineId() != twinID || twinID == machineID || certs.Load() != 2 {
		t.Fatal("the same-name fixture was not independently approved")
	}
	awaitPair(twinPair)
	connectMachine(twin)
	awaitWorld("the other machine did not come online before the selected request",
		func() bool {
			return machines[twinID].GetOnline() && machines[twinID].GetMachineName() == other &&
				machines[machineID] == nil
		})

	// The already-online machine's identity must not pass review for this code.
	call(preview, code, ownerID, deviceID, twinID, "failed_precondition", nil)
	call(approve, code, ownerID, deviceID, twinID, "failed_precondition", nil)
	pending()
	var approved localv1.ApproveMachinePairingResponse
	call(approve, code, ownerID, deviceID, machineID, "", &approved)
	signed := lastCert.Load()
	var cert identityv1.MachineCert
	if approved.GetMachineId() != machineID || approved.GetMatchCode() != "" || certs.Load() != 3 || signed == nil || signed.GetConfirmed() ||
		proto.Unmarshal(signed.GetBody(), &cert) != nil || cert.GetOwnerId() != ownerID || cert.GetMachineId() != machineID {
		t.Fatalf("approval did not sign the exact unchecked machine request: %v", &approved)
	}
	call(preview, code, ownerID, deviceID, machineID, "already_exists", nil)
	call(approve, code, ownerID, deviceID, machineID, "already_exists", nil)
	if certs.Load() != 3 {
		t.Fatal("used code triggered another signature")
	}
	awaitPair(pairing)
	// Pairing prevents picking a name already taken. A host can legitimately
	// report a different name later; reconnect it under the chosen name before
	// the primary host comes online. The Android stream must not conflate them.
	if err := twin.SetMeshPaused(true); err != nil {
		t.Fatal(err)
	}
	if err := twin.SetName(chosen); err != nil {
		t.Fatal(err)
	}
	if err := twin.SetMeshPaused(false); err != nil {
		t.Fatal(err)
	}
	awaitWorld("the newly authorized machine was not observed separately as offline",
		func() bool {
			selected := machines[approved.GetMachineId()]
			return selected != nil && !selected.GetOnline() &&
				machines[twinID].GetOnline() && machines[twinID].GetMachineName() == chosen
		})

	connectMachine(host)
	awaitWorld("the authorized machine did not connect as the exact same ID and configured name",
		func() bool {
			selected := machines[approved.GetMachineId()]
			return selected.GetOnline() && selected.GetMachineName() == chosen && selected.GetStatus() != nil &&
				machines[twinID].GetOnline() && machines[twinID].GetMachineName() == chosen
		})
	for host.Name() != chosen {
		select {
		case <-ctx.Done():
			t.Fatalf("the approved name was not applied on the actual machine: %q", host.Name())
		case <-time.After(50 * time.Millisecond):
		}
	}
}
