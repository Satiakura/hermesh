package owner

import (
	"context"
	"encoding/json"
	"errors"
	"strings"
	"testing"
	"time"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/internal/herhost"
	"github.com/hermeshai/hermesh/pkg/identity"
)

const manualCardFixtureID = "c_ab1234xyzt"
const manualCardFixturePrivate = "private fields should never appear in the app"

type androidManualCardSide struct {
	androidMemoryClearSide // The same signed TLS fixture and held bots/open conversation.
	until                  time.Time
	pending                bool
	closed                 bool
	legacy                 bool
}

func (side *androidManualCardSide) Call(_ context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	side.mu.Lock()
	defer side.mu.Unlock()
	call := req.GetRequest()
	var fields map[string]string
	reject := connect.NewError(connect.CodeFailedPrecondition, errors.New(manualCardFixturePrivate))
	if req.GetConnectionId() != "fixture-memory-connection" ||
		json.Unmarshal(call.GetParams(), &fields) != nil || fields["bot_id"] != "bot-memory" ||
		fields["session_id"] != "fixture-memory-session" || fields["card_id"] != manualCardFixtureID {
		return nil, reject
	}
	if side.legacy {
		return &herv1.CallResponse{Response: &herv1.Response{Error: &herv1.Error{Code: -32601, Message: manualCardFixturePrivate}}}, nil
	}
	payload := map[string]any{"session_id": fields["session_id"], "card_id": fields["card_id"],
		"digest": side.version, "private": manualCardFixturePrivate}
	switch call.GetMethod() {
	case herhost.HerManualCardReviewMethod:
		side.reads++
		if len(fields) != 3 || !side.pending {
			return nil, reject
		}
		payload["mode"], payload["state"] = "fill", "open"
		payload["origin"], payload["host"] = "https://accounts.example.test", "accounts.example.test"
		payload["expires_at"], payload["asked_by"], payload["verify_only"] = side.until.Format(time.RFC3339), "owner", true
		payload["fields"] = []string{manualCardFixturePrivate}
	case herhost.HerManualCardDeclineMethod:
		side.writes++
		if len(fields) != 4 || !side.pending || fields["digest"] != side.version || !time.Now().Before(side.until) {
			return nil, reject
		}
		payload["declined"] = true
		if side.lie {
			payload["card_id"] = "c_bbbbbbbbbb"
		} else {
			side.pending, side.closed = false, true
		}
	default:
		return nil, reject
	}
	data, _ := json.Marshal(payload)
	return &herv1.CallResponse{Response: &herv1.Response{Result: data}}, nil
}

