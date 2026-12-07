package owner

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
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

type androidHerModelKeyEditHost struct {
	herv1connect.UnimplementedHerServiceHandler
	mu sync.Mutex

	legacy, custom, hideReplace, losingReceipt bool
	name, state, action, token                 string
	version, reviewedVersion, offers, updates  int
	fakeReceipt                                bool
}

func (h *androidHerModelKeyEditHost) Call(_ context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	h.mu.Lock()
	defer h.mu.Unlock()
	fail := func(code connect.Code) (*herv1.CallResponse, error) {
		return nil, connect.NewError(code, errors.New(modelFixturePrivate))
	}
	var params map[string]string
	msg := req.GetRequest()
	if req.GetConnectionId() != "" || req.GetLocale() != "en" || json.Unmarshal(msg.GetParams(), &params) != nil {
		return fail(connect.CodeInvalidArgument)
	}
	var result any
	switch msg.GetMethod() {
	case "models/list":
		if len(params) != 0 {
			return fail(connect.CodeInvalidArgument)
		}
		provider := map[string]any{
			"id": modelFixtureProvider, "name": h.name, "auth": "api_key", "credential": h.state,
			"mobile_key_add": !h.legacy && h.state == "missing", "diagnostics": modelFixturePrivate,
		}
		if !h.legacy && h.state == "stored" {
			actions := []string{"remove"}
			if !h.hideReplace {
				actions = append(actions, "replace")
			}
			provider["mobile_key_actions"] = actions
		}
		if h.custom {
			provider["custom"] = map[string]string{"base_url": "https://example.invalid"}
		}
		result = map[string]any{"providers": []any{provider, map[string]any{
			"id": "openai", "name": "State of another provider", "auth": "api_key", "credential": "missing",
			// Only a stored credential is replaceable. A lying row must not let
			// a missing credential take the place of our selected provider.
			"mobile_key_actions": []string{"replace", "remove"},
		}}, "models": []any{}}
	case "chatgpt/status":
		return &herv1.CallResponse{Response: &herv1.Response{Error: &herv1.Error{Code: -32601}}}, nil
	case herhost.HerModelKeyOfferMethod:
		action := params["action"]
		if len(params) != 2 || params["provider"] != modelFixtureProvider || !validMobileHerModelKeyEdit(action) ||
			h.legacy || h.custom || h.state != "stored" || action == "replace" && h.hideReplace {
			return fail(connect.CodeInvalidArgument)
		}
		h.offers++
		h.action, h.token, h.reviewedVersion = action, fmt.Sprintf("%064x", h.offers), h.version
		result = map[string]string{"provider": modelFixtureProvider, "action": action, "token": h.token, "details": modelFixturePrivate}
	case "auth/updateKey":
		action := params["action"]
		key, hasKey := params["key"]
		if params["provider"] != modelFixtureProvider || params["token"] != h.token || !validMobileHerModelKeyEdit(action) ||
			h.token == "" || h.action != action || (action == "replace") != hasKey ||
			!hasKey && len(params) != 3 || hasKey && len(params) != 4 {
			return fail(connect.CodeInvalidArgument)
		}
		h.token = ""
		h.updates++
		if h.reviewedVersion != h.version || h.state != "stored" {
			return fail(connect.CodeFailedPrecondition)
		}
		receipt := map[string]any{"provider": modelFixtureProvider, "action": action, "updated": true, "private": modelFixturePrivate}
		switch action {
		case "replace":
			switch key {
			case modelRejectedKey:
				return fail(connect.CodePermissionDenied)
			case modelFixtureKey:
				receipt["verified"], receipt["models"] = true, 3
				h.version++
			default:
				return fail(connect.CodeInvalidArgument)
			}
		case "remove":
			if !h.fakeReceipt {
				h.state = "missing"
				h.version++
			}
		}
		if h.losingReceipt {
			return fail(connect.CodeUnavailable)
		}
		result = receipt
	default:
		return fail(connect.CodeInvalidArgument)
	}
	wire, err := json.Marshal(result)
	if err != nil {
		return nil, err
	}
	return &herv1.CallResponse{Response: &herv1.Response{Result: wire}}, nil
}

