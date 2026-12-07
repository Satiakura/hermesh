package owner

import (
	"context"
	"encoding/json"
	"fmt"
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

type androidHerModelsSide struct {
	herv1connect.UnimplementedHerServiceHandler
	modelCalls, subscriptionCalls atomic.Int32
	writes                        atomic.Int32
	old, shown, lostUpdate        atomic.Bool
}

func (s *androidHerModelsSide) Call(_ context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	if req.ConnectionId != "" || req.GetLocale() != "zh-CN" ||
		req.Request.Method != "models/show" && string(req.GetRequest().GetParams()) != "{}" {
		return nil, connect.NewError(connect.CodeInvalidArgument, nil)
	}
	var result string
	switch req.Request.Method {
	case "models/list":
		s.modelCalls.Add(1)
		shown := s.shown.Load()
		count := 1
		if shown {
			count++
		}
		result = fmt.Sprintf(`{"providers":[
		  {"id":"fixture","auth":"api_key","name":"Fixture Provider","names":{"zh":"模型演示"},"credential":"env",
		   "credential_source":"fixture_env_var","api_key":"fixture_key",
		   "custom":{"base_url":"https://private.example.invalid/path?query=fixture_token"},
		   "listing":{"models":4,"shown":%d,"fetched_at":"2025-01-01T00:00:00Z","error":{"message":"fixture_raw_failure"}}},
		  {"id":"plan","name":"Fixture Plan","auth":"api_key","credential":"missing","plan":{"key_url":"https://private.example.invalid"}}],
		  "defaults":{"model":"fixture/sample"},
		  "models":[
		    {"id":"fixture/sample","provider":"fixture","name":"Example Model","available":true,"shown":true},
		    {"id":"fixture/retired","provider":"fixture","name":"Retired Model","available":true,"shown":false,"deprecated":true},
		    {"id":"fixture/hidden","provider":"fixture","name":"Hidden Model","available":true,"shown":%t},
		    {"id":"fixture/unavailable","provider":"fixture","name":"Unavailable Model","available":false,"shown":false}
		  ]}`, count, shown)
	case "models/show":
		var reqBody map[string]any
		if json.Unmarshal(req.GetRequest().GetParams(), &reqBody) != nil || len(reqBody) != 2 || reqBody["model"] != "fixture/hidden" {
			return nil, connect.NewError(connect.CodePermissionDenied, nil)
		}
		shown, ok := reqBody["shown"].(bool)
		if !ok {
			return nil, connect.NewError(connect.CodeInvalidArgument, nil)
		}
		s.writes.Add(1)
		if !s.lostUpdate.Load() {
			s.shown.Store(shown)
		}
		result = `{}`
	case "chatgpt/status":
		s.subscriptionCalls.Add(1)
		if s.old.Load() {
			return &herv1.CallResponse{Response: &herv1.Response{Error: &herv1.Error{Code: -32601}}}, nil
		}
		result = `{"state":"connected","account":"private-account@example.invalid","login_id":"fixture_account_binding",
			"connection":{"connection_id":"chatgpt-api","state":"ready"},
			"authorize_url":"https://private.example.invalid/?token=fixture_token","message":"fixture_raw_failure"}`
	default:
		return nil, connect.NewError(connect.CodePermissionDenied, nil)
	}
	return &herv1.CallResponse{Response: &herv1.Response{Result: []byte(result)}}, nil
}

func androidHerModelFixture(t *testing.T) (context.Context, *Device, MobileHerModelTarget, *androidHerModelsSide) {
	t.Helper()
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	t.Cleanup(cancel)
	d, err := Open(Config{DataDir: t.TempDir(), NoLocalMachine: true})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(d.Close)
	key, err := identity.GenerateKey()
	if err != nil {
		t.Fatal(err)
	}
	o := d.owner()
	o.ownerID, o.rootPub = identity.OwnerID(identity.MarshalPublicKey(key.Public())), key.Public()
	target := MobileHerModelTarget{
		Owner: o.ownerID, Device: identity.KeyID(key.Public()),
		Machine: identity.MachineID([]byte("model provider fixture computer")), Locale: "zh-CN",
	}
	side := &androidHerModelsSide{}
	mux := http.NewServeMux()
	mux.Handle(herv1connect.NewHerServiceHandler(side))
	a, b := net.Pipe()
	go transport.ServeH2(ctx, a, mux)
	h2, err := transport.NewH2Client(b)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { h2.Close() })
	o.herReach = func(_ context.Context, machine string) (herMachine, error) {
		if machine != target.Machine {
			return nil, connect.NewError(connect.CodeNotFound, nil)
		}
		return herRemote{her: herv1connect.NewHerServiceClient(h2, "https://her-machine", transport.ClientNoCompression),
			forget: func() {}}, nil
	}
	return ctx, d, target, side
}

