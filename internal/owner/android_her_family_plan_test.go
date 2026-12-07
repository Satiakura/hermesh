package owner

import (
	"context"
	"strings"
	"testing"

	"connectrpc.com/connect"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel"
	"github.com/hermeshai/hermesh/pkg/identity"
	"google.golang.org/protobuf/proto"
)

func TestAndroidHerFamilyPlanUsesExactMembers(t *testing.T) {
	const (
		idle     = sessionv1.SessionStatus_SESSION_STATUS_IDLE
		crashed  = sessionv1.SessionStatus_SESSION_STATUS_CRASHED
		archived = sessionv1.SessionStatus_SESSION_STATUS_ARCHIVED
		queued   = sessionv1.SessionStatus_SESSION_STATUS_QUEUED
	)
	m1, m2 := identity.MachineID([]byte("her family laptop")), identity.MachineID([]byte("her family desktop"))
	target := MobileHerFamilyScope{Machine: m1, Session: "s_her"}
	parent := &sessionv1.Session{SessionId: target.Session, MachineId: m1, ProjectId: kernel.ScratchProjectID, Agent: "her", Status: idle}
	work := func(id, mid, relationship, root string, phase sessionv1.SessionStatus) *sessionv1.Session {
		return &sessionv1.Session{SessionId: id, MachineId: mid, Agent: "codex", Status: phase,
			Lineage: &sessionv1.SessionLineage{ParentSessionId: root, Relationship: relationship}}
	}
	fromHere := work("s_child_m", m1, "her", target.Session, crashed)
	fromOther := work("s_child_a", m2, "her", target.Session, idle)
	fromArchive := work("s_archived", m2, "her", target.Session, archived)
	fork := work("s_fork", m2, "fork", target.Session, idle)
	neighbor := work("s_other", m2, "her", "s_neighbor", idle)
	lists := map[string][]*sessionv1.Session{m1: {parent, fromHere}, m2: {fromOther, fromArchive, fork, neighbor}}
	plan, err := planMobileHerFamily(target, lists)
	if err != nil || plan.parent != parent || !plan.archivable ||
		len(plan.children) != 2 || plan.children[0] != fromOther || plan.children[1] != fromHere {
		t.Fatalf("wrong exact cross-machine family: %v %+v", err, plan)
	}
	for _, changed := range []*sessionv1.Session{
		{Status: queued, QueueHeld: true},
		{Status: idle, ActiveRunId: "run_busy"},
		{Status: idle, PendingRequestId: "approval"},
		{Status: idle, QueuedRunCount: 1},
		{Status: idle, ActiveBackgroundCount: 1},
		{Status: idle, ActiveDaemonCount: 1},
		{Status: idle, OfflineQueued: true},
	} {
		child := proto.CloneOf(fromOther)
		child.Status, child.QueueHeld, child.ActiveRunId, child.PendingRequestId, child.QueuedRunCount =
			changed.Status, changed.QueueHeld, changed.ActiveRunId, changed.PendingRequestId, changed.QueuedRunCount
		child.ActiveBackgroundCount, child.ActiveDaemonCount, child.OfflineQueued =
			changed.ActiveBackgroundCount, changed.ActiveDaemonCount, changed.OfflineQueued
		got, err := planMobileHerFamily(target, map[string][]*sessionv1.Session{m1: {parent, fromHere}, m2: {child, fromArchive}})
		if err != nil || got.archivable || len(got.children) != 2 {
			t.Fatalf("unsettled work was not represented in the preview: %v %v %+v", changed, err, got)
		}
	}
	t.Run("conflicting root role including a matching instance", func(t *testing.T) {
		wrong := proto.CloneOf(parent)
		wrong.Agent, wrong.ModelSelection = "codex", &sessionv1.ModelSelection{InstanceId: "her"}
		if _, err := planMobileHerFamily(target, map[string][]*sessionv1.Session{m1: {wrong, fromHere}}); connect.CodeOf(err) != connect.CodeNotFound {
			t.Fatalf("expected unverified root failure: %v", err)
		}
	})
	t.Run("duplicate session id even across computers", func(t *testing.T) {
		duplicate := proto.CloneOf(fromOther)
		duplicate.MachineId = m1
		if _, err := planMobileHerFamily(target, map[string][]*sessionv1.Session{m1: {parent, duplicate}, m2: {fromOther}}); connect.CodeOf(err) != connect.CodeFailedPrecondition {
			t.Fatalf("expected ambiguous family failure: %v", err)
		}
	})
	t.Run("wrong reporting computer", func(t *testing.T) {
		if _, err := planMobileHerFamily(target, map[string][]*sessionv1.Session{m1: {parent, fromOther}}); connect.CodeOf(err) != connect.CodeFailedPrecondition {
			t.Fatalf("foreign row accepted through the selected computer: %v", err)
		}
	})
}

func TestAndroidHerFamilyScopeAndDurableStarts(t *testing.T) {
	d, err := Open(Config{DataDir: t.TempDir(), NoLocalMachine: true})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(d.Close)
	key, err := identity.GenerateKey()
	if err != nil {
		t.Fatal(err)
	}
	o := d.owner()
	o.ownerID, o.rootPub = identity.OwnerID(identity.MarshalPublicKey(key.Public())), key.Public()
	scope := MobileHerFamilyScope{Owner: o.ownerID, Device: identity.KeyID(o.rootPub),
		Machine: identity.MachineID([]byte("her family laptop")), Session: "s_reviewed"}
	ctx := t.Context()
	if !d.mobileHerFamilyScopeCurrent(ctx, scope, o) {
		t.Fatal("trusted workspace is unavailable")
	}
	wrong := scope
	wrong.Device = strings.Repeat("z", 52)
	if d.mobileHerFamilyScopeCurrent(ctx, wrong, o) {
		t.Fatal("another device passed")
	}
	stale, cancel := context.WithCancel(ctx)
	cancel()
	if d.mobileHerFamilyScopeCurrent(stale, scope, o) {
		t.Fatal("retired foreground scope passed")
	}
	queue := func(id, relationship, parent string) {
		t.Helper()
		data, err := proto.Marshal(&sessionv1.StartSessionRequest{CommandId: id, MachineId: scope.Machine,
			ParentSessionId: parent, ParentRelationship: relationship})
		if err != nil {
			t.Fatal(err)
		}
		if _, err := o.st.db.Exec(`INSERT INTO sessions_outbox
			(command_id,machine_id,method,req_payload,created_at) VALUES(?,?,'StartSession',?,1)`, id, scope.Machine, data); err != nil {
			t.Fatal(err)
		}
	}
	queue("another parent", "her", "s_other")
	queue("fork only", "fork", scope.Session)
	if found, err := o.mobileHerFamilyHasPendingStart(ctx, scope.Session); err != nil || found {
		t.Fatalf("unrelated queued start blocked this family: %v %t", err, found)
	}
	queue("reviewed child", "her", scope.Session)
	if found, err := o.mobileHerFamilyHasPendingStart(ctx, scope.Session); err != nil || !found {
		t.Fatalf("the exact delegated start was lost during live discovery: %v %t", err, found)
	}
}
