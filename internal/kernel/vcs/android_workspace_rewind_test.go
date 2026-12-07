package vcs

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
)

func TestAndroidWorkspaceRewindVerifiesTopologyAndCompensates(t *testing.T) {
	ctx := context.Background()
	repo := initTestRepo(t)
	git := func(folder string, args ...string) string {
		t.Helper()
		out, err := runGit(ctx, folder, nil, args...)
		if err != nil {
			t.Fatal(err)
		}
		return strings.TrimSpace(out)
	}
	git(repo, "config", "core.autocrlf", "false")
	if err := os.WriteFile(filepath.Join(repo, ".gitignore"), []byte("ignored.txt\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	git(repo, "add", ".gitignore")
	git(repo, "commit", "-m", "Ignore local scratch")
	mgr := NewManager(filepath.Join(t.TempDir(), "worktrees"))
	const sid = "topology_fixture"
	path, branch, _, err := mgr.PrepareWorktree(ctx, repo, sid, "main", "")
	if err != nil {
		t.Fatal(err)
	}
	write := func(name, data string) {
		t.Helper()
		local := filepath.Join(path, filepath.FromSlash(name))
		if err := os.MkdirAll(filepath.Dir(local), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(local, []byte(data), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	remove := func(name string) {
		t.Helper()
		if err := os.Remove(filepath.Join(path, filepath.FromSlash(name))); err != nil {
			t.Fatal(err)
		}
	}
	read := func(name, want string) {
		t.Helper()
		b, err := os.ReadFile(filepath.Join(path, filepath.FromSlash(name)))
		if err != nil || string(b) != want {
			t.Fatalf("%s: got %q, want %q (%v)", name, b, want, err)
		}
	}
	missing := func(name string) {
		t.Helper()
		if _, err := os.Lstat(filepath.Join(path, filepath.FromSlash(name))); !errors.Is(err, os.ErrNotExist) {
			t.Fatalf("%s should be absent: %v", name, err)
		}
	}
	capture := func() string {
		t.Helper()
		tree, _, err := mgr.SnapshotWorkingTree(ctx, path)
		if err != nil {
			t.Fatal(err)
		}
		return tree
	}
	write("before-session.txt", "existing user data")
	baseline := capture()
	remove("before-session.txt")
	write("old-dir/sub/restored.txt", "captured old file")
	target := capture()

	remove("old-dir/sub/restored.txt")
	remove("old-dir/sub")
	remove("old-dir")
	remove("legacy.txt")
	write("later-tracked.txt", "post-checkpoint commit")
	git(path, "add", "later-tracked.txt")
	git(path, "commit", "-m", "Only add new tracked path")
	write("README.md", "modified working copy")
	write("before-session.txt", "existing user data")
	write("captured-later.txt", "unchanged capture")
	write("edited-later.txt", "captured contents")
	latest := capture()
	write("edited-later.txt", "owner updated this")
	write("unrelated.txt", "unrelated owner file")
	write("ignored.txt", "ignored owner file")
	currentHead := git(path, "rev-parse", "HEAD")
	currentIndex := git(path, "ls-files", "--stage")
	history := AndroidWorkspaceRewindHistory{BaselineTree: baseline, LatestTree: latest}
	makePlan := func() (*AndroidWorkspaceRewind, error) {
		return mgr.InspectAndroidWorkspaceRewind(ctx, repo, path, sid, branch, target, history)
	}
	plan, err := makePlan()
	if err != nil || plan.ChangedFiles() != 5 || plan.RestoredFiles() != 2 || plan.RemovedFiles() != 2 {
		t.Fatalf("expected 1 replacement, 2 restores and 2 removals: %+v, %v", plan, err)
	}
	if paths := plan.RemovedPaths(); !slices.Equal(paths, []string{"captured-later.txt", "later-tracked.txt"}) ||
		!ValidAndroidRewindRemovedPaths(paths, plan.RemovedFiles()) {
		t.Fatalf("preview did not disclose exact removal paths: %q", paths)
	}
	withoutHistory, err := mgr.InspectAndroidWorkspaceRewind(ctx, repo, path, sid, branch, target,
		AndroidWorkspaceRewindHistory{BaselineTree: baseline, LatestTree: strings.Repeat("1", 40)})
	if err != nil || !slices.Equal(withoutHistory.RemovedPaths(), []string{"later-tracked.txt"}) {
		t.Fatalf("unavailable optional history did not keep untracked files: %+v, %v", withoutHistory, err)
	}
	write("old-dir/sub/restored.txt", "new untracked collision")
	if _, err := plan.Apply(ctx); err == nil {
		t.Fatal("old plan accepted a new file at its destination")
	}
	if _, err := makePlan(); err == nil {
		t.Fatal("fresh plan accepted a conflicting untracked file")
	}
	read("old-dir/sub/restored.txt", "new untracked collision")
	read("later-tracked.txt", "post-checkpoint commit")
	remove("old-dir/sub/restored.txt")
	remove("old-dir/sub")
	remove("old-dir")
	write("later-tracked.txt", "unstaged owner edit")
	if _, err := makePlan(); err == nil {
		t.Fatal("plan accepted deletion of unstaged tracked changes")
	}
	write("later-tracked.txt", "post-checkpoint commit")

	plan, err = makePlan()
	if err != nil {
		t.Fatal(err)
	}
	undo, err := plan.Apply(ctx)
	if err != nil {
		t.Fatal(err)
	}
	read("README.md", "# Hello\n")
	read("legacy.txt", "keep-or-delete\n")
	read("old-dir/sub/restored.txt", "captured old file")
	missing("later-tracked.txt")
	missing("captured-later.txt")
	read("before-session.txt", "existing user data")
	read("edited-later.txt", "owner updated this")
	read("unrelated.txt", "unrelated owner file")
	read("ignored.txt", "ignored owner file")
	if err := undo(); err != nil {
		t.Fatal(err)
	}
	read("README.md", "modified working copy")
	read("later-tracked.txt", "post-checkpoint commit")
	read("captured-later.txt", "unchanged capture")
	missing("legacy.txt")
	missing("old-dir")
	if got := git(path, "symbolic-ref", "HEAD"); got != "refs/heads/"+branch ||
		git(path, "rev-parse", "HEAD") != currentHead || git(path, "ls-files", "--stage") != currentIndex {
		t.Fatal("restore or compensation changed branch, HEAD or index")
	}
	undo, err = plan.Apply(ctx)
	if err != nil {
		t.Fatal(err)
	}
	write("later-tracked.txt", "new user file after the restore")
	if err := undo(); err == nil {
		t.Fatal("compensation did not report a recreated original path")
	}
	read("later-tracked.txt", "new user file after the restore")
	read("captured-later.txt", "unchanged capture")
	missing("old-dir")
}

func TestAndroidWorkspaceRewindRemovalPathsAreSafeToDisplay(t *testing.T) {
	if !ValidAndroidRewindRemovedPaths([]string{"a/name.txt", "资料/旧 文件.txt"}, 2) ||
		ValidAndroidRewindRemovedPaths([]string{"z", "a"}, 2) ||
		ValidAndroidRewindRemovedPaths([]string{"a", "a"}, 2) ||
		ValidAndroidRewindRemovedPaths([]string{"a"}, 2) {
		t.Fatal("removal confirmation did not require the complete ordered list")
	}
	for _, name := range []string{" bad", "dir/ name", "dir\u00a0/file", "a/../b", ".git/config",
		"a\\b", "a\nb", "a\u202eb", "a\u2028b", "a:b", `a"b`, strings.Repeat("文", 101)} {
		if ValidAndroidRewindRemovedPaths([]string{name}, 1) {
			t.Errorf("unsafe removal name accepted: %q", name)
		}
	}
}
