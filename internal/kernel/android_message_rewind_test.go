package kernel

import (
	"context"
	"crypto/sha256"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel/store"
	"github.com/hermeshai/hermesh/internal/sqlitedb"
)

func TestAndroidMessageRewindConversationOnlyAndIdempotent(t *testing.T) {
	ctx := context.Background()
	eng, drv, _ := openTestEngine(t, t.TempDir(), time.Minute)
	defer eng.Close()
	owner := OwnerPrincipal("dev_owner", "Owner")
	if err := eng.SyncWorkspace("demo", initGitProject(t), "main", identityv1.Workspace_WORKSPACE_WORKTREE, "", nil); err != nil {
		t.Fatal(err)
	}
	first := startMessageRewindSession(t, eng, owner, "demo")
	sid := first.GetSession().GetSessionId()
	worktree := first.GetSession().GetWorkspaceStrategy().GetWorktreePath()
	if worktree == "" {
		t.Fatal("missing actual worktree")
	}
	const draft = "say the selected turn\nsay and another line "
	second := dispatchForMessageRewind(t, eng, owner, sid, draft)
	projection := waitForSessionStatus(t, eng, owner, sid, sessionv1.SessionStatus_SESSION_STATUS_IDLE)
	target := messageRewindItem(t, projection, second.GetRunId())
	review, err := eng.PrepareAndroidMessageRewind(ctx, owner, &target, "conversation")
	if err != nil {
		t.Fatal(err)
	}
	if review.Target != target || review.DraftText != draft || review.BeforeRunOrdinal != 2 ||
		review.ExpectedLastEventSeq != projection.GetSession().GetProgress().GetLastEventSeq() ||
		review.ExpectedTailRunID != second.GetRunId() || review.ExpectedTailOrdinal != 2 || review.LaterRunCount != 0 {
		t.Fatalf("wrong original review: %+v", review)
	}
	wrong := target
	wrong.ItemSeq++
	if _, err := eng.PrepareAndroidMessageRewind(ctx, owner, &wrong, "conversation"); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("wrong source sequence: %v", err)
	}
	wrong = target
	wrong.MachineID = "m_other"
	if _, err := eng.PrepareAndroidMessageRewind(ctx, owner, &wrong, "conversation"); connect.CodeOf(err) != connect.CodeNotFound {
		t.Fatalf("wrong machine: %v", err)
	}
	nonOwner := &Principal{Actor: &sessionv1.Actor{Id: "other", Kind: sessionv1.ActorKind_ACTOR_KIND_EXTERNAL_AGENT}}
	if _, err := eng.PrepareAndroidMessageRewind(ctx, nonOwner, &target, "conversation"); connect.CodeOf(err) != connect.CodePermissionDenied {
		t.Fatalf("non-owner prepared a rewind: %v", err)
	}
	ownerPath := filepath.Join(worktree, "worktree-edits.txt")
	if err := os.WriteFile(ownerPath, []byte("unsaved work"), 0o600); err != nil {
		t.Fatal(err)
	}

	third := dispatchForMessageRewind(t, eng, owner, sid, "say a new tail")
	live := waitForSessionStatus(t, eng, owner, sid, sessionv1.SessionStatus_SESSION_STATUS_IDLE)
	liveSeq := live.GetSession().GetProgress().GetLastEventSeq()
	request := confirmMessageRewind(review)
	assertRejectedMessageRewind(t, eng, owner, &request, liveSeq)

	review, err = eng.PrepareAndroidMessageRewind(ctx, owner, &target, "conversation")
	if err != nil {
		t.Fatal(err)
	}
	if review.ExpectedLastEventSeq != liveSeq || review.ExpectedTailRunID != third.GetRunId() ||
		review.ExpectedTailOrdinal != 3 || review.LaterRunCount != 1 {
		t.Fatalf("wrong refreshed review: %+v", review)
	}
	request = confirmMessageRewind(review)
	wrongTail := request
	wrongTail.ExpectedTailRunID = second.GetRunId()
	assertRejectedMessageRewind(t, eng, owner, &wrongTail, liveSeq)

	applied, err := eng.ConfirmAndroidMessageRewind(ctx, owner, &request)
	if err != nil {
		t.Fatal(err)
	}
	gotProgress := applied.Session.GetProgress()
	if applied.Review != *review || applied.Session.GetSessionId() != sid ||
		gotProgress.GetTurnCount() != 1 || gotProgress.GetLastEventSeq() <= liveSeq {
		t.Fatalf("wrong successful receipt: %+v, progress %v", applied.Review, gotProgress)
	}
	replay, err := eng.ConfirmAndroidMessageRewind(ctx, owner, &request)
	if err != nil || replay.Review != applied.Review || !proto.Equal(replay.Session, applied.Session) {
		t.Fatalf("failed exact command replay: %+v, err %v", replay, err)
	}
	if _, err := eng.ConfirmAndroidMessageRewind(ctx, OwnerPrincipal("dev_other", "Other owner"), &request); connect.CodeOf(err) != connect.CodeInvalidArgument {
		t.Fatalf("receipt returned to another owner device: %v", err)
	}
	if _, err := eng.ConfirmAndroidMessageRewind(ctx, owner, &wrongTail); connect.CodeOf(err) != connect.CodeInvalidArgument {
		t.Fatalf("different payload reused command receipt: %v", err)
	}
	events, err := eng.st.EventsAfter(sid, liveSeq)
	if err != nil || len(events) != 1 || events[0].GetType() != "session.rolled_back" ||
		events[0].GetSeq() != gotProgress.GetLastEventSeq() {
		t.Fatalf("expected one committed rewind only, got %v: %v", events, err)
	}
	after, err := eng.GetSession(ctx, owner, sid)
	if err != nil {
		t.Fatal(err)
	}
	for _, run := range after.GetRuns() {
		want := sessionv1.RunStatus_RUN_STATUS_COMPLETED
		if run.GetOrdinal() >= 2 {
			want = sessionv1.RunStatus_RUN_STATUS_ROLLED_BACK
		}
		if run.GetStatus() != want {
			t.Fatalf("run %d: got %s, want %s", run.GetOrdinal(), run.GetStatus(), want)
		}
	}
	if b, err := os.ReadFile(ownerPath); err != nil || string(b) != "unsaved work" || drv.RewindCount() != 0 {
		t.Fatalf("conversation-only rewind touched worktree or warm provider: %q, %v, provider rewinds %d", b, err, drv.RewindCount())
	}
}

