package owner

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"slices"
	"sync"
	"time"

	"connectrpc.com/connect"
	machinev1 "github.com/hermeshai/hermesh/gen/go/hermesh/machine/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel"
	"github.com/hermeshai/hermesh/pkg/identity"
)

const (
	mobileHerFamilyMaxMembers = 64
	mobileHerFamilyHostGrace  = 60
	mobileHerFamilyUndoTTL    = 20 * time.Second
)

type MobileHerFamilyMember struct {
	MachineID string `json:"machineId"`
	SessionID string `json:"sessionId"`
	Title     string `json:"title"`
}

type MobileHerFamilyBlocker struct {
	MobileHerFamilyMember
	Reason string `json:"reason"`
}

type MobileHerFamilyArchiveReview struct {
	Review     string                   `json:"review"`
	Parent     MobileHerFamilyMember    `json:"parent"`
	Children   []MobileHerFamilyMember  `json:"children"`
	Archivable bool                     `json:"archivable"`
	Blockers   []MobileHerFamilyBlocker `json:"blockers,omitempty"`
}

type MobileHerFamilyArchiveResult struct {
	Receipt  string                  `json:"receipt,omitempty"`
	Outcome  string                  `json:"outcome"`
	Sessions []MobileHerFamilyMember `json:"sessions"`
	Failed   []MobileHerFamilyMember `json:"failed"`
}

type mobileHerFamilyStamp struct {
	MobileHerFamilyMember
	review string
}

type mobileHerFamilyProofs struct {
	mu    sync.Mutex
	items map[string]*mobileHerFamilyProof
}

type mobileHerFamilyProof struct {
	scope   MobileHerFamilyScope
	owner   *Owner
	undo    bool
	expires time.Time
	members []mobileHerFamilyStamp // archive has parent last
	result  *MobileHerFamilyArchiveResult
}

func (s *mobileHerFamilyProofs) add(proof *mobileHerFamilyProof) string {
	if s.items == nil {
		s.items = make(map[string]*mobileHerFamilyProof)
	}
	var oldest string
	now := time.Now()
	for key, item := range s.items {
		if !item.expires.After(now) {
			delete(s.items, key)
		} else if oldest == "" || item.expires.Before(s.items[oldest].expires) {
			oldest = key
		}
	}
	if len(s.items) >= 32 {
		delete(s.items, oldest)
	}
	token := identity.RandomCode(32)
	s.items[token] = proof
	return token
}

func (s *mobileHerFamilyProofs) unlockable() error {
	if !s.mu.TryLock() {
		return connect.NewError(connect.CodeAborted, errors.New("another Her family archive action is in progress"))
	}
	return nil
}

func (d *Device) mobileHerFamilyProof(ctx context.Context, scope MobileHerFamilyScope, token string, undo bool) (*mobileHerFamilyProof, error) {
	proof := d.herFamilyArchives.items[token]
	if !scope.Valid() || len(token) != 32 || proof == nil || proof.scope != scope || proof.undo != undo ||
		!proof.expires.After(time.Now()) || !d.mobileHerFamilyScopeCurrent(ctx, scope, proof.owner) {
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("the Her archive review or undo receipt is no longer current"))
	}
	return proof, nil
}

func familyStamp(row *sessionv1.Session) mobileHerFamilyStamp {
	return mobileHerFamilyStamp{
		MobileHerFamilyMember: MobileHerFamilyMember{MachineID: row.GetMachineId(), SessionID: row.GetSessionId(), Title: row.GetTitle()},
		review:                kernel.SessionArchiveReview(row),
	}
}

func familyRows(plan *mobileHerFamilyPlan) []*sessionv1.Session {
	return append(slices.Clone(plan.children), plan.parent)
}

