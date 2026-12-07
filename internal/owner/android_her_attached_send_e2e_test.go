package owner

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"image"
	"image/color"
	"image/png"
	"io"
	"os"
	"path/filepath"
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

const (
	attachedBot        = "fixture-attachment-bot"
	attachedMain       = "fixture-main-before-rotation"
	attachedFile       = "fixture notes.txt"
	attachedRemoteFile = "/her/bots/" + attachedBot + "/files/uploads/" + attachedFile
)

type attachedPrompt struct {
	Session string `json:"session_id"`
	Op      struct {
		Type, ID string
		Input    []struct {
			Type, Text, Data string
			MIME             string `json:"mime_type"`
		}
	}
}

type androidHerAttachedSide struct {
	herv1connect.UnimplementedHerServiceHandler
	offline, wrongConversation atomic.Bool
	opens, uploadAttempts      atomic.Int32
	mu                         sync.Mutex
	uploaded                   [][]byte
	prompts                    []attachedPrompt
}

func (s *androidHerAttachedSide) Open(ctx context.Context, req *herv1.OpenRequest, stream *connect.ServerStream[herv1.OpenEvent]) error {
	setup := req.GetSetup()
	var p struct {
		Bot          string `json:"bot_id"`
		Conversation string
	}
	if len(setup) != 1 || setup[0].GetMethod() != "bots/open" ||
		json.Unmarshal(setup[0].GetParams(), &p) != nil || p.Bot != attachedBot {
		return connect.NewError(connect.CodeInvalidArgument, errors.New("unexpected attachment conversation open"))
	}
	call := s.opens.Add(1)
	session := p.Conversation
	if session == "" {
		session = attachedMain
		if call > 1 {
			session = "new-main-must-not-receive-attachments"
		}
	}
	if s.wrongConversation.Load() {
		session = "different-from-selected-conversation"
	}
	if err := stream.Send(&herv1.OpenEvent{Kind: &herv1.OpenEvent_Opened{Opened: &herv1.Opened{
		ConnectionId: "attached-" + session,
		Responses:    []*herv1.Response{{Result: []byte(fmt.Sprintf(`{"session_id":%q}`, session))}},
	}}}); err != nil {
		return err
	}
	<-ctx.Done()
	return ctx.Err()
}

func (s *androidHerAttachedSide) Upload(_ context.Context, stream *connect.ClientStream[herv1.UploadRequest]) (*herv1.UploadResponse, error) {
	s.uploadAttempts.Add(1)
	if s.offline.Load() {
		return nil, connect.NewError(connect.CodeUnavailable, errors.New("fixture tunnel is temporarily unavailable"))
	}
	bad := connect.NewError(connect.CodeInvalidArgument, errors.New("unexpected attachment upload"))
	if !stream.Receive() {
		return nil, bad
	}
	start := stream.Msg().GetStart()
	if start.GetBotId() != attachedBot || start.GetName() != attachedFile || start.GetSize() == 0 || start.GetSize() > 1<<20 {
		return nil, bad
	}
	var payload bytes.Buffer
	for stream.Receive() {
		if stream.Msg().GetStart() != nil || uint64(payload.Len()+len(stream.Msg().GetData())) > start.GetSize() {
			return nil, bad
		}
		payload.Write(stream.Msg().GetData())
	}
	if stream.Err() != nil || uint64(payload.Len()) != start.GetSize() {
		return nil, bad
	}
	s.mu.Lock()
	s.uploaded = append(s.uploaded, payload.Bytes())
	s.mu.Unlock()
	return &herv1.UploadResponse{Path: attachedRemoteFile}, nil
}

func (s *androidHerAttachedSide) Call(_ context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	var p attachedPrompt
	call := req.GetRequest()
	if call.GetMethod() != "session/op" || json.Unmarshal(call.GetParams(), &p) != nil || p.Op.Type != "prompt" ||
		req.GetConnectionId() != "attached-"+p.Session || p.Session != attachedMain {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("unexpected attachment prompt"))
	}
	s.mu.Lock()
	s.prompts = append(s.prompts, p)
	s.mu.Unlock()
	return &herv1.CallResponse{Response: &herv1.Response{Result: []byte(`{}`)}}, nil
}