func TestAndroidHerManualCardDeferUsesExactHeldSignedTLSReview(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 25*time.Second)
	defer cancel()
	side := &androidManualCardSide{
		androidMemoryClearSide: androidMemoryClearSide{version: strings.Repeat("a", 64)},
		pending:                true, until: time.Now().Add(2 * time.Minute).Truncate(time.Second).UTC(),
	}
	device, joined := androidWebSearchRelay(t, ctx, side)
	lease, pause := context.WithCancel(ctx)
	defer pause()
	attached, detach := context.WithCancel(ctx)
	defer detach()
	tgt := MobileHerManualCardTarget{
		MobileHerReviewTarget: MobileHerReviewTarget{
			Owner: joined.Owner, Device: joined.Device, Machine: joined.Machine, Bot: "bot-memory",
			Session: "fixture-memory-session", Connection: "fixture-memory-connection",
		},
		Card: manualCardFixtureID,
	}
	if _, err := device.ReviewMobileHerManualCard(ctx, lease, tgt); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("no hold: %v", err)
	}
	opened, ended := make(chan string, 1), make(chan error, 1)
	o := device.owner()
	go func() {
		ended <- o.HerOpen(WithMobileHerHistory(attached), tgt.Machine,
			&herv1.OpenRequest{Setup: []*herv1.Request{{Method: "bots/open", Params: []byte(`{"bot_id":"bot-memory"}`)}}},
			func(event *herv1.OpenEvent) error {
				if event.GetOpened() != nil {
					opened <- event.GetOpened().GetConnectionId()
				}
				return nil
			})
	}()
	select {
	case connection := <-opened:
		if connection != tgt.Connection {
			t.Fatal("fixture returned a different stream")
		}
	case err := <-ended:
		t.Fatalf("could not hold the signed Her stream: %v", err)
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	checkError := func(err error, code connect.Code) {
		t.Helper()
		if err == nil || connect.CodeOf(err) != code || strings.Contains(err.Error(), manualCardFixturePrivate) {
			t.Fatalf("wanted sanitized %s status, got %v", code, err)
		}
	}
	check := func(scope MobileHerManualCardTarget, present context.Context, version string) {
		t.Helper()
		_, err := device.DeclineMobileHerManualCard(ctx, present, scope, version)
		checkError(err, connect.CodeFailedPrecondition)
	}
	set := func(fn func()) {
		t.Helper()
		side.mu.Lock()
		defer side.mu.Unlock()
		fn()
	}
	review := func() string {
		t.Helper()
		offer, err := device.ReviewMobileHerManualCard(ctx, lease, tgt)
		if err != nil || offer == nil {
			t.Fatalf("no verified login review: %v", err)
		}
		wire, _ := json.Marshal(offer)
		var fields map[string]any
		digest := offer.Digest
		if err := json.Unmarshal(wire, &fields); err != nil || strings.Contains(string(wire), manualCardFixturePrivate) ||
			fields["bot"] != tgt.Bot || fields["session"] != tgt.Session || fields["card"] != tgt.Card ||
			fields["mode"] != "fill" || fields["state"] != "open" || fields["askedBy"] != "owner" ||
			fields["origin"] != "https://accounts.example.test" || fields["host"] != "accounts.example.test" ||
			fields["verifyOnly"] != true || !herhost.ValidHerManualCardDigest(digest) ||
			fields["expiresAt"] != side.until.Format(time.RFC3339) {
			t.Fatalf("invalid or overbroad review: %s", wire)
		}
		return digest
	}

	check(tgt, lease, strings.Repeat("a", 64)) // No prior review, even with the right digest.
	set(func() { side.legacy = true })
	_, err := device.ReviewMobileHerManualCard(ctx, lease, tgt)
	checkError(err, connect.CodeUnimplemented)
	set(func() { side.legacy = false })

	digest := review()
	for _, edit := range []func(*MobileHerManualCardTarget){
		func(s *MobileHerManualCardTarget) { s.Owner = identity.OwnerID([]byte("former workspace")) },
		func(s *MobileHerManualCardTarget) { s.Device = strings.Repeat("z", 52) },
		func(s *MobileHerManualCardTarget) { s.Machine = identity.MachineID([]byte("other host")) },
		func(s *MobileHerManualCardTarget) { s.Bot = "other-bot" },
		func(s *MobileHerManualCardTarget) { s.Session = "other-session" },
		func(s *MobileHerManualCardTarget) { s.Connection = "other-connection" },
		func(s *MobileHerManualCardTarget) { s.Card = "c_bbbbbbbbbb" },
	} {
		wrong := tgt
		edit(&wrong)
		check(wrong, lease, digest)
	}
	otherLease, stop := context.WithCancel(ctx)
	defer stop()
	check(tgt, otherLease, digest)
	set(func() {
		if side.writes != 0 {
			t.Fatalf("invalid scope reached the signed host: %d writes", side.writes)
		}
		side.version = strings.Repeat("b", 64)
	})
	check(tgt, lease, digest) // Host atomically rejects a changed card.
	check(tgt, lease, digest) // A used review cannot send again.

	digest = review()
	set(func() { side.lie = true })
	check(tgt, lease, digest) // Wrong card in a successful-looking reply is unverified.
	check(tgt, lease, digest)

	digest = review()
	set(func() { side.lie = false })
	done, err := device.DeclineMobileHerManualCard(ctx, lease, tgt, digest)
	if err != nil || done == nil || !done.Declined || done.Card != tgt.Card || done.Session != tgt.Session || done.Digest != digest {
		t.Fatalf("the held host did not confirm the exact decline: %v, %v", done, err)
	}
	check(tgt, lease, digest)

	set(func() {
		side.pending, side.version = true, strings.Repeat("c", 64)
		side.until = time.Now().Add(-time.Minute).Truncate(time.Second).UTC()
	})
	_, err = device.ReviewMobileHerManualCard(ctx, lease, tgt)
	checkError(err, connect.CodeFailedPrecondition)
	set(func() { side.until = time.Now().Add(time.Minute).Truncate(time.Second).UTC() })
	digest = review()
	detach()
	select {
	case <-ended:
	case <-ctx.Done():
		t.Fatal("the formerly held stream did not close")
	}
	check(tgt, lease, digest) // Offline: don't rediscover or queue the write.
	set(func() {
		if side.writes != 3 || !side.closed || !side.pending {
			t.Fatalf("expected two failed host writes, one exact decline, and no writes while offline; writes=%d", side.writes)
		}
	})
}