func (d *Device) PreviewMobileHerFamilyArchive(ctx context.Context, scope MobileHerFamilyScope) (*MobileHerFamilyArchiveReview, error) {
	ctx, cancel := context.WithTimeout(ctx, 12*time.Second)
	defer cancel()
	state := &d.herFamilyArchives
	if err := state.unlockable(); err != nil {
		return nil, err
	}
	defer state.mu.Unlock()
	o, plan, err := d.mobileHerFamilyPlan(ctx, scope)
	if err != nil {
		return nil, err
	}
	result := &MobileHerFamilyArchiveReview{Parent: familyStamp(plan.parent).MobileHerFamilyMember,
		Children: make([]MobileHerFamilyMember, 0, len(plan.children)), Archivable: plan.archivable}
	members := make([]mobileHerFamilyStamp, 0, len(plan.children)+1)
	for _, row := range familyRows(plan) {
		stamp := familyStamp(row)
		members = append(members, stamp)
		if row != plan.parent {
			result.Children = append(result.Children, stamp.MobileHerFamilyMember)
		}
		if !mobileHerFamilyArchivable(row) {
			reason := "active"
			if row.GetPendingRequestId() != "" || row.GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_WAITING_INPUT ||
				row.GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_QUEUED || row.GetQueuedRunCount() != 0 {
				reason = "waiting"
			} else if row.GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_ARCHIVED {
				reason = "changed"
			}
			result.Blockers = append(result.Blockers, MobileHerFamilyBlocker{stamp.MobileHerFamilyMember, reason})
		}
	}
	if len(members) > mobileHerFamilyMaxMembers || !result.Archivable && len(result.Blockers) == 0 {
		result.Archivable = false
		result.Blockers = append(result.Blockers, MobileHerFamilyBlocker{result.Parent, "changed"})
	}
	if result.Archivable {
		for _, blocker := range familyArchiveHosts(ctx, o, members).blockers(members) {
			result.Blockers = append(result.Blockers, blocker)
		}
		result.Archivable = len(result.Blockers) == 0
	}
	if !d.mobileHerFamilyScopeCurrent(ctx, scope, o) {
		return nil, changedMobileHerFamilyScope()
	}
	if result.Archivable {
		result.Review = state.add(&mobileHerFamilyProof{
			scope: scope, owner: o, expires: time.Now().Add(time.Minute), members: members,
		})
	}
	return result, nil
}

func (d *Device) CommitMobileHerFamilyArchive(ctx context.Context, scope MobileHerFamilyScope, review string) (*MobileHerFamilyArchiveResult, error) {
	ctx, cancel := context.WithTimeout(ctx, 24*time.Second)
	defer cancel()
	state := &d.herFamilyArchives
	if err := state.unlockable(); err != nil {
		return nil, err
	}
	defer state.mu.Unlock()
	proof, err := d.mobileHerFamilyProof(ctx, scope, review, false)
	if err != nil {
		return nil, err
	}
	if proof.result != nil {
		return cloneFamilyResult(proof.result), nil
	}
	o, plan, err := d.mobileHerFamilyPlan(ctx, scope)
	if err != nil {
		return nil, err
	}
	rows := familyRows(plan)
	if o != proof.owner || !plan.archivable || len(rows) != len(proof.members) || !proof.expires.After(time.Now()) {
		return nil, changedFamilyReview()
	}
	for i, row := range rows {
		if familyStamp(row) != proof.members[i] {
			return nil, changedFamilyReview()
		}
	}
	hosts := familyArchiveHosts(ctx, o, proof.members)
	if blockers := hosts.blockers(proof.members); len(blockers) != 0 {
		message := "connect every computer in this Her archive before trying again"
		if slices.ContainsFunc(blockers, func(b MobileHerFamilyBlocker) bool { return b.Reason == "unsupported" }) {
			message = "update the computers in this Her archive to a version that supports safe archiving"
		}
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New(message))
	}
	if !d.mobileHerFamilyScopeCurrent(ctx, scope, o) {
		return nil, changedMobileHerFamilyScope()
	}
	// Archive the reviewed children first. Recheck live membership before
	// hiding Her's conversation so new or unconfirmed work stays visible.
	children, parent := proof.members[:len(proof.members)-1], proof.members[len(proof.members)-1]
	completed, failed := d.applyFamilyArchive(ctx, proof, hosts, children, review, true)
	if len(failed) == 0 {
		current, again, err := d.mobileHerFamilyPlan(ctx, scope)
		if err == nil && current == o && again.archivable && len(again.children) == 0 && familyStamp(again.parent) == parent {
			c, f := d.applyFamilyArchive(ctx, proof, hosts, []mobileHerFamilyStamp{parent}, review, true)
			completed, failed = append(completed, c...), append(failed, f...)
		} else {
			failed = append(failed, parent.MobileHerFamilyMember)
		}
	} else {
		failed = append(failed, parent.MobileHerFamilyMember)
	}
	result := familyResult("archived", completed, failed)
	if len(completed) != 0 {
		result.Receipt = state.add(&mobileHerFamilyProof{scope: scope, owner: o, undo: true,
			expires: time.Now().Add(mobileHerFamilyUndoTTL), members: completed})
	}
	proof.result = result
	return cloneFamilyResult(result), nil
}

