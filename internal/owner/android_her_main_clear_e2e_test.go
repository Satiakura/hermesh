package owner

import (
	"context"
	"encoding/json"
	"errors"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/her/v1/herv1connect"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	"github.com/hermeshai/hermesh/internal/herhost"
	"github.com/hermeshai/hermesh/pkg/identity"
)

const (
	clearFixtureBot  = "fixture-clear-bot"
	clearFixtureMain = "fixture-old-main"
	clearFixtureSide = "fixture-side-chat"
)

type androidMainClearSide struct {
	herv1connect.UnimplementedHerServiceHandler
	reads, writes  atomic.Int32
	mu             sync.Mutex
	digest         string
	cleared        bool
	unverified     string
	commitEntered  chan struct{}
	continueCommit chan struct{}
	detach         chan struct{}
	detachObserved chan bool
}

func (s *androidMainClearSide) Open(ctx context.Context, req *herv1.OpenRequest, stream *connect.ServerStream[herv1.OpenEvent]) error {
	setup := req.GetSetup()
	var params struct {
		Bot          string `json:"bot_id"`
		Conversation string
	}
	bad := connect.NewError(connect.CodeInvalidArgument, errors.New("unexpected main-clear fixture open"))
	if len(setup) != 1 || setup[0].GetMethod() != "bots/open" ||
		json.Unmarshal(setup[0].GetParams(), &params) != nil || params.Bot != clearFixtureBot {
		return bad
	}
	session := params.Conversation
	var retired <-chan struct{}
	switch session {
	case "":
		session, retired = clearFixtureMain, s.detach
	case clearFixtureSide:
	default:
		return bad
	}
	data, _ := json.Marshal(map[string]string{"session_id": session})
	if err := stream.Send(&herv1.OpenEvent{Kind: &herv1.OpenEvent_Opened{Opened: &herv1.Opened{
		ConnectionId: session + "-connection",
		Responses:    []*herv1.Response{{Result: data}},
	}}}); err != nil {
		return err
	}
	select {
	case <-retired:
		detail, _ := json.Marshal(map[string]string{"session_id": session, "reason": "closed"})
		return stream.Send(&herv1.OpenEvent{Kind: &herv1.OpenEvent_Notification{Notification: &herv1.Notification{
			Method: "session/detached", Params: detail,
		}}})
	case <-ctx.Done():
		return ctx.Err()
	}
}

func (s *androidMainClearSide) Call(ctx context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	var fields map[string]string
	bad := connect.NewError(connect.CodeFailedPrecondition, errors.New("unexpected main-clear fixture operation"))
	call := req.GetRequest()
	if req.GetConnectionId() != clearFixtureMain+"-connection" || json.Unmarshal(call.GetParams(), &fields) != nil ||
		fields["bot_id"] != clearFixtureBot || fields["session_id"] != clearFixtureMain {
		return nil, bad
	}
	result := func(payload map[string]any) (*herv1.CallResponse, error) {
		raw, err := json.Marshal(payload)
		if err != nil {
			return nil, err
		}
		return &herv1.CallResponse{Response: &herv1.Response{Result: raw}}, nil
	}
	s.mu.Lock()
	digest, retired, unverified := s.digest, s.cleared, s.unverified
	s.mu.Unlock()
	reply := map[string]any{"bot_id": clearFixtureBot, "session_id": clearFixtureMain, "digest": digest}
	switch call.GetMethod() {
	case herhost.MainClearPrepareMethod:
		s.reads.Add(1)
		if len(fields) != 2 || retired {
			return nil, bad
		}
		reply["message_count"] = 3
		return result(reply)
	case herhost.MainClearCommitMethod:
		s.writes.Add(1)
		if len(fields) != 3 || fields["digest"] != digest || retired {
			return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("private fixture review conflict"))
		}
		switch unverified {
		case "false":
			reply["cleared"] = false
			return result(reply)
		case "wrong-session":
			reply["cleared"], reply["session_id"] = true, clearFixtureSide
			return result(reply)
		}
		s.mu.Lock()
		s.cleared = true
		s.mu.Unlock()
		close(s.commitEntered)
		select {
		case <-s.continueCommit:
		case <-ctx.Done():
			return nil, ctx.Err()
		}
		close(s.detach)
		select {
		case closed := <-s.detachObserved:
			if !closed {
				return nil, bad
			}
		case <-ctx.Done():
			return nil, ctx.Err()
		}
		reply["cleared"] = true
		return result(reply)
	default:
		return nil, bad
	}
}

