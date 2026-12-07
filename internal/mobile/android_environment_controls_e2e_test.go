package mobile

import (
	"context"
	"encoding/json"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	machinev1 "github.com/hermeshai/hermesh/gen/go/hermesh/machine/v1"
	"github.com/hermeshai/hermesh/internal/machine"
)

// Android changes settings through the paired owner tunnel, reads back what
// the machine stored, and removes the exact execution machine via the relay.
func verifyAndroidEnvironmentControls(t *testing.T, core *Core, host *machine.Machine) {
	if _, err := exec.LookPath("git"); err != nil {
		t.Skip("environment settings fixture requires Git")
	}
	ctx, cancel := context.WithTimeout(t.Context(), 40*time.Second)
	defer cancel()
	machineID := host.MachineID()
	invoke := func(method string, fields map[string]any, want string, response proto.Message) {
		t.Helper()
		body, err := json.Marshal(fields)
		if err != nil {
			t.Fatal(err)
		}
		data, code, message := core.InvokeUnaryJSON(method, body, 15*time.Second)
		if code != want {
			t.Fatalf("%s: got %s (%s), want %s", method, code, message, want)
		}
		if response != nil && code == "" {
			if err := protojson.Unmarshal(data, response); err != nil {
				t.Fatal(err)
			}
		}
	}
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
	marker := filepath.Join(repo, "keep.txt")
	if err := os.WriteFile(marker, []byte("preserve environment files\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	git("add", "keep.txt")
	git("-c", "user.name=Hermesh test", "-c", "user.email=test@example.invalid", "commit", "-m", "Baseline")
	git("branch", "release")

	var folder machinev1.ListFoldersResponse
	invoke("ListMachineFolders", map[string]any{"machineId": machineID, "path": repo}, "", &folder)
	if !folder.GetRepo() || !slices.Contains(folder.GetBranches(), "release") || folder.GetFullPath() == "" {
		t.Fatalf("edit did not discover branches from the registered folder: %v", &folder)
	}
	const projectID = "android-edit-fixture"
	project := map[string]any{"machineId": machineID, "projectId": projectID,
		"path": folder.GetFullPath(), "workspace": "WORKSPACE_IN_PLACE"}
	invoke("AddProject", project, "", nil)
	readProject := func(mode identityv1.Workspace, base, description string) {
		t.Helper()
		var listing localv1.ListProjectsResponse
		invoke("ListProjects", map[string]any{"machineId": machineID}, "", &listing)
		for _, got := range listing.GetProjects() {
			if got.GetProjectId() != projectID {
				continue
			}
			if got.GetMachineId() != machineID || got.GetPath() != folder.GetFullPath() ||
				got.GetWorkspace() != mode || got.GetDefaultBaseRef() != base || got.GetDescription() != description ||
				!got.GetRepo() || len(got.GetAgents()) != 0 {
				t.Fatalf("project settings do not match the requested folder or scope: %v", got)
			}
			return
		}
		t.Fatalf("registered project not listed: %v", &listing)
	}
	readProject(identityv1.Workspace_WORKSPACE_IN_PLACE, "", "")
	const description = "Android 工作树设置"
	project["workspace"] = "WORKSPACE_WORKTREE"
	project["defaultBaseRef"] = "release"
	project["description"] = description
	invoke("AddProject", project, "", nil)
	readProject(identityv1.Workspace_WORKSPACE_WORKTREE, "release", description)

	project["workspace"] = "WORKSPACE_IN_PLACE"
	project["defaultBaseRef"] = ""
	project["path"] = t.TempDir()
	invoke("AddProject", project, "already_exists", nil)
	readProject(identityv1.Workspace_WORKSPACE_WORKTREE, "release", description)
	project["path"] = folder.GetFullPath()
	invoke("AddProject", project, "", nil)
	readProject(identityv1.Workspace_WORKSPACE_IN_PLACE, "", description)

	readStorage := func(want bool) {
		t.Helper()
		var storage machinev1.ListWorkspacesResponse
		invoke("ListWorkspaces", map[string]any{"machineId": machineID, "cached": false}, "", &storage)
		if storage.GetScannedAt() == nil || storage.GetAutoRelease() != want || host.AutoRelease() != want {
			t.Fatalf("storage did not report actual policy %v: %v", want, &storage)
		}
	}
	readStorage(false)
	invoke("SetWorkspacePolicy", map[string]any{"machineId": machineID, "autoRelease": true}, "", nil)
	readStorage(true)
	invoke("SetWorkspacePolicy", map[string]any{"machineId": machineID, "autoRelease": false}, "", nil)
	readStorage(false)

	var before localv1.ListMachinesResponse
	invoke("ListMachines", map[string]any{}, "", &before)
	if !slices.ContainsFunc(before.GetMachines(), func(row *localv1.Machine) bool {
		return row.GetMachineId() == machineID && !row.GetLocal() && row.GetDeviceKeyId() == ""
	}) {
		t.Fatalf("expected a removable execution machine, got %v", &before)
	}
	invoke("RemoveMachine", map[string]any{"machineId": machineID, "eraseHer": false}, "", nil)
	var after localv1.ListMachinesResponse
	invoke("ListMachines", map[string]any{}, "", &after)
	if slices.ContainsFunc(after.GetMachines(), func(row *localv1.Machine) bool { return row.GetMachineId() == machineID }) {
		t.Fatalf("relay still lists the removed machine: %v", &after)
	}
	var remaining localv1.GetStatusResponse
	invoke("GetStatus", map[string]any{}, "", &remaining)
	if remaining.GetOwnerId() == "" {
		t.Fatal("removing an execution machine also disconnected Android")
	}
	if data, err := os.ReadFile(marker); err != nil || string(data) != "preserve environment files\n" {
		t.Fatalf("removing the machine changed its project file: %q %v", data, err)
	}
}
