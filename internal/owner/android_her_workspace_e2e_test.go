package owner

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"connectrpc.com/connect"

	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/her/v1/herv1connect"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/local/v1/localv1connect"
	"github.com/hermeshai/hermesh/internal/herhost"
	"github.com/hermeshai/hermesh/pkg/transport"
)

const androidWorkspaceBot = `{"id":"her","name":"Her","default":true,"routines":[{"id":"task-1","name":"Morning notes","state":"active","when":"Every morning"}]}`

const androidWorkspaceRun = `{"run":{"id":"run-1","outcome":"reported","report":"Notes sent.",` +
	`"scheduled":"2026-12-04T10:00:00Z","started":"2026-12-04T10:02:30Z","ended":"2026-12-04T10:03:10Z",` +
	`"delivered":"2026-12-04T10:03:12Z","late":true,"usage":{"per_model":{"one":{"input":10,"output":15,"cache_read":20},"two":{"cache_write":30}}}},` +
	`"transcript":[{"type":"message","message_id":"fixture-note"}]}`

type androidWorkspaceQuery struct {
	method, params, result string
}

func androidWorkspaceQueries(files string) []androidWorkspaceQuery {
	return []androidWorkspaceQuery{
		{"bots/routine", `{"bot_id":"her","routine_id":"task-1"}`, `{"routine":{"summary":{"id":"task-1","name":"Morning notes"},"prompt":"Collect the notes."}}`},
		{"bots/routine_runs", `{"bot_id":"her","routine_id":"task-1","limit":20}`, `{"runs":[{"id":"run-1","outcome":"reported"}]}`},
		{"bots/routine_run", `{"bot_id":"her","routine_id":"task-1","run_id":"run-1"}`, androidWorkspaceRun},
		{"bots/memory", `{"bot_id":"her"}`, `{"text":"A remembered preference.","pages":[{"name":"notes.md","path":"/her/memory/notes.md"}]}`},
		{"deliveries/list", `{"bot_id":"her","limit":20}`, files},
		{"deliveries/list", `{"bot_id":"her","limit":20,"before":35}`, `{"files":[],"seen":18}`},
		{"deliveries/sources", `{"bot_id":"her"}`, `{"sources":[{"filter":{"kind":"conversation"},"files":1,"media":0,"latest":51},` +
			`{"filter":{"kind":"routine","id":"task-1"},"name":"Morning notes","files":1,"media":1,"latest":46},` +
			`{"filter":{"kind":"session","name":"Test review"},"files":1,"media":0,"latest":39}],"silent":0}`},
		{"deliveries/list", `{"bot_id":"her","limit":20,"query":"morning","media":false,"source":{"kind":"conversation"}}`, files},
		{"deliveries/list", `{"bot_id":"her","limit":20,"query":"morning","media":false,"source":{"kind":"conversation"},"before":35}`, `{"files":[],"seen":18}`},
		{"deliveries/list", `{"bot_id":"her","limit":20,"query":"review","media":false,"source":{"kind":"session","name":"Test review"}}`, `{"files":[],"seen":19}`},
		{"deliveries/list", `{"bot_id":"her","limit":20,"media":true,"source":{"kind":"routine","id":"task-1"}}`, `{"files":[],"seen":20}`},
	}
}

type androidHerWorkspaceSide struct {
	herv1connect.UnimplementedHerServiceHandler
	pauses  atomic.Int32
	runOpen atomic.Bool
	queries []androidWorkspaceQuery
	files   *herhost.Host
}

func (side *androidHerWorkspaceSide) Open(ctx context.Context, req *herv1.OpenRequest, stream *connect.ServerStream[herv1.OpenEvent]) error {
	if len(req.GetSetup()) == 1 && req.GetSetup()[0].GetMethod() == "bots/open" &&
		string(req.GetSetup()[0].GetParams()) == `{"bot_id":"her"}` {
		side.runOpen.Store(true)
		defer side.runOpen.Store(false)
		if err := stream.Send(&herv1.OpenEvent{Kind: &herv1.OpenEvent_Opened{Opened: &herv1.Opened{
			ConnectionId: "workspace-runs",
			Responses:    []*herv1.Response{{Result: []byte(`{"session_id":"fixture-run-history"}`)}},
		}}}); err != nil {
			return err
		}
		<-ctx.Done()
		return nil
	}
	if len(req.GetSetup()) != 1 || req.GetSetup()[0].GetMethod() != "bots/subscribe" {
		return connect.NewError(connect.CodeInvalidArgument, errors.New("not the default-bot subscription"))
	}
	return stream.Send(&herv1.OpenEvent{Kind: &herv1.OpenEvent_Opened{Opened: &herv1.Opened{
		ConnectionId: "workspace-fixture",
		Responses:    []*herv1.Response{{Result: []byte(`{"bots":[` + androidWorkspaceBot + `]}`)}},
	}}})
}

