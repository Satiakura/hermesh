package owner

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"reflect"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/her/v1/herv1connect"
	"github.com/hermeshai/hermesh/pkg/identity"
)

const androidBrowserPrivateOrigin = "https://fixture-private-site.example.invalid"

type androidHerBrowserSettingsSide struct {
	herv1connect.UnimplementedHerServiceHandler
	mu                                sync.Mutex
	control                           bool
	preferred, wildcard, origin, mode string
	reads, driftRead, version         int
	named                             map[string]string
	calls, writes                     []string
}

func (s *androidHerBrowserSettingsSide) Call(_ context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	call := req.GetRequest()
	s.calls = append(s.calls, call.GetMethod())
	invalid := func() (*herv1.CallResponse, error) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("unexpected browser fixture request"))
	}
	if req.GetConnectionId() != "" || req.GetLocale() != "en" {
		return invalid()
	}
	var out any
	switch call.GetMethod() {
	case "browser/status":
		if string(call.GetParams()) != "{}" {
			return invalid()
		}
		out = map[string]any{"embedded": true, "extension": map[string]any{"tab": androidBrowserPrivateOrigin}, "program": "/private-browser/chromium"}
	case "config/read":
		if string(call.GetParams()) != `{"layers":true}` {
			return invalid()
		}
		s.reads++
		if s.reads == s.driftRead {
			s.version++
		}
		origins := map[string]string{"browser.enabled": "user", "browser.default": "user"}
		sites := make(map[string]string)
		for k, v := range s.named {
			sites[k] = v
		}
		if s.wildcard != "" {
			sites["*"] = s.wildcard
			origins[`browser.sites."*"`] = s.origin
		}
		out = map[string]any{"config": map[string]any{
			"browser":   map[string]any{"enabled": s.control, "extension": true, "default": s.preferred, "sites": sites},
			"providers": map[string]any{"irrelevant": androidBrowserPrivateOrigin},
		}, "origins": origins, "layers": []any{
			map[string]any{"layer": "user", "version": fmt.Sprintf("%016x", s.version), "writable": true, "file": "/private-user/config.toml"},
		}}
	case "config/write":
		var body map[string]json.RawMessage
		var edits []map[string]json.RawMessage
		if json.Unmarshal(call.GetParams(), &body) != nil || len(body) != 3 ||
			string(body["layer"]) != `"user"` || string(body["expected_version"]) != fmt.Sprintf(`"%016x"`, s.version) ||
			json.Unmarshal(body["edits"], &edits) != nil || len(edits) != 1 || len(edits[0]) != 2 {
			return invalid()
		}
		var key string
		if json.Unmarshal(edits[0]["key_path"], &key) != nil {
			return invalid()
		}
		s.writes = append(s.writes, key)
		switch key {
		case "browser.enabled":
			if string(edits[0]["value"]) != "false" {
				return invalid()
			}
			s.control = false
		case "browser.default":
			if string(edits[0]["value"]) != `"builtin"` {
				return invalid()
			}
			s.preferred = "builtin"
		case `browser.sites."*"`:
			if string(edits[0]["value"]) != "null" || s.origin != "user" {
				return invalid()
			}
			s.wildcard = ""
			if s.mode == "changed-named-site" {
				delete(s.named, androidBrowserPrivateOrigin)
			}
		default:
			return invalid()
		}
		s.version++
		out = map[string]any{"status": "ok", "version": fmt.Sprintf("%016x", s.version), "file": "/private-user/config.toml"}
	default:
		return invalid()
	}
	data, err := json.Marshal(out)
	if err != nil {
		return nil, err
	}
	return &herv1.CallResponse{Response: &herv1.Response{Result: data}}, nil
}

