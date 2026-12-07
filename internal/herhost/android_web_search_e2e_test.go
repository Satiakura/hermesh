package herhost

import (
	"fmt"
	"net"
	"reflect"
	"slices"
	"sync"
	"testing"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
)

func TestAndroidHerWebSearchHostBlocksMixedConfigBeforeIPC(t *testing.T) {
	const (
		status = "web_search/status"
		test   = "web_search/test"
		write  = "config/write"
		offer  = "web_search/key_offer"
		update = "web_search/update_key"
		token  = "f10eaff44f10eaff44f10eaff44f10eaff44f10eaff44f10eaff44f10eaff44f"
	)
	var mu sync.Mutex
	var calls []string
	sock := fakeHer(t, func(req map[string]any, c net.Conn) {
		method, _ := req["method"].(string)
		mu.Lock()
		calls = append(calls, method)
		mu.Unlock()
		if method == offer || method == update {
			want := map[string]any{"source": "brave", "action": "remove"}
			if method == update {
				want["token"] = token
			}
			if !reflect.DeepEqual(req["params"], want) {
				fmt.Fprintf(c, `{"jsonrpc":"2.0","id":%v,"error":{"code":-32602}}`+"\n", req["id"])
				return
			}
		}
		result := map[string]string{
			status: `{"enabled":true,"current":"exa","sources":[]}`,
			test:   `{"ok":true,"count":3}`,
			write:  `{"status":"ok"}`,
			offer:  `{"source":"brave","action":"remove","token":"` + token + `"}`,
			update: `{"source":"brave","action":"remove","updated":true}`,
		}[method]
		if result == "" {
			result = `{}`
		}
		fmt.Fprintf(c, `{"jsonrpc":"2.0","id":%v,"result":%s}`+"\n", req["id"], result)
	})
	host := New(Config{Socket: sock, Version: "fixture"})
	host.stop, host.snap = func() {}, newSnapshot("fixture", []string{status, test, write, offer, update}, nil)
	call := func(method, body string) (*herv1.CallResponse, error) {
		return host.Call(t.Context(), &herv1.CallRequest{Request: &herv1.Request{
			Method: method, Params: []byte(body),
		}})
	}
	for _, good := range []struct{ method, body string }{
		{status, `{}`},
		{test, `{"source":"exa"}`},
		{write, `{"layer":"user","expected_version":"0000000000000001","edits":[{"key_path":"web_search.enabled","value":false}]}`},
		{offer, `{"source":"brave","action":"remove"}`},
		{update, `{"source":"brave","action":"remove","token":"` + token + `"}`},
	} {
		got, err := call(good.method, good.body)
		if err != nil || got.GetResponse().GetError() != nil || len(got.GetResponse().GetResult()) == 0 {
			t.Fatalf("valid %s did not reach the assistant: %v", good.method, err)
		}
	}
	if got, err := call("web_search/delete_key", `{"source":"brave"}`); got != nil ||
		connect.CodeOf(err) != connect.CodeUnimplemented {
		t.Fatal("an unregistered search-key method passed the host allowlist")
	}
	for _, body := range []string{
		`{"layer":"user","edits":[{"key_path":"web_search.enabled","value":true},{"key_path":"tools.bash.shell","value":"fixture-only"}]}`,
		`{"layer":"user","edits":[{"key_path":"web_search.order","value":["exa"]},{"key_path":"mcp_servers.fixture.command","value":"fixture-only"}]}`,
		`{"layer":"user","edits":[{"key_path":"\"web_search\".\"enabled\"","value":true},{"key_path":"\"extra_writable_roots\"","value":["fixture-only"]}]}`,
	} {
		if got, err := call(write, body); got != nil || connect.CodeOf(err) != connect.CodePermissionDenied {
			t.Fatal("the host did not reject an entire mixed search and restricted write")
		}
	}
	mu.Lock()
	defer mu.Unlock()
	if !slices.Equal(calls, []string{status, test, write, offer, update}) {
		t.Fatal("part of a forbidden configuration write reached the fixture assistant")
	}
}
