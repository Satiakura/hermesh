package mobile

import (
	"bytes"
	"fmt"
	"log/slog"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	"github.com/hermeshai/hermesh/internal/owner"
	"github.com/hermeshai/hermesh/pkg/identity"
	"github.com/hermeshai/hermesh/pkg/relay"
)

// Exercise Android's in-process JSON API against a real relay. Software keys
// stand in for Android Keystore; the device test covers the Java and JNI layers.
func TestAndroidInvitationViaRelay(t *testing.T) {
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

	start := func(approve func(*localv1.SigningRequest) bool) *Core {
		c, err := StartInProcess(t.TempDir(), log)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(c.o.Close)
		t.Cleanup(c.Pause)
		startAndroidTestSignerWithApproval(t, c, approve)
		return c
	}
	var allowRemoval atomic.Bool
	var removalRequests atomic.Int32
	existing := start(nil)
	phone := start(func(request *localv1.SigningRequest) bool {
		var root identityv1.RootCert
		if request.Type != identity.MessageType(&root) {
			return true
		}
		if err := proto.Unmarshal(request.Body, &root); err != nil {
			t.Errorf("root certificate preview: %v", err)
			return false
		}
		if root.Version > 1 && len(root.RootKeys) == 1 {
			removalRequests.Add(1)
			return allowRemoval.Load()
		}
		return true
	})
	call := func(c *Core, method string, req, res proto.Message) {
		t.Helper()
		if err := androidTestJSONCall(c, method, req, res); err != nil {
			t.Fatal(err)
		}
	}

	var setup localv1.SetupResponse
	call(existing, "Setup", &localv1.SetupRequest{
		RelayUrl: server.URL, ClaimCode: claim, RootLabel: "Existing device", RootPlatform: "linux",
	}, &setup)
	join := func(approver, joining *Core, label, platform string) string {
		t.Helper()
		var response localv1.CreateJoinInviteResponse
		call(approver, "CreateJoinInvite", &localv1.CreateJoinInviteRequest{}, &response)
		invite, err := owner.ParseInviteLink(response.Link)
		if err != nil {
			t.Fatal(err)
		}
		var request localv1.RequestJoinResponse
		call(joining, "RequestJoin", &localv1.RequestJoinRequest{
			RelayUrl: invite.RelayURL, OwnerId: invite.OwnerID, InviteKey: invite.Key,
			RootLabel: label, RootPlatform: platform,
		}, &request)
		if request.Code == "" {
			t.Fatal("no pairing request code")
		}
		var approval localv1.ApproveDevicePairingResponse
		call(approver, "ApproveDevicePairing", &localv1.ApproveDevicePairingRequest{
			Code: request.Code,
		}, &approval)
		var waiting localv1.WaitJoinResponse
		call(joining, "WaitJoin", &localv1.WaitJoinRequest{Code: request.Code}, &waiting)
		if !waiting.Done || waiting.MatchRequired {
			t.Fatalf("invited device should join without digit entry: %v", &waiting)
		}
		var joined localv1.ConfirmJoinResponse
		call(joining, "ConfirmJoin", &localv1.ConfirmJoinRequest{Code: request.Code, Accept: true}, &joined)
		if joined.OwnerId != setup.OwnerId {
			t.Fatalf("joined owner %q, want %q", joined.OwnerId, setup.OwnerId)
		}
		return approval.KeyId
	}
	androidID := join(existing, phone, "Test Android", "android")
	readStatus := func(c *Core) *localv1.GetStatusResponse {
		t.Helper()
		var status localv1.GetStatusResponse
		call(c, "GetStatus", &localv1.GetStatusRequest{}, &status)
		return &status
	}
	assertDevices := func(otherIDs ...string) {
		t.Helper()
		status := readStatus(phone)
		if !status.Initialized || status.Removed || status.LocalMachineEnabled ||
			status.DeviceKeyId != androidID || status.OwnerId != setup.OwnerId {
			t.Fatalf("unexpected Android owner status: %v", status)
		}
		var reply localv1.ListDevicesResponse
		call(phone, "ListDevices", &localv1.ListDevicesRequest{}, &reply)
		var expect = map[string]bool{androidID: true}
		for _, key := range otherIDs {
			expect[key] = true
		}
		for _, device := range reply.Devices {
			if !expect[device.KeyId] {
				t.Fatalf("unexpected device remains trusted: %v", device)
			}
			delete(expect, device.KeyId)
			if device.KeyId == androidID &&
				(!device.ThisDevice || device.Label != "Test Android" || device.Platform != "android") {
				t.Fatalf("the phone did not appear as this device: %v", device)
			}
		}
		if len(expect) != 0 {
			t.Fatalf("expected devices are missing: %v", expect)
		}
	}
	existingID := readStatus(existing).DeviceKeyId
	if existingID == "" || existingID == androidID {
		t.Fatalf("expected two distinct trusted device identities")
	}
	assertDevices(existingID)

	self, err := protojson.Marshal(&localv1.RemoveDeviceRequest{KeyId: androidID})
	if err != nil {
		t.Fatal(err)
	}
	if _, code, _ := phone.InvokeUnaryJSON("RemoveDevice", self, time.Second); code != "invalid_argument" {
		t.Fatalf("the device may not remove itself: got %q", code)
	}
	remove := &localv1.RemoveDeviceRequest{KeyId: existingID}
	var removed localv1.RemoveDeviceResponse
	if err := androidTestJSONCall(phone, "RemoveDevice", remove, &removed); err == nil || removalRequests.Load() != 1 {
		t.Fatalf("removal must fail when the signer declines: err=%v, requests=%d", err, removalRequests.Load())
	}
	assertDevices(existingID)
	allowRemoval.Store(true)
	call(phone, "RemoveDevice", remove, &removed)
	if removalRequests.Load() != 2 {
		t.Fatalf("approved removal must sign a new root certificate: got %d requests", removalRequests.Load())
	}
	assertDevices()

	existing.Reconnect()
	deadline := time.Now().Add(15 * time.Second)
	for !readStatus(existing).Removed {
		if time.Now().After(deadline) {
			t.Fatal("the old device still appears trusted after reconnect")
		}
		time.Sleep(50 * time.Millisecond)
	}
	// The previous identity remains revoked. A freshly provisioned device must
	// be approved again, which also verifies the phone is still a trusted signer.
	replacement := start(nil)
	if readStatus(replacement).Initialized {
		t.Fatal("fresh provisioning must not inherit old device trust")
	}
	replacementID := join(phone, replacement, "Replacement device", "linux")
	if replacementID == existingID || replacementID == androidID {
		t.Fatalf("replacement did not receive its own identity: %q", replacementID)
	}
	assertDevices(replacementID)
}

