package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"log/slog"
	"net/http/httptest"
	"slices"
	"sync/atomic"
	"testing"
	"time"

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

type androidGrantWakeRead struct{ owner, client string }

// The relay still authenticates its actual signed owner-control call. Only
// the backing doorbell records are fixtures; no webhook receives a request.
type androidGrantWakeDoorbells struct {
	rows    map[androidGrantWakeRead][]*relayv1.Wake
	seen    chan androidGrantWakeRead
	release <-chan struct{}
	pause   atomic.Bool
	foreign atomic.Bool
	mutated atomic.Int32
}

func (d *androidGrantWakeDoorbells) Woken(context.Context, string) (map[string][]string, error) {
	return nil, nil
}

func (d *androidGrantWakeDoorbells) Forget(context.Context, string, string) {}

func (d *androidGrantWakeDoorbells) ListWakes(ctx context.Context, ownerID, client string) ([]*relayv1.Wake, error) {
	key := androidGrantWakeRead{ownerID, client}
	select {
	case d.seen <- key:
	case <-ctx.Done():
		return nil, ctx.Err()
	}
	if d.pause.CompareAndSwap(true, false) {
		select {
		case <-d.release:
		case <-ctx.Done():
			return nil, ctx.Err()
		}
	}
	if d.foreign.CompareAndSwap(true, false) {
		return append(slices.Clone(d.rows[key]), &relayv1.Wake{
			ClientId: "c_aaaaaaaaaaaaaaaaaaaaaaaa", Name: "unrelated-entry", State: "on",
		}), nil
	}
	return d.rows[key], nil
}

func (d *androidGrantWakeDoorbells) WakeLink(context.Context, string, string, string) (*relayv1.WakeLinkResponse, error) {
	return nil, d.unexpectedMutation()
}

func (d *androidGrantWakeDoorbells) OpenWakeLink(context.Context, string, string) (*relayv1.OpenWakeLinkResponse, error) {
	return nil, d.unexpectedMutation()
}

func (d *androidGrantWakeDoorbells) SetWake(context.Context, string, *relayv1.SetWakeRequest) (*relayv1.SetWakeResponse, error) {
	return nil, d.unexpectedMutation()
}

func (d *androidGrantWakeDoorbells) CheckWake(context.Context, string, string, string) (*relayv1.CheckWakeResponse, error) {
	return nil, d.unexpectedMutation()
}

func (d *androidGrantWakeDoorbells) ClearWake(context.Context, string, string, string) error {
	return d.unexpectedMutation()
}

func (d *androidGrantWakeDoorbells) unexpectedMutation() error {
	d.mutated.Add(1)
	return errors.New("the read-only Android fixture must not mutate or check a doorbell")
}

