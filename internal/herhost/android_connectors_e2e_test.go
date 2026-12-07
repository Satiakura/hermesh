package herhost

import (
	"context"
	"encoding/json"
	"fmt"
	"net"
	"reflect"
	"slices"
	"sync"
	"testing"
	"time"

	"connectrpc.com/connect"

	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
)

// Use the same requests Android sends, exercising Host's allowlist and its
// real JSON-RPC connection. The fixture assistant never calls a provider.
func TestAndroidHerConnectorsThroughHost(t *testing.T) {
	const connector = "notes-fixture"
	const setting = "mcp_servers." + connector + ".enabled"
	const list = "mcp/list"
	const tools = "mcp/tools"
	const write = "config/write"
	methods := []string{list, tools, write}
	edit := func(value any) map[string]any {
		return map[string]any{"layer": "user", "edits": []any{map[string]any{
			"key_path": setting, "value": value, "merge": "replace",
		}}}
	}
	var mu sync.Mutex
	seen := []string{}
	toggled := []bool{}
	enabled := true
	sock := fakeHer(t, func(req map[string]any, socket net.Conn) {
		mu.Lock()
		defer mu.Unlock()
		method, _ := req["method"].(string)
		seen = append(seen, method)
		var result any
		switch method {
		case list:
			if params, ok := req["params"].(map[string]any); ok && len(params) == 0 {
				item := map[string]any{
					"name": connector, "layer": "user", "editable": true, "enabled": enabled,
					"transport": "http", "summary": "https://example.invalid/mcp",
					"status": map[string]any{"state": "ok"},
				}
				if !enabled {
					item["disabled_by"] = "user"
				}
				result = map[string]any{"servers": []any{item}}
			}
		case tools:
			if reflect.DeepEqual(req["params"], map[string]any{"name": connector}) {
				result = map[string]any{"tools": []any{map[string]any{"name": "find_notes"}}}
			}
		case write:
			if enabled && reflect.DeepEqual(req["params"], edit(false)) {
				enabled = false
				toggled = append(toggled, enabled)
				result = map[string]any{}
			} else if !enabled && reflect.DeepEqual(req["params"], edit(nil)) {
				enabled = true
				toggled = append(toggled, enabled)
				result = map[string]any{}
			}
		}
		if result == nil {
			fmt.Fprintf(socket, `{"jsonrpc":"2.0","id":%v,"error":{"code":-32602,"message":"unexpected fixture request"}}`+"\n", req["id"])
			return
		}
		fmt.Fprintf(socket, `{"jsonrpc":"2.0","id":%v,"result":%s}`+"\n", req["id"], mustJSON(t, result))
	})
	host := New(Config{Socket: sock, Version: "fixture"})
	// A local IPC fixture stands in for an already-running assistant.
	host.stop, host.snap = func() {}, newSnapshot("fixture", methods, nil)
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancel()
	call := func(method, params string) (*herv1.CallResponse, error) {
		return host.Call(ctx, &herv1.CallRequest{Locale: "zh-CN", Request: &herv1.Request{
			Method: method, Params: []byte(params),
		}})
	}
	ok := func(method, params string) []byte {
		t.Helper()
		reply, err := call(method, params)
		if err != nil || reply.GetResponse().GetError() != nil || len(reply.GetResponse().GetResult()) == 0 {
			t.Fatalf("%s: %v (%v)", method, reply, err)
		}
		return reply.GetResponse().GetResult()
	}
	checkState := func(want bool) {
		t.Helper()
		var models struct {
			Servers []struct {
				Name, Layer string
				Editable    bool
				Enabled     *bool
				DisabledBy  string `json:"disabled_by"`
			}
		}
		if err := json.Unmarshal(ok(list, `{}`), &models); err != nil || len(models.Servers) != 1 {
			t.Fatalf("invalid connector list: %v %v", models, err)
		}
		item := models.Servers[0]
		if item.Name != connector || item.Layer != "user" || !item.Editable || item.Enabled == nil ||
			*item.Enabled != want || (item.DisabledBy == "user") != !want {
			t.Fatalf("wrong connector list state: %v", item)
		}
	}
	checkState(true)
	if got := ok(tools, `{"name":"notes-fixture"}`); string(got) != `{"tools":[{"name":"find_notes"}]}` {
		t.Fatalf("wrong tools for selected connector: %s", got)
	}
	checkState(true)
	ok(write, mustJSON(t, edit(false)))
	checkState(false)
	ok(write, mustJSON(t, edit(nil)))
	checkState(true)

	for _, forbidden := range []struct{ method, params string }{
		{write, `{"layer":"user","edits":[{"key_path":"mcp_servers.notes-fixture.command","value":"fixture-not-an-executable","merge":"replace"}]}`},
		{"mcp/probe", `{"probe_id":"fixture","server":{"command":"fixture-not-an-executable"}}`},
	} {
		if _, err := call(forbidden.method, forbidden.params); connect.CodeOf(err) != connect.CodePermissionDenied {
			t.Fatalf("%s should stop at the host boundary, got %v", forbidden.method, err)
		}
	}
	mu.Lock()
	defer mu.Unlock()
	if !slices.Equal(seen, []string{list, tools, list, write, list, write, list}) ||
		!slices.Equal(toggled, []bool{false, true}) {
		t.Fatalf("unexpected calls escaped to the fixture assistant: %v; toggle history: %v", seen, toggled)
	}
}

