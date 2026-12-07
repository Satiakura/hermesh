package herhost

import (
	"context"
	"encoding/json"
	"fmt"
	"net"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
)

func TestAndroidHerManualCardNeedsFreshExactHeldReview(t *testing.T) {
	const (
		session = "conversation-exact"
		bot     = "her"
		card    = "c_ab1234xyzt"
		other   = "c_ab1234xyzu"
	)
	digest, wrongDigest := strings.Repeat("a", 64), strings.Repeat("b", 64)
	expiry := time.Now().Add(4 * time.Minute).UTC().Truncate(time.Second).Format(time.RFC3339)
	var reviews, declines atomic.Int32
	var older, stale, invalidReceipt, invalidReview atomic.Bool
	socket := fakeHer(t, func(req map[string]any, conn net.Conn) {
		method, _ := req["method"].(string)
		params, _ := req["params"].(map[string]any)
		result := map[string]any{"session_id": session, "private": "never return this"}
		switch method {
		case "bots/open", "session/detach":
		case HerManualCardReviewMethod:
			reviews.Add(1)
			if len(params) != 2 || params["session_id"] != session || params["card_id"] != card {
				t.Error("native review received anything other than the exact session and card")
			}
			if older.Load() {
				fmt.Fprintf(conn, `{"jsonrpc":"2.0","id":%v,"error":{"code":-32601,"message":"daemon-private"}}`+"\n", req["id"])
				return
			}
			mode := "fill"
			if invalidReview.Load() {
				mode = "chrome_takeover"
			}
			result["card_id"], result["mode"], result["state"] = card, mode, "open"
			result["origin"], result["host"] = "https://accounts.example.test:8443", "accounts.example.test:8443"
			result["expires_at"], result["asked_by"], result["verify_only"], result["digest"] = expiry, "owner", false, digest
		case HerManualCardDeclineMethod:
			declines.Add(1)
			if len(params) != 3 || params["session_id"] != session || params["card_id"] != card || params["digest"] != digest {
				t.Error("native decline received anything other than the exact reviewed session, card and digest")
			}
			if stale.Load() {
				fmt.Fprintf(conn, `{"jsonrpc":"2.0","id":%v,"error":{"code":-32000,"message":"daemon-private"}}`+"\n", req["id"])
				return
			}
			result["card_id"], result["digest"], result["declined"] = card, digest, true
			if invalidReceipt.Load() {
				result["card_id"] = other
			}
		default:
			t.Errorf("unapproved fallback reached daemon: %s", method)
		}
		body, _ := json.Marshal(result)
		fmt.Fprintf(conn, `{"jsonrpc":"2.0","id":%v,"result":%s}`+"\n", req["id"], body)
	})
	host := New(Config{Socket: socket, Version: "fixture"})
	methods := []string{HerManualCardReviewMethod, HerManualCardDeclineMethod}
	host.stop, host.snap = func() {}, newSnapshot("fixture", methods, nil)
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancel()
	for _, method := range methods {
		if _, err := check(method, []byte(`{}`)); connect.CodeOf(err) != connect.CodeFailedPrecondition {
			t.Fatalf("the attached-only method slipped into the generic console: %v", err)
		}
		if err := host.Open(ctx, &herv1.OpenRequest{Setup: []*herv1.Request{{Method: method}}},
			func(*herv1.OpenEvent) error { return nil }); connect.CodeOf(err) != connect.CodeFailedPrecondition {
			t.Fatalf("the attached-only method slipped into stream initialization: %v", err)
		}
	}
	if got := openTo(methods); len(got) != len(methods) {
		t.Fatalf("exact capability names were not advertised: %v", got)
	}
	open := func() string {
		connections, finished := make(chan string, 1), make(chan error, 1)
		go func() {
			finished <- host.Open(ctx, &herv1.OpenRequest{Setup: []*herv1.Request{{
				Method: "bots/open", Params: []byte(`{"bot_id":"her"}`),
			}}}, func(event *herv1.OpenEvent) error {
				if opened := event.GetOpened(); opened != nil {
					connections <- opened.GetConnectionId()
				}
				return nil
			})
		}()
		select {
		case id := <-connections:
			return id
		case err := <-finished:
			t.Fatalf("could not open Her: %v", err)
		case <-ctx.Done():
			t.Fatal(ctx.Err())
		}
		return ""
	}
	live, sibling := open(), open()
	call := func(connection, method, fields string) (*herv1.CallResponse, error) {
		return host.Call(ctx, &herv1.CallRequest{ConnectionId: connection,
			Request: &herv1.Request{Method: method, Params: []byte(fields)}})
	}
	review := func(connection string) (*herv1.CallResponse, error) {
		return call(connection, HerManualCardReviewMethod, `{"bot_id":"`+bot+`","session_id":"`+session+`","card_id":"`+card+`"}`)
	}
	decline := func(connection, cardID, proof string) (*herv1.CallResponse, error) {
		return call(connection, HerManualCardDeclineMethod,
			`{"bot_id":"`+bot+`","session_id":"`+session+`","card_id":"`+cardID+`","digest":"`+proof+`"}`)
	}
	expect := func(err error, code connect.Code) {
		t.Helper()
		if connect.CodeOf(err) != code || strings.Contains(fmt.Sprint(err), "daemon-private") {
			t.Fatalf("want sanitized %v, got %v", code, err)
		}
	}
	_, err := decline(live, card, digest)
	expect(err, connect.CodeFailedPrecondition)
	_, err = review("")
	expect(err, connect.CodeFailedPrecondition)
	for _, fields := range []string{
		`{"bot_id":"other","session_id":"` + session + `","card_id":"` + card + `"}`,
		`{"bot_id":"her","session_id":"other","card_id":"` + card + `"}`,
	} {
		_, err = call(live, HerManualCardReviewMethod, fields)
		expect(err, connect.CodeFailedPrecondition)
	}
	_, err = call(live, HerManualCardDeclineMethod,
		`{"bot_id":"her","session_id":"`+session+`","card_id":"`+card+`","digest":"`+digest+`","answer":{"decision":"fill"}}`)
	expect(err, connect.CodeInvalidArgument)
	if reviews.Load() != 0 || declines.Load() != 0 {
		t.Fatal("an unreviewed, forged or cross-scope call reached the daemon")
	}
	older.Store(true)
	_, err = review(live)
	expect(err, connect.CodeUnimplemented)
	older.Store(false)
	invalidReview.Store(true)
	_, err = review(live)
	expect(err, connect.CodeUnavailable)
	invalidReview.Store(false)
	out, err := review(live)
	var state HerManualCardReview
	raw := out.GetResponse().GetResult()
	if err != nil || json.Unmarshal(raw, &state) != nil || state.Digest != digest ||
		state.VerifyOnly == nil || *state.VerifyOnly || state.ExpiresAt != expiry ||
		strings.Contains(string(raw), "never return this") {
		t.Fatalf("the exact daemon review was not projected: %v", err)
	}
	for _, bad := range []struct{ connection, card, proof string }{
		{sibling, card, digest}, {live, other, digest}, {live, card, wrongDigest},
	} {
		_, err = decline(bad.connection, bad.card, bad.proof)
		expect(err, connect.CodeFailedPrecondition)
	}
	if declines.Load() != 0 {
		t.Fatal("a proof was reusable on another attachment, card or digest")
	}
	stale.Store(true)
	_, err = decline(live, card, digest)
	expect(err, connect.CodeFailedPrecondition)
	stale.Store(false)
	_, err = decline(live, card, digest)
	expect(err, connect.CodeFailedPrecondition)
	if declines.Load() != 1 {
		t.Fatal("an ambiguous or stale write could be retried without a fresh review")
	}
	if _, err := review(live); err != nil {
		t.Fatal(err)
	}
	invalidReceipt.Store(true)
	_, err = decline(live, card, digest)
	expect(err, connect.CodeUnavailable)
	invalidReceipt.Store(false)
	if _, err := review(live); err != nil {
		t.Fatal(err)
	}
	out, err = decline(live, card, digest)
	var receipt HerManualCardDecline
	raw = out.GetResponse().GetResult()
	if err != nil || json.Unmarshal(raw, &receipt) != nil || !receipt.Matches(session, card, digest) ||
		strings.Contains(string(raw), "never return this") {
		t.Fatalf("could not verify the exact receipt: %v", err)
	}
	if _, err := review(live); err != nil {
		t.Fatal(err)
	}
	if _, err := call(live, "session/detach", `{"session_id":"`+session+`"}`); err != nil {
		t.Fatal(err)
	}
	_, err = decline(live, card, digest)
	expect(err, connect.CodeFailedPrecondition)
	_, err = review(live)
	expect(err, connect.CodeFailedPrecondition)
	if declines.Load() != 3 || reviews.Load() != 6 {
		t.Fatalf("unexpected daemon review/decline counts: %d/%d", reviews.Load(), declines.Load())
	}
}

func TestAndroidHerManualCardOriginContainsOnlyVerifiedAuthority(t *testing.T) {
	for _, tc := range []struct {
		origin, host string
		allowed      bool
	}{
		{"https://example.test:444", "example.test:444", true},
		{"http://localhost:8675", "localhost:8675", true},
		{"http://[::1]:8675", "[::1]:8675", true},
		{"http://example.test", "example.test", false},
		{"http://localhost.example.test", "localhost.example.test", false},
		{"https://example.test", "different.test", false},
		{"https://example.test/reset?token=private", "example.test", false},
		{"https://example.test?", "example.test", false},
		{"https://example.test#fragment", "example.test", false},
		{"https://user@example.test", "example.test", false},
		{"https://example.test:443", "example.test:443", false},
		{"https://[example.test]", "[example.test]", false},
	} {
		if got := validHerManualOrigin(tc.origin, tc.host); got != tc.allowed {
			t.Errorf("valid origin %q host %q = %v, want %v", tc.origin, tc.host, got, tc.allowed)
		}
	}
}
