package owner

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"slices"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/her/v1/herv1connect"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	"google.golang.org/protobuf/proto"
)

type androidHerOutboxRecoverySide struct {
	herv1connect.UnimplementedHerServiceHandler
	offline, deleted, denied atomic.Bool
	uploads, missingOpens    atomic.Int32
	mu                       sync.Mutex
	attempted, delivered     []string
}

func (side *androidHerOutboxRecoverySide) Open(ctx context.Context, req *herv1.OpenRequest, stream *connect.ServerStream[herv1.OpenEvent]) error {
	if side.offline.Load() {
		return connect.NewError(connect.CodeUnavailable, errors.New("machine offline"))
	}
	var params struct {
		Bot          string `json:"bot_id"`
		Conversation string
	}
	setup := req.GetSetup()
	if len(setup) != 1 || setup[0].GetMethod() != "bots/open" || json.Unmarshal(setup[0].GetParams(), &params) != nil ||
		params.Bot != "bot-outbox" {
		return connect.NewError(connect.CodeInvalidArgument, errors.New("unrecognized open"))
	}
	session := params.Conversation
	if session == "" {
		session = "current-main"
	}
	answer := &herv1.Response{Result: []byte(fmt.Sprintf(`{"session_id":%q}`, session))}
	if session == "old-main" {
		side.missingOpens.Add(1)
		if side.deleted.Load() {
			answer = &herv1.Response{Error: &herv1.Error{Code: -32002, Message: "not found", Data: []byte(`{"kind":"session_not_found"}`)}}
		}
	}
	if err := stream.Send(&herv1.OpenEvent{Kind: &herv1.OpenEvent_Opened{Opened: &herv1.Opened{
		ConnectionId: "on-" + session, Responses: []*herv1.Response{answer},
	}}}); err != nil {
		return err
	}
	<-ctx.Done()
	return ctx.Err()
}

func (side *androidHerOutboxRecoverySide) Call(_ context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	var p struct {
		Session string `json:"session_id"`
		Op      struct{ Type, ID string }
	}
	if req.GetRequest().GetMethod() != "session/op" || json.Unmarshal(req.GetRequest().GetParams(), &p) != nil ||
		p.Session == "" || req.GetConnectionId() != "on-"+p.Session || p.Op.Type != "prompt" || p.Op.ID == "" {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("wrong prompt scope"))
	}
	side.mu.Lock()
	defer side.mu.Unlock()
	key := p.Session + ":" + p.Op.ID
	side.attempted = append(side.attempted, key)
	if side.denied.Load() && p.Session == "consent-room" {
		return &herv1.CallResponse{Response: &herv1.Response{Error: &herv1.Error{
			Code: -32600, Message: "AI sharing is blocked", Data: []byte(`{"kind":"ai_consent_required"}`),
		}}}, nil
	}
	side.delivered = append(side.delivered, key)
	return &herv1.CallResponse{Response: &herv1.Response{Result: []byte(`{}`)}}, nil
}

func (side *androidHerOutboxRecoverySide) Upload(context.Context, *connect.ClientStream[herv1.UploadRequest]) (*herv1.UploadResponse, error) {
	side.uploads.Add(1)
	return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("the orphan attachment must stay on device"))
}

