package owner

import (
	"context"
	"encoding/json"
	"errors"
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

const (
	androidRefreshProvider = "exact-unpublished-provider"
	androidRefreshPrivate  = "fixture-private-model-provider-config"
	refreshBefore          = "2025-01-01T00:00:00Z"
	refreshAfter           = "2025-01-02T00:00:00Z"
)

type androidHerModelRefreshSide struct {
	herv1connect.UnimplementedHerServiceHandler
	mu      sync.Mutex
	calls   []string
	mode    string
	attempt int
	listed  string
}

func (s *androidHerModelRefreshSide) Call(_ context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	call := req.GetRequest()
	method := call.GetMethod()
	s.calls = append(s.calls, method)
	bad := func() (*herv1.CallResponse, error) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("unexpected model refresh fixture call"))
	}
	if req.GetConnectionId() != "" || req.GetLocale() != "en" {
		return bad()
	}
	provider := func(id, name, auth, credential, source, fetched string, eligible bool) map[string]any {
		return map[string]any{"id": id, "name": name, "auth": auth, "credential": credential,
			"credential_source": androidRefreshPrivate, "base_url": "https://example.invalid/" + androidRefreshPrivate,
			"listing": map[string]any{"source": source, "fetched_at": fetched, "can_refresh": eligible, "models": 1, "shown": 1}}
	}
	selected := func(eligible bool, timestamp string) map[string]any {
		return provider(androidRefreshProvider, "Exact fixture", "api_key", "stored", "provider", timestamp, eligible)
	}
	var result any
	switch method {
	case "models/list":
		if string(call.GetParams()) != "{}" {
			return bad()
		}
		row := selected(s.mode != "shared", s.listed)
		listing := row["listing"].(map[string]any)
		if s.mode == "active" {
			listing["refreshing"] = true
		}
		if s.mode == "network failure" && s.attempt > 0 {
			listing["error"] = map[string]string{"message": androidRefreshPrivate}
		}
		providers := []any{row,
			provider("other", "Other listed provider", "api_key", "env", "provider", refreshBefore, true),
			provider("alias", "Shared list", "api_key", "stored", "provider", refreshBefore, false),
			provider("static", "Unsupported list", "none", "not_required", "unsupported", "", true),
			provider("managed", "Managed account", "connection", "connection", "provider", "", true),
			provider("command", "External key command", "command", "command", "provider", "", true),
			provider("missing", "Missing credential", "api_key", "missing", "provider", "", true)}
		switch {
		case s.mode == "duplicate":
			providers = append(providers, row)
		case s.mode == "removed after attempt" && s.attempt > 0:
			providers = providers[1:]
		}
		result = map[string]any{"providers": providers, "models": []any{}}
	case "chatgpt/status":
		if string(call.GetParams()) != "{}" {
			return bad()
		}
		result = map[string]any{"state": "idle"}
	case "models/refresh":
		var body map[string]any
		if json.Unmarshal(call.GetParams(), &body) != nil || len(body) != 2 ||
			body["provider"] != androidRefreshProvider || body["exact"] != true {
			return bad()
		}
		s.attempt++
		if s.mode == "host rejected change" {
			return &herv1.CallResponse{Response: &herv1.Response{Error: &herv1.Error{Code: -32602, Message: androidRefreshPrivate}}}, nil
		}
		row := selected(true, "2025-01-03T00:00:00Z")
		if s.mode == "wrong receipt" {
			row["id"] = "other"
		}
		if s.mode == "updated" {
			s.listed = refreshAfter
		}
		result = map[string]any{"providers": []any{row}, "host_details": androidRefreshPrivate}
	default:
		return bad()
	}
	raw, err := json.Marshal(result)
	if err != nil {
		return nil, err
	}
	return &herv1.CallResponse{Response: &herv1.Response{Result: raw}}, nil
}

