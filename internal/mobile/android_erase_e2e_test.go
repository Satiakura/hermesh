package mobile

import (
	"bytes"
	"encoding/json"
	"log/slog"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	"github.com/hermeshai/hermesh/pkg/identity"
	"github.com/hermeshai/hermesh/pkg/relay"
)

func TestAndroidEraseRequiresScopedApprovalAndResumesAfterRestart(t *testing.T) {
	log := slog.New(slog.DiscardHandler)
	dir := t.TempDir()
	cleanupOwners := func(t *testing.T, want string) {
		t.Helper()
		entries, err := os.ReadDir(filepath.Join(dir, "erase-cleanup"))
		if want == "" && os.IsNotExist(err) {
			return
		}
		if err != nil || len(entries) != 1 || entries[0].Name() != want || !entries[0].Type().IsRegular() {
			t.Fatalf("unexpected Android workspace cleanup markers: %v, %v", entries, err)
		}
	}
	var approvals atomic.Int32
	var allow atomic.Bool
	orders := make(chan *identityv1.EraseOrder, 2)
	deleted := make(chan string, 1)
	keys := map[string]*identity.SoftwareKey{}
	open := func(t *testing.T) *Core {
		t.Helper()
		c, err := StartInProcess(dir, log)
		if err != nil {
			t.Fatal(err)
		}
		stream := c.OpenJSONStream("WatchSigningRequests", []byte(`{"cancel":true}`))
		exited := make(chan struct{})
		t.Cleanup(func() {
			c.CloseStream(stream)
			<-exited
			c.Pause()
			c.o.Close()
		})
		go func() {
			defer close(exited)
			for {
				data, eof, code, msg := c.NextStreamFrame(stream)
				if eof {
					return
				}
				if code != "" {
					t.Errorf("reset fixture signer: %s %s", code, msg)
					return
				}
				var r localv1.SigningRequest
				if err := protojson.Unmarshal(data, &r); err != nil {
					t.Error(err)
					return
				}
				if r.Cancel || r.Show {
					continue
				}
				reply := &localv1.CompleteSigningRequestRequest{RequestId: r.RequestId}
				switch {
				case r.CreateRootKey:
					key, err := identity.GenerateKey()
					if err != nil {
						t.Error(err)
						return
					}
					keys[identity.KeyID(key.Public())] = key
					reply.PublicKey = identity.MarshalPublicKey(key.Public())
				case r.DeleteRootKey:
					delete(keys, r.RootKeyId)
					deleted <- r.RootKeyId
				case bytes.Equal(r.Message, identity.SigningInput(r.Type, r.Body)) && keys[r.RootKeyId] != nil:
					if r.Type == identity.MessageType(&identityv1.EraseOrder{}) {
						var order identityv1.EraseOrder
						if err := proto.Unmarshal(r.Body, &order); err != nil {
							t.Error(err)
							return
						}
						orders <- &order
						approvals.Add(1)
						reply.Rejected = !allow.Load()
					}
					if !reply.Rejected {
						var err error
						reply.Signature, err = keys[r.RootKeyId].SignMessage(r.Message)
						if err != nil {
							t.Error(err)
							return
						}
					}
				default:
					t.Errorf("unexpected signing input %q", r.Type)
					reply.Rejected = true
				}
				if err := androidTestJSONCall(c, "CompleteSigningRequest", reply, &localv1.CompleteSigningRequestResponse{}); err != nil {
					t.Error(err)
					return
				}
			}
		}()
		return c
	}
	type fixture struct {
		relay *relay.Server
		url   string
		claim string
	}
	newRelay := func() fixture {
		t.Helper()
		rs, err := relay.New(relay.Config{DataDir: t.TempDir(), Logger: log})
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = rs.Close() })
		srv := httptest.NewServer(rs.Handler())
		t.Cleanup(srv.Close)
		claim, err := rs.ClaimCode()
		if err != nil {
			t.Fatal(err)
		}
		return fixture{rs, srv.URL, claim}
	}
	target, untouched := newRelay(), newRelay()
	var first, second localv1.GetStatusResponse
	var firstProfile, secondProfile, accepted string
	call := func(t *testing.T, c *Core, method string, request, response proto.Message) {
		t.Helper()
		if err := androidTestJSONCall(c, method, request, response); err != nil {
			t.Fatal(err)
		}
	}
	scoped := func(t *testing.T, c *Core, method, owner, device string, request map[string]string, want string) map[string]any {
		t.Helper()
		body, err := json.Marshal(map[string]any{"ownerId": owner, "deviceKeyId": device, "request": request})
		if err != nil {
			t.Fatal(err)
		}
		out, code, message := c.InvokeUnaryJSON(method, body, 25*time.Second)
		if code != want {
			t.Fatalf("%s: got %q (%s), want %q", method, code, message, want)
		}
		if want != "" {
			return nil
		}
		var decoded map[string]any
		if err := json.Unmarshal(out, &decoded); err != nil {
			t.Fatal(err)
		}
		return decoded
	}

	if !t.Run("PreviewAuthorizeAndAcknowledge", func(t *testing.T) {
		c := open(t)
		call(t, c, "Setup", &localv1.SetupRequest{RelayUrl: target.url, ClaimCode: target.claim, RootLabel: "Temp reset device"}, &localv1.SetupResponse{})
		call(t, c, "GetStatus", &localv1.GetStatusRequest{}, &first)
		var profiles localv1.ListProfilesResponse
		call(t, c, "ListProfiles", &localv1.ListProfilesRequest{}, &profiles)
		firstProfile = profiles.Profiles[0].Id
		var added localv1.AddProfileResponse
		call(t, c, "AddProfile", &localv1.AddProfileRequest{}, &added)
		secondProfile = added.Id
		call(t, c, "Setup", &localv1.SetupRequest{RelayUrl: untouched.url, ClaimCode: untouched.claim, RootLabel: "Keep this account"}, &localv1.SetupResponse{})
		call(t, c, "GetStatus", &localv1.GetStatusRequest{}, &second)
		scoped(t, c, "EraseStatusScoped", first.OwnerId, first.DeviceKeyId, map[string]string{}, "failed_precondition")
		call(t, c, "SwitchProfile", &localv1.SwitchProfileRequest{Id: firstProfile}, &localv1.SwitchProfileResponse{})
		preview := scoped(t, c, "EraseStatusScoped", first.OwnerId, first.DeviceKeyId, map[string]string{}, "")
		confirmation, _ := preview["confirmationText"].(string)
		items, _ := preview["items"].([]any)
		if confirmation != strings.TrimPrefix(target.url, "http://") || preview["eraseId"] != nil || len(items) != 1 {
			t.Fatalf("unexpected read-only reset preview: %v", preview)
		}
		for _, method := range []string{"EraseEverything", "FinishErase", localServicePrefix + "%45raseEverything"} {
			if _, code, message := c.InvokeUnaryJSON(method, nil, time.Second); code != "permission_denied" {
				t.Fatalf("plain Android reset route %s: %q %q", method, code, message)
			}
		}
		stream := c.OpenJSONStream("EraseEverything", nil)
		if _, _, code, message := c.NextStreamFrame(stream); code != "permission_denied" {
			t.Fatalf("Android stream bypassed the scoped route: %q %q", code, message)
		}
		scoped(t, c, "EraseEverythingScoped", first.OwnerId, second.DeviceKeyId, map[string]string{"confirmation": confirmation}, "failed_precondition")
		scoped(t, c, "EraseEverythingScoped", first.OwnerId, first.DeviceKeyId, map[string]string{"confirmation": "wrong"}, "invalid_argument")
		scoped(t, c, "FinishEraseScoped", first.OwnerId, first.DeviceKeyId, map[string]string{"eraseId": strings.Repeat("0", 32)}, "failed_precondition")
		if approvals.Load() != 0 {
			t.Fatal("preview or incorrect confirmation reached root signing")
		}
		scoped(t, c, "EraseEverythingScoped", first.OwnerId, first.DeviceKeyId, map[string]string{"confirmation": confirmation}, "permission_denied")
		<-orders
		if actual, err := target.relay.Store().OwnerID(); err != nil || actual != first.OwnerId {
			t.Fatalf("signer rejection should preserve the scoped relay: %q (%v)", actual, err)
		}
		cleanupOwners(t, "")
		allow.Store(true)
		result := scoped(t, c, "EraseEverythingScoped", first.OwnerId, first.DeviceKeyId, map[string]string{"confirmation": confirmation}, "")
		accepted, _ = result["eraseId"].(string)
		order := <-orders
		if len(accepted) != 32 || order.GetEraseId() != accepted || order.GetOwnerId() != first.OwnerId ||
			time.Since(order.GetIssuedAt().AsTime()) > time.Minute || approvals.Load() != 2 {
			t.Fatalf("the authorized reset signed the wrong order: %v", order)
		}
		progress := scoped(t, c, "EraseStatusScoped", first.OwnerId, first.DeviceKeyId, map[string]string{"eraseId": accepted}, "")
		if progress["eraseId"] != accepted || progress["confirmationText"] != nil {
			t.Fatalf("acknowledged reset did not enter progress: %v", progress)
		}
	}) {
		return
	}
	c := open(t)
	progress := scoped(t, c, "EraseStatusScoped", first.OwnerId, first.DeviceKeyId, map[string]string{}, "")
	if progress["eraseId"] != accepted || progress["confirmationText"] != nil {
		t.Fatalf("cold restart forgot the acknowledged reset: %v", progress)
	}
	scoped(t, c, "FinishEraseScoped", first.OwnerId, first.DeviceKeyId, map[string]string{"eraseId": strings.Repeat("f", 32)}, "failed_precondition")
	cleanupOwners(t, "")
	scoped(t, c, "FinishEraseScoped", first.OwnerId, first.DeviceKeyId, map[string]string{"eraseId": accepted}, "")
	cleanupOwners(t, first.OwnerId)
	select {
	case key := <-deleted:
		if key != first.DeviceKeyId {
			t.Fatalf("wrong root key deleted: %q", key)
		}
	default:
		t.Fatal("finishing did not delete the reset profile's root key")
	}
	var after localv1.GetStatusResponse
	call(t, c, "GetStatus", &localv1.GetStatusRequest{}, &after)
	if after.Initialized || after.GetErased().GetEraseId() != accepted {
		t.Fatalf("the reset profile did not return to first run: %v", &after)
	}
	call(t, c, "SwitchProfile", &localv1.SwitchProfileRequest{Id: secondProfile}, &localv1.SwitchProfileResponse{})
	after.Reset()
	call(t, c, "GetStatus", &localv1.GetStatusRequest{}, &after)
	if after.OwnerId != second.OwnerId || after.DeviceKeyId != second.DeviceKeyId || after.SignedOut {
		t.Fatalf("another trusted profile was changed: %v", &after)
	}
	if actual, err := target.relay.Store().OwnerID(); err != nil || actual != "" {
		t.Fatalf("the isolated target relay was not reset: %q (%v)", actual, err)
	}
	if actual, err := untouched.relay.Store().OwnerID(); err != nil || actual != second.OwnerId {
		t.Fatalf("a different isolated relay was changed: %q (%v)", actual, err)
	}
}
