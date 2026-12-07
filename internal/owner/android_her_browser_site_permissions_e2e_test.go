package owner

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"maps"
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
	androidBrowserSitesPicked  = "https://exact-one.example.invalid"
	androidBrowserSitesOther   = "https://exact-two.example.invalid"
	androidBrowserSitesFlag    = "https://host-flag.example.invalid"
	androidBrowserSitesProject = "https://project-config.example.invalid"
	androidBrowserSitesPrivate = "FIXTURE_PRIVATE_BROWSER_SITE_METADATA"
)

type androidHerBrowserSitePermissionsSide struct {
	herv1connect.UnimplementedHerServiceHandler

	mu       sync.Mutex
	sites    map[string]string
	origins  map[string]string
	version  int
	fault    string
	calls    []string
	attempts int
	applied  int
	badCall  bool
}

func androidBrowserSiteKey(origin string) string   { return fmt.Sprintf("browser.sites.%q", origin) }
func androidBrowserSiteVersion(version int) string { return fmt.Sprintf("%016x", version) }

func (s *androidHerBrowserSitePermissionsSide) Call(_ context.Context, request *herv1.CallRequest) (*herv1.CallResponse, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	call := request.GetRequest()
	method := call.GetMethod()
	s.calls = append(s.calls, method)
	bad := func() (*herv1.CallResponse, error) {
		s.badCall = true
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("unexpected site permission fixture call"))
	}
	if request.GetConnectionId() != "" || request.GetLocale() != "en" {
		return bad()
	}
	var result any
	switch method {
	case "config/read":
		if string(call.GetParams()) != `{"layers":true}` {
			return bad()
		}
		result = map[string]any{
			"config": map[string]any{"browser": map[string]any{
				"sites": s.sites, "enabled": true, "default": "yours", "extension": true,
				"executable": "/private/" + androidBrowserSitesPrivate,
			}, "unrelated": androidBrowserSitesPrivate},
			"origins": s.origins,
			"layers": []any{map[string]any{
				"layer": "user", "writable": true, "version": androidBrowserSiteVersion(s.version),
				"file": "/private/" + androidBrowserSitesPrivate,
			}},
		}
	case "config/write":
		var body map[string]json.RawMessage
		var edits []map[string]json.RawMessage
		key, _ := json.Marshal(androidBrowserSiteKey(androidBrowserSitesPicked))
		if json.Unmarshal(call.GetParams(), &body) != nil || len(body) != 3 ||
			string(body["layer"]) != `"user"` || string(body["expected_version"]) != fmt.Sprintf(`"%s"`, androidBrowserSiteVersion(s.version)) ||
			json.Unmarshal(body["edits"], &edits) != nil || len(edits) != 1 || len(edits[0]) != 2 ||
			string(edits[0]["key_path"]) != string(key) || string(edits[0]["value"]) != `"ask"` {
			return bad()
		}
		s.attempts++
		s.version++
		switch s.fault {
		case "version conflict":
			// Another editor changed the version after the client's read, before this CAS.
			return &herv1.CallResponse{Response: &herv1.Response{Error: &herv1.Error{
				Code: -32023, Message: androidBrowserSitesPrivate,
			}}}, nil
		case "unapplied write":
			// The write claims success but the authoritative site state is unchanged.
		default:
			s.sites[androidBrowserSitesPicked] = "ask"
			s.applied++
		}
		result = map[string]any{"status": "ok", "version": androidBrowserSiteVersion(s.version),
			"file": "/private/" + androidBrowserSitesPrivate}
	default:
		return bad()
	}
	data, err := json.Marshal(result)
	if err != nil {
		return nil, err
	}
	return &herv1.CallResponse{Response: &herv1.Response{Result: data}}, nil
}

