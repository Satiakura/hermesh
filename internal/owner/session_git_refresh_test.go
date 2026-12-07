package owner

import (
	"testing"

	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"google.golang.org/protobuf/proto"
)

func TestAndroidGitRefreshMergesOnlyUnchangedGit(t *testing.T) {
	before := &sessionv1.Session{SessionId: "test-session", MachineId: "test-machine", Title: "Earlier title",
		Status: sessionv1.SessionStatus_SESSION_STATUS_IDLE, GitStatus: &sessionv1.GitStatus{Branch: "topic"}}
	reply := proto.CloneOf(before)
	reply.GitStatus.DirtyFiles = 1
	current := proto.CloneOf(before)
	current.Title = "New title"
	if !applyRefreshedGit(current, before, reply) || current.GetGitStatus().GetDirtyFiles() != 1 || current.GetTitle() != "New title" {
		t.Fatal("refresh overwrote unrelated metadata or discarded the updated Git status")
	}
	current.GitStatus.DirtyFiles = 2
	if applyRefreshedGit(current, before, reply) || current.GetGitStatus().GetDirtyFiles() != 2 {
		t.Fatal("late refresh overwrote newer Git status")
	}
	current.GitStatus = proto.CloneOf(before.GitStatus)
	current.ActiveRunId = "new-run"
	if applyRefreshedGit(current, before, reply) {
		t.Fatal("late refresh modified a running session")
	}
}