func TestAndroidMessageRewindRejectsPendingAndActiveWork(t *testing.T) {
	ctx := context.Background()
	eng, _, _ := openTestEngine(t, t.TempDir(), time.Minute)
	defer eng.Close()
	owner := OwnerPrincipal("dev_owner", "Owner")
	initial := startMessageRewindSession(t, eng, owner, ScratchProjectID)
	sid := initial.GetSession().GetSessionId()
	target := messageRewindItem(t, initial, initial.GetRuns()[0].GetRunId())
	review, err := eng.PrepareAndroidMessageRewind(ctx, owner, &target, "conversation")
	if err != nil {
		t.Fatal(err)
	}
	request := confirmMessageRewind(review)

	// Check persisted rows even when the session's summary counters are still idle.
	pending := &sessionv1.RuntimeRequest{RequestId: "request_fixture", SessionId: sid, RunId: target.RunID,
		Status: sessionv1.RuntimeRequestStatus_RUNTIME_REQUEST_STATUS_PENDING}
	if _, err := eng.st.Mutate(func(tx *store.Tx) error { return tx.PutRuntimeRequest(pending) }); err != nil {
		t.Fatal(err)
	}
	assertRejectedMessageRewind(t, eng, owner, &request, review.ExpectedLastEventSeq)
	pending.Status = sessionv1.RuntimeRequestStatus_RUNTIME_REQUEST_STATUS_DISMISSED
	bg := &sessionv1.BackgroundTask{TaskId: "task_fixture", SessionId: sid, RunId: target.RunID,
		Status: sessionv1.BackgroundTaskStatus_BACKGROUND_TASK_STATUS_RUNNING}
	if _, err := eng.st.Mutate(func(tx *store.Tx) error {
		if err := tx.PutRuntimeRequest(pending); err != nil {
			return err
		}
		return tx.PutBackgroundTask(bg)
	}); err != nil {
		t.Fatal(err)
	}
	assertRejectedMessageRewind(t, eng, owner, &request, review.ExpectedLastEventSeq)
	bg.Status = sessionv1.BackgroundTaskStatus_BACKGROUND_TASK_STATUS_STOPPED
	if _, err := eng.st.Mutate(func(tx *store.Tx) error { return tx.PutBackgroundTask(bg) }); err != nil {
		t.Fatal(err)
	}

	active := dispatchForMessageRewind(t, eng, owner, sid, "sleep 10s\nsay active")
	waitForSessionStatus(t, eng, owner, sid, sessionv1.SessionStatus_SESSION_STATUS_RUNNING)
	queued, err := eng.DispatchMessage(ctx, owner, &sessionv1.DispatchMessageRequest{
		SessionId: sid, Text: "say queued", Intent: sessionv1.DispatchIntent_DISPATCH_INTENT_QUEUE,
	})
	if err != nil {
		t.Fatal(err)
	}
	current, err := eng.GetSession(ctx, owner, sid)
	if err != nil {
		t.Fatal(err)
	}
	assertRejectedMessageRewind(t, eng, owner, &request, current.GetSession().GetProgress().GetLastEventSeq())
	after, err := eng.GetSession(ctx, owner, sid)
	if err != nil || after.GetSession().GetActiveRunId() != active.GetRunId() || after.GetSession().GetQueuedRunCount() != 1 {
		t.Fatalf("stale rewind interrupted active/queued work: %v, %v", after, err)
	}
	for _, r := range after.GetRuns() {
		if r.GetRunId() == queued.GetRun().GetRunId() && r.GetStatus() == sessionv1.RunStatus_RUN_STATUS_QUEUED {
			return
		}
	}
	t.Fatal("the exact queued run was no longer queued")
}