func (d *Device) UndoMobileHerFamilyArchive(ctx context.Context, scope MobileHerFamilyScope, receipt string) (*MobileHerFamilyArchiveResult, error) {
	ctx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	state := &d.herFamilyArchives
	if err := state.unlockable(); err != nil {
		return nil, err
	}
	defer state.mu.Unlock()
	proof, err := d.mobileHerFamilyProof(ctx, scope, receipt, true)
	if err != nil {
		return nil, err
	}
	if proof.result != nil {
		return cloneFamilyResult(proof.result), nil
	}
	hosts := familyArchiveHosts(ctx, proof.owner, proof.members)
	completed, failed := d.applyFamilyArchive(ctx, proof, hosts, proof.members, receipt, false)
	result := familyResult("restored", completed, failed)
	proof.result = result
	return cloneFamilyResult(result), nil
}

func changedFamilyReview() error {
	return connect.NewError(connect.CodeFailedPrecondition, errors.New("Her's conversation or work changed; review the archive again"))
}

func familyResult(outcome string, completed []mobileHerFamilyStamp, failed []MobileHerFamilyMember) *MobileHerFamilyArchiveResult {
	res := &MobileHerFamilyArchiveResult{Outcome: outcome, Sessions: make([]MobileHerFamilyMember, 0, len(completed)),
		Failed: append([]MobileHerFamilyMember{}, failed...)}
	for _, stamp := range completed {
		res.Sessions = append(res.Sessions, stamp.MobileHerFamilyMember)
	}
	if len(failed) != 0 {
		res.Outcome = "partial"
	}
	return res
}

func cloneFamilyResult(r *MobileHerFamilyArchiveResult) *MobileHerFamilyArchiveResult {
	copy := *r
	copy.Sessions, copy.Failed = slices.Clone(r.Sessions), slices.Clone(r.Failed)
	return &copy
}

type familyArchiveHost struct {
	update func(context.Context, *sessionv1.UpdateSessionRequest) (*sessionv1.UpdateSessionResponse, error)
	reason string
}

type familyArchiveHostMap map[string]familyArchiveHost

func (h familyArchiveHostMap) blockers(members []mobileHerFamilyStamp) []MobileHerFamilyBlocker {
	var out []MobileHerFamilyBlocker
	for _, member := range members {
		if reason := h[member.MachineID].reason; reason != "" {
			out = append(out, MobileHerFamilyBlocker{member.MobileHerFamilyMember, reason})
		}
	}
	return out
}

