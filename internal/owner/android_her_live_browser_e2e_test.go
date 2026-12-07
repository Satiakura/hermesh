package owner

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"image"
	"image/color"
	"image/jpeg"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/her/v1/herv1connect"
	"github.com/hermeshai/hermesh/pkg/identity"
)

const fixtureLiveBrowserBot = "live-browser-fixture"

type liveBrowserFixtureChat struct {
	session, approval, agent, tab, title string
	explicitTab                          bool
	resolved                             atomic.Bool
	mainEvents                           chan *herv1.Notification
}

func (chat *liveBrowserFixtureChat) opened() []byte {
	task, agents := "null", "[]"
	if !chat.resolved.Load() {
		args := `{"user":"Review the example"}`
		if chat.explicitTab {
			args = fmt.Sprintf(`{"user":"Review the example","tab":%q}`, chat.tab)
		}
		task = fmt.Sprintf(`{"task_id":"fixture-task","turn":1,"approvals":[
			{"call_id":%q,"name":"browser_wait","args":%s,"summary":"Review the example"}
		]}`, chat.approval, args)
		if chat.agent != "" {
			agents = fmt.Sprintf(`[{"agent_id":%q,"status":"running","active_task":%s}]`, chat.agent, task)
			task = "null"
		}
	}
	return []byte(fmt.Sprintf(`{"session_id":%q,"snapshot":{"session":{"session_id":%q,"title":"Her"},
		"last_seq":1,"transcript":{"items":[]},"usage":{"per_model":{}},"active_task":%s,"agents":%s}}`,
		chat.session, chat.session, task, agents))
}

type liveBrowserFixtureView struct {
	chat   *liveBrowserFixtureChat
	events chan *herv1.Notification
	closed chan struct{}
	active bool
}

type liveBrowserFixtureStop struct {
	connection, session, tab string
	ack                      chan string
}

type androidHerLiveBrowserSide struct {
	herv1connect.UnimplementedHerServiceHandler
	chats                 [2]liveBrowserFixtureChat
	starts, inputAttempts atomic.Int32
	mu                    sync.Mutex
	views                 map[string]*liveBrowserFixtureView
	inputs                []string
	stops                 chan liveBrowserFixtureStop
}

func (s *androidHerLiveBrowserSide) Open(ctx context.Context, req *herv1.OpenRequest, stream *connect.ServerStream[herv1.OpenEvent]) error {
	bad := connect.NewError(connect.CodeInvalidArgument, errors.New("unexpected fixture conversation"))
	setup := req.GetSetup()
	var p struct {
		Bot          string `json:"bot_id"`
		Conversation string
		HistoryLimit *int `json:"history_limit"`
	}
	if len(setup) != 1 || setup[0].GetMethod() != "bots/open" || json.Unmarshal(setup[0].GetParams(), &p) != nil ||
		p.Bot != fixtureLiveBrowserBot || p.HistoryLimit == nil {
		return bad
	}
	chat := &s.chats[0]
	if p.Conversation != "" {
		chat = &s.chats[1]
		if p.Conversation != chat.session {
			return bad
		}
	}
	connection, events := "chat-"+chat.session, chat.mainEvents
	if *p.HistoryLimit == 0 {
		s.mu.Lock()
		connection = fmt.Sprintf("viewer-%s-%d", chat.session, len(s.views))
		view := &liveBrowserFixtureView{chat: chat, events: make(chan *herv1.Notification, 8), closed: make(chan struct{})}
		s.views[connection] = view
		s.mu.Unlock()
		events = view.events
		defer close(view.closed)
	}
	if err := stream.Send(&herv1.OpenEvent{Kind: &herv1.OpenEvent_Opened{Opened: &herv1.Opened{
		ConnectionId: connection,
		Responses:    []*herv1.Response{{Result: chat.opened()}},
	}}}); err != nil {
		return err
	}
	for {
		select {
		case <-ctx.Done():
			return ctx.Err()
		case n := <-events:
			if err := stream.Send(&herv1.OpenEvent{Kind: &herv1.OpenEvent_Notification{Notification: n}}); err != nil {
				return err
			}
		}
	}
}

