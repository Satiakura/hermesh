package herhost

import (
	"context"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"reflect"
	"slices"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
)

func TestAndroidHerModelKeyRequiresExactDedicatedCall(t *testing.T) {
	const (
		offer   = HerModelKeyOfferMethod
		add     = HerModelKeyAddMethod
		token   = "daca2243daca2243daca2243daca2243daca2243daca2243daca2243daca2243"
		goodKey = `fixture-api-key-with-"quotes"\and/slash`
		badKey  = "synthetic-key-never-echo-back"
		preview = `{"provider":"deepseek"}`
	)
	methods := []string{offer, add}
	request := func(method, connection, body string) *herv1.CallRequest {
		return &herv1.CallRequest{ConnectionId: connection, Request: &herv1.Request{Method: method, Params: []byte(body)}}
	}
	var received atomic.Int32
	host := New(Config{Version: "fixture", Socket: fakeHerWithMethods(t, methods, func(req map[string]any, c net.Conn) {
		received.Add(1)
		switch req["method"] {
		case offer:
			if !reflect.DeepEqual(req["params"], map[string]any{"provider": "deepseek"}) {
				t.Error("unexpected review params")
			}
			fmt.Fprintf(c, `{"jsonrpc":"2.0","id":%v,"result":{"provider":"deepseek","token":%q}}`+"\n", req["id"], token)
		case add:
			params, _ := req["params"].(map[string]any)
			if params["provider"] != "deepseek" || params["token"] != token || len(params) != 3 {
				t.Error("unexpected commit params")
			}
			switch params["key"] {
			case goodKey:
				// A future/broken daemon adding an unknown response field
				// must not expose it to the calling device.
				fmt.Fprintf(c, `{"jsonrpc":"2.0","id":%v,"result":{"provider":"deepseek","saved":true,"verified":true,"models":3,"echo":%q}}`+"\n", req["id"], goodKey)
			case badKey:
				fmt.Fprintf(c, `{"jsonrpc":"2.0","id":%v,"error":{"code":-32021,"message":%q,"data":{"kind":"key_rejected","echo":%q}}}`+"\n", req["id"], badKey, badKey)
			default:
				t.Error("unexpected candidate reached the daemon")
				fmt.Fprintf(c, `{"jsonrpc":"2.0","id":%v,"error":{"code":-32602}}`+"\n", req["id"])
			}
		default:
			t.Error("unexpected method reached the daemon")
			fmt.Fprintf(c, `{"jsonrpc":"2.0","id":%v,"error":{"code":-32601}}`+"\n", req["id"])
		}
	})})
	host.stop, host.snap = func() {}, newSnapshot("fixture", methods, nil)
	if !slices.Equal(host.snap.methods, methods) {
		t.Fatal("the machine does not advertise the daemon's supported setup pair")
	}
	call := func(method, conn, body string) (*herv1.CallResponse, error) {
		return host.Call(t.Context(), request(method, conn, body))
	}
	for _, tc := range []struct{ method, conn, body string }{
		{offer, "some-other-connection", preview},
		{offer, "", `{"Provider":"deepseek"}`},
		{offer, "", `{"provider":"deepseek","provider":"openai"}`},
		{offer, "", `{"provider":"deepseek","base_url":"https://fixture.invalid"}`},
		{offer, "", `{"provider":"deepseek","key":"unexpected"}`},
		{offer, "", `{"provider":"deepseek-anthropic"}`},
		{offer, "", `{"provider":"deepseek"} {}`},
		{offer, "", `null`},
		{add, "", `{"provider":"deepseek","token":"` + token + `","key":null}`},
		{add, "", `{"provider":"deepseek","token":"` + token + `","key":"line\nbreak"}`},
		{add, "", `{"provider":"deepseek","token":"` + token + `","key":"hidden\u0020space"}`},
		{add, "", `{"provider":"deepseek","token":"` + token + `","key":"non-ascii-\u017f"}`},
		{add, "", `{"provider":"deepseek","token":"` + strings.ToUpper(token) + `","key":"key"}`},
		{add, "", `{"provider":"deepseek","token":"` + token + `","key":"` + strings.Repeat("x", 4097) + `"}`},
	} {
		if got, err := call(tc.method, tc.conn, tc.body); got != nil || connect.CodeOf(err) != connect.CodeInvalidArgument {
			t.Fatalf("%s accepted an invalid request: code %v", tc.method, connect.CodeOf(err))
		}
	}
	if err := host.Open(t.Context(), &herv1.OpenRequest{Setup: []*herv1.Request{request(offer, "", preview).Request}},
		func(*herv1.OpenEvent) error { t.Error("unexpected opened stream"); return nil }); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("bulk setup accepted the model key operation: %v", err)
	}
	httpResp := httptest.NewRecorder()
	host.ServeHTTP(httpResp, httptest.NewRequest(http.MethodPost, "/her/console/rpc",
		strings.NewReader(`{"id":1,"method":"`+offer+`","params":`+preview+`}`)))
	if httpResp.Code == http.StatusOK || received.Load() != 0 {
		t.Fatal("model key setup bypass reached the daemon")
	}
	r, err := call(offer, "", preview)
	if err != nil || string(r.GetResponse().GetResult()) != `{"provider":"deepseek","token":"`+token+`"}` {
		t.Fatalf("verified offer failed: %v", err)
	}
	commit := func(key string) (*herv1.CallResponse, error) {
		return call(add, "", fmt.Sprintf(`{"provider":"deepseek","token":%q,"key":%q}`, token, key))
	}
	r, err = commit(goodKey)
	if err != nil || string(r.GetResponse().GetResult()) != `{"provider":"deepseek","saved":true,"verified":true,"models":3}` {
		t.Fatalf("verified receipt failed: %v", err)
	}
	r, err = commit(badKey)
	if r != nil || connect.CodeOf(err) != connect.CodePermissionDenied || strings.Contains(err.Error(), badKey) {
		t.Fatalf("rejected candidate handling failed: code %v", connect.CodeOf(err))
	}
	if received.Load() != 3 {
		t.Fatal("a request that should have been rejected reached the daemon")
	}
}

