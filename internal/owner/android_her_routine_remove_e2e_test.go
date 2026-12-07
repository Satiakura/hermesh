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
)

type androidRoutineRemoveSide struct {
	androidMemoryClearSide // same trusted fixture attachment; this service only answers routine removal
	digest                 string
	removed                bool
	writes                 int
}

func (side *androidRoutineRemoveSide) Call(_ context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	side.mu.Lock()
	defer side.mu.Unlock()
	var fields map[string]string
	reject := connect.NewError(connect.CodeFailedPrecondition, errors.New("unexpected task operation"))
	if req.GetConnectionId() != "fixture-memory-connection" || req.GetLocale() != "zh-CN" ||
		json.Unmarshal(req.GetRequest().GetParams(), &fields) != nil || fields["bot_id"] != "bot-memory" ||
		fields["routine_id"] != "fixture-routine" || fields["session_id"] != "fixture-memory-session" || side.removed {
		return nil, reject
	}
	switch req.GetRequest().GetMethod() {
	case herhost.RoutineRemovePrepareMethod:
		if len(fields) != 3 {
			return nil, reject
		}
		plan := herhost.RoutineRemovePlan{BotID: fields["bot_id"], RoutineID: fields["routine_id"],
			Digest: side.digest, Name: "Repository reminder", When: "每周一", State: "paused"}
		raw, _ := json.Marshal(plan)
		return &herv1.CallResponse{Response: &herv1.Response{Result: raw}}, nil
	case herhost.RoutineRemoveCommitMethod:
		side.writes++
		if len(fields) != 4 || fields["digest"] != side.digest {
			return nil, reject
		}
		side.removed = true
		receipt := herhost.RoutineRemoveReceipt{BotID: fields["bot_id"], RoutineID: fields["routine_id"],
			Digest: side.digest, Removed: true}
		raw, _ := json.Marshal(receipt)
		return &herv1.CallResponse{Response: &herv1.Response{Result: raw}}, nil
	default:
		return nil, reject
	}
}

func TestAndroidHerRoutineRemoveRequiresScopedReviewTLS(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 20*time.Second)
	defer cancel()
	side := &androidRoutineRemoveSide{digest: strings.Repeat("a", 64)}
	d, joined := androidWebSearchRelay(t, ctx, side)
	lease, pause := context.WithCancel(ctx)
	defer pause()
	opened, done := make(chan string, 1), make(chan error, 1)
	go func() {
		done <- d.owner().HerOpen(WithMobileHerHistory(lease), joined.Machine, &herv1.OpenRequest{
			Setup: []*herv1.Request{{Method: "bots/open", Params: []byte(`{"bot_id":"bot-memory"}`)}},
		}, func(event *herv1.OpenEvent) error {
			if event.GetOpened() != nil {
				opened <- event.GetOpened().GetConnectionId()
			}
			return nil
		})
	}()
	target := MobileHerRoutineRemoveTarget{MobileHerReviewTarget: MobileHerReviewTarget{
		Owner: joined.Owner, Device: joined.Device, Machine: joined.Machine, Bot: "bot-memory", Session: "fixture-memory-session",
	}, Routine: "fixture-routine", Locale: "zh-CN"}
	select {
	case target.Connection = <-opened:
	case err := <-done:
		t.Fatalf("could not attach to Her: %v", err)
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	review := func() string {
		t.Helper()
		offer, err := d.PrepareMobileHerRoutineRemove(ctx, lease, target)
		if err != nil || offer.Routine != target.Routine || offer.State != "paused" || offer.Name != "Repository reminder" ||
			offer.When != "每周一" || !herhost.ValidMemoryClearToken(offer.Token) || offer.Token == strings.Repeat("a", 64) {
			t.Fatalf("did not receive the verified local task review: %v", err)
		}
		return offer.Token
	}
	wrong := target
	wrong.Routine = "different-routine"
	token := review()
	otherLease, stop := context.WithCancel(ctx)
	defer stop()
	for _, attempt := range []struct {
		target MobileHerRoutineRemoveTarget
		lease  context.Context
	}{{wrong, lease}, {target, otherLease}} {
		if _, err := d.CommitMobileHerRoutineRemove(ctx, attempt.lease, attempt.target, token); connect.CodeOf(err) != connect.CodeFailedPrecondition {
			t.Fatalf("different task or foreground lease reused the confirmation: %v", err)
		}
	}
	side.mu.Lock()
	side.digest = strings.Repeat("b", 64)
	side.mu.Unlock()
	if _, err := d.CommitMobileHerRoutineRemove(ctx, lease, target, token); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("stale task confirmation was accepted: %v", err)
	}
	token = review()
	receipt, err := d.CommitMobileHerRoutineRemove(ctx, lease, target, token)
	if err != nil || !receipt.Removed || receipt.Routine != target.Routine {
		t.Fatalf("expected an exact verified removal receipt: %v", err)
	}
	if _, err := d.CommitMobileHerRoutineRemove(ctx, lease, target, token); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("used confirmation could be replayed: %v", err)
	}
	side.mu.Lock()
	defer side.mu.Unlock()
	if !side.removed || side.writes != 2 {
		t.Fatalf("expected only a stale and one successful commit, got %d", side.writes)
	}
}