func TestAndroidHerAttachedSendPersistsAndRetriesExactTLS(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 25*time.Second)
	defer cancel()
	side := &androidHerAttachedSide{}
	d, target := androidWebSearchRelay(t, ctx, side)
	o := d.owner()
	streamCtx, release := context.WithCancel(WithMobileHerHistory(ctx))
	defer release()
	opened, ended := make(chan string, 1), make(chan error, 1)
	go func() {
		ended <- o.HerOpen(streamCtx, target.Machine, &herv1.OpenRequest{Setup: []*herv1.Request{
			{Method: "bots/open", Params: []byte(fmt.Sprintf(`{"bot_id":%q,"history_limit":100}`, attachedBot))},
		}}, func(e *herv1.OpenEvent) error {
			if ok := e.GetOpened(); ok != nil {
				opened <- ok.GetConnectionId()
			}
			return nil
		})
	}()
	var connection string
	select {
	case connection = <-opened:
	case err := <-ended:
		t.Fatalf("could not open the signed machine's Her conversation: %v", err)
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}

	var pngBytes bytes.Buffer
	if err := png.Encode(&pngBytes, image.NewRGBA(image.Rect(0, 0, 2, 2))); err != nil {
		t.Fatal(err)
	}
	fileBytes := bytes.Repeat([]byte("Hermesh test: safe note for staged delivery.\n"), 2000)
	staging := t.TempDir()
	imageStage, fileStage := strings.Repeat("a", 32), strings.Repeat("b", 32)
	write := func(stage string, data []byte) {
		t.Helper()
		if err := os.WriteFile(filepath.Join(staging, stage), data, 0o600); err != nil {
			t.Fatal(err)
		}
	}
	write(imageStage, pngBytes.Bytes())
	write(fileStage, fileBytes)
	opens := 0
	open := func(spec MobileHerAttachment) (io.ReadCloser, error) {
		opens++
		return os.Open(filepath.Join(staging, spec.StageID))
	}
	send := MobileHerAttachedSend{
		MobileHerQuotedSend: MobileHerQuotedSend{
			MobileHerModelTarget: target, Bot: attachedBot, Connection: connection, Session: attachedMain,
			ID: "hw_attached_fixture", Text: "Review both attachments.",
		},
		Attachments: []MobileHerAttachment{
			{StageID: imageStage, Name: "fixture screenshot.png", Kind: "photo", Size: int64(pngBytes.Len()),
				SHA256: fmt.Sprintf("%x", sha256.Sum256(pngBytes.Bytes()))},
			{StageID: fileStage, Name: attachedFile, Kind: "file", Size: int64(len(fileBytes)),
				SHA256: fmt.Sprintf("%x", sha256.Sum256(fileBytes))},
		},
	}
	for _, wrong := range []func(*MobileHerAttachedSend){
		func(s *MobileHerAttachedSend) { s.Owner = identity.OwnerID([]byte("other workspace")) },
		func(s *MobileHerAttachedSend) { s.Device = strings.Repeat("z", 52) },
		func(s *MobileHerAttachedSend) { s.Machine = identity.MachineID([]byte("other machine")) },
		func(s *MobileHerAttachedSend) { s.Bot = "another-bot" },
		func(s *MobileHerAttachedSend) { s.Connection = "another-connection" },
		func(s *MobileHerAttachedSend) { s.Session = "another-session" },
	} {
		changed := send
		wrong(&changed)
		if _, err := d.SendMobileHerAttachments(ctx, changed, open); connect.CodeOf(err) != connect.CodeFailedPrecondition {
			t.Fatalf("unverified attachment destination was not rejected: %v", err)
		}
	}
	if opens != 0 || side.opens.Load() != 1 || side.uploadAttempts.Load() != 0 {
		t.Fatal("an unverified destination accessed stages or the remote machine")
	}
	changedBytes := bytes.Clone(fileBytes)
	changedBytes[0] ^= 1
	write(fileStage, changedBytes)
	if _, err := d.SendMobileHerAttachments(ctx, send, open); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("a changed attachment was not rejected: %v", err)
	}
	if rows, err := o.st.herWaiting(target.Machine, attachedBot); err != nil || len(rows) != 0 || side.uploadAttempts.Load() != 0 {
		t.Fatal("a failed integrity check created an outbox row or uploaded data")
	}
	write(fileStage, fileBytes)

	side.offline.Store(true)
	accepted, err := d.SendMobileHerAttachments(ctx, send, open)
	if err != nil || accepted.GetDelivered() || accepted.GetWaiting().GetId() != send.ID ||
		accepted.GetWaiting().GetConversation() != attachedMain {
		t.Fatalf("transport failure did not keep the exact attachment message: %v", err)
	}
	changed := send
	changed.Attachments = append([]MobileHerAttachment(nil), send.Attachments...)
	changed.Attachments[1].SHA256 = fmt.Sprintf("%x", sha256.Sum256(changedBytes))
	beforeOpen := opens
	if _, err := d.SendMobileHerAttachments(ctx, changed, open); connect.CodeOf(err) != connect.CodeFailedPrecondition || opens != beforeOpen {
		t.Fatalf("retry with different attachment contents accessed the stages or was not rejected: %v", err)
	}
	release()
	select {
	case <-ended:
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	for _, stage := range []string{imageStage, fileStage} {
		if err := os.Remove(filepath.Join(staging, stage)); err != nil {
			t.Fatal(err)
		}
	}
	reopened, err := openStore(filepath.Join(o.cfg.DataDir, "owner.db"))
	if err != nil {
		t.Fatal(err)
	}
	rows, err := reopened.herWaiting(target.Machine, attachedBot)
	reopened.db.Close()
	if err != nil || len(rows) != 1 || rows[0].GetId() != send.ID || rows[0].GetConversation() != attachedMain ||
		len(rows[0].GetLocalPaths()) != 2 {
		t.Fatal("both attachments and their destination did not survive reopening the outbox")
	}
	before := side.uploadAttempts.Load()
	side.offline.Store(false)
	side.wrongConversation.Store(true)
	if !o.flushWaiting(ctx) || side.uploadAttempts.Load() != before {
		t.Fatal("outbox uploaded data before validating the reopened conversation")
	}
	side.wrongConversation.Store(false)
	if o.flushWaiting(ctx) {
		t.Fatal("verified conversation recovery did not settle the waiting message")
	}
	if _, err := os.Stat(o.mobileHerWaitingFolder(rows[0])); !os.IsNotExist(err) {
		t.Fatal("a delivered attachment left its private waiting copies behind")
	}
	side.mu.Lock()
	defer side.mu.Unlock()
	if len(side.uploaded) != 1 || !bytes.Equal(side.uploaded[0], fileBytes) || len(side.prompts) != 1 {
		t.Fatal("the host did not receive one exact file and one prompt")
	}
	got := side.prompts[0]
	parts := got.Op.Input
	if got.Op.ID != send.ID || got.Session != attachedMain || len(parts) != 3 ||
		parts[0].Type != "text" || parts[0].Text != send.Text ||
		parts[1].Type != "image" || parts[1].MIME != "image/png" || parts[1].Data != base64.StdEncoding.EncodeToString(pngBytes.Bytes()) ||
		parts[2].Type != "text" || parts[2].Text != "Attached files:\n"+attachedRemoteFile {
		t.Fatal("replay changed the prompt identity, image bytes, or remote file reference")
	}
}