func TestAndroidHerOutboxRecoveryKeepsBlockedConversationsSeparateTLS(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 25*time.Second)
	t.Cleanup(cancel)
	side := &androidHerOutboxRecoverySide{}
	side.offline.Store(true)
	side.deleted.Store(true)
	side.denied.Store(true)
	d, target := androidWebSearchRelay(t, ctx, side)
	o := d.owner()
	l := &localService{d: d}
	attachment := filepath.Join(t.TempDir(), "local-note.txt")
	if err := os.WriteFile(attachment, []byte("retained attachment"), 0600); err != nil {
		t.Fatal(err)
	}
	const bot = "bot-outbox"
	send := func(id, conv string, paths ...string) *localv1.HerSendResponse {
		t.Helper()
		r, err := l.HerSend(ctx, &localv1.HerSendRequest{MachineId: target.Machine, BotId: bot, Id: id,
			Conversation: conv, Text: "Kept text for " + id, LocalPaths: paths})
		if err != nil || r == nil {
			t.Fatalf("HerSend %s: %v", id, err)
		}
		return r
	}
	old := send("hw_orphan", "old-main", attachment).GetWaiting()
	consent := send("hw_consent", "consent-room").GetWaiting()
	if old.GetId() == "" || consent.GetId() == "" ||
		send("hw_old_next", "old-main").GetWaiting().GetId() == "" ||
		send("hw_consent_next", "consent-room").GetWaiting().GetId() == "" ||
		send("hw_room_first", "work-room").GetWaiting().GetId() == "" ||
		send("hw_main", "").GetWaiting().GetId() == "" ||
		send("hw_room_next", "work-room").GetWaiting().GetId() == "" {
		t.Fatal("offline entries did not remain queued in their exact conversations")
	}
	side.offline.Store(false)
	if !o.flushWaiting(ctx) {
		t.Fatal("inaccessible and refused rows should stay in the outbox")
	}
	list := func() []*localv1.HerWaiting {
		t.Helper()
		got, err := l.ListHerWaiting(ctx, &localv1.ListHerWaitingRequest{MachineId: target.Machine, BotId: bot})
		if err != nil {
			t.Fatal(err)
		}
		return got.GetWaiting()
	}
	kept := list()
	if len(kept) != 4 || kept[0].GetId() != old.GetId() || kept[0].GetError() != heldHerConversation ||
		kept[1].GetId() != consent.GetId() || kept[1].GetError() != heldHerConsent ||
		kept[2].GetId() != "hw_old_next" || kept[3].GetId() != "hw_consent_next" {
		t.Fatalf("unexpected held rows: %v", kept)
	}
	old.Error = heldHerConversation
	if !proto.Equal(kept[0], old) || side.uploads.Load() != 0 {
		t.Fatal("the old conversation's message or attachment did not stay intact on the device")
	}
	assertCalls := func(attempted, delivered []string) {
		t.Helper()
		side.mu.Lock()
		defer side.mu.Unlock()
		if !slices.Equal(side.attempted, attempted) || !slices.Equal(side.delivered, delivered) {
			t.Fatalf("wrong prompt order or destination: attempted %v, delivered %v", side.attempted, side.delivered)
		}
	}
	attempted := []string{"consent-room:hw_consent", "work-room:hw_room_first", "current-main:hw_main", "work-room:hw_room_next"}
	assertCalls(attempted, attempted[1:])

	// A later host recovery or consent change cannot silently release the held heads.
	side.deleted.Store(false)
	side.denied.Store(false)
	if !o.flushWaiting(ctx) || len(list()) != 4 || side.missingOpens.Load() != 1 || side.uploads.Load() != 0 {
		t.Fatal("recovery replayed an explicit hold")
	}
	assertCalls(attempted, attempted[1:])
	wrong := "current-main"
	discard := MobileHerOutboxTarget{Owner: target.Owner, Device: target.Device, Machine: target.Machine, Bot: bot,
		Conversation: &wrong, ID: old.GetId()}
	if err := d.DiscardMobileHerWaiting(ctx, discard); connect.CodeOf(err) != connect.CodeNotFound {
		t.Fatalf("an unrelated conversation discarded a held row: %v", err)
	}
	discard.ID, discard.Conversation = consent.GetId(), proto.String("consent-room")
	if err := d.DiscardMobileHerWaiting(ctx, discard); err != nil {
		t.Fatal(err)
	}
	if !o.flushWaiting(ctx) || len(list()) != 2 {
		t.Fatal("discard did not resume only the selected conversation")
	}
	assertCalls(append(attempted, "consent-room:hw_consent_next"), append(attempted[1:], "consent-room:hw_consent_next"))
}
