package mobile

import (
	"context"
	"encoding/json"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	machinev1 "github.com/hermeshai/hermesh/gen/go/hermesh/machine/v1"
	relayv1 "github.com/hermeshai/hermesh/gen/go/hermesh/relay/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/relay/v1/relayv1connect"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/connaddr"
	"github.com/hermeshai/hermesh/internal/machine"
	"github.com/hermeshai/hermesh/internal/owner"
	"github.com/hermeshai/hermesh/internal/peer"
	"github.com/hermeshai/hermesh/internal/runtime"
	"github.com/hermeshai/hermesh/internal/runtime/scripted"
	"github.com/hermeshai/hermesh/pkg/identity"
	"github.com/hermeshai/hermesh/pkg/relay"
)

func TestAndroidAgentGrantViaRelay(t *testing.T) {
	log := slog.New(slog.DiscardHandler)
	rs, err := relay.New(relay.Config{DataDir: t.TempDir(), Logger: log})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = rs.Close() })
	server := httptest.NewTLSServer(rs.Handler())
	t.Cleanup(server.Close)
	claim, err := rs.ClaimCode()
	if err != nil {
		t.Fatal(err)
	}
	device, err := owner.Open(owner.Config{DataDir: t.TempDir(), Logger: log,
		NoLocalMachine: true, HTTPClient: server.Client()})
	if err != nil {
		t.Fatal(err)
	}
	phone := &Core{o: device, handler: device.LocalHandler(), log: log, streams: map[int64]*ffiStream{}}
	phone.Resume()
	t.Cleanup(phone.o.Close)
	t.Cleanup(phone.Pause)
	var signedGrant atomic.Pointer[identityv1.Grant]
	var revokeBeforeSignature atomic.Bool
	startAndroidTestSignerWithApproval(t, phone, func(request *localv1.SigningRequest) bool {
		var proposed identityv1.Grant
		if identity.MessageType(&proposed) != request.GetType() || proto.Unmarshal(request.GetBody(), &proposed) != nil {
			return true
		}
		if revokeBeforeSignature.CompareAndSwap(true, false) {
			err := androidTestJSONCall(phone, "RevokeClient", &localv1.RevokeClientRequest{
				GrantId: proposed.GrantId,
			}, &localv1.RevokeClientResponse{})
			if err != nil {
				t.Errorf("revoke grant while the signer is confirming: %v", err)
				return false
			}
		}
		signedGrant.Store(&proposed)
		return true
	})
	call := func(method string, request, response proto.Message) {
		t.Helper()
		if err := androidTestJSONCall(phone, method, request, response); err != nil {
			t.Fatal(err)
		}
	}
	setup := &localv1.SetupResponse{}
	call("Setup", &localv1.SetupRequest{RelayUrl: server.URL, ClaimCode: claim,
		RootLabel: "Test Android", RootPlatform: "android"}, setup)
	var status localv1.GetStatusResponse
	call("GetStatus", &localv1.GetStatusRequest{}, &status)
	relayURL, pinnedOwner, err := connaddr.Parse(status.GetConnectAddress())
	if err != nil || relayURL != status.GetRelayUrl() || relayURL != server.URL || pinnedOwner != setup.OwnerId ||
		status.GetOwnerId() != pinnedOwner || status.GetDeviceKeyId() == "" || !status.GetInitialized() {
		t.Fatal("Android did not get the verified TLS relay and owner connection address")
	}

	ctx, cancel := context.WithTimeout(t.Context(), 45*time.Second)
	defer cancel()
	host := androidGrantScopeHost(t, ctx, phone, relayURL, pinnedOwner, server.Client(), log)
	machineID := host.MachineID()
	for _, id := range []string{"alpha", "beta", "private"} {
		call("AddProject", &localv1.AddProjectRequest{MachineId: machineID, ProjectId: id,
			Path: t.TempDir(), Workspace: identityv1.Workspace_WORKSPACE_IN_PLACE}, &localv1.AddProjectResponse{})
	}
	ownerProjects := &localv1.ListProjectsResponse{}
	for {
		call("ListProjects", &localv1.ListProjectsRequest{MachineId: machineID}, ownerProjects)
		if len(ownerProjects.Projects) == 3 && len(ownerProjects.Unreachable) == 0 {
			break
		}
		select {
		case <-ctx.Done():
			t.Fatalf("Android did not get the three registered projects on the chosen machine: %v", ownerProjects)
		case <-time.After(50 * time.Millisecond):
		}
	}
	ownerProviders := &sessionv1.ListProvidersResponse{}
	call("/hermesh.session.v1.SessionService/ListProviders", &sessionv1.ListProvidersRequest{
		MachineId: machineID, ProjectId: "alpha",
	}, ownerProviders)
	if !slices.ContainsFunc(ownerProviders.Providers, func(p *sessionv1.ProviderInstance) bool {
		return p.InstanceId == "scripted"
	}) {
		t.Fatalf("no third provider to exclude from the grant: %v", ownerProviders)
	}

	agent, err := identity.GenerateKey()
	if err != nil {
		t.Fatal(err)
	}
	const kind = identityv1.PairingKind_PAIRING_KIND_CLIENT
	publicKey := identity.MarshalPublicKey(agent.Public())
	signingRequest, err := identity.Sign(&identityv1.PairingRequest{
		Kind: kind, OwnerId: pinnedOwner,
		Label: "Test agent", SubjectPublicKey: publicKey,
		CreatedAt: timestamppb.Now(),
	}, agent)
	if err != nil {
		t.Fatal(err)
	}
	public := relayv1connect.NewRelayPublicServiceClient(server.Client(), relayURL)
	submit, err := public.SubmitPairing(ctx, &relayv1.SubmitPairingRequest{Request: signingRequest})
	if err != nil {
		t.Fatal(err)
	}
	var lookup localv1.LookupPairingResponse
	call("LookupPairing", &localv1.LookupPairingRequest{Code: submit.Code}, &lookup)
	details := lookup.GetDetails()
	if details.GetKind() != kind || details.GetSubjectId() != identity.ClientID(publicKey) ||
		details.GetCode() != submit.GetCode() || details.GetConfirmed() ||
		details.GetVerificationCode() != identity.VerificationCode(kind, publicKey, pinnedOwner) {
		t.Fatal("Android did not receive the comparison code for the key that used its pinned connection address")
	}
	spec := &localv1.GrantSpec{
		Label: "Test agent", MachineIds: []string{machineID}, ProjectIds: []string{"alpha", "beta"},
		Agents: []string{"claude", "codex"}, TaskVisibility: identityv1.TaskVisibility_TASK_VISIBILITY_OWN,
		TtlDays: 7, MaxConcurrentSessions: 1, MaxRuntimeMode: identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED,
	}
	approval := &localv1.ApproveClientPairingResponse{}
	call("ApproveClientPairing", &localv1.ApproveClientPairingRequest{Code: submit.Code, Spec: spec}, approval)
	pair, err := public.WaitPairing(ctx, &relayv1.WaitPairingRequest{
		Code: submit.Code, KnownOwnerId: setup.OwnerId,
	})
	if err != nil {
		t.Fatal(err)
	}
	if !pair.Done || pair.Credentials.GetGrant() == nil {
		t.Fatalf("agent could not collect the signed grant: %v", pair)
	}
	trust := identity.NewTrust(setup.OwnerId)
	if _, err := trust.AcceptRootChain(pair.Credentials.RootChain); err != nil {
		t.Fatal(err)
	}
	grant, _, err := trust.VerifyGrant(pair.Credentials.GetGrant(), time.Now())
	if err != nil {
		t.Fatal(err)
	}
	if approval.GetClientId() != details.GetSubjectId() || approval.GetClientId() != grant.ClientId ||
		grant.GrantId != approval.GrantId || !slices.Equal(grant.MachineIds, spec.MachineIds) ||
		!slices.Equal(grant.ProjectIds, spec.ProjectIds) || !slices.Equal(grant.Agents, spec.Agents) ||
		grant.TaskVisibility != spec.TaskVisibility || grant.MaxConcurrentSessions != spec.MaxConcurrentSessions ||
		grant.MaxRuntimeMode != spec.MaxRuntimeMode {
		t.Fatalf("signed grant broadened or did not preserve the review: %v", grant)
	}
	dialer := peer.Dialer{RelayURL: server.URL, HTTPClient: server.Client(), Role: relayv1.Role_ROLE_CLIENT,
		Key: agent, Trust: trust, Credentials: func() *identityv1.Credentials { return pair.Credentials }}
	connection, err := dialer.Connect(ctx)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = connection.Close() })
	target, err := connection.Machine(ctx, machineID)
	if err != nil {
		t.Fatal(err)
	}
	visible, err := target.Info.ListProjects(ctx, &machinev1.ListProjectsRequest{})
	if err != nil {
		t.Fatal(err)
	}
	var projects []string
	for _, row := range visible.Projects {
		projects = append(projects, row.ProjectId)
	}
	slices.Sort(projects)
	if !slices.Equal(projects, spec.ProjectIds) {
		t.Fatalf("execution machine did not filter projects by the reviewed grant: %v", projects)
	}
	for _, project := range projects {
		catalog, err := target.Session.ListProviders(ctx, &sessionv1.ListProvidersRequest{ProjectId: project})
		if err != nil {
			t.Fatal(err)
		}
		var providers []string
		for _, row := range catalog.Providers {
			providers = append(providers, row.InstanceId)
		}
		slices.Sort(providers)
		if !slices.Equal(providers, spec.Agents) {
			t.Fatalf("project %s did not filter providers by the reviewed grant: %v", project, providers)
		}
	}
	verifyAndroidGrantActivity(t, ctx, phone, target, setup.OwnerId, grant)
	client := func(version uint64, revoked bool) *localv1.Client {
		t.Helper()
		for deadline := time.Now().Add(6 * time.Second); time.Now().Before(deadline); time.Sleep(50 * time.Millisecond) {
			clients := &localv1.ListClientsResponse{}
			call("ListClients", &localv1.ListClientsRequest{}, clients)
			present := false
			for _, c := range clients.Clients {
				if c.GrantId == approval.GrantId {
					present = true
					if c.GrantVersion >= version && c.Revoked == revoked {
						return c
					}
				}
			}
			if revoked && !present {
				return nil
			}
		}
		t.Fatalf("the Android owner did not observe grant version %d, revoked %v", version, revoked)
		return nil
	}
	rename := &localv1.RenameClientResponse{}
	call("RenameClient", &localv1.RenameClientRequest{GrantId: approval.GrantId, Label: "Renamed agent"}, rename)
	renamed := client(rename.GrantVersion, false)
	if renamed.Label != "Renamed agent" || !proto.Equal(renamed.ExpiresAt, grant.ExpiresAt) {
		t.Fatalf("rename changed expiry or did not change the name: %v", renamed)
	}
	renewSpec := proto.CloneOf(renamed.Spec)
	renewSpec.TtlDays = 30
	renew := &localv1.UpdateClientResponse{}
	call("UpdateClient", &localv1.UpdateClientRequest{GrantId: approval.GrantId, Spec: renewSpec}, renew)
	renewed := client(renew.GrantVersion, false)
	if !proto.Equal(renewed.Spec, renewSpec) || !renewed.ExpiresAt.AsTime().After(renamed.ExpiresAt.AsTime()) {
		t.Fatalf("renewal changed scope or did not extend expiry: %v", renewed)
	}

	// Android's scope editor must use the exact reviewed version and preserve
	// the expiry and limits of the last signed grant.
	previous := signedGrant.Load()
	if previous.GetVersion() != renew.GrantVersion {
		t.Fatalf("missing reviewed signed grant: %v", previous)
	}
	edit := map[string]any{
		"owner": status.GetOwnerId(), "device": status.GetDeviceKeyId(), "grantId": approval.GetGrantId(),
		"clientId": approval.GetClientId(), "expectedVersion": strconv.FormatUint(renew.GrantVersion, 10),
		"machineIds": []string{machineID}, "projectIds": []string{"beta"}, "agents": []string{"codex"},
	}
	invokeEdit := func(input map[string]any, wantCode string) *localv1.UpdateClientResponse {
		t.Helper()
		wire, err := json.Marshal(input)
		if err != nil {
			t.Fatal(err)
		}
		payload, code, msg := phone.InvokeUnaryJSON("AndroidUpdateClientGrantScope", wire, 20*time.Second)
		if code != wantCode {
			t.Fatalf("change scope: got %q %q, want %q", code, msg, wantCode)
		}
		if code != "" {
			return nil
		}
		reply := &localv1.UpdateClientResponse{}
		if err := protojson.Unmarshal(payload, reply); err != nil {
			t.Fatal(err)
		}
		return reply
	}
	for field, value := range map[string]any{
		"owner": "o_" + strings.Repeat("a", 24), "device": strings.Repeat("a", 52), "clientId": "c_" + strings.Repeat("a", 24),
		"expectedVersion": strconv.FormatUint(renamed.GrantVersion, 10),
	} {
		before := edit[field]
		edit[field] = value
		invokeEdit(edit, "failed_precondition")
		edit[field] = before
	}
	edit["ttlDays"] = 90
	invokeEdit(edit, "invalid_argument")
	delete(edit, "ttlDays")
	edit["projectIds"] = []string{"*", "beta"}
	invokeEdit(edit, "invalid_argument")
	edit["projectIds"] = []string{"beta"}
	if signedGrant.Load() != previous {
		t.Fatal("a stale or malformed request reached the Android signing review")
	}
	changed := invokeEdit(edit, "")
	after := signedGrant.Load()
	expected := proto.CloneOf(previous)
	expected.Version++
	expected.ProjectIds = []string{"beta"}
	expected.Agents = []string{"codex"}
	readBack := client(changed.GetGrantVersion(), false)
	if changed.GetGrantVersion() != expected.Version || !proto.Equal(expected, after) ||
		!proto.Equal(readBack.GetExpiresAt(), previous.GetExpiresAt()) ||
		!slices.Equal(readBack.GetSpec().GetProjectIds(), expected.ProjectIds) ||
		!slices.Equal(readBack.GetSpec().GetAgents(), expected.Agents) {
		t.Fatalf("grant editor changed unrelated signed settings or lost exact scope: signed=%v, relay=%v", after, readBack)
	}
	invokeEdit(edit, "failed_precondition") // identical retry is now stale, before showing another signer review.
	if signedGrant.Load() != after {
		t.Fatal("retrying a stale generation reached the Android signing review")
	}
	edit["expectedVersion"] = strconv.FormatUint(changed.GetGrantVersion(), 10)
	edit["projectIds"] = []string{"alpha"}
	revokeBeforeSignature.Store(true)
	invokeEdit(edit, "failed_precondition")
	if revokeBeforeSignature.Load() || signedGrant.Load().GetVersion() != expected.Version+1 {
		t.Fatal("fixture did not reach the signing confirmation before revocation")
	}
	client(changed.GetGrantVersion(), true)
}

