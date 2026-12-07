package owner

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"image"
	"image/color"
	"image/png"
	"io"
	"net"
	"net/http"
	"os"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/her/v1/herv1connect"
	"github.com/hermeshai/hermesh/pkg/identity"
	"github.com/hermeshai/hermesh/pkg/transport"
)

type androidHerDeliverySide struct {
	herv1connect.UnimplementedHerServiceHandler
	file      AndroidHerDelivery
	data      []byte
	readCount atomic.Int32
	mode      atomic.Int32
}

func (s *androidHerDeliverySide) Call(_ context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	var params struct {
		Bot    string `json:"bot_id"`
		Query  string
		Before uint64
	}
	if req.GetRequest().GetMethod() != "deliveries/list" ||
		json.Unmarshal(req.Request.Params, &params) != nil || params.Bot != s.file.Bot || params.Query != s.file.Name {
		return nil, connect.NewError(connect.CodeInvalidArgument, nil)
	}
	// Prove an exact older send, not just the first page or latest version.
	if params.Before == 0 {
		return &herv1.CallResponse{Response: &herv1.Response{Result: []byte(`{"files":[],"next":40}`)}}, nil
	}
	result, _ := json.Marshal(map[string]any{"files": []map[string]any{{
		"name": s.file.Name, "versions": []map[string]any{{"session_id": s.file.Session, "call_id": s.file.Call,
			"snapshot": s.file.Snapshot, "size": s.file.Size, "sha256": s.file.SHA256}},
	}}})
	return &herv1.CallResponse{Response: &herv1.Response{Result: result}}, nil
}

func (s *androidHerDeliverySide) Download(_ context.Context, req *herv1.DownloadRequest, stream *connect.ServerStream[herv1.DownloadResponse]) error {
	if req.BotId != s.file.Bot || req.Path != s.file.Snapshot {
		return connect.NewError(connect.CodePermissionDenied, nil)
	}
	s.readCount.Add(1)
	start := &herv1.DownloadStart{Name: s.file.Name, Size: s.file.Size}
	if s.mode.Load() == 3 {
		start.Size++
	}
	if err := stream.Send(&herv1.DownloadResponse{Part: &herv1.DownloadResponse_Start{Start: start}}); err != nil {
		return err
	}
	if s.data != nil {
		part := bytes.Clone(s.data)
		if s.mode.Load() == 1 {
			part[len(part)-1]++
		}
		return stream.Send(&herv1.DownloadResponse{Part: &herv1.DownloadResponse_Data{Data: part}})
	}
	left := s.file.Size
	block := bytes.Repeat([]byte{0xa5}, 64<<10)
	switch s.mode.Load() {
	case 1:
		block[0]++
	case 2:
		left--
	}
	for left > 0 {
		n := min(left, uint64(len(block)))
		if err := stream.Send(&herv1.DownloadResponse{Part: &herv1.DownloadResponse_Data{Data: block[:n]}}); err != nil {
			return err
		}
		left -= n
	}
	return nil
}

type androidHerDeliveryImages struct {
	herv1connect.UnimplementedHerServiceHandler
	files map[string]*androidHerDeliverySide
}

func (s *androidHerDeliveryImages) Call(ctx context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	var params struct{ Query string }
	if json.Unmarshal(req.GetRequest().GetParams(), &params) == nil && s.files[params.Query] != nil {
		return s.files[params.Query].Call(ctx, req)
	}
	return nil, connect.NewError(connect.CodeNotFound, nil)
}

func (s *androidHerDeliveryImages) Download(ctx context.Context, req *herv1.DownloadRequest,
	stream *connect.ServerStream[herv1.DownloadResponse]) error {
	for _, item := range s.files {
		if item.file.Snapshot == req.GetPath() {
			return item.Download(ctx, req, stream)
		}
	}
	return connect.NewError(connect.CodeNotFound, nil)
}

