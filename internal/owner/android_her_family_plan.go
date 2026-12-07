package owner

import (
	"context"
	"errors"
	"maps"
	"slices"
	"strings"
	"sync"

	"connectrpc.com/connect"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/kernel"
	"github.com/hermeshai/hermesh/internal/machine"
	"github.com/hermeshai/hermesh/internal/peer"
	"github.com/hermeshai/hermesh/pkg/identity"
	"google.golang.org/protobuf/proto"
)

type MobileHerFamilyScope struct {
	Owner   string `json:"owner"`
	Device  string `json:"device"`
	Machine string `json:"machine"`
	Session string `json:"session"`
}

func (t MobileHerFamilyScope) Valid() bool {
	return screenID(t.Owner, 'o') && keptHerDisplayDevice.MatchString(t.Device) &&
		screenID(t.Machine, 'm') && mobileConversationID(t.Session, 128)
}

type mobileHerFamilyPlan struct {
	parent     *sessionv1.Session
	children   []*sessionv1.Session
	archivable bool
}

func (d *Device) mobileHerFamilyScopeCurrent(ctx context.Context, t MobileHerFamilyScope, want *Owner) bool {
	if !t.Valid() || want == nil || ctx.Err() != nil {
		return false
	}
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.profiles[d.current] != want {
		return false
	}
	want.mu.Lock()
	defer want.mu.Unlock()
	return ctx.Err() == nil && want.ownerID == t.Owner && want.rootPub != nil && identity.KeyID(want.rootPub) == t.Device &&
		!want.removed && !want.signedOut && !want.wiping && want.leavingPhase == ""
}

// mobileHerFamilyPlan reads every current trusted machine. Unlike a list
// view, a mutation review must not assume unlisted or offline work is absent.
func (d *Device) mobileHerFamilyPlan(ctx context.Context, t MobileHerFamilyScope) (*Owner, *mobileHerFamilyPlan, error) {
	if !t.Valid() {
		return nil, nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid Her family scope"))
	}
	o := d.owner()
	if !d.mobileHerFamilyScopeCurrent(ctx, t, o) {
		return nil, nil, changedMobileHerFamilyScope()
	}
	machines, roster, err := o.mobileHerFamilyRoster(ctx)
	if err != nil {
		return nil, nil, err
	}
	if _, ok := roster[t.Machine]; !ok {
		return nil, nil, connect.NewError(connect.CodeNotFound, errors.New("the Her conversation's computer is unavailable"))
	}
	// A local delegated start can move onto its host during the scan.
	// Check the durable queue on both sides of the live lists.
	pendingBefore, err := o.mobileHerFamilyHasPendingStart(ctx, t.Session)
	if err != nil {
		return nil, nil, incompleteMobileHerFamily()
	}
	var mu sync.Mutex
	lists := make(map[string][]*sessionv1.Session, len(machines))
	add := func(mid string, page *sessionv1.ListSessionsResponse) error {
		if page == nil || page.GetNext() != nil {
			return incompleteMobileHerFamily()
		}
		for _, row := range page.GetSessions() {
			if row.GetMachineId() != mid || !mobileConversationID(row.GetSessionId(), 128) {
				return incompleteMobileHerFamily()
			}
		}
		mu.Lock()
		lists[mid] = page.GetSessions()
		mu.Unlock()
		return nil
	}
	bad, err := o.fanOut(ctx, machines, func(l *machine.Local, m *localv1.Machine) error {
		page, err := l.ListSessions(mobileHerFamilyListRequest(m.GetMachineId()))
		if err != nil {
			return err
		}
		return add(m.GetMachineId(), page)
	}, func(ctx context.Context, p *peer.Machine, m *localv1.Machine) error {
		if m == nil || p.MachineID != m.GetMachineId() {
			return incompleteMobileHerFamily()
		}
		page, err := p.Session.ListSessions(ctx, mobileHerFamilyListRequest(m.GetMachineId()))
		if err != nil {
			return err
		}
		return add(m.GetMachineId(), page)
	})
	if !d.mobileHerFamilyScopeCurrent(ctx, t, o) {
		return nil, nil, changedMobileHerFamilyScope()
	}
	if err != nil || len(bad) != 0 || len(lists) != len(roster) {
		return nil, nil, incompleteMobileHerFamily()
	}
	_, current, err := o.mobileHerFamilyRoster(ctx)
	if err != nil || !maps.Equal(roster, current) {
		return nil, nil, incompleteMobileHerFamily()
	}
	plan, err := planMobileHerFamily(t, lists)
	if err != nil {
		return nil, nil, err
	}
	pendingAfter, err := o.mobileHerFamilyHasPendingStart(ctx, t.Session)
	if err != nil {
		return nil, nil, incompleteMobileHerFamily()
	}
	if !d.mobileHerFamilyScopeCurrent(ctx, t, o) {
		return nil, nil, changedMobileHerFamilyScope()
	}
	plan.archivable = plan.archivable && !pendingBefore && !pendingAfter
	return o, plan, nil
}

