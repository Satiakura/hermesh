package owner

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"net"
	"net/http"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"connectrpc.com/connect"

	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/her/v1/herv1connect"
	"github.com/hermeshai/hermesh/pkg/identity"
	"github.com/hermeshai/hermesh/pkg/transport"
)

const tokenFixtureURL = "https://connector.example.invalid:8443/mcp"

type androidHerTokenSide struct {
	herv1connect.UnimplementedHerServiceHandler
	mu                    sync.Mutex
	digest                [32]byte
	mode, slot, reference string
	calls                 []string
	persisted             bool
}

func (s *androidHerTokenSide) Call(_ context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	const version = "0000000000000001"
	method := req.GetRequest().GetMethod()
	s.calls = append(s.calls, method)
	var data struct {
		Name, Value            string
		Layer, ExpectedVersion string
		Server                 struct {
			Name, URL, Transport string
			Headers              map[string]string
		}
		Edits []struct {
			KeyPath string `json:"key_path"`
			Merge   string
			Value   struct {
				URL, Transport string
				Headers        map[string]string
			}
		}
	}
	if json.Unmarshal(req.GetRequest().GetParams(), &data) != nil || req.GetConnectionId() != "" {
		return nil, connect.NewError(connect.CodeInvalidArgument, nil)
	}
	switch method {
	case "config/read":
		config := map[string]any{}
		if s.persisted {
			config["mcp_servers"] = map[string]any{"example": map[string]any{
				"url": tokenFixtureURL, "headers": map[string]string{"Authorization": "Bearer " + s.reference},
			}}
		}
		result, _ := json.Marshal(map[string]any{"config": config,
			"layers": []any{map[string]any{"layer": "user", "writable": true, "version": version}}})
		return tokenFixtureResult(result), nil
	case "credentials/set":
		if !strings.HasPrefix(data.Name, "mcp.example.") || sha256.Sum256([]byte(data.Value)) != s.digest || s.slot != "" {
			return nil, connect.NewError(connect.CodeInvalidArgument, nil)
		}
		s.slot, s.reference = data.Name, "${credential:"+data.Name+"}"
		return tokenFixtureResult([]byte(`{}`)), nil
	case "mcp/probe":
		if data.Server.Name != "example" || data.Server.URL != tokenFixtureURL ||
			data.Server.Transport != "streamable_http" || len(data.Server.Headers) != 1 ||
			data.Server.Headers["Authorization"] != "Bearer "+s.reference {
			return nil, connect.NewError(connect.CodeInvalidArgument, nil)
		}
		if s.mode == "bad-token" {
			return tokenFixtureResult([]byte(`{"kind":"remote","transport":"streamable_http","error":"refused"}`)), nil
		}
		return tokenFixtureResult([]byte(`{"kind":"remote","transport":"streamable_http"}`)), nil
	case "config/write":
		var cas struct {
			Version string `json:"expected_version"`
		}
		_ = json.Unmarshal(req.GetRequest().GetParams(), &cas)
		if data.Layer != "user" || cas.Version != version || len(data.Edits) != 1 {
			return nil, connect.NewError(connect.CodeInvalidArgument, nil)
		}
		edit := data.Edits[0]
		if edit.KeyPath != "mcp_servers.example" || edit.Merge != "replace" || edit.Value.URL != tokenFixtureURL ||
			edit.Value.Transport != "streamable_http" || len(edit.Value.Headers) != 1 ||
			edit.Value.Headers["Authorization"] != "Bearer "+s.reference {
			return nil, connect.NewError(connect.CodeInvalidArgument, nil)
		}
		if s.mode == "conflict" {
			return &herv1.CallResponse{Response: &herv1.Response{Error: &herv1.Error{Code: -32023}}}, nil
		}
		s.persisted = true
		if s.mode == "lost-reply" {
			return nil, connect.NewError(connect.CodeUnavailable, nil)
		}
		return tokenFixtureResult([]byte(`{"status":"ok"}`)), nil
	case "credentials/delete":
		if s.slot == "" || data.Name != s.slot || s.persisted {
			return nil, connect.NewError(connect.CodeInvalidArgument, nil)
		}
		s.slot = ""
		return tokenFixtureResult([]byte(`{}`)), nil
	}
	return nil, connect.NewError(connect.CodeUnimplemented, nil)
}

