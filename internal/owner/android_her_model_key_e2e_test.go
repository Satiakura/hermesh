package owner

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/her/v1/herv1connect"
	"github.com/hermeshai/hermesh/internal/herhost"
	"github.com/hermeshai/hermesh/pkg/identity"
)

const (
	modelFixtureKey      = `fixture-verified-key\"`
	modelRejectedKey     = "fixture-rejected-key"
	modelFixturePrivate  = "fixture-private-provider-detail"
	modelFixtureProvider = "deepseek"
)

// Scoped owner transport fixture; no requests reach a real model provider.
type androidHerModelKeyHost struct {
	herv1connect.UnimplementedHerServiceHandler
	mu                                    sync.Mutex
	old, saved, unsupported, lackReadback bool
	name                                  string
	offers, additions                     int
	issued                                string
}

func (s *androidHerModelKeyHost) Call(_ context.Context, request *herv1.CallRequest) (*herv1.CallResponse, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	req := request.GetRequest()
	var params map[string]string
	if request.GetConnectionId() != "" || request.GetLocale() != "en" ||
		json.Unmarshal(req.GetParams(), &params) != nil {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New(modelFixturePrivate))
	}
	refuse := func(code connect.Code) (*herv1.CallResponse, error) {
		return nil, connect.NewError(code, errors.New(modelFixturePrivate))
	}
	var result any
	switch req.GetMethod() {
	case "models/list":
		if len(params) != 0 {
			return refuse(connect.CodeInvalidArgument)
		}
		state := "missing"
		models := []any{}
		if s.saved {
			state = "stored"
			models = append(models, map[string]any{"id": "deepseek/chat", "provider": "deepseek",
				"name": "Fixture Chat", "available": true, "shown": true})
		}
		result = map[string]any{"providers": []any{
			map[string]any{"id": "deepseek", "name": s.name, "auth": "api_key", "credential": state,
				"mobile_key_add": !s.old && !s.saved, "diagnostics": modelFixturePrivate},
			map[string]any{"id": "qwen", "name": "Local Qwen", "auth": "api_key", "credential": "missing",
				"mobile_key_add": true, "custom": map[string]string{"base_url": "https://example.invalid"}},
			map[string]any{"id": "anthropic", "name": "Host Claude", "auth": "api_key", "credential": "env",
				"mobile_key_add": true, "credential_source": modelFixturePrivate},
		}, "models": models}
	case "chatgpt/status":
		return &herv1.CallResponse{Response: &herv1.Response{Error: &herv1.Error{Code: -32601}}}, nil
	case herhost.HerModelKeyOfferMethod:
		if len(params) != 1 || params["provider"] != modelFixtureProvider || s.old || s.saved {
			return refuse(connect.CodeInvalidArgument)
		}
		if s.unsupported {
			return refuse(connect.CodeUnimplemented)
		}
		s.offers++
		s.issued = fmt.Sprintf("%064x", s.offers)
		result = map[string]string{"provider": modelFixtureProvider, "token": s.issued,
			"private": modelFixturePrivate}
	case herhost.HerModelKeyAddMethod:
		if len(params) != 3 || params["provider"] != modelFixtureProvider || params["token"] == "" ||
			params["token"] != s.issued || s.saved || s.old {
			return refuse(connect.CodeInvalidArgument)
		}
		s.issued = ""
		s.additions++
		switch params["key"] {
		case modelRejectedKey:
			return refuse(connect.CodePermissionDenied)
		case modelFixtureKey:
		default:
			return refuse(connect.CodeInvalidArgument)
		}
		s.saved = !s.lackReadback
		result = map[string]any{"provider": modelFixtureProvider, "saved": true, "verified": true,
			"models": 1, "private": modelFixturePrivate}
	default:
		return refuse(connect.CodeInvalidArgument)
	}
	wire, err := json.Marshal(result)
	if err != nil {
		return nil, err
	}
	return &herv1.CallResponse{Response: &herv1.Response{Result: wire}}, nil
}

