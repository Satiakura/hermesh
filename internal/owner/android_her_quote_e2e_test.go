package owner

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"path/filepath"
	"strings"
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

type androidHerQuoteSide struct {
	herv1connect.UnimplementedHerServiceHandler
	next           atomic.Uint64
	offline, wrong atomic.Bool
	mu             sync.Mutex
	prompts        []struct {
		Session, ID string
		Texts       []string
	}
}

func (side *androidHerQuoteSide) Open(ctx context.Context, req *herv1.OpenRequest, stream *connect.ServerStream[herv1.OpenEvent]) error {
	setup := req.GetSetup()
	var params struct {
		Bot          string `json:"bot_id"`
		Conversation string
	}
	if len(setup) != 1 || setup[0].GetMethod() != "bots/open" ||
		json.Unmarshal(setup[0].GetParams(), &params) != nil || params.Bot != "bot-exact" {
		return connect.NewError(connect.CodeInvalidArgument, errors.New("unexpected fixture browser open"))
	}
	session := params.Conversation
	if session == "" {
		session = "main-session"
	}
	if side.wrong.Load() {
		session = "replaced-session"
	}
	if err := stream.Send(&herv1.OpenEvent{Kind: &herv1.OpenEvent_Opened{Opened: &herv1.Opened{
		ConnectionId: fmt.Sprintf("connection-%d", side.next.Add(1)),
		Responses:    []*herv1.Response{{Result: []byte(fmt.Sprintf(`{"session_id":%q}`, session))}},
	}}}); err != nil {
		return err
	}
	<-ctx.Done()
	return ctx.Err()
}

func (side *androidHerQuoteSide) Call(_ context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	var params struct {
		Session string `json:"session_id"`
		Before  string
		Limit   int
		Op      struct {
			Type, ID string
			Input    []struct{ Type, Text string }
		}
	}
	call := req.GetRequest()
	bad := connect.NewError(connect.CodeInvalidArgument, errors.New("unexpected quote fixture call"))
	if req.GetConnectionId() == "" || json.Unmarshal(call.GetParams(), &params) != nil {
		return nil, bad
	}
	answer := func(result string) (*herv1.CallResponse, error) {
		return &herv1.CallResponse{Response: &herv1.Response{Result: []byte(result)}}, nil
	}
	switch call.GetMethod() {
	case "session/history":
		if params.Session != "main-session" || params.Limit != 100 {
			return nil, bad
		}
		switch params.Before {
		case "i2147483647":
			return answer(`{"before":"i100","items":[
				{"type":"tool_result","call_id":"call_ok","result":{"call_id":"call_ok","tool_name":"send_to_user","is_error":false}},
				{"type":"message","message":{"role":"assistant","content":[
				  {"type":"tool_call","name":"send_to_user","id":"call_wrong","arguments":{"type":"question","text":"Secret question","options":[{}]}}]}},
				{"type":"tool_result","call_id":"call_wrong","result":{"call_id":"call_wrong","tool_name":"send_to_user","is_error":false}}
			]}`)
		case "i100":
			return answer(`{"items":[{"type":"message","message":{"role":"assistant","content":[
			  {"type":"tool_call","name":"send_to_user","id":"call_ok","arguments":{"type":"text","text":"Previously delivered.\nSecond line."}},
			  {"type":"tool_call","name":"send_to_user","id":"call_pending","arguments":{"text":"Undelivered"}}
			]}},
			{"type":"message","message_id":"owner-said","message":{"role":"user","content":[
			  {"type":"text","text":" Owner text.\r\nQuoted part 😀. "},
			  {"type":"text","text":"<resource uri=\"her-reply:older\">\n> Not yours now.\n</resource>"},
			  {"type":"image","mime_type":"image/png","data":"private-picture"},
			  {"type":"text","text":"Attached files:\n/private/path.txt"}
			]}},
			{"type":"message","message_id":"machine-mail","mail":{"kind":"routine"},"message":{"role":"user","content":[
			  {"type":"text","text":"A scheduled report"}
			]}}]}`)
		}
	case "session/op":
		if params.Op.Type != "prompt" || params.Op.ID == "" || params.Session == "" {
			return nil, bad
		}
		if side.offline.Load() {
			return nil, connect.NewError(connect.CodeUnavailable, errors.New("machine stopped answering"))
		}
		prompt := struct {
			Session, ID string
			Texts       []string
		}{Session: params.Session, ID: params.Op.ID}
		for _, part := range params.Op.Input {
			if part.Type != "text" {
				return nil, bad
			}
			prompt.Texts = append(prompt.Texts, part.Text)
		}
		side.mu.Lock()
		side.prompts = append(side.prompts, prompt)
		side.mu.Unlock()
		return answer(`{}`)
	}
	return nil, bad
}

