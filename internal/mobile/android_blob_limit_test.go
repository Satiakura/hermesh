package mobile

import (
	"bytes"
	"log/slog"
	"testing"
	"time"

	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/session/v1/sessionv1connect"
	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"
)

func TestAndroidJSONDownloadBlobLimit(t *testing.T) {
	core, err := StartInProcess(t.TempDir(), slog.New(slog.DiscardHandler))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(core.o.Close)
	t.Cleanup(core.Pause)

	// The platform limit applies only after the actual owner has accepted the blob.
	large := bytes.Repeat([]byte{'x'}, (8<<20)+1)
	upload, err := proto.Marshal(&sessionv1.UploadBlobRequest{
		Name: "fixture.bin", MimeType: "application/octet-stream", Data: large,
	})
	if err != nil {
		t.Fatal(err)
	}
	received, code, message := core.InvokeUnary(sessionv1connect.SessionServiceUploadBlobProcedure, upload, 10*time.Second)
	var stored sessionv1.UploadBlobResponse
	if err := proto.Unmarshal(received, &stored); code != "" || err != nil || stored.GetAttachment() == nil {
		t.Fatalf("UploadBlob: %s %s, decode=%v", code, message, err)
	}
	req := &sessionv1.DownloadBlobRequest{BlobSha256: stored.GetAttachment().GetBlobSha256()}
	jsonReq, err := protojson.Marshal(req)
	if err != nil {
		t.Fatal(err)
	}
	if data, code, message := core.InvokeUnaryJSON(sessionv1connect.SessionServiceDownloadBlobProcedure,
		jsonReq, 10*time.Second); code != "resource_exhausted" || data != nil {
		t.Fatalf("large Android blob: got %d bytes, %s %s", len(data), code, message)
	}
	binReq, err := proto.Marshal(req)
	if err != nil {
		t.Fatal(err)
	}
	received, code, message = core.InvokeUnary(sessionv1connect.SessionServiceDownloadBlobProcedure, binReq, 10*time.Second)
	var download sessionv1.DownloadBlobResponse
	if err := proto.Unmarshal(received, &download); code != "" || err != nil || !bytes.Equal(download.GetData(), large) {
		t.Fatalf("large binary blob: got %d bytes, %s %s, decode=%v", len(download.GetData()), code, message, err)
	}
}
