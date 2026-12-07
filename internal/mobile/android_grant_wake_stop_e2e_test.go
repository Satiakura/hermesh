package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"log/slog"
	"net/http/httptest"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	relayv1 "github.com/hermeshai/hermesh/gen/go/hermesh/relay/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/relay/v1/relayv1connect"
	"github.com/hermeshai/hermesh/internal/owner"
	"github.com/hermeshai/hermesh/pkg/identity"
	"github.com/hermeshai/hermesh/pkg/relay"
)

// Only the wake-record backend is controlled: the mobile entry point, signed
// relay requests, grants and pending-message storage are the real services.
type androidStopWakeDoors struct {
	androidGrantWakeDoorbells
	relay       *relay.Server
	mu          sync.Mutex
	beforeClear func(*relayv1.Wake) // called with the lock held
	keep        bool                // let a write be acknowledged without applying it
	clears      []androidStopWakeClear
	delay       atomic.Pointer[androidStopWakeDelay]
}

type androidStopWakeClear struct {
	owner, client, name, revision string
}

type androidStopWakeDelay struct {
	start, resume chan struct{}
}

func (d *androidStopWakeDoors) ListWakes(ctx context.Context, ownerID, client string) ([]*relayv1.Wake, error) {
	if wait := d.delay.Swap(nil); wait != nil {
		close(wait.start)
		select {
		case <-wait.resume:
		case <-ctx.Done():
			return nil, ctx.Err()
		}
	}
	d.mu.Lock()
	defer d.mu.Unlock()
	var rows []*relayv1.Wake
	for _, row := range d.rows[androidGrantWakeRead{ownerID, client}] {
		copy := proto.Clone(row).(*relayv1.Wake)
		copy.Waiting = uint32(d.relay.RingWaiting(ownerID, client, copy.Name))
		rows = append(rows, copy)
	}
	return rows, nil
}

func (d *androidStopWakeDoors) ClearWakeExact(_ context.Context, ownerID, client, name, revision string) error {
	d.mu.Lock()
	defer d.mu.Unlock()
	d.clears = append(d.clears, androidStopWakeClear{ownerID, client, name, revision})
	key := androidGrantWakeRead{ownerID, client}
	for i, row := range d.rows[key] {
		if row.Name != name {
			continue
		}
		if d.beforeClear != nil {
			d.beforeClear(row)
			d.beforeClear = nil
		}
		if row.GetRevision() != revision {
			break
		}
		if d.keep {
			d.keep = false
		} else {
			d.rows[key] = slices.Delete(d.rows[key], i, i+1)
		}
		return nil
	}
	return connect.NewError(connect.CodeFailedPrecondition, errors.New("configuration changed"))
}

func (d *androidStopWakeDoors) clearCalls() []androidStopWakeClear {
	d.mu.Lock()
	defer d.mu.Unlock()
	return slices.Clone(d.clears)
}

