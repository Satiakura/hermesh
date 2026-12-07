package mobile

import (
	"context"
	"encoding/json"
	"errors"
	"log/slog"
	"net/http/httptest"
	"slices"
	"strings"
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

const androidWakeCheckSecret = "https://webhook.invalid/private-wake-check"

type androidCheckWakeDoors struct {
	androidStopWakeDoors
	beforeCheck atomic.Pointer[androidStopWakeDelay]
	nextStatus  int32 // protected by mu
	failReply   bool  // protected by mu; simulated loss after the wake was dispatched
	rings       []androidStopWakeClear
}

func (d *androidCheckWakeDoors) SupportsCheckWakeExact() bool { return true }

func (d *androidCheckWakeDoors) CheckWakeExact(ctx context.Context, ownerID, client, name, revision string,
	verify func() error) (*relayv1.CheckWakeResponse, error) {
	if wait := d.beforeCheck.Swap(nil); wait != nil {
		close(wait.start)
		select {
		case <-wait.resume:
		case <-ctx.Done():
			return nil, ctx.Err()
		}
	}
	d.mu.Lock()
	defer d.mu.Unlock()
	key := androidGrantWakeRead{ownerID, client}
	for _, row := range d.rows[key] {
		if row.Name != name || row.Revision != revision {
			continue
		}
		if err := verify(); err != nil {
			return nil, err
		}
		d.rings = append(d.rings, androidStopWakeClear{ownerID, client, name, revision})
		code := d.nextStatus
		row.LastStatus = code
		row.LastRingAt = timestamppb.Now()
		row.Recent = append([]*relayv1.WakeRing{{At: row.LastRingAt, Check: true, As: name, Status: code}}, row.Recent...)
		ok := code >= 200 && code < 300
		row.State = "on"
		if !ok {
			row.State = "broken"
		}
		if d.failReply {
			return nil, connect.NewError(connect.CodeUnavailable, errors.New(androidWakeCheckSecret))
		}
		return &relayv1.CheckWakeResponse{Wake: proto.CloneOf(row),
			Check: &relayv1.WakeCheck{Ok: ok, Status: code, Reason: androidWakeCheckSecret}}, nil
	}
	return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New(androidWakeCheckSecret))
}

func (d *androidCheckWakeDoors) attempted() []androidStopWakeClear {
	d.mu.Lock()
	defer d.mu.Unlock()
	return slices.Clone(d.rings)
}

