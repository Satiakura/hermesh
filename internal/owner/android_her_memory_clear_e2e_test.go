package owner

import (
	"context"
	"encoding/json"
	"errors"
	"strings"
	"sync"
	"testing"
	"time"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/her/v1/herv1connect"
	"github.com/hermeshai/hermesh/internal/herhost"
)

type androidMemoryClearSide struct {
	herv1connect.UnimplementedHerServiceHandler
	mu      sync.Mutex
	version string
	files   int
	writes  int
	reads   int
	lie     bool
}

func (side *androidMemoryClearSide) Open(ctx context.Context, req *herv1.OpenRequest, stream *connect.ServerStream[herv1.OpenEvent]) error {
	if len(req.GetSetup()) != 1 || req.GetSetup()[0].GetMethod() != "bots/open" ||
		string(req.GetSetup()[0].GetParams()) != `{"bot_id":"bot-memory"}` {
		return connect.NewError(connect.CodeInvalidArgument, errors.New("unexpected memory fixture attachment"))
	}
	err := stream.Send(&herv1.OpenEvent{Kind: &herv1.OpenEvent_Opened{Opened: &herv1.Opened{
		ConnectionId: "fixture-memory-connection",
		Responses:    []*herv1.Response{{Result: []byte(`{"session_id":"fixture-memory-session"}`)}},
	}}})
	if err != nil {
		return err
	}
	<-ctx.Done()
	return ctx.Err()
}

func (side *androidMemoryClearSide) Call(_ context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	side.mu.Lock()
	defer side.mu.Unlock()
	request := req.GetRequest()
	var fields map[string]string
	reject := connect.NewError(connect.CodeInvalidArgument, errors.New("unexpected memory fixture operation"))
	if req.GetConnectionId() != "fixture-memory-connection" || json.Unmarshal(request.GetParams(), &fields) != nil ||
		fields["bot_id"] != "bot-memory" {
		return nil, reject
	}
	var payload map[string]any
	switch request.GetMethod() {
	case herhost.MemoryClearPrepareMethod:
		if len(fields) != 2 || fields["session_id"] != "fixture-memory-session" {
			return nil, reject
		}
		payload = map[string]any{"bot_id": "bot-memory", "digest": side.version, "file_count": side.files,
			"total_bytes": side.files * 7, "path": "/private/memory"}
	case herhost.MemoryClearCommitMethod:
		side.writes++
		if len(fields) != 3 || fields["session_id"] != "fixture-memory-session" || side.files == 0 {
			return nil, reject
		}
		if fields["digest"] != side.version {
			return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("private stale details"))
		}
		payload = map[string]any{"bot_id": "bot-memory", "digest": side.version, "file_count": side.files, "cleared": true,
			"trash_path": "/private/trash"}
		if !side.lie {
			side.files = 0
		}
	case "bots/memory":
		side.reads++
		if len(fields) != 1 {
			return nil, reject
		}
		payload = map[string]any{"text": "", "path": "/private/memory/MEMORY.md"}
		if side.files != 0 {
			payload["pages"] = []map[string]string{{"name": "private-note.md", "path": "/private/memory/private-note.md"}}
		}
	default:
		return nil, reject
	}
	raw, err := json.Marshal(payload)
	if err != nil {
		return nil, err
	}
	return &herv1.CallResponse{Response: &herv1.Response{Result: raw}}, nil
}

