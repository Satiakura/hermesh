package mobile

import (
	"os"
	"path/filepath"
	"testing"
	"time"

	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
)

// The Android undo action must cancel remote worktree cleanup, not just
// restore a label. The Git session is created by the caller's test fixture.
func verifyAndroidArchiveGrace(t *testing.T, core *Core, machineID, sessionID, worktreePath string) {
	t.Helper()
	const service = "/hermesh.session.v1.SessionService/"
	const content = "cache survives a remote archive undo"
	cache := filepath.Join(worktreePath, "node_modules", "android-fixture", "cache.txt")
	if err := os.MkdirAll(filepath.Dir(cache), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(cache, []byte(content), 0o644); err != nil {
		t.Fatal(err)
	}
	archive := func(command string, archived bool, grace uint32) *sessionv1.Session {
		t.Helper()
		var reply sessionv1.UpdateSessionResponse
		if err := androidTestJSONCall(core, service+"UpdateSession", &sessionv1.UpdateSessionRequest{
			MachineId: machineID, SessionId: sessionID, CommandId: command, HasArchived: true,
			Archived: archived, ArchiveGraceSeconds: grace,
		}, &reply); err != nil {
			t.Fatal(err)
		}
		return reply.GetSession()
	}
	const grace = 6
	archived := archive("android-fixture-archive-grace", true, grace)
	cleanupAfter := time.Now().Add(grace*time.Second + 250*time.Millisecond)
	if archived.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_ARCHIVED ||
		!archived.GetWorkspaceStrategy().GetArchiveCleanupPending() {
		t.Fatalf("archive did not defer cleanup for Android's undo: %v", archived)
	}
	unarchived := archive("android-fixture-archive-undo", false, 0)
	if unarchived.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_IDLE ||
		unarchived.GetWorkspaceStrategy().GetArchiveCleanupPending() {
		t.Fatalf("undo did not clear the remote worktree cleanup: %v", unarchived)
	}
	time.Sleep(time.Until(cleanupAfter))
	if data, err := os.ReadFile(cache); err != nil || string(data) != content {
		t.Fatalf("the archived worktree lost a cache after undo: %q, %v", data, err)
	}
	var reply sessionv1.GetSessionResponse
	if err := androidTestJSONCall(core, service+"GetSession", &sessionv1.GetSessionRequest{
		MachineId: machineID, SessionId: sessionID, Compact: true,
	}, &reply); err != nil {
		t.Fatal(err)
	}
	reopened := reply.GetProjection().GetSession()
	if reply.GetFromCache() || reopened.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_IDLE ||
		reopened.GetWorkspaceStrategy().GetArchiveCleanupPending() {
		t.Fatalf("the remote session did not stay unarchived after the grace period: %v", &reply)
	}
}
