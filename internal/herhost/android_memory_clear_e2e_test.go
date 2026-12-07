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

func TestAndroidHerMemoryClearGatewayRequiresAttachmentAndReview(t *testing.T) {
	digest := strings.Repeat("d", 64)
	var forwarded atomic.Int32
	socket := fakeHer(t, func(req map[string]any, c net.Conn) {
		method, _ := req["method"].(string)
		params, _ := req["params"].(map[string]any)
		var result any
		switch method {
		case "bots/open":
			result = map[string]string{"session_id": "bound-session"}
		case MemoryClearPrepareMethod:
			forwarded.Add(1)
			if len(params) != 1 || params["bot_id"] != "b1" {
				t.Error("daemon preview received unscoped parameters")
			}
			result = map[string]any{"bot_id": "b1", "digest": digest, "file_count": 2, "total_bytes": 19, "path": "/private"}
		case MemoryClearCommitMethod:
			forwarded.Add(1)
			if len(params) != 2 || params["bot_id"] != "b1" || params["digest"] != digest {
				t.Error("daemon commit received unreviewed parameters")
			}
			result = map[string]any{"bot_id": "b1", "digest": digest, "file_count": 2, "cleared": true, "trash_path": "/private"}
		default:
			t.Errorf("unexpected daemon method %s", method)
		}
		raw, _ := json.Marshal(result)
		if _, err := fmt.Fprintf(c, `{"jsonrpc":"2.0","id":%v,"result":%s}`+"\n", req["id"], raw); err != nil {
			t.Error(err)
		}
	})
	h := New(Config{Socket: socket, Version: "fixture"})
	h.stop, h.snap = func() {}, newSnapshot("fixture", []string{"bots/open", MemoryClearPrepareMethod, MemoryClearCommitMethod}, nil)
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancel()
	for _, method := range []string{MemoryClearPrepareMethod, MemoryClearCommitMethod} {
		// The console and Open setup use check rather than the session-bound
		// unary route, so neither permits the mutation.
		if _, err := check(method, []byte(`{"bot_id":"b1"}`)); connect.CodeOf(err) != connect.CodeFailedPrecondition {
			t.Fatal("a guarded memory operation was allowed as a generic command")
		}
		if err := h.Open(ctx, &herv1.OpenRequest{Setup: []*herv1.Request{{Method: method}}}, func(*herv1.OpenEvent) error {
			t.Error("unguarded memory operation reached stream setup")
			return nil
		}); connect.CodeOf(err) != connect.CodeFailedPrecondition {
			t.Fatalf("unguarded setup was not refused: %v", err)
		}
	}
	opened, done := make(chan string, 1), make(chan error, 1)
	go func() {
		done <- h.Open(ctx, &herv1.OpenRequest{Setup: []*herv1.Request{{
			Method: "bots/open", Params: []byte(`{"bot_id":"b1"}`),
		}}}, func(e *herv1.OpenEvent) error {
			if e.GetOpened() != nil {
				opened <- e.GetOpened().GetConnectionId()
			}
			return nil
		})
	}()
	var connection string
	select {
	case connection = <-opened:
	case err := <-done:
		t.Fatalf("could not attach fixture conversation: %v", err)
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	call := func(conn, method, bot, session, review string) (*herv1.CallResponse, error) {
		body, _ := json.Marshal(MemoryClearRequest{BotID: bot, SessionID: session, Digest: review})
		return h.Call(ctx, &herv1.CallRequest{ConnectionId: conn, Request: &herv1.Request{Method: method, Params: body}})
	}
	for _, tc := range []struct{ conn, method, bot, session, review string }{
		{"", MemoryClearPrepareMethod, "b1", "bound-session", ""},
		{connection, MemoryClearPrepareMethod, "b2", "bound-session", ""},
		{connection, MemoryClearPrepareMethod, "b1", "other-session", ""},
		{connection, MemoryClearCommitMethod, "b1", "bound-session", digest},
	} {
		if _, err := call(tc.conn, tc.method, tc.bot, tc.session, tc.review); connect.CodeOf(err) != connect.CodeFailedPrecondition {
			t.Fatalf("unattached or unreviewed memory request was accepted: %v", err)
		}
	}
	if forwarded.Load() != 0 {
		t.Fatal("unattached request reached the daemon")
	}
	prepared, err := call(connection, MemoryClearPrepareMethod, "b1", "bound-session", "")
	if err != nil || strings.Contains(string(prepared.GetResponse().GetResult()), "/private") {
		t.Fatalf("the reviewed memory plan was lost or exposed private paths: %v", err)
	}
	cleared, err := call(connection, MemoryClearCommitMethod, "b1", "bound-session", digest)
	if err != nil || strings.Contains(string(cleared.GetResponse().GetResult()), "/private") {
		t.Fatalf("the exact memory receipt was lost or exposed private paths: %v", err)
	}
	if _, err := call(connection, MemoryClearCommitMethod, "b1", "bound-session", digest); connect.CodeOf(err) != connect.CodeFailedPrecondition ||
		forwarded.Load() != 2 {
		t.Fatalf("committing the same memory review reached the daemon twice: %v", err)
	}
	cancel()
	select {
	case <-done:
	case <-time.After(time.Second):
		t.Fatal("fixture stream did not close")
	}
}
