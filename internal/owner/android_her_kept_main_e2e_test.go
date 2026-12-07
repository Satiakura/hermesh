package owner

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"image"
	"image/color"
	"image/png"
	"net/http"
	"strings"
	"testing"
	"time"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/her/v1/herv1connect"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	machinev1 "github.com/hermeshai/hermesh/gen/go/hermesh/machine/v1"
	"github.com/hermeshai/hermesh/pkg/identity"
)

type androidHerKeptMainSide struct {
	herv1connect.UnimplementedHerServiceHandler
	photo string
}

func (s androidHerKeptMainSide) Open(_ context.Context, req *herv1.OpenRequest, stream *connect.ServerStream[herv1.OpenEvent]) error {
	opened := &herv1.Opened{ConnectionId: "kept-main-fixture"}
	var notes []*herv1.Notification
	for _, step := range req.GetSetup() {
		var result string
		switch step.GetMethod() {
		case "bots/subscribe":
			result = `{"bots":[` + herBotJSON + `]}`
		case "bots/open":
			var p struct {
				Bot          string `json:"bot_id"`
				Conversation string `json:"conversation"`
				Resume       string `json:"session_id"`
			}
			if err := json.Unmarshal(step.GetParams(), &p); err != nil || p.Bot != "her" {
				return connect.NewError(connect.CodeInvalidArgument, fmt.Errorf("unexpected test open: %s", step.GetParams()))
			}
			switch {
			case p.Conversation == "named-conversation":
				result = herOpened(p.Conversation, 4, herUserMsg("named-snapshot", "only in the other conversation"))
				notes = append(notes, herMessageEvent(p.Conversation, 5, herUserMsg("named-event", "also only in the other conversation")))
			case p.Conversation == "" && p.Resume == "main-conversation":
				result = `{"session_id":"main-conversation","incremental":true,"resume_epoch":"test-epoch","last_seq":6,"events":[` +
					`{"seq":6,"type":"message_completed","message_id":"main-resumed","message":{"role":"user","content":[{"type":"text","text":"missed main event"}]}}]}`
			case p.Conversation == "" && p.Resume == "":
				result = `{"resume_epoch":"test-epoch",` + herOpened("main-conversation", 4, herUserMsg("main-snapshot", "main history"))[1:]
				item := s.photo
				if item == "" {
					item = herUserMsg("main-event", "message after main was opened")
				}
				notes = append(notes, herMessageEvent("main-conversation", 5, item))
			default:
				return connect.NewError(connect.CodeNotFound, fmt.Errorf("unexpected test conversation %s", p.Conversation))
			}
		default:
			return connect.NewError(connect.CodeInvalidArgument, fmt.Errorf("unexpected test method %s", step.GetMethod()))
		}
		opened.Responses = append(opened.Responses, &herv1.Response{Result: []byte(result)})
	}
	if err := stream.Send(&herv1.OpenEvent{Kind: &herv1.OpenEvent_Opened{Opened: opened}}); err != nil {
		return err
	}
	for _, n := range notes {
		if err := stream.Send(&herv1.OpenEvent{Kind: &herv1.OpenEvent_Notification{Notification: n}}); err != nil {
			return err
		}
	}
	return nil
}

const keptPhotoID = "hw_kept_photo"
const keptPhotoCaption = "Compare the two colored pixels."

func keptHerOwnerPhoto(t *testing.T) (string, []byte) {
	t.Helper()
	photo := image.NewRGBA(image.Rect(0, 0, 2, 1))
	photo.SetRGBA(0, 0, color.RGBA{R: 255, A: 255})
	photo.SetRGBA(1, 0, color.RGBA{B: 255, A: 255})
	var data bytes.Buffer
	if err := png.Encode(&data, photo); err != nil {
		t.Fatal(err)
	}
	return fmt.Sprintf(`{"type":"message","message_id":%q,"message":{"role":"user","content":[
		{"type":"text","text":%q},{"type":"image","mime_type":"image/png","data":%q}]}}`,
		keptPhotoID, keptPhotoCaption, base64.StdEncoding.EncodeToString(data.Bytes())), data.Bytes()
}