func (s *androidHerLiveBrowserSide) Call(ctx context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	bad := connect.NewError(connect.CodeFailedPrecondition, errors.New("call did not match the fixture browser"))
	call, connection := req.GetRequest(), req.GetConnectionId()
	var p struct {
		Session   string `json:"session_id"`
		Tab       string
		Approval  string `json:"approval_call_id"`
		Agent     string `json:"approval_agent_id"`
		MaxWidth  int    `json:"max_width"`
		MaxHeight int    `json:"max_height"`
		Quality   int
		Event     struct{ Type, Text string }
	}
	if json.Unmarshal(call.GetParams(), &p) != nil {
		return nil, bad
	}
	if call.GetMethod() == "browser/live_stop" {
		s.mu.Lock()
		view := s.views[connection]
		exact := view != nil && view.active && view.chat.session == p.Session && view.chat.tab == p.Tab
		s.mu.Unlock()
		if !exact {
			return nil, bad
		}
		stop := liveBrowserFixtureStop{connection, p.Session, p.Tab, make(chan string, 1)}
		select {
		case s.stops <- stop:
		case <-ctx.Done():
			return nil, ctx.Err()
		}
		select {
		case ack := <-stop.ack:
			return &herv1.CallResponse{Response: &herv1.Response{Result: []byte(ack)}}, nil
		case <-ctx.Done():
			return nil, ctx.Err()
		}
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if call.GetMethod() == "browser/live_start_approved" {
		s.starts.Add(1)
	}
	if call.GetMethod() == "browser/live_input" {
		s.inputAttempts.Add(1)
	}
	view := s.views[connection]
	if view == nil || view.chat.session != p.Session {
		return nil, bad
	}
	data := "{}"
	switch call.GetMethod() {
	case "browser/live_start_approved":
		tab := ""
		if view.chat.explicitTab {
			tab = view.chat.tab
		}
		if view.active || p.Approval != view.chat.approval || p.Agent != view.chat.agent || view.chat.resolved.Load() ||
			p.Tab != tab || p.MaxWidth != 960 || p.MaxHeight != 1280 || p.Quality != 70 {
			return nil, bad
		}
		view.active = true
		data = fmt.Sprintf(`{"tab":%q,"approval_call_id":%q,
			"url":"https://example.invalid/manual","title":%q}`,
			view.chat.tab, p.Approval, view.chat.title)
	case "browser/live_input":
		if !view.active || view.chat.resolved.Load() || p.Tab != view.chat.tab ||
			p.Event.Type != "insert_text" || p.Event.Text == "" {
			return nil, bad
		}
		s.inputs = append(s.inputs, connection+" "+p.Event.Text)
	default:
		return nil, bad
	}
	return &herv1.CallResponse{Response: &herv1.Response{Result: []byte(data)}}, nil
}

func (s *androidHerLiveBrowserSide) viewer(t *testing.T, chat *liveBrowserFixtureChat) (string, *liveBrowserFixtureView) {
	t.Helper()
	s.mu.Lock()
	defer s.mu.Unlock()
	for connection, view := range s.views {
		if view.chat != chat || !view.active {
			continue
		}
		select {
		case <-view.closed:
			continue
		default:
			return connection, view
		}
	}
	t.Fatalf("no open viewer for %q", chat.session)
	return "", nil
}

func liveBrowserAwait[T any](t *testing.T, ctx context.Context, ch <-chan T, operation string) T {
	t.Helper()
	select {
	case result := <-ch:
		return result
	case <-ctx.Done():
		t.Fatalf("%s: %v", operation, ctx.Err())
		var zero T
		return zero
	}
}

// The owner routes a deliberately manual exchange inside the signed machine
// tunnel. The peer emits only fixture JPEGs; no browser is launched.
func TestAndroidHerLiveBrowserExactApprovalOverTLS(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 20*time.Second)
	defer cancel()
	side := &androidHerLiveBrowserSide{views: make(map[string]*liveBrowserFixtureView), stops: make(chan liveBrowserFixtureStop, 4), chats: [2]liveBrowserFixtureChat{
		{session: "fixture-session-a", approval: "fixture-wait-a", tab: "1", title: "Example A", explicitTab: true, mainEvents: make(chan *herv1.Notification, 4)},
		{session: "fixture-session-b", approval: "fixture-wait-b", agent: "fixture-child", tab: "2", title: "Example B", mainEvents: make(chan *herv1.Notification, 4)},
	}}
	d, profile := androidWebSearchRelay(t, ctx, side)
	openConversation := func(chat *liveBrowserFixtureChat, conversation string) MobileHerLiveBrowserTarget {
		t.Helper()
		opened := make(chan string, 1)
		chatCtx, closeChat := context.WithCancel(WithMobileHerHistory(ctx))
		t.Cleanup(closeChat)
		go func() {
			err := d.owner().HerOpen(chatCtx, profile.Machine, &herv1.OpenRequest{Setup: []*herv1.Request{
				{Method: "bots/open", Params: []byte(fmt.Sprintf(`{"bot_id":%q,"conversation":%q,"history_limit":100}`, fixtureLiveBrowserBot, conversation))},
			}}, func(event *herv1.OpenEvent) error {
				if initial := event.GetOpened(); initial != nil {
					opened <- initial.GetConnectionId()
				}
				return nil
			})
			if chatCtx.Err() == nil && err != nil {
				t.Errorf("fixture conversation ended: %v", err)
			}
		}()
		tab := ""
		if chat.explicitTab {
			tab = chat.tab
		}
		return MobileHerLiveBrowserTarget{MobileHerReviewTarget: MobileHerReviewTarget{
			Owner: profile.Owner, Device: profile.Device, Machine: profile.Machine, Bot: fixtureLiveBrowserBot,
			Session: chat.session, Connection: liveBrowserAwait(t, ctx, opened, "open selected Her conversation"),
		}, Approval: chat.approval, Agent: chat.agent, Tab: tab}
	}
	a, b := &side.chats[0], &side.chats[1]
	targetA, targetB := openConversation(a, ""), openConversation(b, b.session)
	leaseA, loseA := context.WithCancel(ctx)
	defer loseA()
	leaseB, loseB := context.WithCancel(ctx)
	defer loseB()
	refuse := func(target MobileHerLiveBrowserTarget, lease context.Context) {
		t.Helper()
		attempt, end := context.WithTimeout(ctx, 3*time.Second)
		defer end()
		if err := d.OpenMobileHerLiveBrowser(attempt, lease, target,
			func(*MobileHerLiveBrowser) error {
				t.Error("ineligible view opened")
				return errors.New("unexpected view")
			},
			func(MobileHerLiveBrowserFrame) error {
				t.Error("ineligible frame delivered")
				return errors.New("unexpected frame")
			},
		); err == nil || attempt.Err() != nil {
			t.Fatalf("ineligible browser view did not fail closed: %v", err)
		}
	}
	for _, change := range []func(*MobileHerLiveBrowserTarget){
		func(p *MobileHerLiveBrowserTarget) { p.Owner = identity.OwnerID([]byte("another fixture profile")) },
		func(p *MobileHerLiveBrowserTarget) { p.Device = strings.Repeat("z", 52) },
		func(p *MobileHerLiveBrowserTarget) { p.Machine = identity.MachineID([]byte("another fixture machine")) },
		func(p *MobileHerLiveBrowserTarget) { p.Bot = "another-fixture-bot" },
		func(p *MobileHerLiveBrowserTarget) { p.Connection = targetB.Connection },
		func(p *MobileHerLiveBrowserTarget) { p.Session = targetB.Session },
		func(p *MobileHerLiveBrowserTarget) { p.Approval = targetB.Approval },
		func(p *MobileHerLiveBrowserTarget) { p.Agent = targetB.Agent },
		func(p *MobileHerLiveBrowserTarget) { p.Tab = b.tab },
		func(p *MobileHerLiveBrowserTarget) { p.Tab = "" },
	} {
		wrong := targetA
		change(&wrong)
		refuse(wrong, leaseA)
	}
	picked := targetB
	picked.Tab = b.tab
	refuse(picked, leaseB)
	if starts := side.starts.Load(); starts != 0 {
		t.Fatalf("a mismatched view reached browser start: %d calls", starts)
	}
	openView := func(target MobileHerLiveBrowserTarget, lease context.Context) (*MobileHerLiveBrowser, <-chan MobileHerLiveBrowserFrame, <-chan error) {
		t.Helper()
		ready, frames, ended := make(chan *MobileHerLiveBrowser, 1), make(chan MobileHerLiveBrowserFrame, 8), make(chan error, 1)
		go func() {
			ended <- d.OpenMobileHerLiveBrowser(ctx, lease, target, func(view *MobileHerLiveBrowser) error {
				ready <- view
				return nil
			}, func(frame MobileHerLiveBrowserFrame) error {
				select {
				case frames <- frame:
					return nil
				case <-ctx.Done():
					return ctx.Err()
				}
			})
		}()
		select {
		case view := <-ready:
			return view, frames, ended
		case err := <-ended:
			t.Fatalf("approved view did not open: %v", err)
		case <-ctx.Done():
			t.Fatal(ctx.Err())
		}
		return nil, nil, nil
	}
	viewA, framesA, endedA := openView(targetA, leaseA)
	viewB, framesB, endedB := openView(targetB, leaseB)
	refuse(targetA, leaseA)
	connectionA, fixtureA := side.viewer(t, a)
	connectionB, fixtureB := side.viewer(t, b)
	if viewA.Opened.Session != a.session || viewA.Opened.Tab != a.tab ||
		viewB.Opened.Session != b.session || viewB.Opened.Tab != b.tab ||
		connectionA == connectionB || connectionA == targetA.Connection || connectionB == targetB.Connection {
		t.Fatal("the dedicated viewers were not independently attached to their selected tabs")
	}
	jpegData := func(shade uint8) string {
		t.Helper()
		var pixel bytes.Buffer
		picture := image.NewGray(image.Rect(0, 0, 2, 2))
		picture.SetGray(0, 0, color.Gray{Y: shade})
		if err := jpeg.Encode(&pixel, picture, nil); err != nil {
			t.Fatal(err)
		}
		return base64.StdEncoding.EncodeToString(pixel.Bytes())
	}
	photoA, photoB := jpegData(60), jpegData(200)
	frame := func(session, tab, title, data string) *herv1.Notification {
		return &herv1.Notification{Method: "browser/live_frame", Params: []byte(fmt.Sprintf(
			`{"session_id":%q,"tab":%q,"title":%q,"url":"https://example.invalid/manual","width":4,"height":6,"data":%q}`,
			session, tab, title, data))}
	}
	fixtureA.events <- frame(b.session, a.tab, "Wrong session", photoB)
	fixtureA.events <- frame(a.session, b.tab, "Wrong tab", photoB)
	fixtureA.events <- frame(a.session, a.tab, "Not a picture", "%%%")
	fixtureA.events <- frame(a.session, a.tab, a.title, photoA)
	fixtureB.events <- frame(b.session, b.tab, b.title, photoB)
	for _, viewer := range []struct {
		chat   *liveBrowserFixtureChat
		frames <-chan MobileHerLiveBrowserFrame
		data   string
	}{{a, framesA, photoA}, {b, framesB, photoB}} {
		got := liveBrowserAwait(t, ctx, viewer.frames, "receive selected browser frame")
		if got.Session != viewer.chat.session || got.Tab != viewer.chat.tab || got.Title != viewer.chat.title ||
			got.Width != 4 || got.Height != 6 || got.Data != viewer.data || got.URL != "https://example.invalid" {
			t.Fatalf("unexpected frame for %s: %.100q", viewer.chat.session, got.Title)
		}
	}
	input := func(text string) MobileHerLiveBrowserInput {
		return MobileHerLiveBrowserInput{Type: "insert_text", Text: text}
	}
	if err := viewA.Input(ctx, input("Example A user text")); err != nil {
		t.Fatalf("send manual input to A: %v", err)
	}
	stopView := func(view *MobileHerLiveBrowser, connection string, chat *liveBrowserFixtureChat) (chan<- string, <-chan error) {
		t.Helper()
		ended := make(chan error, 1)
		go func() { ended <- view.Stop(ctx) }()
		request := liveBrowserAwait(t, ctx, side.stops, "receive exact stop request")
		if request.connection != connection || request.session != chat.session || request.tab != chat.tab {
			t.Fatalf("the stop request left viewer %s", chat.session)
		}
		if err := view.Input(ctx, input("Released input")); err == nil {
			t.Fatal("a stopping viewer still accepted manual input")
		}
		return request.ack, ended
	}
	ackA, stopA := stopView(viewA, connectionA, a)
	if err := viewB.Input(ctx, input("Example B user text")); err != nil {
		t.Fatalf("a pending stop for A affected approved viewer B: %v", err)
	}
	select {
	case err := <-stopA:
		t.Fatalf("stop returned before the host acknowledged it: %v", err)
	default:
	}
	ackA <- `{}`
	if err := liveBrowserAwait(t, ctx, stopA, "acknowledge viewer A stop"); err != nil {
		t.Fatalf("host acknowledged the exact stop: %v", err)
	}
	liveBrowserAwait(t, ctx, endedA, "end viewer after its acknowledged stop")
	liveBrowserAwait(t, ctx, fixtureA.closed, "close the acknowledged browser stream")

	ackB, stopB := stopView(viewB, connectionB, b)
	ackB <- `{"stopped":false}`
	if err := liveBrowserAwait(t, ctx, stopB, "reject an unconfirmed stop"); err == nil {
		t.Fatal("a non-affirmative host response was accepted as a completed stop")
	}
	liveBrowserAwait(t, ctx, endedB, "end viewer after failed stop")
	liveBrowserAwait(t, ctx, fixtureB.closed, "close browser stream after failed stop")

	viewA, _, endedA = openView(targetA, leaseA)
	_, fixtureA = side.viewer(t, a)
	a.resolved.Store(true)
	resolved := herSessionEvent(a.session, 2, "approval_resolved", fmt.Sprintf(`"call_id":%q,"decision":{"type":"approve"}`, a.approval))
	a.mainEvents <- resolved
	fixtureA.events <- resolved
	if err := liveBrowserAwait(t, ctx, endedA, "end viewer upon approval resolution"); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("the resolved approval did not invalidate the browser view: %v", err)
	}
	liveBrowserAwait(t, ctx, fixtureA.closed, "close resolved browser stream")
	if err := viewA.Input(ctx, input("Stale A input")); err == nil {
		t.Fatal("resolved approval still accepted manual input")
	}
	refuse(targetA, leaseA)
	viewB, _, endedB = openView(targetB, leaseB)
	_, fixtureB = side.viewer(t, b)
	loseB()
	if err := liveBrowserAwait(t, ctx, endedB, "end viewer upon foreground loss"); err != nil {
		t.Fatalf("closing the view on foreground loss returned an error: %v", err)
	}
	liveBrowserAwait(t, ctx, fixtureB.closed, "close viewer after foreground loss")
	if err := viewB.Input(ctx, input("Stale B input")); err == nil {
		t.Fatal("a viewer that lost foreground still accepted manual input")
	}
	refuse(targetB, leaseB)

	reopenedB, _, reopenedEnd := openView(targetB, ctx)
	reopenedConnection, reopenedFixture := side.viewer(t, b)
	if reopenedConnection == connectionB {
		t.Fatal("reopening reused the expired browser stream")
	}
	b.mainEvents <- &herv1.Notification{Method: "session/detached", Params: []byte(fmt.Sprintf(`{"session_id":%q,"reason":"closed"}`, b.session))}
	liveBrowserAwait(t, ctx, reopenedEnd, "end viewer when the selected conversation detaches")
	liveBrowserAwait(t, ctx, reopenedFixture.closed, "close browser stream for detached conversation")
	if err := reopenedB.Input(ctx, input("Detached B input")); err == nil {
		t.Fatal("a detached conversation still accepted browser input")
	}
	refuse(targetB, ctx)

	side.mu.Lock()
	defer side.mu.Unlock()
	if got := side.inputs; len(got) != 2 || got[0] != connectionA+" Example A user text" || got[1] != connectionB+" Example B user text" ||
		side.starts.Load() != 5 || side.inputAttempts.Load() != 2 || len(side.stops) != 0 {
		t.Fatalf("the daemon saw unexpected starts or input: %d starts, %d attempts, %q", side.starts.Load(), side.inputAttempts.Load(), got)
	}
}
