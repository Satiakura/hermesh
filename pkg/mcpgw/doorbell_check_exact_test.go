package mcpgw

import (
	"encoding/json"
	"io"
	"net/http"
	"strings"
	"testing"
	"time"

	"connectrpc.com/connect"
)

type wakeCheckTransport func(*http.Request) (*http.Response, error)

func (f wakeCheckTransport) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func TestExactWakeCheckUsesOnlyReviewedConfiguration(t *testing.T) {
	var send wakeCheckTransport
	f := newFixture(t, func(c *Config) {
		c.WebhookClient = &http.Client{Transport: wakeCheckTransport(func(r *http.Request) (*http.Response, error) {
			return send(r)
		})}
	})
	ctx := t.Context()
	store := f.g.doorbells
	set := func(name, url string) *Doorbell {
		t.Helper()
		d := &Doorbell{OwnerID: "test-owner", Inbox: "test-agent", Name: name, URL: url, UpdatedAt: f.clock.now()}
		var err error
		d.SealedSecret, err = f.g.cfg.Vault.Seal([]byte("test secret"), doorbellAAD(d, "secret"))
		if err != nil {
			t.Fatal(err)
		}
		d.SealedAuth, err = f.g.cfg.Vault.Seal([]byte("Bearer test authorization"), doorbellAAD(d, "auth"))
		if err != nil {
			t.Fatal(err)
		}
		if err := store.PutDoorbell(ctx, d); err != nil {
			t.Fatal(err)
		}
		return d
	}
	old := set("reports", "https://first.invalid/wake")
	set("", "https://default.invalid/wake")
	revision := doorbellRevision(old)
	verify := func() error { return nil }
	check := func(name, expected string, confirm func() error, want connect.Code) {
		t.Helper()
		if _, err := f.g.CheckWakeExact(ctx, old.OwnerID, old.Inbox, name, expected, confirm); connect.CodeOf(err) != want {
			t.Fatalf("check: got %v, want %v", err, want)
		}
	}

	send = func(*http.Request) (*http.Response, error) {
		t.Fatal("stale configuration or grant dispatched a webhook")
		return nil, nil
	}
	check(old.Name, strings.Repeat("0", 64), verify, connect.CodeFailedPrecondition)
	check("missing", revision, verify, connect.CodeFailedPrecondition)
	check(old.Name, revision, func() error {
		return connect.NewError(connect.CodePermissionDenied, nil)
	}, connect.CodePermissionDenied)

	calls := 0
	status := http.StatusServiceUnavailable
	var replacement *Doorbell
	send = func(r *http.Request) (*http.Response, error) {
		t.Helper()
		calls++
		var body ringBody
		if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
			t.Fatal(err)
		}
		if r.Method != http.MethodPost || r.URL.String() != old.URL ||
			r.Header.Get("Authorization") != "Bearer test authorization" ||
			r.Header.Get("webhook-signature") == "" || body.Type != "hermesh.check" || body.As != old.Name {
			t.Fatal("check did not use the reviewed webhook and its signed check body")
		}
		if status == http.StatusForbidden {
			// Replace the configuration while the old webhook's request is in flight.
			replacement = set(old.Name, "https://replacement.invalid/wake")
		}
		return &http.Response{StatusCode: status, Body: io.NopCloser(strings.NewReader(""))}, nil
	}
	got, err := f.g.CheckWakeExact(ctx, old.OwnerID, old.Inbox, old.Name, revision, verify)
	if err != nil || got.GetCheck().GetOk() || got.GetCheck().GetStatus() != int32(status) ||
		got.GetWake().GetRevision() != revision || calls != 1 {
		t.Fatalf("unsuccessful check should keep its revision and never retry: got %v, error %v, calls %d", got, err, calls)
	}

	f.clock.add(time.Second)
	status = http.StatusForbidden
	check(old.Name, revision, verify, connect.CodeFailedPrecondition)
	current, err := store.GetDoorbell(ctx, old.OwnerID, old.Inbox, old.Name)
	if err != nil || replacement == nil || current == nil || doorbellRevision(current) != doorbellRevision(replacement) ||
		current.LastStatus != 0 || current.Broken != "" {
		t.Fatal("the previous webhook's result changed its replacement")
	}
	// The earlier recorded check remains visible, but the late check must not be added.
	rings, err := store.ListRings(ctx, old.OwnerID, old.Inbox, old.Name)
	if err != nil || len(rings) != 1 || !rings[0].Check || rings[0].Status != http.StatusServiceUnavailable {
		t.Fatalf("replacement inherited the late check: rings %v, error %v", rings, err)
	}
	check(old.Name, revision, verify, connect.CodeFailedPrecondition)
	if calls != 2 {
		t.Fatalf("expected two explicitly requested attempts to the reviewed endpoint, got %d", calls)
	}
}