func (side *androidHerWorkspaceSide) Call(_ context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	connection := req.GetConnectionId()
	if connection != "" && (connection != "workspace-runs" || !side.runOpen.Load() ||
		req.GetRequest().GetMethod() != "bots/routine_run") || req.GetLocale() != "zh-CN" {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("not an Android workspace request"))
	}
	if req.GetRequest().GetMethod() == "bots/routine_set_enabled" &&
		string(req.GetRequest().GetParams()) == `{"bot_id":"her","routine_id":"task-1","enabled":false}` {
		side.pauses.Add(1)
		return &herv1.CallResponse{Response: &herv1.Response{Result: []byte(`{}`)}}, nil
	}
	for _, q := range side.queries {
		if q.method == req.GetRequest().GetMethod() && q.params == string(req.GetRequest().GetParams()) {
			return &herv1.CallResponse{Response: &herv1.Response{Result: []byte(q.result)}}, nil
		}
	}
	return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("unexpected bot, method or cursor"))
}

func verifyAndroidHerRunWire(t *testing.T, ctx context.Context, client localv1connect.LocalServiceClient, machine string, side *androidHerWorkspaceSide) {
	t.Helper()
	runsCtx, stopRuns := context.WithCancel(ctx)
	defer stopRuns()
	opened, err := client.HerOpen(runsCtx, &localv1.HerOpenRequest{MachineId: machine, Open: &herv1.OpenRequest{
		Setup: []*herv1.Request{{Method: "bots/open", Params: []byte(`{"bot_id":"her"}`)}},
	}})
	if err != nil {
		t.Fatal(err)
	}
	defer opened.Close()
	if !opened.Receive() {
		t.Fatalf("opening run history connection: %v", opened.Err())
	}
	connection := opened.Msg().GetOpened().GetConnectionId()
	readRun := func(connection, params string) (*herv1.CallResponse, error) {
		return client.HerCall(ctx, &localv1.HerCallRequest{MachineId: machine, Call: &herv1.CallRequest{
			Locale: "zh-CN", ConnectionId: connection,
			Request: &herv1.Request{Method: "bots/routine_run", Params: []byte(params)},
		}})
	}
	const expectedRun = `{"bot_id":"her","routine_id":"task-1","run_id":"run-1"}`
	if response, err := readRun(connection, expectedRun); err != nil || string(response.GetResponse().GetResult()) != androidWorkspaceRun {
		t.Fatalf("attached history call did not return this run's receipt and usage: %v, %v", response, err)
	}
	for _, bad := range []struct{ connection, params string }{
		{"other-connection", expectedRun},
		{connection, `{"bot_id":"other","routine_id":"task-1","run_id":"run-1"}`},
		{connection, `{"bot_id":"her","routine_id":"other-task","run_id":"run-1"}`},
		{connection, `{"bot_id":"her","routine_id":"task-1","run_id":"other-run"}`},
	} {
		if response, err := readRun(bad.connection, bad.params); connect.CodeOf(err) != connect.CodeInvalidArgument || response != nil {
			t.Fatalf("wrong history scope received a run: %v, %v", response, err)
		}
	}
	stopRuns()
	tick := time.NewTicker(10 * time.Millisecond)
	defer tick.Stop()
	for side.runOpen.Load() {
		select {
		case <-ctx.Done():
			t.Fatal("The held run history connection did not close.")
		case <-tick.C:
		}
	}
	if _, err := readRun(connection, expectedRun); connect.CodeOf(err) != connect.CodeInvalidArgument {
		t.Fatalf("an expired connection should not return a run: %v", err)
	}
}

func (side *androidHerWorkspaceSide) Download(ctx context.Context, req *herv1.DownloadRequest, stream *connect.ServerStream[herv1.DownloadResponse]) error {
	return side.files.Download(ctx, req, stream.Send)
}

// Files are served by the host itself even if its optional assistant process
// isn't present. Deliberately name a missing daemon in the temporary tree.
func openAndroidHerFiles(t *testing.T, ctx context.Context, home string) *herhost.Host {
	t.Helper()
	host := herhost.New(herhost.Config{
		Bin:    filepath.Join(home, "missing-her-daemon"),
		Socket: filepath.Join(home, "her.sock"),
		Env:    func() []string { return []string{"HER_HOME=" + home, "HER_DESKTOP=off"} },
		Logger: slog.New(slog.DiscardHandler),
	})
	host.Start()
	t.Cleanup(host.Stop)
	tick := time.NewTicker(10 * time.Millisecond)
	defer tick.Stop()
	for !strings.Contains(host.Status().GetError(), "her could not start:") {
		select {
		case <-ctx.Done():
			t.Fatalf("Her did not prepare its local file roots: %v", ctx.Err())
		case <-tick.C:
		}
	}
	return host
}