func TestAndroidHerConnectorAddChecksBeforeScopedCASWrite(t *testing.T) {
	const endpoint = "https://mcp.example.invalid:8443/v1/mcp"
	const name = "reference-fixture"
	const initial = "0000000000000001"
	const changed = "0000000000000002"
	const saved = "0000000000000003"
	server := map[string]any{"name": name, "url": endpoint}
	probe := map[string]any{"probe_id": "reference-probe", "server": server}
	edit := func(version string) map[string]any {
		return map[string]any{"layer": "user", "expected_version": version, "edits": []any{map[string]any{
			"key_path": "mcp_servers." + name, "merge": "replace",
			"value": map[string]any{"url": endpoint, "transport": "streamable_http"},
		}}}
	}
	var mu sync.Mutex
	var seen []string
	version, count := initial, 0
	sock := fakeHer(t, func(req map[string]any, socket net.Conn) {
		mu.Lock()
		defer mu.Unlock()
		method, _ := req["method"].(string)
		seen = append(seen, method)
		var result any
		switch method {
		case "mcp/probe":
			if reflect.DeepEqual(req["params"], probe) {
				result = map[string]any{"kind": "remote", "transport": "streamable_http",
					"suggested": map[string]string{"auth": "none"}, "steps": []any{}}
			}
		case "config/read":
			if reflect.DeepEqual(req["params"], map[string]any{"layers": true}) {
				result = map[string]any{"config": map[string]any{"mcp_servers": map[string]any{}},
					"layers": []any{map[string]any{"layer": "user", "writable": true, "version": version}}}
			}
		case "config/write":
			if reflect.DeepEqual(req["params"], edit(initial)) && version != initial {
				fmt.Fprintf(socket, `{"jsonrpc":"2.0","id":%v,"error":{"code":-32023,"message":"version changed"}}`+"\n", req["id"])
				return
			}
			if version == changed && reflect.DeepEqual(req["params"], edit(changed)) {
				version = saved
				count++
				result = map[string]any{"status": "ok", "version": saved}
			}
		case "mcp/list":
			if reflect.DeepEqual(req["params"], map[string]any{}) {
				list := []any{}
				if count == 1 {
					list = append(list, map[string]any{"name": name, "summary": endpoint, "transport": "http", "layer": "user"})
				}
				result = map[string]any{"servers": list}
			}
		}
		if result == nil {
			fmt.Fprintf(socket, `{"jsonrpc":"2.0","id":%v,"error":{"code":-32602,"message":"unexpected fixture request"}}`+"\n", req["id"])
			return
		}
		fmt.Fprintf(socket, `{"jsonrpc":"2.0","id":%v,"result":%s}`+"\n", req["id"], mustJSON(t, result))
	})
	host := New(Config{Socket: sock, Version: "fixture"})
	// The fixture checks exact protocol calls over real IPC without contacting any MCP server.
	host.stop, host.snap = func() {}, newSnapshot("fixture", []string{"mcp/probe", "config/read", "config/write", "mcp/list"}, nil)
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancel()
	call := func(method string, params map[string]any) *herv1.Response {
		t.Helper()
		reply, err := host.Call(ctx, &herv1.CallRequest{Locale: "zh-CN", Request: &herv1.Request{
			Method: method, Params: []byte(mustJSON(t, params)),
		}})
		if err != nil || reply.GetResponse() == nil {
			t.Fatalf("%s did not reach the fixture: %v, %v", method, reply, err)
		}
		return reply.GetResponse()
	}
	ok := func(method string, params map[string]any) string {
		t.Helper()
		reply := call(method, params)
		if reply.GetError() != nil || len(reply.GetResult()) == 0 {
			t.Fatalf("%s: %v", method, reply)
		}
		return string(reply.GetResult())
	}
	ok("mcp/probe", probe)
	if got := ok("mcp/list", map[string]any{}); got != `{"servers":[]}` {
		t.Fatalf("probe saved a connector before the explicit add: %s", got)
	}
	readVersion := func(expected string) {
		t.Helper()
		var response struct {
			Layers []struct{ Version string }
		}
		if err := json.Unmarshal([]byte(ok("config/read", map[string]any{"layers": true})), &response); err != nil ||
			len(response.Layers) != 1 || response.Layers[0].Version != expected {
			t.Fatalf("could not read the user layer version: %v, %v", response, err)
		}
	}
	readVersion(initial)
	mu.Lock()
	version = changed // Another client edited the file after this client read it.
	mu.Unlock()
	if err := call("config/write", edit(initial)).GetError(); err.GetCode() != -32023 {
		t.Fatalf("the stale configuration write should be refused: %v", err)
	}
	readVersion(changed)
	ok("config/write", edit(changed))
	if got := ok("mcp/list", map[string]any{}); got != `{"servers":[{"layer":"user","name":"reference-fixture","summary":"`+endpoint+`","transport":"http"}]}` {
		t.Fatalf("connector settings did not retain the exact address: %s", got)
	}
	mu.Lock()
	defer mu.Unlock()
	if count != 1 || !slices.Equal(seen, []string{"mcp/probe", "mcp/list", "config/read", "config/write", "config/read", "config/write", "mcp/list"}) {
		t.Fatalf("unexpected additional method or write: %v; writes: %d", seen, count)
	}
}