func TestAndroidHerBrowserSitePermissionsExactExistingSiteViaRelay(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 25*time.Second)
	t.Cleanup(cancel)
	seed := map[string]string{
		"*": "act", androidBrowserSitesPicked: "act", androidBrowserSitesOther: "navigate",
		androidBrowserSitesFlag: "act", androidBrowserSitesProject: "navigate",
		"https://already-ask.example.invalid": "ask", "https://blocked.example.invalid": "deny",
		"https://unknown-level.example.invalid": "future", "https://unsafe.example.invalid/subpath": "act",
	}
	origins := make(map[string]string)
	for origin := range seed {
		origins[androidBrowserSiteKey(origin)] = "user"
	}
	origins[androidBrowserSiteKey(androidBrowserSitesFlag)] = "flag"
	origins[androidBrowserSiteKey(androidBrowserSitesProject)] = "project"
	origins["browser.enabled"], origins["browser.default"] = "user", "user"
	side := &androidHerBrowserSitePermissionsSide{sites: maps.Clone(seed), origins: origins, version: 1}
	d, scope := androidWebSearchRelay(t, ctx, side)
	scope.Locale = "en"
	firstVersion := androidBrowserSiteVersion(1)

	revokeGuard := func(target MobileHerModelTarget, origin, expected, version string, want connect.Code) {
		t.Helper()
		got, err := d.RevokeMobileHerBrowserSitePermission(ctx, target, origin, expected, version)
		if got != nil || err == nil || (want != 0 && connect.CodeOf(err) != want) {
			t.Fatalf("unexpected rejected revoke result: status %s, wanted %s", connect.CodeOf(err), want)
		}
		if strings.Contains(err.Error(), androidBrowserSitesPrivate) {
			t.Fatal("the rejected request exposed host-only configuration metadata")
		}
	}
	for _, tc := range []struct {
		name string
		edit func(*MobileHerModelTarget)
		code connect.Code
	}{
		{"owner", func(s *MobileHerModelTarget) { s.Owner = identity.OwnerID([]byte("other owner")) }, connect.CodeFailedPrecondition},
		{"device", func(s *MobileHerModelTarget) { s.Device = strings.Repeat("z", 52) }, connect.CodeFailedPrecondition},
		{"machine", func(s *MobileHerModelTarget) { s.Machine = identity.MachineID([]byte("other machine")) }, 0},
	} {
		wrong := scope
		tc.edit(&wrong)
		if got, err := d.ListMobileHerBrowserSitePermissions(ctx, wrong); got != nil || err == nil ||
			(tc.code != 0 && connect.CodeOf(err) != tc.code) {
			t.Fatalf("wrong %s should not be able to read site permissions: %v", tc.name, err)
		}
		revokeGuard(wrong, androidBrowserSitesPicked, "act", firstVersion, tc.code)
	}
	for _, origin := range []string{"*", "*.example.invalid", "http://exact-one.example.invalid",
		"https://user@example.invalid", "https://example.invalid/path", "https://example.invalid?x=1",
		"https://example.invalid#part", `https://example.invalid"`, " https://example.invalid"} {
		revokeGuard(scope, origin, "act", firstVersion, connect.CodeInvalidArgument)
	}
	for _, policy := range []string{"", "ask", "deny", "allow"} {
		revokeGuard(scope, androidBrowserSitesPicked, policy, firstVersion, connect.CodeInvalidArgument)
	}
	revokeGuard(scope, androidBrowserSitesPicked, "act", "not-a-version", connect.CodeInvalidArgument)
	side.mu.Lock()
	preReadCalls := len(side.calls)
	side.mu.Unlock()
	if preReadCalls != 0 {
		t.Fatal("malformed or wrong-scope reads/writes reached the paired computer")
	}

	list := func(expected map[string]string, version string) {
		t.Helper()
		got, err := d.ListMobileHerBrowserSitePermissions(ctx, scope)
		if got == nil || err != nil {
			t.Fatalf("signed site-permissions listing failed: %v", err)
		}
		visible := make(map[string]string, len(got.Sites))
		for _, site := range got.Sites {
			visible[site.Origin] = site.Level
		}
		if got.Owner != scope.Owner || got.Device != scope.Device || got.Machine != scope.Machine || got.Version != version ||
			len(got.Sites) != len(expected) || !maps.Equal(visible, expected) {
			t.Fatal("the listing did not bind the exact reviewed user-owned permissive sites and version")
		}
		wire, err := json.Marshal(got)
		if err != nil || strings.Contains(string(wire), androidBrowserSitesPrivate) ||
			strings.Contains(string(wire), androidBrowserSitesFlag) || strings.Contains(string(wire), androidBrowserSitesProject) {
			t.Fatal("non-user sites or unrelated host/config metadata escaped the listing")
		}
	}
	permitted := map[string]string{androidBrowserSitesPicked: "act", androidBrowserSitesOther: "navigate"}
	list(permitted, firstVersion)
	revokeGuard(scope, androidBrowserSitesPicked, "act", androidBrowserSiteVersion(9), connect.CodeFailedPrecondition)
	revokeGuard(scope, androidBrowserSitesPicked, "navigate", firstVersion, connect.CodeFailedPrecondition)
	revokeGuard(scope, androidBrowserSitesFlag, "act", firstVersion, connect.CodeFailedPrecondition)
	revokeGuard(scope, androidBrowserSitesProject, "navigate", firstVersion, connect.CodeFailedPrecondition)
	revokeGuard(scope, "https://unsaved.example.invalid", "act", firstVersion, connect.CodeFailedPrecondition)
	side.mu.Lock()
	if side.attempts != 0 || side.badCall {
		side.mu.Unlock()
		t.Fatal("stale review, stale level, non-user origin or absent site triggered an edit")
	}
	side.fault = "version conflict"
	side.mu.Unlock()
	revokeGuard(scope, androidBrowserSitesPicked, "act", firstVersion, connect.CodeFailedPrecondition)
	secondVersion := androidBrowserSiteVersion(2)
	list(permitted, secondVersion)
	side.mu.Lock()
	side.fault = "unapplied write"
	side.mu.Unlock()
	revokeGuard(scope, androidBrowserSitesPicked, "act", secondVersion, connect.CodeFailedPrecondition)
	thirdVersion := androidBrowserSiteVersion(3)
	list(permitted, thirdVersion)

	side.mu.Lock()
	side.fault = ""
	start := len(side.calls)
	side.mu.Unlock()
	changed, err := d.RevokeMobileHerBrowserSitePermission(ctx, scope, androidBrowserSitesPicked, "act", thirdVersion)
	fourthVersion := androidBrowserSiteVersion(4)
	if changed == nil || err != nil || changed.Owner != scope.Owner || changed.Device != scope.Device ||
		changed.Machine != scope.Machine || changed.Origin != androidBrowserSitesPicked ||
		changed.Level != "ask" || changed.Version != fourthVersion {
		t.Fatalf("exact Ask-only change was not verified by the paired computer: %v", err)
	}
	side.mu.Lock()
	calls := slices.Clone(side.calls[start:])
	actual, applied, attempts, badCall := maps.Clone(side.sites), side.applied, side.attempts, side.badCall
	side.mu.Unlock()
	seed[androidBrowserSitesPicked] = "ask"
	if !maps.Equal(actual, seed) || applied != 1 || attempts != 3 || badCall ||
		!slices.Equal(calls, []string{"config/read", "config/write", "config/read"}) {
		t.Fatal("one exact Ask edit must preserve the wildcard, adjacent settings and every other site, with authoritative readback")
	}
	list(map[string]string{androidBrowserSitesOther: "navigate"}, fourthVersion)
	revokeGuard(scope, androidBrowserSitesPicked, "act", thirdVersion, connect.CodeFailedPrecondition)
	side.mu.Lock()
	defer side.mu.Unlock()
	if side.attempts != 3 || side.badCall {
		t.Fatal("a replay of the original review changed the site a second time")
	}
}
