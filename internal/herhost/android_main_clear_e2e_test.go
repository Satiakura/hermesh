package herhost

import (
	"context"
	"encoding/json"
	"fmt"
	"net"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
)

func TestAndroidHerMainClearGatewayVerifiesAbsenceOnIndependentConnection(t *testing.T) {
	const bot, session = "b1", "exact-old-main"
	const unsupported, stillPresent, misleadingAbsence, confirmed = 0, 1, 2, 3
	digests := []string{"", strings.Repeat("a", 64), strings.Repeat("b", 64), strings.Repeat("c", 64)}
	var mode, previews, verifications, commits atomic.Int32
	var held struct {
		sync.Mutex
		conn net.Conn
	}
	count := 6
	socket := fakeHer(t, func(req map[string]any, conn net.Conn) {
		method, _ := req["method"].(string)
		params, _ := req["params"].(map[string]any)
		replyError := func(code int, kind string) {
			if _, err := fmt.Fprintf(conn, `{"jsonrpc":"2.0","id":%v,"error":{"code":%d,"message":"fixture","data":{"kind":%q}}}`+"\n",
				req["id"], code, kind); err != nil {
				t.Error(err)
			}
		}
		held.Lock()
		if method == "bots/open" {
			if held.conn != nil {
				t.Error("the readback unexpectedly opened a new main conversation")
			}
			held.conn = conn
		}
		old := held.conn
		held.Unlock()
		current := mode.Load()
		var result any
		switch method {
		case "bots/open":
			result = map[string]string{"session_id": session}
		case MainClearPrepareMethod:
			if len(params) != 2 || params["bot_id"] != bot || params["session_id"] != session {
				t.Errorf("prepare or readback did not target the exact bot and old main: %v", params)
			}
			if conn == old {
				previews.Add(1)
				if current == unsupported {
					replyError(-32601, "unsupported")
					return
				}
			} else {
				verifications.Add(1)
				switch current {
				case misleadingAbsence:
					// Right numeric code with a different kind must not attest absence.
					replyError(-32002, "bot_not_found")
					return
				case confirmed:
					// Only the independent verifier still works after the old attachment detaches.
					old.Close()
					replyError(-32002, "session_not_found")
					return
				}
			}
			result = MainClearPlan{BotID: bot, SessionID: session, Digest: digests[current], MessageCount: &count}
		case MainClearCommitMethod:
			commits.Add(1)
			if conn != old || len(params) != 3 || params["bot_id"] != bot || params["session_id"] != session || params["digest"] != digests[current] {
				t.Errorf("commit did not use the reviewed held attachment and exact proof: %v", params)
			}
			result = MainClearReceipt{BotID: bot, SessionID: session, Digest: digests[current], Cleared: true}
		default:
			t.Errorf("unexpected daemon RPC, including any legacy fallback: %s", method)
		}
		raw, _ := json.Marshal(result)
		if _, err := fmt.Fprintf(conn, `{"jsonrpc":"2.0","id":%v,"result":%s}`+"\n", req["id"], raw); err != nil {
			t.Error(err)
		}
	})
	h := New(Config{Socket: socket, Version: "fixture"})
	h.stop, h.snap = func() {}, newSnapshot("fixture", []string{"bots/open", "bots/clear", MainClearPrepareMethod, MainClearCommitMethod}, nil)
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancel()
	for _, method := range []string{MainClearPrepareMethod, MainClearCommitMethod} {
		if _, err := check(method, []byte(`{"bot_id":"b1","session_id":"exact-old-main"}`)); connect.CodeOf(err) != connect.CodeFailedPrecondition {
			t.Fatalf("generic route admitted guarded clear method %s: %v", method, err)
		}
	}
	opened, done := make(chan string, 1), make(chan error, 1)
	go func() {
		done <- h.Open(ctx, &herv1.OpenRequest{Setup: []*herv1.Request{{Method: "bots/open", Params: []byte(`{"bot_id":"b1"}`)}}}, func(event *herv1.OpenEvent) error {
			if event.GetOpened() != nil {
				opened <- event.GetOpened().GetConnectionId()
			}
			return nil
		})
	}()
	var connection string
	select {
	case connection = <-opened:
	case err := <-done:
		t.Fatalf("could not attach test main: %v", err)
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	call := func(conn, method, selectedBot, selectedSession, digest string) (*herv1.CallResponse, error) {
		raw, _ := json.Marshal(MainClearRequest{BotID: selectedBot, SessionID: selectedSession, Digest: digest})
		return h.Call(ctx, &herv1.CallRequest{ConnectionId: conn, Request: &herv1.Request{Method: method, Params: raw}})
	}
	for _, tc := range []struct{ conn, method, bot, session, digest string }{
		{"", MainClearPrepareMethod, bot, session, ""},
		{connection, MainClearPrepareMethod, "b2", session, ""},
		{connection, MainClearPrepareMethod, bot, "wrong-session", ""},
		{connection, MainClearCommitMethod, bot, session, digests[stillPresent]},
	} {
		if _, err := call(tc.conn, tc.method, tc.bot, tc.session, tc.digest); connect.CodeOf(err) != connect.CodeFailedPrecondition {
			t.Fatalf("unattached or unreviewed clear request reached the daemon: %v", err)
		}
	}
	if previews.Load() != 0 || commits.Load() != 0 || verifications.Load() != 0 {
		t.Fatal("an out-of-scope request reached local IPC")
	}
	if _, err := call(connection, MainClearPrepareMethod, bot, session, ""); connect.CodeOf(err) != connect.CodeUnimplemented {
		t.Fatalf("legacy fallback was attempted instead of reporting unsupported: %v", err)
	}
	for ix := stillPresent; ix <= confirmed; ix++ {
		mode.Store(int32(ix))
		offer, err := call(connection, MainClearPrepareMethod, bot, session, "")
		var plan MainClearPlan
		if err != nil || json.Unmarshal(offer.GetResponse().GetResult(), &plan) != nil || !plan.Valid(bot, session) || plan.Digest != digests[ix] {
			t.Fatalf("the daemon did not review the exact old main: %v", err)
		}
		if ix > stillPresent {
			if _, err := call(connection, MainClearCommitMethod, bot, session, digests[ix-1]); connect.CodeOf(err) != connect.CodeFailedPrecondition {
				t.Fatalf("the stale proof remained valid after a fresh review: %v", err)
			}
		}
		reply, err := call(connection, MainClearCommitMethod, bot, session, digests[ix])
		if ix != confirmed {
			if connect.CodeOf(err) != connect.CodeUnavailable {
				t.Fatalf("an exact-looking clear receipt passed without the required typed absence (scenario %d): %v", ix, err)
			}
		} else {
			var receipt MainClearReceipt
			if err != nil || json.Unmarshal(reply.GetResponse().GetResult(), &receipt) != nil || !receipt.Matches(bot, session, digests[ix]) {
				t.Fatalf("the independent readback could not verify the cleared main after detach: %v", err)
			}
		}
		if _, err := call(connection, MainClearCommitMethod, bot, session, digests[ix]); connect.CodeOf(err) != connect.CodeFailedPrecondition || commits.Load() != int32(ix) {
			t.Fatalf("the prior clear proof could be replayed: %v", err)
		}
	}
	if previews.Load() != 4 || verifications.Load() != 3 || commits.Load() != 3 {
		t.Fatalf("unexpected IPC counts: %d reviews, %d verifications, %d commits", previews.Load(), verifications.Load(), commits.Load())
	}
	cancel()
	select {
	case <-done:
	case <-time.After(time.Second):
		t.Fatal("old main fixture stream did not close")
	}
}