func TestAndroidGrantWakeHistoryViaSignedRelay(t *testing.T) {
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
	device, err := owner.Open(owner.Config{DataDir: t.TempDir(), Logger: log,
		NoLocalMachine: true, HTTPClient: server.Client()})
	if err != nil {
		t.Fatal(err)
	}
	core := &Core{o: device, handler: device.LocalHandler(), log: log, streams: map[int64]*ffiStream{}}
	core.Resume()
	t.Cleanup(device.Close)
	t.Cleanup(core.Pause)
	startAndroidTestSigner(t, core)
	call := func(method string, request, response proto.Message) {
		t.Helper()
		if err := androidTestJSONCall(core, method, request, response); err != nil {
			t.Fatal(err)
		}
	}
	var setup localv1.SetupResponse
	call("Setup", &localv1.SetupRequest{RelayUrl: server.URL, ClaimCode: claim,
		RootLabel: "Android", RootPlatform: "android"}, &setup)
	var status localv1.GetStatusResponse
	call("GetStatus", &localv1.GetStatusRequest{}, &status)
	if setup.GetOwnerId() == "" || setup.GetOwnerId() != status.GetOwnerId() || status.GetDeviceKeyId() == "" {
		t.Fatal("missing the signed test workspace and trusted Android device")
	}
	public := relayv1connect.NewRelayPublicServiceClient(server.Client(), server.URL)
	approve := func() *localv1.ApproveClientPairingResponse {
		t.Helper()
		key, err := identity.GenerateKey()
		if err != nil {
			t.Fatal(err)
		}
		const label = "Same label"
		publicKey := identity.MarshalPublicKey(key.Public())
		signed, err := identity.Sign(&identityv1.PairingRequest{Kind: identityv1.PairingKind_PAIRING_KIND_CLIENT,
			OwnerId: setup.GetOwnerId(), Label: label, SubjectPublicKey: publicKey, CreatedAt: timestamppb.Now()}, key)
		if err != nil {
			t.Fatal(err)
		}
		pair, err := public.SubmitPairing(ctx, &relayv1.SubmitPairingRequest{Request: signed})
		if err != nil {
			t.Fatal(err)
		}
		result := &localv1.ApproveClientPairingResponse{}
		call("ApproveClientPairing", &localv1.ApproveClientPairingRequest{Code: pair.GetCode(),
			Spec: &localv1.GrantSpec{Label: label, Agents: []string{"codex"}, TtlDays: 7}}, result)
		if result.GetGrantId() == "" || result.GetClientId() != identity.ClientID(publicKey) {
			t.Fatal("expected the grant for the paired public key")
		}
		return result
	}
	selected, other, unconfigured := approve(), approve(), approve()
	if selected.GetGrantId() == other.GetGrantId() || selected.GetClientId() == other.GetClientId() {
		t.Fatal("the two same-label agents must have different signed keys and grants")
	}
	first := androidGrantWakeRead{setup.GetOwnerId(), selected.GetClientId()}
	second := androidGrantWakeRead{setup.GetOwnerId(), other.GetClientId()}
	at := time.Date(2025, 9, 1, 12, 0, 0, 0, time.UTC)
	sensitive := "https://webhook.invalid/private-fixture-material"
	release := make(chan struct{})
	d := &androidGrantWakeDoorbells{
		rows: map[androidGrantWakeRead][]*relayv1.Wake{
			first: {{ClientId: first.client, Name: "", Url: sensitive, State: "on",
				Reason: "secret-bearing error response " + sensitive, Waiting: 4, LastStatus: 204,
				LastRingAt: timestamppb.New(at),
				Recent: []*relayv1.WakeRing{
					{At: timestamppb.New(at), As: "reports", Status: 204},
					{At: timestamppb.New(at.Add(-time.Minute)), Check: true, Status: 429},
				}}},
			second: {{ClientId: second.client, Name: "second-only", Url: sensitive, State: "broken",
				LastStatus: 403, Waiting: 17}},
		},
		seen: make(chan androidGrantWakeRead, 10), release: release,
	}
	rs.SetDoorbells(d)
	invoke := func(ownerID, deviceID, grantID, clientID string) ([]byte, string, string) {
		payload, _ := json.Marshal(map[string]string{
			"owner": ownerID, "device": deviceID, "grantId": grantID, "clientId": clientID,
		})
		return core.InvokeUnaryJSON("AndroidListAgentWakes", payload, 15*time.Second)
	}
	verifyQuery := func(want androidGrantWakeRead) {
		t.Helper()
		select {
		case got := <-d.seen:
			if got != want {
				t.Fatalf("wake query went to %+v, want %+v", got, want)
			}
		case <-ctx.Done():
			t.Fatal("no scoped wake query reached the signed relay")
		}
	}
	assertNotQueried := func() {
		t.Helper()
		select {
		case got := <-d.seen:
			t.Fatalf("unauthorized or extra request reached doorbells: %+v", got)
		default:
		}
	}
	reject := func(out []byte, code, detail, want string) {
		t.Helper()
		if out != nil || code != want || bytes.Contains([]byte(detail), []byte(sensitive)) {
			t.Fatalf("expected %s without a payload or response details, got %q (%s), payload present=%t",
				want, code, detail, out != nil)
		}
	}
	type ring struct {
		At     time.Time
		Check  bool
		As     string
		Status int32
	}
	type wake struct {
		Name       string
		State      string
		LastRingAt time.Time
		LastStatus int32
		Waiting    int
		Recent     []ring
	}
	read := func(grant *localv1.ApproveClientPairingResponse, key androidGrantWakeRead, doorbells bool) []wake {
		t.Helper()
		out, code, detail := invoke(first.owner, status.GetDeviceKeyId(), grant.GetGrantId(), key.client)
		if code != "" {
			t.Fatalf("could not read the reviewed wake history: %s (%s)", code, detail)
		}
		if doorbells {
			verifyQuery(key)
		}
		assertNotQueried()
		for _, forbidden := range []string{sensitive, "secret-bearing", `"url"`, `"reason"`, `"authorization"`, `"signingSecret"`} {
			if bytes.Contains(out, []byte(forbidden)) {
				t.Fatal("wake history leaked a webhook destination or confidential error details")
			}
		}
		var review struct {
			GrantID, ClientID string
			Wakes             []wake
		}
		var fields map[string]json.RawMessage
		if json.Unmarshal(out, &review) != nil || json.Unmarshal(out, &fields) != nil ||
			len(fields) != 3 || review.GrantID != grant.GetGrantId() ||
			review.ClientID != key.client || review.Wakes == nil {
			t.Fatal("response did not contain exactly the bound wake history")
		}
		return review.Wakes
	}

	got := read(selected, first, true)
	if len(got) != 1 || got[0].Name != "" || got[0].Waiting != 4 || got[0].State != "on" ||
		got[0].LastStatus != 204 || !got[0].LastRingAt.Equal(at) ||
		!slices.Equal(got[0].Recent, []ring{
			{At: at, As: "reports", Status: 204},
			{At: at.Add(-time.Minute), Check: true, Status: 429},
		}) {
		t.Fatalf("selected agent's summary and ordered results did not survive the relay: %+v", got)
	}
	got = read(other, second, true)
	if len(got) != 1 || got[0].Name != "second-only" || got[0].Waiting != 17 || got[0].State != "broken" ||
		got[0].LastStatus != 403 || !got[0].LastRingAt.IsZero() || len(got[0].Recent) != 0 {
		t.Fatalf("same-label agent did not keep its separate state: %+v", got)
	}
	if got := read(unconfigured, androidGrantWakeRead{first.owner, unconfigured.GetClientId()}, true); len(got) != 0 {
		t.Fatal("agent without a doorbell must read back an explicit empty history")
	}
	d.foreign.Store(true)
	out, code, detail := invoke(first.owner, status.GetDeviceKeyId(), selected.GetGrantId(), first.client)
	reject(out, code, detail, "unavailable")
	verifyQuery(first)
	assertNotQueried()

	out, code, detail = invoke(first.owner, status.GetDeviceKeyId(), selected.GetGrantId(), second.client)
	reject(out, code, detail, "failed_precondition")
	out, code, detail = invoke(first.owner, identity.Fingerprint([]byte("wrong Android device")), selected.GetGrantId(), first.client)
	reject(out, code, detail, "failed_precondition")
	out, code, detail = invoke("o_aaaaaaaaaaaaaaaaaaaaaaaa", status.GetDeviceKeyId(), selected.GetGrantId(), first.client)
	reject(out, code, detail, "failed_precondition")
	out, code, detail = invoke(first.owner, status.GetDeviceKeyId(), selected.GetGrantId(), "")
	reject(out, code, detail, "invalid_argument")
	core.Pause()
	out, code, detail = invoke(first.owner, status.GetDeviceKeyId(), selected.GetGrantId(), first.client)
	reject(out, code, detail, "unavailable")
	assertNotQueried()
	core.Resume()

	// Revoke the exact grant while its owner-control read is in flight. The
	// relay still returns the old data; the Android method has to discard it.
	d.pause.Store(true)
	type received struct {
		out          []byte
		code, detail string
	}
	blocked := make(chan received, 1)
	go func() {
		out, code, detail := invoke(first.owner, status.GetDeviceKeyId(), selected.GetGrantId(), first.client)
		blocked <- received{out, code, detail}
	}()
	verifyQuery(first)
	call("RevokeClient", &localv1.RevokeClientRequest{GrantId: selected.GetGrantId()}, &localv1.RevokeClientResponse{})
	close(release)
	select {
	case late := <-blocked:
		reject(late.out, late.code, late.detail, "failed_precondition")
	case <-ctx.Done():
		t.Fatal("in-flight wake check did not return after the grant was revoked")
	}
	out, code, detail = invoke(first.owner, status.GetDeviceKeyId(), selected.GetGrantId(), first.client)
	reject(out, code, detail, "failed_precondition")
	assertNotQueried()
	read(other, second, true)
	rs.SetDoorbells(nil)
	if got := read(other, second, false); len(got) != 0 {
		t.Fatal("the relay without doorbells should keep the exact agent scope and expose no history")
	}
	if d.mutated.Load() != 0 {
		t.Fatal("reading wake history attempted to check or modify a webhook")
	}
}
