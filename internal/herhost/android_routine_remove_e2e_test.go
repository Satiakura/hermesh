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

func TestAndroidHerRoutineRemoveGatewayRequiresExactReviewAndReadback(t *testing.T) {
	const bot, session, routine = "b1", "selected-session", "r_exact"
	digest, nextDigest := strings.Repeat("a", 64), strings.Repeat("b", 64)
	var prepares, commits, mode atomic.Int32
	var removed atomic.Bool
	socket := fakeHer(t, func(req map[string]any, c net.Conn) {
		method, _ := req["method"].(string)
		params, _ := req["params"].(map[string]any)
		var result any
		replyError := func(code int, kind string) {
			if _, err := fmt.Fprintf(c, `{"jsonrpc":"2.0","id":%v,"error":{"code":%d,"message":"fixture","data":{"kind":%q}}}`+"\n", req["id"], code, kind); err != nil {
				t.Error(err)
			}
		}
		wantedDigest := digest
		if mode.Load() == 1 {
			wantedDigest = nextDigest
		}
		switch method {
		case "bots/open":
			result = map[string]string{"session_id": session}
		case RoutineRemovePrepareMethod:
			prepares.Add(1)
			if len(params) != 2 || params["bot_id"] != bot || params["routine_id"] != routine {
				t.Errorf("daemon prepare/readback did not receive exactly the selected bot and routine: %v", params)
			}
			if mode.Load() == 2 {
				replyError(-32601, "unsupported")
				return
			}
			if removed.Load() {
				replyError(-32043, "routine_not_found")
				return
			}
			result = RoutineRemovePlan{BotID: bot, RoutineID: routine, Digest: wantedDigest, Name: "Fixture task", When: "Daily", State: "paused"}
		case RoutineRemoveCommitMethod:
			commits.Add(1)
			if len(params) != 3 || params["bot_id"] != bot || params["routine_id"] != routine || params["digest"] != wantedDigest {
				t.Errorf("daemon commit did not receive exactly the reviewed bot, routine and digest: %v", params)
			}
			removed.Store(mode.Load() == 1)
			// An exact-looking receipt is not enough while prepare can still find the task.
			result = RoutineRemoveReceipt{BotID: bot, RoutineID: routine, Digest: wantedDigest, Removed: true}
		default:
			t.Errorf("unexpected daemon method, including any legacy fallback: %s", method)
		}
		raw, _ := json.Marshal(result)
		if _, err := fmt.Fprintf(c, `{"jsonrpc":"2.0","id":%v,"result":%s}`+"\n", req["id"], raw); err != nil {
			t.Error(err)
		}
	})
	h := New(Config{Socket: socket, Version: "fixture"})
	h.stop, h.snap = func() {}, newSnapshot("fixture", []string{"bots/open", "bots/routine_delete", RoutineRemovePrepareMethod, RoutineRemoveCommitMethod}, nil)
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancel()
	for _, method := range []string{RoutineRemovePrepareMethod, RoutineRemoveCommitMethod} {
		if _, err := check(method, []byte(`{"bot_id":"b1","routine_id":"r_exact"}`)); connect.CodeOf(err) != connect.CodeFailedPrecondition {
			t.Fatalf("unguarded %s allowed: %v", method, err)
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
		t.Fatalf("could not attach fixture: %v", err)
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	call := func(conn, method, selectedBot, selectedSession, selectedRoutine, proof string) (*herv1.CallResponse, error) {
		raw, _ := json.Marshal(RoutineRemoveRequest{BotID: selectedBot, RoutineID: selectedRoutine, SessionID: selectedSession, Digest: proof})
		return h.Call(ctx, &herv1.CallRequest{ConnectionId: conn, Request: &herv1.Request{Method: method, Params: raw}})
	}
	for _, tc := range []struct{ conn, method, bot, session, proof string }{
		{"", RoutineRemovePrepareMethod, bot, session, ""},
		{connection, RoutineRemovePrepareMethod, "b2", session, ""},
		{connection, RoutineRemovePrepareMethod, bot, "other-session", ""},
		{connection, RoutineRemoveCommitMethod, bot, session, digest},
	} {
		if _, err := call(tc.conn, tc.method, tc.bot, tc.session, routine, tc.proof); connect.CodeOf(err) != connect.CodeFailedPrecondition {
			t.Fatalf("unattached or unreviewed removal reached the daemon: %v", err)
		}
	}
	if prepares.Load() != 0 || commits.Load() != 0 {
		t.Fatal("an out-of-scope request reached the daemon")
	}
	mode.Store(2)
	if _, err := call(connection, RoutineRemovePrepareMethod, bot, session, routine, ""); connect.CodeOf(err) != connect.CodeUnimplemented {
		t.Fatalf("old daemon reached a fallback instead of returning unsupported: %v", err)
	}
	mode.Store(0)
	var plan RoutineRemovePlan
	preview, err := call(connection, RoutineRemovePrepareMethod, bot, session, routine, "")
	if err != nil || json.Unmarshal(preview.GetResponse().GetResult(), &plan) != nil || plan.RoutineID != routine || plan.Digest != digest {
		t.Fatalf("failed to review the exact selected task: %v", err)
	}
	if _, err := call(connection, RoutineRemoveCommitMethod, bot, session, "r_other", digest); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("the digest authorized a different task: %v", err)
	}
	if _, err := call(connection, RoutineRemoveCommitMethod, bot, session, routine, digest); connect.CodeOf(err) != connect.CodeUnavailable {
		t.Fatalf("an exact-looking receipt was trusted with the task still present: %v", err)
	}
	if _, err := call(connection, RoutineRemoveCommitMethod, bot, session, routine, digest); connect.CodeOf(err) != connect.CodeFailedPrecondition || commits.Load() != 1 {
		t.Fatalf("an unverified commit could be replayed: %v", err)
	}
	mode.Store(1)
	preview, err = call(connection, RoutineRemovePrepareMethod, bot, session, routine, "")
	if err != nil || json.Unmarshal(preview.GetResponse().GetResult(), &plan) != nil || plan.Digest != nextDigest {
		t.Fatalf("the gateway did not require a fresh review: %v", err)
	}
	if _, err := call(connection, RoutineRemoveCommitMethod, bot, session, routine, digest); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("an older digest was accepted after the newer review: %v", err)
	}
	response, err := call(connection, RoutineRemoveCommitMethod, bot, session, routine, nextDigest)
	var receipt RoutineRemoveReceipt
	if err != nil || json.Unmarshal(response.GetResponse().GetResult(), &receipt) != nil || !receipt.Matches(bot, routine, nextDigest) ||
		!removed.Load() || prepares.Load() != 5 || commits.Load() != 2 {
		t.Fatalf("exact receipt lacked authoritative absent readback: %v (prepares=%d, commits=%d)", err, prepares.Load(), commits.Load())
	}
	if _, err := call(connection, RoutineRemoveCommitMethod, bot, session, routine, nextDigest); connect.CodeOf(err) != connect.CodeFailedPrecondition || commits.Load() != 2 {
		t.Fatalf("successful review replayed a write: %v", err)
	}
	cancel()
	select {
	case <-done:
	case <-time.After(time.Second):
		t.Fatal("fixture stream did not close")
	}
}
