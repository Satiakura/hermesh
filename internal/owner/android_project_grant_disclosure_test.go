package owner

import (
	"slices"
	"strings"
	"testing"
	"time"

	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	relayv1 "github.com/hermeshai/hermesh/gen/go/hermesh/relay/v1"
	"github.com/hermeshai/hermesh/pkg/identity"
)

func TestAndroidProjectGrantDisclosureRequiresLiveSignedAuthority(t *testing.T) {
	root, err := identity.GenerateKey()
	if err != nil {
		t.Fatal(err)
	}
	badRoot, err := identity.GenerateKey()
	if err != nil {
		t.Fatal(err)
	}
	ownerKey := identity.MarshalPublicKey(root.Public())
	ownerID := identity.OwnerID(ownerKey)
	trust := identity.NewTrust(ownerID)
	sign := func(msg proto.Message, key *identity.SoftwareKey) *identityv1.Signed {
		t.Helper()
		item, err := identity.Sign(msg, key)
		if err != nil {
			t.Fatal(err)
		}
		return item
	}
	if _, err := trust.AcceptRootChain(&identityv1.RootChain{Certs: []*identityv1.Signed{
		sign(&identityv1.RootCert{OwnerId: ownerID, Version: 1,
			RootKeys: []*identityv1.RootKey{{PublicKey: ownerKey}}}, root),
	}}); err != nil {
		t.Fatal(err)
	}
	now := time.Date(2026, 1, 2, 0, 0, 0, 0, time.UTC)
	const machine = "m_fixture"
	const project = "new-project"
	grant := func(id, label string, machines, projects []string, start, end time.Time) *identityv1.Grant {
		return &identityv1.Grant{OwnerId: ownerID, GrantId: id, Version: 1, ClientId: identity.ClientID(ownerKey),
			ClientPublicKey: ownerKey, ClientLabel: label, MachineIds: machines, ProjectIds: projects,
			NotBefore: timestamppb.New(start), ExpiresAt: timestamppb.New(end)}
	}
	active := func(id, label string, machines, projects []string) *identityv1.Grant {
		return grant(id, label, machines, projects, now.Add(-time.Hour), now.Add(time.Hour))
	}
	entry := func(g *identityv1.Grant) *relayv1.ClientEntry { return &relayv1.ClientEntry{Grant: sign(g, root)} }
	both := []string{machine}
	all := []string{"*"}
	wildcard := entry(active("wildcard", " Z\u202eoe\n ", both, append([]string{project}, all...)))
	named := entry(active("named", "\t\u200b", all, []string{project}))
	forged := &relayv1.ClientEntry{Grant: sign(active("forged", "unverified", both, all), badRoot)}
	rewritten := entry(active("rewritten", "tampered", both, all))
	rewritten.Grant.Body[5] ^= 1
	otherMachine := entry(active("machine", "Wrong machine", []string{"m_other"}, all))
	otherMachine.MachineIds = all // unsigned display metadata cannot widen the signed machine scope
	noScope := entry(active("missing", "No scope", both, nil))
	expired := entry(grant("expired", "Expired", both, all, now.Add(-time.Hour), now.Add(-time.Second)))
	future := entry(grant("future", "Future", both, all, now.Add(time.Second), now.Add(time.Hour)))
	revoked := entry(active("revoked", "Revoked", both, all))
	revoked.Revoked = true
	foreign := active("foreign", "Wrong workspace", both, all)
	foreign.OwnerId = identity.OwnerID(identity.MarshalPublicKey(badRoot.Public()))
	result, err := projectGrantLabels(trust, &relayv1.ListClientsResponse{Clients: []*relayv1.ClientEntry{
		wildcard, named, forged, rewritten, otherMachine, noScope, expired, future, revoked, entry(foreign),
	}}, machine, project, now)
	if err != nil || !slices.Equal(result.AllProjects, []string{"Zoe"}) || !slices.Equal(result.NamedProject, []string{"Unnamed agent"}) {
		t.Fatalf("expected only authenticated display labels with exact active scopes: %v (%v)", result, err)
	}
	long := strings.Repeat("界", 129)
	if plainProjectGrantLabel(long) != strings.Repeat("界", 128) {
		t.Fatal("grant label bound must preserve complete Unicode characters")
	}
}