func familyArchiveHosts(ctx context.Context, o *Owner, members []mobileHerFamilyStamp) familyArchiveHostMap {
	seen := make(map[string]bool)
	var machines []string
	for _, row := range members {
		if !seen[row.MachineID] {
			seen[row.MachineID] = true
			machines = append(machines, row.MachineID)
		}
	}
	ready := make([]familyArchiveHost, len(machines))
	familyDoParallel(len(machines), func(i int) {
		mid := machines[i]
		if e, actual := o.localEngineFor(mid); e != nil && actual == mid {
			ready[i].update = func(ctx context.Context, req *sessionv1.UpdateSessionRequest) (*sessionv1.UpdateSessionResponse, error) {
				return e.UpdateSession(ctx, o.ownerPrincipal(), req)
			}
			return
		}
		ready[i].reason = "offline"
		pm, err := o.dialRemoteSessionMachine(ctx, mid)
		if err != nil || pm.MachineID != mid {
			return
		}
		info, err := pm.Info.GetInfo(ctx, &machinev1.GetInfoRequest{})
		if err != nil || info.GetMachineId() != mid || info.GetStatus() == nil || info.GetStatus().GetPaused() {
			return
		}
		if !slices.Contains(info.GetStatus().GetAbilities(), kernel.SessionArchiveReviewAbility) {
			ready[i].reason = "unsupported"
			return
		}
		// Use precisely the authenticated E2E tunnel that advertised the ability.
		// A reconnect must not route this field to a host which silently ignores it.
		ready[i] = familyArchiveHost{update: func(ctx context.Context, req *sessionv1.UpdateSessionRequest) (*sessionv1.UpdateSessionResponse, error) {
			return pm.Session.UpdateSession(ctx, req)
		}}
	})
	hosts := make(familyArchiveHostMap, len(machines))
	for i, mid := range machines {
		hosts[mid] = ready[i]
	}
	return hosts
}

func (d *Device) applyFamilyArchive(ctx context.Context, proof *mobileHerFamilyProof, hosts familyArchiveHostMap, members []mobileHerFamilyStamp,
	token string, archive bool) ([]mobileHerFamilyStamp, []MobileHerFamilyMember) {
	applied := make([]*sessionv1.Session, len(members))
	familyDoParallel(len(members), func(i int) {
		member := members[i]
		host := hosts[member.MachineID]
		if host.update == nil || !d.mobileHerFamilyScopeCurrent(ctx, proof.scope, proof.owner) {
			return
		}
		command := sha256.Sum256([]byte(token + "\x00" + member.MachineID + "\x00" + member.SessionID))
		req := &sessionv1.UpdateSessionRequest{
			MachineId: member.MachineID, SessionId: member.SessionID, CommandId: "her_family_" + hex.EncodeToString(command[:16]),
			HasArchived: true, Archived: archive, ArchiveReview: member.review,
		}
		if archive {
			req.ArchiveGraceSeconds = mobileHerFamilyHostGrace
		}
		res, err := host.update(ctx, req)
		// An interrupted reply can be resolved on the same tunnel by its exact
		// kernel receipt. Never infer our success from another archived row.
		if isOfflineErr(err) && d.mobileHerFamilyScopeCurrent(ctx, proof.scope, proof.owner) {
			res, err = host.update(ctx, req)
		}
		row := res.GetSession()
		if err != nil || row.GetMachineId() != member.MachineID || row.GetSessionId() != member.SessionID ||
			(archive && (row.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_ARCHIVED || row.GetArchivedAt() == nil ||
				!row.GetArchivedAt().IsValid() || !row.GetWorkspaceStrategy().GetArchiveCleanupPending())) ||
			(!archive && (row.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_IDLE || row.GetArchivedAt() != nil)) {
			return
		}
		applied[i] = row
	})
	var completed []mobileHerFamilyStamp
	var failed []MobileHerFamilyMember
	for i, row := range applied {
		if row == nil {
			failed = append(failed, members[i].MobileHerFamilyMember)
		} else {
			// The regular host watch updates session state in order. Replaying
			// this command's receipt must not republish it over a newer change.
			completed = append(completed, familyStamp(row))
		}
	}
	return completed, failed
}

func familyDoParallel(n int, run func(int)) {
	var wg sync.WaitGroup
	for worker := 0; worker < min(n, 8); worker++ {
		wg.Add(1)
		go func(start int) {
			defer wg.Done()
			for i := start; i < n; i += 8 {
				run(i)
			}
		}(worker)
	}
	wg.Wait()
}