const inlinePhotoChat = "named-her-photo-fixture"
const inlinePhotoPrompt = "hw_inline_photo_roundtrip"

type androidHerInlinePhotoSide struct {
	herv1connect.UnimplementedHerServiceHandler
	publish               chan struct{}
	opens, reads, uploads atomic.Int32
	mu                    sync.Mutex
	message               string
}

func (s *androidHerInlinePhotoSide) Open(ctx context.Context, req *herv1.OpenRequest, stream *connect.ServerStream[herv1.OpenEvent]) error {
	var route struct {
		Bot          string `json:"bot_id"`
		Conversation string
		Limit        int `json:"history_limit"`
	}
	setup := req.GetSetup()
	bad := connect.NewError(connect.CodeInvalidArgument, errors.New("unexpected inline photo attachment"))
	if len(setup) != 1 || setup[0].GetMethod() != "bots/open" ||
		json.Unmarshal(setup[0].GetParams(), &route) != nil ||
		route.Bot != attachedBot || route.Conversation != inlinePhotoChat || route.Limit != 100 {
		return bad
	}
	opened := s.opens.Add(1)
	snapshot := herOpened(inlinePhotoChat, 0)
	if opened == 2 {
		// After reconnect the head contains newer work. Fetch the original through its history cursor.
		snapshot = herOpened(inlinePhotoChat, 2,
			`{"type":"message","message_id":"newer","message":{"role":"assistant","content":[{"type":"text","text":"Photos received."}]}}`)
	} else if opened != 1 {
		return bad
	}
	if err := stream.Send(&herv1.OpenEvent{Kind: &herv1.OpenEvent_Opened{Opened: &herv1.Opened{
		ConnectionId: fmt.Sprintf("inline-photo-%d", opened),
		Responses:    []*herv1.Response{{Result: []byte(snapshot)}},
	}}}); err != nil {
		return err
	}
	if opened == 1 {
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-s.publish:
		}
		s.mu.Lock()
		message := s.message
		s.mu.Unlock()
		if message == "" {
			return bad
		}
		if err := stream.Send(&herv1.OpenEvent{Kind: &herv1.OpenEvent_Notification{
			Notification: herMessageEvent(inlinePhotoChat, 1, message),
		}}); err != nil {
			return err
		}
	}
	<-ctx.Done()
	return ctx.Err()
}