func assertKeptHerOwnerPhoto(t *testing.T, snapshot json.RawMessage, session string, want []byte) {
	t.Helper()
	var got struct {
		Session struct {
			ID string `json:"session_id"`
		}
		Transcript struct {
			Items []struct {
				Type    string
				ID      string `json:"message_id"`
				Message struct {
					Role    string
					Content []struct {
						Type, Text, Data string
						Mime             string `json:"mime_type"`
					}
				}
				Mail json.RawMessage
			}
		}
	}
	if err := json.Unmarshal(snapshot, &got); err != nil || got.Session.ID != session {
		t.Fatalf("offline photo snapshot has wrong conversation: %q (%v)", got.Session.ID, err)
	}
	for _, item := range got.Transcript.Items {
		if item.ID != keptPhotoID {
			continue
		}
		content := item.Message.Content
		if item.Type != "message" || item.Message.Role != "user" || len(item.Mail) != 0 ||
			len(content) != 2 || content[0].Type != "text" || content[0].Text != keptPhotoCaption ||
			content[1].Type != "image" || content[1].Mime != "image/png" {
			t.Fatal("offline snapshot did not preserve the ordinary owner photo message")
		}
		data, err := base64.StdEncoding.DecodeString(content[1].Data)
		if err != nil || !bytes.Equal(data, want) {
			t.Fatal("offline snapshot lost or changed the owner photo bytes")
		}
		return
	}
	t.Fatal("offline snapshot omitted the owner photo")
}

func TestAndroidHerKeptMainDisplayUsesExactOfflinePhotosTLS(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
	t.Cleanup(cancel)
	photo, raw := keptHerOwnerPhoto(t)
	d, paired := androidWebSearchRelay(t, ctx, androidHerKeptMainSide{photo: photo})
	target := MobileKeptHerMainTarget{Owner: paired.Owner, Device: paired.Device, Machine: paired.Machine}
	o := d.owner()
	follow := func(route *herv1.Request) {
		t.Helper()
		if err := o.HerOpen(ctx, paired.Machine, &herv1.OpenRequest{Setup: []*herv1.Request{herSubscribe, route}},
			func(*herv1.OpenEvent) error { return nil }); err != nil {
			t.Fatal(err)
		}
	}
	decline := func(d *Device, bad MobileKeptHerMainTarget, expected connect.Code) {
		t.Helper()
		if state, err := d.MobileReadKeptHerMainForDisplay(ctx, bad); state != nil || connect.CodeOf(err) != expected {
			t.Fatalf("kept main read for %+v: present=%t, want %v, got %v", bad, state != nil, expected, err)
		}
	}
	follow(&herv1.Request{Method: "bots/open", Params: []byte(`{"bot_id":"her","conversation":"named-conversation"}`)})
	decline(d, target, connect.CodeNotFound)
	// V9 could keep named conversation bytes without recording any route proof.
	legacy := []byte(`{"session":{"session_id":"named-conversation"},"transcript":{"items":[` + photo + `]}}`)
	if _, err := o.st.db.Exec(`INSERT INTO her_conversations(machine_id,snapshot) VALUES(?,?)`, target.Machine, legacy); err != nil {
		t.Fatal(err)
	}
	decline(d, target, connect.CodeNotFound)
	follow(herOpenBot("her"))
	check := func(d *Device, request MobileKeptHerMainTarget) {
		t.Helper()
		got, err := d.MobileReadKeptHerMainForDisplay(ctx, request)
		expected := target
		expected.Bot, expected.Session = "her", "main-conversation"
		if err != nil || got == nil || got.MobileKeptHerMainTarget != expected {
			t.Fatalf("main photo scope not returned: present=%t (%v)", got != nil, err)
		}
		assertKeptHerOwnerPhoto(t, got.Snapshot, expected.Session, raw)
	}
	// The real stream has ended. Now close the process state, restore its
	// current profile from disk, and prevent any fresh relay or Her transport.
	check(d, target)
	cfg := d.cfg
	gate := &offlineAttachmentRelay{}
	gate.disconnected.Store(true)
	cfg.HTTPClient = &http.Client{Transport: gate}
	if peer := o.liveClient(); peer != nil {
		_ = peer.Close()
	}
	d.Close()
	cold, err := Open(cfg)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(cold.Close)
	check(cold, target)
	known := target
	known.Bot, known.Session = "her", "main-conversation"
	check(cold, known)
	for _, tc := range []struct {
		change func(*MobileKeptHerMainTarget)
		code   connect.Code
	}{
		{func(q *MobileKeptHerMainTarget) { q.Owner = identity.OwnerID([]byte("another owner")) }, connect.CodeFailedPrecondition},
		{func(q *MobileKeptHerMainTarget) { q.Device = strings.Repeat("z", 52) }, connect.CodeFailedPrecondition},
		{func(q *MobileKeptHerMainTarget) { q.Machine = identity.MachineID([]byte("another machine")) }, connect.CodeNotFound},
		{func(q *MobileKeptHerMainTarget) { q.Bot = "other-her" }, connect.CodeFailedPrecondition},
		{func(q *MobileKeptHerMainTarget) { q.Session = "named-conversation" }, connect.CodeFailedPrecondition},
	} {
		bad := known
		tc.change(&bad)
		decline(cold, bad, tc.code)
	}
	cold.owner().keepHer(target.Machine, &machinev1.HerStatus{Enabled: true})
	cold.owner().keepHer(target.Machine, &machinev1.HerStatus{Enabled: false})
	decline(cold, known, connect.CodeNotFound)
	if gate.attempts.Load() != 0 {
		t.Fatal("offline display tried to reach the network")
	}
}

