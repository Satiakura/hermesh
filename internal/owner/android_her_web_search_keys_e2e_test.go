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
	"github.com/hermeshai/hermesh/pkg/identity"
)

const (
	androidSearchRejectedKey = "synthetic-rejected-fixture-key"
	androidSearchFirstKey    = "synthetic-first-fixture-key"
	androidSearchSecondKey   = "synthetic-second-fixture-key"
)

type androidSearchKeyOffer struct {
	source, action string
	version        int
}

// Acts as a local search kernel. Its only credential storage is this object's
// memory; a "probe" decides based on the fixture strings without using a provider.
type androidSearchKeySide struct {
	herv1connect.UnimplementedHerServiceHandler
	mu                        sync.Mutex
	keys                      map[string]string
	offers                    map[string]androidSearchKeyOffer
	version, offered, applied int
	loseDelete                bool
}

func (s *androidSearchKeySide) Call(_ context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	refuse := func() (*herv1.CallResponse, error) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("unexpected key fixture call"))
	}
	params := map[string]string{}
	call := req.GetRequest()
	if req.GetConnectionId() != "" || req.GetLocale() != "en" || json.Unmarshal(call.GetParams(), &params) != nil {
		return refuse()
	}
	source, action := params["source"], params["action"]
	editable := source == "brave" || source == "tavily"
	var result any
	switch call.GetMethod() {
	case "web_search/status":
		if len(params) != 0 {
			return refuse()
		}
		var rows []any
		for _, row := range []struct{ id, needs, key string }{
			{"brave", "key", ""},
			{"tavily", "key", ""},
			{"bocha", "key", "env"},
			{"deepseek", "account", "account"},
			{"custom", "key", "saved"},
		} {
			entry := map[string]any{
				"id": row.id, "name": row.id, "needs": row.needs, "enabled": true,
				"key_editable": row.id == "brave" || row.id == "tavily",
				"key_url":      "https://example.invalid/" + androidSearchPrivate,
				"key_env":      androidSearchPrivate, "credential": s.keys[row.id],
			}
			if s.keys[row.id] != "" {
				row.key = "saved"
			}
			if row.key != "" {
				entry["key"] = row.key
			}
			entry["configured"] = row.key != ""
			rows = append(rows, entry)
		}
		result = map[string]any{"enabled": true, "sources": rows}
	case "web_search/key_offer":
		s.offered++
		if len(params) != 2 || !editable || (action == "add" && s.keys[source] != "") ||
			((action == "replace" || action == "remove") && s.keys[source] == "") ||
			(action != "add" && action != "replace" && action != "remove") {
			return refuse()
		}
		token := fmt.Sprintf("%064x", s.offered)
		s.offers[token] = androidSearchKeyOffer{source, action, s.version}
		result = map[string]any{"source": source, "action": action, "token": token, "private": androidSearchPrivate}
	case "web_search/update_key":
		s.applied++
		token, key := params["token"], params["key"]
		want := 4
		if action == "remove" {
			want = 3
		}
		if len(params) != want || !editable || (action == "remove") != (key == "") {
			return refuse()
		}
		offered, ok := s.offers[token]
		if !ok || offered.source != source || offered.action != action || offered.version != s.version {
			return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("fixture key selection changed"))
		}
		delete(s.offers, token)
		reply := map[string]any{"source": source, "action": action, "updated": true, "private": androidSearchPrivate}
		if action == "remove" {
			if !s.loseDelete {
				delete(s.keys, source)
				s.version++
			}
		} else if key == androidSearchRejectedKey {
			reply["updated"] = false
			reply["test"] = map[string]any{"ok": false, "count": 0, "error": "auth_failed", "raw": androidSearchPrivate}
		} else {
			if key != androidSearchFirstKey && key != androidSearchSecondKey {
				return refuse()
			}
			s.keys[source] = key
			s.version++
			reply["test"] = map[string]any{"ok": true, "count": 3, "raw": androidSearchPrivate}
		}
		result = reply
	default:
		return refuse()
	}
	data, err := json.Marshal(result)
	if err != nil {
		return nil, err
	}
	return &herv1.CallResponse{Response: &herv1.Response{Result: data}}, nil
}

