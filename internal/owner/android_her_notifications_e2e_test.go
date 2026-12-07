package owner

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/http"
	"sync"
	"testing"
	"time"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/her/v1/herv1connect"
	"github.com/hermeshai/hermesh/pkg/identity"
	"github.com/hermeshai/hermesh/pkg/transport"
)

type androidHerNotificationsSide struct {
	herv1connect.UnimplementedHerServiceHandler
	mu        sync.Mutex
	next      int
	writes    int
	muted     bool
	listeners map[string]chan string
}

func androidHerNotificationBot(muted bool) string {
	if muted {
		return `{"id":"her","default":true,"muted":true,"name":"Her"}`
	}
	// Older Her versions omit false rather than serializing it.
	return `{"id":"her","default":true,"name":"Her"}`
}

func (side *androidHerNotificationsSide) Open(ctx context.Context, req *herv1.OpenRequest, stream *connect.ServerStream[herv1.OpenEvent]) error {
	if len(req.GetSetup()) != 1 || req.GetSetup()[0].GetMethod() != "bots/subscribe" {
		return connect.NewError(connect.CodeInvalidArgument, errors.New("expected a bot subscription"))
	}
	side.mu.Lock()
	side.next++
	connection := fmt.Sprintf("notifications-%d", side.next)
	events := make(chan string, 4)
	side.listeners[connection] = events
	initial := `{"bots":[` + androidHerNotificationBot(side.muted) + `]}`
	side.mu.Unlock()
	defer func() {
		side.mu.Lock()
		defer side.mu.Unlock()
		delete(side.listeners, connection)
	}()
	if err := stream.Send(&herv1.OpenEvent{Kind: &herv1.OpenEvent_Opened{Opened: &herv1.Opened{
		ConnectionId: connection, Responses: []*herv1.Response{{Result: []byte(initial)}},
	}}}); err != nil {
		return err
	}
	for {
		select {
		case <-ctx.Done():
			return ctx.Err()
		case event := <-events:
			if err := stream.Send(&herv1.OpenEvent{Kind: &herv1.OpenEvent_Notification{Notification: &herv1.Notification{
				Method: "bots/changed", Params: []byte(event),
			}}}); err != nil {
				return err
			}
		}
	}
}

func (side *androidHerNotificationsSide) Call(_ context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	side.mu.Lock()
	defer side.mu.Unlock()
	if _, live := side.listeners[req.GetConnectionId()]; !live {
		return nil, connect.NewError(connect.CodeNotFound, errors.New("subscription ended"))
	}
	raw := string(req.GetRequest().GetParams())
	if req.GetRequest().GetMethod() != "bots/update" || req.GetLocale() != "zh-CN" ||
		raw != `{"bot_id":"her","muted":true}` && raw != `{"bot_id":"her","muted":false}` {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("unexpected bot or preference"))
	}
	var input struct{ Muted bool }
	if err := json.Unmarshal(req.GetRequest().GetParams(), &input); err != nil {
		return nil, err
	}
	side.writes++
	side.muted = input.Muted
	bot := androidHerNotificationBot(side.muted)
	for _, listener := range side.listeners {
		listener <- `{"bots":[` + bot + `]}`
	}
	return &herv1.CallResponse{Response: &herv1.Response{Result: []byte(`{"bot":` + bot + `}`)}}, nil
}