func (s *androidHerInlinePhotoSide) Upload(context.Context, *connect.ClientStream[herv1.UploadRequest]) (*herv1.UploadResponse, error) {
	s.uploads.Add(1)
	return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("inline photos are part of the prompt"))
}

func (s *androidHerInlinePhotoSide) Call(_ context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	var p struct {
		Session string `json:"session_id"`
		Before  string
		Limit   int
		Op      struct {
			Type, ID string
			Input    json.RawMessage
		}
	}
	call := req.GetRequest()
	bad := connect.NewError(connect.CodeInvalidArgument, errors.New("unexpected inline photo call"))
	if json.Unmarshal(call.GetParams(), &p) != nil || p.Session != inlinePhotoChat {
		return nil, bad
	}
	response := func(data string) (*herv1.CallResponse, error) {
		return &herv1.CallResponse{Response: &herv1.Response{Result: []byte(data)}}, nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	switch call.GetMethod() {
	case "session/op":
		if req.GetConnectionId() != "inline-photo-1" || p.Op.Type != "prompt" || p.Op.ID != inlinePhotoPrompt ||
			len(p.Op.Input) == 0 || s.message != "" {
			return nil, bad
		}
		// Emit the captured wire input, never synthetic replacement photo blocks.
		s.message = fmt.Sprintf(`{"type":"message","message_id":%q,"message":{"role":"user","content":%s}}`, p.Op.ID, p.Op.Input)
		return response(`{}`)
	case "session/history":
		if req.GetConnectionId() != "inline-photo-2" || p.Before != "earlier" || p.Limit != 100 || s.message == "" {
			return nil, bad
		}
		s.reads.Add(1)
		return response(`{"items":[` + s.message + `]}`)
	default:
		return nil, bad
	}
}

func TestAndroidHerTwoInlinePhotosRoundTripTLS(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 25*time.Second)
	defer cancel()
	side := &androidHerInlinePhotoSide{publish: make(chan struct{})}
	device, target := androidWebSearchRelay(t, ctx, side)
	owner := device.owner()
	open := func() (func(), func() *herv1.OpenEvent) {
		stream, stop := context.WithCancel(WithMobileHerHistory(ctx))
		t.Cleanup(stop)
		events, ended := make(chan *herv1.OpenEvent, 2), make(chan error, 1)
		go func() {
			ended <- owner.HerOpen(stream, target.Machine, &herv1.OpenRequest{Setup: []*herv1.Request{{
				Method: "bots/open", Params: []byte(fmt.Sprintf(`{"bot_id":%q,"conversation":%q,"history_limit":100}`, attachedBot, inlinePhotoChat)),
			}}}, func(event *herv1.OpenEvent) error {
				events <- event
				return nil
			})
		}()
		return func() {
				stop()
				select {
				case <-ended:
				case <-ctx.Done():
					t.Fatal(ctx.Err())
				}
			}, func() *herv1.OpenEvent {
				select {
				case event := <-events:
					return event
				case failure := <-ended:
					t.Fatalf("the paired Her stream ended early: %v", failure)
				case <-ctx.Done():
					t.Fatal(ctx.Err())
				}
				return nil
			}
	}
	stop, event := open()
	conn := event().GetOpened().GetConnectionId()
	if conn != "inline-photo-1" {
		t.Fatalf("unexpected original Her connection: %q", conn)
	}

	const caption = "Compare the red and blue photos. 保留照片顺序。"
	staged, photos := make(map[string][]byte), make([][]byte, 0, 2)
	send := MobileHerAttachedSend{MobileHerQuotedSend: MobileHerQuotedSend{
		MobileHerModelTarget: target, Bot: attachedBot, Connection: conn, Session: inlinePhotoChat,
		Conversation: inlinePhotoChat, ID: inlinePhotoPrompt, Text: caption,
	}}
	for i, fill := range []color.RGBA{{R: 255, A: 255}, {B: 255, A: 255}} {
		picture := image.NewRGBA(image.Rect(0, 0, 2, 2))
		for y := range 2 {
			for x := range 2 {
				picture.SetRGBA(x, y, fill)
			}
		}
		var data bytes.Buffer
		if err := png.Encode(&data, picture); err != nil {
			t.Fatal(err)
		}
		id := fmt.Sprintf("%032x", i+1)
		photos = append(photos, data.Bytes())
		staged[id] = data.Bytes()
		send.Attachments = append(send.Attachments, MobileHerAttachment{
			StageID: id, Name: []string{"red.png", "blue.png"}[i], Kind: "photo", Size: int64(data.Len()),
			SHA256: fmt.Sprintf("%x", sha256.Sum256(data.Bytes())),
		})
	}
	stageReads := 0
	readStage := func(spec MobileHerAttachment) (io.ReadCloser, error) {
		stageReads++
		data, ok := staged[spec.StageID]
		if !ok {
			return nil, errors.New("unexpected photo stage")
		}
		return io.NopCloser(bytes.NewReader(data)), nil
	}
	wrongRoute := send
	wrongRoute.Conversation = ""
	if _, err := device.SendMobileHerAttachments(ctx, wrongRoute, readStage); connect.CodeOf(err) != connect.CodeFailedPrecondition ||
		stageReads != 0 {
		t.Fatalf("a main-route attempt used the named conversation's photo stages: %v", err)
	}
	reply, err := device.SendMobileHerAttachments(ctx, send, readStage)
	if err != nil || !reply.GetDelivered() || reply.GetWaiting() != nil || stageReads != 2 || side.uploads.Load() != 0 {
		t.Fatalf("the exact two-photo prompt was not delivered inline: %v", err)
	}
	assertPhotos := func(raw json.RawMessage, source string) {
		t.Helper()
		var message struct {
			Role    string
			Content []struct {
				Type, Text, Data string
				MIME             string `json:"mime_type"`
			}
		}
		if json.Unmarshal(raw, &message) != nil || message.Role != "user" || len(message.Content) != 3 ||
			message.Content[0].Type != "text" || message.Content[0].Text != caption {
			t.Fatalf("%s did not contain the ordinary owner prompt", source)
		}
		for i, want := range photos {
			part := message.Content[i+1]
			got, err := base64.StdEncoding.DecodeString(part.Data)
			if part.Type != "image" || part.MIME != "image/png" || err != nil || !bytes.Equal(got, want) {
				t.Fatalf("%s lost, reordered, or changed photo %d", source, i+1)
			}
		}
	}
	close(side.publish)
	notification := event().GetNotification()
	var completed struct {
		Session string `json:"session_id"`
		Event   struct {
			Type    string
			ID      string `json:"message_id"`
			Message json.RawMessage
			Mail    json.RawMessage
		}
	}
	if notification.GetMethod() != "session/event" || json.Unmarshal(notification.GetParams(), &completed) != nil ||
		completed.Session != inlinePhotoChat || completed.Event.Type != "message_completed" ||
		completed.Event.ID != inlinePhotoPrompt || len(completed.Event.Mail) != 0 {
		t.Fatal("the Her stream did not produce the exact ordinary owner completion")
	}
	assertPhotos(completed.Event.Message, "live completion")
	stop()

	stopAgain, reopened := open()
	defer stopAgain()
	opened := reopened().GetOpened()
	var seed struct {
		Session  string `json:"session_id"`
		Snapshot struct{ Transcript struct{ Before string } }
	}
	if opened.GetConnectionId() != "inline-photo-2" || len(opened.GetResponses()) != 1 ||
		json.Unmarshal(opened.GetResponses()[0].GetResult(), &seed) != nil || seed.Session != inlinePhotoChat ||
		seed.Snapshot.Transcript.Before == "" {
		t.Fatal("the named Her conversation did not reopen with a history cursor")
	}
	page, err := owner.HerCall(ctx, target.Machine, &herv1.CallRequest{
		ConnectionId: opened.GetConnectionId(), Request: &herv1.Request{Method: "session/history",
			Params: []byte(fmt.Sprintf(`{"session_id":%q,"before":%q,"limit":100}`, inlinePhotoChat, seed.Snapshot.Transcript.Before))},
	})
	var history struct {
		Items []struct {
			Type    string
			ID      string `json:"message_id"`
			Message json.RawMessage
			Mail    json.RawMessage
		}
	}
	if err != nil || page.GetResponse().GetError() != nil ||
		json.Unmarshal(page.GetResponse().GetResult(), &history) != nil || len(history.Items) != 1 ||
		history.Items[0].Type != "message" || history.Items[0].ID != inlinePhotoPrompt || len(history.Items[0].Mail) != 0 ||
		side.reads.Load() != 1 || side.uploads.Load() != 0 {
		t.Fatalf("reopened Her history did not return the same ordinary message: %v", err)
	}
	assertPhotos(history.Items[0].Message, "reopened history")
}
