package owner

import (
	"context"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"sync/atomic"
	"testing"
	"time"

	"connectrpc.com/connect"

	relayv1 "github.com/hermeshai/hermesh/gen/go/hermesh/relay/v1"
	"github.com/hermeshai/hermesh/pkg/identity"
	"github.com/hermeshai/hermesh/pkg/relay"
	"github.com/hermeshai/hermesh/pkg/transport"
)

func TestAndroidFirstComputerChecksFreshRelayInventoryTLS(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
	t.Cleanup(cancel)
	log := slog.New(slog.DiscardHandler)
	ids := makeTestIdentities(t)
	backend, err := relay.OpenStore(filepath.Join(t.TempDir(), "relay.db"))
	if err != nil {
		t.Fatal(err)
	}
	if err := backend.SaveClaim(ids.ownerID, ids.chain, ids.deviceCert); err != nil {
		_ = backend.Close()
		t.Fatal(err)
	}
	rs, err := relay.New(relay.Config{Backend: backend, Logger: log})
	if err != nil {
		_ = backend.Close()
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = rs.Close() })
	var disconnected atomic.Bool
	handler := rs.Handler()
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if disconnected.Load() {
			http.Error(w, "relay disconnected", http.StatusServiceUnavailable)
			return
		}
		handler.ServeHTTP(w, r)
	}))
	t.Cleanup(srv.Close)
	d, err := Open(Config{DataDir: t.TempDir(), Logger: log, NoLocalMachine: true, HTTPClient: srv.Client()})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(d.Close)
	o := d.owner()
	if err := o.saveIdentity(ids.ownerID, srv.URL, ids.rootPub, ids.chain, ids.device, ids.deviceCert, ""); err != nil {
		t.Fatal(err)
	}
	deviceID := o.Status().GetDeviceKeyId()
	assertInventory := func(ownerID, deviceID string, want bool, wantErr connect.Code) {
		t.Helper()
		found, err := d.MobileHasComputer(ctx, ownerID, deviceID)
		var code connect.Code
		if err != nil {
			code = connect.CodeOf(err)
		}
		if found != want || code != wantErr {
			if wantErr == 0 && err != nil {
				_, detail := o.ListMachines(ctx)
				t.Logf("direct relay inventory: %v", detail)
			}
			t.Fatalf("inventory: found=%v err=%v; want found=%v code=%v", found, err, want, wantErr)
		}
	}
	assertInventory(identity.OwnerID([]byte("another workspace")), deviceID, false, connect.CodeFailedPrecondition)
	assertInventory(ids.ownerID, identity.Fingerprint([]byte("another device")), false, connect.CodeFailedPrecondition)
	if o.liveClient() != nil {
		t.Fatal("a rejected identity connected to the relay")
	}
	assertInventory(ids.ownerID, deviceID, false, connect.Code(0))

	// A previously confirmed empty workspace no longer warrants install guidance
	// once its real connection drops and a new connection cannot be made.
	_, carrier, err := o.control(ctx)
	if err != nil {
		t.Fatal(err)
	}
	disconnected.Store(true)
	_ = carrier.Close()
	assertInventory(ids.ownerID, deviceID, false, connect.CodeUnavailable)
	disconnected.Store(false)
	assertInventory(ids.ownerID, deviceID, false, connect.Code(0))

	// Register the first machine through the authenticated relay API. The host
	// has never connected, but this signed pairing already suppresses install guidance.
	control, _, err := o.control(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := control.PublishMachineCert(ctx, &relayv1.PublishMachineCertRequest{
		MachineCert: ids.machineCreds().GetMachineCert(),
	}); err != nil {
		t.Fatal(err)
	}
	waitPresence := func(online bool) {
		t.Helper()
		for {
			rows, err := rs.MachineEntries(ids.ownerID)
			if err != nil {
				t.Fatal(err)
			}
			if len(rows) == 1 && rows[0].GetOnline() == online {
				return
			}
			select {
			case <-ctx.Done():
				t.Fatalf("relay did not observe the first machine online=%v: %v", online, rows)
			case <-time.After(20 * time.Millisecond):
			}
		}
	}
	waitPresence(false)
	assertInventory(ids.ownerID, deviceID, true, connect.Code(0))
	dialer := transport.Dialer{RelayURL: srv.URL, Role: relayv1.Role_ROLE_MACHINE, Key: ids.machineKey,
		Credentials: ids.machineCreds, HTTPClient: srv.Client()}
	host, err := dialer.Dial(ctx)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = host.Close() })
	waitPresence(true)
	assertInventory(ids.ownerID, deviceID, true, connect.Code(0))
	_ = host.Close()
	waitPresence(false)
	assertInventory(ids.ownerID, deviceID, true, connect.Code(0))
}