func TestAndroidGrantWakeStopViaSignedRelay(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 45*time.Second)
	defer cancel()
	log := slog.New(slog.DiscardHandler)
	dir := t.TempDir()
	rs, err := relay.New(relay.Config{DataDir: dir, Logger: log})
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
	device, err := owner.Open(owner.Config{DataDir: t.TempDir(), Logger: log, NoLocalMachine: true, HTTPClient: server.Client()})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(device.Close)
	core := &Core{o: device, handler: device.LocalHandler(), log: log, streams: map[int64]*ffiStream{}}
	core.Resume()
	t.Cleanup(core.Pause)
	startAndroidTestSigner(t, core)
	call := func(method string, request, response proto.Message) {
		t.Helper()
		if err := androidTestJSONCall(core, method, request, response); err != nil {
			t.Fatal(err)
		}
	}
	var setup localv1.SetupResponse
	call("Setup", &localv1.SetupRequest{RelayUrl: server.URL, ClaimCode: claim, RootLabel: "Android", RootPlatform: "android"}, &setup)
	var status localv1.GetStatusResponse
	call("GetStatus", &localv1.GetStatusRequest{}, &status)
	ownerID, deviceID := setup.GetOwnerId(), status.GetDeviceKeyId()
	public := relayv1connect.NewRelayPublicServiceClient(server.Client(), server.URL)
	pair := func() *localv1.ApproveClientPairingResponse {
		t.Helper()
		key, err := identity.GenerateKey()
		if err != nil {
			t.Fatal(err)
		}
		signed, err := identity.Sign(&identityv1.PairingRequest{Kind: identityv1.PairingKind_PAIRING_KIND_CLIENT,
			OwnerId: ownerID, Label: "Same label", SubjectPublicKey: identity.MarshalPublicKey(key.Public()), CreatedAt: timestamppb.Now()}, key)
		if err != nil {
			t.Fatal(err)
		}
		pending, err := public.SubmitPairing(ctx, &relayv1.SubmitPairingRequest{Request: signed})
		if err != nil {
			t.Fatal(err)
		}
		approved := &localv1.ApproveClientPairingResponse{}
		call("ApproveClientPairing", &localv1.ApproveClientPairingRequest{Code: pending.GetCode(),
			Spec: &localv1.GrantSpec{Label: "Same label", Agents: []string{"codex"}, TtlDays: 7}}, approved)
		return approved
	}
	selected, other, toRevoke := pair(), pair(), pair()
	selectedID, otherID, revokeID := selected.GetClientId(), other.GetClientId(), toRevoke.GetClientId()
	const named = "reviewer"
	const secret = "https://wake.invalid/private-value"
	defaultRev, nameRev, replacementRev := strings.Repeat("a", 64), strings.Repeat("b", 64), strings.Repeat("c", 64)
	row := func(client, name, revision string) *relayv1.Wake {
		return &relayv1.Wake{ClientId: client, Name: name, State: "on", Url: secret, Revision: revision}
	}
	d := &androidStopWakeDoors{relay: rs}
	d.rows = map[androidGrantWakeRead][]*relayv1.Wake{
		{ownerID, selectedID}: {row(selectedID, "", defaultRev), row(selectedID, named, nameRev)},
		{ownerID, otherID}:    {row(otherID, named, defaultRev)},
		{ownerID, revokeID}:   {row(revokeID, named, nameRev)},
	}
	rs.SetDoorbells(d)

	// Seed opaque entries in the real relay mailbox. Clearing wake settings
	// must not acknowledge or remove a pending message (even for that name).
	mail, err := relay.OpenStore(filepath.Join(dir, "relay.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = mail.Close() })
	now := time.Now()
	for _, m := range []relay.Message{
		{ID: "msg_" + strings.Repeat("a", 26), Inbox: selectedID, Sealed: []byte("opaque-default")},
		{ID: "msg_" + strings.Repeat("b", 26), Inbox: selectedID, Sealed: []byte("opaque-named"), Ring: proto.String(named)},
		{ID: "msg_" + strings.Repeat("c", 26), Inbox: otherID, Sealed: []byte("opaque-other-agent"), Ring: proto.String(named)},
	} {
		m.ReceivedAt, m.ExpiresAt = now, now.Add(time.Hour)
		if err := mail.PutMessage(ownerID, m); err != nil {
			t.Fatal(err)
		}
	}
	type wake struct {
		Name, Revision string
		Waiting        uint32
	}
	type receipt struct {
		GrantID, ClientID string
		Wakes             []wake
	}
	type outcome struct {
		body          []byte
		code, message string
	}
	invoke := func(method string, request map[string]string) outcome {
		wire, _ := json.Marshal(request)
		result, code, message := core.InvokeUnaryJSON(method, wire, 15*time.Second)
		return outcome{result, code, message}
	}
	exact := func(grant *localv1.ApproveClientPairingResponse) map[string]string {
		return map[string]string{"owner": ownerID, "device": deviceID,
			"grantId": grant.GetGrantId(), "clientId": grant.GetClientId()}
	}
	stop := func(grant *localv1.ApproveClientPairingResponse, name, revision string) outcome {
		args := exact(grant)
		args["name"], args["revision"] = name, revision
		return invoke("AndroidStopAgentWake", args)
	}
	verify := func(got outcome, grant *localv1.ApproveClientPairingResponse, wakes ...wake) {
		t.Helper()
		var out receipt
		if got.code != "" || json.Unmarshal(got.body, &out) != nil || bytes.Contains(got.body, []byte(secret)) ||
			out.GrantID != grant.GetGrantId() || out.ClientID != grant.GetClientId() || out.Wakes == nil ||
			!slices.Equal(out.Wakes, wakes) {
			t.Fatalf("unexpected scoped readback: code=%q, message=%q, wakes=%+v; want %+v", got.code, got.message, out.Wakes, wakes)
		}
	}
	reject := func(got outcome, codes ...string) {
		t.Helper()
		if got.body != nil || !slices.Contains(codes, got.code) || strings.Contains(got.message, secret) {
			t.Fatalf("unsafe stop result: code=%q (want %v), payload present=%t", got.code, codes, got.body != nil)
		}
	}
	verify(invoke("AndroidListAgentWakes", exact(selected)), selected,
		wake{"", defaultRev, 1}, wake{named, nameRev, 1})
	badScope := exact(selected)
	badScope["clientId"], badScope["name"], badScope["revision"] = otherID, named, defaultRev
	reject(invoke("AndroidStopAgentWake", badScope), "failed_precondition")
	badScope = exact(selected)
	badScope["device"], badScope["name"], badScope["revision"] = identity.Fingerprint([]byte("wrong device")), named, nameRev
	reject(invoke("AndroidStopAgentWake", badScope), "failed_precondition")
	reject(stop(selected, "Reviewer", nameRev), "invalid_argument")
	reject(stop(selected, named, defaultRev), "failed_precondition")
	missingName := exact(selected)
	missingName["revision"] = defaultRev
	reject(invoke("AndroidStopAgentWake", missingName), "invalid_argument")
	nullName := map[string]any{"owner": ownerID, "device": deviceID, "grantId": selected.GetGrantId(), "clientId": selectedID,
		"name": nil, "revision": defaultRev}
	wire, _ := json.Marshal(nullName)
	body, code, message := core.InvokeUnaryJSON("AndroidStopAgentWake", wire, 15*time.Second)
	reject(outcome{body, code, message}, "invalid_argument")

	core.Pause()
	reject(stop(selected, named, nameRev), "unavailable")
	core.Resume()
	changeDuringPreflight := func(grant *localv1.ApproveClientPairingResponse, revision string, change func()) {
		t.Helper()
		wait := &androidStopWakeDelay{start: make(chan struct{}), resume: make(chan struct{})}
		d.delay.Store(wait)
		pending := make(chan outcome, 1)
		go func() { pending <- stop(grant, named, revision) }()
		select {
		case <-wait.start:
		case <-ctx.Done():
			t.Fatal("signed stop never reached the wake preflight")
		}
		change()
		close(wait.resume)
		select {
		case got := <-pending:
			reject(got, "failed_precondition")
		case <-ctx.Done():
			t.Fatal("the stale request did not finish")
		}
	}
	changeDuringPreflight(toRevoke, nameRev, func() {
		call("RevokeClient", &localv1.RevokeClientRequest{GrantId: toRevoke.GetGrantId()}, &localv1.RevokeClientResponse{})
	})
	changeDuringPreflight(other, defaultRev, func() {
		var updated localv1.UpdateClientResponse
		call("UpdateClient", &localv1.UpdateClientRequest{GrantId: other.GetGrantId(),
			Spec: &localv1.GrantSpec{Label: "Same label", Agents: []string{"claude"}, TtlDays: 7}}, &updated)
		if updated.GetGrantVersion() < 2 {
			t.Fatal("fixture did not publish a newer live grant")
		}
	})
	if calls := d.clearCalls(); len(calls) != 0 {
		t.Fatalf("stale authorization or revision reached deletion: %+v", calls)
	}

	// The relay must compare revisions atomically: a replacement which lands
	// after preflight but before deletion remains configured.
	d.mu.Lock()
	d.beforeClear = func(row *relayv1.Wake) { row.Revision = replacementRev }
	d.mu.Unlock()
	reject(stop(selected, named, nameRev), "failed_precondition")
	verify(invoke("AndroidListAgentWakes", exact(selected)), selected, wake{"", defaultRev, 1}, wake{named, replacementRev, 1})
	d.mu.Lock()
	d.keep = true
	d.mu.Unlock()
	reject(stop(selected, named, replacementRev), "unavailable", "failed_precondition")
	verify(invoke("AndroidListAgentWakes", exact(selected)), selected, wake{"", defaultRev, 1}, wake{named, replacementRev, 1})
	verify(stop(selected, named, replacementRev), selected, wake{"", defaultRev, 1})
	reject(stop(selected, named, replacementRev), "failed_precondition")
	verify(stop(selected, "", defaultRev), selected)
	verify(invoke("AndroidListAgentWakes", exact(other)), other, wake{named, defaultRev, 1})
	want := []androidStopWakeClear{{ownerID, selectedID, named, nameRev}, {ownerID, selectedID, named, replacementRev},
		{ownerID, selectedID, named, replacementRev}, {ownerID, selectedID, "", defaultRev}}
	if got := d.clearCalls(); !slices.Equal(got, want) || d.mutated.Load() != 0 {
		t.Fatalf("expected only exact stop attempts (no legacy clear or webhook calls), got %+v", got)
	}
	if rs.InboxWaiting(ownerID, selectedID) != 2 || rs.RingWaiting(ownerID, selectedID, named) != 1 ||
		rs.InboxWaiting(ownerID, otherID) != 1 {
		t.Fatal("stopping either wake changed waiting messages")
	}
	rows, err := mail.WaitingMessages(ownerID, selectedID)
	if err != nil || len(rows) != 2 || !bytes.Equal(rows[0].Sealed, []byte("opaque-default")) ||
		!bytes.Equal(rows[1].Sealed, []byte("opaque-named")) {
		t.Fatal("stopping a wake changed the actual queued message bytes")
	}
}
