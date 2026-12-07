package mobile

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/runtime/scripted"
	"github.com/hermeshai/hermesh/pkg/identity"
)

const androidRewindSessionService = "/hermesh.session.v1.SessionService/"

type androidRewindFixture struct {
	core                            *Core
	ctx                             context.Context
	machine, project, owner, device string
	driver                          *scripted.Driver
}

func (f androidRewindFixture) start(t *testing.T, command, prompt string) string {
	t.Helper()
	var started sessionv1.StartSessionResponse
	if err := androidTestJSONCall(f.core, androidRewindSessionService+"StartSession", &sessionv1.StartSessionRequest{
		MachineId: f.machine, ProjectId: f.project, CommandId: command,
		InitialPrompt: prompt, ModelSelection: &sessionv1.ModelSelection{InstanceId: "scripted", Model: "scripted-fast"},
		RuntimeMode: identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED,
		Workspace:   &sessionv1.WorkspaceStrategy{Mode: identityv1.Workspace_WORKSPACE_WORKTREE, BaseRef: "main"},
	}, &started); err != nil {
		t.Fatal(err)
	}
	id := started.GetSession().GetSessionId()
	if id == "" || started.GetQueuedOffline() {
		t.Fatal("the live machine did not start the scoped rewind fixture")
	}
	return id
}

func (f androidRewindFixture) fetch(t *testing.T, id string) *sessionv1.SessionProjection {
	t.Helper()
	var state sessionv1.GetSessionResponse
	if err := androidTestJSONCall(f.core, androidRewindSessionService+"GetSession", &sessionv1.GetSessionRequest{
		MachineId: f.machine, SessionId: id, Compact: true, ItemLimit: 60,
	}, &state); err != nil || state.GetFromCache() {
		t.Fatalf("cannot read the live rewind fixture: %v (cached=%v)", err, state.GetFromCache())
	}
	return state.GetProjection()
}

func (f androidRewindFixture) settled(t *testing.T, id string, count uint32, needCheckpoint bool) *sessionv1.SessionProjection {
	t.Helper()
	for {
		current := f.fetch(t, id)
		if current.GetSession().GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_IDLE &&
			current.GetSession().GetProgress().GetTurnCount() == count &&
			len(current.GetRuns()) == int(count) && current.GetRuns()[count-1].GetStatus() == sessionv1.RunStatus_RUN_STATUS_COMPLETED {
			if !needCheckpoint || androidRewindCheckpoint(current, count) != nil {
				return current
			}
		}
		select {
		case <-f.ctx.Done():
			t.Fatalf("turn %d did not settle: %v", count, current.GetSession())
		case <-time.After(50 * time.Millisecond):
		}
	}
}

func (f androidRewindFixture) dispatch(t *testing.T, id, command, text string) {
	t.Helper()
	if err := androidTestJSONCall(f.core, androidRewindSessionService+"DispatchMessage", &sessionv1.DispatchMessageRequest{
		CommandId: command, MachineId: f.machine, SessionId: id, Text: text,
	}, &sessionv1.DispatchMessageResponse{}); err != nil {
		t.Fatal(err)
	}
}

func (f androidRewindFixture) call(t *testing.T, method, owner, device string, body, result proto.Message, wantCode string) {
	t.Helper()
	data, err := protojson.Marshal(body)
	if err != nil {
		t.Fatal(err)
	}
	wire, err := json.Marshal(map[string]any{
		"ownerId": owner, "deviceKeyId": device, "request": json.RawMessage(data),
	})
	if err != nil {
		t.Fatal(err)
	}
	reply, code, message := f.core.InvokeUnaryJSON(method, wire, 15*time.Second)
	if code != wantCode {
		t.Fatalf("%s: got %q (%s), want %q", method, code, message, wantCode)
	}
	if result != nil {
		if err := protojson.Unmarshal(reply, result); err != nil {
			t.Fatal(err)
		}
	}
}

func androidRewindCheckpoint(from *sessionv1.SessionProjection, turn uint32) *sessionv1.Checkpoint {
	for _, ck := range from.GetCheckpoints() {
		if ck.GetRunOrdinal() == turn && ck.GetGitTreeOid() != "" {
			return ck
		}
	}
	return nil
}

