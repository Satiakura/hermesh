package mobile

import (
	"context"
	"encoding/json"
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

// Exercises the Android alias over the paired TLS relay with a real execution
// machine and Git repository. Copying history must not start a provider turn.
func verifyAndroidForkWholeSession(t *testing.T, core *Core, machine string, starts func() int) {
	t.Helper()
	if _, err := exec.LookPath("git"); err != nil {
		t.Skip("whole-session fork fixture requires Git")
	}
	ctx, cancel := context.WithTimeout(t.Context(), 45*time.Second)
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
	write := func(t *testing.T, dir, path, contents string) {
		t.Helper()
		if err := os.WriteFile(filepath.Join(dir, path), []byte(contents), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	checkFile := func(t *testing.T, dir, path, contents string) {
		t.Helper()
		if data, err := os.ReadFile(filepath.Join(dir, path)); err != nil || string(data) != contents {
			t.Fatalf("unexpected %s: %q (%v), want %q", path, data, err, contents)
		}
	}
	git("init", "-b", "main")
	git("config", "core.autocrlf", "false")
	write(t, repo, "tracked.txt", "baseline\n")
	git("add", "tracked.txt")
	git("-c", "user.name=Hermesh test", "-c", "user.email=test@example.invalid", "commit", "-m", "Baseline")

	const srv = "/hermesh.session.v1.SessionService/"
	const project = "whole-fork-fixture"
	var profile localv1.GetStatusResponse
	if err := androidTestJSONCall(core, "GetStatus", &localv1.GetStatusRequest{}, &profile); err != nil {
		t.Fatal(err)
	}
	if err := androidTestJSONCall(core, "AddProject", &localv1.AddProjectRequest{
		MachineId: machine, ProjectId: project, Path: repo, DefaultBaseRef: "main",
		Workspace: identityv1.Workspace_WORKSPACE_WORKTREE,
	}, &localv1.AddProjectResponse{}); err != nil {
		t.Fatal(err)
	}
	fetch := func(t *testing.T, id string) *sessionv1.SessionProjection {
		t.Helper()
		var got sessionv1.GetSessionResponse
		if err := androidTestJSONCall(core, srv+"GetSession", &sessionv1.GetSessionRequest{
			MachineId: machine, SessionId: id, ItemLimit: 40, Compact: true,
		}, &got); err != nil || got.GetFromCache() || got.GetProjection().GetSession().GetSessionId() != id {
			t.Fatalf("could not read the live session %q: %v (cached=%v)", id, err, got.GetFromCache())
		}
		return got.GetProjection()
	}
	for _, mode := range []struct {
		name string
		kind identityv1.Workspace
	}{
		{"InPlace", identityv1.Workspace_WORKSPACE_IN_PLACE},
		{"Worktree", identityv1.Workspace_WORKSPACE_WORKTREE},
	} {
		t.Run(mode.name, func(t *testing.T) {
			inWorktree := mode.kind == identityv1.Workspace_WORKSPACE_WORKTREE
			prefix := "android-whole-fork-" + mode.name
			sourceWorkspace := &sessionv1.WorkspaceStrategy{Mode: mode.kind}
			if inWorktree {
				sourceWorkspace.BaseRef = "main"
			}
			var started sessionv1.StartSessionResponse
			if err := androidTestJSONCall(core, srv+"StartSession", &sessionv1.StartSessionRequest{
				CommandId: prefix + "-start", MachineId: machine, ProjectId: project, Title: "Whole fork fixture",
				RuntimeMode: identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED, Workspace: sourceWorkspace,
				ModelSelection: &sessionv1.ModelSelection{InstanceId: "scripted", Model: "scripted-fast"},
				InitialPrompt:  "say earlier saved turn",
			}, &started); err != nil || started.GetQueuedOffline() || started.GetSession().GetSessionId() == "" {
				t.Fatalf("could not start the source: %v (%v)", &started, err)
			}
			id := started.GetSession().GetSessionId()
			settle := func(turn uint32) *sessionv1.SessionProjection {
				t.Helper()
				for {
					p := fetch(t, id)
					if p.GetSession().GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_IDLE &&
						p.GetSession().GetProgress().GetTurnCount() == turn && len(p.GetRuns()) == int(turn) {
						if !inWorktree {
							return p
						}
						for _, checkpoint := range p.GetCheckpoints() {
							if checkpoint.GetRunOrdinal() == turn && checkpoint.GetGitTreeOid() != "" {
								return p
							}
						}
					}
					select {
					case <-ctx.Done():
						t.Fatalf("turn %d did not settle with the expected snapshot: %v", turn, p)
					case <-time.After(40 * time.Millisecond):
					}
				}
			}
			first := settle(1)
			sourcePath := first.GetSession().GetWorkspaceStrategy().GetWorktreePath()
			if inWorktree {
				if sourcePath == "" || sourcePath == repo {
					t.Fatalf("source is not a separate worktree: %q", sourcePath)
				}
				write(t, sourcePath, "tracked.txt", "latest saved checkpoint\n")
				write(t, sourcePath, "saved.txt", "saved during the second turn\n")
			}
			if err := androidTestJSONCall(core, srv+"DispatchMessage", &sessionv1.DispatchMessageRequest{
				MachineId: machine, SessionId: id, CommandId: prefix + "-next", Text: "say latest saved turn",
			}, &sessionv1.DispatchMessageResponse{}); err != nil {
				t.Fatal(err)
			}
			source := settle(2)
			if inWorktree {
				write(t, sourcePath, "tracked.txt", "dirty after the last checkpoint\n")
				write(t, sourcePath, "never-saved.txt", "only in the source\n")
			}
			beforeStarts := starts()
			request := map[string]any{"owner": profile.GetOwnerId(), "device": profile.GetDeviceKeyId(),
				"machine": machine, "session": id, "commandId": prefix, "locale": "en"}
			invoke := func(want string) *sessionv1.Session {
				t.Helper()
				wire, err := json.Marshal(request)
				if err != nil {
					t.Fatal(err)
				}
				data, code, message := core.InvokeUnaryJSON("AndroidForkWholeSession", wire, 20*time.Second)
				if code != want {
					t.Fatalf("fork: got %q (%s), want %q", code, message, want)
				}
				if want != "" {
					if len(data) != 0 {
						t.Fatal("a rejected request still returned a fork")
					}
					return nil
				}
				var result map[string]json.RawMessage
				dst := &sessionv1.Session{}
				if err := json.Unmarshal(data, &result); err != nil || len(result) != 1 ||
					protojson.Unmarshal(result["session"], dst) != nil {
					t.Fatalf("whole fork must return only the session with no draft or dispatch: %s (%v)", data, err)
				}
				return dst
			}
			request["owner"] = "o_aaaaaaaaaaaaaaaaaaaaaaaa"
			invoke("failed_precondition")
			request["owner"], request["device"] = profile.GetOwnerId(), "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
			invoke("failed_precondition")
			request["device"], request["machine"] = profile.GetDeviceKeyId(), "m_aaaaaaaaaaaaaaaaaaaaaaaa"
			invoke("not_found")
			request["machine"] = machine
			request["upToRunOrdinal"] = 1
			invoke("invalid_argument")
			delete(request, "upToRunOrdinal")

			dst := invoke("")
			if dst.GetSessionId() == "" || dst.GetSessionId() == id || dst.GetProjectId() != project ||
				dst.GetMachineId() != machine || dst.GetLineage().GetParentSessionId() != id ||
				dst.GetLineage().GetForkedFromRunOrdinal() != 2 || dst.GetWorkspaceStrategy().GetMode() != mode.kind ||
				dst.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_IDLE || dst.GetProgress().GetTurnCount() != 2 {
				t.Fatalf("whole fork did not confirm the full history in the same project and machine: %v", dst)
			}
			if again := invoke(""); again.GetSessionId() != dst.GetSessionId() {
				t.Fatal("retrying the same command created another branch")
			}
			history := fetch(t, dst.GetSessionId())
			if len(history.GetRuns()) != 2 {
				t.Fatalf("fork did not copy exactly the two saved runs: %v", history.GetRuns())
			}
			for i, run := range history.GetRuns() {
				prior := source.GetRuns()[i]
				if run.GetRunId() == "" || run.GetRunId() == prior.GetRunId() ||
					run.GetSessionId() != dst.GetSessionId() || run.GetOrdinal() != prior.GetOrdinal() ||
					run.GetPrompt() != prior.GetPrompt() || run.GetStatus() != prior.GetStatus() {
					t.Fatalf("fork replaced or reran a source turn: %v (source %v)", run, prior)
				}
			}
			for _, prompt := range []string{"say earlier saved turn", "say latest saved turn"} {
				matches := 0
				for _, item := range history.GetItems() {
					if item.GetKind() == sessionv1.TurnItemKind_TURN_ITEM_KIND_USER_MESSAGE && item.GetText() == prompt {
						matches++
					}
				}
				if matches != 1 {
					t.Fatalf("fork did not copy exactly one occurrence of %q: %d", prompt, matches)
				}
			}
			if !proto.Equal(fetch(t, id), source) || starts() != beforeStarts {
				t.Fatal("fork changed the source session or started an agent turn")
			}
			forkPath := dst.GetWorkspaceStrategy().GetWorktreePath()
			if inWorktree {
				if forkPath == "" || forkPath == sourcePath || forkPath == repo {
					t.Fatalf("fork did not create an independent worktree: %q", forkPath)
				}
				checkFile(t, forkPath, "tracked.txt", "latest saved checkpoint\n")
				checkFile(t, forkPath, "saved.txt", "saved during the second turn\n")
				checkFile(t, sourcePath, "tracked.txt", "dirty after the last checkpoint\n")
				checkFile(t, sourcePath, "never-saved.txt", "only in the source\n")
				if _, err := os.Stat(filepath.Join(forkPath, "never-saved.txt")); !os.IsNotExist(err) {
					t.Fatalf("a dirty source-only file appeared in the fork: %v", err)
				}
			} else if forkPath != "" {
				t.Fatalf("the in-place fork unexpectedly created a worktree: %q", forkPath)
			}
			checkFile(t, repo, "tracked.txt", "baseline\n")
		})
	}
}