func TestAndroidHerMainClearRequiresScopedReviewAndSurvivesDetachTLS(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 20*time.Second)
	defer cancel()
	side := &androidMainClearSide{
		digest: strings.Repeat("a", 64), commitEntered: make(chan struct{}), continueCommit: make(chan struct{}),
		detach: make(chan struct{}), detachObserved: make(chan bool, 1),
	}
	d, joined := androidWebSearchRelay(t, ctx, side)
	o := d.owner()
	lease, pause := context.WithCancel(ctx)
	defer pause()
	open := func(route, session string) MobileHerReviewTarget {
		t.Helper()
		target := MobileHerReviewTarget{Owner: joined.Owner, Device: joined.Device, Machine: joined.Machine,
			Bot: clearFixtureBot, Session: session, Connection: session + "-connection"}
		setup := map[string]string{"bot_id": target.Bot}
		if route != "" {
			setup["conversation"] = route
		}
		params, _ := json.Marshal(setup)
		opened, ended := make(chan string, 1), make(chan error, 1)
		go func() {
			ended <- o.HerOpen(WithMobileHerHistory(lease), target.Machine, &herv1.OpenRequest{
				Setup: []*herv1.Request{{Method: "bots/open", Params: params}},
			}, func(event *herv1.OpenEvent) error {
				if stream := event.GetOpened(); stream != nil {
					opened <- stream.GetConnectionId()
				}
				if event.GetNotification().GetMethod() == "session/detached" {
					_, live := o.herHistory.Load(mobileHerConnection{target.Machine, target.Connection})
					side.detachObserved <- !live && lease.Err() == nil
				}
				return nil
			})
		}()
		select {
		case connection := <-opened:
			if connection != target.Connection {
				t.Fatalf("wrong fixture attachment: %q", connection)
			}
		case err := <-ended:
			t.Fatalf("could not open selected conversation: %v", err)
		case <-ctx.Done():
			t.Fatal(ctx.Err())
		}
		return target
	}
	main := open("", clearFixtureMain)
	named := open(clearFixtureSide, clearFixtureSide)
	reject := func(reason string, err error) {
		t.Helper()
		if connect.CodeOf(err) != connect.CodeFailedPrecondition {
			t.Fatalf("%s did not fail closed: %v", reason, err)
		}
	}
	for _, edit := range []func(*MobileHerReviewTarget){
		func(t *MobileHerReviewTarget) { t.Owner = identity.OwnerID([]byte("a different workspace")) },
		func(t *MobileHerReviewTarget) { t.Device = strings.Repeat("z", 52) },
		func(t *MobileHerReviewTarget) { t.Machine = identity.MachineID([]byte("a different host")) },
		func(t *MobileHerReviewTarget) { t.Bot = "different-bot" },
		func(t *MobileHerReviewTarget) { t.Session = named.Session },
		func(t *MobileHerReviewTarget) { t.Connection = named.Connection },
	} {
		wrong := main
		edit(&wrong)
		_, err := d.PrepareMobileHerMainClear(ctx, lease, wrong)
		reject("preparing a different scope", err)
	}
	_, err := d.PrepareMobileHerMainClear(ctx, lease, named)
	reject("preparing the attached side conversation", err)
	if side.reads.Load() != 0 {
		t.Fatal("an unchecked scope reached the paired host")
	}

	queue := func(id, session string) {
		t.Helper()
		if err := o.st.addHerWaiting(&localv1.HerWaiting{Id: id, MachineId: main.Machine, BotId: main.Bot,
			Conversation: session, Text: "Fixture waiting message"}); err != nil {
			t.Fatal(err)
		}
	}
	unqueue := func(id string) {
		t.Helper()
		if gone, err := o.st.deleteHerWaiting(main.Machine, id); !gone || err != nil {
			t.Fatalf("could not remove isolated waiting fixture: %v", err)
		}
	}
	queue("hw_side_main_clear_fixture", named.Session)
	for _, route := range []string{main.Session, ""} {
		queue("hw_block_main_clear_fixture", route)
		_, err = d.PrepareMobileHerMainClear(ctx, lease, main)
		reject("preparing with a waiting message in the old main", err)
		unqueue("hw_block_main_clear_fixture")
	}
	if side.reads.Load() != 0 {
		t.Fatal("a blocked outbox reached the guarded host review")
	}
	review := func() string {
		t.Helper()
		got, err := d.PrepareMobileHerMainClear(ctx, lease, main)
		if err != nil || got == nil || got.Bot != main.Bot || got.OldSession != main.Session ||
			got.MessageCount != 3 || !herhost.ValidMemoryClearToken(got.Token) ||
			got.Token == strings.Repeat("a", 64) || got.Token == strings.Repeat("b", 64) {
			t.Fatalf("did not receive the exact local clear review: %v", err)
		}
		return got.Token
	}
	token := review()
	queue("hw_alias_main_clear_fixture", "")
	_, err = d.CommitMobileHerMainClear(ctx, lease, main, token)
	reject("a main-alias message queued after review", err)
	unqueue("hw_alias_main_clear_fixture")
	obsolete, token := review(), review()
	_, err = d.CommitMobileHerMainClear(ctx, lease, main, obsolete)
	reject("a superseded review", err)
	otherLease, endOther := context.WithCancel(ctx)
	defer endOther()
	_, err = d.CommitMobileHerMainClear(ctx, otherLease, main, token)
	reject("a different foreground lease", err)
	activeProfile := d.current
	if _, err := d.AddProfile(); err != nil {
		t.Fatal(err)
	}
	_, err = d.CommitMobileHerMainClear(ctx, lease, main, token)
	reject("a different active profile", err)
	if err := d.SwitchProfile(activeProfile); err != nil {
		t.Fatal(err)
	}
	if side.writes.Load() != 0 {
		t.Fatal("a locally rejected review reached a mutation")
	}
	side.mu.Lock()
	side.digest = strings.Repeat("b", 64)
	side.mu.Unlock()
	_, err = d.CommitMobileHerMainClear(ctx, lease, main, token)
	reject("a stale host review", err)
	if strings.Contains(err.Error(), "private") {
		t.Fatal("raw host error leaked")
	}
	_, err = d.CommitMobileHerMainClear(ctx, lease, main, token)
	reject("a used stale review", err)

	for _, reply := range []string{"false", "wrong-session"} {
		token = review()
		side.mu.Lock()
		side.unverified = reply
		side.mu.Unlock()
		_, err = d.CommitMobileHerMainClear(ctx, lease, main, token)
		reject("an unverified clear receipt", err)
	}
	token = review()
	side.mu.Lock()
	side.unverified = ""
	side.mu.Unlock()
	confirmed := make(chan error, 1)
	go func() {
		got, err := d.CommitMobileHerMainClear(ctx, lease, main, token)
		if err == nil && (got == nil || got.Bot != main.Bot || got.OldSession != main.Session || !got.Cleared) {
			err = errors.New("a different clear receipt was returned")
		}
		confirmed <- err
	}()
	select {
	case <-side.commitEntered:
	case err := <-confirmed:
		t.Fatalf("the verified clear did not reach the signed host: %v", err)
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	_, err = d.CommitMobileHerMainClear(ctx, lease, main, token)
	reject("a duplicate during the authorized commit", err)
	close(side.continueCommit)
	select {
	case err := <-confirmed:
		if err != nil {
			t.Fatalf("the expected native detach discarded the verified receipt: %v", err)
		}
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	_, err = d.CommitMobileHerMainClear(ctx, lease, main, token)
	reject("a completed clear review", err)
	rows, err := o.st.herWaiting(main.Machine, main.Bot)
	_, namedStillAttached := o.herHistory.Load(mobileHerConnection{named.Machine, named.Connection})
	if err != nil || len(rows) != 1 || rows[0].GetId() != "hw_side_main_clear_fixture" ||
		!namedStillAttached || side.writes.Load() != 4 {
		t.Fatalf("the clear touched another conversation or reached the host more than once per review: %v", err)
	}
}