func TestAndroidHerModelProvidersReadOnlyProjectionUsesSelectedMachine(t *testing.T) {
	ctx, d, target, side := androidHerModelFixture(t)
	for _, wrong := range []MobileHerModelTarget{
		{Owner: identity.OwnerID([]byte("other workspace")), Device: target.Device, Machine: target.Machine},
		{Owner: target.Owner, Device: strings.Repeat("a", 52), Machine: target.Machine},
		{Owner: target.Owner, Device: target.Device, Machine: identity.MachineID([]byte("other machine"))},
	} {
		if _, err := d.ReadMobileHerModels(ctx, wrong); err == nil {
			t.Fatal("a different workspace, device, or computer read model status")
		}
	}
	if side.modelCalls.Load()+side.subscriptionCalls.Load() != 0 {
		t.Fatal("the wrong trusted scope reached Her")
	}
	status, err := d.ReadMobileHerModels(ctx, target)
	if err != nil {
		t.Fatal(err)
	}
	if status.Subscription != "connected" || status.SubscriptionCanSignIn || len(status.Providers) != 2 ||
		side.modelCalls.Load() != 1 || side.subscriptionCalls.Load() != 1 {
		t.Fatalf("the projected catalog or subscription is unavailable: %+v", status)
	}
	p := status.Providers[0]
	if p.Name != "模型演示" || p.Credential != "env" || p.Kind != "custom" ||
		p.Total != 4 || p.Shown != 1 || p.Refresh != "failed" || p.FetchedAt != 1735689600000 ||
		p.ModelsOmitted || len(p.Models) != 4 || !p.Models[0].Default || !p.Models[0].Available ||
		p.Models[1].Shown || !p.Models[1].Deprecated || status.Providers[1].Kind != "plan" ||
		p.Models[0].VisibilityRef != "" || p.Models[1].VisibilityRef != "" || p.Models[3].VisibilityRef != "" ||
		len(p.Models[2].VisibilityRef) != 64 {
		t.Fatalf("unexpected provider diagnostics: %+v", p)
	}
	data, err := json.Marshal(status)
	if err != nil {
		t.Fatal(err)
	}
	for _, excluded := range []string{
		"private.example.invalid", "fixture_env_var", "fixture_key", "fixture_token",
		"fixture_raw_failure", "private-account", "fixture_account_binding", "fixture/sample",
	} {
		if strings.Contains(string(data), excluded) {
			t.Fatal("the result exposed excluded metadata")
		}
	}
	side.old.Store(true)
	if status, err = d.ReadMobileHerModels(ctx, target); err != nil || status.Subscription != "unsupported" ||
		len(status.Providers) != 2 {
		t.Fatalf("missing optional subscription status must not hide known model providers: %v", err)
	}
}

func TestAndroidHerModelVisibilityUsesFreshCatalogAndReadback(t *testing.T) {
	ctx, d, target, side := androidHerModelFixture(t)
	catalog, err := d.ReadMobileHerModels(ctx, target)
	if err != nil {
		t.Fatal(err)
	}
	ref := catalog.Providers[0].Models[2].VisibilityRef
	wrong := target
	wrong.Machine = identity.MachineID([]byte("other model visibility computer"))
	wrongOwner, wrongDevice := target, target
	wrongOwner.Owner = identity.OwnerID([]byte("other visibility workspace"))
	wrongDevice.Device = strings.Repeat("a", 52)
	for _, tc := range []struct {
		target MobileHerModelTarget
		ref    string
		want   connect.Code
	}{
		{wrong, ref, connect.CodeNotFound},
		{wrongOwner, ref, connect.CodeFailedPrecondition},
		{wrongDevice, ref, connect.CodeFailedPrecondition},
		{target, (mobileHerModelWire{Provider: "fixture", ID: "fixture/hidden"}).visibilityRef(wrong), connect.CodeFailedPrecondition},
		{target, (mobileHerModelWire{Provider: "fixture", ID: "fixture/sample"}).visibilityRef(target), connect.CodeFailedPrecondition},
		{target, (mobileHerModelWire{Provider: "fixture", ID: "fixture/retired"}).visibilityRef(target), connect.CodeFailedPrecondition},
		{target, (mobileHerModelWire{Provider: "fixture", ID: "fixture/unavailable"}).visibilityRef(target), connect.CodeFailedPrecondition},
	} {
		if err := d.SetMobileHerModelVisibility(ctx, tc.target, tc.ref, false, true); connect.CodeOf(err) != tc.want {
			t.Fatalf("invalid scoped visibility was accepted: %v", err)
		}
	}
	if side.writes.Load() != 0 {
		t.Fatal("an ineligible or selector-mismatched model was written")
	}
	before := side.modelCalls.Load()
	if err := d.SetMobileHerModelVisibility(ctx, target, ref, false, true); err != nil || !side.shown.Load() ||
		side.writes.Load() != 1 || side.modelCalls.Load() != before+2 {
		t.Fatalf("the visibility update did not read, change, and read back the selected model: %v", err)
	}
	if err := d.SetMobileHerModelVisibility(ctx, target, ref, false, true); connect.CodeOf(err) != connect.CodeFailedPrecondition ||
		side.writes.Load() != 1 {
		t.Fatalf("stale confirmation issued a second update: %v", err)
	}
	side.lostUpdate.Store(true)
	if err := d.SetMobileHerModelVisibility(ctx, target, ref, true, false); connect.CodeOf(err) != connect.CodeFailedPrecondition ||
		!side.shown.Load() {
		t.Fatalf("write reply was trusted without catalog readback: %v", err)
	}
}