func TestAndroidHerModelProviderRefreshUsesExactSignedRelayAndReadback(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 30*time.Second)
	defer cancel()
	host := &androidHerModelRefreshSide{listed: refreshBefore}
	d, target := androidWebSearchRelay(t, ctx, host)
	target.Locale = "en"
	catalog, err := d.ReadMobileHerModels(ctx, target)
	if err != nil || len(catalog.Providers) != 7 || !ValidMobileHerModelRefreshRef(catalog.Providers[0].RefreshRef) ||
		!ValidMobileHerModelRefreshRef(catalog.Providers[1].RefreshRef) {
		t.Fatalf("exact and differently scoped provider selectors were not listed: %v", err)
	}
	ref := catalog.Providers[0].RefreshRef
	if ref == catalog.Providers[1].RefreshRef {
		t.Fatal("separate providers received the same selector")
	}
	for _, row := range catalog.Providers[2:] {
		if row.RefreshRef != "" {
			t.Fatalf("unconfigured, shared or unsupported list was offered for %q", row.Name)
		}
	}
	if raw, _ := json.Marshal(catalog); strings.Contains(string(raw), androidRefreshPrivate) ||
		strings.Contains(string(raw), androidRefreshProvider) {
		t.Fatal("provider list exposes a raw host-only provider identifier or configuration")
	}
	verify := func(mode string, attempts int, calls ...string) {
		t.Helper()
		host.mu.Lock()
		defer host.mu.Unlock()
		if attempts != host.attempt || !slices.Equal(host.calls, calls) {
			t.Fatalf("signed host received %v / %d attempts, wanted %v / %d", host.calls, host.attempt, calls, attempts)
		}
		host.calls, host.attempt, host.mode, host.listed = nil, 0, mode, refreshBefore
	}
	rejected := func(scope MobileHerModelTarget, ref string, code connect.Code) {
		t.Helper()
		receipt, err := d.RefreshMobileHerModelProvider(ctx, scope, ref)
		if receipt != nil || err == nil || code != 0 && connect.CodeOf(err) != code ||
			strings.Contains(err.Error(), androidRefreshPrivate) {
			t.Fatalf("invalid refresh scope or receipt was accepted: status %s, wanted %s", connect.CodeOf(err), code)
		}
	}
	verify("", 0, "models/list", "chatgpt/status")
	ownerScope, deviceScope, machineScope := target, target, target
	ownerScope.Owner = identity.OwnerID([]byte("unrelated model owner"))
	deviceScope.Device = strings.Repeat("z", 52)
	machineScope.Machine = identity.MachineID([]byte("unrelated model machine"))
	rejected(ownerScope, ref, connect.CodeFailedPrecondition)
	rejected(deviceScope, ref, connect.CodeFailedPrecondition)
	rejected(machineScope, ref, 0)
	rejected(target, "https://example.invalid/other", connect.CodeInvalidArgument)
	verify("", 0)
	for _, id := range []string{"alias", "static", "managed", "command", "missing", "unknown"} {
		rejected(target, (mobileHerProviderWire{ID: id}).refreshRef(target), connect.CodeFailedPrecondition)
	}
	rejected(target, (mobileHerProviderWire{ID: androidRefreshProvider}).refreshRef(machineScope), connect.CodeFailedPrecondition)
	verify("shared", 0, "models/list", "models/list", "models/list", "models/list", "models/list", "models/list", "models/list")
	rejected(target, ref, connect.CodeFailedPrecondition)
	verify("duplicate", 0, "models/list")
	rejected(target, ref, connect.CodeFailedPrecondition)
	verify("active", 0, "models/list")
	rejected(target, ref, connect.CodeFailedPrecondition)
	verify("host rejected change", 0, "models/list")
	rejected(target, ref, connect.CodeFailedPrecondition)
	verify("wrong receipt", 1, "models/list", "models/refresh")
	rejected(target, ref, connect.CodeFailedPrecondition)
	verify("removed after attempt", 1, "models/list", "models/refresh")
	rejected(target, ref, connect.CodeFailedPrecondition)
	verify("network failure", 1, "models/list", "models/refresh", "models/list")
	assertStatus := func(state string, fetched int64) {
		t.Helper()
		receipt, err := d.RefreshMobileHerModelProvider(ctx, target, ref)
		if err != nil || receipt == nil || receipt.Refresh != state || receipt.FetchedAt != fetched || receipt.RefreshRef != ref {
			t.Fatalf("fresh selected provider readback did not show truthful state %s: %v", state, err)
		}
		if raw, _ := json.Marshal(receipt); strings.Contains(string(raw), androidRefreshPrivate) ||
			strings.Contains(string(raw), androidRefreshProvider) {
			t.Fatal("refresh returned raw provider metadata")
		}
	}
	assertStatus("failed", 1735689600000)
	verify("unchanged", 1, "models/list", "models/refresh", "models/list")
	assertStatus("known", 1735689600000) // A successful request need not change the fetched time or models.
	verify("updated", 1, "models/list", "models/refresh", "models/list")
	assertStatus("known", 1735776000000)
	verify("", 1, "models/list", "models/refresh", "models/list")
}
