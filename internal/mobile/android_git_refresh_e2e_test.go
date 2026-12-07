package mobile

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/session/v1/sessionv1connect"
	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"
)

// Refresh a real, registered worktree through the same paired TLS path as
// Android. The repository has no remote, so the fixture never contacts a VCS provider.
func verifyAndroidRefreshGitStatusScoped(t *testing.T, core *Core, session *sessionv1.Session) {
	t.Helper()
	var profile localv1.GetStatusResponse
	if err := androidTestJSONCall(core, "GetStatus", &localv1.GetStatusRequest{}, &profile); err != nil {
		t.Fatal(err)
	}
	t.Run("ReconnectScope", func(t *testing.T) {
		for _, tc := range []struct{ owner, device, code string }{
			{"o_" + strings.Repeat("z", 24), profile.GetDeviceKeyId(), "failed_precondition"},
			{profile.GetOwnerId(), strings.Repeat("z", 52), "failed_precondition"},
			{profile.GetOwnerId(), "", "invalid_argument"},
		} {
			wire, _ := json.Marshal(map[string]string{"ownerId": tc.owner, "deviceKeyId": tc.device})
			if result, code, _ := core.InvokeUnaryJSON("AndroidReconnectSessionGit", wire, time.Second); code != tc.code || len(result) != 0 {
				t.Fatalf("reconnect admitted a wrong scope: code=%q response=%q; want %q", code, result, tc.code)
			}
		}
	})
	id, machine := session.GetSessionId(), session.GetMachineId()
	checkout := session.GetWorkspaceStrategy().GetWorktreePath()
	if !filepath.IsAbs(checkout) || filepath.Base(checkout) != id ||
		session.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_IDLE {
		t.Fatalf("expected an idle managed worktree, got %v", session)
	}
	exact := &sessionv1.RefreshGitStatusRequest{MachineId: machine, SessionIds: []string{id}, SyncRemote: true, Force: true}
	invoke := func(t *testing.T, owner, device string, req *sessionv1.RefreshGitStatusRequest, want string) *sessionv1.RefreshGitStatusResponse {
		t.Helper()
		request, err := protojson.Marshal(req)
		if err != nil {
			t.Fatal(err)
		}
		wire, err := json.Marshal(map[string]any{"ownerId": owner, "deviceKeyId": device, "request": json.RawMessage(request)})
		if err != nil {
			t.Fatal(err)
		}
		payload, code, detail := core.InvokeUnaryJSON(sessionv1connect.SessionServiceRefreshGitStatusProcedure+"Scoped", wire, 10*time.Second)
		if code != want || want != "" && len(payload) != 0 {
			t.Fatalf("got %q (%s) with %d response bytes; want %q", code, detail, len(payload), want)
		}
		if want != "" {
			return nil
		}
		var response sessionv1.RefreshGitStatusResponse
		if err := protojson.Unmarshal(payload, &response); err != nil {
			t.Fatal(err)
		}
		return &response
	}
	ready := func() *sessionv1.Session {
		t.Helper()
		var response sessionv1.GetSessionResponse
		if err := androidTestJSONCall(core, sessionv1connect.SessionServiceGetSessionProcedure,
			&sessionv1.GetSessionRequest{MachineId: machine, SessionId: id, CachedOnly: true, Compact: true}, &response); err != nil {
			t.Fatal(err)
		}
		return response.GetProjection().GetSession()
	}
	if before := ready(); before.GetSessionId() != id || before.GetGitStatus().GetDirtyFiles() != 0 {
		t.Fatalf("expected clean cached test session, got %v", before)
	}
	file := filepath.Join(checkout, "android-refresh-git-fixture.txt")
	marker, err := os.OpenFile(file, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o600)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = os.Remove(file) })
	if _, err := marker.WriteString("visible after the scoped refresh\n"); err != nil {
		_ = marker.Close()
		t.Fatal(err)
	}
	if err := marker.Close(); err != nil {
		t.Fatal(err)
	}
	const notFound = "s_zzzzzzzz_00000000000000000000000000"
	prefixAt := strings.LastIndexByte(id, '_')
	routableButMissing := id[:prefixAt+1] + "00000000000000000000000000"
	for _, tc := range []struct {
		name, code string
		change     func(*string, *string, *sessionv1.RefreshGitStatusRequest)
	}{
		{"WrongOwner", "failed_precondition", func(o, _ *string, _ *sessionv1.RefreshGitStatusRequest) { *o = "o_" + strings.Repeat("z", 24) }},
		{"WrongDevice", "failed_precondition", func(_, d *string, _ *sessionv1.RefreshGitStatusRequest) { *d = strings.Repeat("z", 52) }},
		{"WrongMachine", "failed_precondition", func(_, _ *string, r *sessionv1.RefreshGitStatusRequest) {
			r.MachineId = "m_" + strings.Repeat("z", 24)
		}},
		{"MissingMachine", "invalid_argument", func(_, _ *string, r *sessionv1.RefreshGitStatusRequest) { r.MachineId = "" }},
		{"MissingSessions", "invalid_argument", func(_, _ *string, r *sessionv1.RefreshGitStatusRequest) { r.SessionIds = nil }},
		{"DuplicateSession", "invalid_argument", func(_, _ *string, r *sessionv1.RefreshGitStatusRequest) {
			r.SessionIds = append(r.SessionIds, id)
		}},
		{"BudgetExceeded", "invalid_argument", func(_, _ *string, r *sessionv1.RefreshGitStatusRequest) {
			r.SessionIds = make([]string, 21)
		}},
		{"UnknownSession", "failed_precondition", func(_, _ *string, r *sessionv1.RefreshGitStatusRequest) {
			r.SessionIds = append(r.SessionIds, notFound)
		}},
		{"RoutableButUnknownSession", "failed_precondition", func(_, _ *string, r *sessionv1.RefreshGitStatusRequest) {
			r.SessionIds = append(r.SessionIds, routableButMissing)
		}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			owner, device := profile.GetOwnerId(), profile.GetDeviceKeyId()
			target := proto.CloneOf(exact)
			tc.change(&owner, &device, target)
			invoke(t, owner, device, target, tc.code)
		})
	}
	if before := ready(); before.GetGitStatus().GetDirtyFiles() != 0 {
		t.Fatal("a rejected request refreshed part of its batch")
	}

	current := func(req *sessionv1.RefreshGitStatusRequest) *sessionv1.GitStatus {
		t.Helper()
		res := invoke(t, profile.GetOwnerId(), profile.GetDeviceKeyId(), req, "")
		if len(res.GetSessions()) != 1 {
			t.Fatalf("expected one scoped session, got %v", res)
		}
		got := res.GetSessions()[0]
		if got.GetSessionId() != id || got.GetMachineId() != machine || got.GetProjectId() != session.GetProjectId() {
			t.Fatalf("refresh changed the selected machine/session/project: %v", got)
		}
		return got.GetGitStatus()
	}
	if got := current(exact); got.GetState() != sessionv1.GitState_GIT_STATE_DIRTY || got.GetDirtyFiles() != 1 ||
		got.GetBranch() != session.GetWorkspaceStrategy().GetBranch() {
		t.Fatalf("the paired machine did not report the actual uncommitted file: %v", got)
	}
	if cached := ready().GetGitStatus(); cached.GetState() != sessionv1.GitState_GIT_STATE_DIRTY || cached.GetDirtyFiles() != 1 {
		t.Fatalf("the refreshed status did not reach Android's cached projection: %v", cached)
	}
	if err := os.Remove(file); err != nil {
		t.Fatal(err)
	}
	ambient := proto.CloneOf(exact)
	ambient.SyncRemote, ambient.Force = false, false
	if got := current(ambient); got == nil || got.GetState() == sessionv1.GitState_GIT_STATE_DIRTY || got.GetDirtyFiles() != 0 {
		t.Fatalf("removing the file did not clear the refreshed Git state: %v", got)
	}
}