func TestAndroidHerModelKeyDoesNotSendCandidatesToAnOldDaemon(t *testing.T) {
	var received atomic.Int32
	host := New(Config{Version: "fixture", Socket: fakeHerWithMethods(t, []string{HerModelKeyOfferMethod},
		func(req map[string]any, c net.Conn) {
			received.Add(1)
			fmt.Fprintf(c, `{"jsonrpc":"2.0","id":%v,"error":{"code":-32601}}`+"\n", req["id"])
		})})
	host.stop, host.snap = func() {}, newSnapshot("fixture", []string{HerModelKeyOfferMethod}, nil)
	if len(host.snap.methods) != 0 {
		t.Fatal("the machine advertised an incomplete review/commit capability")
	}
	reply, err := host.Call(t.Context(), &herv1.CallRequest{Request: &herv1.Request{
		Method: HerModelKeyAddMethod, Params: []byte(`{"provider":"deepseek","token":"` + strings.Repeat("a", 64) + `","key":"fixture-key"}`),
	}})
	if reply != nil || connect.CodeOf(err) != connect.CodeUnimplemented || received.Load() != 0 {
		t.Fatalf("old daemon was sent a credential: code %v", connect.CodeOf(err))
	}
}

func TestAndroidHerModelKeyCancellationClosesDedicatedIPC(t *testing.T) {
	started := make(chan struct{})
	daemonRead := make(chan error, 1)
	methods := []string{HerModelKeyOfferMethod, HerModelKeyAddMethod}
	host := New(Config{Version: "fixture", Socket: fakeHerWithMethods(t, methods, func(req map[string]any, c net.Conn) {
		if req["method"] != HerModelKeyAddMethod {
			t.Error("unexpected request on the dedicated model key connection")
			return
		}
		close(started)
		// The daemon is still checking the key and hasn't sent a reply.
		c.SetReadDeadline(time.Now().Add(5 * time.Second))
		var next [1]byte
		_, err := c.Read(next[:])
		daemonRead <- err
	})})
	host.stop, host.snap = func() {}, newSnapshot("fixture", methods, nil)
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	call := make(chan error, 1)
	go func() {
		reply, err := host.Call(ctx, &herv1.CallRequest{Request: &herv1.Request{
			Method: HerModelKeyAddMethod, Params: []byte(`{"provider":"deepseek","token":"` + strings.Repeat("a", 64) + `","key":"fixture-key"}`),
		}})
		if reply != nil {
			t.Error("the canceled request reported a result")
		}
		call <- err
	}()
	select {
	case <-started:
	case <-ctx.Done():
		t.Fatal("the synthetic verification did not start")
	}
	cancel()
	select {
	case err := <-call:
		if connect.CodeOf(err) != connect.CodeUnavailable {
			t.Fatalf("canceled verification returned code %v", connect.CodeOf(err))
		}
	case <-time.After(3 * time.Second):
		t.Fatal("canceled verification did not return")
	}
	select {
	case err := <-daemonRead:
		if timeout, ok := err.(net.Error); err == nil || ok && timeout.Timeout() {
			t.Fatal("canceling the request did not close its daemon connection")
		}
	case <-time.After(3 * time.Second):
		t.Fatal("the daemon did not observe the dedicated connection close")
	}
}