// The agent creates metadata only; it never starts a turn or runs a tool.
// Verify the owner Watch projection used by Android's first-task and grant activity screens.
func verifyAndroidGrantActivity(t *testing.T, ctx context.Context, phone *Core, machine *peer.Machine, owner string, grant *identityv1.Grant) {
	t.Helper()
	var trusted localv1.GetStatusResponse
	if err := androidTestJSONCall(phone, "GetStatus", &localv1.GetStatusRequest{}, &trusted); err != nil {
		t.Fatal(err)
	}
	const title, project, agent = "Grant activity fixture", "alpha", "codex"
	for _, outside := range []struct{ project, agent string }{{"private", agent}, {project, "scripted"}} {
		if _, err := machine.Session.StartSession(ctx, &sessionv1.StartSessionRequest{
			MachineId: machine.MachineID, ProjectId: outside.project,
			ModelSelection: &sessionv1.ModelSelection{InstanceId: outside.agent},
			RuntimeMode:    identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED,
		}); connect.CodeOf(err) != connect.CodePermissionDenied {
			t.Fatalf("start outside the signed grant (project %q, agent %q): got %v", outside.project, outside.agent, err)
		}
	}
	started, err := machine.Session.StartSession(ctx, &sessionv1.StartSessionRequest{
		MachineId: machine.MachineID, ProjectId: project, Title: title,
		ModelSelection: &sessionv1.ModelSelection{InstanceId: agent},
		RuntimeMode:    identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED,
	})
	if err != nil {
		t.Fatal(err)
	}
	created := started.GetSession()
	id := created.GetSessionId()
	if id == "" || started.InitialRun != nil || created.GetCreatedAt().CheckValid() != nil {
		t.Fatalf("expected only session metadata without starting a turn: %v", started)
	}
	stream := phone.OpenJSONStream("Watch", nil)
	defer phone.CloseStream(stream)
	closeOnTimeout := context.AfterFunc(ctx, func() { phone.CloseStream(stream) })
	defer closeOnTimeout()
	var ownerMatches, grantMatches, sessionMatches bool
	for !ownerMatches || !grantMatches || !sessionMatches {
		body, end, code, description := phone.NextStreamFrame(stream)
		if end || code != "" {
			t.Fatalf("wait for exact Android grant activity metadata: ended=%v %s %s", end, code, description)
		}
		var frame localv1.WatchResponse
		if err := protojson.Unmarshal(body, &frame); err != nil {
			t.Fatal(err)
		}
		if status := frame.Status; status != nil {
			if status.GetOwnerId() != owner || status.GetDeviceKeyId() == "" ||
				status.GetDeviceKeyId() != trusted.GetDeviceKeyId() || status.GetSignedOut() {
				t.Fatalf("grant activity was not attributed to the trusted owner/device: %v", status)
			}
			ownerMatches = true
		}
		for _, client := range frame.Clients {
			if client.GrantId == grant.GrantId && client.ClientId == grant.ClientId && !client.Revoked {
				grantMatches = true
			}
		}
		for _, session := range frame.Sessions {
			if session.SessionId != id {
				continue
			}
			if session.GetCreatedBy() != grant.ClientId || session.GetActor().GetId() != grant.ClientId ||
				session.GetActor().GetKind() != sessionv1.ActorKind_ACTOR_KIND_EXTERNAL_AGENT ||
				session.GetActor().GetGrantId() != grant.GrantId ||
				session.Title != title || session.MachineId != machine.MachineID || session.ProjectId != project ||
				session.GetAgent() != agent || session.GetModelSelection().GetInstanceId() != agent ||
				!proto.Equal(session.GetCreatedAt(), created.GetCreatedAt()) || session.UpdatedAt == nil {
				t.Fatalf("Android Watch lost or changed the authenticated creator or activity metadata: %v", session)
			}
			sessionMatches = true
		}
	}
}