func startAndroidTestSigner(t *testing.T, c *Core) {
	t.Helper()
	startAndroidTestSignerWithApproval(t, c, nil)
}

func startAndroidTestSignerWithApproval(t *testing.T, c *Core, approve func(*localv1.SigningRequest) bool) {
	t.Helper()
	key, err := identity.GenerateKey()
	if err != nil {
		t.Fatal(err)
	}
	id := c.OpenJSONStream("WatchSigningRequests", []byte(`{"cancel":true}`))
	closed := make(chan struct{})
	t.Cleanup(func() {
		c.CloseStream(id)
		<-closed
	})
	go func() {
		defer close(closed)
		for {
			data, done, code, msg := c.NextStreamFrame(id)
			if code != "" {
				t.Errorf("signer stream: %s: %s", code, msg)
				return
			}
			if done {
				return
			}
			var request localv1.SigningRequest
			if err := protojson.Unmarshal(data, &request); err != nil {
				t.Error(err)
				return
			}
			if request.Cancel || request.DeleteRootKey || request.Show {
				continue
			}
			res := &localv1.CompleteSigningRequestRequest{RequestId: request.RequestId}
			if request.CreateRootKey {
				res.PublicKey = identity.MarshalPublicKey(key.Public())
			} else if bytes.Equal(request.Message, identity.SigningInput(request.Type, request.Body)) {
				if approve != nil && !approve(&request) {
					res.Rejected = true
				} else {
					var err error
					res.Signature, err = key.SignMessage(request.Message)
					if err != nil {
						t.Error(err)
						return
					}
				}
			} else {
				t.Errorf("signing body does not match request %q", request.Type)
				res.Rejected = true
			}
			if err := androidTestJSONCall(c, "CompleteSigningRequest", res,
				&localv1.CompleteSigningRequestResponse{}); err != nil {
				t.Error(err)
				return
			}
		}
	}()
}

func androidTestJSONCall(c *Core, method string, request, response proto.Message) error {
	body, err := protojson.Marshal(request)
	if err != nil {
		return err
	}
	res, code, msg := c.InvokeUnaryJSON(method, body, 20*time.Second)
	if code != "" {
		return fmt.Errorf("%s: %s: %s", method, code, msg)
	}
	return protojson.Unmarshal(res, response)
}
