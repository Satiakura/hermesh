package mobile

import (
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"

	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
)

// Exercises the Android JSON boundary, paired TLS relay, and actual Git
// worktrees before the checkpoint scenario rewinds its two completed turns.
func verifyAndroidForkFromMessage(t *testing.T, core *Core, machine string, source *sessionv1.SessionProjection, path, laterFile string) {
	t.Helper()
	const svc = "/hermesh.session.v1.SessionService/"
	var profile localv1.GetStatusResponse
	if err := androidTestJSONCall(core, "GetStatus", &localv1.GetStatusRequest{}, &profile); err != nil {
		t.Fatal(err)
	}
	var first, selected *sessionv1.TurnItem
	for _, row := range source.GetItems() {
		if row.GetKind() != sessionv1.TurnItemKind_TURN_ITEM_KIND_USER_MESSAGE {
			continue
		}
		switch row.GetText() {
		case "say before checkpoint":
			first = row
		case "say after checkpoint":
			selected = row
		}
	}
	if first == nil || selected == nil {
		t.Fatal("missing the two owner user messages")
	}
	type receipt struct {
		Session json.RawMessage
		Source  string `json:"sourceItemId"`
		Before  uint32 `json:"beforeRunOrdinal"`
		Draft   string `json:"draftText"`
	}
	invoke := func(owner, device string, request map[string]any, want string) (receipt, *sessionv1.Session) {
		t.Helper()
		wire, err := json.Marshal(map[string]any{"ownerId": owner, "deviceKeyId": device, "request": request})
		if err != nil {
			t.Fatal(err)
		}
		data, code, message := core.InvokeUnaryJSON("AndroidForkFromMessage", wire, 18*time.Second)
		if code != want {
			t.Fatalf("fork: got %s (%s), want %s", code, message, want)
		}
		var result receipt
		session := &sessionv1.Session{}
		if want == "" {
			if err := json.Unmarshal(data, &result); err != nil {
				t.Fatal(err)
			}
			if err := protojson.Unmarshal(result.Session, session); err != nil {
				t.Fatal(err)
			}
		}
		return result, session
	}
	id := source.GetSession().GetSessionId()
	request := map[string]any{"machineId": machine, "sessionId": id, "itemId": selected.GetItemId(),
		"runId": selected.GetRunId(), "itemSeq": selected.GetSeq(), "commandId": "android-fork-second-message"}
	owner, device := profile.GetOwnerId(), profile.GetDeviceKeyId()
	invoke("other-owner", device, request, "failed_precondition")
	invoke(owner, "other-device", request, "failed_precondition")
	request["machineId"] = "m_aaaaaaaaaaaaaaaaaaaaaaaa"
	invoke(owner, device, request, "not_found")
	request["machineId"] = machine
	request["itemSeq"] = first.GetSeq()
	invoke(owner, device, request, "failed_precondition")
	request["itemSeq"] = selected.GetSeq()
	request["workspace"] = map[string]string{"mode": "WORKSPACE_IN_PLACE"}
	invoke(owner, device, request, "invalid_argument")
	delete(request, "workspace")

	result, destination := invoke(owner, device, request, "")
	forkPath := destination.GetWorkspaceStrategy().GetWorktreePath()
	var expectedBase string
	for _, checkpoint := range source.GetCheckpoints() {
		if checkpoint.GetRunOrdinal() == 1 {
			expectedBase = checkpoint.GetHeadOid()
		}
	}
	if result.Source != selected.GetItemId() || result.Before != 2 || result.Draft != selected.GetText() ||
		destination.GetSessionId() == id || forkPath == "" || forkPath == path ||
		expectedBase == "" || destination.GetWorkspaceStrategy().GetBaseRef() != expectedBase ||
		destination.GetProgress().GetTurnCount() != 1 ||
		destination.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_IDLE ||
		destination.GetRuntimeMode() != source.GetSession().GetRuntimeMode() ||
		destination.GetLineage().GetParentSessionId() != id || destination.GetLineage().GetForkedFromRunOrdinal() != 1 {
		t.Fatalf("the fork did not confirm the exact historical prefix: %v", destination)
	}
	if _, err := os.Stat(filepath.Join(forkPath, filepath.Base(laterFile))); !os.IsNotExist(err) {
		t.Fatalf("fork unexpectedly included the later file: %v", err)
	}
	if _, err := os.Stat(laterFile); err != nil {
		t.Fatalf("fork changed the source worktree: %v", err)
	}
	_, again := invoke(owner, device, request, "")
	if again.GetSessionId() != destination.GetSessionId() {
		t.Fatal("replaying the same command created another fork")
	}
	fetch := func(sessionID string) *sessionv1.SessionProjection {
		t.Helper()
		var got sessionv1.GetSessionResponse
		if err := androidTestJSONCall(core, svc+"GetSession", &sessionv1.GetSessionRequest{
			MachineId: machine, SessionId: sessionID, ItemLimit: 40, Compact: true,
		}, &got); err != nil || got.GetFromCache() {
			t.Fatalf("cannot read the live fork projection: %v (cached=%v)", err, got.GetFromCache())
		}
		return got.GetProjection()
	}
	history := fetch(destination.GetSessionId())
	seen := false
	for _, item := range history.GetItems() {
		if item.GetText() == selected.GetText() {
			t.Fatal("the new draft was dispatched or copied as a historical message")
		}
		seen = seen || item.GetText() == first.GetText()
	}
	if !seen || len(history.GetRuns()) != 1 || len(fetch(id).GetRuns()) != 2 {
		t.Fatal("the fork did not preserve the earlier turn and leave its source unchanged")
	}

	request["itemId"], request["itemSeq"], request["runId"], request["commandId"] =
		first.GetItemId(), first.GetSeq(), first.GetRunId(), "android-fork-first-message"
	baseline, empty := invoke(owner, device, request, "")
	if baseline.Before != 1 || baseline.Draft != first.GetText() || empty.GetLineage().GetForkedFromRunOrdinal() != 0 ||
		len(fetch(empty.GetSessionId()).GetRuns()) != 0 {
		t.Fatal("forking from the first message must leave an empty conversation and a draft")
	}
}
