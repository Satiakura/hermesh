package owner

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"reflect"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/types/known/timestamppb"

	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/her/v1/herv1connect"
	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	relayv1 "github.com/hermeshai/hermesh/gen/go/hermesh/relay/v1"
	"github.com/hermeshai/hermesh/pkg/identity"
	"github.com/hermeshai/hermesh/pkg/relay"
	"github.com/hermeshai/hermesh/pkg/transport"
)

const androidSearchPrivate = "FIXTURE_PRIVATE_SEARCH_METADATA"

type androidWebSearchSide struct {
	herv1connect.UnimplementedHerServiceHandler
	mu                              sync.Mutex
	enabled, loseWrite, failedProbe bool
	version                         int
	order, disabled, calls, writes  []string
	keyProvenance                   map[string]string
}

func (s *androidWebSearchSide) Call(_ context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	call := req.GetRequest()
	method := call.GetMethod()
	s.calls = append(s.calls, method)
	refuse := func() (*herv1.CallResponse, error) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("unexpected search fixture operation"))
	}
	parse := func(v any) bool { return json.Unmarshal(call.GetParams(), v) == nil }
	is := func(want map[string]any) bool {
		var got map[string]any
		return parse(&got) && reflect.DeepEqual(got, want)
	}
	version := fmt.Sprintf("%016x", s.version)
	var result any
	switch method {
	case "web_search/status":
		if !is(map[string]any{}) {
			return refuse()
		}
		var sources []any
		for _, id := range s.order {
			needs := "key"
			switch id {
			case "parallel":
				needs = "nothing"
			case "deepseek":
				needs = "account"
			}
			key := "saved"
			if s.keyProvenance != nil {
				key = s.keyProvenance[id]
			}
			row := map[string]any{
				"id": id, "name": map[string]string{"exa": "Exa", "brave": "Brave"}[id],
				"enabled": !slices.Contains(s.disabled, id), "configured": key != "" || needs == "nothing", "needs": needs,
				"key_env": androidSearchPrivate, "key_url": "https://example.invalid/" + androidSearchPrivate,
				"api_key": androidSearchPrivate,
			}
			if key != "" {
				row["key"] = key
			}
			sources = append(sources, row)
		}
		result = map[string]any{"enabled": s.enabled, "current": "exa", "sources": sources}
	case "config/read":
		if !is(map[string]any{"layers": true}) {
			return refuse()
		}
		result = map[string]any{
			"layers": []any{map[string]any{"layer": "user", "writable": true, "version": version}},
			"config": map[string]any{"credentials": androidSearchPrivate},
		}
	case "config/write":
		var body map[string]json.RawMessage
		var edits []map[string]json.RawMessage
		if !parse(&body) || len(body) != 3 || string(body["layer"]) != `"user"` ||
			string(body["expected_version"]) != `"`+version+`"` ||
			json.Unmarshal(body["edits"], &edits) != nil || len(edits) != 1 || len(edits[0]) != 2 {
			return refuse()
		}
		var key string
		if json.Unmarshal(edits[0]["key_path"], &key) != nil {
			return refuse()
		}
		switch key {
		case "web_search.enabled":
			var value *bool
			if json.Unmarshal(edits[0]["value"], &value) != nil || value == nil {
				return refuse()
			}
			if !s.loseWrite {
				s.enabled = *value
			}
		case "web_search.disabled", "web_search.order":
			var value []string
			if json.Unmarshal(edits[0]["value"], &value) != nil {
				return refuse()
			}
			if !s.loseWrite {
				if key == "web_search.disabled" {
					s.disabled = value
				} else {
					s.order = value
				}
			}
		default:
			return refuse()
		}
		s.writes = append(s.writes, key)
		s.version++
		result = map[string]any{"status": "ok", "file": androidSearchPrivate}
	case "web_search/test":
		if !is(map[string]any{"source": "exa"}) {
			return refuse()
		}
		if s.failedProbe {
			result = map[string]any{"ok": false, "count": 0, "error": androidSearchPrivate}
		} else {
			result = map[string]any{"ok": true, "count": 3, "elapsed_ms": 20}
		}
	default:
		return refuse()
	}
	data, err := json.Marshal(result)
	if err != nil {
		return nil, err
	}
	return &herv1.CallResponse{Response: &herv1.Response{Result: data}}, nil
}

func TestAndroidHerWebSearchKeyProvenanceIsSanitized(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
	t.Cleanup(cancel)
	side := &androidWebSearchSide{
		enabled: true, order: []string{"exa", "brave", "parallel", "deepseek", "new-source"},
		keyProvenance: map[string]string{"exa": "saved", "brave": "env", "new-source": androidSearchPrivate},
	}
	d, target := androidWebSearchRelay(t, ctx, side)
	status, err := d.ReadMobileHerWebSearch(ctx, target)
	if err != nil {
		t.Fatalf("could not read source provenance over the paired relay: %v", err)
	}
	states := make(map[string]string)
	for _, source := range status.Sources {
		states[source.ID] = source.KeyState
	}
	if !reflect.DeepEqual(states, map[string]string{
		"exa": "saved", "brave": "env", "parallel": "none", "deepseek": "account", "new-source": "unknown",
	}) {
		t.Fatal("search sources did not distinguish saved, host-managed, model-account, missing, and unknown keys")
	}
	data, err := json.Marshal(status)
	if err != nil || strings.Contains(string(data), androidSearchPrivate) ||
		strings.Contains(string(data), "https://") || strings.Contains(string(data), "key_env") {
		t.Fatal("search key provenance exposed private host details")
	}
}

