package mobile

import (
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
)

// Uses the same scoped JSON methods as Android, through its embedded owner and
// the already-paired test relay and machine. The source and fork are temporary Git worktrees.
func verifyAndroidSessionCheckpoints(t *testing.T, core *Core, machine string) {
	t.Helper()
	if _, err := exec.LookPath("git"); err != nil {
		t.Skip("checkpoint fixture requires Git")
	}
	ctx, cancel := context.WithTimeout(t.Context(), 40*time.Second)
	defer cancel()
	repo := t.TempDir()
	git := func(args ...string) {
		t.Helper()
		cmd := exec.CommandContext(ctx, "git", args...)
		cmd.Dir = repo
		if out, err := cmd.CombinedOutput(); err != nil {
			t.Fatalf("git %v: %v\n%s", args, err, out)
		}
	}
	git("init", "-b", "main")
	if err := os.WriteFile(filepath.Join(repo, "README.md"), []byte("Checkpoint fixture\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	const imagePath = "reply-demo.png"
	png, err := base64.StdEncoding.DecodeString("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGPg9Wr+DwADHAHaFcjlQAAAAABJRU5ErkJggg==")
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(repo, imagePath), png, 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(repo, "not-image.png"), []byte("not image bytes"), 0o600); err != nil {
		t.Fatal(err)
	}
	git("add", "README.md", imagePath, "not-image.png")
	git("-c", "user.name=Hermesh test", "-c", "user.email=test@example.invalid", "commit", "-m", "Baseline")

	const project = "checkpoint-fixture"
	if err := androidTestJSONCall(core, "AddProject", &localv1.AddProjectRequest{
		MachineId: machine, ProjectId: project, Path: repo, DefaultBaseRef: "main",
		Workspace: identityv1.Workspace_WORKSPACE_WORKTREE,
	}, &localv1.AddProjectResponse{}); err != nil {
		t.Fatal(err)
	}
	const svc = "/hermesh.session.v1.SessionService/"
	invoke := func(method string, request map[string]any, want string, response proto.Message) {
		t.Helper()
		body, err := json.Marshal(request)
		if err != nil {
			t.Fatal(err)
		}
		data, code, message := core.InvokeUnaryJSON(svc+method, body, 15*time.Second)
		if code != want {
			t.Fatalf("%s: got %s (%s), want %s", method, code, message, want)
		}
		if response != nil && code == "" {
			if err := protojson.Unmarshal(data, response); err != nil {
				t.Fatal(err)
			}
		}
	}
	var start sessionv1.StartSessionResponse
	invoke("StartSession", map[string]any{
		"machineId": machine, "projectId": project, "commandId": "checkpoint-start",
		"modelSelection": map[string]any{"instanceId": "scripted", "model": "scripted-fast"},
		"runtimeMode":    "RUNTIME_MODE_SUPERVISED", "initialPrompt": "say before checkpoint",
		"workspace": map[string]any{"mode": "WORKSPACE_WORKTREE", "baseRef": "main"},
	}, "", &start)
	id := start.GetSession().GetSessionId()
	projectState := func(machineID, sessionID string) *sessionv1.GetSessionResponse {
		t.Helper()
		var got sessionv1.GetSessionResponse
		invoke("GetSession", map[string]any{"machineId": machineID, "sessionId": sessionID,
			"compact": true, "itemLimit": 40}, "", &got)
		return &got
	}
	settled := func(turn uint32) *sessionv1.SessionProjection {
		t.Helper()
		for {
			got := projectState(machine, id)
			p := got.GetProjection()
			if !got.GetFromCache() && p.GetSession().GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_IDLE &&
				p.GetSession().GetProgress().GetTurnCount() == turn {
				for _, cp := range p.GetCheckpoints() {
					if cp.GetRunOrdinal() == turn {
						return p
					}
				}
			}
			select {
			case <-ctx.Done():
				t.Fatalf("turn %d did not settle with a checkpoint: %v", turn, got)
			case <-time.After(50 * time.Millisecond):
			}
		}
	}
	first := settled(1)
	var checkpoint *sessionv1.Checkpoint
	for _, cp := range first.GetCheckpoints() {
		if cp.GetRunOrdinal() == 1 {
			checkpoint = cp
		}
	}
	if checkpoint.GetSessionId() != id || checkpoint.GetHeadOid() == "" || checkpoint.GetGitTreeOid() == "" {
		t.Fatalf("compact session did not expose its scoped Git checkpoint: %v", checkpoint)
	}
	path := first.GetSession().GetWorkspaceStrategy().GetWorktreePath()
	if path == "" || path == repo {
		t.Fatalf("the source is not an isolated worktree: %q", path)
	}
	t.Run("RefreshGitStatusScoped", func(t *testing.T) {
		verifyAndroidRefreshGitStatusScoped(t, core, first.GetSession())
	})
	t.Run("WorkspaceChangesScoped", func(t *testing.T) {
		verifyAndroidWorkspaceChangesScoped(t, core, first.GetSession(), path)
	})
	t.Run("ScopedFileVersions", func(t *testing.T) {
		const historical = "Checkpoint fixture\n"
		const changed = "Updated live workspace version\n"
		const fileName = "README.md"
		const method = "ReadFileCurrentVersionScoped"
		liveFile := filepath.Join(path, fileName)
		t.Cleanup(func() {
			if err := os.WriteFile(liveFile, []byte(historical), 0o600); err != nil {
				t.Error(err)
			}
		})
		if err := os.WriteFile(liveFile, []byte(changed), 0o600); err != nil {
			t.Fatal(err)
		}
		var profile localv1.GetStatusResponse
		if err := androidTestJSONCall(core, "GetStatus", &localv1.GetStatusRequest{}, &profile); err != nil {
			t.Fatal(err)
		}
		original := map[string]any{"machineId": machine, "sessionId": id, "runId": checkpoint.GetRunId(), "path": fileName}
		var snapshot sessionv1.ReadFileResponse
		invoke("ReadFile", original, "", &snapshot)
		if snapshot.GetPath() != fileName || snapshot.GetTurn() != 1 || snapshot.GetText() != historical ||
			snapshot.GetNow() != sessionv1.FileNow_FILE_NOW_CHANGED {
			t.Fatalf("wrong reply version or current-file comparison: %v", &snapshot)
		}
		request := map[string]any{"machineId": machine, "sessionId": id, "path": fileName}
		envelope := map[string]any{"ownerId": profile.GetOwnerId(), "deviceKeyId": profile.GetDeviceKeyId(), "request": request}
		for _, check := range []struct{ field, bad, code string }{
			{"ownerId", "another-workspace", "failed_precondition"},
			{"deviceKeyId", "another-device", "failed_precondition"},
		} {
			previous := envelope[check.field]
			envelope[check.field] = check.bad
			invoke(method, envelope, check.code, nil)
			envelope[check.field] = previous
		}
		for _, check := range []struct{ field, bad, code string }{
			{"machineId", "m_unrelated", "failed_precondition"},
			{"sessionId", "s_unrelated", "not_found"},
			{"path", "../README.md", "invalid_argument"},
			{"path", ".git/config", "invalid_argument"},
		} {
			previous := request[check.field]
			request[check.field] = check.bad
			invoke(method, envelope, check.code, nil)
			request[check.field] = previous
		}
		request["runId"] = checkpoint.GetRunId()
		invoke(method, envelope, "invalid_argument", nil)
		delete(request, "runId")
		// Seed the old owner cache with these exact current bytes.
		invoke("ReadFile", request, "", &sessionv1.ReadFileResponse{})
		var live sessionv1.ReadFileResponse
		invoke(method, envelope, "", &live)
		if live.GetPath() != fileName || live.GetTurn() != 0 || live.GetText() != changed || live.GetFolder() != "" ||
			live.GetHash() != fmt.Sprintf("%x", sha256.Sum256([]byte(changed))) {
			t.Fatalf("current read did not use the exact live file: %v", &live)
		}
		// The original run remains distinct across a fresh lookup and a
		// current deletion, even when the current bytes were previously kept.
		var back sessionv1.ReadFileResponse
		invoke("ReadFile", original, "", &back)
		if !proto.Equal(&snapshot, &back) {
			t.Fatalf("returning to the reply did not preserve its snapshot: %v", &back)
		}
		if err := os.Remove(liveFile); err != nil {
			t.Fatal(err)
		}
		invoke(method, envelope, "not_found", nil)
	})
	t.Run("ScopedFileShare", func(t *testing.T) {
		var profile localv1.GetStatusResponse
		if err := androidTestJSONCall(core, "GetStatus", &localv1.GetStatusRequest{}, &profile); err != nil {
			t.Fatal(err)
		}
		file := map[string]any{"machineId": machine, "sessionId": id, "runId": checkpoint.GetRunId(), "path": "README.md"}
		var metadata sessionv1.ReadFileResponse
		invoke("ReadFile", file, "", &metadata)
		body := map[string]any{"ownerId": profile.GetOwnerId(), "deviceKeyId": "another-device", "request": file}
		invoke("ReadFileBytesScoped", body, "failed_precondition", nil)
		body["deviceKeyId"] = profile.GetDeviceKeyId()
		var bytes sessionv1.ReadFileBytesResponse
		invoke("ReadFileBytesScoped", body, "", &bytes)
		if string(bytes.GetData()) != "Checkpoint fixture\n" || bytes.GetTurn() != 1 ||
			bytes.GetSize() != metadata.GetSize() || metadata.GetHash() != fmt.Sprintf("%x", sha256.Sum256(bytes.GetData())) {
			t.Fatal("sharing did not read the exact verified checkpoint file")
		}
	})
	t.Run("ScopedReplyImage", func(t *testing.T) {
		var profile localv1.GetStatusResponse
		if err := androidTestJSONCall(core, "GetStatus", &localv1.GetStatusRequest{}, &profile); err != nil {
			t.Fatal(err)
		}
		doc := map[string]any{"machineId": machine, "sessionId": id, "runId": checkpoint.GetRunId(), "paths": []string{imagePath}}
		envelope := map[string]any{"ownerId": profile.GetOwnerId(), "deviceKeyId": "another-device", "request": doc}
		invoke("ResolveFilesReplyImageScoped", envelope, "failed_precondition", nil)
		envelope["deviceKeyId"] = profile.GetDeviceKeyId()
		var resolution sessionv1.ResolveFilesResponse
		invoke("ResolveFilesReplyImageScoped", envelope, "", &resolution)
		if len(resolution.GetFiles()) != 1 || resolution.Files[0].GetPath() != imagePath ||
			resolution.Files[0].GetTurn() != 1 || resolution.Files[0].GetSize() != uint64(len(png)) || resolution.GetFolder() != "" {
			t.Fatalf("scoped resolution did not locate the exact turn's relative PNG: %v", &resolution)
		}
		delete(doc, "paths")
		doc["path"] = "../reply-demo.png"
		invoke("ReadFileReplyImageScoped", envelope, "invalid_argument", nil)
		doc["path"] = imagePath
		doc["runId"] = "fake-foreign-run"
		invoke("ReadFileReplyImageScoped", envelope, "failed_precondition", nil)
		doc["runId"] = checkpoint.GetRunId()
		doc["machineId"] = "m_unrelated"
		invoke("ReadFileReplyImageScoped", envelope, "failed_precondition", nil)
		doc["machineId"] = machine
		doc["path"] = "not-image.png"
		invoke("ReadFileReplyImageScoped", envelope, "failed_precondition", nil)
		doc["path"] = imagePath
		// The exact settled turn still contains its PNG when the live file
		// has since disappeared (and the phone has never opened it before).
		workingImage := filepath.Join(path, imagePath)
		if err := os.Remove(workingImage); err != nil {
			t.Fatal(err)
		}
		defer func() {
			if err := os.WriteFile(workingImage, png, 0o600); err != nil {
				t.Error(err)
			}
		}()
		var read sessionv1.ReadFileResponse
		invoke("ReadFileReplyImageScoped", envelope, "", &read)
		if read.GetPath() != imagePath || read.GetKind() != sessionv1.FileContentKind_FILE_CONTENT_KIND_IMAGE ||
			read.GetTurn() != resolution.Files[0].GetTurn() || read.GetFolder() != "" ||
			read.GetMimeType() != "image/png" || read.GetHash() != fmt.Sprintf("%x", sha256.Sum256(png)) ||
			string(read.GetImage()) != string(png) {
			t.Fatalf("image bytes were not the exact retained reply snapshot: %v", &read)
		}
	})
	change := filepath.Join(path, "after-checkpoint.txt")
	if err := os.WriteFile(change, []byte("later worktree change\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	invoke("DispatchMessage", map[string]any{
		"machineId": machine, "sessionId": id, "commandId": "checkpoint-next", "text": "say after checkpoint",
	}, "", &sessionv1.DispatchMessageResponse{})
	second := settled(2)
	t.Run("ForkFromMessage", func(t *testing.T) {
		verifyAndroidForkFromMessage(t, core, machine, second, path, change)
	})
	var diff sessionv1.GetDiffResponse
	invoke("GetDiff", map[string]any{
		"machineId": machine, "sessionId": id, "checkpointId": checkpoint.GetCheckpointId(),
	}, "", &diff)
	if diff.GetStat().GetFilesChanged() != 1 || len(diff.GetFiles()) != 1 ||
		diff.GetFiles()[0].GetPath() != "after-checkpoint.txt" {
		t.Fatalf("checkpoint diff did not expose the later file: %v", &diff)
	}

	var fork sessionv1.ForkSessionResponse
	invoke("ForkSession", map[string]any{
		"machineId": machine, "sourceSessionId": id, "commandId": "checkpoint-fork",
		"upToRunOrdinal": 1, "locale": "en",
		"workspace": map[string]any{"mode": "WORKSPACE_WORKTREE", "baseRef": checkpoint.GetHeadOid()},
	}, "", &fork)
	forked := fork.GetSession()
	forkPath := forked.GetWorkspaceStrategy().GetWorktreePath()
	if forked.GetSessionId() == id || forkPath == "" || forkPath == path ||
		forked.GetProgress().GetTurnCount() != 1 || forked.GetLineage().GetParentSessionId() != id {
		t.Fatalf("the fork is not isolated at turn 1: %v", forked)
	}
	if _, err := os.Stat(filepath.Join(forkPath, "after-checkpoint.txt")); !os.IsNotExist(err) {
		t.Fatalf("fork unexpectedly included the later file: %v", err)
	}
	if _, err := os.Stat(change); err != nil {
		t.Fatalf("fork changed the source worktree: %v", err)
	}

	invoke("RollbackCheckpoint", map[string]any{
		"machineId": machine, "sessionId": id, "commandId": "checkpoint-unknown", "checkpointId": "unknown",
		"mode": "REWIND_MODE_CODE_ONLY", "restoreFiles": true, "interruptActive": false,
	}, "not_found", nil)
	var restore sessionv1.RollbackCheckpointResponse
	invoke("RollbackCheckpoint", map[string]any{
		"machineId": machine, "sessionId": id, "commandId": "checkpoint-restore", "checkpointId": checkpoint.GetCheckpointId(),
		"mode": "REWIND_MODE_CODE_ONLY", "restoreFiles": true, "interruptActive": false,
	}, "", &restore)
	if restore.GetSession().GetProgress().GetTurnCount() != 2 ||
		restore.GetCheckpoint().GetCheckpointId() != checkpoint.GetCheckpointId() {
		t.Fatalf("code-only restore changed history or used another checkpoint: %v", &restore)
	}
	if _, err := os.Stat(change); !os.IsNotExist(err) {
		t.Fatalf("code-only restore did not remove the later file: %v", err)
	}

	if err := os.WriteFile(change, []byte("preserve file while rewinding chat\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	invoke("RollbackCheckpoint", map[string]any{
		"machineId": machine, "sessionId": id, "commandId": "checkpoint-rewind-turn", "beforeRunOrdinal": 2,
		"mode": "REWIND_MODE_CONVERSATION_ONLY", "restoreFiles": false, "interruptActive": false,
	}, "", &sessionv1.RollbackCheckpointResponse{})
	final := projectState(machine, id).GetProjection()
	for _, run := range final.GetRuns() {
		if run.GetOrdinal() == 2 && run.GetStatus() != sessionv1.RunStatus_RUN_STATUS_ROLLED_BACK {
			t.Fatalf("the machine did not rewind the later turn: %v", run)
		}
	}
	if _, err := os.Stat(change); err != nil {
		t.Fatalf("conversation-only rewind changed workspace files: %v", err)
	}
}
