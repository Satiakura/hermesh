package herhost

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"connectrpc.com/connect"

	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel"
	"github.com/hermeshai/hermesh/internal/runtime"
	"github.com/hermeshai/hermesh/internal/runtime/her"
)

func TestAndroidHerInitialFilesReachExactNativeConversation(t *testing.T) {
	const session = "her-fixture-task"
	home := herHomeWithBot(t)
	if err := os.MkdirAll(filepath.Join(home, "bots", "b2", "files"), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(home, "bots", "b2", "bot.json"), []byte(`{"id":"b2"}`), 0o600); err != nil {
		t.Fatal(err)
	}
	prompts := make(chan map[string]any, 2)
	var host *Host
	sock := fakeHer(t, func(req map[string]any, c net.Conn) {
		p, _ := req["params"].(map[string]any)
		send := func(result string) {
			fmt.Fprintf(c, `{"jsonrpc":"2.0","id":%v,"result":%s}`+"\n", req["id"], result)
		}
		switch req["method"] {
		case "bots/conversation_new":
			if p["bot_id"] != "b1" {
				t.Errorf("the original default bot was not selected: %v", p)
			}
			send(`{"session_id":"her-fixture-task"}`)
		case "bots/open":
			if p["conversation"] == nil && p["bot_id"] == "b1" {
				// The provider listing reads the main conversation's current model.
				send(`{"session_id":"fixture-main","snapshot":{"session":{"session_id":"fixture-main","model":"fixture/model"}}}`)
				return
			}
			if p["conversation"] != session || p["bot_id"] != "b1" {
				t.Errorf("did not attach exact named Her conversation: %v", p)
			}
			send(`{"session_id":"her-fixture-task","snapshot":{"session":{"session_id":"her-fixture-task"}}}`)
		case "session/op":
			if p["session_id"] != session {
				t.Errorf("wrong native conversation received the prompt: %v", p)
			}
			req, _ := p["op"].(map[string]any)
			switch req["type"] {
			case "set_title":
				// Title changes can use their own native connection.
			case "prompt":
				prompts <- req
			default:
				t.Errorf("unexpected Her operation %v", req["type"])
			}
			send(`{}`)
			if req["type"] == "prompt" {
				for _, event := range []string{`{"type":"task_started","task_id":"t1"}`, `{"type":"task_completed","task_id":"t1"}`} {
					fmt.Fprintf(c, `{"jsonrpc":"2.0","method":"session/event","params":{"session_id":"%s","event":%s}}`+"\n", session, event)
				}
			}
		case "models/list":
			send(`{"models":[{"id":"fixture/model","name":"Fixture","available":true,"shown":true}],"defaults":{"model":"fixture/model"}}`)
		default:
			t.Errorf("unexpected Her method %v", req["method"])
		}
	})
	host = New(Config{Socket: sock})
	host.home, host.stop = home, func() {}
	host.snap = newSnapshot("fixture", nil, []bot{{ID: "b1", Default: true}, {ID: "b2"}})
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancel()
	driver := her.NewDriver(host.Conversations())
	if caps := driver.Capabilities(""); !caps.GetSupportsFiles() || !caps.GetSupportsImages() {
		t.Fatalf("first attachment support is not advertised: %v", caps)
	}
	conv, err := driver.StartSession(ctx, runtime.StartSpec{Selection: &sessionv1.ModelSelection{InstanceId: "her"}})
	if err != nil {
		t.Fatal(err)
	}
	defer conv.Close()
	data := []byte("Quarterly report fixture.\n")
	file := runtime.TurnAttachment{Name: "report.txt", MimeType: "text/plain", Data: data, Path: "/wrong/opaque/kernel-blob"}
	bad := runtime.TurnAttachment{Name: "report.txt\nInjected path", MimeType: "text/plain", Data: data}
	if err := conv.StartTurn(ctx, runtime.TurnInput{RunID: "bad", Attachments: []runtime.TurnAttachment{file, bad}}); err == nil {
		t.Fatal("unsafe filename was accepted")
	}
	if _, err := os.Stat(filepath.Join(home, "bots", "b1", "files", "uploads")); !os.IsNotExist(err) {
		t.Fatalf("malformed batch staged a file: %v", err)
	}
	host.mu.Lock()
	host.snap = newSnapshot("fixture", nil, []bot{{ID: "b1"}, {ID: "b2", Default: true}})
	host.mu.Unlock()
	image := runtime.TurnAttachment{Name: "photo.png", MimeType: "image/png", Data: []byte{0x01, 0x02}}
	if err := conv.StartTurn(ctx, runtime.TurnInput{RunID: "run_file_fixture", Attachments: []runtime.TurnAttachment{file, image}}); err != nil {
		t.Fatal(err)
	}
	var op map[string]any
	select {
	case op = <-prompts:
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	wire, err := json.Marshal(op["input"])
	if err != nil {
		t.Fatal(err)
	}
	var blocks []struct {
		Type, Text, Data string
	}
	if err := json.Unmarshal(wire, &blocks); err != nil {
		t.Fatal(err)
	}
	if op["type"] != "prompt" || op["id"] != "hm_run_file_fixture" || len(blocks) != 2 ||
		blocks[0].Type != "image" || blocks[0].Data != "AQI=" || blocks[1].Type != "text" ||
		!strings.HasPrefix(blocks[1].Text, "Attached files:\n") {
		t.Fatalf("native prompt did not receive the files and image together: %v", op)
	}
	staged := strings.TrimPrefix(blocks[1].Text, "Attached files:\n")
	uploads := filepath.Join(home, "bots", "b1", "files", "uploads")
	dir, err := filepath.EvalSymlinks(uploads)
	if err != nil || staged != filepath.Join(dir, "report.txt") {
		t.Fatalf("staged outside the attached bot: %q / %v", staged, err)
	}
	if got, err := os.ReadFile(staged); err != nil || !bytes.Equal(got, data) {
		t.Fatalf("the named attachment was not readable byte-for-byte: %q / %v", got, err)
	}
	if _, err := os.Stat(filepath.Join(home, "bots", "b2", "files", "uploads")); !os.IsNotExist(err) {
		t.Fatalf("wrong bot received a private attachment: %v", err)
	}

	host.mu.Lock()
	host.snap = newSnapshot("fixture", nil, []bot{{ID: "b1", Default: true}, {ID: "b2"}})
	host.mu.Unlock()
	eng, err := kernel.Open(kernel.Config{MachineID: "m_fixture", DataDir: t.TempDir(),
		Drivers: map[string]runtime.Driver{"her": driver}})
	if err != nil {
		t.Fatal(err)
	}
	defer eng.Close()
	owner := kernel.OwnerPrincipal("owner", "Owner")
	if _, err := eng.UpsertProviderInstance(ctx, owner, &sessionv1.ProviderInstanceConfig{
		InstanceId: "her", Driver: "her", DisplayName: "Her", Enabled: true,
	}); err != nil {
		t.Fatal(err)
	}
	req := &sessionv1.StartSessionRequest{
		Title: "Fixture", CommandId: "missing-attachment", MachineId: "m_fixture",
		ModelSelection: &sessionv1.ModelSelection{InstanceId: "her", Model: "fixture/model"},
		Attachments:    []*sessionv1.AttachmentRef{{BlobSha256: strings.Repeat("a", 64), Name: "missing.txt", SizeBytes: 1}},
	}
	if receipt, err := eng.StartSession(ctx, owner, req); receipt != nil || connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("an unresolved attachment was silently accepted: %v / %v", receipt, err)
	}
	ref, err := eng.Store().PutBlob("first.txt", "text/plain", data)
	if err != nil {
		t.Fatal(err)
	}
	// Empty text is valid for a verified file-only initial turn.
	req.CommandId, req.Attachments = "first-attachment", []*sessionv1.AttachmentRef{ref}
	started, err := eng.StartSession(ctx, owner, req)
	if err != nil {
		t.Fatal(err)
	}
	select {
	case op = <-prompts:
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	input, _ := op["input"].([]any)
	if len(input) != 1 || started.GetSession().GetActiveRunId() == "" || op["id"] != "hm_"+started.GetSession().GetActiveRunId() {
		t.Fatalf("StartSession did not deliver the file-only initial run: %v", op)
	}
	attachment, _ := input[0].(map[string]any)
	words, _ := attachment["text"].(string)
	if want := "Attached files:\n" + filepath.Join(dir, "first.txt"); words != want || attachment["type"] != "text" {
		t.Fatalf("StartSession did not deliver the usable host path: %q; want %q", words, want)
	}
	if got, err := os.ReadFile(filepath.Join(dir, "first.txt")); err != nil || !bytes.Equal(got, data) {
		t.Fatalf("initial attachment is not readable: %q / %v", got, err)
	}
	for {
		projection, err := eng.GetSession(ctx, owner, started.GetSession().GetSessionId())
		if err != nil {
			t.Fatal(err)
		}
		if projection.GetSession().GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_IDLE {
			break
		}
		if projection.GetSession().GetProgress().GetLastFailure() != nil {
			t.Fatalf("the Her turn did not settle: %v", projection.GetSession().GetProgress().GetLastFailure())
		}
		select {
		case <-ctx.Done():
			t.Fatal(ctx.Err())
		case <-time.After(15 * time.Millisecond):
		}
	}
}