func TestAndroidHerKeptMainIgnoresNamedConversationsTLS(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
	t.Cleanup(cancel)
	d, target := androidWebSearchRelay(t, ctx, androidHerKeptMainSide{})
	o := d.owner()
	follow := func(req ...*herv1.Request) string {
		t.Helper()
		var raw strings.Builder
		err := o.HerOpen(ctx, target.Machine, &herv1.OpenRequest{Setup: req}, func(ev *herv1.OpenEvent) error {
			for _, r := range ev.GetOpened().GetResponses() {
				raw.Write(r.GetResult())
			}
			raw.Write(ev.GetNotification().GetParams())
			return nil
		})
		if err != nil {
			t.Fatal(err)
		}
		return raw.String()
	}
	snapshot := func() string {
		t.Helper()
		res, err := (&localService{d: d}).GetHerConversation(ctx, &localv1.GetHerConversationRequest{MachineId: target.Machine})
		if err != nil || decodeKeptHerBot(res.GetBot()).ID != "her" {
			t.Fatalf("cold main RPC: %v, %v", res, err)
		}
		return string(res.GetSnapshot())
	}
	follow(herSubscribe)
	// A pre-upgrade row had no proof whether its content was main or named.
	if _, err := o.st.db.Exec(`INSERT INTO her_conversations(machine_id,snapshot) VALUES(?,?)`,
		target.Machine, []byte(`{"session":{"session_id":"named-conversation"},"transcript":{"items":[`+
			herUserMsg("old-poisoned-row", "legacy named history")+`]}}`)); err != nil {
		t.Fatal(err)
	}
	if kept := snapshot(); kept != "" {
		t.Fatalf("legacy unscoped history still returned as main: %s", kept)
	}
	main := herOpenBot("her")
	named := &herv1.Request{Method: "bots/open", Params: []byte(`{"bot_id":"her","conversation":"named-conversation"}`)}
	for _, w := range []*localv1.HerWaiting{
		{Id: "named-event", BotId: "her", Conversation: "named-conversation"},
		{Id: "main-unrelated", BotId: "her"},
	} {
		w.MachineId = target.Machine
		if err := o.st.addHerWaiting(w); err != nil {
			t.Fatal(err)
		}
	}
	// Neither an exact named snapshot nor its live events can establish main.
	if events := follow(named); !strings.Contains(events, "named-snapshot") || !strings.Contains(events, "named-event") {
		t.Fatalf("the direct named stream failed: %s", events)
	}
	if kept := snapshot(); kept != "" {
		t.Fatalf("a named stream established main history: %s", kept)
	}
	waiting, err := o.st.herWaiting(target.Machine, "her")
	if err != nil || len(waiting) != 1 || waiting[0].GetId() != "main-unrelated" {
		t.Fatalf("named waiting receipt was not isolated: %v (%v)", waiting, err)
	}
	follow(main)
	kept := snapshot()
	if !strings.Contains(kept, `"session_id":"main-conversation"`) || !strings.Contains(kept, "main-snapshot") ||
		!strings.Contains(kept, "main-event") {
		t.Fatalf("verified main snapshot and event are missing: %s", kept)
	}
	follow(named)
	if got := snapshot(); got != kept {
		t.Fatalf("the independent named stream replaced the established main snapshot: %s", got)
	}
	resume := &herv1.Request{Method: "bots/open", Params: []byte(
		`{"bot_id":"her","session_id":"main-conversation","resume_epoch":"test-epoch","after_seq":5}`)}
	follow(resume)
	if got := snapshot(); !strings.Contains(got, "main-resumed") || strings.Contains(got, "named") {
		t.Fatalf("incremental main used a different baseline: %s", got)
	}
}