// Register a real isolated execution machine using only deterministic
// providers. The grant assertions never start an agent on it.
func androidGrantScopeHost(t *testing.T, ctx context.Context, core *Core, relayURL, ownerID string, httpClient *http.Client, log *slog.Logger) *machine.Machine {
	t.Helper()
	host, err := machine.Open(machine.Config{
		DataDir: filepath.Join(t.TempDir(), "machine"), Logger: log, HTTPClient: httpClient,
		Drivers: map[string]runtime.Driver{"codex": scripted.NewDriver(), "claude": scripted.NewDriver(), "scripted": scripted.NewDriver()},
		Discoverers: map[string]machine.AgentDiscoverer{
			"codex": grantScopeDiscovery("codex"), "claude": grantScopeDiscovery("claude"),
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = host.Close() })
	codes := make(pairingCodeWriter, 1)
	paired := make(chan error, 1)
	go func() {
		paired <- host.Pair(ctx, connaddr.Format(relayURL, ownerID), "Grant fixture", codes, machine.PairOptions{})
	}()
	select {
	case code := <-codes:
		if err := androidTestJSONCall(core, "ApproveMachinePairing", &localv1.ApproveMachinePairingRequest{
			Code: code, MachineName: "Grant fixture",
		}, &localv1.ApproveMachinePairingResponse{}); err != nil {
			t.Fatal(err)
		}
	case err := <-paired:
		t.Fatalf("no pairing code: %v", err)
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	select {
	case err := <-paired:
		if err != nil {
			t.Fatal(err)
		}
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	work, stop := context.WithCancel(t.Context())
	done := make(chan struct{})
	go func() {
		defer close(done)
		_ = host.Run(work)
	}()
	t.Cleanup(func() {
		stop()
		<-done
	})
	for {
		var machines localv1.ListMachinesResponse
		if err := androidTestJSONCall(core, "ListMachines", &localv1.ListMachinesRequest{}, &machines); err != nil {
			t.Fatal(err)
		}
		for _, row := range machines.Machines {
			if row.MachineId != host.MachineID() || !row.Online {
				continue
			}
			var ready []string
			for _, agent := range row.GetStatus().GetAgents() {
				if agent.Available && agent.LoggedIn && !agent.Disabled {
					ready = append(ready, agent.Name)
				}
			}
			if slices.Contains(ready, "claude") && slices.Contains(ready, "codex") {
				return host
			}
		}
		select {
		case <-ctx.Done():
			t.Fatalf("Android did not get the selected machine’s coding agents: %v", &machines)
		case <-time.After(50 * time.Millisecond):
		}
	}
}

type grantScopeDiscovery string

func (name grantScopeDiscovery) Discover(context.Context) runtime.Info {
	return runtime.Info{Name: string(name), Available: true, LoggedIn: true}
}
