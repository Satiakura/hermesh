package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"net/url"
	"slices"
	"sync/atomic"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	machinev1 "github.com/hermeshai/hermesh/gen/go/hermesh/machine/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/connaddr"
	"github.com/hermeshai/hermesh/internal/machine"
	"github.com/hermeshai/hermesh/internal/owner"
	"github.com/hermeshai/hermesh/internal/runtime"
	"github.com/hermeshai/hermesh/internal/runtime/scripted"
	"github.com/hermeshai/hermesh/pkg/identity"
	"github.com/hermeshai/hermesh/pkg/relay"
)

// Exercise the Android entry points against real signed machine RPCs, while
// keeping both workloads and the connectivity check entirely within fixtures.
func TestAndroidExecutionNetworkViaSignedRelay(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 45*time.Second)
	defer cancel()
	log := slog.New(slog.DiscardHandler)
	rs, err := relay.New(relay.Config{DataDir: t.TempDir(), Logger: log})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = rs.Close() })
	tlsRelay := httptest.NewTLSServer(rs.Handler())
	t.Cleanup(tlsRelay.Close)
	claim, err := rs.ClaimCode()
	if err != nil {
		t.Fatal(err)
	}
	device, err := owner.Open(owner.Config{DataDir: t.TempDir(), Logger: log,
		NoLocalMachine: true, HTTPClient: tlsRelay.Client()})
	if err != nil {
		t.Fatal(err)
	}
	phone := &Core{o: device, handler: device.LocalHandler(), log: log, streams: map[int64]*ffiStream{}}
	phone.Resume()
	t.Cleanup(func() { phone.Pause(); device.Close() })
	var signs atomic.Int32
	startAndroidTestSignerWithApproval(t, phone, func(req *localv1.SigningRequest) bool {
		var cmd identityv1.AdminCommand
		if req.GetType() == identity.MessageType(&cmd) && proto.Unmarshal(req.GetBody(), &cmd) == nil &&
			cmd.GetSetNetworkProxy() != nil {
			signs.Add(1)
		}
		return true
	})
	call := func(method string, request, reply proto.Message) {
		t.Helper()
		if err := androidTestJSONCall(phone, method, request, reply); err != nil {
			t.Fatal(err)
		}
	}
	var setup localv1.SetupResponse
	call("Setup", &localv1.SetupRequest{RelayUrl: tlsRelay.URL, ClaimCode: claim,
		RootLabel: "Fixture Android", RootPlatform: "android"}, &setup)
	var status localv1.GetStatusResponse
	call("GetStatus", &localv1.GetStatusRequest{}, &status)
	ownerID, deviceID := status.GetOwnerId(), status.GetDeviceKeyId()
	if ownerID == "" || ownerID != setup.GetOwnerId() || deviceID == "" {
		t.Fatal("fixture did not enroll a verified Android workspace and trusted device")
	}

	const label = "Same network computer"
	pair := func(name string, hits *atomic.Int32) *machine.Machine {
		t.Helper()
		codex, claude := scripted.NewNamed("codex"), scripted.NewNamed("claude")
		probe := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			hits.Add(1)
			w.WriteHeader(http.StatusNoContent)
		}))
		t.Cleanup(probe.Close)
		host, err := machine.Open(machine.Config{DataDir: t.TempDir(), Logger: log, HTTPClient: tlsRelay.Client(),
			Drivers:     map[string]runtime.Driver{"codex": codex, "claude": claude},
			Discoverers: map[string]machine.AgentDiscoverer{"codex": codex, "claude": claude}})
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = host.Close() })
		host.SetProxyProbeTarget(probe.URL, probe.Client().Transport.(*http.Transport).TLSClientConfig.Clone())
		codes, outcome := make(pairingCodeWriter, 1), make(chan error, 1)
		go func() {
			outcome <- host.Pair(ctx, connaddr.Format(tlsRelay.URL, ownerID), name, codes, machine.PairOptions{})
		}()
		select {
		case code := <-codes:
			call("ApproveMachinePairing", &localv1.ApproveMachinePairingRequest{Code: code, MachineName: name},
				&localv1.ApproveMachinePairingResponse{})
		case err := <-outcome:
			t.Fatalf("no real machine pairing request: %v", err)
		case <-ctx.Done():
			t.Fatal(ctx.Err())
		}
		select {
		case err := <-outcome:
			if err != nil {
				t.Fatal(err)
			}
		case <-ctx.Done():
			t.Fatal(ctx.Err())
		}
		if err := host.SetName(label); err != nil {
			t.Fatal(err)
		}
		work, stop := context.WithCancel(t.Context())
		done := make(chan struct{})
		go func() { defer close(done); _ = host.Run(work) }()
		t.Cleanup(func() { stop(); <-done })
		return host
	}
	var selectedHits, siblingHits atomic.Int32
	sibling, selected := pair("First proxy computer", &siblingHits), pair("Second proxy computer", &selectedHits)
	target, other := selected.MachineID(), sibling.MachineID()
	if target == "" || other == "" || target == other {
		t.Fatal("fixture computers must use distinct signed IDs")
	}
	wait := func(label string, ready func() bool) {
		t.Helper()
		for !ready() {
			select {
			case <-ctx.Done():
				t.Fatalf("timed out waiting for %s: %v", label, ctx.Err())
			case <-time.After(30 * time.Millisecond):
			}
		}
	}
	agentStatus := func(row *localv1.Machine, name string) *machinev1.AgentStatus {
		for _, a := range row.GetStatus().GetAgents() {
			if a.GetName() == name {
				return a
			}
		}
		return nil
	}
	wait("both authenticated computers with the same reported name and available agents", func() bool {
		var inventory localv1.ListMachinesResponse
		call("ListMachines", &localv1.ListMachinesRequest{}, &inventory)
		count := 0
		for _, m := range inventory.GetMachines() {
			if (m.GetMachineId() == target || m.GetMachineId() == other) && m.GetOnline() && m.GetMachineName() == label &&
				agentStatus(m, "codex").GetAvailable() && agentStatus(m, "claude").GetAvailable() {
				count++
			}
		}
		return count == 2
	})

	const secret = "fixture-network-pass-51"
	const retainSecret = "fixture-network-pass-52"
	invoke := func(method, trustedDevice, machine, agent string, extras map[string]any) ([]byte, string) {
		t.Helper()
		args := map[string]any{"ownerId": ownerID, "deviceKeyId": trustedDevice, "machineId": machine, "agent": agent}
		for key, value := range extras {
			args[key] = value
		}
		body, err := json.Marshal(args)
		if err != nil {
			t.Fatal(err)
		}
		reply, code, message := phone.InvokeUnaryJSON(method, body, 15*time.Second)
		if bytes.Contains(reply, []byte(secret)) || bytes.Contains(reply, []byte(retainSecret)) ||
			bytes.Contains([]byte(message), []byte(secret)) || bytes.Contains([]byte(message), []byte(retainSecret)) {
			t.Fatal("Android proxy result disclosed a password")
		}
		if code != "" && len(reply) != 0 {
			t.Fatal("failed Android proxy request carried an accepted response")
		}
		return reply, code
	}
	const readMethod, setMethod, testMethod = "AndroidReadExecutionNetwork", "AndroidSetExecutionNetwork", "AndroidTestExecutionNetwork"
	const system, direct, custom, inherit = identityv1.ProxyMode_PROXY_MODE_SYSTEM, identityv1.ProxyMode_PROXY_MODE_DIRECT,
		identityv1.ProxyMode_PROXY_MODE_CUSTOM, identityv1.ProxyMode_PROXY_MODE_UNSPECIFIED
	config := func(mode identityv1.ProxyMode) map[string]any { return map[string]any{"mode": mode.String()} }
	expected := func(cfg *machinev1.NetworkProxyStatus, fallback identityv1.ProxyMode) map[string]any {
		bypass := cfg.GetBypassList()
		if bypass == nil {
			bypass = []string{}
		}
		mode := cfg.GetMode()
		if cfg == nil {
			mode = fallback
		}
		return map[string]any{"mode": mode.String(), "url": cfg.GetUrl(), "username": cfg.GetUsername(),
			"hasPassword": cfg.GetHasPassword(), "bypassList": bypass}
	}
	exact := func(reply []byte, id string) *localv1.Machine {
		t.Helper()
		var response localv1.ListMachinesResponse
		if err := protojson.Unmarshal(reply, &response); err != nil {
			t.Fatalf("could not decode exact Android network state: %v", err)
		}
		rows := response.GetMachines()
		if len(rows) != 1 || rows[0].GetMachineId() != id || rows[0].GetMachineName() != label ||
			!rows[0].GetOnline() || rows[0].GetStatus() == nil {
			t.Fatal("did not receive one authenticated online machine, matched by ID rather than name")
		}
		return rows[0]
	}
	read := func(id, agent string) *localv1.Machine {
		t.Helper()
		reply, code := invoke(readMethod, deviceID, id, agent, nil)
		if code != "" {
			t.Fatalf("exact Android network read failed: %s", code)
		}
		return exact(reply, id)
	}
	change := func(id, agent string, old, new map[string]any) (*localv1.Machine, string) {
		t.Helper()
		reply, code := invoke(setMethod, deviceID, id, agent, map[string]any{"expected": old, "config": new})
		if code != "" {
			return nil, code
		}
		return exact(reply, id), ""
	}
	initial := read(target, "")
	siblingInitial := read(other, "")
	if initial.GetStatus().GetNetworkProxy().GetMode() != system || siblingInitial.GetStatus().GetNetworkProxy().GetMode() != system {
		t.Fatal("fixture starts with standard system defaults")
	}
	systemState := expected(initial.GetStatus().GetNetworkProxy(), system)
	codexInitial := expected(agentStatus(initial, "codex").GetNetworkProxy(), inherit)
	if _, code := invoke(setMethod, identity.Fingerprint([]byte("wrong Android trusted key")), target, "",
		map[string]any{"expected": systemState, "config": config(direct)}); code != "failed_precondition" {
		t.Fatalf("stale device did not fail closed before signing: %s", code)
	}
	if _, code := invoke(readMethod, deviceID, target, "",
		map[string]any{"ownerId": "o_aaaaaaaaaaaaaaaaaaaaaaaa"}); code != "failed_precondition" {
		t.Fatalf("wrong owner could read the selected machine's proxy state: %s", code)
	}
	if _, code := invoke(testMethod, deviceID, target, "not-an-installed-agent",
		map[string]any{"config": config(direct)}); code == "" {
		t.Fatal("unrecognized provider was allowed to run a machine diagnostic")
	}
	if signs.Load() != 0 || selectedHits.Load() != 0 || siblingHits.Load() != 0 {
		t.Fatal("an untrusted request signed a change or reached a diagnostic")
	}

	row, code := change(target, "codex", codexInitial, config(direct))
	if code != "" || row.GetStatus().GetNetworkProxy().GetMode() != system ||
		agentStatus(row, "codex").GetNetworkProxy().GetMode() != direct ||
		agentStatus(row, "claude").GetNetworkProxy().GetMode() != inherit {
		t.Fatalf("did not persist the exact Codex exception independently of machine defaults: %s", code)
	}
	start := func(id, provider string) string {
		t.Helper()
		var started sessionv1.StartSessionResponse
		startCode, _ := androidScopedQueue(t, phone, ownerID, deviceID, "StartSessionScoped",
			&sessionv1.StartSessionRequest{MachineId: id, ProjectId: "scratch", InitialPrompt: "say Fixture workload ready",
				CommandId:      "android-network-warm-" + id + "-" + provider,
				ModelSelection: &sessionv1.ModelSelection{InstanceId: provider}}, &started)
		if startCode != "" || started.GetQueuedOffline() || started.GetSession().GetSessionId() == "" {
			t.Fatalf("could not start an isolated scripted workload: %s", startCode)
		}
		host := selected
		if id == other {
			host = sibling
		}
		var lease string
		wait("scripted workload settling and retaining its warm runtime", func() bool {
			all, err := host.Sessions().ListAllSessions(false)
			return err == nil && slices.ContainsFunc(all, func(s *sessionv1.Session) bool {
				if s.GetSessionId() != started.GetSession().GetSessionId() ||
					s.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_IDLE || s.GetActiveProviderSessionId() == "" {
					return false
				}
				lease = s.GetActiveProviderSessionId()
				return host.Sessions().Supervisor().Get(lease) != nil
			})
		})
		return lease
	}
	codexLease, claudeLease, siblingLease := start(target, "codex"), start(target, "claude"), start(other, "codex")
	customConfig := config(custom)
	customConfig["url"], customConfig["username"], customConfig["password"] = "http://127.0.0.1:48661", "fixture-user", secret
	customConfig["bypassList"] = []string{"*.example.test", "192.0.2.0/24"}
	row, code = change(target, "", systemState, customConfig)
	current := row.GetStatus().GetNetworkProxy()
	if code != "" || current.GetMode() != custom || current.GetUrl() != customConfig["url"] ||
		current.GetUsername() != "fixture-user" || !current.GetHasPassword() ||
		!slices.Equal(current.GetBypassList(), []string{"*.example.test", "192.0.2.0/24"}) ||
		agentStatus(row, "codex").GetNetworkProxy().GetMode() != direct {
		t.Fatalf("default proxy did not read back separately from Codex exception: %s", code)
	}
	wait("only the selected machine's inheriting runtime retiring", func() bool {
		supervisor := selected.Sessions().Supervisor()
		return supervisor.Get(claudeLease) == nil && supervisor.Get(codexLease) != nil
	})
	checkHost := func(host *machine.Machine, provider, expectedPassword string) {
		t.Helper()
		env, _ := host.ResolveTerminalProxyEnv(provider)
		endpoint, err := url.Parse(env["HTTPS_PROXY"])
		if err != nil || endpoint.Host != "127.0.0.1:48661" || env["NO_PROXY"] == "*" {
			t.Fatal("selected provider has not hot reloaded the expected proxy")
		}
		pass, ok := endpoint.User.Password()
		if !ok || pass != expectedPassword {
			t.Fatal("host did not apply selected credential")
		}
	}
	checkHost(selected, "claude", secret)
	if env, _ := selected.ResolveTerminalProxyEnv("codex"); env["NO_PROXY"] != "*" {
		t.Fatal("Codex did not retain the direct exception on a changed machine default")
	}
	unchanged := read(other, "")
	if sibling.Sessions().Supervisor().Get(siblingLease) == nil ||
		!proto.Equal(unchanged.GetStatus().GetNetworkProxy(), siblingInitial.GetStatus().GetNetworkProxy()) ||
		agentStatus(unchanged, "codex").GetNetworkProxy().GetMode() != inherit {
		t.Fatal("writing on the selected machine changed its identically named sibling")
	}

	if _, code = change(target, "", systemState, config(direct)); code != "failed_precondition" {
		t.Fatalf("stale reviewed status was not rejected: %s", code)
	}
	draft := config(custom)
	draft["url"], draft["username"], draft["password"] = customConfig["url"], "fixture-user", retainSecret
	draft["bypassList"] = customConfig["bypassList"]
	row, code = change(target, "", expected(current, system), draft)
	if code != "" || !row.GetStatus().GetNetworkProxy().GetHasPassword() {
		t.Fatalf("replacing the credential failed: %s", code)
	}
	checkHost(selected, "claude", retainSecret)
	current = row.GetStatus().GetNetworkProxy()
	keep := config(custom)
	keep["url"], keep["username"], keep["keepPassword"] = customConfig["url"], "fixture-user", true
	keep["bypassList"] = []string{"changed.example.test"}
	row, code = change(target, "", expected(current, system), keep)
	if code != "" || !row.GetStatus().GetNetworkProxy().GetHasPassword() ||
		!slices.Equal(row.GetStatus().GetNetworkProxy().GetBypassList(), []string{"changed.example.test"}) {
		t.Fatalf("redacted readback did not verify leaving the stored password unchanged: %s", code)
	}
	checkHost(selected, "claude", retainSecret)
	current = row.GetStatus().GetNetworkProxy()
	row, code = change(target, "codex", expected(agentStatus(row, "codex").GetNetworkProxy(), inherit), config(inherit))
	if code != "" || agentStatus(row, "codex").GetNetworkProxy().GetMode() != inherit ||
		!proto.Equal(row.GetStatus().GetNetworkProxy(), current) {
		t.Fatalf("removing the Codex exception changed machine default or failed to return to inherit: %s", code)
	}
	checkHost(selected, "codex", retainSecret)
	wait("the exact Codex runtime retiring after exception removal", func() bool {
		return selected.Sessions().Supervisor().Get(codexLease) == nil
	})

	if _, code = invoke(testMethod, deviceID, target, "codex",
		map[string]any{"expected": expected(&machinev1.NetworkProxyStatus{Mode: direct}, inherit),
			"config": config(direct)}); code != "failed_precondition" || selectedHits.Load() != 0 {
		t.Fatalf("stale reviewed exception triggered a probe: %s", code)
	}
	payload, code := invoke(testMethod, deviceID, target, "codex",
		map[string]any{"expected": expected(agentStatus(row, "codex").GetNetworkProxy(), inherit), "config": config(direct)})
	var reply struct {
		Machine string `json:"machineId"`
		Agent   string `json:"agent"`
		OK      bool   `json:"ok"`
	}
	var keys map[string]json.RawMessage
	if code != "" || json.Unmarshal(payload, &reply) != nil || json.Unmarshal(payload, &keys) != nil ||
		reply.Machine != target || reply.Agent != "codex" || !reply.OK || keys["detail"] != nil ||
		signs.Load() != 0 || selectedHits.Load() != 1 || siblingHits.Load() != 0 {
		t.Fatalf("diagnostic didn't stay read-only on exact host with redacted status: %s", code)
	}
	afterProbe := read(target, "codex")
	if !proto.Equal(current, afterProbe.GetStatus().GetNetworkProxy()) ||
		agentStatus(afterProbe, "codex").GetNetworkProxy().GetMode() != inherit {
		t.Fatal("testing an unsaved direct draft accidentally saved it")
	}
}