func TestAndroidHerWebSearchKeyLifecycleUsesOnlyScopedGuardedHost(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
	t.Cleanup(cancel)
	side := &androidSearchKeySide{
		keys:   map[string]string{"tavily": androidSearchFirstKey},
		offers: make(map[string]androidSearchKeyOffer),
	}
	d, target := androidWebSearchRelay(t, ctx, side)
	target.Locale = "en"
	checkPublic := func(v any) {
		t.Helper()
		data, err := json.Marshal(v)
		if err != nil || strings.Contains(string(data), "synthetic-") || strings.Contains(string(data), "https://") ||
			strings.Contains(string(data), androidSearchPrivate) {
			t.Fatal("the credential operation leaked private data")
		}
	}
	offer := func(source, action string) string {
		t.Helper()
		o, err := d.PrepareMobileHerWebSearchKey(ctx, target, source, action)
		if err != nil || o == nil || o.Token == "" {
			t.Fatalf("no guarded %s offer: %v", action, err)
		}
		checkPublic(o)
		return o.Token
	}
	update := func(action, token, key string) *mobileHerWebSearchKeyResult {
		t.Helper()
		result, err := d.UpdateMobileHerWebSearchKey(ctx, target, "brave", action, token, []byte(key))
		if err != nil || result == nil || result.Source != "brave" || result.Action != action || result.Status == nil {
			t.Fatalf("the exact scoped %s did not return a reviewed result: %v", action, err)
		}
		checkPublic(result)
		return result
	}
	for _, invalid := range []struct{ source, action string }{
		{"bocha", "replace"}, {"deepseek", "remove"}, {"custom", "remove"}, {"unknown", "add"},
		{"tavily", "add"}, {"brave", "replace"}, {"brave", "remove"},
	} {
		if _, err := d.PrepareMobileHerWebSearchKey(ctx, target, invalid.source, invalid.action); err == nil {
			t.Fatal("an ineligible, unknown, or differently managed provider received an offer")
		}
	}
	side.mu.Lock()
	offered := side.offered
	side.mu.Unlock()
	if offered != 0 {
		t.Fatal("invalid key selection reached the host offer method")
	}
	token := offer("brave", "add")
	for _, misuse := range []struct {
		scope          MobileHerModelTarget
		source, action string
	}{
		{target, "tavily", "add"},
		{target, "brave", "replace"},
		{MobileHerModelTarget{Owner: identity.OwnerID([]byte("other owner")), Device: target.Device,
			Machine: target.Machine, Locale: target.Locale}, "brave", "add"},
		{MobileHerModelTarget{Owner: target.Owner, Device: strings.Repeat("z", 52),
			Machine: target.Machine, Locale: target.Locale}, "brave", "add"},
		{MobileHerModelTarget{Owner: target.Owner, Device: target.Device,
			Machine: identity.MachineID([]byte("other host")), Locale: target.Locale}, "brave", "add"},
	} {
		if _, err := d.UpdateMobileHerWebSearchKey(ctx, misuse.scope, misuse.source, misuse.action, token,
			[]byte(androidSearchSecondKey)); err == nil {
			t.Fatal("an offer was reused for another provider, action, or workspace")
		}
	}
	side.mu.Lock()
	applied := side.applied
	side.mu.Unlock()
	if applied != 0 {
		t.Fatal("misusing a local offer reached the credential host")
	}
	if got := update("add", token, androidSearchRejectedKey); got.Updated || got.Test == nil || got.Test.OK ||
		got.Test.Error != "auth_failed" || got.Status.Sources[0].KeyState != "none" {
		t.Fatal("the search provider's refused key was treated as saved")
	}
	if _, err := d.UpdateMobileHerWebSearchKey(ctx, target, "brave", "add", token, []byte(androidSearchFirstKey)); err == nil {
		t.Fatal("a key offer was reusable")
	}
	if got := update("add", offer("brave", "add"), androidSearchFirstKey); !got.Updated || got.Test == nil ||
		!got.Test.OK || got.Status.Sources[0].KeyState != "saved" {
		t.Fatal("an accepted key did not produce a matching saved state")
	}
	if bad := update("replace", offer("brave", "replace"), androidSearchRejectedKey); bad.Updated ||
		bad.Status.Sources[0].KeyState != "saved" {
		t.Fatal("an unsuccessful replacement discarded the existing key")
	}
	side.mu.Lock()
	unchanged := side.keys["brave"] == androidSearchFirstKey
	side.mu.Unlock()
	if !unchanged {
		t.Fatal("an unsuccessful replacement overwrote the original key")
	}
	if got := update("replace", offer("brave", "replace"), androidSearchSecondKey); !got.Updated {
		t.Fatal("the approved replacement was not saved")
	}
	stale := offer("brave", "remove")
	side.mu.Lock()
	changed := side.keys["brave"] == androidSearchSecondKey
	// Simulate a different UI changing the key after the confirmation opened.
	side.keys["brave"] = androidSearchFirstKey
	side.version++
	side.mu.Unlock()
	if !changed {
		t.Fatal("the replacement did not update the exact provider's key")
	}
	if _, err := d.UpdateMobileHerWebSearchKey(ctx, target, "brave", "remove", stale, nil); err == nil {
		t.Fatal("a stale offer removed a newer saved key")
	}
	side.mu.Lock()
	side.loseDelete = true
	side.mu.Unlock()
	if _, err := d.UpdateMobileHerWebSearchKey(ctx, target, "brave", "remove", offer("brave", "remove"), nil); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatal("an unsupported remove acknowledgement bypassed fresh status readback")
	}
	side.mu.Lock()
	side.loseDelete = false
	side.mu.Unlock()
	if got := update("remove", offer("brave", "remove"), ""); !got.Updated ||
		got.Status.Sources[0].KeyState != "none" || got.Status.Sources[1].KeyState != "saved" {
		t.Fatal("the remove did not affect exactly the selected saved key")
	}
	side.mu.Lock()
	defer side.mu.Unlock()
	if side.keys["brave"] != "" || side.keys["tavily"] != androidSearchFirstKey {
		t.Fatal("the persisted state differed from the selected key receipt")
	}
}