func TestAndroidMessageRewindWorkspaceOnlyPreservesConversationAndIndex(t *testing.T) {
	ctx := context.Background()
	eng, _, _ := openTestEngine(t, t.TempDir(), time.Minute)
	defer eng.Close()
	owner := OwnerPrincipal("dev_owner", "Owner")
	repo := initGitProject(t)
	if err := eng.SyncWorkspace("demo", repo, "main", identityv1.Workspace_WORKSPACE_WORKTREE, "", nil); err != nil {
		t.Fatal(err)
	}
	first := startMessageRewindSession(t, eng, owner, "demo")
	sid := first.GetSession().GetSessionId()
	dir := first.GetSession().GetWorkspaceStrategy().GetWorktreePath()
	git := func(args ...string) string {
		t.Helper()
		cmd := exec.Command("git", args...)
		cmd.Dir = dir
		out, err := cmd.CombinedOutput()
		if err != nil {
			t.Fatalf("git %v: %s (%v)", args, out, err)
		}
		return strings.TrimSpace(string(out))
	}
	write := func(path, text string) {
		t.Helper()
		if err := os.WriteFile(filepath.Join(dir, path), []byte(text), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	read := func(path string) string {
		t.Helper()
		data, err := os.ReadFile(filepath.Join(dir, path))
		if err != nil {
			t.Fatal(err)
		}
		return string(data)
	}
	original := read("main.go")
	originalNotes := read(".claude/commands/review.md")
	head := git("rev-parse", "HEAD")
	branch := git("symbolic-ref", "HEAD")
	index := git("ls-files", "--stage")
	second := dispatchForMessageRewind(t, eng, owner, sid, "say selected workspace rewind")
	before := waitForSessionStatus(t, eng, owner, sid, sessionv1.SessionStatus_SESSION_STATUS_IDLE)
	target := messageRewindItem(t, before, second.GetRunId())
	write("main.go", "package changed\n")
	write(".claude/commands/review.md", "changed note")
	write("untracked.txt", "keep this too")

	prepare := func() *AndroidMessageRewindReview {
		t.Helper()
		r, err := eng.PrepareAndroidMessageRewind(ctx, owner, &target, "workspace")
		if err != nil {
			t.Fatal(err)
		}
		if r.Mode != "workspace" || r.BeforeRunOrdinal != 2 || r.WorkspaceTurnCount != 2 ||
			r.CheckpointID == "" || r.WorkspaceToken == "" || r.DraftText != "" || r.WorkspaceChangedFiles != 2 {
			t.Fatalf("unexpected workspace review: %+v", r)
		}
		return r
	}
	requestFor := func(r *AndroidMessageRewindReview) AndroidMessageRewindConfirm {
		c := confirmMessageRewind(r)
		c.Mode, c.ExpectedCheckpointID, c.ExpectedWorkspaceToken = "workspace", r.CheckpointID, r.WorkspaceToken
		return c
	}
	r := prepare()
	stale := requestFor(r)
	write("untracked.txt", "new owner edit")
	assertRejectedMessageRewind(t, eng, owner, &stale, r.ExpectedLastEventSeq)
	// These Git attributes are outside the worktree and leave the contents,
	// branch, index, checkpoint and file count unchanged while altering output.
	attributes := filepath.Join(git("rev-parse", "--path-format=absolute", "--git-common-dir"), "info", "attributes")
	if err := os.WriteFile(attributes, []byte("main.go text eol=lf\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	lf := prepare()
	if err := os.WriteFile(attributes, []byte("main.go text eol=crlf\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	crlf := prepare()
	if lf.WorkspaceChangedFiles != crlf.WorkspaceChangedFiles || lf.WorkspaceToken == crlf.WorkspaceToken {
		t.Fatal("review proof did not bind exact replacement bytes")
	}
	outdatedDestination := requestFor(lf)
	assertRejectedMessageRewind(t, eng, owner, &outdatedDestination, lf.ExpectedLastEventSeq)
	if err := os.Remove(attributes); err != nil {
		t.Fatal(err)
	}
	git("add", "main.go")
	if _, err := eng.PrepareAndroidMessageRewind(ctx, owner, &target, "workspace"); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("restore allowed a changed index: %v", err)
	}
	git("reset", "--", "main.go")
	r = prepare()
	request := requestFor(r)
	wrongCheckpoint := request
	wrongCheckpoint.ExpectedCheckpointID += "_other"
	assertRejectedMessageRewind(t, eng, owner, &wrongCheckpoint, r.ExpectedLastEventSeq)
	applied, err := eng.ConfirmAndroidMessageRewind(ctx, owner, &request)
	if err != nil {
		t.Fatal(err)
	}
	if applied.Review != *r || applied.Session.GetProgress().GetTurnCount() != 2 ||
		applied.Session.GetProgress().GetLastEventSeq() <= r.ExpectedLastEventSeq ||
		read("main.go") != original || read(".claude/commands/review.md") != originalNotes ||
		read("untracked.txt") != "new owner edit" || git("rev-parse", "HEAD") != head ||
		git("symbolic-ref", "HEAD") != branch || git("ls-files", "--stage") != index {
		t.Fatalf("workspace rewind did not preserve its contract: %+v", applied)
	}
	after, err := eng.GetSession(ctx, owner, sid)
	if err != nil || len(after.GetRuns()) != len(before.GetRuns()) || len(after.GetItems()) != len(before.GetItems()) {
		t.Fatalf("workspace rewind changed the conversation: %v, %v", after, err)
	}
	for i, item := range after.GetItems() {
		if !proto.Equal(item, before.GetItems()[i]) {
			t.Fatalf("workspace rewind changed transcript item %s", item.GetItemId())
		}
	}
	write("main.go", "a local edit after successful restore")
	replay, err := eng.ConfirmAndroidMessageRewind(ctx, owner, &request)
	if err != nil || !proto.Equal(replay.Session, applied.Session) || read("main.go") != "a local edit after successful restore" {
		t.Fatalf("workspace replay touched files or changed its receipt: %v, %v", replay, err)
	}
}

func TestAndroidMessageRewindBothCompensatesIfReceiptWriteFails(t *testing.T) {
	ctx := context.Background()
	dir := t.TempDir()
	eng, drv, _ := openTestEngine(t, dir, time.Minute)
	defer eng.Close()
	owner := OwnerPrincipal("dev_owner", "Owner")
	if err := eng.SyncWorkspace("demo", initGitProject(t), "main", identityv1.Workspace_WORKSPACE_WORKTREE, "", nil); err != nil {
		t.Fatal(err)
	}
	first := startMessageRewindSession(t, eng, owner, "demo")
	sid := first.GetSession().GetSessionId()
	worktree := first.GetSession().GetWorkspaceStrategy().GetWorktreePath()
	changedFile := filepath.Join(worktree, "main.go")
	otherFile := filepath.Join(worktree, ".claude", "commands", "review.md")
	read := func(path string) string {
		t.Helper()
		b, err := os.ReadFile(path)
		if err != nil {
			t.Fatal(err)
		}
		return string(b)
	}
	original, otherOriginal := read(changedFile), read(otherFile)
	const draft = "say the selected prompt\nsay exact draft whitespace "
	second := dispatchForMessageRewind(t, eng, owner, sid, draft)
	waitForSessionStatus(t, eng, owner, sid, sessionv1.SessionStatus_SESSION_STATUS_IDLE)
	dispatchForMessageRewind(t, eng, owner, sid, "say the final turn")
	before := waitForSessionStatus(t, eng, owner, sid, sessionv1.SessionStatus_SESSION_STATUS_IDLE)
	target := messageRewindItem(t, before, second.GetRunId())
	leaseID := before.GetSession().GetActiveProviderSessionId()
	lease := eng.sup.Get(leaseID)
	if lease == nil {
		t.Fatal("expected an actual idle provider lease")
	}
	const edit, otherEdit = "package local_change\n", "owner's local note"
	if err := os.WriteFile(changedFile, []byte(edit), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(otherFile, []byte(otherEdit), 0o644); err != nil {
		t.Fatal(err)
	}
	review, err := eng.PrepareAndroidMessageRewind(ctx, owner, &target, "both")
	if err != nil {
		t.Fatal(err)
	}
	if review.Mode != "both" || review.DraftText != draft || review.WorkspaceChangedFiles != 2 ||
		review.WorkspaceTurnCount != 3 || review.LaterRunCount != 1 || review.BeforeRunOrdinal != 2 {
		t.Fatalf("wrong combined review: %+v", review)
	}
	request := confirmMessageRewind(review)
	request.CommandID = "rewind_both_fixture"
	request.Mode, request.ExpectedCheckpointID, request.ExpectedWorkspaceToken = "both", review.CheckpointID, review.WorkspaceToken
	request.ExpectedDraftSHA256 = fmt.Sprintf("%x", sha256.Sum256([]byte(draft)))
	wrongDigest := request
	wrongDigest.ExpectedDraftSHA256 = strings.Repeat("0", 64)
	assertRejectedMessageRewind(t, eng, owner, &wrongDigest, review.ExpectedLastEventSeq)
	if read(changedFile) != edit || read(otherFile) != otherEdit || eng.sup.Get(leaseID) != lease {
		t.Fatal("incorrect draft confirmation touched files or the provider")
	}

	// Reject the receipt write, the last SQLite operation after both files
	// have been replaced and the conversation changes staged in the transaction.
	db, err := sqlitedb.OpenRaw(filepath.Join(dir, "sessions.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	if _, err := db.Exec(`CREATE TRIGGER reject_rewind_fixture
		BEFORE INSERT ON command_receipts WHEN NEW.command_id = 'rewind_both_fixture'
		BEGIN SELECT RAISE(ABORT, 'injected rewind receipt failure'); END;`); err != nil {
		t.Fatal(err)
	}
	if _, err := eng.ConfirmAndroidMessageRewind(ctx, owner, &request); err == nil ||
		!strings.Contains(err.Error(), "injected rewind receipt failure") {
		t.Fatalf("expected injected SQLite failure, got %v", err)
	}
	if read(changedFile) != edit || read(otherFile) != otherEdit || eng.sup.Get(leaseID) != lease || drv.RewindCount() != 0 {
		t.Fatal("failed transaction changed the two files or original lease")
	}
	failed, err := eng.GetSession(ctx, owner, sid)
	if err != nil || !proto.Equal(failed, before) {
		t.Fatalf("failed transaction changed the persisted conversation: %v", err)
	}
	if _, err := db.Exec(`DROP TRIGGER reject_rewind_fixture`); err != nil {
		t.Fatal(err)
	}
	applied, err := eng.ConfirmAndroidMessageRewind(ctx, owner, &request)
	if err != nil {
		t.Fatal(err)
	}
	if applied.Review != *review || applied.Session.GetProgress().GetTurnCount() != 1 ||
		applied.Session.GetProgress().GetLastEventSeq() <= review.ExpectedLastEventSeq ||
		read(changedFile) != original || read(otherFile) != otherOriginal ||
		eng.sup.Get(leaseID) != nil || drv.RewindCount() != 0 {
		t.Fatalf("combined rewind did not restore both files and conversation: %+v", applied)
	}
	if err := os.WriteFile(changedFile, []byte(edit), 0o644); err != nil {
		t.Fatal(err)
	}
	replay, err := eng.ConfirmAndroidMessageRewind(ctx, owner, &request)
	if err != nil || !proto.Equal(replay.Session, applied.Session) || read(changedFile) != edit {
		t.Fatalf("same command did not return the exact receipt without writing again: %+v, %v", replay, err)
	}
	dispatchForMessageRewind(t, eng, owner, sid, "history")
	resumed := waitForSessionStatus(t, eng, owner, sid, sessionv1.SessionStatus_SESSION_STATUS_IDLE)
	if got := resumed.GetSession().GetResult(); !strings.Contains(got, "say initial") ||
		strings.Contains(got, "the selected prompt") || strings.Contains(got, "the final turn") {
		t.Fatalf("provider resumed with rolled back conversation: %q", got)
	}
}

func startMessageRewindSession(t *testing.T, eng *Engine, owner *Principal, project string) *sessionv1.SessionProjection {
	t.Helper()
	start, err := eng.StartSession(context.Background(), owner, &sessionv1.StartSessionRequest{
		ProjectId: project, Title: "Android message rewind", InitialPrompt: "say initial",
		RuntimeMode: identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED,
		Workspace:   &sessionv1.WorkspaceStrategy{Mode: identityv1.Workspace_WORKSPACE_WORKTREE},
	})
	if err != nil {
		t.Fatal(err)
	}
	return waitForSessionStatus(t, eng, owner, start.GetSession().GetSessionId(), sessionv1.SessionStatus_SESSION_STATUS_IDLE)
}

func dispatchForMessageRewind(t *testing.T, eng *Engine, owner *Principal, sid, text string) *sessionv1.Run {
	t.Helper()
	dispatched, err := eng.DispatchMessage(context.Background(), owner, &sessionv1.DispatchMessageRequest{
		SessionId: sid, Text: text,
	})
	if err != nil {
		t.Fatal(err)
	}
	return dispatched.GetRun()
}

func messageRewindItem(t *testing.T, projection *sessionv1.SessionProjection, runID string) AndroidMessageRewindTarget {
	t.Helper()
	for _, item := range projection.GetItems() {
		if item.GetRunId() == runID && item.GetKind() == sessionv1.TurnItemKind_TURN_ITEM_KIND_USER_MESSAGE {
			return AndroidMessageRewindTarget{MachineID: projection.GetSession().GetMachineId(),
				SessionID: item.GetSessionId(), RunID: runID, ItemID: item.GetItemId(), ItemSeq: item.GetSeq()}
		}
	}
	t.Fatalf("no stored user item for %s", runID)
	return AndroidMessageRewindTarget{}
}

func confirmMessageRewind(r *AndroidMessageRewindReview) AndroidMessageRewindConfirm {
	return AndroidMessageRewindConfirm{
		Target: r.Target, CommandID: "message_rewind_test", BeforeRunOrdinal: r.BeforeRunOrdinal,
		ExpectedLastEventSeq: r.ExpectedLastEventSeq, ExpectedTailRunID: r.ExpectedTailRunID,
		ExpectedTailOrdinal: r.ExpectedTailOrdinal,
	}
}

func assertRejectedMessageRewind(t *testing.T, eng *Engine, owner *Principal, request *AndroidMessageRewindConfirm, seq uint64) {
	t.Helper()
	if _, err := eng.ConfirmAndroidMessageRewind(context.Background(), owner, request); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("expected failed precondition, got %v", err)
	}
	events, err := eng.st.EventsAfter(request.Target.SessionID, seq)
	if err != nil || len(events) != 0 {
		t.Fatalf("rejected rewind appended events: %v, %v", events, err)
	}
}