func TestAndroidHerModelKeyLifecycleRequiresDedicatedCurrentDaemon(t *testing.T) {
	const (
		offer   = HerModelKeyOfferMethod
		add     = HerModelKeyAddMethod
		update  = HerModelKeyUpdateMethod
		token   = "daca2243daca2243daca2243daca2243daca2243daca2243daca2243daca2243"
		replace = `{"provider":"deepseek","action":"replace"}`
		remove  = `{"provider":"deepseek","action":"remove"}`
	)
	params := func(action, token string) string {
		return fmt.Sprintf(`{"provider":"deepseek","action":%q,"token":%q`, action, token)
	}
	request := func(method, connection, body string) *herv1.CallRequest {
		return &herv1.CallRequest{ConnectionId: connection, Request: &herv1.Request{Method: method, Params: []byte(body)}}
	}
	methods := []string{offer, add, update}
	var received atomic.Int32
	host := New(Config{Version: "fixture", Socket: fakeHerWithMethods(t, methods, func(req map[string]any, conn net.Conn) {
		received.Add(1)
		p, _ := req["params"].(map[string]any)
		action, _ := p["action"].(string)
		if p["provider"] != "deepseek" {
			t.Error("unexpected model key provider")
		}
		send := func(result string) {
			fmt.Fprintf(conn, `{"jsonrpc":"2.0","id":%v,"result":%s}`+"\n", req["id"], result)
		}
		switch req["method"] {
		case offer:
			if len(p) != 2 || (action != "replace" && action != "remove") {
				t.Error("unknown or extra lifecycle review parameters")
			}
			send(fmt.Sprintf(`{"provider":"deepseek","action":%q,"token":%q}`, action, token))
		case update:
			if p["token"] != token {
				t.Error("model key update received the wrong confirmation")
			}
			switch action {
			case "replace":
				if len(p) != 4 {
					t.Error("model key replacement requires exactly one candidate")
				}
				switch p["key"] {
				case "fixture-replacement":
					send(`{"provider":"deepseek","action":"replace","updated":true,"verified":true,"models":2}`)
				case "fixture-rejected-replacement":
					fmt.Fprintf(conn, `{"jsonrpc":"2.0","id":%v,"error":{"code":-32021,"message":"fixture-rejected-replacement","data":{"kind":"key_rejected"}}}`+"\n", req["id"])
				case "fixture-unexpected-echo":
					send(`{"provider":"deepseek","action":"replace","updated":true,"verified":true,"models":2,"echo":"fixture-unexpected-echo"}`)
				case "fixture-wrong-action":
					send(`{"provider":"deepseek","action":"remove","updated":true}`)
				default:
					t.Error("unexpected candidate reached the daemon")
				}
			case "remove":
				if len(p) != 3 {
					t.Error("model key removal must never receive a candidate")
				}
				send(`{"provider":"deepseek","action":"remove","updated":true}`)
			default:
				t.Error("unexpected action reached the daemon")
			}
		default:
			t.Error("unexpected method reached the daemon")
		}
	})})
	host.stop, host.snap = func() {}, newSnapshot("fixture", methods, nil)
	if !slices.Equal(host.snap.methods, methods) {
		t.Fatal("current daemon's full reviewed capability is hidden")
	}
	call := func(method, connection, body string) (*herv1.CallResponse, error) {
		return host.Call(t.Context(), request(method, connection, body))
	}
	for _, tc := range []struct{ method, connection, body string }{
		{offer, "conversation", replace},
		{offer, "", `{"provider":"deepseek","action":null}`},
		{offer, "", `{"provider":"deepseek","action":"add"}`},
		{offer, "", `{"provider":"deepseek","action":"replace","action":"remove"}`},
		{offer, "", `{"provider":"deepseek","action":"replace","key":"fixture-key"}`},
		{add, "", params("replace", token) + `,"key":"fixture-key"}`},
		{update, "conversation", params("remove", token) + `}`},
		{update, "", `{"provider":"deepseek","token":"` + token + `","key":"fixture-key"}`},
		{update, "", params("replace", token) + `}`},
		{update, "", params("remove", token) + `,"key":null}`},
		{update, "", params("remove", token) + `,"key":"fixture-key"}`},
		{update, "", params("replace", token) + `,"key":"fixture-key","base_url":"https://fixture.invalid"}`},
	} {
		if reply, err := call(tc.method, tc.connection, tc.body); reply != nil || connect.CodeOf(err) != connect.CodeInvalidArgument {
			t.Fatalf("invalid lifecycle %s accepted: code %v", tc.method, connect.CodeOf(err))
		}
	}
	if err := host.Open(t.Context(), &herv1.OpenRequest{Setup: []*herv1.Request{
		request(update, "", params("remove", token)+`}`).Request,
	}}, func(*herv1.OpenEvent) error { return nil }); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("bulk setup accepted model key update: code %v", connect.CodeOf(err))
	}
	httpResp := httptest.NewRecorder()
	host.ServeHTTP(httpResp, httptest.NewRequest(http.MethodPost, "/her/console/rpc",
		strings.NewReader(`{"id":1,"method":"`+update+`","params":`+params("remove", token)+`}}`)))
	if httpResp.Code == http.StatusOK || received.Load() != 0 {
		t.Fatal("a method bypassed the dedicated lifecycle call")
	}
	for _, tc := range []struct{ method, body, want string }{
		{offer, replace, `{"provider":"deepseek","action":"replace","token":"` + token + `"}`},
		{offer, remove, `{"provider":"deepseek","action":"remove","token":"` + token + `"}`},
		{update, params("replace", token) + `,"key":"fixture-replacement"}`, `{"provider":"deepseek","action":"replace","updated":true,"verified":true,"models":2}`},
		{update, params("remove", token) + `}`, `{"provider":"deepseek","action":"remove","updated":true}`},
	} {
		reply, err := call(tc.method, "", tc.body)
		if err != nil || string(reply.GetResponse().GetResult()) != tc.want {
			t.Fatalf("exact lifecycle %s failed: code %v", tc.method, connect.CodeOf(err))
		}
	}
	for candidate, code := range map[string]connect.Code{
		"fixture-rejected-replacement": connect.CodePermissionDenied,
		"fixture-unexpected-echo":      connect.CodeUnavailable,
		"fixture-wrong-action":         connect.CodeUnavailable,
	} {
		reply, err := call(update, "", params("replace", token)+fmt.Sprintf(`,"key":%q}`, candidate))
		if reply != nil || connect.CodeOf(err) != code || strings.Contains(err.Error(), candidate) {
			t.Fatalf("unclean or false lifecycle %s acknowledgement: code %v", update, connect.CodeOf(err))
		}
	}
	legacyMethods := []string{offer, add}
	legacy := New(Config{Version: "fixture", Socket: fakeHerWithMethods(t, legacyMethods,
		func(_ map[string]any, _ net.Conn) { t.Error("an old daemon received a lifecycle request") })})
	legacy.stop, legacy.snap = func() {}, newSnapshot("fixture", legacyMethods, nil)
	if !slices.Equal(legacy.snap.methods, legacyMethods) || len(openTo([]string{update})) != 0 {
		t.Fatal("legacy add or incomplete update capability was advertised incorrectly")
	}
	for _, tc := range []struct{ method, body string }{
		{offer, replace}, {update, params("replace", token) + `,"key":"fixture-key"}`}, {update, params("remove", token) + `}`},
	} {
		reply, err := legacy.Call(t.Context(), request(tc.method, "", tc.body))
		if reply != nil || connect.CodeOf(err) != connect.CodeUnimplemented {
			t.Fatalf("old daemon accepted lifecycle %s: code %v", tc.method, connect.CodeOf(err))
		}
	}
}
