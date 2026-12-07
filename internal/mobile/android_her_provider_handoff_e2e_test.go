package mobile

import (
	"context"
	"encoding/json"
	"log/slog"
	"net/http/httptest"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/connaddr"
	"github.com/hermeshai/hermesh/internal/machine"
	"github.com/hermeshai/hermesh/internal/owner"
	"github.com/hermeshai/hermesh/internal/runtime"
	runtimeher "github.com/hermeshai/hermesh/internal/runtime/her"
	"github.com/hermeshai/hermesh/pkg/identity"
	"github.com/hermeshai/hermesh/pkg/relay"
)

type androidHerHandoffBridge struct {
	*androidHerStartBridge
	attached chan *androidHerStartConversation
}

func (b *androidHerHandoffBridge) Attach(_ context.Context, id string) (runtimeher.Conversation, error) {
	conv := &androidHerStartConversation{bridge: b.androidHerStartBridge, native: id, events: make(chan json.RawMessage, 4)}
	b.attached <- conv
	return conv, nil
}

// Starts the same supervised, independent Her chat that Android opens from a
// provider row. Both computer pairings and all scoped RPCs go through a real
// signed TLS relay. A fake Her bridge records the first prompt without running
// it, spawning an installer, calling a model, or using an account.
func TestAndroidHerProviderHandoffViaSignedRelay(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 45*time.Second)
	defer cancel()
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
	ownerID, deviceID := profile.GetOwnerId(), profile.GetDeviceKeyId()
	if ownerID != setup.GetOwnerId() || deviceID == "" {
		t.Fatal("no trusted Android identity in the relay")
	}
	scoped := func(method string, req, res proto.Message) (string, string) {
		t.Helper()
		return androidScopedQueue(t, core, ownerID, deviceID, method, req, res)
	}
	type computer struct {
		host   *machine.Machine
		bridge *androidHerHandoffBridge
	}
	const name = "Same workbench label"
	pair := func(pairingLabel string) computer {
		t.Helper()
		bridge := &androidHerHandoffBridge{
			androidHerStartBridge: &androidHerStartBridge{names: make(chan androidHerStartObserved, 4), prompts: make(chan androidHerPhotoPrompt, 4)},
			attached:              make(chan *androidHerStartConversation, 4),
		}
		host, err := machine.Open(machine.Config{DataDir: t.TempDir(), Logger: log, HTTPClient: server.Client(),
			Drivers: map[string]runtime.Driver{"her": runtimeher.NewDriver(bridge)}})
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = host.Close() })
		codes, outcome := make(pairingCodeWriter, 1), make(chan error, 1)
		go func() {
			outcome <- host.Pair(ctx, connaddr.Format(server.URL, ownerID), pairingLabel, codes, machine.PairOptions{})
		}()
		select {
		case code := <-codes:
			var approved localv1.ApproveMachinePairingResponse
			call("ApproveMachinePairing", &localv1.ApproveMachinePairingRequest{Code: code}, &approved)
			if approved.GetMachineId() == "" {
				t.Fatal("pairing did not name the exact machine")
			}
		case err := <-outcome:
			t.Fatalf("no signed pairing code: %v", err)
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
		// Pairing chooses unique labels, but a machine can subsequently
		// advertise a locally chosen name. Route by signed ID even if two
		// valid peers advertise the same name.
		if err := host.SetName(name); err != nil {
			t.Fatal(err)
		}
		hostCtx, stop := context.WithCancel(t.Context())
		done := make(chan struct{})
		go func() { defer close(done); _ = host.Run(hostCtx) }()
		t.Cleanup(func() { stop(); <-done })
		return computer{host, bridge}
	}
	other, selected := pair("First pair request"), pair("Second pair request")
	target, sibling := selected.host.MachineID(), other.host.MachineID()
	if target == "" || sibling == "" || target == sibling {
		t.Fatal("same-label computers must have distinct signed identities")
	}
	wait := func(label string, check func() bool) {
		t.Helper()
		for !check() {
			select {
			case <-ctx.Done():
				t.Fatalf("waiting for %s: %v", label, ctx.Err())
			case <-time.After(30 * time.Millisecond):
			}
		}
	}
	providers := func(machine string) (bool, string) {
		var catalog sessionv1.ListProvidersResponse
		code, _ := scoped("ListProvidersScoped", &sessionv1.ListProvidersRequest{MachineId: machine, ProjectId: "scratch"}, &catalog)
		for _, p := range catalog.GetProviders() {
			if p.GetInstanceId() == "her" && p.GetDriver() == "her" && p.GetEnabled() && p.GetInstalled() && p.GetAuthenticated() {
				return true, code
			}
		}
		return false, code
	}
	wait("two signed Her-ready machines with the same name", func() bool {
		var roster localv1.ListMachinesResponse
		call("ListMachines", &localv1.ListMachinesRequest{}, &roster)
		seen := 0
		for _, m := range roster.GetMachines() {
			if (m.GetMachineId() == target || m.GetMachineId() == sibling) && m.GetMachineName() == name && m.GetOnline() {
				seen++
			}
		}
		targetReady, _ := providers(target)
		siblingReady, _ := providers(sibling)
		return seen == 2 && targetReady && siblingReady
	})
	invoke := func(owner, device string, req *sessionv1.StartSessionRequest, reply *sessionv1.StartSessionResponse) (string, string) {
		t.Helper()
		body, err := protojson.Marshal(req)
		if err != nil {
			t.Fatal(err)
		}
		envelope, err := json.Marshal(map[string]any{"ownerId": owner, "deviceKeyId": device, "request": json.RawMessage(body)})
		if err != nil {
			t.Fatal(err)
		}
		wire, code, message := core.InvokeUnaryJSON("AndroidStartHerProviderHandoff", envelope, 10*time.Second)
		if reply != nil && code == "" && protojson.Unmarshal(wire, reply) != nil {
			t.Fatal("provider handoff returned an invalid signed start receipt")
		}
		if code != "" && len(wire) != 0 {
			t.Fatal("a rejected provider handoff carried a receipt")
		}
		return code, message
	}
	const prompt = "Please diagnose why the Codex CLI cannot run on this computer. Verify its version when ready and ask before making changes."
	request := &sessionv1.StartSessionRequest{
		MachineId: target, ProjectId: "scratch", CommandId: "android-her-repair-codex-command", InitialPrompt: prompt,
		Locale: "en-US", ModelSelection: &sessionv1.ModelSelection{InstanceId: "her"},
		Workspace:   &sessionv1.WorkspaceStrategy{Mode: identityv1.Workspace_WORKSPACE_IN_PLACE},
		RuntimeMode: identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED, InteractionMode: sessionv1.InteractionMode_INTERACTION_MODE_CODE,
	}
	if code, detail := invoke(ownerID, identity.Fingerprint([]byte("a different Android device")), request, nil); code != "failed_precondition" {
		t.Fatalf("wrong trusted device was not rejected: %s %s", code, detail)
	}
	full := proto.CloneOf(request)
	full.RuntimeMode = identityv1.RuntimeMode_RUNTIME_MODE_FULL_ACCESS
	if code, detail := invoke(ownerID, deviceID, full, nil); code != "invalid_argument" {
		t.Fatalf("unreviewed full access was not rejected: %s %s", code, detail)
	}
	const existingPrompt = "This is an unrelated Her chat."
	existingRequest := proto.CloneOf(request)
	existingRequest.CommandId, existingRequest.InitialPrompt = "android-her-handoff-existing", existingPrompt
	var existing sessionv1.StartSessionResponse
	if code, detail := scoped("StartSessionScoped", existingRequest, &existing); code != "" || existing.GetQueuedOffline() {
		t.Fatalf("the existing chat did not start online: %s %s", code, detail)
	}
	observation := func(want string) (androidHerStartObserved, *androidHerStartConversation) {
		t.Helper()
		var opened androidHerStartObserved
		select {
		case opened = <-selected.bridge.names:
		case <-ctx.Done():
			t.Fatal("the selected computer never created its native Her conversation")
		}
		select {
		case actual := <-selected.bridge.prompts:
			if actual.Native != opened.native || actual.ID == "" || len(actual.Input) != 1 ||
				actual.Input[0].Type != "text" || actual.Input[0].Text != want {
				t.Fatalf("the native Her conversation did not receive the exact prompt: %+v", actual)
			}
		case <-ctx.Done():
			t.Fatal("the selected Her conversation never received its only prompt")
		}
		select {
		case conv := <-selected.bridge.attached:
			if conv.native != opened.native {
				t.Fatal("Her attached the original prompt to a different native conversation")
			}
			return opened, conv
		case <-ctx.Done():
			t.Fatal("the selected native conversation did not attach")
		}
		return opened, nil
	}
	prior, _ := observation(existingPrompt)
	assertEmptyOutbox := func() {
		t.Helper()
		var outbox sessionv1.ListOutboxResponse
		call(androidQueueService+"ListOutbox", &sessionv1.ListOutboxRequest{MachineId: target}, &outbox)
		if len(outbox.GetEntries()) != 0 {
			t.Fatal("a provider handoff was queued for later delivery")
		}
	}
	if err := selected.host.SetMeshPaused(true); err != nil {
		t.Fatal(err)
	}
	wait("the selected host to go offline while its same-name sibling stays online", func() bool {
		_, status := providers(target)
		ready, _ := providers(sibling)
		return status != "" && ready
	})
	if code, detail := invoke(ownerID, deviceID, request, nil); code != "unavailable" {
		t.Fatalf("provider handoff did not refuse the offline exact computer: %s %s", code, detail)
	}
	assertEmptyOutbox()
	if err := selected.host.SetMeshPaused(false); err != nil {
		t.Fatal(err)
	}
	wait("the exact same selected host to reconnect", func() bool {
		ready, _ := providers(target)
		return ready
	})
	list := func(c computer) []*sessionv1.Session {
		t.Helper()
		reply, err := c.host.Local().ListSessions(&sessionv1.ListSessionsRequest{MachineId: c.host.MachineID()})
		if err != nil {
			t.Fatal(err)
		}
		return reply.GetSessions()
	}
	if rows := list(selected); len(rows) != 1 || rows[0].GetSessionId() != existing.GetSession().GetSessionId() {
		t.Fatal("the offline attempt created a maintenance chat or changed the ordinary chat before explicit retry")
	}

	var started, replay sessionv1.StartSessionResponse
	if code, detail := invoke(ownerID, deviceID, request, &started); code != "" {
		t.Fatalf("the explicitly retried provider handoff did not succeed on the selected computer: %s %s", code, detail)
	}
	if code, detail := invoke(ownerID, deviceID, request, &replay); code != "" {
		t.Fatalf("same command could not verify its existing receipt: %s %s", code, detail)
	}
	s, r := started.GetSession(), started.GetInitialRun()
	if started.GetQueuedOffline() || s.GetOfflineQueued() || s.GetSessionId() == "" || s.GetSessionId() == existing.GetSession().GetSessionId() ||
		s.GetMachineId() != target || s.GetProjectId() != "scratch" || s.GetAgent() != "her" ||
		s.GetRuntimeMode() != request.GetRuntimeMode() || s.GetEffectiveRuntimeMode() != request.GetRuntimeMode() ||
		s.GetInteractionMode() != request.GetInteractionMode() || s.GetWorkspace() != request.GetWorkspace().GetMode() ||
		!proto.Equal(s.GetModelSelection(), request.GetModelSelection()) || s.GetLineage().GetParentSessionId() != "" ||
		r.GetRunId() == "" || r.GetPrompt() != prompt || len(r.GetAttachments()) != 0 ||
		replay.GetSession().GetSessionId() != s.GetSessionId() || replay.GetInitialRun().GetRunId() != r.GetRunId() {
		t.Fatalf("handoff did not return an exact independent supervised Her start receipt: %v", &started)
	}
	modified := proto.CloneOf(request)
	modified.InitialPrompt = "Please make a completely different request."
	if code, _ := invoke(ownerID, deviceID, modified, nil); code != "invalid_argument" {
		t.Fatalf("existing command ID was accepted with a different initial prompt: %s", code)
	}
	modified = proto.CloneOf(request)
	modified.MachineId = sibling
	if code, _ := invoke(ownerID, deviceID, modified, nil); code != "invalid_argument" {
		t.Fatalf("existing command ID was accepted on the other same-name computer: %s", code)
	}
	native, conv := observation(prompt)
	if native.native == "" || native.native == prior.native || native.model != "" {
		t.Fatalf("handoff used the wrong native conversation or forced a model: %+v", native)
	}
	linked := &sessionv1.GetSessionRequest{MachineId: target, SessionId: s.GetSessionId(), Compact: true, ItemLimit: 8}
	wait("the exact linked chat to become navigable", func() bool {
		var response sessionv1.GetSessionResponse
		code, _ := scoped("GetSessionQueueInlineScoped", linked, &response)
		row := response.GetProjection().GetSession()
		return code == "" && !response.GetFromCache() && row.GetSessionId() == s.GetSessionId() &&
			row.GetMachineId() == target && row.GetProviderSessionRef() == native.native
	})
	wrong := proto.CloneOf(linked)
	wrong.MachineId = sibling
	if code, _ := scoped("GetSessionQueueInlineScoped", wrong, nil); code == "" {
		t.Fatal("the linked chat opened on the same-name sibling computer")
	}
	// A synthetic approval is what makes the Settings row change from
	// "View Chat" to "Confirm in Chat". Test the real host's projection;
	// never answer it or execute an approval action in the fixture.
	const approval = "Review fixture provider repair"
	conv.events <- json.RawMessage(`{"type":"approval_requested","call_id":"fixture-repair-approval","name":"fixture","summary":"` + approval + `"}`)
	wait("the handoff chat to show its own pending approval", func() bool {
		var response sessionv1.GetSessionResponse
		code, _ := scoped("GetSessionQueueInlineScoped", linked, &response)
		projection := response.GetProjection()
		row := projection.GetSession()
		if code != "" || response.GetFromCache() || row.GetStatus() != sessionv1.SessionStatus_SESSION_STATUS_WAITING_INPUT ||
			row.GetSessionId() != s.GetSessionId() || row.GetPendingRequestId() == "" {
			return false
		}
		for _, pending := range projection.GetRequests() {
			if pending.GetRequestId() == row.GetPendingRequestId() && pending.GetSessionId() == s.GetSessionId() &&
				pending.GetRunId() == r.GetRunId() && pending.GetStatus() == sessionv1.RuntimeRequestStatus_RUNTIME_REQUEST_STATUS_PENDING &&
				pending.GetApproval().GetCommand() == approval {
				return true
			}
		}
		return false
	})
	var ordinary sessionv1.GetSessionResponse
	ordinaryChat := proto.CloneOf(linked)
	ordinaryChat.SessionId = existing.GetSession().GetSessionId()
	if code, detail := scoped("GetSessionQueueInlineScoped", ordinaryChat, &ordinary); code != "" ||
		ordinary.GetProjection().GetSession().GetPendingRequestId() != "" {
		t.Fatalf("the independent chat acquired the handoff approval: %s %s", code, detail)
	}
	assertEmptyOutbox()
	if len(list(selected)) != 2 || len(list(other)) != 0 {
		t.Fatal("the handoff created extra sessions or reached the wrong computer")
	}
	for i, want := range []struct {
		host computer
		n    int
	}{{selected, 2}, {other, 0}} {
		bridge := want.host.bridge
		bridge.mu.Lock()
		created, prompted := bridge.created, bridge.invoked
		bridge.mu.Unlock()
		if created != want.n || prompted != want.n {
			t.Fatalf("host %d created %d native chats and delivered %d prompts; expected %d of each", i, created, prompted, want.n)
		}
	}
}
