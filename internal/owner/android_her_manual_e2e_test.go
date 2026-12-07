package owner

import (
	"context"
	"net"
	"net/http"
	"sync/atomic"
	"testing"
	"time"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/her/v1/herv1connect"
	"github.com/hermeshai/hermesh/pkg/identity"
	"github.com/hermeshai/hermesh/pkg/transport"
)

const manualHerChanged = `{"session_id":"conv-live","event":{"seq":1,"type":"settings_changed","permission_mode":"manual"}}`

type androidHerManualSide struct {
	herv1connect.UnimplementedHerServiceHandler
	attached atomic.Bool
	changed  chan struct{}
}

func (s *androidHerManualSide) Open(ctx context.Context, req *herv1.OpenRequest, stream *connect.ServerStream[herv1.OpenEvent]) error {
	if len(req.Setup) != 1 || req.Setup[0].Method != "bots/open" {
		return connect.NewError(connect.CodeInvalidArgument, nil)
	}
	s.attached.Store(true)
	defer s.attached.Store(false)
	if err := stream.Send(&herv1.OpenEvent{Kind: &herv1.OpenEvent_Opened{Opened: &herv1.Opened{
		ConnectionId: "live-connection",
		Responses: []*herv1.Response{{Result: []byte(`{"session_id":"conv-live","snapshot":{"session":{
			"session_id":"conv-live","permission_mode":"auto"}}}`)}},
	}}}); err != nil {
		return err
	}
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-s.changed:
		return stream.Send(&herv1.OpenEvent{Kind: &herv1.OpenEvent_Notification{Notification: &herv1.Notification{
			Method: "session/event", Params: []byte(manualHerChanged),
		}}})
	}
}

func (s *androidHerManualSide) Call(_ context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	if !s.attached.Load() || req.GetConnectionId() != "live-connection" {
		return nil, connect.NewError(connect.CodeNotFound, nil)
	}
	const expected = `{"op":{"mode":"manual","type":"set_permission_mode"},"session_id":"conv-live"}`
	if req.GetRequest().GetMethod() != "session/op" || string(req.GetRequest().GetParams()) != expected || req.GetLocale() != "zh-CN" {
		return &herv1.CallResponse{Response: &herv1.Response{Error: &herv1.Error{Code: -32013, Message: "not attached"}}}, nil
	}
	s.changed <- struct{}{}
	return &herv1.CallResponse{Response: &herv1.Response{Result: []byte("{}")}}, nil
}

func TestAndroidHerAskEveryTimeOnlyUpdatesAttachedConversation(t *testing.T) {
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
	o := d.owner()
	o.ownerID, o.rootPub = identity.OwnerID(identity.MarshalPublicKey(key.Public())), key.Public()
	machine, device := identity.MachineID([]byte("manual mode fixture machine")), identity.KeyID(key.Public())
	side := &androidHerManualSide{changed: make(chan struct{}, 1)}
	mux := http.NewServeMux()
	mux.Handle(herv1connect.NewHerServiceHandler(side))
	a, b := net.Pipe()
	go transport.ServeH2(ctx, a, mux)
	h2, err := transport.NewH2Client(b)
	if err != nil {
		t.Fatal(err)
	}
	defer h2.Close()
	o.herReach = func(_ context.Context, machineID string) (herMachine, error) {
		if machineID != machine {
			return nil, connect.NewError(connect.CodeNotFound, nil)
		}
		return herRemote{her: herv1connect.NewHerServiceClient(h2, "https://her-machine", transport.ClientNoCompression),
			forget: func() {}}, nil
	}
	remote := herv1connect.NewHerServiceClient(h2, "https://her-machine", transport.ClientNoCompression)
	opens, err := remote.Open(ctx, &herv1.OpenRequest{
		Setup: []*herv1.Request{{Method: "bots/open", Params: []byte(`{"bot_id":"b1"}`)}},
	})
	if err != nil {
		t.Fatal(err)
	}
	defer opens.Close()
	if !opens.Receive() || opens.Msg().GetOpened().GetConnectionId() == "" {
		t.Fatalf("Her conversation did not open: %v", opens.Err())
	}
	target := MobileHerManualTarget{
		Owner: o.ownerID, Device: device, Machine: machine, Locale: "zh-CN",
		Session: "conv-live", Connection: opens.Msg().GetOpened().GetConnectionId(),
	}
	for _, bad := range []struct {
		name, mutate string
		code         connect.Code
	}{
		{"workspace", identity.OwnerID([]byte("different workspace")), connect.CodeFailedPrecondition},
		{"device", device + "x", connect.CodeFailedPrecondition},
		{"machine", identity.MachineID([]byte("different computer")), connect.CodeNotFound},
		{"connection", "expired-connection", connect.CodeNotFound},
		{"session", "different-conversation", connect.CodeFailedPrecondition},
	} {
		wrong := target
		switch bad.name {
		case "workspace":
			wrong.Owner = bad.mutate
		case "device":
			wrong.Device = bad.mutate
		case "machine":
			wrong.Machine = bad.mutate
		case "connection":
			wrong.Connection = bad.mutate
		case "session":
			wrong.Session = bad.mutate
		}
		if err := d.RestoreMobileHerApprovalPrompts(ctx, wrong); connect.CodeOf(err) != bad.code {
			t.Fatalf("a different %s should not change the mode: %v", bad.name, err)
		}
	}
	if err := d.RestoreMobileHerApprovalPrompts(ctx, target); err != nil {
		t.Fatal(err)
	}
	if !opens.Receive() || string(opens.Msg().GetNotification().GetParams()) != manualHerChanged {
		t.Fatalf("the attached caller did not observe the accepted manual mode: %v %v", opens.Msg(), opens.Err())
	}
	if opens.Receive() || opens.Err() != nil {
		t.Fatalf("expected conversation stream to close cleanly: %v", opens.Err())
	}
	if err := d.RestoreMobileHerApprovalPrompts(ctx, target); connect.CodeOf(err) != connect.CodeNotFound {
		t.Fatalf("a closed stream must not create or queue a change: %v", err)
	}
}