// Follow Android's LocalService ProtoJSON requests to a separate Her host
// and verify an exact sent snapshot and the first files page kept offline.
func TestAndroidHerWorkspaceReadsScheduledTasksAndKeptFiles(t *testing.T) {
	d, err := Open(Config{DataDir: t.TempDir(), NoLocalMachine: true})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(d.Close)
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancel()
	const name = "notes.md"
	// Longer than one machine stream frame; the live file has distinct bytes.
	sent := strings.Repeat("Sent immutable notes.\n", 4000)
	hash := fmt.Sprintf("%x", sha256.Sum256([]byte(sent)))
	home := t.TempDir()
	botDir := filepath.Join(home, "bots", "her")
	live := filepath.Join(botDir, "files", name)
	snapshot := filepath.Join(botDir, "sent", hash, name)
	write := func(path, text string) {
		t.Helper()
		if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(path, []byte(text), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	write(filepath.Join(botDir, "bot.json"), `{"id":"her"}`)
	write(filepath.Join(home, "bots", "other", "bot.json"), `{"id":"other"}`)
	write(live, "This live file changed after the delivery.")
	write(snapshot, sent)
	files, err := json.Marshal(map[string]any{"seen": 18, "next": 35, "files": []any{map[string]any{
		"path": live, "name": name, "kind": "doc", "versions": []any{map[string]any{
			"seq": 51, "size": len(sent), "text": "Morning notes", "sha256": hash,
			"snapshot": snapshot, "session_id": "conv-b1", "call_id": "send-1", "mime_type": "text/markdown",
		}},
	}}})
	if err != nil {
		t.Fatal(err)
	}
	mux := http.NewServeMux()
	side := &androidHerWorkspaceSide{queries: androidWorkspaceQueries(string(files)), files: openAndroidHerFiles(t, ctx, home)}
	mux.Handle(herv1connect.NewHerServiceHandler(side))
	hostEnd, ownerEnd := net.Pipe()
	go transport.ServeH2(ctx, hostEnd, mux)
	h2, err := transport.NewH2Client(ownerEnd)
	if err != nil {
		t.Fatal(err)
	}
	defer h2.Close()
	const machine = "workspace-machine"
	d.owner().herReach = func(_ context.Context, id string) (herMachine, error) {
		if id != machine {
			return nil, connect.NewError(connect.CodeNotFound, errors.New("unknown machine"))
		}
		return herRemote{her: herv1connect.NewHerServiceClient(h2, "https://her-machine", transport.ClientNoCompression)}, nil
	}
	front := httptest.NewUnstartedServer(d.LocalHandler())
	front.EnableHTTP2 = true
	front.StartTLS()
	defer front.Close()
	client := localv1connect.NewLocalServiceClient(front.Client(), front.URL, connect.WithProtoJSON())
	stream, err := client.HerOpen(ctx, &localv1.HerOpenRequest{MachineId: machine, Open: &herv1.OpenRequest{
		Setup: []*herv1.Request{{Method: "bots/subscribe", Params: []byte(`{}`)}},
	}})
	if err != nil {
		t.Fatal(err)
	}
	defer stream.Close()
	if !stream.Receive() {
		t.Fatalf("opening default-bot stream: %v", stream.Err())
	}
	answers := stream.Msg().GetOpened().GetResponses()
	if len(answers) != 1 || string(answers[0].GetResult()) != `{"bots":[`+androidWorkspaceBot+`]}` {
		t.Fatalf("missing scheduled task summary: %v (%v)", stream.Msg(), stream.Err())
	}
	call := func(method, params string) (*herv1.CallResponse, error) {
		return client.HerCall(ctx, &localv1.HerCallRequest{MachineId: machine, Call: &herv1.CallRequest{
			Locale: "zh-CN", Request: &herv1.Request{Method: method, Params: []byte(params)},
		}})
	}
	var deliveryPage []byte
	for _, q := range side.queries {
		got, err := call(q.method, q.params)
		if err != nil || string(got.GetResponse().GetResult()) != q.result {
			t.Fatalf("%s: got %v, %v", q.method, got, err)
		}
		if q.method == "deliveries/list" && q.params == `{"bot_id":"her","limit":20}` {
			deliveryPage = got.GetResponse().GetResult()
		}
	}
	verifyAndroidHerRunWire(t, ctx, client, machine, side)
	for _, bad := range []string{
		`{"bot_id":"other","limit":20,"query":"morning","media":false,"source":{"kind":"conversation"}}`,
		`{"bot_id":"her","limit":20,"query":"other","media":false,"source":{"kind":"conversation"},"before":35}`,
		`{"bot_id":"her","limit":20,"query":"morning","media":false,"source":{"kind":"conversation"},"before":39}`,
	} {
		if _, err := call("deliveries/list", bad); connect.CodeOf(err) != connect.CodeInvalidArgument {
			t.Errorf("fixture let the query or its selected scope change during paging: %v", err)
		}
	}
	var delivered struct {
		Files []struct {
			Path     string
			Versions []struct{ Snapshot, SHA256 string }
		}
	}
	if err := json.Unmarshal(deliveryPage, &delivered); err != nil || len(delivered.Files) != 1 ||
		len(delivered.Files[0].Versions) != 1 || delivered.Files[0].Path != live {
		t.Fatalf("invalid sent-version metadata: %s, %v", deliveryPage, err)
	}
	version := delivered.Files[0].Versions[0]
	if version.Snapshot == delivered.Files[0].Path || version.Snapshot != snapshot || version.SHA256 != hash {
		t.Fatalf("the assistant did not advertise its immutable snapshot: %v", version)
	}
	download := func(bot, path, stage string) (*localv1.HerDownloadResponse, error) {
		t.Helper()
		return client.HerDownload(ctx, &localv1.HerDownloadRequest{MachineId: machine, BotId: bot, Path: path, LocalDir: stage})
	}
	stage := t.TempDir()
	saved, err := download("her", version.Snapshot, stage)
	if err != nil || saved.GetLocalPath() != filepath.Join(stage, name) {
		t.Fatalf("the sent version did not arrive in Android's staging folder: %v %v", saved, err)
	}
	if content, err := os.ReadFile(saved.GetLocalPath()); err != nil || string(content) != sent ||
		fmt.Sprintf("%x", sha256.Sum256(content)) != version.SHA256 {
		t.Fatalf("the unmodified sent version did not survive transport: %d bytes, %v", len(content), err)
	}
	for _, bad := range []struct {
		bot, path string
		want      connect.Code
	}{
		{"other", version.Snapshot, connect.CodePermissionDenied},
		{"her", filepath.Join(botDir, "sent", strings.Repeat("0", 64), name), connect.CodeNotFound},
	} {
		stage := t.TempDir()
		if got, err := download(bad.bot, bad.path, stage); connect.CodeOf(err) != bad.want || got.GetLocalPath() != "" {
			t.Fatalf("invalid snapshot %q for %q: %v %v, wanted %v", bad.path, bad.bot, got, err, bad.want)
		}
		if entries, err := os.ReadDir(stage); err != nil || len(entries) != 0 {
			t.Fatalf("rejected snapshot left files in Android's staging folder: %v %v", entries, err)
		}
	}
	const pause = "bots/routine_set_enabled"
	if _, err := call(pause, `{"bot_id":"other","routine_id":"task-1","enabled":false}`); connect.CodeOf(err) != connect.CodeInvalidArgument {
		t.Fatalf("the wrong assistant's scheduled task should not change: %v", err)
	}
	if side.pauses.Load() != 0 {
		t.Fatal("reading the workspace or requesting the wrong task paused a scheduled task")
	}
	if got, err := call(pause, `{"bot_id":"her","routine_id":"task-1","enabled":false}`); err != nil ||
		string(got.GetResponse().GetResult()) != `{}` || side.pauses.Load() != 1 {
		t.Fatalf("the confirmed pause did not target the scheduled task on this host: %v, %v", got, err)
	}
	if err := h2.Close(); err != nil {
		t.Fatal(err)
	}
	kept, err := client.GetHerConversation(ctx, &localv1.GetHerConversationRequest{MachineId: machine})
	if err != nil || string(kept.GetBot()) != androidWorkspaceBot || string(kept.GetDeliveries()) != string(files) {
		t.Fatalf("offline Her should keep its matching bot and first file page: %v %v", kept, err)
	}
	other, err := client.GetHerConversation(ctx, &localv1.GetHerConversationRequest{MachineId: "another-machine"})
	if err != nil || len(other.GetDeliveries()) != 0 {
		t.Fatalf("kept files leaked to another machine: %v %v", other, err)
	}
}