func TestAndroidHerNotificationsAcrossDevices(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancel()
	d, err := Open(Config{DataDir: t.TempDir(), NoLocalMachine: true})
	if err != nil {
		t.Fatal(err)
	}
	defer d.Close()
	key, err := identity.GenerateKey()
	if err != nil {
		t.Fatal(err)
	}
	alternate, err := identity.GenerateKey()
	if err != nil {
		t.Fatal(err)
	}
	o := d.owner()
	o.ownerID, o.rootPub = identity.OwnerID(identity.MarshalPublicKey(key.Public())), key.Public()
	machine, device := identity.MachineID([]byte("Her notifications fixture")), identity.KeyID(key.Public())
	side := &androidHerNotificationsSide{listeners: map[string]chan string{}}
	mux := http.NewServeMux()
	mux.Handle(herv1connect.NewHerServiceHandler(side))
	a, b := net.Pipe()
	go transport.ServeH2(ctx, a, mux)
	h2, err := transport.NewH2Client(b)
	if err != nil {
		t.Fatal(err)
	}
	defer h2.Close()
	remote := herv1connect.NewHerServiceClient(h2, "https://her-machine", transport.ClientNoCompression)
	o.herReach = func(_ context.Context, selected string) (herMachine, error) {
		if selected != machine {
			return nil, connect.NewError(connect.CodeNotFound, errors.New("wrong fixture machine"))
		}
		return herRemote{her: remote}, nil
	}
	firstCtx, stopFirst := context.WithCancel(ctx)
	defer stopFirst()
	open := func(ctx context.Context) *connect.ServerStreamForClient[herv1.OpenEvent] {
		t.Helper()
		stream, err := remote.Open(ctx, &herv1.OpenRequest{
			Setup: []*herv1.Request{{Method: "bots/subscribe", Params: []byte(`{}`)}},
		})
		if err != nil {
			t.Fatal(err)
		}
		if !stream.Receive() || stream.Msg().GetOpened().GetConnectionId() == "" {
			t.Fatalf("cannot open notifications subscription: %v", stream.Err())
		}
		t.Cleanup(func() { _ = stream.Close() })
		return stream
	}
	first, second := open(firstCtx), open(ctx)
	mute := true
	target := MobileHerNotificationsTarget{Owner: o.ownerID, Device: device, Machine: machine, Bot: "her",
		Connection: first.Msg().GetOpened().GetConnectionId(), Locale: "zh-CN", Muted: &mute}
	for _, failure := range []struct {
		change func(*MobileHerNotificationsTarget)
		code   connect.Code
	}{
		{func(r *MobileHerNotificationsTarget) { r.Owner = identity.OwnerID([]byte("wrong owner")) }, connect.CodeFailedPrecondition},
		{func(r *MobileHerNotificationsTarget) { r.Device = identity.KeyID(alternate.Public()) }, connect.CodeFailedPrecondition},
		{func(r *MobileHerNotificationsTarget) { r.Machine = identity.MachineID([]byte("wrong machine")) }, connect.CodeNotFound},
		{func(r *MobileHerNotificationsTarget) { r.Bot = "other" }, connect.CodeInvalidArgument},
		{func(r *MobileHerNotificationsTarget) { r.Connection = "stale" }, connect.CodeNotFound},
	} {
		wrong := target
		failure.change(&wrong)
		if result, err := d.SetMobileHerNotifications(ctx, wrong); result != nil || connect.CodeOf(err) != failure.code {
			t.Fatalf("wrong notification scope was not rejected: %v %v", result, err)
		}
	}
	for _, want := range []bool{true, false} {
		target.Muted = &want
		receipt, err := d.SetMobileHerNotifications(ctx, target)
		if err != nil || receipt.BotID != target.Bot || receipt.Muted != want {
			t.Fatalf("no exact notification receipt: %v %v", receipt, err)
		}
		for _, stream := range []*connect.ServerStreamForClient[herv1.OpenEvent]{first, second} {
			if !stream.Receive() || string(stream.Msg().GetNotification().GetParams()) != `{"bots":[`+androidHerNotificationBot(want)+`]}` {
				t.Fatalf("another subscriber did not observe the confirmed preference: %v", stream.Err())
			}
		}
	}
	stopFirst()
	tick := time.NewTicker(10 * time.Millisecond)
	defer tick.Stop()
	for {
		side.mu.Lock()
		_, stillOpen := side.listeners[target.Connection]
		side.mu.Unlock()
		if !stillOpen {
			break
		}
		select {
		case <-ctx.Done():
			t.Fatal("notification connection did not close")
		case <-tick.C:
		}
	}
	if _, err := d.SetMobileHerNotifications(ctx, target); connect.CodeOf(err) != connect.CodeNotFound {
		t.Fatalf("a closed subscription must not change notifications: %v", err)
	}
	side.mu.Lock()
	defer side.mu.Unlock()
	if side.writes != 2 || side.muted {
		t.Fatalf("expected only the confirmed mute and unmute, got %d writes and muted=%v", side.writes, side.muted)
	}
}
