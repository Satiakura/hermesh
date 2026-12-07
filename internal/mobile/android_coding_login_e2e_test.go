package mobile

import (
	"bytes"
	"context"
	"log/slog"
	"net/http/httptest"
	"path/filepath"
	"sync/atomic"
	"testing"
	"time"

	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/connaddr"
	"github.com/hermeshai/hermesh/internal/machine"
	"github.com/hermeshai/hermesh/internal/owner"
	"github.com/hermeshai/hermesh/internal/runtime"
	"github.com/hermeshai/hermesh/internal/runtime/scripted"
	"github.com/hermeshai/hermesh/pkg/relay"
)

type androidCodingLoginDriver struct {
	*scripted.Driver
	loggedIn     atomic.Bool
	discoveries  atomic.Int32
	limits       atomic.Int32
	projectReads atomic.Int32
	projectDir   string
	version      string
}

func (d *androidCodingLoginDriver) Discover(context.Context) runtime.Info {
	d.discoveries.Add(1)
	return runtime.Info{
		Name: "codex", Available: true, LoggedIn: d.loggedIn.Load(), Version: d.version,
		ModelsState: runtime.ModelsKnown, Models: []runtime.Model{{ID: "fixture-coding", Name: "Fixture"}},
		Own: runtime.Settings{Model: "fixture-coding"},
	}
}

func (d *androidCodingLoginDriver) Probe(ctx context.Context, config *sessionv1.ProviderInstanceConfig, workdir string) runtime.ProbeResult {
	if filepath.Clean(workdir) == filepath.Clean(d.projectDir) {
		d.projectReads.Add(1)
	}
	probe := d.Driver.Probe(ctx, config, workdir)
	probe.AuthLabel = "" // Use the machine's actual signed-in check, not an account override.
	probe.Authenticated = d.loggedIn.Load()
	probe.Version = d.version
	return probe
}

func (d *androidCodingLoginDriver) ReadLimits(context.Context) *runtime.Limits {
	d.limits.Add(1)
	return nil
}