func TestAndroidHerStoredModelKeyEditsUseExactSignedHost(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 20*time.Second)
	defer cancel()
	host := &androidHerModelKeyEditHost{legacy: true, name: "Fixture DeepSeek", state: "stored", version: 1}
	d, target := androidWebSearchRelay(t, ctx, host)
	target.Locale = "en"
	ref := (mobileHerProviderWire{ID: modelFixtureProvider, Auth: "api_key", Credential: "stored"}).keyRef(target)
	set := func(f func()) { host.mu.Lock(); defer host.mu.Unlock(); f() }
	assertCode := func(err error, want connect.Code) {
		t.Helper()
		if err == nil || connect.CodeOf(err) != want || strings.Contains(err.Error(), modelFixturePrivate) {
			t.Fatalf("expected sanitized %s, got %s", want, connect.CodeOf(err))
		}
	}
	status := func(credential string, add, replace, remove bool) {
		t.Helper()
		catalog, err := d.ReadMobileHerModels(ctx, target)
		if err != nil || len(catalog.Providers) != 2 {
			t.Fatalf("could not read selected model catalog: %v", err)
		}
		p := catalog.Providers[0]
		if p.KeyRef != ref || p.Credential != credential || p.KeyAddable != add || p.KeyReplaceable != replace || p.KeyRemovable != remove {
			t.Fatal("unexpected reviewed provider release or key state")
		}
		if other := catalog.Providers[1]; other.KeyRef != "" || other.KeyRemovable || other.KeyReplaceable || other.KeyAddable {
			t.Fatal("a second, unconfigured provider cannot offer stored key operations")
		}
	}
	offer := func(action string) string {
		t.Helper()
		o, err := d.PrepareMobileHerModelKeyEdit(ctx, target, ref, action)
		if err != nil || o.KeyRef != ref || o.ProviderName != "Fixture DeepSeek" || o.Action != action ||
			!mobileHerModelKeyRef.MatchString(o.Token) {
			t.Fatalf("could not review the exact credential action: %v", err)
		}
		set(func() {
			if o.Token == host.token {
				t.Fatal("the remote Her proof crossed the Android owner boundary")
			}
		})
		return o.Token
	}
	write := func(action, token string, key []byte) (*mobileHerModelKeyEditResult, error) {
		return d.UpdateMobileHerModelKey(ctx, target, ref, action, token, key)
	}
	status("stored", false, false, false)
	_, err := d.PrepareMobileHerModelKeyEdit(ctx, target, ref, "replace")
	assertCode(err, connect.CodeFailedPrecondition)
	set(func() { host.legacy, host.custom = false, true })
	_, err = d.PrepareMobileHerModelKeyEdit(ctx, target, ref, "remove")
	assertCode(err, connect.CodeFailedPrecondition)
	set(func() {
		if host.offers != 0 || host.updates != 0 {
			t.Fatal("old or overridden provider received an edit")
		}
		host.custom, host.hideReplace = false, true
	})
	status("stored", false, false, true)
	set(func() { host.hideReplace = false })
	status("stored", false, true, true)

	original := offer("replace")
	_, err = write("remove", original, nil)
	assertCode(err, connect.CodeFailedPrecondition)
	_, err = write("remove", original, []byte(modelFixtureKey))
	assertCode(err, connect.CodeInvalidArgument)
	_, err = d.AddMobileHerModelKey(ctx, target, ref, original, []byte(modelFixtureKey))
	assertCode(err, connect.CodeFailedPrecondition)
	changed := target
	changed.Machine = identity.MachineID([]byte("another model computer"))
	_, err = d.UpdateMobileHerModelKey(ctx, changed, ref, "replace", original, []byte(modelFixtureKey))
	assertCode(err, connect.CodeFailedPrecondition)
	set(func() { host.version++ }) // Same projected "stored" state, fresh secret on the remote computer.
	_, err = write("replace", original, []byte(modelFixtureKey))
	assertCode(err, connect.CodeFailedPrecondition)
	_, err = write("replace", original, []byte(modelFixtureKey))
	assertCode(err, connect.CodeFailedPrecondition)
	set(func() {
		if host.version != 2 || host.updates != 1 {
			t.Fatal("a replay or mismatched scope reached the host or changed its newer key")
		}
	})
	_, err = write("replace", offer("replace"), []byte(modelRejectedKey))
	assertCode(err, connect.CodePermissionDenied)
	set(func() {
		if host.version != 2 {
			t.Fatal("a rejected provider key replaced the previous key")
		}
	})
	replaced, err := write("replace", offer("replace"), []byte(modelFixtureKey))
	if err != nil || replaced == nil || !replaced.Updated || replaced.KeyRef != ref || replaced.Action != "replace" ||
		!replaced.Verified || replaced.ModelCount != 3 {
		t.Fatalf("replacement did not return exact verified status: %v", err)
	}
	status("stored", false, true, true)
	set(func() { host.fakeReceipt = true })
	_, err = write("remove", offer("remove"), nil)
	assertCode(err, connect.CodeUnavailable)
	status("stored", false, true, true)
	set(func() { host.fakeReceipt = false })
	removed, err := write("remove", offer("remove"), nil)
	if err != nil || removed == nil || !removed.Updated || removed.KeyRef != ref || removed.Action != "remove" ||
		removed.Verified || removed.ModelCount != 0 {
		t.Fatalf("removal did not return exact readback: %v", err)
	}
	body, err := json.Marshal(removed)
	if err != nil || strings.Contains(string(body), "verified") || strings.Contains(string(body), "modelCount") ||
		strings.Contains(string(body), modelFixturePrivate) {
		t.Fatal("removal unexpectedly contained credential verification or private data")
	}
	status("missing", true, false, false)
	_, err = d.PrepareMobileHerModelKeyEdit(ctx, target, ref, "remove")
	assertCode(err, connect.CodeFailedPrecondition)

	// An update that commits before the reply is lost can only be checked by
	// fresh state; neither the owner or the phone may replay that operation.
	set(func() { host.state, host.losingReceipt = "stored", true; host.version++ })
	lost := offer("remove")
	_, err = write("remove", lost, nil)
	assertCode(err, connect.CodeUnavailable)
	_, err = write("remove", lost, nil)
	assertCode(err, connect.CodeFailedPrecondition)
	status("missing", true, false, false)
	set(func() {
		if host.updates != 6 {
			t.Fatal("unexpected host write count, including a potentially repeated edit")
		}
	})
}
