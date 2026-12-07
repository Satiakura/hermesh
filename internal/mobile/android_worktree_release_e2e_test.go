package mobile

import (
	"os"
	"path/filepath"
	"testing"

	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	machinev1 "github.com/hermeshai/hermesh/gen/go/hermesh/machine/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
)

// Only the paired host's test-repository checkout can be released. A file
// written after the Android-style scan still has to pass the host's guard.
func verifyAndroidCleanWorktreeRelease(t *testing.T, core *Core, machine, repo string, session *sessionv1.Session,
	git func(string, ...string) string) {
	t.Helper()
	id, checkout := session.GetSessionId(), session.GetWorkspaceStrategy().GetWorktreePath()
	branch := session.GetWorkspaceStrategy().GetBranch()
	if branch == "" {
		branch = session.GetBranch()
	}
	canonicalRepo, err := filepath.EvalSymlinks(repo)
	if err != nil || id == "" || !filepath.IsAbs(checkout) || checkout == canonicalRepo || filepath.Base(checkout) != id ||
		filepath.Base(filepath.Dir(checkout)) != "worktrees" || branch == "" {
		t.Fatalf("the fixture did not produce a managed test checkout: %v", session)
	}
	ip := git(checkout, "rev-parse", "HEAD")
	if got := git(repo, "rev-parse", "--verify", "refs/heads/"+branch); got != ip {
		t.Fatalf("test checkout is not from the temporary project: %q != %q", got, ip)
	}
	find := func() *machinev1.Workspace {
		t.Helper()
		var storage machinev1.ListWorkspacesResponse
		if err := androidTestJSONCall(core, "ListWorkspaces", &localv1.ListWorkspacesRequest{MachineId: machine}, &storage); err != nil {
			t.Fatal(err)
		}
		for _, w := range storage.Workspaces {
			if w.SessionId == id {
				return w
			}
		}
		return nil
	}
	release := func() *machinev1.WorkspaceRelease {
		t.Helper()
		var response machinev1.ReleaseWorkspacesResponse
		if err := androidTestJSONCall(core, "ReleaseWorkspaces",
			&localv1.ReleaseWorkspacesRequest{MachineId: machine, SessionIds: []string{id}, Force: false}, &response); err != nil {
			t.Fatal(err)
		}
		if len(response.Results) != 1 || response.Results[0].SessionId != id {
			t.Fatalf("expected one result for the selected checkout: %v", &response)
		}
		return response.Results[0]
	}
	if w := find(); w == nil || w.Path != checkout || w.Status != sessionv1.SessionStatus_SESSION_STATUS_IDLE ||
		w.Block != machinev1.WorkspaceBlock_WORKSPACE_BLOCK_UNSPECIFIED {
		t.Fatalf("expected one clean managed checkout: %v", w)
	}

	file := filepath.Join(checkout, "android-local-worktree-fixture.txt")
	const data = "unsaved fixture"
	if err := os.WriteFile(file, []byte(data), 0o600); err != nil {
		t.Fatal(err)
	}
	if r := release(); r.Released || r.Block != machinev1.WorkspaceBlock_WORKSPACE_BLOCK_CHANGES {
		t.Fatalf("a late edit should block ordinary release: %v", r)
	}
	if got, err := os.ReadFile(file); err != nil || string(got) != data {
		t.Fatalf("the release changed local content: %q %v", got, err)
	}
	if err := os.Remove(file); err != nil {
		t.Fatal(err)
	}
	if r := release(); !r.Released {
		t.Fatalf("the verified clean worktree was kept: %v", r)
	}
	if _, err := os.Stat(checkout); !os.IsNotExist(err) {
		t.Fatalf("the temporary checkout was not released: %v", err)
	}
	if got := git(repo, "rev-parse", "--verify", "refs/heads/"+branch); got != ip {
		t.Fatalf("the checkout release changed the branch: %q != %q", got, ip)
	}
	var response sessionv1.GetSessionResponse
	if err := androidTestJSONCall(core, "/hermesh.session.v1.SessionService/GetSession",
		&sessionv1.GetSessionRequest{MachineId: machine, SessionId: id, Compact: true}, &response); err != nil {
		t.Fatal(err)
	}
	if response.GetProjection().GetSession().GetSessionId() != id {
		t.Fatal("the checkout release removed the conversation")
	}
}