func TestAndroidHerDeliveryInlineReadsOnlyTheAttachedMessageImages(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
	defer cancel()
	d, err := Open(Config{DataDir: t.TempDir(), NoLocalMachine: true})
	if err != nil {
		t.Fatal(err)
	}
	defer d.Close()
	key, err := identity.GenerateKey()
	if err != nil {
		t.Fatal(err)
	}
	o := d.owner()
	o.ownerID, o.rootPub = identity.OwnerID(identity.MarshalPublicKey(key.Public())), key.Public()
	machine := identity.MachineID([]byte("Her image fixture"))
	const bot, session, call, connection = "her", "her-session", "reply-call", "mobile-connection"
	side := &androidHerDeliveryImages{files: make(map[string]*androidHerDeliverySide)}
	add := func(name string, data []byte) {
		sum := sha256.Sum256(data)
		hash := hex.EncodeToString(sum[:])
		side.files[name] = &androidHerDeliverySide{data: data, file: AndroidHerDelivery{
			Owner: o.ownerID, Machine: machine, Bot: bot, Session: session, Call: call,
			Name: name, SHA256: hash, Size: uint64(len(data)), Snapshot: "/home/test/bots/her/sent/" + hash + "/" + name,
		}}
	}
	for i, name := range []string{"first.png", "second.png"} {
		pixels := image.NewRGBA(image.Rect(0, 0, 1, 1))
		pixels.SetRGBA(0, 0, color.RGBA{R: uint8(64 + i*100), G: 32, B: 200, A: 255})
		var pngFile bytes.Buffer
		if err := png.Encode(&pngFile, pixels); err != nil {
			t.Fatal(err)
		}
		add(name, pngFile.Bytes())
	}
	add("masked.png", []byte("a non-image with a matching file hash"))
	mux := http.NewServeMux()
	mux.Handle(herv1connect.NewHerServiceHandler(side))
	a, b := net.Pipe()
	go transport.ServeH2(ctx, a, mux)
	h2, err := transport.NewH2Client(b)
	if err != nil {
		t.Fatal(err)
	}
	defer h2.Close()
	h := herRemote{her: herv1connect.NewHerServiceClient(h2, "https://her-machine", transport.ClientNoCompression)}
	scope := o.trackMobileHerHistory(ctx, h, machine,
		[]*herv1.Request{{Method: "bots/open", Params: []byte(`{"bot_id":"her"}`)}},
		&herv1.Opened{ConnectionId: connection, Responses: []*herv1.Response{{Result: []byte(`{"session_id":"her-session"}`)}}})
	if scope == nil {
		t.Fatal("could not bind the authenticated Her connection")
	}
	defer o.closeMobileHerHistory(scope)
	target := MobileHerDeliveryImageTarget{Device: identity.KeyID(key.Public()), Connection: connection}
	for _, name := range []string{"second.png", "first.png"} {
		item := side.files[name]
		target.AndroidHerDelivery = item.file
		if got, err := d.ReadMobileHerDeliveryImage(ctx, ctx, target); err != nil || !bytes.Equal(got, item.data) {
			t.Fatalf("verified sibling %s: bytes=%d err=%v", name, len(got), err)
		}
	}
	for label, change := range map[string]func(*MobileHerDeliveryImageTarget){
		"device":     func(r *MobileHerDeliveryImageTarget) { r.Device = strings.Repeat("z", 52) },
		"connection": func(r *MobileHerDeliveryImageTarget) { r.Connection = "other-link" },
		"session":    func(r *MobileHerDeliveryImageTarget) { r.Session = "other-session" },
		"call":       func(r *MobileHerDeliveryImageTarget) { r.Call = "other-call" },
		"size":       func(r *MobileHerDeliveryImageTarget) { r.Size = androidHerImageReadLimit + 1 },
	} {
		req := target
		change(&req)
		if got, err := d.ReadMobileHerDeliveryImage(ctx, ctx, req); len(got) != 0 || err == nil {
			t.Fatalf("wrong %s published bytes", label)
		}
	}
	if side.files["first.png"].readCount.Load() != 1 {
		t.Fatal("a mismatched reference reached the download")
	}
	side.files["first.png"].mode.Store(1)
	if got, err := d.ReadMobileHerDeliveryImage(ctx, ctx, target); len(got) != 0 || err == nil {
		t.Fatal("a corrupted image was published")
	}
	target.AndroidHerDelivery = side.files["masked.png"].file
	if got, err := d.ReadMobileHerDeliveryImage(ctx, ctx, target); len(got) != 0 || err == nil {
		t.Fatal("a file with a misleading image extension was published")
	}
	o.closeMobileHerHistory(scope)
	target.AndroidHerDelivery = side.files["second.png"].file
	if got, err := d.ReadMobileHerDeliveryImage(ctx, ctx, target); len(got) != 0 || err == nil {
		t.Fatal("a detached session read an inline image")
	}
}