// The same agent and project labels on two signed computers must not mix login
// status. Refresh only probes; the first real task needs a new explicit start.
func TestAndroidCodingLoginRecoveryViaSignedRelay(t *testing.T) {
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
	device, err := owner.Open(owner.Config{DataDir: t.TempDir(), Logger: log, NoLocalMachine: true, HTTPClient: server.Client()})
	if err != nil {
		t.Fatal(err)
	}
	core := &Core{o: device, handler: device.LocalHandler(), log: log, streams: map[int64]*ffiStream{}}
	core.Resume()
	t.Cleanup(func() { core.Pause(); device.Close() })
	startAndroidTestSigner(t, core)
	call := func(method string, req, reply proto.Message) {
		t.Helper()
		if err := androidTestJSONCall(core, method, req, reply); err != nil {
			t.Fatal(err)
		}
	}
	var setup localv1.SetupResponse
	call("Setup", &localv1.SetupRequest{RelayUrl: server.URL, ClaimCode: claim, RootLabel: "Android", RootPlatform: "android"}, &setup)
	var profile localv1.GetStatusResponse
	call("GetStatus", &localv1.GetStatusRequest{}, &profile)
	scoped := func(method string, request, reply proto.Message, want string) {
		t.Helper()
		if code, detail := androidScopedQueue(t, core, setup.GetOwnerId(), profile.GetDeviceKeyId(), method, request, reply); code != want {
			t.Fatalf("%s returned %q (%s), want %q", method, code, detail, want)
		}
	}
	ctx, cancel := context.WithTimeout(t.Context(), 35*time.Second)
	defer cancel()
	const project = "login-fixture"
	paired := func(driver *androidCodingLoginDriver) *machine.Machine {
		t.Helper()
		host, err := machine.Open(machine.Config{DataDir: t.TempDir(), Logger: log, HTTPClient: server.Client(),
			Drivers:     map[string]runtime.Driver{"codex": driver},
			Discoverers: map[string]machine.AgentDiscoverer{"codex": driver}})
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = host.Close() })
		codes, pairing := make(pairingCodeWriter, 1), make(chan error, 1)
		go func() {
			pairing <- host.Pair(ctx, connaddr.Format(server.URL, setup.GetOwnerId()), "Shared label", codes, machine.PairOptions{})
		}()
		select {
		case code := <-codes:
			call("ApproveMachinePairing", &localv1.ApproveMachinePairingRequest{Code: code}, &localv1.ApproveMachinePairingResponse{})
		case err := <-pairing:
			t.Fatalf("no signed pairing code: %v", err)
		case <-ctx.Done():
			t.Fatal(ctx.Err())
		}
		select {
		case err := <-pairing:
			if err != nil {
				t.Fatal(err)
			}
		case <-ctx.Done():
			t.Fatal(ctx.Err())
		}
		hostCtx, stop := context.WithCancel(t.Context())
		done := make(chan struct{})
		go func() { defer close(done); _ = host.Run(hostCtx) }()
		t.Cleanup(func() { stop(); <-done })
		select {
		case <-host.CheckAgents(false, machine.AgentsOnce):
		case <-ctx.Done():
			t.Fatal(ctx.Err())
		}
		for {
			if code, _ := androidScopedQueue(t, core, setup.GetOwnerId(), profile.GetDeviceKeyId(), "ListProvidersScoped",
				&sessionv1.ListProvidersRequest{MachineId: host.MachineID(), ProjectId: "scratch"}, nil); code == "" {
				break
			}
			select {
			case <-ctx.Done():
				t.Fatal("signed coding computer did not come online")
			case <-time.After(50 * time.Millisecond):
			}
		}
		call("AddProject", &localv1.AddProjectRequest{MachineId: host.MachineID(), ProjectId: project, Path: driver.projectDir,
			Workspace: identityv1.Workspace_WORKSPACE_IN_PLACE}, &localv1.AddProjectResponse{})
		return host
	}
	first := &androidCodingLoginDriver{Driver: scripted.NewNamed("codex"), projectDir: t.TempDir(), version: "fixture-first"}
	second := &androidCodingLoginDriver{Driver: scripted.NewNamed("codex"), projectDir: t.TempDir(), version: "fixture-second"}
	firstHost, secondHost := paired(first), paired(second)
	if firstHost.MachineID() == secondHost.MachineID() {
		t.Fatal("fixture must observe distinct paired machine IDs")
	}
	catalog := func(host *machine.Machine, driver *androidCodingLoginDriver, refresh, loggedIn bool) {
		t.Helper()
		var reply sessionv1.ListProvidersResponse
		scoped("ListProvidersScoped", &sessionv1.ListProvidersRequest{MachineId: host.MachineID(), ProjectId: project, Refresh: refresh}, &reply, "")
		for _, p := range reply.GetProviders() {
			if p.GetInstanceId() != "codex" {
				continue
			}
			if p.GetDisplayName() != "Codex" || p.GetDriver() != "codex" || !p.GetEnabled() || !p.GetInstalled() ||
				p.GetAuthenticated() != loggedIn || p.GetVersion() != driver.version || driver.projectReads.Load() == 0 {
				t.Fatalf("provider must belong to the exact project/computer and report login %v: %v", loggedIn, p)
			}
			return
		}
		t.Fatal("expected installed Codex in the chosen project's catalog")
	}
	catalog(firstHost, first, false, false)
	catalog(secondHost, second, false, false)
	scoped("ListProvidersScoped", &sessionv1.ListProvidersRequest{MachineId: secondHost.MachineID()}, nil, "invalid_argument")

	check := func(host *machine.Machine) {
		t.Helper()
		call("CheckAgents", &localv1.CheckAgentsRequest{MachineId: host.MachineID(), Limits: false}, &localv1.CheckAgentsResponse{})
	}
	firstBefore, secondBefore := first.discoveries.Load(), second.discoveries.Load()
	check(secondHost)
	catalog(secondHost, second, false, false)
	if first.discoveries.Load() != firstBefore || second.discoveries.Load() <= secondBefore {
		t.Fatal("Check Again must probe the selected machine, not the other computer")
	}

	const prompt = "Read my notes and outline the README."
	draft := []byte("The original unsent attachment.\n")
	var uploaded sessionv1.UploadBlobResponse
	scoped("UploadBlobScoped", &sessionv1.UploadBlobRequest{MachineId: secondHost.MachineID(),
		Name: "notes.txt", MimeType: "text/plain", Data: draft}, &uploaded, "")
	ref := uploaded.GetAttachment()
	if ref.GetBlobSha256() == "" {
		t.Fatal("the draft attachment did not get a staging reference")
	}

	// Simulate the user signing in on the selected computer, not the phone.
	second.loggedIn.Store(true)
	check(secondHost)
	catalog(secondHost, second, false, true)
	catalog(secondHost, second, true, true)
	catalog(firstHost, first, false, false)
	if first.discoveries.Load() != firstBefore || first.limits.Load() != 0 || second.limits.Load() != 0 ||
		first.StartCount() != 0 || second.StartCount() != 0 {
		t.Fatal("login status reads must not refresh account limits, probe another computer, or start a task")
	}
	var started sessionv1.StartSessionResponse
	scoped("StartSessionScoped", &sessionv1.StartSessionRequest{
		CommandId: "android-coding-login-recovered", MachineId: secondHost.MachineID(), ProjectId: project, InitialPrompt: prompt,
		ModelSelection: &sessionv1.ModelSelection{InstanceId: "codex", Model: "fixture-coding"},
		Workspace:      &sessionv1.WorkspaceStrategy{Mode: identityv1.Workspace_WORKSPACE_IN_PLACE},
		Attachments:    []*sessionv1.AttachmentRef{ref},
	}, &started, "")
	session, run := started.GetSession(), started.GetInitialRun()
	if started.GetQueuedOffline() || session.GetSessionId() == "" || session.GetMachineId() != secondHost.MachineID() ||
		session.GetProjectId() != project || session.GetModelSelection().GetModel() != "fixture-coding" ||
		run.GetPrompt() != prompt || len(run.GetAttachments()) != 1 || !proto.Equal(run.GetAttachments()[0], ref) {
		t.Fatalf("explicit start must keep the original draft and exact authenticated project: %v", &started)
	}
	for second.StartCount() == 0 {
		select {
		case <-ctx.Done():
			t.Fatal("the selected coding agent did not run the explicit first task")
		case <-time.After(20 * time.Millisecond):
		}
	}
	got, _, _, err := secondHost.Sessions().Store().GetBlob(ref.GetBlobSha256())
	_, _, _, elsewhere := firstHost.Sessions().Store().GetBlob(ref.GetBlobSha256())
	if err != nil || !bytes.Equal(got, draft) || elsewhere == nil || first.StartCount() != 0 || second.StartCount() != 1 {
		t.Fatalf("the original bytes must reach only the chosen execution machine: %v %v", err, elsewhere)
	}
}
