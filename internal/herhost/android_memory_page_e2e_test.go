package herhost

import (
	"context"
	"encoding/json"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
)

func TestAndroidHerMemoryPageThroughHost(t *testing.T) {
	home := t.TempDir()
	memory := filepath.Join(home, "bots", "b1", "memory")
	other := filepath.Join(home, "bots", "b2", "memory")
	for _, dir := range []string{memory, other} {
		if err := os.MkdirAll(dir, 0o700); err != nil {
			t.Fatal(err)
		}
	}
	const note = "# Saved note\nA fixture preference."
	pages := []map[string]string{}
	for name, text := range map[string]string{
		"notes.md": note, "big.md": strings.Repeat("x", MemoryPageLimit+1), "binary.md": "a\000b",
		"unlisted.md": "not in the catalog",
	} {
		p := filepath.Join(memory, name)
		if err := os.WriteFile(p, []byte(text), 0o600); err != nil {
			t.Fatal(err)
		}
		if name != "unlisted.md" {
			pages = append(pages, map[string]string{"name": name, "path": p})
		}
	}
	if err := os.WriteFile(filepath.Join(other, "notes.md"), []byte("other assistant"), 0o600); err != nil {
		t.Fatal(err)
	}
	pages = append(pages,
		map[string]string{"name": "cross.md", "path": filepath.Join(other, "notes.md")},
		map[string]string{"name": "link.md", "path": filepath.Join(memory, "link.md")},
	)
	linkErr := os.Symlink(filepath.Join(other, "notes.md"), filepath.Join(memory, "link.md"))
	catalog, _ := json.Marshal(map[string]any{"path": filepath.Join(memory, "MEMORY.md"), "pages": pages})
	var reads atomic.Int32
	sock := fakeHer(t, func(req map[string]any, socket net.Conn) {
		res := `{}`
		switch req["method"] {
		case "bots/open":
			res = `{"session_id":"live-session"}`
		case "bots/memory":
			reads.Add(1)
			params, _ := req["params"].(map[string]any)
			if len(params) != 1 || params["bot_id"] != "b1" {
				t.Error("wrong assistant in the fresh catalog read")
			}
			res = string(catalog)
		case "session/detach":
		default:
			t.Error("memory preview must not use an arbitrary read, write or external action")
		}
		fmt.Fprintf(socket, `{"jsonrpc":"2.0","id":%v,"result":%s}`+"\n", req["id"], res)
	})
	host := New(Config{Socket: sock, Version: "fixture"})
	host.home, host.stop, host.snap = home, func() {}, newSnapshot("fixture", []string{"bots/open", "bots/memory"}, nil)
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancel()
	opened := make(chan string, 1)
	ended := make(chan error, 1)
	go func() {
		ended <- host.Open(ctx, &herv1.OpenRequest{
			Setup: []*herv1.Request{{Method: "bots/open", Params: []byte(`{"bot_id":"b1"}`)}},
		}, func(event *herv1.OpenEvent) error {
			if event.GetOpened() != nil {
				opened <- event.GetOpened().GetConnectionId()
			}
			return nil
		})
	}()
	var connection string
	select {
	case connection = <-opened:
	case err := <-ended:
		t.Fatalf("could not attach the fixture: %v", err)
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	if connection == "" {
		t.Fatal("missing live connection")
	}
	call := func(connection, method, bot, session, name string) (*herv1.CallResponse, error) {
		params, _ := json.Marshal(MemoryPageRequest{BotID: bot, SessionID: session, Name: name})
		return host.Call(ctx, &herv1.CallRequest{ConnectionId: connection, Request: &herv1.Request{Method: method, Params: params}})
	}
	for _, invalid := range []struct {
		conn, bot, session, name string
		code                     connect.Code
	}{
		{"", "b1", "live-session", "notes.md", connect.CodeFailedPrecondition},
		{connection, "b2", "live-session", "notes.md", connect.CodeFailedPrecondition},
		{connection, "b1", "wrong-session", "notes.md", connect.CodeFailedPrecondition},
		{connection, "b1", "live-session", "../memory/notes.md", connect.CodeInvalidArgument},
	} {
		if _, err := call(invalid.conn, MemoryPageReadMethod, invalid.bot, invalid.session, invalid.name); connect.CodeOf(err) != invalid.code {
			t.Fatalf("wrong page scope was accepted: %v", err)
		}
	}
	if reads.Load() != 0 {
		t.Fatal("wrong scope reached the memory catalog")
	}
	reply, err := call(connection, MemoryPageReadMethod, "b1", "live-session", "notes.md")
	var projected map[string]string
	if err != nil || json.Unmarshal(reply.GetResponse().GetResult(), &projected) != nil ||
		len(projected) != 2 || projected["text"] != note || projected["name"] != "notes.md" {
		t.Fatalf("expected only the selected page name and content: %v, %v", projected, err)
	}
	for name, want := range map[string]connect.Code{
		"unlisted.md": connect.CodeNotFound, "cross.md": connect.CodeNotFound,
		"big.md": connect.CodeResourceExhausted, "binary.md": connect.CodeInvalidArgument,
	} {
		if _, err := call(connection, MemoryPageReadMethod, "b1", "live-session", name); connect.CodeOf(err) != want {
			t.Fatalf("unexpected outcome reading %s: %v", name, err)
		}
	}
	t.Run("symlink", func(t *testing.T) {
		if linkErr != nil {
			t.Skipf("this Windows environment cannot create symlinks: %v", linkErr)
		}
		if _, err := call(connection, MemoryPageReadMethod, "b1", "live-session", "link.md"); connect.CodeOf(err) != connect.CodeNotFound {
			t.Fatalf("the read followed a symlink: %v", err)
		}
	})
	if _, err := host.Call(ctx, &herv1.CallRequest{ConnectionId: connection, Request: &herv1.Request{
		Method: "session/detach", Params: []byte(`{"session_id":"live-session"}`),
	}}); err != nil {
		t.Fatal(err)
	}
	if _, err := call(connection, MemoryPageReadMethod, "b1", "live-session", "notes.md"); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("a detached session can still read memory: %v", err)
	}
	cancel()
	if err := <-ended; err != nil {
		t.Fatal(err)
	}
}
