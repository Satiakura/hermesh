package owner

import (
	"context"
	"testing"
	"time"

	"connectrpc.com/connect"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	machinev1 "github.com/hermeshai/hermesh/gen/go/hermesh/machine/v1"
	"github.com/hermeshai/hermesh/internal/screen"
	"github.com/hermeshai/hermesh/pkg/identity"
)

func TestAndroidScreenRequiresExactWorkspaceAndPhysicalPresence(t *testing.T) {
	d, err := Open(Config{DataDir: t.TempDir(), NoLocalMachine: true})
	if err != nil {
		t.Fatal(err)
	}
	defer d.Close()
	root, err := identity.GenerateKey()
	if err != nil {
		t.Fatal(err)
	}
	o := d.owner()
	ownerID := identity.OwnerID(identity.MarshalPublicKey(root.Public()))
	otherOwnerID := identity.OwnerID([]byte("another owner"))
	enabled := identity.MachineID([]byte("enabled"))
	off := identity.MachineID([]byte("off"))
	offline := identity.MachineID([]byte("offline"))
	busy := identity.MachineID([]byte("busy"))
	blocked := identity.MachineID([]byte("blocked"))
	o.ownerID, o.rootPub = ownerID, root.Public()
	o.rep.src = &sources{feeds: map[string]*feed{
		enabled: {online: true, status: &machinev1.MachineStatus{Screen: &machinev1.ScreenStatus{Available: true}}},
		off:     {online: true, status: &machinev1.MachineStatus{Screen: &machinev1.ScreenStatus{Off: true}}},
		offline: {status: &machinev1.MachineStatus{Screen: &machinev1.ScreenStatus{Available: true}}},
		busy:    {online: true, status: &machinev1.MachineStatus{Screen: &machinev1.ScreenStatus{Available: true, Viewer: "Desktop"}}},
		blocked: {online: true, status: &machinev1.MachineStatus{Screen: &machinev1.ScreenStatus{Available: true, Error: "locked"}}},
	}}
	defer func() { o.rep.src = nil }()
	signer, stop := d.hub.watch(true)
	defer stop()
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	unexpected := func(screen.Kind, []byte) { t.Error("the viewer reached the transport without valid authorization") }
	for _, tc := range []struct {
		owner, machine string
		code           connect.Code
	}{
		{otherOwnerID, enabled, connect.CodeFailedPrecondition},
		{ownerID, identity.MachineID([]byte("unknown")), connect.CodeNotFound},
		{ownerID, off, connect.CodeFailedPrecondition},
		{ownerID, offline, connect.CodeUnavailable},
		{ownerID, busy, connect.CodeFailedPrecondition},
		{ownerID, blocked, connect.CodePermissionDenied},
		{ownerID, "m_invalid", connect.CodeInvalidArgument},
	} {
		if err := d.ViewScreen(ctx, tc.owner, tc.machine, nil, unexpected); connect.CodeOf(err) != tc.code {
			t.Errorf("target %s/%s: got %v, want %v", tc.owner, tc.machine, err, tc.code)
		}
	}
	if err := d.MobileScreen(ctx, ownerID, enabled, nil, NewScreenControls(), unexpected); connect.CodeOf(err) != connect.CodePermissionDenied {
		t.Fatalf("a viewable desktop without host control permission cannot start interactive mode: %v", err)
	}

	result := make(chan error, 1)
	request := func() *localv1.SigningRequest {
		t.Helper()
		go func() { result <- d.ViewScreen(ctx, ownerID, enabled, nil, unexpected) }()
		select {
		case pending := <-signer:
			var body identityv1.AdminCommand
			if err := proto.Unmarshal(pending.Body, &body); err != nil || body.GetOpenScreen() == nil ||
				body.GetOwnerId() != ownerID || body.GetTargetMachineId() != enabled {
				t.Fatalf("the mobile viewer must request the exact OpenScreen signature: %v %v", &body, err)
			}
			return pending
		case <-ctx.Done():
			t.Fatal("a supported viewer must request physical presence")
			return nil
		}
	}
	denied := request()
	if err := d.hub.complete(&localv1.CompleteSigningRequestRequest{RequestId: denied.RequestId, Rejected: true}); err != nil {
		t.Fatal(err)
	}
	if err := <-result; err == nil {
		t.Fatal("signer denial must end the request")
	}

	pending := request()
	sig, err := root.SignMessage(pending.Message)
	if err != nil {
		t.Fatal(err)
	}
	o.mu.Lock()
	o.signedOut = true
	o.mu.Unlock()
	if err := d.hub.complete(&localv1.CompleteSigningRequestRequest{RequestId: pending.RequestId, Signature: sig}); err != nil {
		t.Fatal(err)
	}
	if err := <-result; connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("a signed request for a workspace that signed out must not open: %v", err)
	}
}