// Register a synthetic search service as an ordinary authenticated execution
// host. The owner uses the actual relay and the normal end-to-end TLS/H2 tunnel.
func androidWebSearchRelay(t *testing.T, ctx context.Context, side herv1connect.HerServiceHandler) (*Device, MobileHerModelTarget) {
	mux := http.NewServeMux()
	mux.Handle(herv1connect.NewHerServiceHandler(side))
	return androidOwnerSignedRelay(t, ctx, mux)
}

func androidOwnerSignedRelay(t *testing.T, ctx context.Context, mux *http.ServeMux) (*Device, MobileHerModelTarget) {
	t.Helper()
	log := slog.New(slog.DiscardHandler)
	key := func() *identity.SoftwareKey {
		k, err := identity.GenerateKey()
		if err != nil {
			t.Fatal(err)
		}
		return k
	}
	root, device, host := key(), key(), key()
	rootPub, hostPub := identity.MarshalPublicKey(root.Public()), identity.MarshalPublicKey(host.Public())
	target := MobileHerModelTarget{
		Owner: identity.OwnerID(rootPub), Device: identity.KeyID(root.Public()), Machine: identity.MachineID(hostPub),
	}
	rootCert, err := identity.Sign(&identityv1.RootCert{OwnerId: target.Owner, Version: 1, IssuedAt: timestamppb.Now(),
		RootKeys: []*identityv1.RootKey{{PublicKey: rootPub}}}, root)
	if err != nil {
		t.Fatal(err)
	}
	chain := &identityv1.RootChain{Certs: []*identityv1.Signed{rootCert}}
	devCert, err := identity.Sign(&identityv1.OwnerDeviceCert{OwnerId: target.Owner,
		DevicePublicKey: identity.MarshalPublicKey(device.Public()), IssuedAt: timestamppb.Now()}, root)
	if err != nil {
		t.Fatal(err)
	}
	hostCert, err := identity.Sign(&identityv1.MachineCert{OwnerId: target.Owner, MachineId: target.Machine,
		MachinePublicKey: hostPub, IssuedAt: timestamppb.Now()}, root)
	if err != nil {
		t.Fatal(err)
	}
	backend, err := relay.OpenStore(filepath.Join(t.TempDir(), "relay.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = backend.Close() })
	if err := backend.SaveClaim(target.Owner, chain, devCert); err != nil {
		t.Fatal(err)
	}
	if err := backend.PutMachineCert(target.Owner, target.Machine, hostCert); err != nil {
		t.Fatal(err)
	}
	rs, err := relay.New(relay.Config{Backend: backend, Logger: log})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = rs.Close() })
	server := httptest.NewTLSServer(rs.Handler())
	t.Cleanup(server.Close)
	hostCreds := func() *identityv1.Credentials {
		return &identityv1.Credentials{RootChain: chain, Subject: &identityv1.Credentials_MachineCert{MachineCert: hostCert}}
	}
	dialer := &transport.Dialer{RelayURL: server.URL, Role: relayv1.Role_ROLE_MACHINE, Key: host,
		Credentials: hostCreds, HTTPClient: server.Client()}
	conn, err := dialer.Dial(ctx)
	if err != nil {
		t.Fatal(err)
	}
	trust := identity.NewTrust(target.Owner)
	if _, err := trust.AcceptRootChain(chain); err != nil {
		t.Fatal(err)
	}
	done := make(chan struct{})
	go func() {
		defer close(done)
		for {
			raw, header, err := conn.AcceptStream()
			if err != nil {
				return
			}
			if header.GetKind() != relayv1.StreamKind_STREAM_KIND_TUNNEL {
				raw.Close()
				continue
			}
			go func() {
				defer raw.Close()
				secure, _, err := transport.ServerHandshake(ctx, raw, host.CryptoSigner(), hostCreds, trust, func(sub *identity.Subject) error {
					if sub.Kind != identity.SubjectOwnerDevice || sub.ID != target.Owner || identity.KeyID(sub.PublicKey) != identity.KeyID(device.Public()) {
						return errors.New("unexpected enrolled device")
					}
					return nil
				})
				if err == nil {
					transport.ServeH2(ctx, secure, mux)
				}
			}()
		}
	}()
	t.Cleanup(func() { _ = conn.Close(); <-done })
	d, err := Open(Config{DataDir: t.TempDir(), NoLocalMachine: true, HTTPClient: server.Client(), Logger: log})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(d.Close)
	if err := d.owner().saveIdentity(target.Owner, server.URL, rootPub, chain, device, devCert, ""); err != nil {
		t.Fatal(err)
	}
	return d, target
}

