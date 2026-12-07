package mobile

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
	"unicode/utf8"

	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"

	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/pkg/identity"
)

// Exercise the exact Android JSON alias against a signed remote Git worktree,
// including the byte boundary Android keeps for its raw patch viewer.
func verifyAndroidWorkspaceChangesScoped(t *testing.T, core *Core, session *sessionv1.Session, worktree string) {
	t.Helper()
	const method = "/hermesh.session.v1.SessionService/GetDiffScoped"
	const textPath, binaryPath = "android-staged-review.md", "android-staged-review.bin"
	const textLine = "界界界 fixture text for UTF-8 patch paging\n"
	for name, data := range map[string][]byte{
		textPath:   []byte(strings.Repeat(textLine, 12_000)),
		binaryPath: {0, 1, 0, 2},
	} {
		path := filepath.Join(worktree, name)
		if err := os.WriteFile(path, data, 0o600); err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() {
			if err := os.Remove(path); err != nil {
				t.Error(err)
			}
		})
	}
	var status localv1.GetStatusResponse
	if err := androidTestJSONCall(core, "GetStatus", &localv1.GetStatusRequest{}, &status); err != nil {
		t.Fatal(err)
	}
	ownerID, deviceID := status.GetOwnerId(), status.GetDeviceKeyId()
	target := &sessionv1.GetDiffRequest{MachineId: session.GetMachineId(), SessionId: session.GetSessionId()}
	read := func(owner, device string, request *sessionv1.GetDiffRequest, want string) *sessionv1.GetDiffResponse {
		t.Helper()
		req, err := protojson.Marshal(request)
		if err != nil {
			t.Fatal(err)
		}
		body, err := json.Marshal(map[string]any{"ownerId": owner, "deviceKeyId": device, "request": json.RawMessage(req)})
		if err != nil {
			t.Fatal(err)
		}
		wire, code, msg := core.InvokeUnaryJSON(method, body, 20*time.Second)
		if code != want {
			t.Fatalf("scoped changes: got %q (%s), want %q", code, msg, want)
		}
		if want != "" {
			if len(wire) != 0 {
				t.Fatal("refused call returned workspace contents")
			}
			return nil
		}
		var reply sessionv1.GetDiffResponse
		if err := protojson.Unmarshal(wire, &reply); err != nil {
			t.Fatal(err)
		}
		return &reply
	}
	read(identity.OwnerID([]byte("other diff account")), deviceID, target, "failed_precondition")
	read(ownerID, identity.Fingerprint([]byte("other diff device")), target, "failed_precondition")
	wrong := proto.CloneOf(target)
	wrong.MachineId = identity.MachineID([]byte("other diff machine"))
	read(ownerID, deviceID, wrong, "failed_precondition")
	history := proto.CloneOf(target)
	history.Turn = 1
	read(ownerID, deviceID, history, "invalid_argument")

	first := read(ownerID, deviceID, target, "")
	files := make(map[string]*sessionv1.CheckpointFile)
	for _, file := range first.GetFiles() {
		files[file.GetPath()] = file
	}
	if first.GetStat().GetFilesChanged() != 2 || len(files) != 2 ||
		files[textPath].GetStatus() != "A" || files[textPath].GetAdditions() != 12_000 ||
		files[textPath].GetDeletions() != 0 || files[binaryPath].GetStatus() != "A" ||
		files[binaryPath].GetAdditions() != 0 || files[binaryPath].GetDeletions() != 0 ||
		!strings.Contains(first.GetDiff(), "Binary files ") || !strings.Contains(first.GetDiff(), "+"+textLine) ||
		!first.GetTruncated() || !utf8.ValidString(first.GetDiff()) ||
		first.GetNextOffset() != uint64(len(first.GetDiff())) ||
		first.GetNextOffset() <= uint64(utf8.RuneCountInString(first.GetDiff())) {
		t.Fatalf("expected exact typed text/binary paths and a UTF-8-safe first byte page; stat=%v files=%v page=%d next=%d",
			first.GetStat(), first.GetFiles(), len(first.GetDiff()), first.GetNextOffset())
	}
	next := proto.CloneOf(target)
	next.Offset = first.GetNextOffset()
	second := read(ownerID, deviceID, next, "")
	third := ""
	if second.GetTruncated() {
		if second.GetNextOffset() != next.GetOffset()+uint64(len(second.GetDiff())) {
			t.Fatal("next raw page did not advance by its actual encoded byte count")
		}
		next.Offset = second.GetNextOffset()
		last := read(ownerID, deviceID, next, "")
		if last.GetTruncated() || !utf8.ValidString(last.GetDiff()) {
			t.Fatal("expected one final UTF-8 raw patch page")
		}
		third = last.GetDiff()
	}
	// This isolated fixture made no edits between requests. In a real live
	// workspace later pages are deliberately treated as separate raw views.
	full := first.GetDiff() + second.GetDiff() + third
	if !utf8.ValidString(second.GetDiff()) || second.GetDiff() == "" ||
		strings.Count(full, "+"+textLine) != 12_000 || !strings.HasSuffix(full, "+"+textLine) {
		t.Fatal("the host's absolute byte offset skipped or repeated UTF-8 text")
	}
}
