package mobile

import (
	"slices"
	"testing"

	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/runtime/scripted"
)

type androidLimitedStartDriver struct{ *scripted.Driver }

func (d androidLimitedStartDriver) Capabilities(flavor string) *sessionv1.ProviderCapabilities {
	caps := d.Driver.Capabilities(flavor)
	caps.SupportedRuntimeModes = []identityv1.RuntimeMode{identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED}
	return caps
}

func verifyAndroidStartPermissions(t *testing.T, core *Core, owner, machine string) {
	t.Helper()
	const (
		full       = identityv1.RuntimeMode_RUNTIME_MODE_FULL_ACCESS
		smart      = identityv1.RuntimeMode_RUNTIME_MODE_AUTO
		edits      = identityv1.RuntimeMode_RUNTIME_MODE_AUTO_EDITS
		supervised = identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED
		project    = "scratch"
		scriptedID = "scripted"
		limitedID  = "android-limited"
	)
	var device localv1.GetStatusResponse
	if err := androidTestJSONCall(core, "GetStatus", &localv1.GetStatusRequest{}, &device); err != nil {
		t.Fatal(err)
	}
	scoped := func(method string, req, res proto.Message) {
		t.Helper()
		if code, message := androidScopedQueue(t, core, owner, device.GetDeviceKeyId(), method, req, res); code != "" {
			t.Fatalf("%s: %s %s", method, code, message)
		}
	}
	start := func(command, provider string, wantRequested, wantEffective, wantCeiling identityv1.RuntimeMode) {
		t.Helper()
		req := &sessionv1.StartSessionRequest{
			CommandId: command, MachineId: machine, ProjectId: project, RuntimeMode: wantRequested,
			ModelSelection: &sessionv1.ModelSelection{InstanceId: provider, Model: "scripted-fast"},
			InitialPrompt:  "say Android permissions fixture",
			Workspace:      &sessionv1.WorkspaceStrategy{Mode: identityv1.Workspace_WORKSPACE_IN_PLACE},
		}
		var opened sessionv1.StartSessionResponse
		scoped("StartSessionScoped", req, &opened)
		s := opened.GetSession()
		checkSession := func(s *sessionv1.Session) {
			t.Helper()
			if s.GetSessionId() == "" || s.GetMachineId() != machine || s.GetProjectId() != project ||
				s.GetModelSelection().GetInstanceId() != provider || s.GetRuntimeMode() != wantRequested ||
				s.GetEffectiveRuntimeMode() != wantEffective || s.GetMaxRuntimeMode() != wantCeiling {
				t.Fatalf("wrong session scope or permissions for %s: %v", command, s)
			}
		}
		checkSession(s)
		if opened.GetQueuedOffline() || opened.GetInitialRun().GetSessionId() != s.GetSessionId() ||
			opened.GetInitialRun().GetRuntimeMode() != wantEffective {
			t.Fatalf("first turn did not use the host-approved permissions for %s: %v", command, &opened)
		}
		var readback sessionv1.GetSessionResponse
		if err := androidTestJSONCall(core, androidQueueService+"GetSession", &sessionv1.GetSessionRequest{
			MachineId: machine, SessionId: s.GetSessionId(), Compact: true,
		}, &readback); err != nil {
			t.Fatal(err)
		}
		checkSession(readback.GetProjection().GetSession())
		if readback.GetFromCache() || !slices.ContainsFunc(readback.GetProjection().GetRuns(), func(run *sessionv1.Run) bool {
			return run.GetRunId() == opened.GetInitialRun().GetRunId() && run.GetRuntimeMode() == wantEffective
		}) {
			t.Fatalf("execution machine readback did not include the exact initial turn in %s: %v", command, &readback)
		}
	}
	readCatalog := func(wantCeiling identityv1.RuntimeMode) *sessionv1.ListProvidersResponse {
		t.Helper()
		var catalog sessionv1.ListProvidersResponse
		scoped("ListProvidersScoped", &sessionv1.ListProvidersRequest{
			MachineId: machine, ProjectId: project,
		}, &catalog)
		if catalog.GetMaxRuntimeMode() != wantCeiling {
			t.Fatalf("wrong ceiling from the requested host: got %s want %s", catalog.GetMaxRuntimeMode(), wantCeiling)
		}
		return &catalog
	}
	modes := func(catalog *sessionv1.ListProvidersResponse, id string) []identityv1.RuntimeMode {
		t.Helper()
		for _, provider := range catalog.GetProviders() {
			if provider.GetInstanceId() == id && provider.GetInstalled() && provider.GetAuthenticated() {
				return provider.GetCapabilities().GetSupportedRuntimeModes()
			}
		}
		t.Fatalf("missing ready provider %s", id)
		return nil
	}

	if advertised := modes(readCatalog(full), scriptedID); !slices.Contains(advertised, smart) || !slices.Contains(advertised, full) {
		t.Fatalf("expected Smart Auto and Full Access for the capable driver: %v", advertised)
	}
	start("android-start-smart-auto", scriptedID, smart, smart, full)
	start("android-start-full-access", scriptedID, full, full, full)

	ceiling := func(mode identityv1.RuntimeMode) error {
		return androidTestJSONCall(core, "SetMachineMaxRuntimeMode",
			&localv1.SetMachineMaxRuntimeModeRequest{MachineId: machine, Mode: mode},
			&localv1.SetMachineMaxRuntimeModeResponse{})
	}
	if err := ceiling(edits); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if err := ceiling(identityv1.RuntimeMode_RUNTIME_MODE_UNSPECIFIED); err != nil {
			t.Errorf("reset fixture ceiling: %v", err)
		}
	})
	readCatalog(edits)
	// A ceiling can change even after a phone reads its catalog. The machine owns
	// enforcement, so even a formerly valid choice cannot grant broader execution.
	start("android-start-permission-ceiling", scriptedID, full, edits, edits)

	var added sessionv1.UpsertProviderInstanceResponse
	if err := androidTestJSONCall(core, androidQueueService+"UpsertProviderInstance", &sessionv1.UpsertProviderInstanceRequest{
		MachineId: machine,
		Config:    &sessionv1.ProviderInstanceConfig{InstanceId: limitedID, Driver: limitedID, Enabled: true},
	}, &added); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if err := androidTestJSONCall(core, androidQueueService+"RemoveProviderInstance", &sessionv1.RemoveProviderInstanceRequest{
			MachineId: machine, InstanceId: limitedID,
		}, &sessionv1.RemoveProviderInstanceResponse{}); err != nil {
			t.Errorf("remove fixture provider: %v", err)
		}
	})
	if advertised := modes(readCatalog(edits), limitedID); !slices.Equal(advertised, []identityv1.RuntimeMode{supervised}) {
		t.Fatalf("a second provider advertised another provider's elevation choices: %v", advertised)
	}
	start("android-start-limited-provider", limitedID, supervised, supervised, edits)
}