func TestAndroidHerDeliveryStreamsOnlyTheRecordedVersion(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 20*time.Second)
	defer cancel()
	d, err := Open(Config{DataDir: t.TempDir(), NoLocalMachine: true})
	if err != nil {
		t.Fatal(err)
	}
	defer d.Close()
	key, err := identity.GenerateKey()
	if err != nil {
		t.Fatal(err)
	}
	o := d.owner()
	o.ownerID, o.rootPub = identity.OwnerID(identity.MarshalPublicKey(key.Public())), key.Public()
	const size = 9<<20 + 3
	hash := sha256.New()
	chunk := bytes.Repeat([]byte{0xa5}, 64<<10)
	for remaining := size; remaining > 0; {
		n := min(remaining, len(chunk))
		hash.Write(chunk[:n])
		remaining -= n
	}
	hashStr := hex.EncodeToString(hash.Sum(nil))
	file := AndroidHerDelivery{Owner: o.ownerID, Machine: identity.MachineID([]byte("delivery fixture")),
		Bot: "her", Session: "her-session", Call: "assistant-call", Name: "archive.bin", SHA256: hashStr,
		Size: size, Snapshot: "/users/example/.her/bots/her/sent/" + hashStr + "/archive.bin"}
	side := &androidHerDeliverySide{file: file}
	mux := http.NewServeMux()
	mux.Handle(herv1connect.NewHerServiceHandler(side))
	a, b := net.Pipe()
	go transport.ServeH2(ctx, a, mux)
	h2, err := transport.NewH2Client(b)
	if err != nil {
		t.Fatal(err)
	}
	defer h2.Close()
	o.herReach = func(_ context.Context, machineID string) (herMachine, error) {
		if machineID != file.Machine {
			return nil, connect.NewError(connect.CodeNotFound, nil)
		}
		return herRemote{her: herv1connect.NewHerServiceClient(h2, "https://her-machine", transport.ClientNoCompression)}, nil
	}
	for label, change := range map[string]func(*AndroidHerDelivery){
		"wrong owner":   func(r *AndroidHerDelivery) { r.Owner = identity.OwnerID([]byte("another workspace")) },
		"wrong machine": func(r *AndroidHerDelivery) { r.Machine = identity.MachineID([]byte("another machine")) },
		"wrong session": func(r *AndroidHerDelivery) { r.Session = "other-session" },
		"wrong send":    func(r *AndroidHerDelivery) { r.Call = "other-call" },
		"wrong size":    func(r *AndroidHerDelivery) { r.Size-- },
		"original file": func(r *AndroidHerDelivery) { r.Snapshot = "/users/example/.her/bots/her/files/archive.bin" },
	} {
		req := file
		change(&req)
		if err := d.DownloadAndroidHerDelivery(ctx, req, io.Discard); err == nil {
			t.Fatalf("%s started a file", label)
		}
	}
	if side.readCount.Load() != 0 {
		t.Fatal("an unverified reference reached the file stream")
	}
	dst, err := os.CreateTemp(t.TempDir(), "verified-")
	if err != nil {
		t.Fatal(err)
	}
	defer dst.Close()
	if err := d.DownloadAndroidHerDelivery(ctx, file, dst); err != nil {
		t.Fatal(err)
	}
	if _, err := dst.Seek(0, io.SeekStart); err != nil {
		t.Fatal(err)
	}
	gotHash := sha256.New()
	if n, err := io.Copy(gotHash, dst); err != nil || n != size || !bytes.Equal(gotHash.Sum(nil), hash.Sum(nil)) {
		t.Fatalf("staged bytes did not match the original: bytes=%d err=%v", n, err)
	}
	for mode, label := range []string{"wrong digest", "short transfer", "wrong header size"} {
		side.mode.Store(int32(mode + 1))
		if err := d.DownloadAndroidHerDelivery(ctx, file, io.Discard); err == nil {
			t.Fatalf("%s passed verification", label)
		}
	}
}