func TestAndroidHerMemoryClearRequiresScopedImmutableReview(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 20*time.Second)
	defer cancel()
	side := &androidMemoryClearSide{version: strings.Repeat("a", 64), files: 3}
	d, target := androidWebSearchRelay(t, ctx, side)
	lease, pause := context.WithCancel(ctx)
	defer pause()
	opened, done := make(chan string, 1), make(chan error, 1)
	o := d.owner()
	go func() {
		done <- o.HerOpen(WithMobileHerHistory(lease), target.Machine, &herv1.OpenRequest{Setup: []*herv1.Request{{
			Method: "bots/open", Params: []byte(`{"bot_id":"bot-memory"}`),
		}}}, func(e *herv1.OpenEvent) error {
			if e.GetOpened() != nil {
				opened <- e.GetOpened().GetConnectionId()
			}
			return nil
		})
	}()
	scope := MobileHerMemoryClearTarget{Owner: target.Owner, Device: target.Device, Machine: target.Machine,
		Bot: "bot-memory", Session: "fixture-memory-session"}
	select {
	case scope.Connection = <-opened:
	case err := <-done:
		t.Fatalf("could not attach to Her: %v", err)
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	review := func() string {
		t.Helper()
		offer, err := d.PrepareMobileHerMemoryClear(ctx, lease, scope)
		if err != nil || offer.Bot != scope.Bot || offer.FileCount != 3 || offer.TotalBytes != 21 ||
			!herhost.ValidMemoryClearToken(offer.Token) || offer.Token == side.version {
			t.Fatalf("expected bounded local review of three files: %v", err)
		}
		return offer.Token
	}
	token := review()
	for _, edit := range []func(*MobileHerMemoryClearTarget){
		func(s *MobileHerMemoryClearTarget) { s.Bot = "other-bot" },
		func(s *MobileHerMemoryClearTarget) { s.Session = "other-session" },
		func(s *MobileHerMemoryClearTarget) { s.Connection = "other-connection" },
		func(s *MobileHerMemoryClearTarget) { s.Device = strings.Repeat("z", 52) },
	} {
		wrong := scope
		edit(&wrong)
		if _, err := d.CommitMobileHerMemoryClear(ctx, lease, wrong, token); connect.CodeOf(err) != connect.CodeFailedPrecondition {
			t.Fatalf("a different workspace, assistant or session reused the token: %v", err)
		}
	}
	otherLease, stop := context.WithCancel(ctx)
	defer stop()
	if _, err := d.CommitMobileHerMemoryClear(ctx, otherLease, scope, token); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatal("token survived a change of foreground lease")
	}
	side.mu.Lock()
	if side.writes != 0 {
		t.Fatal("a rejected review reached the guarded mutation")
	}
	side.version = strings.Repeat("b", 64)
	side.mu.Unlock()
	if _, err := d.CommitMobileHerMemoryClear(ctx, lease, scope, token); connect.CodeOf(err) != connect.CodeFailedPrecondition ||
		strings.Contains(err.Error(), "private") {
		t.Fatalf("stale version was accepted or leaked server details: %v", err)
	}
	if _, err := d.CommitMobileHerMemoryClear(ctx, lease, scope, token); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatal("used token was retained after a failed mutation")
	}
	token = review()
	side.mu.Lock()
	side.lie = true
	side.mu.Unlock()
	if _, err := d.CommitMobileHerMemoryClear(ctx, lease, scope, token); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("successful receipt was trusted despite surviving memory pages: %v", err)
	}
	token = review()
	side.mu.Lock()
	side.lie = false
	side.mu.Unlock()
	result, err := d.CommitMobileHerMemoryClear(ctx, lease, scope, token)
	if err != nil || result.Bot != scope.Bot || !result.Cleared || result.FileCount != 3 {
		t.Fatalf("verified clear result was lost: %v", err)
	}
	empty, err := d.PrepareMobileHerMemoryClear(ctx, lease, scope)
	if err != nil || empty.Token != "" || empty.FileCount != 0 || empty.TotalBytes != 0 {
		t.Fatalf("empty memory could still be offered for mutation: %v", err)
	}
	side.mu.Lock()
	defer side.mu.Unlock()
	if side.writes != 3 || side.reads != 2 {
		t.Fatalf("expected one stale write, one unverified receipt, one verified mutation and two readbacks; got %d, %d", side.writes, side.reads)
	}
}