func tokenFixtureResult(value []byte) *herv1.CallResponse {
	return &herv1.CallResponse{Response: &herv1.Response{Result: value}}
}

func TestAndroidHerConnectorTokenUsesBoundCASAndScopedCleanup(t *testing.T) {
	for _, scenario := range []struct {
		mode          string
		wantCalls     []string
		wantPersisted bool
	}{
		{"saved", []string{"config/read", "credentials/set", "mcp/probe", "config/write"}, true},
		{"bad-token", []string{"config/read", "credentials/set", "mcp/probe", "credentials/delete"}, false},
		{"conflict", []string{"config/read", "credentials/set", "mcp/probe", "config/write", "config/read", "credentials/delete"}, false},
		{"lost-reply", []string{"config/read", "credentials/set", "mcp/probe", "config/write", "config/read"}, true},
	} {
		t.Run(scenario.mode, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
			defer cancel()
			d, err := Open(Config{DataDir: t.TempDir(), NoLocalMachine: true})
			if err != nil {
				t.Fatal(err)
			}
			defer d.Close()
			key, err := identity.GenerateKey()
			if err != nil {
				t.Fatal(err)
			}
			o := d.owner()
			o.ownerID, o.rootPub = identity.OwnerID(identity.MarshalPublicKey(key.Public())), key.Public()
			machine := identity.MachineID([]byte("Android connector fixture machine"))
			token := []byte(randomHex(16))
			defer clear(token)
			side := &androidHerTokenSide{mode: scenario.mode, digest: sha256.Sum256(token)}
			mux := http.NewServeMux()
			mux.Handle(herv1connect.NewHerServiceHandler(side))
			a, b := net.Pipe()
			go transport.ServeH2(ctx, a, mux)
			h2, err := transport.NewH2Client(b)
			if err != nil {
				t.Fatal(err)
			}
			defer h2.Close()
			o.herReach = func(_ context.Context, target string) (herMachine, error) {
				if target != machine {
					return nil, connect.NewError(connect.CodeNotFound, nil)
				}
				return herRemote{
					her:    herv1connect.NewHerServiceClient(h2, "https://her-machine", transport.ClientNoCompression),
					forget: func() {}, // Keep the local fixture pipe available for the read after a lost reply.
				}, nil
			}
			target := MobileHerConnectorTokenTarget{Owner: o.ownerID, Device: identity.KeyID(key.Public()),
				Machine: machine, Name: "example", Address: tokenFixtureURL, Transport: "streamable_http"}
			wrong := target
			wrong.Device = "wrong-device"
			if d.AddMobileHerConnectorToken(ctx, wrong, token) == nil {
				t.Fatal("the wrong trusted device could save a connector credential")
			}
			wrong = target
			wrong.Address += "?different-target"
			if d.AddMobileHerConnectorToken(ctx, wrong, token) == nil {
				t.Fatal("an endpoint with query parameters could save a connector credential")
			}
			result := d.AddMobileHerConnectorToken(ctx, target, token)
			if (result == nil) != (scenario.mode == "saved") || result != nil && !strings.Contains(result.Error(), "connector setup") {
				t.Fatal("the operation did not return a safe success or generic failure")
			}
			side.mu.Lock()
			defer side.mu.Unlock()
			if !slices.Equal(scenario.wantCalls, side.calls) || side.persisted != scenario.wantPersisted ||
				(side.slot != "") != scenario.wantPersisted {
				t.Fatalf("unexpected connector method sequence or cleanup: %v", side.calls)
			}
		})
	}
}
