package mobile

import (
	"bytes"
	"context"
	"errors"
	"log/slog"
	"net/http/httptest"
	"path/filepath"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"

	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	relayv1 "github.com/hermeshai/hermesh/gen/go/hermesh/relay/v1"
	"github.com/hermeshai/hermesh/internal/owner"
	"github.com/hermeshai/hermesh/pkg/identity"
	"github.com/hermeshai/hermesh/pkg/relay"
)

func TestAndroidColdHostedProfileResume(t *testing.T) {
	log := slog.New(slog.DiscardHandler)
	store, err := relay.OpenStore(filepath.Join(t.TempDir(), "hosted.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = store.Close() })
	const console = "https://console.example.test/overview"
	center, err := relay.New(relay.Config{
		Backend: store, Hosted: true, ConsoleURL: console, Logger: log,
		Claim: func(_ context.Context, req *relayv1.ClaimRequest) error {
			if req.ClaimCode != "fixture-claim" || req.ClaimVerifier != "fixture-verifier" {
				return errors.New("claim and browser verifier are required")
			}
			if req.Resume {
				return nil
			}
			return store.SaveClaim(identity.ChainOwner(req.RootChain), req.RootChain, req.DeviceCert)
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = center.Close() })
	server := httptest.NewTLSServer(center.Handler())
	t.Cleanup(server.Close)
	phoneDir := t.TempDir()
	start := func(t *testing.T) *Core {
		t.Helper()
		dev, err := owner.Open(owner.Config{DataDir: phoneDir, Logger: log,
			NoLocalMachine: true, HTTPClient: server.Client()})
		if err != nil {
			t.Fatal(err)
		}
		c := &Core{o: dev, handler: dev.LocalHandler(), log: log, streams: map[int64]*ffiStream{}}
		c.Resume()
		t.Cleanup(dev.Close)
		t.Cleanup(c.Pause)
		return c
	}
	call := func(t *testing.T, phone *Core, method string, req, res proto.Message) {
		t.Helper()
		if err := androidTestJSONCall(phone, method, req, res); err != nil {
			t.Fatal(err)
		}
	}
	status := func(t *testing.T, phone *Core) *localv1.GetStatusResponse {
		t.Helper()
		current := new(localv1.GetStatusResponse)
		call(t, phone, "GetStatus", &localv1.GetStatusRequest{}, current)
		return current
	}
	var paired *localv1.GetStatusResponse
	if !t.Run("PersistSignedOutProfile", func(t *testing.T) {
		phone := start(t)
		startProfileTestSigner(t, phone)
		call(t, phone, "Setup", &localv1.SetupRequest{
			RelayUrl: server.URL, ClaimCode: "fixture-claim", ClaimVerifier: "fixture-verifier", RootLabel: "Android",
		}, &localv1.SetupResponse{})
		paired = status(t, phone)
		call(t, phone, "SignOut", &localv1.SignOutRequest{}, &localv1.SignOutResponse{})
	}) {
		return
	}
	phone := start(t)
	if cold := status(t, phone); !cold.SignedOut || cold.Hosted || cold.OwnerId != paired.OwnerId {
		t.Fatalf("expected cold signed-out profile with unknown hosting: %v", cold)
	}
	if _, code, msg := phone.InvokeUnaryJSON("SignIn", []byte("{}"), 10*time.Second); code != "invalid_argument" {
		t.Fatalf("empty sign-in must ask for the browser: %s %s", code, msg)
	}
	if hosted := status(t, phone); !hosted.SignedOut || !hosted.Hosted || hosted.ConsoleUrl != console ||
		hosted.OwnerId != paired.OwnerId || hosted.DeviceKeyId != paired.DeviceKeyId {
		t.Fatalf("cold probe must expose the hosted center for the same signed-out device: %v", hosted)
	}
	call(t, phone, "SignIn", &localv1.SignInRequest{
		ClaimCode: "fixture-claim", ClaimVerifier: "fixture-verifier",
	}, &localv1.SignInResponse{})
	if restored := status(t, phone); restored.SignedOut || restored.Removed ||
		restored.OwnerId != paired.OwnerId || restored.DeviceKeyId != paired.DeviceKeyId {
		t.Fatalf("verified callback did not recover the existing pairing: %v", restored)
	}
}

// The two Android accounts claim distinct relays. Switching, signing out,
// and signing back in must keep the pairing and root key of each profile.
func TestAndroidProfilesKeepTheirOwnPairings(t *testing.T) {
	log := slog.New(slog.DiscardHandler)
	phone, err := StartInProcess(t.TempDir(), log)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(phone.o.Close)
	t.Cleanup(phone.Pause)
	startProfileTestSigner(t, phone)

	call := func(method string, req, res proto.Message) {
		t.Helper()
		if err := androidTestJSONCall(phone, method, req, res); err != nil {
			t.Fatal(err)
		}
	}
	status := func() *localv1.GetStatusResponse {
		t.Helper()
		response := new(localv1.GetStatusResponse)
		call("GetStatus", &localv1.GetStatusRequest{}, response)
		return response
	}
	profiles := func() []*localv1.Profile {
		t.Helper()
		response := new(localv1.ListProfilesResponse)
		call("ListProfiles", &localv1.ListProfilesRequest{}, response)
		return response.Profiles
	}
	setUp := func(account string) *localv1.GetStatusResponse {
		t.Helper()
		server, err := relay.New(relay.Config{DataDir: t.TempDir(), Logger: log})
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = server.Close() })
		httpServer := httptest.NewServer(server.Handler())
		t.Cleanup(httpServer.Close)
		claim, err := server.ClaimCode()
		if err != nil {
			t.Fatal(err)
		}
		call("Setup", &localv1.SetupRequest{
			RelayUrl: httpServer.URL, ClaimCode: claim, Account: account,
			RootLabel: "Android", RootPlatform: "android",
		}, &localv1.SetupResponse{})
		return status()
	}
	switchTo := func(id string) {
		t.Helper()
		call("SwitchProfile", &localv1.SwitchProfileRequest{Id: id}, &localv1.SwitchProfileResponse{})
	}

	first := setUp("Work")
	rows := profiles()
	if len(rows) != 1 || !rows[0].Current || first.DeviceKeyId == "" {
		t.Fatalf("expected one initialized account: %v", rows)
	}
	firstID := rows[0].Id
	watch := phone.OpenJSONStream("Watch", nil)
	defer phone.CloseStream(watch)
	checkReset := func(want *localv1.GetStatusResponse, signedOut bool) {
		t.Helper()
		timer := time.AfterFunc(20*time.Second, func() { phone.CloseStream(watch) })
		defer timer.Stop()
		for {
			data, done, code, message := phone.NextStreamFrame(watch)
			if done || code != "" {
				t.Fatalf("waiting for Watch reset for %q: done=%t %s %s", want.OwnerId, done, code, message)
			}
			var frame localv1.WatchResponse
			if err := protojson.Unmarshal(data, &frame); err != nil {
				t.Fatal(err)
			}
			if !frame.Reset_ {
				continue
			}
			got := frame.Status
			if got == nil || got.OwnerId != want.OwnerId || got.Initialized != want.Initialized ||
				got.DeviceKeyId != want.DeviceKeyId || got.RelayUrl != want.RelayUrl || got.SignedOut != signedOut {
				t.Fatalf("wrong owner or key in Watch reset: %v", &frame)
			}
			if signedOut || !want.Initialized {
				if len(frame.Devices)+len(frame.Machines)+len(frame.Projects)+len(frame.Sessions) != 0 {
					t.Fatalf("Watch reset contains data from an inactive workspace: %v", &frame)
				}
			} else if len(frame.Devices) != 1 || frame.Devices[0].KeyId != want.DeviceKeyId || !frame.Devices[0].ThisDevice {
				t.Fatalf("Watch reset exposes another workspace's device: %v", &frame)
			}
			return
		}
	}
	checkReset(first, false)
	call("SignOut", &localv1.SignOutRequest{}, &localv1.SignOutResponse{})
	checkReset(first, true)
	var added localv1.AddProfileResponse
	call("AddProfile", &localv1.AddProfileRequest{}, &added)
	if added.Id == "" || added.Id == firstID || status().Initialized {
		t.Fatalf("expected a new empty profile: id %q", added.Id)
	}
	rows = profiles()
	if len(rows) != 2 {
		t.Fatalf("one configured profile and the new active slot should be visible: %v", rows)
	}
	checkReset(&localv1.GetStatusResponse{}, false)
	second := setUp("Personal")
	if second.OwnerId == first.OwnerId || second.DeviceKeyId == first.DeviceKeyId {
		t.Fatal("accounts reused management identity")
	}
	checkReset(second, false)
	if _, code, _ := phone.InvokeUnaryJSON("SwitchProfile", []byte(`{"id":"missing"}`), time.Second); code != "not_found" {
		t.Fatalf("missing account should not switch, got %q", code)
	}
	if got := status(); second.OwnerId != got.OwnerId {
		t.Fatalf("invalid switch changed active identity: %v", got)
	}

	switchTo(firstID)
	if got := status(); !got.SignedOut || got.OwnerId != first.OwnerId || got.DeviceKeyId != first.DeviceKeyId {
		t.Fatalf("switching back lost the original active profile or its key: %v", got)
	}
	checkReset(first, true)
	call("SignIn", &localv1.SignInRequest{}, &localv1.SignInResponse{})
	if got := status(); got.SignedOut || got.Removed || got.DeviceKeyId != first.DeviceKeyId {
		t.Fatalf("sign-in did not recover the existing pairing: %v", got)
	}
	checkReset(first, false)
	switchTo(added.Id)
	if got := status(); got.SignedOut || got.OwnerId != second.OwnerId || got.DeviceKeyId != second.DeviceKeyId {
		t.Fatalf("the second account's pairing changed: %v", got)
	}
	checkReset(second, false)
}

func startProfileTestSigner(t *testing.T, phone *Core) {
	t.Helper()
	id := phone.OpenJSONStream("WatchSigningRequests", nil)
	done := make(chan struct{})
	t.Cleanup(func() {
		phone.CloseStream(id)
		<-done
	})
	go func() {
		defer close(done)
		keys := map[string]*identity.SoftwareKey{}
		for {
			payload, eof, code, message := phone.NextStreamFrame(id)
			if code != "" {
				t.Errorf("signer stream: %s: %s", code, message)
				return
			}
			if eof {
				return
			}
			var request localv1.SigningRequest
			if err := protojson.Unmarshal(payload, &request); err != nil {
				t.Error(err)
				return
			}
			reply := &localv1.CompleteSigningRequestRequest{RequestId: request.RequestId}
			if request.CreateRootKey {
				key, err := identity.GenerateKey()
				if err != nil {
					t.Error(err)
					return
				}
				keys[identity.KeyID(key.Public())] = key
				reply.PublicKey = identity.MarshalPublicKey(key.Public())
			} else if key := keys[request.RootKeyId]; key != nil &&
				bytes.Equal(request.Message, identity.SigningInput(request.Type, request.Body)) {
				var err error
				reply.Signature, err = key.SignMessage(request.Message)
				if err != nil {
					t.Error(err)
					return
				}
			} else {
				t.Errorf("unexpected signing request: %s", request.Type)
				reply.Rejected = true
			}
			if err := androidTestJSONCall(phone, "CompleteSigningRequest", reply, &localv1.CompleteSigningRequestResponse{}); err != nil {
				t.Error(err)
				return
			}
		}
	}()
}
