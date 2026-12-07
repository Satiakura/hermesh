package owner

import (
	"testing"

	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
)

func TestAndroidMessageRewindFileBreakdownRejectsChangedOrUnreviewedEffects(t *testing.T) {
	replacement := &sessionv1.WorkspaceRewindFileChanges{ReplacedFiles: 2}
	expanded := &sessionv1.WorkspaceRewindFileChanges{ReplacedFiles: 1, RestoredFiles: 1}
	removeReviewed := &sessionv1.WorkspaceRewindFileChanges{RemovedFiles: 1, RemovedPaths: []string{"notes/previous.txt"}}
	removeOther := &sessionv1.WorkspaceRewindFileChanges{RemovedFiles: 1, RemovedPaths: []string{"notes/other.txt"}}
	for _, c := range []struct {
		expected, received *sessionv1.WorkspaceRewindFileChanges
		valid              bool
	}{
		{nil, nil, true},         // Older modified-only host.
		{nil, replacement, true}, // Older client on a current host.
		{nil, expanded, false},   // No implicit approval of an added file.
		{nil, removeReviewed, false},
		{expanded, expanded, true},
		{removeReviewed, removeReviewed, true},
		{removeReviewed, removeOther, false}, // A different path with the same count.
		{expanded, replacement, false},       // Same total but different consequences.
		{expanded, nil, false},               // Missing receipt must not downgrade the review.
	} {
		if exactAndroidRewindFileChanges(c.expected, c.received) != c.valid {
			t.Errorf("unexpected receipt admission for %v / %v", c.expected, c.received)
		}
	}
	target := &sessionv1.MessageRewindTarget{Mode: "workspace", MachineId: "machine", SessionId: "session",
		ItemId: "item", RunId: "run", ItemSeq: 1}
	review := &sessionv1.MessageRewindReview{
		Target: target, Mode: "workspace", BeforeRunOrdinal: 1, ExpectedTailRunId: "run", ExpectedTailOrdinal: 1,
		ExpectedLastEventSeq: 3, CheckpointId: "checkpoint", WorkspaceToken: "token", WorkspaceTurnCount: 1,
		WorkspaceChangedFiles: 2, WorkspaceFileChanges: expanded,
	}
	if !exactAndroidMessageRewindReview(target, review) {
		t.Fatal("exact detailed preview rejected")
	}
	review.WorkspaceChangedFiles = 1
	if exactAndroidMessageRewindReview(target, review) {
		t.Fatal("preview category sum did not match its total")
	}
	review.WorkspaceFileChanges = removeReviewed
	if !exactAndroidMessageRewindReview(target, review) {
		t.Fatal("preview with an exact removal path was rejected")
	}
	for _, changes := range []*sessionv1.WorkspaceRewindFileChanges{
		{RemovedFiles: 1},
		{RemovedFiles: 1, RemovedPaths: []string{"/outside"}},
		{RemovedFiles: 1, RemovedPaths: []string{"notes/\u202etxt.exe"}},
	} {
		review.WorkspaceFileChanges = changes
		if exactAndroidMessageRewindReview(target, review) {
			t.Errorf("preview accepted unsafe or missing file removal paths: %v", changes)
		}
	}
}
