package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"log/slog"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/connaddr"
	"github.com/hermeshai/hermesh/internal/kernel"
	"github.com/hermeshai/hermesh/internal/machine"
	"github.com/hermeshai/hermesh/internal/owner"
	"github.com/hermeshai/hermesh/internal/runtime"
	runtimeher "github.com/hermeshai/hermesh/internal/runtime/her"
	"github.com/hermeshai/hermesh/internal/runtime/scripted"
	"github.com/hermeshai/hermesh/pkg/relay"
	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"
)

func TestAndroidHerFamilyArchiveViaRelay(t *testing.T) {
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
	ctx, cancel := context.WithTimeout(t.Context(), 50*time.Second)
	defer cancel()
	pairedHost := func(name string) *machine.Machine {
		t.Helper()
		bridge := &androidHerStartBridge{names: make(chan androidHerStartObserved, 4), prompts: make(chan androidHerPhotoPrompt, 4)}
		coding := scripted.NewNamed("her-family-fixture")
		host, err := machine.Open(machine.Config{DataDir: t.TempDir(), Logger: log, HTTPClient: server.Client(),
			Drivers: map[string]runtime.Driver{"her": runtimeher.NewDriver(bridge), coding.Kind(): coding}})
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = host.Close() })
		codes := make(pairingCodeWriter, 1)
		pair := make(chan error, 1)
		go func() {
			pair <- host.Pair(ctx, connaddr.Format(server.URL, setup.OwnerId), name, codes, machine.PairOptions{})
		}()
		var code string
		select {
		case code = <-codes:
		case err := <-pair:
			t.Fatalf("no pairing code for %s: %v", name, err)
		case <-ctx.Done():
			t.Fatal(ctx.Err())
		}
		var approved localv1.ApproveMachinePairingResponse
		call("ApproveMachinePairing", &localv1.ApproveMachinePairingRequest{Code: code, MachineName: name}, &approved)
		select {
		case err := <-pair:
			if err != nil {
				t.Fatal(err)
			}
		case <-ctx.Done():
			t.Fatal(ctx.Err())
		}
		if _, err := host.Sessions().UpsertProviderInstance(ctx, kernel.OwnerPrincipal(setup.OwnerId, "Owner"),
			&sessionv1.ProviderInstanceConfig{InstanceId: coding.Kind(), Driver: coding.Kind(), DisplayName: name, Enabled: true}); err != nil {
			t.Fatal(err)
		}
		hostCtx, stop := context.WithCancel(t.Context())
		done := make(chan struct{})
		go func() { defer close(done); _ = host.Run(hostCtx) }()
		t.Cleanup(func() { stop(); <-done })
		for {
			code, _ := androidScopedQueue(t, core, profile.GetOwnerId(), profile.GetDeviceKeyId(), "ListProvidersScoped",
				&sessionv1.ListProvidersRequest{MachineId: approved.GetMachineId(), ProjectId: "scratch"}, nil)
			if code == "" {
				return host
			}
			select {
			case <-ctx.Done():
				t.Fatalf("paired computer %s did not become reachable: %s", name, code)
			case <-time.After(50 * time.Millisecond):
			}
		}
	}
	first, second := pairedHost("Her computer"), pairedHost("Second computer")
	for {
		var roster localv1.ListMachinesResponse
		if err := androidTestJSONCall(core, "ListMachines", &localv1.ListMachinesRequest{}, &roster); err == nil {
			online := map[string]bool{}
			for _, entry := range roster.GetMachines() {
				online[entry.GetMachineId()] = entry.GetOnline()
			}
			if online[first.MachineID()] && online[second.MachineID()] {
				break
			}
		}
		select {
		case <-ctx.Done():
			t.Fatal("both signed archive computers did not come online")
		case <-time.After(50 * time.Millisecond):
		}
	}
	start := func(host *machine.Machine, title, provider, herParent string) *sessionv1.Session {
		t.Helper()
		var receipt sessionv1.StartSessionResponse
		req := &sessionv1.StartSessionRequest{
			CommandId: "android-family-" + title, ProjectId: "scratch", MachineId: host.MachineID(), Title: title,
			ModelSelection:  &sessionv1.ModelSelection{InstanceId: provider},
			Workspace:       &sessionv1.WorkspaceStrategy{Mode: identityv1.Workspace_WORKSPACE_IN_PLACE},
			ParentSessionId: herParent,
		}
		if herParent != "" {
			req.ParentRelationship = "her"
		}
		code, detail := androidScopedQueue(t, core, profile.GetOwnerId(), profile.GetDeviceKeyId(), "StartSessionScoped", req, &receipt)
		row := receipt.GetSession()
		if code != "" || row.GetSessionId() == "" || row.GetMachineId() != host.MachineID() ||
			row.GetOfflineQueued() || herParent != "" && (row.GetLineage().GetParentSessionId() != herParent ||
			row.GetLineage().GetRelationship() != "her") {
			t.Fatalf("could not start exact %s on %s: %s %s %v", title, host.MachineID(), code, detail, row)
		}
		return row
	}
	parent := start(first, "Main test conversation", "her", "")
	const coding = "her-family-fixture"
	local := start(first, "Same computer", coding, parent.GetSessionId())
	remote := start(second, "Cross computer", coding, parent.GetSessionId())
	previously := start(second, "Earlier archive", coding, parent.GetSessionId())
	unrelated := start(second, "Unrelated coding session", coding, "")
	if _, err := second.Local().Archive(ctx, previously.GetSessionId()); err != nil {
		t.Fatal(err)
	}

	type target = map[string]string
	scope := target{"owner": profile.GetOwnerId(), "device": profile.GetDeviceKeyId(),
		"machine": first.MachineID(), "session": parent.GetSessionId()}
	body := func(change target) []byte {
		t.Helper()
		req := make(target, len(scope)+len(change))
		for k, v := range scope {
			req[k] = v
		}
		for k, v := range change {
			req[k] = v
		}
		data, err := json.Marshal(req)
		if err != nil {
			t.Fatal(err)
		}
		return data
	}
	ffi := func(method string, data []byte, reply any, code string) {
		t.Helper()
		res, why, detail := core.InvokeUnaryJSON(method, data, 12*time.Second)
		if why != code || (why != "" && len(res) != 0) || (why == "" && reply != nil && json.Unmarshal(res, reply) != nil) {
			t.Fatalf("%s returned %q (%s) and %s; want %q", method, why, detail, res, code)
		}
	}
	type member struct {
		Machine string `json:"machineId"`
		Session string `json:"sessionId"`
		Title   string `json:"title"`
	}
	type review struct {
		Review     string   `json:"review"`
		Parent     member   `json:"parent"`
		Children   []member `json:"children"`
		Archivable bool     `json:"archivable"`
	}
	type result struct {
		Receipt  string   `json:"receipt"`
		Outcome  string   `json:"outcome"`
		Sessions []member `json:"sessions"`
		Failed   []member `json:"failed"`
	}
	exactMembers := func(got []member, expected ...*sessionv1.Session) bool {
		if len(got) != len(expected) {
			return false
		}
		set := map[[2]string]bool{}
		for _, row := range got {
			set[[2]string{row.Machine, row.Session}] = true
		}
		for _, row := range expected {
			if !set[[2]string{row.GetMachineId(), row.GetSessionId()}] {
				return false
			}
		}
		return true
	}
	requireArchives := func(archived bool, rows ...*sessionv1.Session) {
		t.Helper()
		for _, row := range rows {
			host := first
			if row.GetMachineId() == second.MachineID() {
				host = second
			}
			current, err := host.Sessions().Store().Session(row.GetSessionId())
			if err != nil || (current.GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_ARCHIVED) != archived {
				t.Fatalf("%s archive expectation %v; got %s (%v)", row.GetTitle(), archived, current.GetStatus(), err)
			}
		}
	}
	preview := func(expected ...*sessionv1.Session) review {
		t.Helper()
		var offer review
		ffi(previewHerFamilyArchive, body(nil), &offer, "")
		if offer.Review == "" || !offer.Archivable || !exactMembers([]member{offer.Parent}, parent) ||
			!exactMembers(offer.Children, expected...) || offer.Parent.Title != parent.GetTitle() {
			t.Fatalf("the Her archive preview is not bounded to the exact family: %+v", offer)
		}
		return offer
	}
	valid := body(nil)
	ffi(previewHerFamilyArchive, bytes.Replace(valid, []byte(`"owner":`), []byte(`"Owner":`), 1), nil, "invalid_argument")
	ffi(previewHerFamilyArchive, body(target{"review": "not-part-of-preview"}), nil, "invalid_argument")
	ffi(commitHerFamilyArchive, valid, nil, "invalid_argument")
	ffi(undoHerFamilyArchive, body(target{"receipt": "wrong format!"}), nil, "invalid_argument")
	ffi(previewHerFamilyArchive, body(target{"owner": "o_" + strings.Repeat("q", 24)}), nil, "failed_precondition")
	ffi(previewHerFamilyArchive, body(target{"device": strings.Repeat("q", 52)}), nil, "failed_precondition")
	stale := preview(local, remote)
	late := start(second, "Newly delegated work", coding, parent.GetSessionId())
	ffi(commitHerFamilyArchive, body(target{"review": stale.Review}), nil, "failed_precondition")
	requireArchives(false, parent, local, remote, late, unrelated)
	requireArchives(true, previously)

	watch := core.OpenJSONStream("Watch", nil)
	defer core.CloseStream(watch)
	stopWatch := context.AfterFunc(ctx, func() { core.CloseStream(watch) })
	defer stopWatch()
	observed := map[string]*sessionv1.Session{}
	trusted := false
	// Poll the same long-lived Watch connection as the Android drawer; no
	// application of the narrow archive/undo results to the world is needed.
	watchArchives := func(want bool) {
		t.Helper()
		exact := func(expected *sessionv1.Session) bool {
			row := observed[expected.GetSessionId()]
			return row.GetMachineId() == expected.GetMachineId() && row.GetAgent() == expected.GetAgent() &&
				row.GetTitle() == expected.GetTitle() && proto.Equal(row.GetLineage(), expected.GetLineage()) &&
				(row.GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_ARCHIVED) == want
		}
		for !trusted || !exact(parent) || !exact(remote) {
			payload, done, code, message := core.NextStreamFrame(watch)
			if done || code != "" {
				t.Fatalf("Watch did not report archive=%t for the exact Her conversation and its cross-computer child: %s %s",
					want, code, message)
			}
			var frame localv1.WatchResponse
			if err := protojson.Unmarshal(payload, &frame); err != nil {
				t.Fatal(err)
			}
			if frame.GetReset_() {
				clear(observed)
			}
			if status := frame.GetStatus(); status != nil {
				if status.GetOwnerId() != profile.GetOwnerId() || status.GetDeviceKeyId() != profile.GetDeviceKeyId() ||
					status.GetRemoved() || status.GetSignedOut() {
					t.Fatal("archive observation crossed the trusted Android workspace")
				}
				trusted = true
			}
			for _, id := range frame.GetDeletedSessionIds() {
				delete(observed, id)
			}
			for _, row := range frame.GetSessions() {
				observed[row.GetSessionId()] = row
			}
		}
	}
	watchArchives(false)

	fresh := preview(local, remote, late)
	var archived result
	ffi(commitHerFamilyArchive, body(target{"review": fresh.Review}), &archived, "")
	if archived.Receipt == "" || archived.Outcome != "archived" || len(archived.Failed) != 0 ||
		!exactMembers(archived.Sessions, parent, local, remote, late) {
		t.Fatalf("unexpected family archive execution receipt: %+v", archived)
	}
	requireArchives(true, parent, local, remote, late, previously)
	requireArchives(false, unrelated)
	watchArchives(true)
	ffi(undoHerFamilyArchive, body(target{"receipt": archived.Receipt, "device": strings.Repeat("q", 52)}), nil, "failed_precondition")
	var restored result
	ffi(undoHerFamilyArchive, body(target{"receipt": archived.Receipt}), &restored, "")
	if restored.Outcome != "restored" || len(restored.Failed) != 0 || !exactMembers(restored.Sessions, parent, local, remote, late) {
		t.Fatalf("unexpected family undo receipt: %+v", restored)
	}
	requireArchives(false, parent, local, remote, late, unrelated)
	requireArchives(true, previously)
	watchArchives(false)

	// A new archive of the same session has a different version. Undo can
	// restore the older app operation only where that exact version remains.
	again := preview(local, remote, late)
	var archivedAgain result
	ffi(commitHerFamilyArchive, body(target{"review": again.Review}), &archivedAgain, "")
	if archivedAgain.Receipt == "" || archivedAgain.Outcome != "archived" {
		t.Fatalf("the second family archive did not complete: %+v", archivedAgain)
	}
	if _, err := second.Local().Unarchive(ctx, remote.GetSessionId()); err != nil {
		t.Fatal(err)
	}
	if _, err := second.Local().Rename(ctx, remote.GetSessionId(), "Changed on the other device"); err != nil {
		t.Fatal(err)
	}
	if _, err := second.Local().Archive(ctx, remote.GetSessionId()); err != nil {
		t.Fatal(err)
	}
	var partial result
	ffi(undoHerFamilyArchive, body(target{"receipt": archivedAgain.Receipt}), &partial, "")
	if partial.Outcome != "partial" || !exactMembers(partial.Sessions, parent, local, late) || !exactMembers(partial.Failed, remote) {
		t.Fatalf("undo should report exactly the newer replacement archive it could not restore: %+v", partial)
	}
	requireArchives(false, parent, local, late, unrelated)
	requireArchives(true, remote, previously)

	if err := second.SetMeshPaused(true); err != nil {
		t.Fatal(err)
	}
	ffi(previewHerFamilyArchive, valid, nil, "failed_precondition")
	requireArchives(false, parent, local, late, unrelated)
	requireArchives(true, remote, previously)

	core.Pause()
	ffi(previewHerFamilyArchive, valid, nil, "unavailable")
}
