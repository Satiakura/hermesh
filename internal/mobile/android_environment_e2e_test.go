package mobile

import (
	"encoding/json"
	"fmt"
	"log/slog"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"sync/atomic"
	"testing"
	"time"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	"github.com/hermeshai/hermesh/internal/machine"
	"github.com/hermeshai/hermesh/internal/owner"
	"github.com/hermeshai/hermesh/pkg/identity"
	"github.com/hermeshai/hermesh/pkg/relay"
	"google.golang.org/protobuf/proto"
)

// Exercise the JSON requests made by Android settings against a paired
// execution machine, over the same relay path as the phone.
func TestAndroidEnvironmentViaRelay(t *testing.T) {
	log := slog.New(slog.DiscardHandler)
	rs, err := relay.New(relay.Config{DataDir: t.TempDir(), Logger: log})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = rs.Close() })
	server := httptest.NewServer(rs.Handler())
	t.Cleanup(server.Close)
	claim, err := rs.ClaimCode()
	if err != nil {
		t.Fatal(err)
	}

	home := t.TempDir()
	t.Setenv("HER_HOME", home)
	t.Setenv("HER_CREDENTIAL_STORE", "file")
	herMarker := filepath.Join(home, ".her-home")
	if err := os.WriteFile(herMarker, []byte("keep Her data"), 0600); err != nil {
		t.Fatal(err)
	}
	desktop, err := owner.Open(owner.Config{DataDir: t.TempDir(), Logger: log,
		MachineConfig: machine.Config{ScreenBin: "unused-test-screen-helper", ScreenArgs: []string{"--test-source"},
			HerBin: filepath.Join(home, "no-test-runtime-installed")}})
	if err != nil {
		t.Fatal(err)
	}
	host := &Core{o: desktop, handler: desktop.LocalHandler(), log: log, streams: map[int64]*ffiStream{}}
	host.Resume()
	t.Cleanup(host.o.Close)
	t.Cleanup(host.Pause)
	startAndroidTestSigner(t, host)
	phone, err := StartInProcess(t.TempDir(), log)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(phone.o.Close)
	t.Cleanup(phone.Pause)
	type herApproval struct {
		owner, machine string
		enabled, allow bool
	}
	var expected atomic.Pointer[herApproval]
	var herSignatures atomic.Int32
	startAndroidTestSignerWithApproval(t, phone, func(req *localv1.SigningRequest) bool {
		switch req.Type {
		case identity.MessageType(&identityv1.Grant{}):
			t.Error("changing whether Her runs must not grant Her access to the workspace")
			return false
		case identity.MessageType(&identityv1.AdminCommand{}):
			want := expected.Load()
			cmd := &identityv1.AdminCommand{}
			if want == nil || proto.Unmarshal(req.Body, cmd) != nil || cmd.GetSetHer() == nil ||
				cmd.OwnerId != want.owner || cmd.TargetMachineId != want.machine ||
				cmd.GetSetHer().Enabled != want.enabled || cmd.GetSetHer().Erase {
				t.Errorf("unexpected admin signature request: %v", cmd)
				return false
			}
			herSignatures.Add(1)
			return want.allow
		}
		return true
	})

	call := func(core *Core, method string, args map[string]any) (map[string]any, error) {
		body, err := json.Marshal(args)
		if err != nil {
			return nil, err
		}
		reply, code, message := core.InvokeUnaryJSON(method, body, 20*time.Second)
		if code != "" {
			return nil, fmt.Errorf("%s: %s: %s", method, code, message)
		}
		var result map[string]any
		err = json.Unmarshal(reply, &result)
		return result, err
	}
	mustCall := func(core *Core, method string, args map[string]any) map[string]any {
		t.Helper()
		res, err := call(core, method, args)
		if err != nil {
			t.Fatal(err)
		}
		return res
	}

	mustCall(host, "Setup", map[string]any{"relayUrl": server.URL, "claimCode": claim,
		"rootLabel": "Desktop", "rootPlatform": "linux", "localMachineName": "Original host"})
	hostStatus := mustCall(host, "GetStatus", map[string]any{})
	id, _ := hostStatus["localMachineId"].(string)
	if id == "" {
		t.Fatalf("test execution machine did not start: %v", hostStatus)
	}
	if _, err := call(phone, "SetScreenPolicy", map[string]any{"machineId": id, "enabled": false}); err == nil {
		t.Fatal("an Android device that has not paired changed a machine's screen policy")
	}
	if _, err := call(phone, "SetHer", map[string]any{"machineId": id, "enabled": true}); err == nil {
		t.Fatal("an Android device that has not paired enabled Her")
	}
	inviteURL := mustCall(host, "CreateJoinInvite", map[string]any{})["link"]
	invite, err := owner.ParseInviteLink(fmt.Sprint(inviteURL))
	if err != nil {
		t.Fatal(err)
	}
	join := mustCall(phone, "RequestJoin", map[string]any{
		"relayUrl": invite.RelayURL, "ownerId": invite.OwnerID, "inviteKey": invite.Key,
		"rootLabel": "Test Android", "rootPlatform": "android",
	})
	code := map[string]any{"code": join["code"]}
	mustCall(host, "ApproveDevicePairing", code)
	mustCall(phone, "WaitJoin", code)
	mustCall(phone, "ConfirmJoin", map[string]any{"code": join["code"], "accept": true})

	screenStatus := func(core *Core) map[string]any {
		t.Helper()
		machines, _ := mustCall(core, "ListMachines", map[string]any{})["machines"].([]any)
		for _, raw := range machines {
			row, _ := raw.(map[string]any)
			if row["machineId"] == id {
				status, _ := row["status"].(map[string]any)
				screen, _ := status["screen"].(map[string]any)
				return screen
			}
		}
		return nil
	}
	assertScreen := func(screen map[string]any, enabled bool) {
		t.Helper()
		available, _ := screen["available"].(bool)
		off, _ := screen["off"].(bool)
		if screen["way"] != "test" || available != enabled || off == enabled {
			t.Fatalf("screen status after setting enabled=%v: %v", enabled, screen)
		}
	}
	deadline := time.Now().Add(10 * time.Second)
	for screenStatus(phone) == nil && time.Now().Before(deadline) {
		time.Sleep(50 * time.Millisecond)
	}
	assertScreen(screenStatus(phone), true)
	wrong := identity.MachineID([]byte("not the paired host"))
	if _, err := call(phone, "SetScreenPolicy", map[string]any{"machineId": wrong, "enabled": false}); err == nil {
		t.Fatal("screen policy accepted an unverified target")
	}
	assertScreen(screenStatus(host), true)
	for _, enabled := range []bool{false, true} {
		mustCall(phone, "SetScreenPolicy", map[string]any{"machineId": id, "enabled": enabled})
		assertScreen(screenStatus(host), enabled)
		assertScreen(screenStatus(phone), enabled)
	}

	herStatus := func(core *Core) map[string]any {
		t.Helper()
		machines, _ := mustCall(core, "ListMachines", map[string]any{})["machines"].([]any)
		for _, raw := range machines {
			row, _ := raw.(map[string]any)
			if row["machineId"] == id {
				status, _ := row["status"].(map[string]any)
				her, _ := status["her"].(map[string]any)
				return her
			}
		}
		return nil
	}
	assertHer := func(core *Core, enabled, data bool) {
		t.Helper()
		her := herStatus(core)
		if her == nil || (her["enabled"] == true) != enabled || (her["data"] == true) != data ||
			her["mesh"] == true || her["clientPublicKey"] == nil {
			t.Fatalf("Her enabled=%v and data=%v without a mesh grant: %v", enabled, data, her)
		}
	}
	assertHer(phone, false, false)
	expectHer := func(enabled, allow bool) {
		expected.Store(&herApproval{owner: invite.OwnerID, machine: id, enabled: enabled, allow: allow})
	}
	herOn := map[string]any{"machineId": id, "enabled": true}
	expectHer(true, false)
	if _, err := call(phone, "SetHer", herOn); err == nil {
		t.Fatal("the machine enabled Her after the signer declined")
	}
	assertHer(host, false, false)
	expectHer(true, true)
	mustCall(phone, "SetHer", herOn)
	assertHer(host, true, true)
	assertHer(phone, true, true)
	expected.Store(nil)
	for _, method := range []string{"SetHer", "/hermesh.local.v1.LocalService/%53etHer?alias=1"} {
		if _, code, _ := phone.InvokeUnaryJSON(method,
			[]byte(fmt.Sprintf(`{"machineId":%q,"erase":true}`, id)), 3*time.Second); code != "invalid_argument" {
			t.Fatalf("the Android bridge accepted erase via %s: %q", method, code)
		}
	}
	assertHer(host, true, true)
	expectHer(false, true)
	mustCall(phone, "SetHer", map[string]any{"machineId": id, "enabled": false})
	assertHer(host, false, true)
	assertHer(phone, false, true)
	expected.Store(nil)
	if count := herSignatures.Load(); count != 3 {
		t.Fatalf("expected exactly the enable (declined and approved) and disable signatures, got %d", count)
	}
	if body, err := os.ReadFile(herMarker); err != nil || string(body) != "keep Her data" {
		t.Fatalf("stopping Her changed its data: %q %v", body, err)
	}

	dir := t.TempDir()
	marker := filepath.Join(dir, "keep.txt")
	if err := os.WriteFile(marker, []byte("preserve me"), 0600); err != nil {
		t.Fatal(err)
	}
	folders := mustCall(phone, "ListMachineFolders", map[string]any{"machineId": id, "path": dir})
	fullPath, _ := folders["fullPath"].(string)
	if fullPath == "" {
		t.Fatalf("remote folder is not selectable: %v", folders)
	}
	if _, err := call(phone, "ListMachineFolders", map[string]any{"machineId": id, "path": marker}); err == nil {
		t.Fatal("the execution machine accepted a file as a folder")
	}
	t.Run("ProjectFolders", func(t *testing.T) {
		must := func(method string, args map[string]any) map[string]any {
			t.Helper()
			reply, err := call(phone, method, args)
			if err != nil {
				t.Fatal(err)
			}
			return reply
		}
		sandbox := t.TempDir()
		parent := filepath.Join(sandbox, "folder-parent")
		if err := os.Mkdir(parent, 0700); err != nil {
			t.Fatal(err)
		}
		t.Setenv("GIT_CONFIG_NOSYSTEM", "1")
		t.Setenv("GIT_CONFIG_GLOBAL", filepath.Join(sandbox, "no-global-git-config"))
		t.Setenv("GIT_TEMPLATE_DIR", t.TempDir())
		canonical, _ := must("ListMachineFolders", map[string]any{"machineId": id, "path": parent})["fullPath"].(string)
		if canonical == "" {
			t.Fatal("the test parent folder was not verified")
		}
		request := func(machine, name string, git bool) map[string]any {
			return map[string]any{"machineId": machine, "parent": canonical, "name": name, "gitInit": git}
		}
		if _, err := call(phone, "CreateMachineFolder", request(id, "../should-not-exist", false)); err == nil {
			t.Fatal("a folder name escaped the selected parent")
		}
		if _, err := os.Lstat(filepath.Join(sandbox, "should-not-exist")); !os.IsNotExist(err) {
			t.Fatalf("escaping the test parent created something: %v", err)
		}
		if _, err := call(phone, "CreateMachineFolder", request(wrong, "wrong-host", false)); err == nil {
			t.Fatal("folder creation reached an unverified machine")
		}
		for _, item := range []struct {
			name string
			git  bool
		}{{"Empty fixture", false}, {"Git fixture", true}} {
			must("CreateMachineFolder", request(id, item.name, item.git))
			child := filepath.Join(parent, item.name)
			sentinel := filepath.Join(child, "keep.txt")
			if err := os.WriteFile(sentinel, []byte("keep"), 0600); err != nil {
				t.Fatal(err)
			}
			listing := must("ListMachineFolders", map[string]any{"machineId": id, "path": child})
			if listing["fullPath"] == nil || (listing["repo"] == true) != item.git {
				t.Fatalf("new folder was not recognized as Git=%v: %v", item.git, listing)
			}
			if _, err := call(phone, "CreateMachineFolder", request(id, item.name, true)); err == nil {
				t.Fatal("creation overwrote an existing folder")
			}
			if data, err := os.ReadFile(sentinel); err != nil || string(data) != "keep" {
				t.Fatalf("retry changed an existing file: %q %v", data, err)
			}
		}
	})
	mustCall(phone, "RenameMachine", map[string]any{"machineId": id, "machineName": "Android changed host"})
	mustCall(phone, "SetMachinePaused", map[string]any{"machineId": id, "paused": true})
	waitHost := func(wantPaused bool) {
		t.Helper()
		deadline := time.Now().Add(10 * time.Second)
		for time.Now().Before(deadline) {
			machines, _ := mustCall(host, "ListMachines", map[string]any{})["machines"].([]any)
			for _, raw := range machines {
				m, _ := raw.(map[string]any)
				status, _ := m["status"].(map[string]any)
				paused, _ := status["paused"].(bool)
				if status != nil && m["machineId"] == id && m["machineName"] == "Android changed host" && paused == wantPaused {
					return
				}
			}
			time.Sleep(50 * time.Millisecond)
		}
		t.Fatalf("remote machine name or paused state did not apply (want paused %v)", wantPaused)
	}
	waitHost(true)
	mustCall(phone, "SetMachinePaused", map[string]any{"machineId": id, "paused": false})
	waitHost(false)

	project := map[string]any{"machineId": id, "projectId": "android-project"}
	mustCall(phone, "AddProject", map[string]any{"machineId": id, "projectId": "android-project",
		"path": fullPath, "workspace": "WORKSPACE_IN_PLACE"})
	hostProjects := func() []any {
		rows, _ := mustCall(host, "ListProjects", map[string]any{"machineId": id})["projects"].([]any)
		return rows
	}
	if !slices.ContainsFunc(hostProjects(), func(raw any) bool {
		p, _ := raw.(map[string]any)
		return p["projectId"] == "android-project" && p["path"] == fullPath && p["workspace"] == "WORKSPACE_IN_PLACE"
	}) {
		t.Fatal("remote machine did not register the selected project")
	}
	mustCall(phone, "RemoveProject", project)
	if slices.ContainsFunc(hostProjects(), func(raw any) bool {
		p, _ := raw.(map[string]any)
		return p["projectId"] == "android-project"
	}) {
		t.Fatal("remote machine still lists the removed project")
	}
	if body, err := os.ReadFile(marker); err != nil || string(body) != "preserve me" {
		t.Fatalf("removing the project changed local files: %q %v", body, err)
	}
}
