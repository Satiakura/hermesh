package owner

import (
	"context"
	"encoding/json"
	"net"
	"net/http"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/her/v1/herv1connect"
	"github.com/hermeshai/hermesh/pkg/identity"
	"github.com/hermeshai/hermesh/pkg/transport"
)

type androidHerBrowserSide struct {
	herv1connect.UnimplementedHerServiceHandler
	calls atomic.Int32
	mode  atomic.Int32
}

func (s *androidHerBrowserSide) Call(_ context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	s.calls.Add(1)
	expected := "{}"
	if req.GetRequest().GetMethod() == "config/read" {
		expected = `{"layers":true}`
	}
	if req.ConnectionId != "" || string(req.GetRequest().GetParams()) != expected {
		return nil, connect.NewError(connect.CodeInvalidArgument, nil)
	}
	var result string
	switch req.Request.Method {
	case "browser/status":
		if s.mode.Load() == 2 {
			return &herv1.CallResponse{Response: &herv1.Response{Error: &herv1.Error{Code: -32601}}}, nil
		}
		result = `{"embedded":false,"window":true,"program":"/home/private-person/bin/chromium",
			"install":{"received":10485760,"total":20971520},"extension":{"account":"private-person@example.test",
			"instance":"browser-profile-ID","browser":"Chromium","in_use":true},
			"tabs":{"s":[{"target_id":"tab-1","url":"https://internal.example.test/?token=secret-test",
			"title":"private page","attached":true}]},"extensions":[{"account":"different account"}]}`
	case "config/read":
		if s.mode.Load() == 1 {
			return nil, connect.NewError(connect.CodeUnimplemented, nil)
		}
		result = `{"config":{"browser":{"enabled":true,"extension":true,"default":"yours",
			"sites":{"*":"navigate","https://private.example.test":"deny","http://127.0.0.1:4000":"ask",
			"https://limited.example.test":"act","invalid":"unknown"}},"providers":{"privateKey":"should-not-cross"}}}`
	default:
		return nil, connect.NewError(connect.CodePermissionDenied, nil)
	}
	return &herv1.CallResponse{Response: &herv1.Response{Result: []byte(result)}}, nil
}

// The Android projection queries a separate Her endpoint over the same
// Connect HTTP/2 tunnel and exposes no account, tab, origin or other settings.
func TestAndroidHerBrowserStatusReadsOnlySelectedComputer(t *testing.T) {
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
	machine, device := identity.MachineID([]byte("browser fixture machine")), identity.KeyID(key.Public())
	side := &androidHerBrowserSide{}
	mux := http.NewServeMux()
	mux.Handle(herv1connect.NewHerServiceHandler(side))
	a, b := net.Pipe()
	go transport.ServeH2(ctx, a, mux)
	h2, err := transport.NewH2Client(b)
	if err != nil {
		t.Fatal(err)
	}
	defer h2.Close()
	o.herReach = func(_ context.Context, machineID string) (herMachine, error) {
		if machineID != machine {
			return nil, connect.NewError(connect.CodeNotFound, nil)
		}
		return herRemote{her: herv1connect.NewHerServiceClient(h2, "https://her-machine", transport.ClientNoCompression)}, nil
	}
	for _, scoped := range [][3]string{
		{o.ownerID, strings.Repeat("a", 52), machine},
		{identity.OwnerID([]byte("other workspace")), device, machine},
		{o.ownerID, device, identity.MachineID([]byte("other computer"))},
	} {
		if _, err := d.ReadMobileHerBrowser(ctx, scoped[0], scoped[1], scoped[2]); err == nil {
			t.Fatal("a different workspace, device or computer obtained status")
		}
	}
	if side.calls.Load() != 0 {
		t.Fatal("invalid selection reached Her")
	}
	status, err := d.ReadMobileHerBrowser(ctx, o.ownerID, device, machine)
	if err != nil {
		t.Fatal(err)
	}
	if status.Control != "on" || status.Default != "extension" || status.Extension != "in_use" ||
		status.Program != "chromium" || !status.Window || status.Install == nil || status.Install.Received != 10485760 ||
		status.SitePolicy != "navigate" || len(status.Exceptions) != 3 || status.Exceptions["deny"] != 1 {
		t.Fatalf("unexpected projection: %+v", status)
	}
	if side.calls.Load() != 2 {
		t.Fatalf("settings read made %d remote calls", side.calls.Load())
	}
	data, err := json.Marshal(status)
	if err != nil {
		t.Fatal(err)
	}
	for _, private := range []string{"private", "profile-ID", "https:", "127.0.0.1", "token", "/home/", "tab-", "providers"} {
		if strings.Contains(string(data), private) {
			t.Fatalf("private source data crossed the Android boundary: %q", private)
		}
	}
	side.mode.Store(1)
	if partial, err := d.ReadMobileHerBrowser(ctx, o.ownerID, device, machine); err != nil ||
		partial.Control != "unknown" || partial.SitePolicy != "unknown" || partial.Extension != "connected" {
		t.Fatalf("unknown settings were guessed: %+v (%v)", partial, err)
	}
	side.mode.Store(2)
	if _, err := d.ReadMobileHerBrowser(ctx, o.ownerID, device, machine); connect.CodeOf(err) != connect.CodeUnimplemented {
		t.Fatalf("older host did not report missing browser support: %v", err)
	}
}
