package mobile

import (
	"bytes"
	"encoding/json"
	"log/slog"
	"testing"
	"time"

	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
)

// Exercise the exact JSON methods the Android queue viewer uses, with the
// owner's real offline outbox and cached session projection.
func TestAndroidQueueUsesOwnerOutbox(t *testing.T) {
	c, err := StartInProcess(t.TempDir(), slog.New(slog.DiscardHandler))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(c.o.Close)
	t.Cleanup(c.Pause)
	const svc = "/hermesh.session.v1.SessionService/"
	const machine = "m_android_offline"
	call := func(method string, body map[string]any, wantCode string, dst any) {
		t.Helper()
		data, err := json.Marshal(body)
		if err != nil {
			t.Fatal(err)
		}
		reply, code, message := c.InvokeUnaryJSON(svc+method, data, 10*time.Second)
		if code != wantCode {
			t.Fatalf("%s: got %s (%s), want %s", method, code, message, wantCode)
		}
		if dst != nil && len(reply) != 0 {
			if err := json.Unmarshal(reply, dst); err != nil {
				t.Fatal(err)
			}
		}
	}
	var start struct {
		Session struct {
			SessionID string `json:"sessionId"`
		} `json:"session"`
	}
	call("StartSession", map[string]any{
		"machineId": machine, "projectId": "demo", "title": "Android queue fixture",
		"initialPrompt": "initial visible message",
	}, "", &start)
	id := start.Session.SessionID
	if id == "" {
		t.Fatal("no session id in offline start")
	}
	payloads := []string{"Keep this proposal.", "Keep this note, too."}
	names := []string{"proposal.md", "note.txt"}
	refs := make([]map[string]any, 0, len(payloads))
	for i, content := range payloads {
		var upload sessionv1.UploadBlobResponse
		if err := androidTestJSONCall(c, svc+"UploadBlob", &sessionv1.UploadBlobRequest{
			MachineId: machine, Name: names[i], MimeType: "text/plain", Data: []byte(content),
		}, &upload); err != nil {
			t.Fatal(err)
		}
		ref := upload.GetAttachment()
		if ref.GetBlobSha256() == "" {
			t.Fatal("UploadBlob did not return a reference")
		}
		refs = append(refs, map[string]any{
			"blobSha256": ref.GetBlobSha256(), "name": ref.GetName(),
			"mimeType": ref.GetMimeType(), "sizeBytes": ref.GetSizeBytes(),
		})
	}
	for _, text := range []string{"first message", "second message", "last message"} {
		body := map[string]any{"sessionId": id, "text": text}
		if text == "last message" {
			body["attachments"] = refs[:1]
		} else if text == "first message" {
			body["attachments"] = refs[1:]
		}
		call("DispatchMessage", body, "", nil)
	}

	// Decode enum names and proto JSON fields with the protobuf helper.
	var get sessionv1.GetSessionResponse
	if err := androidTestJSONCall(c, svc+"GetSession",
		&sessionv1.GetSessionRequest{SessionId: id, MachineId: machine, Compact: true, ItemLimit: 80}, &get); err != nil {
		t.Fatal(err)
	}
	queue := make(map[string]string)
	for _, run := range get.GetProjection().GetRuns() {
		if run.GetPrompt() != "initial visible message" && run.GetStatus() == sessionv1.RunStatus_RUN_STATUS_QUEUED {
			queue[run.GetPrompt()] = run.GetRunId()
		}
	}
	if len(queue) != 3 || queue["first message"] == "" || queue["second message"] == "" ||
		queue["last message"] == "" || !get.GetFromCache() {
		t.Fatalf("expected three offline follow-ups: %v", get.GetProjection())
	}
	mutate := func(op, run, before, text, code string) {
		t.Helper()
		body := map[string]any{"machineId": machine, "sessionId": id, "operation": "QUEUE_OPERATION_" + op}
		if run != "" {
			body["runId"] = run
		}
		if before != "" {
			body["beforeRunId"] = before
		}
		if text != "" {
			body["text"] = text
		}
		call("ManageQueue", body, code, nil)
	}
	mutate("PROMOTE_TO_STEER", queue["first message"], "", "", "unavailable")
	mutate("EDIT", queue["first message"], "", "first message edited", "")
	mutate("REORDER", queue["last message"], queue["first message"], "", "")
	mutate("CANCEL", queue["second message"], "", "", "")

	var outbox struct {
		Entries []struct {
			Method  string
			Summary string
		}
	}
	call("ListOutbox", map[string]any{"machineId": machine}, "", &outbox)
	if len(outbox.Entries) != 3 || outbox.Entries[0].Method != "StartSession" ||
		outbox.Entries[1].Summary != "last message" || outbox.Entries[2].Summary != "first message edited" {
		t.Fatalf("outbox did not store edits, order, and withdrawal: %+v", outbox)
	}

	// Android's offline batch writes the combined text and references into the
	// first item, then withdraws the remainder only after checking the write.
	const combined = "last message\nfirst message edited"
	call("ManageQueue", map[string]any{
		"machineId": machine, "sessionId": id, "operation": "QUEUE_OPERATION_EDIT",
		"runId": queue["last message"], "text": combined, "attachments": refs,
	}, "", nil)
	checkCombined := func() {
		t.Helper()
		var view sessionv1.GetSessionResponse
		if err := androidTestJSONCall(c, svc+"GetSession", &sessionv1.GetSessionRequest{
			SessionId: id, MachineId: machine, Compact: true, ItemLimit: 80,
		}, &view); err != nil {
			t.Fatal(err)
		}
		for _, run := range view.GetProjection().GetRuns() {
			if run.GetRunId() != queue["last message"] {
				continue
			}
			if run.GetPrompt() != combined || len(run.GetAttachments()) != len(refs) {
				t.Fatalf("combined cached run lost its text or attachments: %v", run)
			}
			for i, ref := range run.GetAttachments() {
				if ref.GetBlobSha256() != refs[i]["blobSha256"] || ref.GetName() != refs[i]["name"] {
					t.Fatalf("combined references changed: %v", run.GetAttachments())
				}
			}
			return
		}
		t.Fatal("combined run is missing")
	}
	checkCombined()
	mutate("CANCEL", queue["first message"], "", "", "")
	checkCombined()
	call("ListOutbox", map[string]any{"machineId": machine}, "", &outbox)
	if len(outbox.Entries) != 2 || outbox.Entries[1].Summary != combined {
		t.Fatalf("the durable outbox did not retain the combined message: %+v", outbox)
	}
	for i, ref := range refs {
		var response sessionv1.DownloadBlobResponse
		if err := androidTestJSONCall(c, svc+"DownloadBlob", &sessionv1.DownloadBlobRequest{
			SessionId: id, MachineId: machine, BlobSha256: ref["blobSha256"].(string),
		}, &response); err != nil || !bytes.Equal(response.GetData(), []byte(payloads[i])) {
			t.Fatalf("combined attachment changed or cannot be opened: %v", err)
		}
	}
}
