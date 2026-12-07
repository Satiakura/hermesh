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

func TestAndroidHerPermissionModeRequiresExactHostAttachment(t *testing.T) {
	const session = "fixture-current-attachment"
	var read, written atomic.Int32
	var oldHost atomic.Bool
	current := atomic.Pointer[string]{}
	initial, manual := "auto", "manual"
	current.Store(&initial)
	socket := fakeHer(t, func(request map[string]any, port net.Conn) {
		method, _ := request["method"].(string)
		params, _ := request["params"].(map[string]any)
		result := map[string]string{"session_id": session}
		switch method {
		case "bots/open":
		case HerPermissionModeReadMethod:
			read.Add(1)
			if len(params) != 1 || params["session_id"] != session {
				t.Error("the mode read sent anything except the exact native session")
			}
			if oldHost.Load() {
				fmt.Fprintf(port, `{"jsonrpc":"2.0","id":%v,"error":{"code":-32601,"message":"daemon-private"}}`+"\n", request["id"])
				return
			}
			result["mode"], result["private"] = *current.Load(), "must-not-escape"
		case HerPermissionModeAskMethod:
			written.Add(1)
			if len(params) != 2 || params["session_id"] != session || params["expected_mode"] != "auto" {
				t.Error("the restriction sent any unlocked mode or unresolved scope")
			}
			previous := current.Load()
			if params["expected_mode"] != *previous || !current.CompareAndSwap(previous, &manual) {
				fmt.Fprintf(port, `{"jsonrpc":"2.0","id":%v,"error":{"code":-32000,"message":"daemon-private"}}`+"\n", request["id"])
				return
			}
			result["mode"], result["previous_mode"] = manual, *previous
		default:
			t.Errorf("unexpected daemon method %q", method)
		}
		body, _ := json.Marshal(result)
		fmt.Fprintf(port, `{"jsonrpc":"2.0","id":%v,"result":%s}`+"\n", request["id"], body)
	})
	host := New(Config{Socket: socket, Version: "fixture"})
	host.stop, host.snap = func() {}, newSnapshot("fixture", []string{"bots/open", HerPermissionModeReadMethod, HerPermissionModeAskMethod}, nil)
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancel()
	for _, method := range []string{HerPermissionModeReadMethod, HerPermissionModeAskMethod} {
		if _, err := check(method, []byte(`{}`)); connect.CodeOf(err) != connect.CodeFailedPrecondition {
			t.Fatal("an attached-only permission method slipped into the generic console")
		}
		if err := host.Open(ctx, &herv1.OpenRequest{Setup: []*herv1.Request{{Method: method}}},
			func(*herv1.OpenEvent) error { return nil }); connect.CodeOf(err) != connect.CodeFailedPrecondition {
			t.Fatalf("an attached-only method slipped into stream initialization: %v", err)
		}
	}
	connection, exited := make(chan string, 1), make(chan error, 1)
	go func() {
		exited <- host.Open(ctx, &herv1.OpenRequest{Setup: []*herv1.Request{{
			Method: "bots/open", Params: []byte(`{"bot_id":"b1"}`),
		}}}, func(event *herv1.OpenEvent) error {
			if op := event.GetOpened(); op != nil {
				connection <- op.GetConnectionId()
			}
			return nil
		})
	}()
	var bound string
	select {
	case bound = <-connection:
	case err := <-exited:
		t.Fatal(err)
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	call := func(on, method, body string) (*herv1.CallResponse, error) {
		return host.Call(ctx, &herv1.CallRequest{ConnectionId: on, Request: &herv1.Request{Method: method, Params: []byte(body)}})
	}
	readBody := `{"bot_id":"b1","session_id":"` + session + `"}`
	writeBody := `{"bot_id":"b1","session_id":"` + session + `","expected_mode":"auto"}`
	for _, tc := range []struct{ conn, method, body string }{
		{"", HerPermissionModeReadMethod, readBody},
		{bound, HerPermissionModeReadMethod, strings.Replace(readBody, "b1", "b2", 1)},
		{bound, HerPermissionModeAskMethod, strings.Replace(writeBody, session, "other-session", 1)},
	} {
		if _, err := call(tc.conn, tc.method, tc.body); connect.CodeOf(err) != connect.CodeFailedPrecondition {
			t.Fatalf("foreign scope reached daemon: %v", err)
		}
	}
	if _, err := call(bound, HerPermissionModeAskMethod, strings.TrimSuffix(writeBody, "}")+`,"mode":"auto"}`); connect.CodeOf(err) != connect.CodeInvalidArgument ||
		read.Load() != 0 || written.Load() != 0 {
		t.Fatalf("unscoped or mode-expanding payload was forwarded: %v", err)
	}
	out, err := call(bound, HerPermissionModeReadMethod, readBody)
	if err != nil || strings.Contains(string(out.GetResponse().GetResult()), "must-not-escape") ||
		!strings.Contains(string(out.GetResponse().GetResult()), `"mode":"auto"`) {
		t.Fatalf("could not verify the actual permission mode: %v", err)
	}
	out, err = call(bound, HerPermissionModeAskMethod, writeBody)
	if err != nil || !strings.Contains(string(out.GetResponse().GetResult()), `"mode":"manual"`) ||
		!strings.Contains(string(out.GetResponse().GetResult()), `"previous_mode":"auto"`) {
		t.Fatalf("could not verify the reviewed reduction: %v", err)
	}
	if _, err := call(bound, HerPermissionModeAskMethod, writeBody); connect.CodeOf(err) != connect.CodeFailedPrecondition ||
		strings.Contains(fmt.Sprint(err), "daemon-private") {
		t.Fatalf("stale or unredacted comparison reply: %v", err)
	}
	oldHost.Store(true)
	if _, err := call(bound, HerPermissionModeReadMethod, readBody); connect.CodeOf(err) != connect.CodeUnimplemented ||
		strings.Contains(fmt.Sprint(err), "daemon-private") {
		t.Fatalf("older host must fail without a legacy fallback: %v", err)
	}
}
