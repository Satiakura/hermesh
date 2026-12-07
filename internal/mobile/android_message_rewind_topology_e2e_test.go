package mobile

import (
	"bytes"
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"

	"google.golang.org/protobuf/proto"

	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
)

// Test the Android receipt and exact change counts with real checkpoint trees,
// including an addition whose provenance is only in a later checkpoint.
func verifyAndroidWorkspaceRewindTopology(t *testing.T, f androidRewindFixture, repo string) {
	t.Helper()
	const (
		preview      = "AndroidPreviewMessageRewind"
		apply        = "AndroidApplyMessageRewind"
		subject      = "say retain the conversation during topology restore"
		missing      = "README.md"
		modified     = "changed-tracked.txt"
		laterTracked = "later-committed.txt"
		matched      = "captured-output.bin"
		edited       = "captured-owner-edit.bin"
		unrelated    = "unrelated-local.bin"
		ignored      = "ignore-fixture.dat"
		newFile      = "new-since-preview.bin"
	)
	id := f.start(t, "rewind-topology-start", "say establish the isolated worktree")
	first := f.settled(t, id, 1, true)
	folder := first.GetSession().GetWorkspaceStrategy().GetWorktreePath()
	if folder == "" || folder == repo {
		t.Fatal("topology restore requires a fresh managed worktree")
	}
	git := func(args ...string) []byte {
		t.Helper()
		cmd := exec.CommandContext(f.ctx, "git", append([]string{"--no-optional-locks", "-C", folder}, args...)...)
		out, err := cmd.CombinedOutput()
		if err != nil {
			t.Fatalf("git %v: %v\n%s", args, err, out)
		}
		return out
	}
	write := func(name string, body []byte) {
		t.Helper()
		if err := os.WriteFile(filepath.Join(folder, name), body, 0o600); err != nil {
			t.Fatal(err)
		}
	}
	commit := func(name string) {
		t.Helper()
		git("add", "--", name)
		git("-c", "user.name=Hermesh test", "-c", "user.email=test@example.invalid",
			"-c", "commit.gpgsign=false", "commit", "-m", name)
	}
	restoreMissing := []byte("Restore this missing file exactly.\n原样\n")
	restoreModified := []byte("Checkpoint version of the modified file.\n")
	write(missing, restoreMissing)
	write(modified, restoreModified)
	commit(modified)
	f.dispatch(t, id, "rewind-topology-target", "say capture the exact file tree")
	second := f.settled(t, id, 2, true)
	checkpoint := androidRewindCheckpoint(second, 2)
	if !bytes.Equal(git("show", checkpoint.GetGitTreeOid()+":"+missing), restoreMissing) ||
		!bytes.Equal(git("show", checkpoint.GetGitTreeOid()+":"+modified), restoreModified) {
		t.Fatal("the exact preceding checkpoint must contain both intended file versions")
	}

	currentModified := []byte("The version from after the selected checkpoint.\n")
	currentTracked := []byte("Tracked by a later commit on the same branch.\n")
	capturedOutput := []byte{0, 255, 27, 10}
	capturedEdit := []byte{0, 1, 28}
	ownerEdit := []byte{0, 2, 28}
	localUnrelated := []byte{0, 8, 49}
	localIgnored := []byte{0, 13, 255, 99}
	localNew := []byte{0, 42, 18}
	if err := os.Remove(filepath.Join(folder, missing)); err != nil {
		t.Fatal(err)
	}
	write(modified, currentModified)
	write(laterTracked, currentTracked)
	commit(laterTracked)
	write(matched, capturedOutput)
	write(edited, capturedEdit)
	write(ignored, localIgnored)
	if strings.TrimSpace(string(git("check-ignore", "--", ignored))) != ignored {
		t.Fatal("the fixture should contain an ignored file")
	}
	f.dispatch(t, id, "rewind-topology-subject", subject)
	before := f.settled(t, id, 3, true)
	laterCheckpoint := androidRewindCheckpoint(before, 3)
	if laterCheckpoint.GetGitTreeOid() == checkpoint.GetGitTreeOid() ||
		!bytes.Equal(git("show", laterCheckpoint.GetGitTreeOid()+":"+matched), capturedOutput) ||
		!bytes.Equal(git("show", laterCheckpoint.GetGitTreeOid()+":"+edited), capturedEdit) {
		t.Fatal("the newer checkpoint must be distinct and capture both generated paths")
	}
	write(edited, ownerEdit)
	write(unrelated, localUnrelated)
	var target *sessionv1.MessageRewindTarget
	for _, item := range before.GetItems() {
		if item.GetKind() == sessionv1.TurnItemKind_TURN_ITEM_KIND_USER_MESSAGE && item.GetText() == subject {
			target = &sessionv1.MessageRewindTarget{MachineId: f.machine, SessionId: id, ItemId: item.GetItemId(),
				RunId: item.GetRunId(), ItemSeq: item.GetSeq(), Mode: "workspace"}
			break
		}
	}
	if target == nil {
		t.Fatal("cannot find the exact selected prompt")
	}
	head := git("rev-parse", "HEAD")
	branch := git("symbolic-ref", "HEAD")
	indexPath := strings.TrimSpace(string(git("rev-parse", "--path-format=absolute", "--git-path", "index")))
	index, err := os.ReadFile(indexPath)
	if err != nil {
		t.Fatal(err)
	}
	starts, rewinds := f.driver.StartCount(), f.driver.RewindCount()
	transcript := func(p *sessionv1.SessionProjection) *sessionv1.SessionProjection {
		return &sessionv1.SessionProjection{Runs: p.GetRuns(), Items: p.GetItems(), Checkpoints: p.GetCheckpoints()}
	}
	beforeSeq := before.GetSession().GetProgress().GetLastEventSeq()
	expected := map[string][]byte{
		missing: nil, modified: currentModified, laterTracked: currentTracked,
		matched: capturedOutput, edited: ownerEdit, unrelated: localUnrelated, ignored: localIgnored, newFile: nil,
	}
	assertState := func(seq uint64) {
		t.Helper()
		for name, want := range expected {
			got, err := os.ReadFile(filepath.Join(folder, name))
			if (want == nil && !errors.Is(err, os.ErrNotExist)) ||
				(want != nil && (err != nil || !bytes.Equal(got, want))) {
				t.Fatalf("unexpected topology or bytes in %q: %v", name, err)
			}
		}
		gotIndex, err := os.ReadFile(indexPath)
		if err != nil || !bytes.Equal(gotIndex, index) || !bytes.Equal(git("rev-parse", "HEAD"), head) ||
			!bytes.Equal(git("symbolic-ref", "HEAD"), branch) {
			t.Fatal("topology restore changed Git HEAD, branch or its live index")
		}
		got := f.fetch(t, id)
		s := got.GetSession()
		if s.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_IDLE || s.GetActiveRunId() != "" || s.GetQueuedRunCount() != 0 ||
			s.GetProgress().GetTurnCount() != 3 || s.GetProgress().GetLastEventSeq() != seq ||
			!proto.Equal(transcript(before), transcript(got)) || f.driver.StartCount() != starts || f.driver.RewindCount() != rewinds {
			t.Fatal("the files-only operation changed coding history or invoked the provider")
		}
	}
	wantChanges := &sessionv1.WorkspaceRewindFileChanges{
		ReplacedFiles: 1, RestoredFiles: 1, RemovedFiles: 2, RemovedPaths: []string{matched, laterTracked},
	}
	review := func() *sessionv1.MessageRewindReview {
		t.Helper()
		res := new(sessionv1.MessageRewindReview)
		f.call(t, preview, f.owner, f.device, target, res, "")
		if !proto.Equal(res.GetTarget(), target) || res.GetMode() != "workspace" || res.GetBeforeRunOrdinal() != 3 ||
			res.GetExpectedTailRunId() != target.GetRunId() || res.GetExpectedTailOrdinal() != 3 ||
			res.GetExpectedLastEventSeq() != beforeSeq || res.GetDraftText() != "" || res.GetWorkspaceTurnCount() != 3 ||
			res.GetCheckpointId() != checkpoint.GetCheckpointId() || res.GetWorkspaceToken() == "" ||
			res.GetWorkspaceChangedFiles() != 4 || !proto.Equal(res.GetWorkspaceFileChanges(), wantChanges) {
			t.Fatalf("preview did not identify the exact checkpoint and reviewed file effects: %v", res)
		}
		return res
	}
	confirm := func(r *sessionv1.MessageRewindReview, command string) *sessionv1.ApplyMessageRewindRequest {
		return &sessionv1.ApplyMessageRewindRequest{Target: r.GetTarget(), CommandId: command,
			BeforeRunOrdinal: r.GetBeforeRunOrdinal(), ExpectedLastEventSeq: r.GetExpectedLastEventSeq(),
			ExpectedTailRunId: r.GetExpectedTailRunId(), ExpectedTailOrdinal: r.GetExpectedTailOrdinal(),
			ExpectedCheckpointId: r.GetCheckpointId(), ExpectedWorkspaceToken: r.GetWorkspaceToken(),
			ExpectedWorkspaceFileChanges: r.GetWorkspaceFileChanges()}
	}

	stale := review()
	assertState(beforeSeq)
	write(newFile, localNew)
	expected[newFile] = localNew
	f.call(t, apply, f.owner, f.device, confirm(stale, "rewind-topology-stale-new-file"), nil, "failed_precondition")
	assertState(beforeSeq)
	fresh := review()
	if fresh.GetWorkspaceToken() == stale.GetWorkspaceToken() {
		t.Fatal("a new unrelated file did not invalidate the old proof")
	}
	req := confirm(fresh, "rewind-topology-confirmed")
	missingCounts := proto.Clone(req).(*sessionv1.ApplyMessageRewindRequest)
	missingCounts.ExpectedWorkspaceFileChanges = nil
	f.call(t, apply, f.owner, f.device, missingCounts, nil, "failed_precondition")
	missingPaths := proto.Clone(req).(*sessionv1.ApplyMessageRewindRequest)
	missingPaths.ExpectedWorkspaceFileChanges.RemovedPaths = nil
	f.call(t, apply, f.owner, f.device, missingPaths, nil, "invalid_argument")
	wrongCounts := proto.Clone(req).(*sessionv1.ApplyMessageRewindRequest)
	wrongCounts.ExpectedWorkspaceFileChanges.ReplacedFiles++
	wrongCounts.ExpectedWorkspaceFileChanges.RestoredFiles--
	f.call(t, apply, f.owner, f.device, wrongCounts, nil, "failed_precondition")
	wrongPath := proto.Clone(req).(*sessionv1.ApplyMessageRewindRequest)
	wrongPath.ExpectedWorkspaceFileChanges.RemovedPaths[0] = edited
	f.call(t, apply, f.owner, f.device, wrongPath, nil, "failed_precondition")
	assertState(beforeSeq)

	var response, replay sessionv1.ApplyMessageRewindResponse
	f.call(t, apply, f.owner, f.device, req, &response, "")
	s := response.GetSession()
	afterSeq := s.GetProgress().GetLastEventSeq()
	if !proto.Equal(response.GetReview(), fresh) || s.GetSessionId() != id || s.GetMachineId() != f.machine ||
		s.GetWorkspaceStrategy().GetWorktreePath() != folder || s.GetProgress().GetTurnCount() != 3 || afterSeq <= beforeSeq {
		t.Fatalf("invalid topology recovery receipt: %v", &response)
	}
	expected[missing], expected[modified] = restoreMissing, restoreModified
	expected[laterTracked], expected[matched] = nil, nil
	assertState(afterSeq)
	recreated := []byte("Owner-created replacement after the successful restore.\n")
	write(laterTracked, recreated)
	expected[laterTracked] = recreated
	f.call(t, apply, f.owner, f.device, req, &replay, "")
	if !proto.Equal(&response, &replay) {
		t.Fatal("replaying topology recovery did not return its original receipt")
	}
	assertState(afterSeq)
}
