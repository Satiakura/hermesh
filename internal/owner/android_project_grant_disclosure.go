package owner

import (
	"context"
	"errors"
	"slices"
	"strings"
	"time"
	"unicode"

	"connectrpc.com/connect"

	relayv1 "github.com/hermeshai/hermesh/gen/go/hermesh/relay/v1"
	"github.com/hermeshai/hermesh/pkg/identity"
)

type AndroidProjectGrantDisclosure struct {
	AllProjects  []string `json:"allProjects"`
	NamedProject []string `json:"namedProject"`
}

const maxProjectGrantLabels = 512

func ValidAndroidProjectGrantTarget(owner, device, machine, project string) bool {
	if !screenID(owner, 'o') || !screenID(machine, 'm') || len(device) != 52 || project == "" ||
		len(project) > 64 || project == "scratch" {
		return false
	}
	for _, c := range device {
		if !(c >= 'a' && c <= 'z' || c >= '2' && c <= '7') {
			return false
		}
	}
	for i, c := range project {
		if !(c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || i > 0 && (c == '.' || c == '_' || c == '-')) {
			return false
		}
	}
	return true
}

// ReadAndroidProjectGrantDisclosure asks the authenticated relay, which
// supplies only current nonrevoked grant versions. Each grant and the selected
// machine still need to verify against this workspace's current root keys.
// The replica and the historical, unsigned UI fallback are not used.
func (d *Device) ReadAndroidProjectGrantDisclosure(ctx context.Context, ownerID, device, machine, project string) (*AndroidProjectGrantDisclosure, error) {
	if !ValidAndroidProjectGrantTarget(ownerID, device, machine, project) {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("the exact workspace, computer, and project ID are required"))
	}
	changed := connect.NewError(connect.CodeFailedPrecondition, errors.New("the selected workspace or computer changed"))
	unavailable := connect.NewError(connect.CodeUnavailable, errors.New("could not verify current agent grants"))
	o := d.owner()
	currentTrust := func() *identity.Trust {
		if o == nil || ctx.Err() != nil || d.owner() != o {
			return nil
		}
		o.mu.Lock()
		defer o.mu.Unlock()
		if o.ownerID != ownerID || o.rootPub == nil || identity.KeyID(o.rootPub) != device ||
			o.signedOut || o.removed || o.wiping || o.leavingPhase != "" {
			return nil
		}
		return o.trust
	}
	if currentTrust() == nil {
		return nil, changed
	}
	ctl, _, err := o.control(ctx)
	if err != nil {
		return nil, unavailable
	}
	machines, err := ctl.ListMachines(ctx, &relayv1.ListMachinesRequest{})
	if err != nil || machines == nil {
		return nil, unavailable
	}
	current := currentTrust()
	if current == nil {
		return nil, changed
	}
	trust := identity.NewTrust(ownerID)
	if _, err := trust.AcceptRootChain(current.RootChain()); err != nil {
		return nil, unavailable
	}
	if _, err := trust.AcceptRootChain(machines.GetRootChain()); err != nil ||
		trust.RootVersion() != uint64(len(machines.GetRootChain().GetCerts())) {
		return nil, unavailable
	}
	trustedDevice := false
	for _, key := range trust.Root().GetRootKeys() {
		if identity.Fingerprint(key.GetPublicKey()) == device {
			trustedDevice = true
			break
		}
	}
	trustedMachine := false
	for _, entry := range machines.GetMachines() {
		cert, _, err := trust.VerifyMachineCert(entry.GetMachineCert())
		if err == nil && cert.GetMachineId() == machine {
			trustedMachine = true
			break
		}
	}
	if !trustedDevice || !trustedMachine {
		return nil, changed
	}
	clients, err := ctl.ListClients(ctx, &relayv1.ListClientsRequest{})
	if err != nil || clients == nil {
		return nil, unavailable
	}
	result, err := projectGrantLabels(trust, clients, machine, project, time.Now())
	if fresh := currentTrust(); fresh == nil || fresh.RootVersion() > trust.RootVersion() {
		return nil, changed
	}
	return result, err
}

func projectGrantLabels(trust *identity.Trust, list *relayv1.ListClientsResponse, machine, project string,
	now time.Time) (*AndroidProjectGrantDisclosure, error) {
	result := &AndroidProjectGrantDisclosure{AllProjects: []string{}, NamedProject: []string{}}
	ids := make(map[string]bool)
	for _, entry := range list.GetClients() {
		if entry.GetRevoked() {
			continue
		}
		grant, _, err := trust.VerifyGrant(entry.GetGrant(), now)
		if err != nil || grant.GetGrantId() == "" || grant.GetVersion() == 0 ||
			!grant.GetExpiresAt().IsValid() || !now.Before(grant.GetExpiresAt().AsTime()) ||
			grant.GetNotBefore() != nil && (!grant.GetNotBefore().IsValid() || now.Before(grant.GetNotBefore().AsTime())) ||
			!identity.Allows(grant.GetMachineIds(), machine) || !identity.Allows(grant.GetProjectIds(), project) {
			continue
		}
		if ids[grant.GetGrantId()] || len(ids) >= maxProjectGrantLabels {
			return nil, connect.NewError(connect.CodeUnavailable, errors.New("could not verify all matching agent grants"))
		}
		ids[grant.GetGrantId()] = true
		label := plainProjectGrantLabel(grant.GetClientLabel())
		if slices.Contains(grant.GetProjectIds(), "*") {
			result.AllProjects = append(result.AllProjects, label)
		} else {
			result.NamedProject = append(result.NamedProject, label)
		}
	}
	slices.Sort(result.AllProjects)
	slices.Sort(result.NamedProject)
	return result, nil
}

func plainProjectGrantLabel(label string) string {
	var shown strings.Builder
	count := 0
	for _, c := range label {
		if unicode.IsControl(c) || unicode.In(c, unicode.Cf, unicode.Zl, unicode.Zp) {
			continue
		}
		shown.WriteRune(c)
		count++
		if count == 128 {
			break
		}
	}
	if text := strings.TrimSpace(shown.String()); text != "" {
		return text
	}
	return "Unnamed agent"
}
