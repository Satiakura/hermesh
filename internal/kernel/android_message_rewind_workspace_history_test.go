package kernel

import (
	"strings"
	"testing"

	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
)

func TestAndroidMessageRewindWorkspaceHistoryRequiresExactSessionTail(t *testing.T) {
	review := &AndroidMessageRewindReview{
		Target: AndroidMessageRewindTarget{SessionID: "session"}, ExpectedTailOrdinal: 3, ExpectedTailRunID: "tail",
	}
	checkpoint := func(id, session, run, tree string, ordinal uint32) *sessionv1.Checkpoint {
		return &sessionv1.Checkpoint{CheckpointId: id, SessionId: session, RunId: run, RunOrdinal: ordinal, GitTreeOid: tree}
	}
	beforeTree, tailTree := strings.Repeat("a", 40), strings.Repeat("f", 64)
	baseline := checkpoint("base", "session", "", beforeTree, 0)
	latest := checkpoint("latest", "session", "tail", tailTree, 3)
	mid := checkpoint("mid", "session", "mid", beforeTree, 2)
	if got := messageRewindWorkspaceHistory([]*sessionv1.Checkpoint{latest, mid, baseline}, review); got.BaselineTree != beforeTree || got.LatestTree != tailTree {
		t.Fatalf("exact retained provenance rejected: %+v", got)
	}
	for name, points := range map[string][]*sessionv1.Checkpoint{
		"no baseline":      {latest, mid},
		"no exact tail":    {baseline, mid},
		"ambiguous base":   {latest, baseline, baseline},
		"ambiguous tail":   {latest, latest, baseline},
		"replacement run":  {baseline, checkpoint("latest", "session", "other", tailTree, 3)},
		"foreign baseline": {checkpoint("base", "other", "", beforeTree, 0), latest},
		"foreign tail":     {baseline, checkpoint("latest", "other", "tail", tailTree, 3)},
		"non-object token": {baseline, checkpoint("latest", "session", "tail", "HEAD", 3)},
	} {
		if got := messageRewindWorkspaceHistory(points, review); got.BaselineTree != "" || got.LatestTree != "" {
			t.Errorf("%s served as untracked-removal provenance: %+v", name, got)
		}
	}
}
