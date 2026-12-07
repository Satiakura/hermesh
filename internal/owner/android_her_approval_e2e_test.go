package owner

import (
	"context"
	"encoding/json"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"connectrpc.com/connect"

	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/local/v1/localv1connect"
)

// Narrow decisions use the open conversation tunnel. They must never be converted
// to a prompt, a replacement conversation, or an offline outbox message.
func TestAndroidHerApprovalUsesOnlyTheLiveConnection(t *testing.T) {
	side := &herSide{}
	device, _, offline, _ := herOwner(t, side)
	front := httptest.NewUnstartedServer(device.LocalHandler())
	front.EnableHTTP2 = true
	front.StartTLS()
	defer front.Close()
	client := localv1connect.NewLocalServiceClient(front.Client(), front.URL, connect.WithProtoJSON())
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	stream, err := client.HerOpen(ctx, &localv1.HerOpenRequest{MachineId: "m_1", Open: &herv1.OpenRequest{
		Setup: []*herv1.Request{{Method: "bots/open", Params: []byte(`{"bot_id":"b1"}`)}},
	}})
	if err != nil {
		t.Fatal(err)
	}
	defer stream.Close()
	if !stream.Receive() {
		t.Fatalf("Her conversation did not open: %v", stream.Err())
	}
	opened := stream.Msg().GetOpened()
	connection := opened.GetConnectionId()
	if connection == "" || len(opened.GetResponses()) != 1 ||
		string(opened.GetResponses()[0].GetResult()) != `{"session_id":"conv-b1"}` {
		t.Fatalf("wrong conversation connection: %v", opened)
	}

	const allow = `{"session_id":"conv-b1","op":{"type":"approval","call_id":"her-call","decision":{"type":"approve"}}}`
	const deny = `{"session_id":"conv-b1","op":{"type":"agent_approval","agent":"child","call_id":"child-call","decision":{"type":"deny"}}}`
	call := func(id, params string) error {
		result, err := client.HerCall(ctx, &localv1.HerCallRequest{MachineId: "m_1", Call: &herv1.CallRequest{
			ConnectionId: id, Locale: "zh-CN", Request: &herv1.Request{Method: "session/op", Params: []byte(params)},
		}})
		if err == nil && (result.GetResponse().GetError() != nil || string(result.GetResponse().GetResult()) != `{}`) {
			t.Fatalf("decision was not accepted on the conversation: %v", result)
		}
		return err
	}
	if err := call(connection, allow); err != nil {
		t.Fatalf("approve this Her call once: %v", err)
	}
	if err := call(connection, deny); err != nil {
		t.Fatalf("deny the exact child call: %v", err)
	}
	if err := call("gone_after_review", allow); connect.CodeOf(err) != connect.CodeNotFound {
		t.Fatalf("an expired connection must fail: %v", err)
	}
	offline.Store(true)
	if err := call(connection, deny); connect.CodeOf(err) != connect.CodeUnavailable {
		t.Fatalf("offline denial must fail without queuing: %v", err)
	}
	waiting, err := client.ListHerWaiting(ctx, &localv1.ListHerWaitingRequest{MachineId: "m_1"})
	if err != nil || len(waiting.GetWaiting()) != 0 {
		t.Fatalf("permission decision entered the offline message outbox: %v, %v", waiting, err)
	}
	side.mu.Lock()
	defer side.mu.Unlock()
	if len(side.opens) != 1 || len(side.ops) != 2 {
		t.Fatalf("expected one conversation and two live decisions: %v, %v", side.opens, side.ops)
	}
	for i, expected := range []string{allow, deny} {
		body, ok := strings.CutPrefix(side.ops[i], connection+" session/op ")
		var got, want map[string]any
		if !ok || json.Unmarshal([]byte(body), &got) != nil || json.Unmarshal([]byte(expected), &want) != nil {
			t.Fatalf("wrong operation or connection: %s", side.ops[i])
		}
		gotBody, _ := json.Marshal(got)
		wantBody, _ := json.Marshal(want)
		if string(gotBody) != string(wantBody) {
			t.Fatalf("decision changed in transport: %s, wanted %s", gotBody, wantBody)
		}
	}
}