// Drive Android's guarded recovery through a paired machine and a dedicated Git worktree.
func verifyAndroidGuardedMessageRewind(t *testing.T, core *Core, machine string, driver *scripted.Driver) {
	t.Helper()
	if _, err := exec.LookPath("git"); err != nil {
		t.Skip("message rewind fixture requires Git")
	}
	ctx, cancel := context.WithTimeout(t.Context(), 40*time.Second)
	defer cancel()
	const (
		project    = "message-rewind-fixture"
		firstText  = "say rewind first"
		chosenText = "say rewind second — 原样"
		laterText  = "say rewind third"
	)
	var profile localv1.GetStatusResponse
	if err := androidTestJSONCall(core, "GetStatus", &localv1.GetStatusRequest{}, &profile); err != nil {
		t.Fatal(err)
	}
	if !strings.HasPrefix(profile.GetRelayUrl(), "https://") || profile.GetOwnerId() == "" || profile.GetDeviceKeyId() == "" {
		t.Fatal("the Android owner must be paired through the isolated TLS relay")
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
	git("config", "core.autocrlf", "false")
	if err := os.WriteFile(filepath.Join(repo, "README.md"), []byte("Rewind fixture baseline.\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(repo, ".gitignore"), []byte("ignore-fixture.dat\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	git("add", "README.md", ".gitignore")
	git("-c", "user.name=Hermesh test", "-c", "user.email=test@example.invalid", "commit", "-m", "Baseline")
	if err := androidTestJSONCall(core, "AddProject", &localv1.AddProjectRequest{
		MachineId: machine, ProjectId: project, Path: repo, DefaultBaseRef: "main",
		Workspace: identityv1.Workspace_WORKSPACE_WORKTREE,
	}, &localv1.AddProjectResponse{}); err != nil {
		t.Fatal(err)
	}

	fixture := androidRewindFixture{core: core, ctx: ctx, machine: machine, project: project,
		owner: profile.GetOwnerId(), device: profile.GetDeviceKeyId(), driver: driver}
	id := fixture.start(t, "rewind-fixture-start", firstText)
	fetch := func() *sessionv1.SessionProjection { return fixture.fetch(t, id) }
	first := fixture.settled(t, id, 1, false)
	folder := first.GetSession().GetWorkspaceStrategy().GetWorktreePath()
	if folder == "" || folder == repo ||
		first.GetSession().GetWorkspaceStrategy().GetMode() != identityv1.Workspace_WORKSPACE_WORKTREE {
		t.Fatal("rewind fixture must use an isolated worktree")
	}
	fixture.dispatch(t, id, "rewind-fixture-second", chosenText)
	second := fixture.settled(t, id, 2, false)
	var item *sessionv1.TurnItem
	for _, row := range second.GetItems() {
		if row.GetKind() == sessionv1.TurnItemKind_TURN_ITEM_KIND_USER_MESSAGE && row.GetText() == chosenText {
			item = row
		}
	}
	if item == nil {
		t.Fatal("did not find the selected completed owner message")
	}
	target := &sessionv1.MessageRewindTarget{MachineId: machine, SessionId: id, ItemId: item.GetItemId(),
		RunId: item.GetRunId(), ItemSeq: item.GetSeq()}
	invoke := func(method, owner, device string, body proto.Message, result proto.Message, wantCode string) {
		t.Helper()
		fixture.call(t, method, owner, device, body, result, wantCode)
	}
	owner, device := profile.GetOwnerId(), profile.GetDeviceKeyId()
	otherOwner := identity.OwnerID([]byte("another fixture owner"))
	otherDevice := identity.Fingerprint([]byte("another fixture device"))
	const preview = "AndroidPreviewMessageRewind"
	const apply = "AndroidApplyMessageRewind"
	var review sessionv1.MessageRewindReview
	invoke(preview, owner, otherDevice, target, nil, "failed_precondition")
	invoke(preview, owner, device, target, &review, "")
	if !proto.Equal(review.GetTarget(), target) || review.GetBeforeRunOrdinal() != 2 ||
		review.GetExpectedTailOrdinal() != 2 || review.GetExpectedTailRunId() != item.GetRunId() ||
		review.GetExpectedLastEventSeq() != second.GetSession().GetProgress().GetLastEventSeq() ||
		review.GetLaterRunCount() != 0 || review.GetDraftText() != chosenText {
		t.Fatalf("wrong rewind preview: %+v", &review)
	}
	confirm := func(rev *sessionv1.MessageRewindReview, cmd string) *sessionv1.ApplyMessageRewindRequest {
		return &sessionv1.ApplyMessageRewindRequest{
			Target: rev.GetTarget(), CommandId: cmd, BeforeRunOrdinal: rev.GetBeforeRunOrdinal(),
			ExpectedLastEventSeq: rev.GetExpectedLastEventSeq(), ExpectedTailRunId: rev.GetExpectedTailRunId(),
			ExpectedTailOrdinal: rev.GetExpectedTailOrdinal(),
		}
	}
	fixture.dispatch(t, id, "rewind-fixture-third", laterText)
	third := fixture.settled(t, id, 3, false)
	starts := driver.StartCount()
	files := map[string][]byte{
		"README.md":          []byte("Owner's tracked edit after review.\r\n原样\r\n"),
		"keep-untracked.bin": {0, 255, 91, 0, 237, 26},
	}
	for name, data := range files {
		if err := os.WriteFile(filepath.Join(folder, name), data, 0o600); err != nil {
			t.Fatal(err)
		}
	}
	assertFiles := func() {
		t.Helper()
		for name, want := range files {
			got, err := os.ReadFile(filepath.Join(folder, name))
			if err != nil || !bytes.Equal(got, want) {
				t.Fatalf("conversation rewind changed the worktree file %q: %v", name, err)
			}
		}
	}
	assertUnchanged := func() {
		t.Helper()
		after := fetch()
		progress := after.GetSession().GetProgress()
		if progress.GetTurnCount() != 3 || progress.GetLastEventSeq() != third.GetSession().GetProgress().GetLastEventSeq() ||
			len(after.GetRuns()) != 3 || driver.StartCount() != starts {
			t.Fatal("a rejected confirmation changed history or started a provider")
		}
		for i, before := range third.GetRuns() {
			if !proto.Equal(before, after.GetRuns()[i]) {
				t.Fatalf("a rejected confirmation modified turn %d", before.GetOrdinal())
			}
		}
		assertFiles()
	}
	invoke(apply, owner, device, confirm(&review, "rewind-fixture-stale"), nil, "failed_precondition")
	assertUnchanged()

	var fresh sessionv1.MessageRewindReview
	invoke(preview, owner, device, target, &fresh, "")
	if !proto.Equal(fresh.GetTarget(), target) || fresh.GetBeforeRunOrdinal() != 2 ||
		fresh.GetDraftText() != chosenText || fresh.GetLaterRunCount() != 1 ||
		fresh.GetExpectedTailOrdinal() != 3 || fresh.GetExpectedTailRunId() != third.GetRuns()[2].GetRunId() ||
		fresh.GetExpectedLastEventSeq() <= review.GetExpectedLastEventSeq() {
		t.Fatalf("fresh preview did not bind the same prompt and the intervening turn: %v", &fresh)
	}
	request := confirm(&fresh, "rewind-fixture-confirmed")
	invoke(apply, otherOwner, device, request, nil, "failed_precondition")
	invoke(apply, owner, otherDevice, request, nil, "failed_precondition")
	assertUnchanged()

	var applied, replay sessionv1.ApplyMessageRewindResponse
	invoke(apply, owner, device, request, &applied, "")
	rewinds := driver.RewindCount()
	invoke(apply, owner, device, request, &replay, "")
	session := applied.GetSession()
	if !proto.Equal(&applied, &replay) || !proto.Equal(applied.GetReview(), &fresh) ||
		session.GetSessionId() != id || session.GetMachineId() != machine ||
		session.GetWorkspaceStrategy().GetWorktreePath() != folder ||
		session.GetProgress().GetTurnCount() != 1 ||
		session.GetProgress().GetLastEventSeq() <= fresh.GetExpectedLastEventSeq() ||
		driver.RewindCount() != rewinds {
		t.Fatalf("a confirmed rewind or its idempotent receipt did not match the preview: %v %v", &applied, &replay)
	}
	mismatch := proto.Clone(request).(*sessionv1.ApplyMessageRewindRequest)
	mismatch.ExpectedLastEventSeq++
	invoke(apply, owner, device, mismatch, nil, "invalid_argument")
	invoke(apply, owner, otherDevice, request, nil, "failed_precondition")
	after := fetch()
	if after.GetSession().GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_IDLE ||
		after.GetSession().GetActiveRunId() != "" || after.GetSession().GetQueuedRunCount() != 0 ||
		after.GetSession().GetProgress().GetLastEventSeq() != session.GetProgress().GetLastEventSeq() ||
		driver.StartCount() != starts {
		t.Fatal("rewinding, replaying, or refusing the receipt unexpectedly dispatched or queued a prompt")
	}
	kept := 0
	for _, row := range after.GetItems() {
		if row.GetKind() == sessionv1.TurnItemKind_TURN_ITEM_KIND_USER_MESSAGE {
			if row.GetText() != firstText || row.GetRunId() != first.GetRuns()[0].GetRunId() {
				t.Fatal("the old prompt was redispatched or rewound work remained in the conversation")
			}
			kept++
		}
	}
	if kept != 1 {
		t.Fatal("the live conversation did not preserve exactly its reviewed prefix")
	}
	assertFiles()
	t.Run("WorkspaceOnly", func(t *testing.T) {
		workspace := fixture
		var stop context.CancelFunc
		workspace.ctx, stop = context.WithTimeout(t.Context(), 40*time.Second)
		defer stop()
		verifyAndroidWorkspaceMessageRewind(t, workspace, repo)
	})
	t.Run("WorkspaceTopology", func(t *testing.T) {
		workspace := fixture
		var stop context.CancelFunc
		workspace.ctx, stop = context.WithTimeout(t.Context(), 40*time.Second)
		defer stop()
		verifyAndroidWorkspaceRewindTopology(t, workspace, repo)
	})
	t.Run("Combined", func(t *testing.T) {
		combined := fixture
		var stop context.CancelFunc
		combined.ctx, stop = context.WithTimeout(t.Context(), 40*time.Second)
		defer stop()
		verifyAndroidCombinedMessageRewind(t, combined, repo)
	})
	t.Run("StopRunning", func(t *testing.T) {
		running := fixture
		var stop context.CancelFunc
		running.ctx, stop = context.WithTimeout(t.Context(), 40*time.Second)
		defer stop()
		verifyAndroidRunningMessageRewindStop(t, running, repo)
	})
}

func verifyAndroidWorkspaceMessageRewind(t *testing.T, f androidRewindFixture, repo string) {
	t.Helper()
	const (
		preview   = "AndroidPreviewMessageRewind"
		apply     = "AndroidApplyMessageRewind"
		subject   = "say keep this prompt in the conversation"
		tracked   = "README.md"
		untracked = "keep-untracked.dat"
		ignored   = "ignore-fixture.dat"
	)
	id := f.start(t, "rewind-workspace-start", "say save the initial checkpoint")
	first := f.settled(t, id, 1, true)
	folder := first.GetSession().GetWorkspaceStrategy().GetWorktreePath()
	if folder == "" || folder == repo ||
		first.GetSession().GetWorkspaceStrategy().GetMode() != identityv1.Workspace_WORKSPACE_WORKTREE {
		t.Fatal("files-only recovery must use a fresh isolated worktree")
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
	read := func(path string) []byte {
		t.Helper()
		data, err := os.ReadFile(path)
		if err != nil {
			t.Fatal(err)
		}
		return data
	}
	write := func(name string, data []byte) {
		t.Helper()
		if err := os.WriteFile(filepath.Join(folder, name), data, 0o600); err != nil {
			t.Fatal(err)
		}
	}
	snapshot := []byte("Exact target checkpoint from turn two.\n原样\n")
	write(tracked, snapshot)
	f.dispatch(t, id, "rewind-workspace-second", "say save the exact target checkpoint")
	second := f.settled(t, id, 2, true)
	checkpoint := androidRewindCheckpoint(second, 2)
	if !bytes.Equal(git("show", checkpoint.GetGitTreeOid()+":"+tracked), snapshot) ||
		bytes.Equal(git("show", androidRewindCheckpoint(first, 1).GetGitTreeOid()+":"+tracked), snapshot) {
		t.Fatal("the exact preceding checkpoint does not uniquely contain the expected file")
	}
	write(tracked, []byte("This is the later turn's file, not the restore point.\n"))
	f.dispatch(t, id, "rewind-workspace-third", subject)
	before := f.settled(t, id, 3, true)
	var item *sessionv1.TurnItem
	for _, row := range before.GetItems() {
		if row.GetKind() == sessionv1.TurnItemKind_TURN_ITEM_KIND_USER_MESSAGE && row.GetText() == subject {
			item = row
		}
	}
	if item == nil || androidRewindCheckpoint(before, 3).GetGitTreeOid() == checkpoint.GetGitTreeOid() {
		t.Fatal("the selected prompt and distinct later checkpoint are required")
	}

	current := []byte("The owner's working file before confirmation.\n")
	initialExtra := []byte{0, 255, 18, 1}
	newExtra := []byte{0, 254, 18, 1}
	localIgnored := []byte{24, 13, 255, 99}
	write(tracked, current)
	write(untracked, initialExtra)
	write(ignored, localIgnored)
	if strings.TrimSpace(string(git("check-ignore", "--", ignored))) != ignored {
		t.Fatal("ignored fixture file is not ignored by the worktree")
	}
	branch := git("rev-parse", "--symbolic-full-name", "HEAD")
	head := git("rev-parse", "HEAD")
	indexPath := strings.TrimSpace(string(git("rev-parse", "--git-path", "index")))
	if !filepath.IsAbs(indexPath) {
		indexPath = filepath.Join(folder, indexPath)
	}
	index := read(indexPath)
	assertFiles := func(wantTracked, wantExtra, wantIndex []byte) {
		t.Helper()
		for name, want := range map[string][]byte{tracked: wantTracked, untracked: wantExtra, ignored: localIgnored} {
			if !bytes.Equal(read(filepath.Join(folder, name)), want) {
				t.Fatalf("unexpected bytes in %s", name)
			}
		}
		if !bytes.Equal(read(indexPath), wantIndex) || !bytes.Equal(git("rev-parse", "HEAD"), head) ||
			!bytes.Equal(git("rev-parse", "--symbolic-full-name", "HEAD"), branch) {
			t.Fatal("the rewind operation touched HEAD, branch, or the live index")
		}
	}
	starts, rewinds := f.driver.StartCount(), f.driver.RewindCount()
	beforeSeq := before.GetSession().GetProgress().GetLastEventSeq()
	assertHistory := func(seq uint64) {
		t.Helper()
		after := f.fetch(t, id)
		session := after.GetSession()
		if session.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_IDLE || session.GetActiveRunId() != "" ||
			session.GetQueuedRunCount() != 0 || session.GetProgress().GetTurnCount() != 3 ||
			session.GetProgress().GetLastEventSeq() != seq || len(after.GetRuns()) != len(before.GetRuns()) ||
			len(after.GetItems()) != len(before.GetItems()) || f.driver.StartCount() != starts || f.driver.RewindCount() != rewinds {
			t.Fatal("files-only recovery changed or restarted the conversation")
		}
		for i, original := range before.GetRuns() {
			if !proto.Equal(after.GetRuns()[i], original) {
				t.Fatalf("files-only recovery changed run %s", original.GetRunId())
			}
		}
		for i, original := range before.GetItems() {
			if !proto.Equal(after.GetItems()[i], original) {
				t.Fatalf("files-only recovery changed transcript item %s", original.GetItemId())
			}
		}
	}
	target := &sessionv1.MessageRewindTarget{MachineId: f.machine, SessionId: id, ItemId: item.GetItemId(),
		RunId: item.GetRunId(), ItemSeq: item.GetSeq(), Mode: "workspace"}
	review := func() *sessionv1.MessageRewindReview {
		t.Helper()
		res := new(sessionv1.MessageRewindReview)
		f.call(t, preview, f.owner, f.device, target, res, "")
		if !proto.Equal(res.GetTarget(), target) || res.GetMode() != "workspace" ||
			res.GetBeforeRunOrdinal() != 3 || res.GetExpectedTailOrdinal() != 3 ||
			res.GetExpectedTailRunId() != item.GetRunId() || res.GetExpectedLastEventSeq() != beforeSeq ||
			res.GetCheckpointId() != checkpoint.GetCheckpointId() || res.GetWorkspaceToken() == "" ||
			res.GetWorkspaceChangedFiles() != 1 || res.GetWorkspaceTurnCount() != 3 ||
			res.GetDraftText() != "" {
			t.Fatalf("workspace preview did not describe the exact checkpoint and preserve the conversation: %v", res)
		}
		return res
	}
	confirm := func(rev *sessionv1.MessageRewindReview, cmd string) *sessionv1.ApplyMessageRewindRequest {
		return &sessionv1.ApplyMessageRewindRequest{Target: rev.GetTarget(), CommandId: cmd,
			BeforeRunOrdinal: rev.GetBeforeRunOrdinal(), ExpectedLastEventSeq: rev.GetExpectedLastEventSeq(),
			ExpectedTailRunId: rev.GetExpectedTailRunId(), ExpectedTailOrdinal: rev.GetExpectedTailOrdinal(),
			ExpectedCheckpointId: rev.GetCheckpointId(), ExpectedWorkspaceToken: rev.GetWorkspaceToken()}
	}

	abandoned := review()
	assertFiles(current, initialExtra, index)
	assertHistory(beforeSeq)
	write(untracked, newExtra)
	f.call(t, apply, f.owner, f.device, confirm(abandoned, "rewind-workspace-stale-untracked"), nil, "failed_precondition")
	assertFiles(current, newExtra, index)
	assertHistory(beforeSeq)
	beforeStage := review()
	if beforeStage.GetWorkspaceToken() == abandoned.GetWorkspaceToken() {
		t.Fatal("the workspace token did not bind changed untracked file bytes")
	}
	git("add", "--", tracked)
	staged := read(indexPath)
	if bytes.Equal(staged, index) {
		t.Fatal("the stale staging fixture did not change the index")
	}
	f.call(t, apply, f.owner, f.device, confirm(beforeStage, "rewind-workspace-stale-staged"), nil, "failed_precondition")
	f.call(t, preview, f.owner, f.device, target, nil, "failed_precondition")
	assertFiles(current, newExtra, staged)
	assertHistory(beforeSeq)
	git("reset", "--quiet", "HEAD", "--", tracked)
	index = read(indexPath)
	fresh := review()
	request := confirm(fresh, "rewind-workspace-confirmed")
	f.call(t, apply, identity.OwnerID([]byte("wrong workspace")), f.device, request, nil, "failed_precondition")
	f.call(t, apply, f.owner, identity.Fingerprint([]byte("wrong device")), request, nil, "failed_precondition")
	assertFiles(current, newExtra, index)
	assertHistory(beforeSeq)

	applied := new(sessionv1.ApplyMessageRewindResponse)
	f.call(t, apply, f.owner, f.device, request, applied, "")
	session := applied.GetSession()
	afterSeq := session.GetProgress().GetLastEventSeq()
	if !proto.Equal(applied.GetReview(), fresh) || applied.GetReview().GetDraftText() != "" ||
		session.GetSessionId() != id || session.GetMachineId() != f.machine ||
		session.GetWorkspaceStrategy().GetWorktreePath() != folder ||
		session.GetProgress().GetTurnCount() != 3 || afterSeq <= beforeSeq {
		t.Fatalf("wrong workspace recovery receipt: %v", applied)
	}
	assertFiles(snapshot, newExtra, index)
	assertHistory(afterSeq)

	newer := []byte("The owner's work after the first apply.\n")
	write(tracked, newer)
	replayed := new(sessionv1.ApplyMessageRewindResponse)
	f.call(t, apply, f.owner, f.device, request, replayed, "")
	if !proto.Equal(applied, replayed) {
		t.Fatal("same workspace recovery command did not return the original receipt")
	}
	assertFiles(newer, newExtra, index)
	assertHistory(afterSeq)
}

func verifyAndroidCombinedMessageRewind(t *testing.T, f androidRewindFixture, repo string) {
	t.Helper()
	const (
		preview = "AndroidPreviewMessageRewind"
		apply   = "AndroidApplyMessageRewind"
		prefix1 = "say retain the first prompt"
		prefix2 = "say retain the second prompt"
		subject = "say combined replay starts here — 原提示词保持原样"
		later   = "say complete this newer turn before confirming"
	)
	id := f.start(t, "rewind-combined-start", prefix1)
	first := f.settled(t, id, 1, true)
	folder := first.GetSession().GetWorkspaceStrategy().GetWorktreePath()
	if folder == "" || folder == repo ||
		first.GetSession().GetWorkspaceStrategy().GetMode() != identityv1.Workspace_WORKSPACE_WORKTREE {
		t.Fatal("combined recovery must use a fresh isolated worktree")
	}
	path := filepath.Join(folder, "README.md")
	write := func(data []byte) {
		t.Helper()
		if err := os.WriteFile(path, data, 0o600); err != nil {
			t.Fatal(err)
		}
	}
	assertFile := func(want []byte) {
		t.Helper()
		if got, err := os.ReadFile(path); err != nil || !bytes.Equal(got, want) {
			t.Fatalf("combined recovery changed the wrong file bytes: %v", err)
		}
	}
	checkpointBytes := []byte("Exact combined restore point, from the second turn.\n原样\n")
	write(checkpointBytes)
	f.dispatch(t, id, "rewind-combined-second", prefix2)
	second := f.settled(t, id, 2, true)
	checkpoint := androidRewindCheckpoint(second, 2)
	if checkpoint.GetGitTreeOid() == androidRewindCheckpoint(first, 1).GetGitTreeOid() {
		t.Fatal("combined restore requires a checkpoint distinct from the earlier history")
	}
	current := []byte("The tracked file after the exact checkpoint.\n")
	write(current)
	f.dispatch(t, id, "rewind-combined-third", subject)
	third := f.settled(t, id, 3, true)
	var selected *sessionv1.TurnItem
	for _, row := range third.GetItems() {
		if row.GetKind() == sessionv1.TurnItemKind_TURN_ITEM_KIND_USER_MESSAGE && row.GetText() == subject {
			selected = row
			break
		}
	}
	if selected == nil || androidRewindCheckpoint(third, 3).GetGitTreeOid() == checkpoint.GetGitTreeOid() {
		t.Fatal("combined recovery fixture lacks its exact message or distinct later file content")
	}
	target := &sessionv1.MessageRewindTarget{MachineId: f.machine, SessionId: id, ItemId: selected.GetItemId(),
		RunId: selected.GetRunId(), ItemSeq: selected.GetSeq(), Mode: "both"}
	review := func(state *sessionv1.SessionProjection) *sessionv1.MessageRewindReview {
		t.Helper()
		r := new(sessionv1.MessageRewindReview)
		f.call(t, preview, f.owner, f.device, target, r, "")
		p := state.GetSession().GetProgress()
		tail := state.GetRuns()[len(state.GetRuns())-1]
		if r.GetMode() != "both" || !proto.Equal(r.GetTarget(), target) ||
			r.GetBeforeRunOrdinal() != 3 || r.GetDraftText() != subject ||
			r.GetExpectedLastEventSeq() != p.GetLastEventSeq() || r.GetExpectedTailRunId() != tail.GetRunId() ||
			r.GetExpectedTailOrdinal() != tail.GetOrdinal() || r.GetLaterRunCount() != p.GetTurnCount()-3 ||
			r.GetCheckpointId() != checkpoint.GetCheckpointId() || r.GetWorkspaceToken() == "" ||
			r.GetWorkspaceChangedFiles() != 1 || r.GetWorkspaceTurnCount() != p.GetTurnCount() {
			t.Fatalf("combined preview does not bind the exact message, history, and preceding checkpoint: %v", r)
		}
		return r
	}
	confirm := func(r *sessionv1.MessageRewindReview, command string) *sessionv1.ApplyMessageRewindRequest {
		digest := sha256.Sum256([]byte(r.GetDraftText()))
		return &sessionv1.ApplyMessageRewindRequest{Target: r.GetTarget(), CommandId: command,
			BeforeRunOrdinal: r.GetBeforeRunOrdinal(), ExpectedLastEventSeq: r.GetExpectedLastEventSeq(),
			ExpectedTailRunId: r.GetExpectedTailRunId(), ExpectedTailOrdinal: r.GetExpectedTailOrdinal(),
			ExpectedCheckpointId: r.GetCheckpointId(), ExpectedWorkspaceToken: r.GetWorkspaceToken(),
			ExpectedDraftSha256: hex.EncodeToString(digest[:])}
	}
	assertUnchanged := func(state *sessionv1.SessionProjection, content []byte, starts, rewinds int) {
		t.Helper()
		assertFile(content)
		after := f.fetch(t, id)
		if !proto.Equal(state.GetSession().GetProgress(), after.GetSession().GetProgress()) ||
			f.driver.StartCount() != starts || f.driver.RewindCount() != rewinds ||
			len(state.GetRuns()) != len(after.GetRuns()) || len(state.GetItems()) != len(after.GetItems()) {
			t.Fatal("a rejected combined confirmation changed the history or invoked the provider")
		}
		for i, run := range state.GetRuns() {
			if !proto.Equal(after.GetRuns()[i], run) {
				t.Fatalf("a rejected combined confirmation changed run %s", run.GetRunId())
			}
		}
		for i, item := range state.GetItems() {
			if !proto.Equal(after.GetItems()[i], item) {
				t.Fatalf("a rejected combined confirmation changed item %s", item.GetItemId())
			}
		}
	}

	oldWorkspace := review(third)
	newWork := []byte("A newer tracked edit must survive a stale combined confirmation.\n")
	write(newWork)
	starts, rewinds := f.driver.StartCount(), f.driver.RewindCount()
	f.call(t, apply, f.owner, f.device, confirm(oldWorkspace, "rewind-combined-stale-files"), nil, "failed_precondition")
	assertUnchanged(third, newWork, starts, rewinds)
	oldHistory := review(third)
	if oldHistory.GetWorkspaceToken() == oldWorkspace.GetWorkspaceToken() {
		t.Fatal("tracked content changes did not invalidate the combined workspace proof")
	}
	f.dispatch(t, id, "rewind-combined-fourth", later)
	fourth := f.settled(t, id, 4, true)
	starts, rewinds = f.driver.StartCount(), f.driver.RewindCount()
	f.call(t, apply, f.owner, f.device, confirm(oldHistory, "rewind-combined-stale-history"), nil, "failed_precondition")
	assertUnchanged(fourth, newWork, starts, rewinds)

	fresh := review(fourth)
	request := confirm(fresh, "rewind-combined-confirmed")
	badDigest := proto.Clone(request).(*sessionv1.ApplyMessageRewindRequest)
	badDigest.ExpectedDraftSha256 = strings.Repeat("0", 64)
	f.call(t, apply, f.owner, f.device, badDigest, nil, "failed_precondition")
	assertUnchanged(fourth, newWork, starts, rewinds)

	applied := new(sessionv1.ApplyMessageRewindResponse)
	f.call(t, apply, f.owner, f.device, request, applied, "")
	s := applied.GetSession()
	afterSeq := s.GetProgress().GetLastEventSeq()
	if !proto.Equal(applied.GetReview(), fresh) || applied.GetReview().GetDraftText() != subject ||
		s.GetSessionId() != id || s.GetMachineId() != f.machine ||
		s.GetWorkspaceStrategy().GetWorktreePath() != folder ||
		s.GetProgress().GetTurnCount() != 2 || afterSeq <= fresh.GetExpectedLastEventSeq() {
		t.Fatalf("combined recovery did not return the exact restored boundary and draft: %v", applied)
	}
	assertFile(checkpointBytes)
	assertPrefix := func() {
		t.Helper()
		after := f.fetch(t, id)
		session := after.GetSession()
		if session.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_IDLE || session.GetActiveRunId() != "" ||
			session.GetQueuedRunCount() != 0 || session.GetProgress().GetTurnCount() != 2 ||
			session.GetProgress().GetLastEventSeq() != afterSeq || f.driver.StartCount() != starts {
			t.Fatal("combined recovery started or queued a coding run")
		}
		var kept []*sessionv1.TurnItem
		for _, row := range after.GetItems() {
			if row.GetKind() == sessionv1.TurnItemKind_TURN_ITEM_KIND_USER_MESSAGE {
				kept = append(kept, row)
			}
		}
		if len(kept) != 2 || kept[0].GetRunId() != second.GetRuns()[0].GetRunId() || kept[0].GetText() != prefix1 ||
			kept[1].GetRunId() != second.GetRuns()[1].GetRunId() || kept[1].GetText() != prefix2 {
			t.Fatal("combined rewind did not leave exactly the reviewed prefix, or it redispatched the selected draft")
		}
	}
	assertPrefix()
	rewinds = f.driver.RewindCount()
	newEdit := []byte("A local edit made after the first successful confirmation.\n")
	write(newEdit)
	replay := new(sessionv1.ApplyMessageRewindResponse)
	f.call(t, apply, f.owner, f.device, request, replay, "")
	if !proto.Equal(applied, replay) || f.driver.RewindCount() != rewinds {
		t.Fatal("combined replay did not return the original receipt without a second provider rewind")
	}
	assertFile(newEdit)
	assertPrefix()
}
