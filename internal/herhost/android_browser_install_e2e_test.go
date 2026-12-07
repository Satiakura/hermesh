package herhost

import (
	"fmt"
	"net"
	"sync/atomic"
	"testing"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
)

func TestAndroidHerBrowserInstallHostAdmitsOnlyEmptyProcedure(t *testing.T) {
	const method = "browser/install"
	var installs atomic.Int32
	sock := fakeHer(t, func(req map[string]any, c net.Conn) {
		if params, ok := req["params"].(map[string]any); req["method"] != method || !ok || len(params) != 0 {
			fmt.Fprintf(c, `{"jsonrpc":"2.0","id":%v,"error":{"code":-32602}}`+"\n", req["id"])
			return
		}
		installs.Add(1)
		fmt.Fprintf(c, `{"jsonrpc":"2.0","id":%v,"result":{}}`+"\n", req["id"])
	})
	host := New(Config{Socket: sock, Version: "fixture"})
	host.stop, host.snap = func() {}, newSnapshot("fixture", []string{method}, nil)
	call := func(body string) (*herv1.CallResponse, error) {
		return host.Call(t.Context(), &herv1.CallRequest{Request: &herv1.Request{Method: method, Params: []byte(body)}})
	}
	for _, params := range []string{`{"url":"https://fixture.invalid"}`, `{"path":"/fixture"}`, `{"arch":"arbitrary"}`, `null`, `[]`} {
		if _, err := call(params); connect.CodeOf(err) != connect.CodeInvalidArgument {
			t.Fatalf("the host accepted browser installation settings: %v", err)
		}
	}
	if installs.Load() != 0 {
		t.Fatal("a refused install reached the Her process")
	}
	reply, err := call(`{}`)
	if err != nil || string(reply.GetResponse().GetResult()) != "{}" || installs.Load() != 1 {
		t.Fatalf("standard installation did not reach the synthetic Her process: %v", err)
	}
}
