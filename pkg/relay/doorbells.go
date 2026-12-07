package relay

import (
	"context"
	"regexp"
	"strings"
	"time"

	"connectrpc.com/connect"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	relayv1 "github.com/hermeshai/hermesh/gen/go/hermesh/relay/v1"
	"github.com/hermeshai/hermesh/pkg/identity"
)

// Doorbells are the webhooks rung when messages wait for an address
// (docs/agent-names.md §7): an agent, or a name under it. The MCP gateway
// keeps them, with their keys in its vault, for every kind of agent; a
// relay without it has none, and answers their calls Unimplemented.
type Doorbells interface {
	// Woken lists, by agent, the names with a doorbell ("" for the agent
	// itself): senders put the name on the envelope.
	Woken(ctx context.Context, ownerID string) (map[string][]string, error)
	// WakeLink makes a one-time link for the owner to set up the doorbell
	// of an agent's name.
	WakeLink(ctx context.Context, ownerID, inbox, name string) (*relayv1.WakeLinkResponse, error)
	ListWakes(ctx context.Context, ownerID, inbox string) ([]*relayv1.Wake, error)
	SetWake(ctx context.Context, ownerID string, req *relayv1.SetWakeRequest) (*relayv1.SetWakeResponse, error)
	CheckWake(ctx context.Context, ownerID, inbox, name string) (*relayv1.CheckWakeResponse, error)
	ClearWake(ctx context.Context, ownerID, inbox, name string) error
	OpenWakeLink(ctx context.Context, ownerID, code string) (*relayv1.OpenWakeLinkResponse, error)
	// Forget drops the doorbells of an agent that ended.
	Forget(ctx context.Context, ownerID, inbox string)
}

// ExactDoorbells deletes only an unchanged wake configuration.
type ExactDoorbells interface {
	ClearWakeExact(ctx context.Context, ownerID, inbox, name, revision string) error
}

// ExactWakeChecker rings only the named configuration. The gateway must verify
// that the device and grant are current before dispatching the matching snapshot.
type ExactWakeChecker interface {
	SupportsCheckWakeExact() bool
	CheckWakeExact(ctx context.Context, ownerID, inbox, name, revision string, verify func() error) (*relayv1.CheckWakeResponse, error)
}

// IsAgent reports whether inbox is one of the owner's live agents.
func (s *Server) IsAgent(ownerID, inbox string) bool {
	t, err := s.tenantFor(ownerID)
	return err == nil && s.liveClients(t)[inbox]
}

// SetDoorbells hands the doorbells' calls to d (the MCP gateway).
func (s *Server) SetDoorbells(d Doorbells) {
	s.mu.Lock()
	s.doorbells = d
	s.mu.Unlock()
}

func (s *Server) doorbellService() Doorbells {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.doorbells
}

var errNoDoorbells = errf(connect.CodeUnimplemented, "this relay keeps no doorbells: it runs without the MCP gateway")

// ownerDoorbells is the doorbells, for a trusted device of the owner.
func (o *ownerControl) ownerDoorbells(ctx context.Context) (Doorbells, string, error) {
	p := peerFrom(ctx)
	if p.deviceCert == nil {
		return nil, "", errf(connect.CodePermissionDenied, "only a trusted device sets up doorbells")
	}
	d := o.s.doorbellService()
	if d == nil {
		return nil, "", errNoDoorbells
	}
	return d, p.t.ownerID, nil
}

func (o *ownerControl) ListWakes(ctx context.Context, req *relayv1.ListWakesRequest) (*relayv1.ListWakesResponse, error) {
	d, owner, err := o.ownerDoorbells(ctx)
	if err != nil {
		return nil, err
	}
	wakes, err := d.ListWakes(ctx, owner, req.ClientId)
	if err != nil {
		return nil, err
	}
	exact, ok := d.(ExactWakeChecker)
	return &relayv1.ListWakesResponse{Wakes: wakes, SupportsCheckExact: ok && exact.SupportsCheckWakeExact()}, nil
}

func (o *ownerControl) SetWake(ctx context.Context, req *relayv1.SetWakeRequest) (*relayv1.SetWakeResponse, error) {
	d, owner, err := o.ownerDoorbells(ctx)
	if err != nil {
		return nil, err
	}
	if req.Code == "" && !strings.HasPrefix(req.ClientId, "c_") {
		return nil, errf(connect.CodeInvalidArgument, "a doorbell is an agent's (c_…), or a wake link's")
	}
	return d.SetWake(ctx, owner, req)
}

func (o *ownerControl) CheckWake(ctx context.Context, req *relayv1.CheckWakeRequest) (*relayv1.CheckWakeResponse, error) {
	d, owner, err := o.ownerDoorbells(ctx)
	if err != nil {
		return nil, err
	}
	return d.CheckWake(ctx, owner, req.ClientId, req.Name)
}

func (o *ownerControl) CheckWakeExact(ctx context.Context, req *relayv1.CheckWakeExactRequest) (*relayv1.CheckWakeResponse, error) {
	d, owner, err := o.ownerDoorbells(ctx)
	if err != nil {
		return nil, err
	}
	if err := validateExactWake(req.ClientId, req.Name, req.ExpectedRevision, req.GrantId, req.GrantVersion); err != nil {
		return nil, err
	}
	exact, ok := d.(ExactWakeChecker)
	if !ok || !exact.SupportsCheckWakeExact() {
		return nil, errf(connect.CodeUnimplemented, "this relay cannot check an exact wake configuration")
	}
	p := peerFrom(ctx)
	return exact.CheckWakeExact(ctx, owner, req.ClientId, req.Name, req.ExpectedRevision, func() error {
		if err := ctx.Err(); err != nil {
			return err
		}
		return o.s.verifyWakeGrant(p, owner, req.ClientId, req.GrantId, req.GrantVersion)
	})
}

