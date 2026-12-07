package mobile

import (
	"bytes"
	"os"
	"path/filepath"
	"testing"
	"time"

	"google.golang.org/protobuf/proto"

	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/pkg/identity"
)

// Through the Android JSON boundary and real TLS relay, a stop approval
// targets one running turn and never applies a rewind to the selected message.
func verifyAndroidRunningMessageRewindStop(t *testing.T, f androidRewindFixture, repo string) {
	t.Helper()
	const (
		previewStop = "AndroidPreviewMessageRewindStop"
		requestStop = "AndroidRequestMessageRewindStop"
		preview     = "AndroidPreviewMessageRewind"
		subject     = "say preserve this prompt — 原样"
	)
	id := f.start(t, "rewind-stop-start", subject)
	first := f.settled(t, id, 1, false)
	folder := first.GetSession().GetWorkspaceStrategy().GetWorktreePath()
	if folder == "" || folder == repo {
		t.Fatal("the stop fixture must use an isolated worktree")
	}
	var target *sessionv1.MessageRewindTarget
	for _, row := range first.GetItems() {
		if row.GetKind() == sessionv1.TurnItemKind_TURN_ITEM_KIND_USER_MESSAGE && row.GetText() == subject {
			target = &sessionv1.MessageRewindTarget{MachineId: f.machine, SessionId: id, ItemId: row.GetItemId(),
				RunId: row.GetRunId(), ItemSeq: row.GetSeq()}
			break
		}
	}
	if target == nil || target.GetItemId() == "" || target.GetRunId() == "" || target.GetItemSeq() == 0 {
		t.Fatal("cannot select the first owner prompt")
	}
	file := filepath.Join(folder, "README.md")
	wantFile := []byte("Edits still in the worktree after stopping.\r\n原样\r\n")
	if err := os.WriteFile(file, wantFile, 0o600); err != nil {
		t.Fatal(err)
	}
	assertFiles := func() {
		t.Helper()
		got, err := os.ReadFile(file)
		if err != nil || !bytes.Equal(got, wantFile) {
			t.Fatalf("a stop or an unconfirmed rewind changed the owner's file: %v", err)
		}
	}
	call := func(method string, request, response proto.Message, wantCode string) {
		t.Helper()
		f.call(t, method, f.owner, f.device, request, response, wantCode)
	}
	fetchUntil := func(what string, matches func(*sessionv1.SessionProjection) bool) *sessionv1.SessionProjection {
		t.Helper()
		for {
			p := f.fetch(t, id)
			if matches(p) {
				return p
			}
			select {
			case <-f.ctx.Done():
				t.Fatalf("did not observe %s: %v", what, p.GetSession())
			case <-time.After(50 * time.Millisecond):
			}
		}
	}
	reviewActive := func(marker string, ordinal uint32) *sessionv1.MessageRewindStopReview {
		t.Helper()
		p := fetchUntil(marker, func(p *sessionv1.SessionProjection) bool {
			activeID := p.GetSession().GetActiveRunId()
			if activeID == "" || p.GetSession().GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_RUNNING {
				return false
			}
			// The provider's marker proves StartTurn attached; the session
			// publishes RUNNING before its stream is actually available.
			for _, row := range p.GetItems() {
				if row.GetRunId() == activeID && row.GetKind() == sessionv1.TurnItemKind_TURN_ITEM_KIND_ASSISTANT_MESSAGE &&
					row.GetText() == marker {
					return true
				}
			}
			return false
		})
		activeID := p.GetSession().GetActiveRunId()
		var review sessionv1.MessageRewindStopReview
		call(previewStop, &sessionv1.PreviewMessageRewindStopRequest{Target: target, ActiveRunId: activeID}, &review, "")
		if !proto.Equal(review.GetTarget(), target) || review.GetActiveRunId() != activeID ||
			review.GetActiveRunOrdinal() != ordinal ||
			review.GetExpectedLastEventSeq() < p.GetSession().GetProgress().GetLastEventSeq() ||
			review.GetExpectedLastEventSeq() == 0 {
			t.Fatalf("the stop review did not bind the displayed message and active turn: %v", &review)
		}
		return &review
	}

	f.dispatch(t, id, "rewind-stop-finish-first", "say first active marker\nsleep 4s\nsay actually completed")
	firstReview := reviewActive("first active marker", 2)
	completed := f.settled(t, id, 2, false)
	f.dispatch(t, id, "rewind-stop-replacement", "say replacement marker\nhang")
	currentReview := reviewActive("replacement marker", 3)
	if currentReview.GetActiveRunId() == firstReview.GetActiveRunId() {
		t.Fatal("the fixture did not start a distinct replacement run")
	}
	starts, rewinds := f.driver.StartCount(), f.driver.RewindCount()
	stale := &sessionv1.RequestMessageRewindStopRequest{Review: firstReview, CommandId: "rewind-stop-stale-active"}
	confirm := &sessionv1.RequestMessageRewindStopRequest{Review: currentReview, CommandId: "rewind-stop-current-active"}
	call(requestStop, stale, nil, "failed_precondition")
	staleRevision := proto.Clone(confirm).(*sessionv1.RequestMessageRewindStopRequest)
	staleRevision.Review.ExpectedLastEventSeq--
	call(requestStop, staleRevision, nil, "failed_precondition")
	otherDevice := identity.Fingerprint([]byte("another stop fixture device"))
	f.call(t, requestStop, f.owner, otherDevice, confirm, nil, "failed_precondition")
	call(preview, target, nil, "failed_precondition")
	active := f.fetch(t, id).GetSession()
	if active.GetActiveRunId() != currentReview.GetActiveRunId() ||
		active.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_RUNNING || active.GetQueuedRunCount() != 0 ||
		active.GetQueueHeld() || active.GetProgress().GetLastEventSeq() != currentReview.GetExpectedLastEventSeq() {
		t.Fatal("a stale approval, another device, or a rewind preview mutated the replacement run")
	}
	assertFiles()

	var receipt, replay sessionv1.RequestMessageRewindStopResponse
	call(requestStop, confirm, &receipt, "")
	if !receipt.GetStopRequested() || !proto.Equal(receipt.GetReview(), currentReview) {
		t.Fatalf("the stop acknowledgment did not echo the exact review: %v", &receipt)
	}
	after := fetchUntil("the exact stopped run to settle", func(p *sessionv1.SessionProjection) bool {
		return p.GetSession().GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_IDLE && p.GetSession().GetActiveRunId() == ""
	})
	call(requestStop, confirm, &replay, "")
	settled := f.fetch(t, id)
	runs := settled.GetRuns()
	progress := settled.GetSession().GetProgress()
	if !proto.Equal(&receipt, &replay) || !proto.Equal(after, settled) || len(runs) != 3 ||
		progress.GetTurnCount() != 3 || progress.GetLastEventSeq() <= currentReview.GetExpectedLastEventSeq() ||
		!settled.GetSession().GetQueueHeld() || settled.GetSession().GetQueuedRunCount() != 0 ||
		runs[2].GetRunId() != currentReview.GetActiveRunId() ||
		runs[2].GetStatus() != sessionv1.RunStatus_RUN_STATUS_INTERRUPTED ||
		f.driver.StartCount() != starts || f.driver.RewindCount() != rewinds {
		t.Fatalf("stop was not confined to the reviewed turn: %v", settled.GetSession())
	}
	for i, run := range completed.GetRuns() {
		if !proto.Equal(runs[i], run) {
			t.Fatalf("stop changed completed run %d", run.GetOrdinal())
		}
	}
	var rewindReview sessionv1.MessageRewindReview
	call(preview, target, &rewindReview, "")
	if rewindReview.GetDraftText() != subject || rewindReview.GetBeforeRunOrdinal() != 1 ||
		rewindReview.GetExpectedLastEventSeq() != progress.GetLastEventSeq() ||
		rewindReview.GetExpectedTailRunId() != currentReview.GetActiveRunId() ||
		!proto.Equal(settled, f.fetch(t, id)) {
		t.Fatalf("fresh rewind review changed history or did not preserve the original prompt: %v", &rewindReview)
	}
	assertFiles()
}
