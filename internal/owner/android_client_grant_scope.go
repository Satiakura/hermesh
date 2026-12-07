package owner

import (
	"context"
	"errors"
	"math"
	"regexp"
	"slices"
	"strconv"
	"time"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	relayv1 "github.com/hermeshai/hermesh/gen/go/hermesh/relay/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/relay/v1/relayv1connect"
	"github.com/hermeshai/hermesh/pkg/identity"
)

var (
	editGrantID      = regexp.MustCompile(`^g_[0-7][0-9a-hjkmnp-tv-z]{25}$`)
	editGrantDevice  = regexp.MustCompile(`^[a-z2-7]{52}$`)
	editGrantProject = regexp.MustCompile(`^[a-z0-9][a-z0-9._-]{0,63}$`)
	editGrantAgent   = regexp.MustCompile(`^[a-z][a-z0-9-]{0,63}$`)
)

type AndroidClientGrantScope struct {
	Owner           string
	Device          string
	GrantID         string
	ClientID        string
	ExpectedVersion string
	Machines        []string
	Projects        []string
	Agents          []string
}

func (e AndroidClientGrantScope) Valid() bool {
	version, err := strconv.ParseUint(e.ExpectedVersion, 10, 63)
	return err == nil && version > 0 && version < math.MaxInt64 && strconv.FormatUint(version, 10) == e.ExpectedVersion &&
		screenID(e.Owner, 'o') && screenID(e.ClientID, 'c') && editGrantDevice.MatchString(e.Device) &&
		editGrantID.MatchString(e.GrantID) &&
		validEditedScope(e.Machines, func(machine string) bool { return screenID(machine, 'm') }) &&
		validEditedScope(e.Projects, editGrantProject.MatchString) && validEditedScope(e.Agents, editGrantAgent.MatchString)
}

func validEditedScope(items []string, valid func(string) bool) bool {
	if len(items) == 1 && items[0] == "*" {
		return true
	}
	if len(items) == 0 || len(items) > 256 {
		return false
	}
	seen := make(map[string]bool, len(items))
	for _, item := range items {
		if !valid(item) || seen[item] {
			return false
		}
		seen[item] = true
	}
	return true
}

func changedGrantScope() error {
	return connect.NewError(connect.CodeFailedPrecondition, errors.New("the workspace or reviewed grant changed"))
}

// UpdateAndroidClientGrantScope uses the ordinary signed grant format, but
// unlike UpdateClient it never renews a grant or writes unrelated policy fields.
func (d *Device) UpdateAndroidClientGrantScope(ctx context.Context, edit AndroidClientGrantScope) (*localv1.UpdateClientResponse, error) {
	if !edit.Valid() {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("the reviewed grant version and all three explicit scopes are required"))
	}
	o := d.owner()
	current := func() bool {
		if ctx.Err() != nil || o == nil || d.owner() != o {
			return false
		}
		o.mu.Lock()
		defer o.mu.Unlock()
		return edit.Owner == o.ownerID && o.rootPub != nil && edit.Device == identity.KeyID(o.rootPub) &&
			!o.removed && !o.signedOut && !o.wiping && o.leavingPhase == ""
	}
	if !current() {
		return nil, changedGrantScope()
	}
	ctl, _, err := o.control(ctx)
	if err != nil {
		return nil, err
	}
	original, err := readScopedClientGrant(ctx, ctl, o.trust, edit)
	if err != nil {
		return nil, err
	}
	version, _ := strconv.ParseUint(edit.ExpectedVersion, 10, 63)
	if original.Version != version || !current() {
		return nil, changedGrantScope()
	}
	next := proto.CloneOf(original)
	next.Version++
	next.MachineIds, next.ProjectIds, next.Agents = slices.Clone(edit.Machines), slices.Clone(edit.Projects), slices.Clone(edit.Agents)
	if sameEditedScope(original.MachineIds, next.MachineIds) && sameEditedScope(original.ProjectIds, next.ProjectIds) &&
		sameEditedScope(original.Agents, next.Agents) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("the grant scope is unchanged"))
	}
	if next.Custodian != "" && !o.mcpAllowed() {
		return nil, errMCPOff()
	}
	signed, err := o.signRoot(ctx, next)
	if err != nil {
		return nil, err
	}
	if !current() {
		return nil, changedGrantScope()
	}
	// A trusted device may update or revoke this grant while Android is
	// confirming the signature. Then the reviewed version cannot be used.
	now, err := readScopedClientGrant(ctx, ctl, o.trust, edit)
	if err != nil || !proto.Equal(original, now) || !current() {
		return nil, changedGrantScope()
	}
	if next.Custodian != "" && !o.mcpAllowed() {
		return nil, errMCPOff()
	}
	if _, err := ctl.PublishGrant(ctx, &relayv1.PublishGrantRequest{Grant: signed[0]}); err != nil {
		return nil, err
	}
	// Older relays ignore a version they already have without reporting an
	// error. Verify the exact signed winner before invalidating prior versions.
	winner, err := readScopedClientGrant(ctx, ctl, o.trust, edit)
	if err != nil || !proto.Equal(next, winner) || !current() {
		return nil, changedGrantScope()
	}
	version, acks, err := o.finishGrantPublish(ctx, next, signed[0])
	o.wrote(ctx, err, true)
	if err != nil {
		return nil, err
	}
	return &localv1.UpdateClientResponse{GrantVersion: version, Acks: acks}, nil
}

func sameEditedScope(a, b []string) bool {
	return slices.Equal(slices.Sorted(slices.Values(a)), slices.Sorted(slices.Values(b)))
}

func readScopedClientGrant(ctx context.Context, ctl relayv1connect.OwnerControlServiceClient,
	trust *identity.Trust, edit AndroidClientGrantScope) (*identityv1.Grant, error) {
	res, err := ctl.ListClients(ctx, &relayv1.ListClientsRequest{})
	if err != nil {
		return nil, err
	}
	var selected *identityv1.Grant
	for _, entry := range res.GetClients() {
		var key identityv1.Grant
		if identity.Unverified(entry.GetGrant(), &key) != nil || key.GetGrantId() != edit.GrantID {
			continue
		}
		g, _, verify := trust.VerifyGrant(entry.GetGrant(), time.Now())
		if selected != nil || entry.GetRevoked() || verify != nil || g.GetOwnerId() != edit.Owner || g.GetClientId() != edit.ClientID ||
			g.GetHerMachineId() != "" || !g.GetExpiresAt().IsValid() || !time.Now().Before(g.GetExpiresAt().AsTime()) {
			return nil, changedGrantScope()
		}
		selected = g
	}
	if selected == nil {
		return nil, changedGrantScope()
	}
	return selected, nil
}