func (o *ownerControl) ClearWake(ctx context.Context, req *relayv1.ClearWakeRequest) (*relayv1.ClearWakeResponse, error) {
	d, owner, err := o.ownerDoorbells(ctx)
	if err != nil {
		return nil, err
	}
	return &relayv1.ClearWakeResponse{}, d.ClearWake(ctx, owner, req.ClientId, req.Name)
}

var (
	wakeClientID       = regexp.MustCompile(`^c_[a-z2-7]{24}$`)
	wakeGrantID        = regexp.MustCompile(`^g_[0-7][0-9a-hjkmnp-tv-z]{25}$`)
	wakeRevision       = regexp.MustCompile(`^[0-9a-f]{64}$`)
	errWakeGrantChange = errf(connect.CodeFailedPrecondition, "the selected device or agent grant changed")
)

func (o *ownerControl) ClearWakeExact(ctx context.Context, req *relayv1.ClearWakeExactRequest) (*relayv1.ClearWakeExactResponse, error) {
	d, owner, err := o.ownerDoorbells(ctx)
	if err != nil {
		return nil, err
	}
	if err := validateExactWake(req.ClientId, req.Name, req.ExpectedRevision, req.GrantId, req.GrantVersion); err != nil {
		return nil, err
	}
	exact, ok := d.(ExactDoorbells)
	if !ok {
		return nil, errf(connect.CodeUnimplemented, "this relay cannot stop an exact wake configuration")
	}
	if err := o.s.verifyWakeGrant(peerFrom(ctx), owner, req.ClientId, req.GrantId, req.GrantVersion); err != nil {
		return nil, err
	}
	if err := exact.ClearWakeExact(ctx, owner, req.ClientId, req.Name, req.ExpectedRevision); err != nil {
		return nil, err
	}
	return &relayv1.ClearWakeExactResponse{}, nil
}

func validateExactWake(clientID, name, revision, grantID string, grantVersion uint64) error {
	if !wakeClientID.MatchString(clientID) || !wakeGrantID.MatchString(grantID) || grantVersion == 0 ||
		!wakeRevision.MatchString(revision) {
		return errf(connect.CodeInvalidArgument, "the exact grant and wake configuration are required")
	}
	if name != "" {
		canonical, err := identity.NormalizeName(name)
		if err != nil || canonical != name {
			return errf(connect.CodeInvalidArgument, "the exact wake name is required")
		}
	}
	return nil
}

func (s *Server) verifyWakeGrant(p *peer, owner, clientID, grantID string, grantVersion uint64) error {
	// Read durable authority just before the exact configuration operation. Another node
	// may have rotated the owner's keys or edited this grant since admission.
	chain, err := s.store.RootChain(owner)
	if err != nil {
		return err
	}
	trust := identity.NewTrust(owner)
	if _, err := trust.AcceptRootChain(chain); err != nil {
		return errWakeGrantChange
	}
	if _, _, err := trust.VerifyDeviceCert(p.deviceCert); err != nil {
		return errWakeGrantChange
	}
	all, err := s.store.Grants(owner)
	if err != nil {
		return err
	}
	var selected *identityv1.Grant
	now := time.Now()
	for _, signed := range all {
		var candidate identityv1.Grant
		if identity.Unverified(signed, &candidate) != nil || candidate.GetGrantId() != grantID {
			continue
		}
		grant, _, err := trust.VerifyGrant(signed, now)
		if err != nil || selected != nil || grant.GetClientId() != clientID || grant.GetVersion() != grantVersion ||
			!grant.GetExpiresAt().IsValid() || !now.Before(grant.GetExpiresAt().AsTime()) ||
			grant.GetNotBefore() != nil && (!grant.GetNotBefore().IsValid() || now.Before(grant.GetNotBefore().AsTime())) {
			return errWakeGrantChange
		}
		selected = grant
	}
	if selected == nil {
		return errWakeGrantChange
	}
	rev, err := s.store.Revocations(owner)
	if err != nil {
		return err
	}
	if rev == nil || isRevoked(rev, &identity.Subject{Kind: identity.SubjectClient, ID: selected.GetClientId(), Grant: selected}) != nil {
		return errWakeGrantChange
	}
	return nil
}

func (o *ownerControl) OpenWakeLink(ctx context.Context, req *relayv1.OpenWakeLinkRequest) (*relayv1.OpenWakeLinkResponse, error) {
	d, owner, err := o.ownerDoorbells(ctx)
	if err != nil {
		return nil, err
	}
	return d.OpenWakeLink(ctx, owner, req.Code)
}

// WakeLink is an agent asking for its own doorbell (`message wake`).
func (m *messageService) WakeLink(ctx context.Context, req *relayv1.WakeLinkRequest) (*relayv1.WakeLinkResponse, error) {
	p := peerFrom(ctx)
	if !strings.HasPrefix(p.subject.ID, "c_") {
		return nil, errf(connect.CodePermissionDenied, "agents ask for doorbells")
	}
	d := m.s.doorbellService()
	if d == nil {
		return nil, errNoDoorbells
	}
	return d.WakeLink(ctx, p.t.ownerID, p.subject.ID, req.Name)
}
