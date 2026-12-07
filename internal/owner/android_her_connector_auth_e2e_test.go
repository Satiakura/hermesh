package owner

import (
	"context"
	"encoding/json"
	"net"
	"net/http"
	"net/url"
	"sync/atomic"
	"testing"
	"time"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/her/v1/herv1connect"
	"github.com/hermeshai/hermesh/pkg/identity"
	"github.com/hermeshai/hermesh/pkg/transport"
)

const androidOAuthID = "12345678-1234-4234-8234-123456789abc"
const androidOAuthResource = "https://workspace.example.test/mcp"

type androidHerOAuthSide struct {
	herv1connect.UnimplementedHerServiceHandler
	login, exchange, logout atomic.Int32
	changed                 atomic.Bool
}

func (s *androidHerOAuthSide) Call(_ context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	var params map[string]string
	if req.ConnectionId != "" || json.Unmarshal(req.Request.Params, &params) != nil {
		return nil, connect.NewError(connect.CodeInvalidArgument, nil)
	}
	var response any = struct{}{}
	switch req.Request.Method {
	case "mcp/list":
		resource := androidOAuthResource
		if s.changed.Load() {
			resource += "/changed"
		}
		response = map[string]any{"servers": []map[string]any{{"name": "tracker", "enabled": true,
			"layer": "user", "summary": resource, "transport": "http", "auth": "oauth"}}}
	case "mcp/login":
		if len(params) != 2 || params["name"] != "tracker" || params["redirect_uri"] == "" {
			return nil, connect.NewError(connect.CodeInvalidArgument, nil)
		}
		s.login.Add(1)
		q := url.Values{"resource": {androidOAuthResource}, "redirect_uri": {params["redirect_uri"]}, "state": {"synthetic-state"},
			"response_type": {"code"}, "code_challenge_method": {"S256"}, "code_challenge": {"synthetic-challenge"}}
		response = map[string]string{"authorize_url": "https://id.example.test/authorize?" + q.Encode(), "login_id": androidOAuthID}
	case "mcp/login_complete":
		if len(params) != 4 || params["login_id"] != androidOAuthID || params["state"] != "synthetic-state" ||
			params["code"] != "synthetic-code" || params["iss"] != "https://id.example.test" {
			return nil, connect.NewError(connect.CodeInvalidArgument, nil)
		}
		s.exchange.Add(1)
	case "mcp/logout":
		if len(params) != 1 || params["name"] != "tracker" {
			return nil, connect.NewError(connect.CodeInvalidArgument, nil)
		}
		s.logout.Add(1)
	default:
		return nil, connect.NewError(connect.CodeUnimplemented, nil)
	}
	result, _ := json.Marshal(response)
	return &herv1.CallResponse{Response: &herv1.Response{Result: result}}, nil
}

// Run the Android connector authorization against Her's real tunnel API and
// an actual phone-local browser callback, with no external identity server.
func TestAndroidHerConnectorOAuthUsesBoundBrowserCallback(t *testing.T) {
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
	ownerID := identity.OwnerID(identity.MarshalPublicKey(key.Public()))
	machineID := identity.MachineID([]byte("android OAuth fixture machine"))
	o := d.owner()
	o.ownerID, o.rootPub = ownerID, key.Public()
	side := &androidHerOAuthSide{}
	mux := http.NewServeMux()
	mux.Handle(herv1connect.NewHerServiceHandler(side))
	a, b := net.Pipe()
	go transport.ServeH2(ctx, a, mux)
	h2, err := transport.NewH2Client(b)
	if err != nil {
		t.Fatal(err)
	}
	defer h2.Close()
	o.herReach = func(_ context.Context, machine string) (herMachine, error) {
		if machine != machineID {
			return nil, connect.NewError(connect.CodeNotFound, nil)
		}
		return herRemote{her: herv1connect.NewHerServiceClient(h2, "https://her-machine", transport.ClientNoCompression)}, nil
	}
	view := mobileConnectorView{Name: "tracker", Enabled: true, Layer: "user",
		Summary: androidOAuthResource, Transport: "http", Auth: "oauth"}
	const fixtureMachine = "m_aaaaaaaaaaaaaaaaaaaaaaaa"
	if view.fingerprint(fixtureMachine) != "TXjAnjmvG-JgnIpM3zoysRI8aVcEaLiyVNT8phbctB8" {
		t.Fatal("connector configuration fingerprint differs from Android")
	}
	scope := view.fingerprint(machineID)
	find := func(owner, origin string) (*MobileHerConnector, error) {
		return d.FindMobileHerConnector(ctx, owner, machineID, "tracker", origin, scope)
	}
	if _, err := find(identity.OwnerID([]byte("another trusted workspace")), "https://workspace.example.test"); err == nil {
		t.Fatal("resolved a different workspace")
	}
	if _, err := find(ownerID, "https://different.example.test"); err == nil {
		t.Fatal("resolved a different connector origin")
	}
	target, err := find(ownerID, "https://workspace.example.test")
	if err != nil {
		t.Fatal(err)
	}
	begin := func() (*MobileHerConnectorLogin, string) {
		t.Helper()
		login, page, err := target.Begin(ctx, ctx)
		if err != nil {
			t.Fatal(err)
		}
		u, err := url.Parse(page)
		if err != nil || u.Host != "id.example.test" {
			t.Fatal("did not validate the provider page")
		}
		return login, u.Query().Get("redirect_uri")
	}
	browser := func(redirect, state string, want int) {
		t.Helper()
		query := url.Values{"state": {state}, "code": {"synthetic-code"}, "iss": {"https://id.example.test"}}
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, redirect+"?"+query.Encode(), nil)
		if err != nil {
			t.Fatal(err)
		}
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		if resp.StatusCode != want {
			t.Fatalf("callback status %d, want %d", resp.StatusCode, want)
		}
	}
	login, redirect := begin()
	browser(redirect, "a different state", http.StatusNotFound)
	browser(redirect, "synthetic-state", http.StatusOK)
	browser(redirect, "synthetic-state", http.StatusNotFound)
	if pending, err := login.Wait(ctx); pending || err != nil || side.exchange.Load() != 1 {
		t.Fatalf("OAuth callback did not complete once: %v, %v", pending, err)
	}
	old, err := url.Parse(redirect)
	if err != nil {
		t.Fatal(err)
	}
	login, redirect = begin()
	next, err := url.Parse(redirect)
	if err != nil || next.Path == old.Path {
		t.Fatal("a retry reused the previous browser callback path")
	}
	next.Path = old.Path
	browser(next.String(), "synthetic-state", http.StatusNotFound)
	browser(redirect, "synthetic-state", http.StatusOK)
	side.changed.Store(true)
	if _, err := login.Wait(ctx); err == nil || side.exchange.Load() != 1 {
		t.Fatal("the callback completed for a changed connector")
	}
	if err := target.SignOut(ctx); err == nil || side.logout.Load() != 0 {
		t.Fatal("signed out a changed connector")
	}
	side.changed.Store(false)
	if err := target.SignOut(ctx); err != nil || side.logout.Load() != 1 {
		t.Fatalf("selected connector did not sign out: %v", err)
	}
}