func mobileHerFamilyListRequest(mid string) *sessionv1.ListSessionsRequest {
	return &sessionv1.ListSessionsRequest{MachineId: mid, IncludeArchived: true, View: sessionv1.SessionView_SESSION_VIEW_FULL}
}

type mobileHerFamilyMachine struct {
	device string
	local  bool
}

func (o *Owner) mobileHerFamilyRoster(ctx context.Context) ([]*localv1.Machine, map[string]mobileHerFamilyMachine, error) {
	list, err := o.ListMachines(ctx)
	if err != nil {
		return nil, nil, incompleteMobileHerFamily()
	}
	list, _ = o.withLocal(list, nil)
	roster := make(map[string]mobileHerFamilyMachine, len(list))
	for _, m := range list {
		id := m.GetMachineId()
		if !screenID(id, 'm') || !m.GetOnline() && !m.GetLocal() {
			return nil, nil, incompleteMobileHerFamily()
		}
		if _, duplicate := roster[id]; duplicate {
			return nil, nil, incompleteMobileHerFamily()
		}
		roster[id] = mobileHerFamilyMachine{device: m.GetDeviceKeyId(), local: m.GetLocal()}
	}
	return list, roster, nil
}

func planMobileHerFamily(t MobileHerFamilyScope, lists map[string][]*sessionv1.Session) (*mobileHerFamilyPlan, error) {
	seen := make(map[string]bool)
	plan := new(mobileHerFamilyPlan)
	for mid, list := range lists {
		for _, row := range list {
			id := row.GetSessionId()
			if row.GetMachineId() != mid || !mobileConversationID(id, 128) || seen[id] {
				return nil, incompleteMobileHerFamily()
			}
			seen[id] = true
			if id == t.Session {
				if mid != t.Machine || !mobileHerFamilyParent(row) {
					return nil, connect.NewError(connect.CodeNotFound, errors.New("the original Her conversation could not be verified"))
				}
				plan.parent = row
				continue
			}
			lineage := row.GetLineage()
			if lineage.GetParentSessionId() != t.Session || lineage.GetRelationship() != "her" ||
				row.GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_ARCHIVED {
				continue
			}
			agent, model := row.GetAgent(), row.GetModelSelection().GetInstanceId()
			if agent == "her" || model == "her" || agent == "" && model == "" {
				return nil, incompleteMobileHerFamily()
			}
			plan.children = append(plan.children, row)
		}
	}
	if plan.parent == nil {
		return nil, connect.NewError(connect.CodeNotFound, errors.New("the original Her conversation could not be verified"))
	}
	slices.SortFunc(plan.children, func(a, b *sessionv1.Session) int { return strings.Compare(a.GetSessionId(), b.GetSessionId()) })
	plan.archivable = mobileHerFamilyArchivable(plan.parent)
	for _, row := range plan.children {
		plan.archivable = plan.archivable && mobileHerFamilyArchivable(row)
	}
	return plan, nil
}

func mobileHerFamilyParent(row *sessionv1.Session) bool {
	agent, model := row.GetAgent(), row.GetModelSelection().GetInstanceId()
	return row.GetProjectId() == kernel.ScratchProjectID && !row.GetOfflineQueued() &&
		(agent == "her" || model == "her") && (agent == "" || agent == "her") && (model == "" || model == "her")
}

func mobileHerFamilyArchivable(row *sessionv1.Session) bool {
	// A held queue is preserved; the host refuses to archive any queued run.
	return (row.GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_IDLE || row.GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_CRASHED) &&
		!row.GetOfflineQueued() && row.GetActiveRunId() == "" && row.GetPendingRequestId() == "" &&
		row.GetQueuedRunCount() == 0 && row.GetActiveBackgroundCount() == 0 && row.GetActiveDaemonCount() == 0
}

func (o *Owner) mobileHerFamilyHasPendingStart(ctx context.Context, parent string) (bool, error) {
	rows, err := o.st.db.QueryContext(ctx, `SELECT req_payload FROM sessions_outbox WHERE method='StartSession'`)
	if err != nil {
		return false, err
	}
	defer rows.Close()
	for rows.Next() {
		var data []byte
		if err := rows.Scan(&data); err != nil {
			return false, err
		}
		req := new(sessionv1.StartSessionRequest)
		if err := proto.Unmarshal(data, req); err != nil {
			return false, err
		}
		if req.GetParentRelationship() == "her" && req.GetParentSessionId() == parent {
			return true, nil
		}
	}
	return false, rows.Err()
}

func changedMobileHerFamilyScope() error {
	return connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted workspace changed"))
}

func incompleteMobileHerFamily() error {
	return connect.NewError(connect.CodeFailedPrecondition, errors.New("connect every workspace computer to check all work from this Her conversation"))
}