// Exercise the Android ABI over a real signed relay connection. Only the
// final dispatch to the configured routine is replaced with a deterministic
// fake; nothing calls an external URL.
func TestAndroidGrantWakeCheckViaSignedRelay(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 45*time.Second)
	defer cancel()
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
		const label = "Same label"
		signed, err := identity.Sign(&identityv1.PairingRequest{Kind: identityv1.PairingKind_PAIRING_KIND_CLIENT,
			OwnerId: ownerID, Label: label, SubjectPublicKey: identity.MarshalPublicKey(key.Public()), CreatedAt: timestamppb.Now()}, key)
		if err != nil {
			t.Fatal(err)
		}
		pending, err := public.SubmitPairing(ctx, &relayv1.SubmitPairingRequest{Request: signed})
		if err != nil {
			t.Fatal(err)
		}
		approved := &localv1.ApproveClientPairingResponse{}
		call("ApproveClientPairing", &localv1.ApproveClientPairingRequest{Code: pending.GetCode(),
			Spec: &localv1.GrantSpec{Label: label, Agents: []string{"codex"}, TtlDays: 7}}, approved)
		return approved
	}
	selected, other, toRevoke := pair(), pair(), pair()
	selectedID, otherID := selected.GetClientId(), other.GetClientId()
	const named = "reviewer"
	defaultRev, nameRev, replacementRev := strings.Repeat("a", 64), strings.Repeat("b", 64), strings.Repeat("c", 64)
	row := func(client, name, revision string) *relayv1.Wake {
		return &relayv1.Wake{ClientId: client, Name: name, State: "on", Url: androidWakeCheckSecret,
			Reason: androidWakeCheckSecret, Revision: revision}
	}
	d := &androidCheckWakeDoors{androidStopWakeDoors: androidStopWakeDoors{relay: rs}, nextStatus: 204}
	selectedKey := androidGrantWakeRead{ownerID, selectedID}
	d.rows = map[androidGrantWakeRead][]*relayv1.Wake{
		selectedKey:                       {row(selectedID, "", defaultRev), row(selectedID, named, nameRev)},
		{ownerID, otherID}:                {row(otherID, named, nameRev)},
		{ownerID, toRevoke.GetClientId()}: {row(toRevoke.GetClientId(), named, nameRev)},
	}
	rs.SetDoorbells(d)

	type outcome struct {
		body          []byte
		code, message string
	}
	type wake struct {
		Name, Revision, State string
		LastStatus            int
		Recent                []struct {
			As     string
			Check  bool
			Status int
		}
	}
	type receipt struct {
		GrantID, ClientID  string
		SupportsCheckExact bool
		Wakes              []wake
		Check              *struct {
			OK     bool
			Status int
		}
	}
	invoke := func(method string, request map[string]any) outcome {
		wire, _ := json.Marshal(request)
		result, code, message := core.InvokeUnaryJSON(method, wire, 15*time.Second)
		return outcome{result, code, message}
	}
	exact := func(grant *localv1.ApproveClientPairingResponse) map[string]any {
		return map[string]any{"owner": ownerID, "device": deviceID,
			"grantId": grant.GetGrantId(), "clientId": grant.GetClientId()}
	}
	checkArgs := func(grant *localv1.ApproveClientPairingResponse, name, revision string) map[string]any {
		args := exact(grant)
		args["name"], args["revision"], args["grantVersion"] = name, revision, "1"
		return args
	}
	check := func(grant *localv1.ApproveClientPairingResponse, name, revision string) outcome {
		return invoke("AndroidCheckAgentWake", checkArgs(grant, name, revision))
	}
	verifyReceipt := func(got outcome, grant *localv1.ApproveClientPairingResponse, supported bool) receipt {
		t.Helper()
		var receipt receipt
		if got.code != "" || json.Unmarshal(got.body, &receipt) != nil || receipt.GrantID != grant.GetGrantId() ||
			receipt.ClientID != grant.GetClientId() || receipt.Wakes == nil || receipt.SupportsCheckExact != supported {
			t.Fatalf("unexpected exact wake response: %+v (code %s)", receipt, got.code)
		}
		for _, forbidden := range []string{androidWakeCheckSecret, `"url"`, `"reason"`, `"authorization"`, `"signingSecret"`} {
			if strings.Contains(string(got.body), forbidden) {
				t.Fatal("mobile wake response exposed a destination or remote detail")
			}
		}
		return receipt
	}
	reject := func(got outcome, code string) {
		t.Helper()
		if got.body != nil || got.code != code || strings.Contains(got.message, androidWakeCheckSecret) {
			t.Fatalf("expected wake failure %s with no response details, got code %q, payload present=%t",
				code, got.code, got.body != nil)
		}
	}
	read := func(grant *localv1.ApproveClientPairingResponse, supported bool) receipt {
		t.Helper()
		snapshot := verifyReceipt(invoke("AndroidListAgentWakes", exact(grant)), grant, supported)
		if snapshot.Check != nil {
			t.Fatal("merely reading wake status must not report a check")
		}
		return snapshot
	}
	initial := read(selected, true)
	if len(initial.Wakes) != 2 || initial.Wakes[0].Revision != defaultRev || initial.Wakes[1].Revision != nameRev {
		t.Fatal("expected both configured wakes on the selected grant")
	}
	for field, invalid := range map[string]string{
		"owner": "o_aaaaaaaaaaaaaaaaaaaaaaaa", "device": identity.Fingerprint([]byte("wrong device")),
		"clientId": otherID, "grantId": other.GetGrantId(), "name": "another-bot", "revision": defaultRev,
	} {
		args := checkArgs(selected, named, nameRev)
		args[field] = invalid
		reject(invoke("AndroidCheckAgentWake", args), "failed_precondition")
	}
	bad := checkArgs(selected, named, nameRev)
	bad["name"] = nil
	reject(invoke("AndroidCheckAgentWake", bad), "invalid_argument")
	delete(bad, "name")
	reject(invoke("AndroidCheckAgentWake", bad), "invalid_argument")
	bad["name"], bad["url"] = named, androidWakeCheckSecret
	reject(invoke("AndroidCheckAgentWake", bad), "invalid_argument")
	bad = checkArgs(selected, named, nameRev)
	bad["grantVersion"] = "01"
	reject(invoke("AndroidCheckAgentWake", bad), "invalid_argument")
	delete(bad, "grantVersion")
	reject(invoke("AndroidCheckAgentWake", bad), "invalid_argument")
	core.Pause()
	reject(check(selected, named, nameRev), "unavailable")
	core.Resume()

	// Pause just before the exact backend takes authority and binds the
	// configuration. Revisions or grants that changed after mobile preflight
	// must never reach the fake dispatch.
	changeBeforeDispatch := func(grant *localv1.ApproveClientPairingResponse, revision, code string, change func()) {
		t.Helper()
		wait := &androidStopWakeDelay{start: make(chan struct{}), resume: make(chan struct{})}
		d.beforeCheck.Store(wait)
		pending := make(chan outcome, 1)
		go func() { pending <- check(grant, named, revision) }()
		select {
		case <-wait.start:
		case <-ctx.Done():
			t.Fatal("exact signed check never reached wake dispatch")
		}
		change()
		close(wait.resume)
		select {
		case got := <-pending:
			reject(got, code)
		case <-ctx.Done():
			t.Fatal("stale check did not terminate")
		}
	}
	changeBeforeDispatch(selected, nameRev, "failed_precondition", func() {
		d.mu.Lock()
		d.rows[selectedKey][1] = row(selectedID, named, replacementRev)
		d.mu.Unlock()
	})
	changeBeforeDispatch(selected, replacementRev, "unavailable", core.Pause)
	core.Resume()
	changeBeforeDispatch(toRevoke, nameRev, "failed_precondition", func() {
		call("RevokeClient", &localv1.RevokeClientRequest{GrantId: toRevoke.GetGrantId()}, &localv1.RevokeClientResponse{})
	})
	changeBeforeDispatch(other, nameRev, "failed_precondition", func() {
		var updated localv1.UpdateClientResponse
		call("UpdateClient", &localv1.UpdateClientRequest{GrantId: other.GetGrantId(),
			Spec: &localv1.GrantSpec{Label: "Same label", Agents: []string{"claude"}, TtlDays: 7}}, &updated)
		if updated.GetGrantVersion() < 2 {
			t.Fatal("fixture did not record the newer grant revision")
		}
	})
	reject(check(other, named, nameRev), "failed_precondition")
	rs.SetDoorbells(&d.androidStopWakeDoors) // same authorized records, older API
	read(selected, false)
	reject(check(selected, named, replacementRev), "unimplemented")
	rs.SetDoorbells(d)
	if len(d.attempted()) != 0 || d.mutated.Load() != 0 {
		t.Fatal("rejected check dispatched a wake or fell back to the legacy API")
	}

	verifyCheck := func(got outcome, wantedName, revision string, code int, ok bool) {
		t.Helper()
		result := verifyReceipt(got, selected, true)
		if result.Check == nil || result.Check.Status != code || result.Check.OK != ok || len(result.Wakes) != 2 {
			t.Fatal("manual check did not project the exact status and both existing configurations")
		}
		for _, wake := range result.Wakes {
			if wake.Name == wantedName && wake.Revision == revision && wake.LastStatus == code &&
				len(wake.Recent) == 1 && wake.Recent[0].Check && wake.Recent[0].As == wantedName && wake.Recent[0].Status == code {
				return
			}
		}
		t.Fatal("manual check was not recorded for the exact current configuration")
	}
	verifyCheck(check(selected, named, replacementRev), named, replacementRev, 204, true)
	d.mu.Lock()
	d.nextStatus = 429
	d.mu.Unlock()
	verifyCheck(check(selected, "", defaultRev), "", defaultRev, 429, false)
	d.mu.Lock()
	d.failReply = true
	d.mu.Unlock()
	reject(check(selected, named, replacementRev), "unavailable")
	want := []androidStopWakeClear{{ownerID, selectedID, named, replacementRev},
		{ownerID, selectedID, "", defaultRev}, {ownerID, selectedID, named, replacementRev}}
	if got := d.attempted(); !slices.Equal(got, want) || d.mutated.Load() != 0 {
		t.Fatalf("wanted a single exact dispatch per completed owner action, even without its response; got %+v", got)
	}
	otherResult := read(other, true)
	if len(otherResult.Wakes) != 1 || len(otherResult.Wakes[0].Recent) != 0 {
		t.Fatal("the unrelated same-label agent's wake changed")
	}
}
