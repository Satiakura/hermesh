package owner

import (
	"context"
	"os"
	"testing"
	"time"

	"connectrpc.com/connect"

	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	"github.com/hermeshai/hermesh/pkg/identity"
)

func TestAndroidHerOutboxDiscardCancelsOnlyExactLocalWaitingMessage(t *testing.T) {
	side := &herSide{}
	d, o, down, _ := herOwner(t, side)
	key, err := identity.GenerateKey()
	if err != nil {
		t.Fatal(err)
	}
	o.ownerID, o.rootPub = identity.OwnerID(identity.MarshalPublicKey(key.Public())), key.Public()
	machine := identity.MachineID([]byte("Android outbox fixture"))
	reach := o.herReach
	delivering := make(chan struct{}, 1)
	resume := make(chan struct{})
	o.herReach = func(ctx context.Context, id string) (herMachine, error) {
		if id != machine {
			return nil, connect.NewError(connect.CodeNotFound, nil)
		}
		if !down.Load() {
			select {
			case delivering <- struct{}{}:
			default:
			}
			select {
			case <-resume:
			case <-ctx.Done():
				return nil, ctx.Err()
			}
		}
		return reach(ctx, "m_1")
	}
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	l := &localService{d: d}
	down.Store(true)
	main, work := "", "work-conversation"
	send := func(id, conversation, text string, pictures []*localv1.HerPicture) *localv1.HerWaiting {
		t.Helper()
		reply, err := l.HerSend(ctx, &localv1.HerSendRequest{Id: id, MachineId: machine, BotId: "her", Conversation: conversation,
			Text: text, Pictures: pictures})
		if err != nil || reply.GetWaiting().GetId() != id || reply.GetDelivered() {
			t.Fatalf("send %s did not wait: %v %v", id, reply, err)
		}
		return reply.GetWaiting()
	}
	drop := send("hw_drop", work, "do not send", []*localv1.HerPicture{{Name: "image.png", Data: []byte("fixture attachment")}})
	next := send("hw_keep", main, "keep this message", nil)
	target := MobileHerOutboxTarget{Owner: o.ownerID, Device: identity.KeyID(key.Public()), Machine: machine,
		Bot: "her", Conversation: &work, ID: drop.Id}
	bad := []struct {
		mutate func(*MobileHerOutboxTarget)
		code   connect.Code
	}{
		{func(candidate *MobileHerOutboxTarget) { candidate.Owner = identity.OwnerID([]byte("different owner")) }, connect.CodeFailedPrecondition},
		{func(candidate *MobileHerOutboxTarget) {
			candidate.Device = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
		}, connect.CodeFailedPrecondition},
		{func(candidate *MobileHerOutboxTarget) {
			candidate.Machine = identity.MachineID([]byte("different machine"))
		}, connect.CodeNotFound},
		{func(candidate *MobileHerOutboxTarget) { candidate.Bot = "other-bot" }, connect.CodeNotFound},
		{func(candidate *MobileHerOutboxTarget) { candidate.Conversation = &main }, connect.CodeNotFound},
	}
	for i, test := range bad {
		candidate := target
		test.mutate(&candidate)
		if err := d.DiscardMobileHerWaiting(ctx, candidate); connect.CodeOf(err) != test.code {
			t.Fatalf("invalid target %d: %v", i, err)
		}
	}
	if err := d.DiscardMobileHerWaiting(ctx, target); err != nil {
		t.Fatal(err)
	}
	if err := d.DiscardMobileHerWaiting(ctx, target); connect.CodeOf(err) != connect.CodeNotFound {
		t.Fatalf("discard twice: %v", err)
	}
	if len(drop.GetLocalPaths()) != 1 {
		t.Fatalf("no saved picture: %v", drop)
	}
	if _, err := os.Stat(drop.LocalPaths[0]); !os.IsNotExist(err) {
		t.Fatalf("saved copy of discarded picture remains: %v", err)
	}
	list, err := l.ListHerWaiting(ctx, &localv1.ListHerWaitingRequest{MachineId: machine, BotId: "her"})
	if err != nil || len(list.GetWaiting()) != 1 || list.Waiting[0].GetId() != next.Id || len(side.prompts(t)) != 0 {
		t.Fatalf("discard affected another row or reached the host: %v %v", list, err)
	}

	down.Store(false)
	finished := make(chan bool, 1)
	go func() { finished <- o.flushWaiting(ctx) }()
	select {
	case <-delivering:
	case <-ctx.Done():
		t.Fatal("background sender never acquired the delivery lock")
	}
	inFlight := target
	inFlight.ID, inFlight.Conversation = next.Id, &main
	discardErr := d.DiscardMobileHerWaiting(ctx, inFlight)
	close(resume)
	if connect.CodeOf(discardErr) != connect.CodeAborted {
		t.Fatalf("in-flight discard was not rejected: %v", discardErr)
	}
	select {
	case stillWaiting := <-finished:
		if stillWaiting {
			t.Fatal("the second message did not reach the host")
		}
	case <-ctx.Done():
		t.Fatal("the restored machine did not answer")
	}
	if got := side.prompts(t); !equal(got, []string{"conv-her: keep this message"}) {
		t.Fatalf("the host received %q", got)
	}
	if err := d.DiscardMobileHerWaiting(ctx, inFlight); connect.CodeOf(err) != connect.CodeNotFound {
		t.Fatalf("already delivered message was not rejected: %v", err)
	}
}
