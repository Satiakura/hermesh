package owner

import (
	"context"
	"encoding/json"
	"net"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"connectrpc.com/connect"

	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/her/v1/herv1connect"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/local/v1/localv1connect"
	"github.com/hermeshai/hermesh/pkg/transport"
)

const androidHerModels = `{"models":[{"id":"demo/sample","name":"Sample","provider":"demo","available":true,"shown":true,"thinking_levels":["off","high"]}],"providers":[{"id":"demo","name":"Demo"}],"defaults":{"model":"demo/sample"}}`
const androidHerStorage = `{"home":"/home/user/.her","custom":false,"total":123,"parts":[{"kind":"conversations","bytes":100}]}`
const androidHerSettingsChanged = `{"session_id":"conv-b1","event":{"seq":5,"type":"settings_changed","model":"demo/sample","thinking":"high"}}`

type androidHerEnvironmentSide struct {
	herv1connect.UnimplementedHerServiceHandler
	changed chan struct{}
}

func (s *androidHerEnvironmentSide) Open(ctx context.Context, req *herv1.OpenRequest, stream *connect.ServerStream[herv1.OpenEvent]) error {
	if len(req.Setup) != 1 || req.Setup[0].Method != "bots/open" {
		return connect.NewError(connect.CodeInvalidArgument, nil)
	}
	if err := stream.Send(&herv1.OpenEvent{Kind: &herv1.OpenEvent_Opened{Opened: &herv1.Opened{
		ConnectionId: "her_fixture",
		Responses:    []*herv1.Response{{Result: []byte(`{"session_id":"conv-b1"}`)}},
	}}}); err != nil {
		return err
	}
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-s.changed:
		return stream.Send(&herv1.OpenEvent{Kind: &herv1.OpenEvent_Notification{Notification: &herv1.Notification{
			Method: "session/event", Params: []byte(androidHerSettingsChanged),
		}}})
	}
}

func (s *androidHerEnvironmentSide) Call(_ context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	result := "{}"
	switch req.GetRequest().GetMethod() {
	case "models/list", "storage/usage":
		if req.ConnectionId != "" || string(req.Request.Params) != "{}" || req.Locale != "zh-CN" {
			return nil, connect.NewError(connect.CodeInvalidArgument, nil)
		}
		if req.Request.Method == "models/list" {
			result = androidHerModels
		} else {
			result = androidHerStorage
		}
	case "session/op":
		if req.ConnectionId != "her_fixture" {
			return nil, connect.NewError(connect.CodeNotFound, nil)
		}
		var p struct {
			Session string `json:"session_id"`
			Op      struct{ Type, Model, Thinking string }
		}
		if err := json.Unmarshal(req.Request.Params, &p); err != nil || p.Session != "conv-b1" ||
			p.Op.Type != "set_model" || p.Op.Model != "demo/sample" || p.Op.Thinking != "high" || req.Locale != "zh-CN" {
			return nil, connect.NewError(connect.CodeInvalidArgument, nil)
		}
		s.changed <- struct{}{}
	default:
		return nil, connect.NewError(connect.CodeUnimplemented, nil)
	}
	return &herv1.CallResponse{Response: &herv1.Response{Result: []byte(result)}}, nil
}

// Run the Android JSON LocalService methods against a separate machine-side
// Her service. Reads work without a conversation; a model change needs the
// exact open connection and only arrives at the UI as a conversation event.
func TestAndroidHerEnvironmentUsesLiveModelSettings(t *testing.T) {
	d, err := Open(Config{DataDir: t.TempDir(), NoLocalMachine: true})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(d.Close)
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancel()
	side := &androidHerEnvironmentSide{changed: make(chan struct{}, 1)}
	mux := http.NewServeMux()
	mux.Handle(herv1connect.NewHerServiceHandler(side))
	machineEnd, ownerEnd := net.Pipe()
	go transport.ServeH2(ctx, machineEnd, mux)
	h2, err := transport.NewH2Client(ownerEnd)
	if err != nil {
		t.Fatal(err)
	}
	defer h2.Close()
	d.owner().herReach = func(_ context.Context, machine string) (herMachine, error) {
		if machine != "m_fixture" {
			return nil, connect.NewError(connect.CodeNotFound, nil)
		}
		return herRemote{her: herv1connect.NewHerServiceClient(h2, "https://her-machine", transport.ClientNoCompression)}, nil
	}
	front := httptest.NewUnstartedServer(d.LocalHandler())
	front.EnableHTTP2 = true
	front.StartTLS()
	defer front.Close()
	client := localv1connect.NewLocalServiceClient(front.Client(), front.URL, connect.WithProtoJSON())
	call := func(connection, method, params string) (*herv1.CallResponse, error) {
		return client.HerCall(ctx, &localv1.HerCallRequest{MachineId: "m_fixture", Call: &herv1.CallRequest{
			ConnectionId: connection, Locale: "zh-CN", Request: &herv1.Request{Method: method, Params: []byte(params)},
		}})
	}
	for method, want := range map[string]string{"models/list": androidHerModels, "storage/usage": androidHerStorage} {
		got, err := call("", method, "{}")
		if err != nil || string(got.GetResponse().GetResult()) != want {
			t.Fatalf("%s: got %v, %v", method, got, err)
		}
	}
	open, err := client.HerOpen(ctx, &localv1.HerOpenRequest{MachineId: "m_fixture", Open: &herv1.OpenRequest{
		Setup: []*herv1.Request{{Method: "bots/open", Params: []byte(`{"bot_id":"b1"}`)}},
	}})
	if err != nil {
		t.Fatal(err)
	}
	defer open.Close()
	if !open.Receive() || open.Msg().GetOpened().GetConnectionId() == "" {
		t.Fatalf("opening Her's conversation: %v, %v", open.Msg(), open.Err())
	}
	const change = `{"session_id":"conv-b1","op":{"type":"set_model","model":"demo/sample","thinking":"high"}}`
	if _, err := call("gone", "session/op", change); connect.CodeOf(err) != connect.CodeNotFound {
		t.Fatalf("a stale connection must not mutate Her: %v", err)
	}
	if got, err := call(open.Msg().GetOpened().GetConnectionId(), "session/op", change); err != nil ||
		string(got.GetResponse().GetResult()) != "{}" {
		t.Fatalf("setting the live conversation model: %v, %v", got, err)
	}
	if !open.Receive() || open.Msg().GetNotification().GetMethod() != "session/event" ||
		string(open.Msg().GetNotification().GetParams()) != androidHerSettingsChanged {
		t.Fatalf("the live view did not receive the applied model: %v, %v", open.Msg(), open.Err())
	}
}
