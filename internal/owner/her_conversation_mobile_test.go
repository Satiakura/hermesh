package owner

import (
	"context"
	"path/filepath"
	"testing"
	"time"

	"connectrpc.com/connect"
	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	kstore "github.com/hermeshai/hermesh/internal/kernel/store"
	"github.com/hermeshai/hermesh/internal/machine"
	"github.com/hermeshai/hermesh/pkg/identity"
	"google.golang.org/protobuf/types/known/timestamppb"
)

// Use the real session store and its update/archive state machine. A coding
// task, a working Her task, and a previously archived task are sibling rows.
func TestAndroidHerConversationLifecycle(t *testing.T) {
	ctx := t.Context()
	d, err := Open(Config{DataDir: t.TempDir(), NoLocalMachine: true})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(d.Close)
	host, err := machine.Open(machine.Config{DataDir: filepath.Join(t.TempDir(), "host"),
		Discoverers: map[string]machine.AgentDiscoverer{}})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = host.Close() })
	key, err := identity.GenerateKey()
	if err != nil {
		t.Fatal(err)
	}
	mid, owner, device := host.MachineID(), identity.OwnerID(identity.MarshalPublicKey(key.Public())), identity.KeyID(key.Public())
	o := d.owner()
	o.mu.Lock()
	o.ownerID, o.rootPub, o.localMachine = owner, key.Public(), host
	o.mu.Unlock()
	t.Cleanup(func() {
		o.mu.Lock()
		o.localMachine = nil
		o.mu.Unlock()
	})
	const live, working, coding, saved = "her_ready", "her_working", "coding_secret", "her_saved"
	eng := host.Sessions()
	if eng == nil {
		t.Fatal("fixture machine did not open its session store")
	}
	if _, err := eng.Store().Mutate(func(tx *kstore.Tx) error {
		for _, s := range []struct {
			id, agent string
			status    sessionv1.SessionStatus
		}{
			{live, "her", sessionv1.SessionStatus_SESSION_STATUS_IDLE},
			{working, "her", sessionv1.SessionStatus_SESSION_STATUS_RUNNING},
			{coding, "codex", sessionv1.SessionStatus_SESSION_STATUS_ARCHIVED},
			{saved, "her", sessionv1.SessionStatus_SESSION_STATUS_ARCHIVED},
		} {
			native := "native-" + s.id
			activeProvider := ""
			if s.id == live {
				native, activeProvider = "", "current-provider"
			}
			if err := tx.PutSession(&sessionv1.Session{
				SessionId: s.id, MachineId: mid, Agent: s.agent, Title: s.id, Status: s.status,
				CreatedBy: owner, CreatedAt: timestamppb.Now(), UpdatedAt: timestamppb.Now(),
				ModelSelection:     &sessionv1.ModelSelection{InstanceId: s.agent},
				WorkspaceStrategy:  &sessionv1.WorkspaceStrategy{Mode: identityv1.Workspace_WORKSPACE_UNSPECIFIED},
				ProviderSessionRef: native, ActiveProviderSessionId: activeProvider,
				Progress: &sessionv1.SessionProgress{},
			}); err != nil {
				return err
			}
		}
		for _, v := range []struct{ id, native string }{{"current-provider", "native-" + live}, {"old-provider", "stale-native"}} {
			if err := tx.PutProviderSession(&sessionv1.ProviderSession{SessionId: live, InstanceId: "her",
				ProviderSessionId: v.id, NativeSessionId: v.native}); err != nil {
				return err
			}
		}
		return tx.PutTurnItem(&sessionv1.TurnItem{SessionId: live, ItemId: "kept_note", Seq: 1,
			Kind: sessionv1.TurnItemKind_TURN_ITEM_KIND_USER_MESSAGE, Text: "This transcript stays intact."})
	}); err != nil {
		t.Fatal(err)
	}
	target := MobileHerConversationTarget{Owner: owner, Device: device, Machine: mid, Session: live, Action: "read"}
	initial, err := d.MobileHerConversation(ctx, target, nil)
	if err != nil || initial.(*sessionv1.UpdateSessionResponse).GetSession().GetProviderSessionRef() != "native-"+live {
		t.Fatalf("open separate Her conversation: %v, %v", initial, err)
	}
	for _, bad := range []struct {
		owner, device, session string
		want                   connect.Code
	}{
		{identity.OwnerID([]byte("another workspace")), device, live, connect.CodeFailedPrecondition},
		{owner, identity.KeyID(otherMobileConversationKey(t).Public()), live, connect.CodeFailedPrecondition},
		{owner, device, coding, connect.CodeNotFound},
		{owner, device, working, connect.CodeFailedPrecondition},
	} {
		wrong := target
		wrong.Owner, wrong.Device, wrong.Session, wrong.Action, wrong.Command =
			bad.owner, bad.device, bad.session, "archive", "bad-confirmation"
		if _, err := d.MobileHerConversation(ctx, wrong, nil); connect.CodeOf(err) != bad.want {
			t.Fatalf("wrong scope %+v should be rejected: %v", bad, err)
		}
	}
	wrongMachine := target
	wrongMachine.Machine = identity.MachineID([]byte("another execution machine"))
	probe, stop := context.WithTimeout(ctx, time.Second)
	escaped, machineErr := d.MobileHerConversation(probe, wrongMachine, nil)
	stop()
	if escaped != nil || machineErr == nil {
		t.Fatalf("a different machine must not expose the selected Her conversation: %v, %v", escaped, machineErr)
	}
	update := func(action, command, title string) *sessionv1.Session {
		t.Helper()
		target.Action, target.Command, target.Title = action, command, title
		reply, err := d.MobileHerConversation(ctx, target, nil)
		if err != nil {
			t.Fatal(err)
		}
		return reply.(*sessionv1.UpdateSessionResponse).GetSession()
	}
	if got := update("rename", "confirmed-name", "Today's plan"); got.GetTitle() != "Today's plan" {
		t.Fatalf("rename not committed: %v", got)
	}
	if got := update("archive", "confirmed-archive", ""); got.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_ARCHIVED {
		t.Fatalf("archive not committed: %v", got)
	}
	list := func() []*sessionv1.Session {
		t.Helper()
		query := MobileHerConversationTarget{Owner: owner, Device: device, Machine: mid, Action: "archived"}
		reply, err := d.MobileHerConversation(ctx, query, nil)
		if err != nil {
			t.Fatal(err)
		}
		return reply.(*sessionv1.ListSessionsResponse).GetSessions()
	}
	if rows := list(); len(rows) != 2 || rows[0].GetSessionId() != live || rows[1].GetSessionId() != saved {
		t.Fatalf("archive picker did not return only this machine's archived Her conversations: %v", rows)
	}
	if got := update("restore", "confirmed-restore", ""); got.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_IDLE {
		t.Fatalf("restore not committed: %v", got)
	}
	if rows := list(); len(rows) != 1 || rows[0].GetSessionId() != saved {
		t.Fatalf("restored conversation appeared in archive: %v", rows)
	}
	if items, err := eng.Store().TurnItems(live); err != nil || len(items) != 1 || items[0].GetText() != "This transcript stays intact." {
		t.Fatalf("conversation history was changed by archive or restore: %v, %v", items, err)
	}
}

func otherMobileConversationKey(t *testing.T) *identity.SoftwareKey {
	t.Helper()
	key, err := identity.GenerateKey()
	if err != nil {
		t.Fatal(err)
	}
	return key
}
