package mobile

import (
	"context"
	"encoding/json"
	"slices"
	"strings"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/internal/machine"
	"github.com/hermeshai/hermesh/pkg/identity"
)

func verifyAndroidPagedSessionScope(t *testing.T, core *Core, host *machine.Machine) {
	t.Helper()
	const svc = "/hermesh.session.v1.SessionService/"
	const older, latest = "historical page marker", "latest page marker"
	machineID := host.MachineID()
	rpc := func(method string, request, response proto.Message) {
		t.Helper()
		if err := androidTestJSONCall(core, method, request, response); err != nil {
			t.Fatal(err)
		}
	}

	var status localv1.GetStatusResponse
	rpc("GetStatus", &localv1.GetStatusRequest{}, &status)
	var profiles localv1.ListProfilesResponse
	rpc("ListProfiles", &localv1.ListProfilesRequest{}, &profiles)
	var originalProfile string
	for _, row := range profiles.GetProfiles() {
		if row.GetCurrent() {
			originalProfile = row.GetId()
		}
	}
	if originalProfile == "" || !status.GetInitialized() || status.GetOwnerId() == "" || status.GetDeviceKeyId() == "" {
		t.Fatal("fixture needs an initialized Android profile")
	}

	var started sessionv1.StartSessionResponse
	rpc(svc+"StartSession", &sessionv1.StartSessionRequest{
		MachineId: machineID, ProjectId: "scratch", CommandId: "android-paged-session-start",
		InitialPrompt: "say " + older, RuntimeMode: identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED,
		Workspace:      &sessionv1.WorkspaceStrategy{Mode: identityv1.Workspace_WORKSPACE_IN_PLACE},
		ModelSelection: &sessionv1.ModelSelection{InstanceId: "scripted", Model: "scripted-fast"},
	}, &started)
	id, firstRun := started.GetSession().GetSessionId(), started.GetInitialRun().GetRunId()
	if started.GetQueuedOffline() || id == "" || firstRun == "" {
		t.Fatalf("expected a signed online start: %v", &started)
	}
	ctx, cancel := context.WithTimeout(t.Context(), 20*time.Second)
	defer cancel()
	waitIdle := func(turns uint32) {
		t.Helper()
		// Poll the host row, not the owner history cache, before fetching the first page.
		for {
			row, err := host.Sessions().Store().Session(id)
			if err == nil && row.GetStatus() == sessionv1.SessionStatus_SESSION_STATUS_IDLE &&
				row.GetProgress().GetTurnCount() == turns {
				return
			}
			select {
			case <-ctx.Done():
				t.Fatalf("waiting for %d turns to settle: %v %v", turns, row, err)
			case <-time.After(30 * time.Millisecond):
			}
		}
	}
	waitIdle(1)
	var dispatched sessionv1.DispatchMessageResponse
	rpc(svc+"DispatchMessage", &sessionv1.DispatchMessageRequest{
		MachineId: machineID, SessionId: id, CommandId: "android-paged-session-next",
		Text: strings.Repeat("think pager fixture reasoning\n", 90) + "say " + latest,
	}, &dispatched)
	waitIdle(2)

	hasText := func(items []*sessionv1.TurnItem, run, text string) bool {
		return slices.ContainsFunc(items, func(item *sessionv1.TurnItem) bool {
			return item.GetRunId() == run && item.GetKind() == sessionv1.TurnItemKind_TURN_ITEM_KIND_ASSISTANT_MESSAGE &&
				item.GetText() == text
		})
	}
	var tail sessionv1.GetSessionResponse
	rpc(svc+"GetSession", &sessionv1.GetSessionRequest{
		MachineId: machineID, SessionId: id, Compact: true, ItemLimit: 80,
	}, &tail)
	tailItems := tail.GetProjection().GetItems()
	if tail.GetFromCache() || !tail.GetHasEarlierItems() || len(tailItems) == 0 ||
		!hasText(tailItems, dispatched.GetRun().GetRunId(), latest) || hasText(tailItems, firstRun, older) {
		t.Fatalf("expected latest page containing only the latest turn's answer: items=%d earlier=%t", len(tailItems), tail.GetHasEarlierItems())
	}
	cursor := tailItems[0].GetSeq()
	request := &sessionv1.GetSessionRequest{
		MachineId: machineID, SessionId: id, Compact: true, ItemLimit: 80, BeforeItemSeq: cursor,
	}
	callPage := func(ownerID, deviceID string, req *sessionv1.GetSessionRequest) ([]byte, string, string) {
		t.Helper()
		requestJSON, err := protojson.Marshal(req)
		if err != nil {
			t.Fatal(err)
		}
		payload, err := json.Marshal(struct {
			Owner   string          `json:"ownerId"`
			Device  string          `json:"deviceKeyId"`
			Request json.RawMessage `json:"request"`
		}{ownerID, deviceID, requestJSON})
		if err != nil {
			t.Fatal(err)
		}
		return core.InvokeUnaryJSON(svc+"GetSessionScoped", payload, 10*time.Second)
	}
	ownerID, deviceID := status.GetOwnerId(), status.GetDeviceKeyId()
	assertEarlier := func() {
		t.Helper()
		raw, code, msg := callPage(ownerID, deviceID, request)
		if code != "" {
			t.Fatalf("get scoped page: %s %s", code, msg)
		}
		var res sessionv1.GetSessionResponse
		if err := protojson.Unmarshal(raw, &res); err != nil {
			t.Fatal(err)
		}
		page := res.GetProjection()
		if page.GetSession().GetSessionId() != id || page.GetSession().GetMachineId() != machineID ||
			res.GetHasEarlierItems() || !hasText(page.GetItems(), firstRun, older) {
			t.Fatalf("expected the prior answer from the exact signed machine and session, got %v", page)
		}
		var previous uint64
		for _, item := range page.GetItems() {
			if seq := item.GetSeq(); seq <= previous || seq >= cursor {
				t.Fatalf("page should be ordered and exclude the cursor: previous=%d seq=%d cursor=%d", previous, seq, cursor)
			}
			previous = item.GetSeq()
		}
	}
	assertRejected := func(label, want, ownerID, deviceID string, req *sessionv1.GetSessionRequest) {
		t.Helper()
		if raw, code, msg := callPage(ownerID, deviceID, req); code != want || len(raw) != 0 {
			t.Fatalf("%s: wanted %s without data, got %s %s (%d bytes)", label, want, code, msg, len(raw))
		}
	}
	assertEarlier()
	assertRejected("wrong owner", "failed_precondition", identity.OwnerID([]byte("paging sibling owner")), deviceID, request)
	assertRejected("wrong device", "failed_precondition", ownerID, identity.Fingerprint([]byte("paging sibling device")), request)
	wrongMachine := proto.CloneOf(request)
	wrongMachine.MachineId = identity.MachineID([]byte("paging sibling machine"))
	assertRejected("wrong machine", "failed_precondition", ownerID, deviceID, wrongMachine)
	wrongSession := proto.CloneOf(request)
	wrongSession.SessionId += "other"
	assertRejected("wrong session on the right machine", "failed_precondition", ownerID, deviceID, wrongSession)
	unbounded := proto.CloneOf(request)
	unbounded.BeforeItemSeq = 0
	assertRejected("missing exclusive cursor", "invalid_argument", ownerID, deviceID, unbounded)

	var added localv1.AddProfileResponse
	rpc("AddProfile", &localv1.AddProfileRequest{}, &added)
	t.Cleanup(func() {
		if err := androidTestJSONCall(core, "SwitchProfile",
			&localv1.SwitchProfileRequest{Id: originalProfile}, &localv1.SwitchProfileResponse{}); err != nil {
			t.Errorf("restore signed profile: %v", err)
		}
	})
	var other localv1.GetStatusResponse
	rpc("GetStatus", &localv1.GetStatusRequest{}, &other)
	if added.GetId() == "" || added.GetId() == originalProfile || other.GetInitialized() {
		t.Fatal("expected a distinct active profile before testing cross-profile access")
	}
	assertRejected("exact request while another profile is active", "failed_precondition", ownerID, deviceID, request)
	rpc("SwitchProfile", &localv1.SwitchProfileRequest{Id: originalProfile}, &localv1.SwitchProfileResponse{})
	assertEarlier()
}
