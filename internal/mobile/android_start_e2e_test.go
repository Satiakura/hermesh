package mobile

import (
	"context"
	"fmt"
	"log/slog"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"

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

// Follow the Android flow through the real in-process owner, relay, and an
// execution machine running a deterministic coding-agent fixture.
func TestAndroidStartsCodingSessionViaRelay(t *testing.T) {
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
	device, err := owner.Open(owner.Config{
		DataDir: t.TempDir(), Logger: log, NoLocalMachine: true, HTTPClient: server.Client(),
	})
	if err != nil {
		t.Fatal(err)
	}
	core := &Core{o: device, handler: device.LocalHandler(), log: log, streams: map[int64]*ffiStream{}}
	core.Resume()
	t.Cleanup(core.o.Close)
	t.Cleanup(core.Pause)
	startAndroidTestSigner(t, core)

	var owner localv1.SetupResponse
	if err := androidTestJSONCall(core, "Setup",
		&localv1.SetupRequest{RelayUrl: server.URL, ClaimCode: claim, RootLabel: "Android", RootPlatform: "android"},
		&owner); err != nil {
		t.Fatal(err)
	}
	driver := scripted.NewDriver()
	interruptDriver := scripted.NewNamed("fake")
	interruptDriver.DisableSteer = true
	todo := newAndroidTodoDriver()
	discovery := &androidAgentDiscovery{}
	host, err := machine.Open(machine.Config{
		DataDir: filepath.Join(t.TempDir(), "machine"), Logger: log, HTTPClient: server.Client(),
		Drivers: map[string]runtime.Driver{
			"scripted": driver, "codex": scripted.NewDriver(), "fake": interruptDriver, todo.Kind(): todo,
			"android-limited": androidLimitedStartDriver{scripted.NewNamed("android-limited")},
		},
		Discoverers: map[string]machine.AgentDiscoverer{"codex": discovery, todo.Kind(): todo},
	})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = host.Close() })
	ctx, cancel := context.WithTimeout(t.Context(), 35*time.Second)
	defer cancel()
	codes := make(pairingCodeWriter, 1)
	paired := make(chan error, 1)
	go func() {
		paired <- host.Pair(ctx, connaddr.Format(server.URL, owner.OwnerId), "Android fixture", codes, machine.PairOptions{})
	}()
	var code string
	select {
	case code = <-codes:
	case err = <-paired:
		t.Fatalf("no pairing code: %v", err)
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	var pair localv1.ApproveMachinePairingResponse
	if err := androidTestJSONCall(core, "ApproveMachinePairing",
		&localv1.ApproveMachinePairingRequest{Code: code, MachineName: "Android fixture"}, &pair); err != nil {
		t.Fatal(err)
	}
	select {
	case err := <-paired:
		if err != nil {
			t.Fatal(err)
		}
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	machineCtx, stopMachine := context.WithCancel(t.Context())
	machineDone := make(chan struct{})
	go func() {
		defer close(machineDone)
		_ = host.Run(machineCtx)
	}()
	t.Cleanup(func() {
		stopMachine()
		<-machineDone
	})

	const service = "/hermesh.session.v1.SessionService/"
	var catalog sessionv1.ListProvidersResponse
	for {
		err = androidTestJSONCall(core, service+"ListProviders",
			&sessionv1.ListProvidersRequest{MachineId: pair.MachineId}, &catalog)
		if err == nil {
			break
		}
		select {
		case <-ctx.Done():
			t.Fatalf("machine catalog unavailable: %v", err)
		case <-time.After(100 * time.Millisecond):
		}
	}
	found := false
	for _, provider := range catalog.Providers {
		if provider.InstanceId == "scripted" && provider.Enabled && provider.Installed && provider.Authenticated {
			for _, model := range provider.Models {
				found = found || model.Slug == "scripted-fast"
			}
		}
	}
	if !found {
		t.Fatalf("expected an authenticated provider with the selected model, got %v", &catalog)
	}
	payload := []byte(fmt.Sprintf(`{
		"commandId": "android-fixture-start",
		"machineId": %q,
		"projectId": "scratch",
		"modelSelection": {"instanceId": "scripted", "model": "scripted-fast"},
		"initialPrompt": "请列出 README 应包含的章节。",
		"runtimeMode": "RUNTIME_MODE_SUPERVISED",
		"interactionMode": "INTERACTION_MODE_PLAN",
		"workspace": {"mode": "WORKSPACE_IN_PLACE"},
		"locale": "zh-CN"
	}`, pair.MachineId))
	start := func() *sessionv1.StartSessionResponse {
		t.Helper()
		data, code, message := core.InvokeUnaryJSON(service+"StartSession", payload, 20*time.Second)
		if code != "" {
			t.Fatalf("StartSession: %s: %s", code, message)
		}
		var response sessionv1.StartSessionResponse
		if err := protojson.Unmarshal(data, &response); err != nil {
			t.Fatal(err)
		}
		return &response
	}
	first := start()
	session := first.GetSession()
	if first.GetQueuedOffline() || first.GetInitialRun().GetPrompt() != "请列出 README 应包含的章节。" ||
		session.GetSessionId() == "" ||
		session.GetMachineId() != pair.MachineId || session.GetProjectId() != "scratch" ||
		session.GetModelSelection().GetModel() != "scripted-fast" ||
		session.GetWorkspaceStrategy().GetMode() != identityv1.Workspace_WORKSPACE_IN_PLACE ||
		session.GetRuntimeMode() != identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED ||
		session.GetInteractionMode() != sessionv1.InteractionMode_INTERACTION_MODE_PLAN {
		t.Fatalf("the machine should create a scoped session and its initial run: %v", first)
	}
	if retry := start(); retry.GetSession().GetSessionId() != session.GetSessionId() {
		t.Fatalf("replaying the Android request created a second session: %v", retry)
	}
	for driver.StartCount() == 0 {
		select {
		case <-ctx.Done():
			t.Fatal("the execution machine did not run the first turn")
		case <-time.After(50 * time.Millisecond):
		}
	}
	verifyAndroidSessionAttachment(t, ctx, core, host, pair.MachineId, session.GetSessionId())
	verifyAndroidSessionQuotes(t, ctx, core, pair.MachineId, session.GetSessionId())
	verifyAndroidWorkOverview(t, ctx, core, host.Local(), pair.MachineId, session.GetSessionId())
	verifyAndroidSessionCheckpoints(t, core, pair.MachineId)
	t.Run("ForkWholeSession", func(t *testing.T) {
		verifyAndroidForkWholeSession(t, core, pair.MachineId, driver.StartCount)
	})
	t.Run("ToolDetails", func(t *testing.T) {
		verifyAndroidToolDetails(t, core, host, pair.MachineId, session.GetSessionId(), first.GetInitialRun().GetRunId())
	})
	t.Run("ResolvePullRequestScoped", func(t *testing.T) {
		verifyAndroidResolvePullRequestScoped(t, core, session)
	})
	t.Run("PagedSessionScope", func(t *testing.T) {
		verifyAndroidPagedSessionScope(t, core, host)
	})
	t.Run("StartOptions", func(t *testing.T) {
		verifyAndroidStartOptions(t, core, pair.MachineId)
	})
	t.Run("StartPermissions", func(t *testing.T) {
		verifyAndroidStartPermissions(t, core, owner.GetOwnerId(), pair.GetMachineId())
	})
	t.Run("LiveCodingPhases", func(t *testing.T) {
		verifyAndroidLiveCodingPhases(t, core, pair.MachineId)
	})
	t.Run("ActiveCodingTodo", func(t *testing.T) {
		verifyAndroidActiveCodingTodo(t, core, host, todo)
	})
	t.Run("ExplicitComposerQueue", func(t *testing.T) {
		verifyAndroidExplicitComposerQueue(t, core, pair.MachineId)
	})
	t.Run("InterruptAndDispatchExact", func(t *testing.T) {
		verifyAndroidInterruptAndDispatch(t, core, host)
	})
	t.Run("StopOneBackgroundTask", func(t *testing.T) {
		verifyAndroidStopsExactBackgroundTask(t, core, host)
	})
	t.Run("PlanRevision", func(t *testing.T) {
		verifyAndroidPlanRevision(t, core, pair.MachineId)
	})
	t.Run("InlinePlanResponse", func(t *testing.T) {
		verifyAndroidInlinePlanResponse(t, core, host)
	})
	t.Run("SettledCodingOutcomes", func(t *testing.T) {
		verifyAndroidSettledCodingOutcomes(t, core, pair.MachineId)
	})
	t.Run("GuidedCodingAnswer", func(t *testing.T) {
		verifyAndroidGuidedCodingAnswer(t, core, host)
	})
	t.Run("GuidedCodingResume", func(t *testing.T) {
		verifyAndroidGuidedCodingResume(t, core, host)
	})
	t.Run("ParkedPlanApproval", func(t *testing.T) {
		verifyAndroidParkedPlanApproval(t, core, host)
	})
	t.Run("RetryCodingTurn", func(t *testing.T) {
		verifyAndroidCodingRetry(t, core, pair.MachineId)
	})
	t.Run("AlternativeModelRecovery", func(t *testing.T) {
		verifyAndroidAlternativeModelRecovery(t, core, host)
	})
	t.Run("MessageRewind", func(t *testing.T) {
		verifyAndroidGuardedMessageRewind(t, core, pair.MachineId, driver)
	})
	t.Run("MachineAgents", func(t *testing.T) {
		verifyAndroidMachineAgents(t, core, host, discovery)
	})
	t.Run("EnvironmentControls", func(t *testing.T) {
		verifyAndroidEnvironmentControls(t, core, host)
	})
}

type pairingCodeWriter chan string

func (w pairingCodeWriter) Write(p []byte) (int, error) {
	for line := range strings.SplitSeq(string(p), "\n") {
		if code, ok := strings.CutPrefix(line, "Pairing code: "); ok && code != "" {
			w <- strings.TrimSpace(code)
		}
	}
	return len(p), nil
}