func TestAndroidHerFirstModelKeyUsesReviewedSignedHost(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 20*time.Second)
	defer cancel()
	host := &androidHerModelKeyHost{name: "Fixture DeepSeek", old: true}
	d, target := androidWebSearchRelay(t, ctx, host)
	target.Locale = "en"
	noPrivate := func(value any) {
		t.Helper()
		wire, err := json.Marshal(value)
		if err != nil || slices.ContainsFunc([]string{"fixture-verified-key", modelRejectedKey, modelFixturePrivate,
			"https://example.invalid"}, func(private string) bool { return strings.Contains(string(wire), private) }) {
			t.Fatal("credential or private provider data in public output")
		}
	}
	status := func(addable bool, credential string) mobileHerProvider {
		t.Helper()
		catalog, err := d.ReadMobileHerModels(ctx, target)
		if err != nil || len(catalog.Providers) != 3 {
			t.Fatalf("could not read the Android model catalog: %v", err)
		}
		got := catalog.Providers[0]
		if got.Credential != credential || got.KeyAddable != addable ||
			(addable || credential == "stored") != (got.KeyRef != "") {
			t.Fatal("unexpected selected provider key state")
		}
		for _, other := range catalog.Providers[1:] {
			if other.KeyAddable || other.KeyRef != "" {
				t.Fatal("custom or host-managed provider was offered for Android key setup")
			}
		}
		noPrivate(catalog)
		return got
	}
	assertCode := func(err error, want connect.Code) {
		t.Helper()
		if err == nil || connect.CodeOf(err) != want || strings.Contains(err.Error(), modelFixturePrivate) {
			t.Fatalf("expected sanitized %s, got %s", want, connect.CodeOf(err))
		}
	}
	set := func(f func()) { host.mu.Lock(); defer host.mu.Unlock(); f() }
	status(false, "missing")
	row := mobileHerProviderWire{ID: modelFixtureProvider, Auth: "api_key", Credential: "missing", MobileKeyAdd: true}
	ref := row.keyRef(target)
	if _, err := d.PrepareMobileHerModelKey(ctx, target, ref); err == nil {
		t.Fatal("old catalog became eligible")
	}
	set(func() { host.old, host.unsupported = false, true })
	status(true, "missing")
	_, err := d.PrepareMobileHerModelKey(ctx, target, ref)
	assertCode(err, connect.CodeUnimplemented)
	set(func() { host.unsupported = false })
	offer := func() string {
		t.Helper()
		result, err := d.PrepareMobileHerModelKey(ctx, target, ref)
		if err != nil || result.KeyRef != ref || result.ProviderName != "Fixture DeepSeek" ||
			!mobileHerModelKeyRef.MatchString(result.Token) {
			t.Fatalf("could not confirm exact model provider: %v", err)
		}
		noPrivate(result)
		set(func() {
			if result.Token == host.issued {
				t.Fatal("an internal Her token was disclosed")
			}
		})
		return result.Token
	}
	add := func(token, key string) (*mobileHerModelKeyResult, error) {
		body := []byte(key)
		defer clear(body)
		return d.AddMobileHerModelKey(ctx, target, ref, token, body)
	}
	token := offer()
	wrongOwner, wrongDevice, wrongComputer, wrongLocale := target, target, target, target
	wrongOwner.Owner = identity.OwnerID([]byte("independent model workspace"))
	wrongDevice.Device = strings.Repeat("a", 52)
	wrongComputer.Machine = identity.MachineID([]byte("independent model computer"))
	wrongLocale.Locale = "zh-CN"
	for _, scope := range []MobileHerModelTarget{wrongOwner, wrongDevice, wrongComputer, wrongLocale} {
		_, err := d.AddMobileHerModelKey(ctx, scope, ref, token, []byte(modelFixtureKey))
		assertCode(err, connect.CodeFailedPrecondition)
	}
	_, err = d.AddMobileHerModelKey(ctx, target, strings.Repeat("c", 64), token, []byte(modelFixtureKey))
	assertCode(err, connect.CodeFailedPrecondition)
	canceled, stop := context.WithCancel(ctx)
	stop()
	_, err = d.AddMobileHerModelKey(canceled, target, ref, token, []byte(modelFixtureKey))
	assertCode(err, connect.CodeFailedPrecondition)
	set(func() { host.name = "Changed model provider" })
	_, err = add(token, modelFixtureKey)
	assertCode(err, connect.CodeFailedPrecondition)
	set(func() {
		if host.additions != 0 {
			t.Fatal("stale setup submitted a credential despite a scope change")
		}
		host.name = "Fixture DeepSeek"
	})
	token = offer()
	_, err = add(token, modelRejectedKey)
	assertCode(err, connect.CodePermissionDenied)
	status(true, "missing")
	_, err = add(token, modelFixtureKey)
	assertCode(err, connect.CodeFailedPrecondition)
	set(func() { host.lackReadback = true })
	_, err = add(offer(), modelFixtureKey)
	assertCode(err, connect.CodeUnavailable)
	status(true, "missing")
	set(func() { host.lackReadback = false })
	result, err := add(offer(), modelFixtureKey)
	if err != nil || result.KeyRef != ref || !result.Added || !result.Verified || result.ModelCount != 1 {
		t.Fatalf("could not save and verify reviewed model key: %v", err)
	}
	noPrivate(result)
	saved := status(false, "stored")
	if saved.KeyRef != ref || len(saved.Models) != 1 || !saved.Models[0].Available {
		t.Fatal("saved credential and available model were not read back in the exact provider")
	}
	_, err = d.PrepareMobileHerModelKey(ctx, target, ref)
	assertCode(err, connect.CodeFailedPrecondition)
	set(func() {
		if !host.saved || host.additions != 3 {
			t.Fatal("the reviewed provider did not receive exactly the expected writes")
		}
	})
}
