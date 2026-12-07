package mobile

import (
	"context"
	"fmt"
	"slices"
	"sync/atomic"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	machinev1 "github.com/hermeshai/hermesh/gen/go/hermesh/machine/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/machine"
	"github.com/hermeshai/hermesh/internal/runtime"
)

type androidAgentDiscovery struct {
	version     atomic.Int32
	limitsCalls atomic.Int32
}

func (d *androidAgentDiscovery) Discover(context.Context) runtime.Info {
	return runtime.Info{
		Name: "codex", Available: true, LoggedIn: true, ModelsState: "known", AllModels: true,
		Version: fmt.Sprintf("fixture-%d", d.version.Load()),
		Models: []runtime.Model{
			{ID: "fixture-fast", Name: "Fast", Efforts: []string{"low"}},
			{ID: "fixture-deep", Name: "Deep", Efforts: []string{"medium", "high"}},
		},
		Own: runtime.Settings{Model: "fixture-fast", Effort: "low"},
	}
}

func (d *androidAgentDiscovery) ReadLimits(context.Context) *runtime.Limits {
	d.limitsCalls.Add(1)
	return nil
}

// The Android settings JSON crosses the actual owner and machine services via
// the paired relay, with a deterministic built-in discovery fixture.
func verifyAndroidMachineAgents(t *testing.T, core *Core, host *machine.Machine, discovery *androidAgentDiscovery) {
	t.Helper()
	ctx, cancel := context.WithTimeout(t.Context(), 25*time.Second)
	defer cancel()
	id := host.MachineID()
	select {
	case <-host.CheckAgents(true, 0):
	case <-ctx.Done():
		t.Fatal("machine did not report coding agents")
	}
	waitStatus := func(match func(*machinev1.AgentStatus) bool) {
		t.Helper()
		for {
			var response localv1.ListMachinesResponse
			if err := androidTestJSONCall(core, "ListMachines", &localv1.ListMachinesRequest{}, &response); err != nil {
				t.Fatal(err)
			}
			for _, row := range response.Machines {
				if row.MachineId != id || !row.Online {
					continue
				}
				for _, a := range row.Status.GetAgents() {
					if a.Name == "codex" && match(a) {
						return
					}
				}
			}
			select {
			case <-ctx.Done():
				t.Fatalf("agent status not observed: %v", &response)
			case <-time.After(50 * time.Millisecond):
			}
		}
	}
	waitStatus(func(a *machinev1.AgentStatus) bool {
		return a.Available && a.LoggedIn && !a.Disabled && a.GetVersion() == "fixture-0" && a.GetOwn().GetModel() == "fixture-fast" &&
			len(a.Models) == 2 && slices.Contains(a.Models[1].Efforts, "high")
	})
	t.Run("CheckAgents", func(t *testing.T) {
		const method = "/hermesh.local.v1.LocalService/CheckAgents"
		limitsBefore := discovery.limitsCalls.Load()
		unknown := []byte(`{"machineId":"m_aaaaaaaaaaaaaaaaaaaaaaaa","limits":false}`)
		if _, code, message := core.InvokeUnaryJSON(method, unknown, 10*time.Second); code != "unavailable" {
			t.Fatalf("unknown machine: got %q (%s), want unavailable", code, message)
		}
		discovery.version.Store(1)
		body := []byte(fmt.Sprintf(`{"machineId":%q,"limits":false}`, id))
		var response localv1.CheckAgentsResponse
		data, code, message := core.InvokeUnaryJSON(method, body, 10*time.Second)
		if code != "" {
			t.Fatalf("check selected machine: %q: %s", code, message)
		}
		if err := protojson.Unmarshal(data, &response); err != nil {
			t.Fatal(err)
		}
		waitStatus(func(a *machinev1.AgentStatus) bool {
			return a.GetVersion() == "fixture-1" && a.GetAvailable() && a.GetLoggedIn() && !a.GetChecking()
		})
		if got := discovery.limitsCalls.Load(); got != limitsBefore {
			t.Fatalf("onboarding refreshed account limits: %d new calls", got-limitsBefore)
		}
	})
	t.Run("FixedAgentTest", func(t *testing.T) {
		sessionCount := func() int {
			t.Helper()
			var sessions localv1.ListSessionsResponse
			if err := androidTestJSONCall(core, "ListSessions", &localv1.ListSessionsRequest{MachineId: id}, &sessions); err != nil {
				t.Fatal(err)
			}
			if len(sessions.Unreachable) != 0 {
				t.Fatalf("test host not reachable: %v", sessions.Unreachable)
			}
			return len(sessions.Sessions)
		}
		before := sessionCount()
		var result machinev1.TestAgentResponse
		if err := androidTestJSONCall(core, "TestMachineAgent", &localv1.TestMachineAgentRequest{MachineId: id, Agent: "codex"},
			&result); err != nil {
			t.Fatal(err)
		}
		if !result.GetOk() || result.GetReply() != "ready" {
			t.Fatalf("the scripted provider did not answer the fixed turn: %v", &result)
		}
		unknown := []byte(fmt.Sprintf(`{"machineId":%q,"agent":"not-a-fixture-provider"}`, id))
		if _, code, message := core.InvokeUnaryJSON("TestMachineAgent", unknown, 10*time.Second); code != "not_found" {
			t.Fatalf("an unrecognized test provider should be rejected: %q %s", code, message)
		}
		if after := sessionCount(); before != after {
			t.Fatalf("an agent test should leave no saved session: before %d, after %d", before, after)
		}
	})
	write := func(method, body string) {
		t.Helper()
		_, code, errorMessage := core.InvokeUnaryJSON("/hermesh.local.v1.LocalService/"+method, []byte(body), 10*time.Second)
		if code != "" {
			t.Fatalf("%s: %s: %s", method, code, errorMessage)
		}
	}
	const svc = "/hermesh.session.v1.SessionService/"
	start := func(command, wantCode string) *sessionv1.ModelSelection {
		t.Helper()
		body := []byte(fmt.Sprintf(`{"commandId":%q,"machineId":%q,"projectId":"scratch",
			"modelSelection":{"instanceId":"codex"}}`, command, id))
		data, code, errorMessage := core.InvokeUnaryJSON(svc+"StartSession", body, 10*time.Second)
		if code != wantCode {
			t.Fatalf("StartSession: got %q (%s), want %q", code, errorMessage, wantCode)
		}
		if code != "" {
			return nil
		}
		var response sessionv1.StartSessionResponse
		if err := protojson.Unmarshal(data, &response); err != nil {
			t.Fatal(err)
		}
		return response.GetSession().GetModelSelection()
	}
	write("SetAgentDefaults", fmt.Sprintf(`{"machineId":%q,"defaults":{"agent":"codex","model":"fixture-deep",
		"effort":"high","speed":"AGENT_SPEED_FAST"}}`, id))
	waitStatus(func(a *machinev1.AgentStatus) bool {
		d := a.GetDefaults()
		return d.GetModel() == "fixture-deep" && d.GetEffort() == "high" && d.GetSpeed() == identityv1.AgentSpeed_AGENT_SPEED_FAST &&
			a.GetOwn().GetModel() == "fixture-fast"
	})
	picked := start("android-agent-defaults", "")
	if picked.GetModel() != "fixture-deep" || picked.GetOptions()["effort"].GetStringValue() != "high" ||
		picked.GetOptions()["speed"].GetStringValue() != "fast" {
		t.Fatalf("session did not take the machine defaults: %v", picked)
	}

	write("SetAgentEnabled", fmt.Sprintf(`{"machineId":%q,"agent":"codex","enabled":false}`, id))
	waitStatus(func(a *machinev1.AgentStatus) bool { return a.Disabled })
	var catalog sessionv1.ListProvidersResponse
	if err := androidTestJSONCall(core, svc+"ListProviders", &sessionv1.ListProvidersRequest{MachineId: id}, &catalog); err != nil {
		t.Fatal(err)
	}
	if slices.ContainsFunc(catalog.Providers, func(p *sessionv1.ProviderInstance) bool { return p.InstanceId == "codex" }) {
		t.Fatal("disabled provider remains in the session picker")
	}
	start("android-agent-disabled", "failed_precondition")

	write("SetAgentEnabled", fmt.Sprintf(`{"machineId":%q,"agent":"codex","enabled":true}`, id))
	waitStatus(func(a *machinev1.AgentStatus) bool {
		return !a.Disabled && a.GetDefaults().GetModel() == "fixture-deep"
	})
	write("SetAgentDefaults", fmt.Sprintf(`{"machineId":%q,"defaults":{"agent":"codex","model":"","effort":""}}`, id))
	waitStatus(func(a *machinev1.AgentStatus) bool {
		d := a.GetDefaults()
		return !a.Disabled && d.GetAgent() == "codex" && d.GetModel() == "" && d.GetEffort() == "" && d.GetSpeed() == 0
	})
	native := start("android-agent-native-defaults", "")
	if native.GetModel() != "fixture-fast" || native.GetOptions()["effort"].GetStringValue() != "low" {
		t.Fatalf("clearing the overrides did not follow the agent's own defaults: %v", native)
	}
}