func TestAndroidHerBrowserSettingsMakesOnlyScopedReductions(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
	t.Cleanup(cancel)
	side := &androidHerBrowserSettingsSide{control: true, preferred: "yours", wildcard: "act", origin: "user", version: 1,
		named: map[string]string{androidBrowserPrivateOrigin: "deny", "https://fixture-second.example.invalid": "navigate"}}
	d, scope := androidWebSearchRelay(t, ctx, side)
	scope.Locale = "en"
	guard := func(target MobileHerModelTarget, action, from, to string, want connect.Code) {
		t.Helper()
		got, err := d.UpdateMobileHerBrowser(ctx, target, action, from, to)
		if got != nil || connect.CodeOf(err) != want {
			t.Fatalf("unexpected outcome for rejected %s: got %s, want %s", action, connect.CodeOf(err), want)
		}
	}
	wrong := scope
	wrong.Owner = identity.OwnerID([]byte("unused owner"))
	guard(wrong, "control", "on", "off", connect.CodeFailedPrecondition)
	for _, unsafe := range [][3]string{
		{"control", "off", "on"}, {"default", "builtin", "extension"}, {"sitePolicy", "ask", "act"},
		{"browser.executable", "automatic", "/fixture-program"},
	} {
		guard(scope, unsafe[0], unsafe[1], unsafe[2], connect.CodeInvalidArgument)
	}
	side.mu.Lock()
	calls := len(side.calls)
	side.mu.Unlock()
	if calls != 0 {
		t.Fatal("unsafe or wrong-workspace actions reached the selected computer")
	}
	guard(scope, "control", "automatic", "off", connect.CodeFailedPrecondition)
	side.mu.Lock()
	side.driftRead = side.reads + 2
	side.mu.Unlock()
	guard(scope, "control", "on", "off", connect.CodeFailedPrecondition)
	side.mu.Lock()
	side.origin = "flag"
	side.mu.Unlock()
	guard(scope, "sitePolicy", "act", "ask", connect.CodeFailedPrecondition)
	side.mu.Lock()
	writes := len(side.writes)
	side.origin = "user"
	side.mu.Unlock()
	if writes != 0 {
		t.Fatal("a stale version, settings changed since review, or a non-user policy triggered a write")
	}
	apply := func(action, from, to string) *MobileHerBrowser {
		t.Helper()
		got, err := d.UpdateMobileHerBrowser(ctx, scope, action, from, to)
		if got == nil || err != nil {
			t.Fatalf("valid %s reduction failed: %v", action, err)
		}
		data, err := json.Marshal(got)
		if err != nil || strings.Contains(string(data), "https://") || strings.Contains(string(data), "/private-") {
			t.Fatal("the refreshed settings exposed a browser tab, origin or path")
		}
		return got
	}
	if got := apply("control", "on", "off"); got.Control != "off" || got.SavedControl != "off" {
		t.Fatal("the selected computer did not report browser control off")
	}
	apply("control", "off", "off") // No extra write when it is already off.
	if got := apply("default", "extension", "builtin"); got.Default != "builtin" || got.SavedDefault != "builtin" {
		t.Fatal("the selected computer did not report the built-in browser as default")
	}
	if got := apply("sitePolicy", "act", "ask"); got.SitePolicy != "ask" || got.CanAskFirst ||
		!reflect.DeepEqual(got.Exceptions, map[string]int{"deny": 1, "navigate": 1}) {
		t.Fatal("Ask first did not preserve named-site exceptions")
	}
	side.mu.Lock()
	keys, order := slices.Clone(side.writes), slices.Clone(side.calls)
	side.wildcard, side.mode = "navigate", "changed-named-site"
	side.version++
	side.mu.Unlock()
	if !slices.Equal(keys, []string{"browser.enabled", "browser.default", `browser.sites."*"`}) {
		t.Fatal("updates did not write exactly the intended config leaves once")
	}
	for i, method := range order {
		if method == "config/write" && (i < 3 || i+2 >= len(order) ||
			!slices.Equal(order[i-3:i+3], []string{"config/read", "browser/status", "config/read", "config/write", "browser/status", "config/read"})) {
			t.Fatal("a reduction missed its version preflight or live readback")
		}
	}
	guard(scope, "sitePolicy", "navigate", "ask", connect.CodeFailedPrecondition)
}