func TestAndroidHerQuoteSurvivesOfflineAndKeepsExactConversation(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 25*time.Second)
	t.Cleanup(cancel)
	side := &androidHerQuoteSide{}
	d, target := androidWebSearchRelay(t, ctx, side)
	current := d.owner()
	chosen, release := context.WithCancel(WithMobileHerHistory(ctx))
	t.Cleanup(release)
	opened, ended := make(chan string, 1), make(chan error, 1)
	go func() {
		ended <- current.HerOpen(chosen, target.Machine, &herv1.OpenRequest{Setup: []*herv1.Request{
			{Method: "bots/open", Params: []byte(`{"bot_id":"bot-exact","history_limit":100}`)},
		}}, func(e *herv1.OpenEvent) error {
			if e.GetOpened() != nil {
				opened <- e.GetOpened().GetConnectionId()
			}
			return nil
		})
	}()
	var connection string
	select {
	case connection = <-opened:
	case err := <-ended:
		t.Fatalf("could not open verified conversation: %v", err)
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	send := MobileHerQuotedSend{
		MobileHerModelTarget: target, Bot: "bot-exact", Connection: connection, Session: "main-session",
		ID: "hw_quoted", Text: "I agree.", QuoteRefs: []string{"call_ok"},
	}
	for _, edit := range []func(*MobileHerQuotedSend){
		func(s *MobileHerQuotedSend) { s.Session = "wrong-session" },
		func(s *MobileHerQuotedSend) { s.Conversation = s.Session },
		func(s *MobileHerQuotedSend) { s.QuoteRefs = []string{"call_wrong"} },
		func(s *MobileHerQuotedSend) { s.QuoteRefs = []string{"call_pending"} },
	} {
		other := send
		edit(&other)
		if _, err := d.SendMobileHerQuotes(ctx, other); connect.CodeOf(err) != connect.CodeFailedPrecondition {
			t.Fatalf("an unavailable quote was accepted: %v", err)
		}
	}
	for _, quote := range []MobileHerQuote{
		{Ref: "call_ok", Selection: new("Previously Second"), Mark: true},
		{Ref: "owner-said", Selection: new("/private/path.txt"), Mark: true},
		{Ref: "owner-said", Selection: new("Not yours now."), Mark: true},
		{Ref: "machine-mail", Mark: true},
	} {
		other := send
		other.ID, other.Text, other.QuoteRefs, other.Quotes = "hw_forged", "", nil, []MobileHerQuote{quote}
		if _, err := d.SendMobileHerQuotes(ctx, other); connect.CodeOf(err) != connect.CodeFailedPrecondition {
			t.Fatalf("forged, private, or non-owner quote was accepted: %v", err)
		}
	}
	marked := send
	marked.ID, marked.Text, marked.QuoteRefs = "hw_marks", "", nil
	marked.Quotes = []MobileHerQuote{
		{Ref: "call_ok", Selection: new(" \nSecond line. "), Mark: true, Note: new("Check this.\r\nOne more detail.")},
		{Ref: "call_ok", Selection: new("Previously delivered.")},
		{Ref: "owner-said", Selection: new("Owner text.\r\nQuoted part 😀.")},
		{Ref: "owner-said", Selection: new("Quoted part 😀."), Mark: true},
	}
	if result, err := d.SendMobileHerQuotes(ctx, marked); err != nil || !result.GetDelivered() {
		t.Fatalf("a mark-only draft with selected words did not send: %v", err)
	}
	side.mu.Lock()
	markPrompts := side.prompts
	side.prompts = nil
	side.mu.Unlock()
	if len(markPrompts) != 1 || markPrompts[0].ID != marked.ID || len(markPrompts[0].Texts) != 4 {
		t.Fatalf("expected one mark-only prompt containing four ordered quotes: %+v", markPrompts)
	}
	for i, fragments := range [][]string{
		{"A note on this earlier message of yours, quoted in part:", "> Second line.", "My note: Check this.\nOne more detail."},
		{"Replying to this earlier message of yours, quoted in part:", "> Previously delivered."},
		{"Replying to this earlier message of mine, quoted in full:", "> Owner text.\n> Quoted part 😀."},
		{"A note on this earlier message of mine, quoted in part:", "> Quoted part 😀."},
	} {
		for _, phrase := range fragments {
			if !strings.Contains(markPrompts[0].Texts[i], phrase) {
				t.Fatalf("quote %d did not contain %q: %s", i, phrase, markPrompts[0].Texts[i])
			}
		}
		for _, private := range []string{"/private", "private-picture", "Not yours now.", "A scheduled report"} {
			if strings.Contains(markPrompts[0].Texts[i], private) {
				t.Fatal("the quote exposed a hidden block instead of the owner's actual words")
			}
		}
	}
	side.offline.Store(true)
	response, err := d.SendMobileHerQuotes(ctx, send)
	if err != nil || response.GetDelivered() || response.GetWaiting().GetConversation() != send.Session ||
		len(response.GetWaiting().GetQuotes()) != 1 || !proto.Equal(response.GetWaiting().GetQuotes()[0], response.GetWaiting().GetReply()) {
		t.Fatalf("quoted reply was not kept canonically: %v", err)
	}
	w := response.GetWaiting()
	if w.GetReply().GetRef() != "call_ok" || w.GetReply().GetOwn() || w.GetReply().GetMark() ||
		w.GetReply().GetText() != "Previously delivered.\nSecond line." {
		t.Fatal("waiting quote does not match the actual delivered message")
	}
	release()
	select {
	case <-ended:
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	// Read the SQLite outbox through a newly opened store, without any
	// in-memory quote scope or selected connection used to find the source.
	reopened, err := openStore(filepath.Join(current.cfg.DataDir, "owner.db"))
	if err != nil {
		t.Fatal(err)
	}
	rows, err := reopened.herWaiting(target.Machine, send.Bot)
	reopened.db.Close()
	if err != nil || len(rows) != 1 || !proto.Equal(rows[0], w) {
		t.Fatal("the waiting quote and exact session did not survive reopening storage")
	}
	if other, err := current.HerSend(ctx, &localv1.HerSendRequest{
		Id: "hw_other", MachineId: target.Machine, BotId: send.Bot, Conversation: "other-session",
		Text: "The other conversation.",
	}); err != nil || other.GetWaiting() == nil {
		t.Fatalf("could not keep the other conversation's message while offline: %v", err)
	}
	side.offline.Store(false)
	side.wrong.Store(true)
	if !current.flushWaiting(ctx) {
		t.Fatal("an unverified session incorrectly settled the waiting reply")
	}
	side.mu.Lock()
	wrongDelivered := len(side.prompts)
	side.mu.Unlock()
	if wrongDelivered != 0 {
		t.Fatal("a queued message was sent on a different conversation")
	}
	side.wrong.Store(false)
	if pending := current.flushWaiting(ctx); pending {
		t.Fatal("verified offline messages did not settle")
	}
	side.mu.Lock()
	defer side.mu.Unlock()
	if len(side.prompts) != 2 || side.prompts[0].Session != "main-session" || side.prompts[0].ID != send.ID ||
		len(side.prompts[0].Texts) != 2 || side.prompts[0].Texts[0] != send.Text ||
		!strings.Contains(side.prompts[0].Texts[1], `<resource uri="her-reply:call_ok">`) ||
		!strings.Contains(side.prompts[0].Texts[1], "> Previously delivered.\n> Second line.") ||
		side.prompts[1].Session != "other-session" {
		t.Fatalf("quoted reply/scope was changed during replay: %+v", side.prompts)
	}
}
