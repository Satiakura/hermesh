package kernel

import (
	"context"
	"testing"
	"time"

	"connectrpc.com/connect"
	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"google.golang.org/protobuf/proto"
)

func TestReviewedArchiveRejectsStaleStateAndRestoresExactGeneration(t *testing.T) {
	ctx := context.Background()
	eng, _, _ := openTestEngine(t, t.TempDir(), time.Minute)
	defer eng.Close()
	owner := OwnerPrincipal("owner_device", "Owner")
	if err := eng.SyncWorkspace("demo", initGitProject(t), "main", identityv1.Workspace_WORKSPACE_WORKTREE, "", nil); err != nil {
		t.Fatal(err)
	}
	initial := startMessageRewindSession(t, eng, owner, "demo").GetSession()
	sid, mid := initial.GetSessionId(), initial.GetMachineId()
	read := func() *sessionv1.Session {
		t.Helper()
		s, err := eng.GetSessionRecord(ctx, owner, sid)
		if err != nil {
			t.Fatal(err)
		}
		return s
	}
	request := func(cmd string, row *sessionv1.Session, archive bool) *sessionv1.UpdateSessionRequest {
		req := &sessionv1.UpdateSessionRequest{MachineId: mid, SessionId: sid, CommandId: cmd, HasArchived: true, Archived: archive,
			ArchiveReview: SessionArchiveReview(row)}
		if archive {
			req.ArchiveGraceSeconds = 60
		}
		return req
	}
	update := func(req *sessionv1.UpdateSessionRequest) *sessionv1.Session {
		t.Helper()
		res, err := eng.UpdateSession(ctx, owner, req)
		if err != nil {
			t.Fatal(err)
		}
		return res.GetSession()
	}
	old := request("stale", read(), true)
	update(&sessionv1.UpdateSessionRequest{SessionId: sid, Title: "Changed since review"})
	if _, err := eng.UpdateSession(ctx, owner, old); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("stale review: %v", err)
	}
	fresh := request("archive", read(), true)
	archived := update(fresh)
	if archived.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_ARCHIVED ||
		archived.GetWorkspaceStrategy().GetArchiveCleanupNotBefore().AsTime().Sub(archived.GetArchivedAt().AsTime()) != time.Minute {
		t.Fatalf("archive did not persist its cleanup grace: %+v", archived)
	}
	eng.runArchiveCleanup(sid)
	if !read().GetWorkspaceStrategy().GetArchiveCleanupPending() {
		t.Fatal("early cleanup discarded the undo grace")
	}
	if got := update(fresh); !proto.Equal(archived, got) {
		t.Fatal("exact command replay changed the receipt")
	}
	other := proto.Clone(fresh).(*sessionv1.UpdateSessionRequest)
	other.SessionId += "_another"
	if _, err := eng.UpdateSession(ctx, owner, other); connect.CodeOf(err) != connect.CodeInvalidArgument {
		t.Fatalf("cross-session receipt replay: %v", err)
	}
	if _, err := eng.UpdateSession(ctx, OwnerPrincipal("another_owner", "Owner"), fresh); connect.CodeOf(err) != connect.CodeInvalidArgument {
		t.Fatalf("cross-owner receipt replay: %v", err)
	}

	undo := request("undo", archived, false)
	update(&sessionv1.UpdateSessionRequest{SessionId: sid, Title: "Renamed while archived"})
	restored := update(undo)
	if restored.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_IDLE || restored.GetTitle() != "Renamed while archived" {
		t.Fatalf("restore changed unrelated fields: %+v", restored)
	}
	newer := update(request("rearchive", read(), true))
	obsolete := request("obsolete-undo", archived, false)
	if _, err := eng.UpdateSession(ctx, owner, obsolete); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("old restore request changed a newer archive: %v", err)
	}
	if !proto.Equal(read().GetArchivedAt(), newer.GetArchivedAt()) {
		t.Fatal("newer archive generation was overwritten")
	}
}