func TestAndroidHerWebSearchUsesScopedRelayAndReadback(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
	t.Cleanup(cancel)
	side := &androidWebSearchSide{enabled: true, version: 1, order: []string{"exa", "brave"}}
	d, target := androidWebSearchRelay(t, ctx, side)
	for _, change := range []func(*MobileHerModelTarget){
		func(s *MobileHerModelTarget) { s.Owner = identity.OwnerID([]byte("other owner")) },
		func(s *MobileHerModelTarget) { s.Device = strings.Repeat("z", 52) },
		func(s *MobileHerModelTarget) { s.Machine = identity.MachineID([]byte("other machine")) },
	} {
		wrong := target
		change(&wrong)
		if _, err := d.ReadMobileHerWebSearch(ctx, wrong); err == nil {
			t.Fatal("an unchecked workspace, device or machine read search settings")
		}
	}
	side.mu.Lock()
	unexpected := len(side.calls)
	side.mu.Unlock()
	if unexpected != 0 {
		t.Fatal("an unchecked scope reached the assistant over the relay")
	}
	checkPublic := func(v any) []byte {
		t.Helper()
		data, err := json.Marshal(v)
		if err != nil || strings.Contains(string(data), androidSearchPrivate) || strings.Contains(string(data), "https://") {
			t.Fatal("search settings contained private or unvalidated metadata")
		}
		return data
	}
	status, err := d.ReadMobileHerWebSearch(ctx, target)
	if err != nil {
		t.Fatalf("could not load search status over the paired relay: %v", err)
	}
	var statusJSON struct {
		Enabled bool
		Current string
		Sources []struct{ ID string }
	}
	if err := json.Unmarshal(checkPublic(status), &statusJSON); err != nil || !statusJSON.Enabled ||
		statusJSON.Current != "exa" || len(statusJSON.Sources) != 2 || statusJSON.Sources[1].ID != "brave" {
		t.Fatal("global status, in-use service or configured order was lost")
	}
	probe, err := d.TestMobileHerWebSearchProvider(ctx, target, "exa")
	if err != nil {
		t.Fatal("configured provider test failed")
	}
	var probeJSON struct {
		OK    bool
		Count int
	}
	if err := json.Unmarshal(checkPublic(probe), &probeJSON); err != nil || !probeJSON.OK || probeJSON.Count != 3 {
		t.Fatal("the selected provider test did not return its bounded result")
	}
	if _, err := d.TestMobileHerWebSearchProvider(ctx, target, "unlisted"); err == nil {
		t.Fatal("an unlisted provider was accepted")
	}
	side.mu.Lock()
	side.failedProbe = true
	side.mu.Unlock()
	failed, err := d.TestMobileHerWebSearchProvider(ctx, target, "exa")
	if err != nil {
		t.Fatal("a failed provider search did not return diagnostics")
	}
	var failedJSON struct {
		OK    bool
		Error string
	}
	if err := json.Unmarshal(checkPublic(failed), &failedJSON); err != nil || failedJSON.OK || failedJSON.Error != "unknown" {
		t.Fatal("the provider error was not reduced to a generic result")
	}
	if _, err := d.SetMobileHerWebSearchProvider(ctx, target, "brave", false); err != nil {
		t.Fatalf("could not update the selected provider: %v", err)
	}
	if _, err := d.SetMobileHerWebSearchProvider(ctx, target, "brave", false); err != nil {
		t.Fatalf("an already-disabled provider did not remain disabled: %v", err)
	}
	if _, err := d.MoveMobileHerWebSearchProvider(ctx, target, "brave", "up"); err != nil {
		t.Fatalf("could not reorder the selected provider: %v", err)
	}
	if _, err := d.SetMobileHerWebSearchEnabled(ctx, target, false); err != nil {
		t.Fatalf("could not turn off search: %v", err)
	}
	side.mu.Lock()
	actualState := !side.enabled && slices.Equal(side.order, []string{"brave", "exa"}) &&
		slices.Equal(side.disabled, []string{"brave"})
	writeKeys := slices.Clone(side.writes)
	callOrder := slices.Clone(side.calls)
	side.loseWrite = true
	side.mu.Unlock()
	if !actualState || !slices.Equal(writeKeys, []string{"web_search.disabled", "web_search.order", "web_search.enabled"}) {
		t.Fatal("the writes did not change exactly the three allowed leaves")
	}
	for i, method := range callOrder {
		if method == "config/write" && (i < 2 || i+1 == len(callOrder) ||
			!slices.Equal(callOrder[i-2:i+2], []string{"config/read", "web_search/status", "config/write", "web_search/status"})) {
			t.Fatal("a write lacked its user config version, fresh status, or readback")
		}
	}
	if _, err := d.SetMobileHerWebSearchEnabled(ctx, target, true); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatal("the owner trusted a write acknowledgement without observing the change")
	}
}
