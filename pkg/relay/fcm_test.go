package relay

import (
	"context"
	"crypto/ecdh"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"connectrpc.com/connect"
	"golang.org/x/oauth2"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	relayv1 "github.com/hermeshai/hermesh/gen/go/hermesh/relay/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/relay/v1/relayv1connect"
	sessionv1 "github.com/hermeshai/hermesh/gen/go/hermesh/session/v1"
	"github.com/hermeshai/hermesh/pkg/identity"
	"github.com/hermeshai/hermesh/pkg/transport"
)

type testPushChannel chan Push

func (c testPushChannel) Push(ctx context.Context, p Push) error {
	select {
	case c <- p:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

func TestAndroidFCMRejectionDoesNotRevealToken(t *testing.T) {
	var calls atomic.Int32
	const fixtureToken = "test-only-registration-value"
	endpoint := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		calls.Add(1)
		http.Error(w, "FCM rejected "+fixtureToken, http.StatusUnauthorized)
	}))
	defer endpoint.Close()
	fcm, err := NewFCM("test-project", oauth2.StaticTokenSource(&oauth2.Token{AccessToken: "test-oauth"}))
	if err != nil {
		t.Fatal(err)
	}
	fcm.endpoint = endpoint.URL
	err = fcm.Push(t.Context(), Push{Token: fixtureToken, Data: map[string]string{"n": "fixture"}})
	if err == nil || err.Error() != "FCM returned HTTP 401" {
		t.Fatal("FCM error must report status without provider body")
	}
	err = fcm.Push(t.Context(), Push{Token: fixtureToken, Data: map[string]string{"n": strings.Repeat("a", 4096)}})
	if err == nil || calls.Load() != 1 {
		t.Fatal("oversized data reached FCM")
	}
}

func TestAndroidFCMRelayRoutesSealedNotices(t *testing.T) {
	const firebaseProject = "test-only-project"
	const fixtureAuth = "test-only-oauth-value"
	const androidToken = "android-fixture-registration"
	const appleToken = "abcd1234"
	const clearText = "Private notification question"
	fcmRequests := make(chan []byte, 2)
	firebase := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost || r.URL.Path != "/v1/projects/"+firebaseProject+"/messages:send" ||
			r.Header.Get("Authorization") != "Bearer "+fixtureAuth || r.Header.Get("Content-Type") != "application/json" {
			t.Error("wrong request metadata for FCM HTTP v1")
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		body, err := io.ReadAll(io.LimitReader(r.Body, 8192))
		if err != nil {
			t.Error(err)
		}
		select {
		case fcmRequests <- body:
		default:
			t.Error("extra FCM delivery")
		}
		w.Write([]byte(`{"name":"projects/test-only-project/messages/test"}`))
	}))
	defer firebase.Close()
	fcm, err := NewFCM(firebaseProject, oauth2.StaticTokenSource(&oauth2.Token{AccessToken: fixtureAuth}))
	if err != nil {
		t.Fatal(err)
	}
	fcm.endpoint = strings.Replace(fcm.endpoint, "https://fcm.googleapis.com", firebase.URL, 1)
	apns := make(testPushChannel, 2)
	s, err := New(Config{DataDir: t.TempDir(), Logger: slog.New(slog.DiscardHandler), Pusher: apns, FCMPusher: fcm})
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	server := httptest.NewServer(s.Handler())
	defer server.Close()
	ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
	defer cancel()

	newKey := func() identity.Signer {
		t.Helper()
		key, e := identity.GenerateKey()
		if e != nil {
			t.Fatal(e)
		}
		return key
	}
	spki := func(k identity.Signer) []byte { return identity.MarshalPublicKey(k.Public()) }
	sign := func(body proto.Message, key identity.Signer) *identityv1.Signed {
		t.Helper()
		signed, e := identity.Sign(body, key)
		if e != nil {
			t.Fatal(e)
		}
		return signed
	}
	root := newKey()
	ownerID := identity.OwnerID(spki(root))
	chain := &identityv1.RootChain{Certs: []*identityv1.Signed{sign(&identityv1.RootCert{
		OwnerId: ownerID, Version: 1, RootKeys: []*identityv1.RootKey{{PublicKey: spki(root), Label: "Fixture owner"}},
		IssuedAt: timestamppb.Now(),
	}, root)}}
	dial := func(key identity.Signer, role relayv1.Role, credentials *identityv1.Credentials) *transport.H2Client {
		t.Helper()
		d := transport.Dialer{RelayURL: server.URL, Role: role, Key: key, HTTPClient: server.Client(),
			Credentials: func() *identityv1.Credentials { return credentials }}
		conn, e := d.Dial(ctx)
		if e != nil {
			t.Fatal(e)
		}
		t.Cleanup(func() { _ = conn.Close() })
		h2, e := conn.Control()
		if e != nil {
			t.Fatal(e)
		}
		return h2
	}
	deviceCert := func(key identity.Signer) *identityv1.Signed {
		return sign(&identityv1.OwnerDeviceCert{OwnerId: ownerID, DevicePublicKey: spki(key),
			Label: "Fixture phone", IssuedAt: timestamppb.Now()}, root)
	}
	appleKey, androidKey := newKey(), newKey()
	appleCert := deviceCert(appleKey)
	claimCode, err := s.ClaimCode()
	if err != nil {
		t.Fatal(err)
	}
	pub := relayv1connect.NewRelayPublicServiceClient(server.Client(), server.URL)
	if _, err := pub.Claim(ctx, &relayv1.ClaimRequest{ClaimCode: claimCode, RootChain: chain, DeviceCert: appleCert}); err != nil {
		t.Fatal(err)
	}
	ownerClient := func(key identity.Signer, cert *identityv1.Signed) relayv1connect.OwnerControlServiceClient {
		return relayv1connect.NewOwnerControlServiceClient(dial(key, relayv1.Role_ROLE_OWNER,
			&identityv1.Credentials{RootChain: chain, Subject: &identityv1.Credentials_DeviceCert{DeviceCert: cert}}),
			"http://relay", transport.ClientNoCompression)
	}
	appleClient := ownerClient(appleKey, appleCert)
	androidClient := ownerClient(androidKey, deviceCert(androidKey))

	machineKey := newKey()
	machineSPKI := spki(machineKey)
	machineCert := sign(&identityv1.MachineCert{OwnerId: ownerID, MachineId: identity.MachineID(machineSPKI),
		MachinePublicKey: machineSPKI, IssuedAt: timestamppb.Now()}, root)
	pairing, err := pub.SubmitPairing(ctx, &relayv1.SubmitPairingRequest{Request: sign(&identityv1.PairingRequest{
		Kind: identityv1.PairingKind_PAIRING_KIND_MACHINE, OwnerId: ownerID, SubjectPublicKey: machineSPKI,
		Label: "Fixture machine", CreatedAt: timestamppb.Now(),
	}, machineKey)})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := appleClient.CompletePairing(ctx, &relayv1.CompletePairingRequest{
		Code: pairing.GetCode(), Credential: machineCert,
	}); err != nil {
		t.Fatal(err)
	}
	machine := relayv1connect.NewMachineControlServiceClient(dial(machineKey, relayv1.Role_ROLE_MACHINE,
		&identityv1.Credentials{RootChain: chain, Subject: &identityv1.Credentials_MachineCert{MachineCert: machineCert}}),
		"http://relay", transport.ClientNoCompression)

	newNoticeKey := func() *ecdh.PrivateKey {
		t.Helper()
		key, e := ecdh.X25519().GenerateKey(rand.Reader)
		if e != nil {
			t.Fatal(e)
		}
		return key
	}
	appleNotice, androidNotice := newNoticeKey(), newNoticeKey()
	register := func(client relayv1connect.OwnerControlServiceClient, key identity.Signer, nt *ecdh.PrivateKey,
		platform identityv1.PushPlatform, token, env string) error {
		req := sign(&identityv1.PushRegistration{
			OwnerId: ownerID, DevicePublicKey: spki(key), Platform: platform, Token: token, Environment: env,
			NoticePublicKey: nt.PublicKey().Bytes(), Kinds: []string{"question"}, IssuedAt: timestamppb.Now(),
		}, key)
		_, err := client.RegisterPush(ctx, &relayv1.RegisterPushRequest{Registration: req})
		return err
	}
	const apple = identityv1.PushPlatform_PUSH_PLATFORM_UNSPECIFIED
	const android = identityv1.PushPlatform_PUSH_PLATFORM_FCM
	if err := register(appleClient, appleKey, appleNotice, apple, appleToken, "development"); err != nil {
		t.Fatal(err)
	}
	if err := register(androidClient, androidKey, androidNotice, android, androidToken, "production"); connect.CodeOf(err) != connect.CodeInvalidArgument {
		t.Fatalf("FCM accepted an APNs environment: %v", err)
	}
	if err := register(androidClient, appleKey, androidNotice, android, androidToken, ""); connect.CodeOf(err) != connect.CodeInvalidArgument {
		t.Fatalf("Android could register for another device: %v", err)
	}
	if err := register(androidClient, androidKey, androidNotice, android, androidToken, ""); err != nil {
		t.Fatal(err)
	}

	notice := &sessionv1.Notice{Kind: "question", Text: clearText, SessionId: "private-session"}
	sealed := func(key identity.Signer, nt *ecdh.PrivateKey) *relayv1.SealedNotice {
		t.Helper()
		data, e := identity.SealNotice(nt.PublicKey().Bytes(), notice)
		if e != nil {
			t.Fatal(e)
		}
		return &relayv1.SealedNotice{DeviceKeyId: identity.KeyID(key.Public()), Sealed: data, Kind: notice.Kind, Thread: notice.SessionId}
	}
	report := func() {
		t.Helper()
		if _, e := machine.Notify(ctx, &relayv1.NotifyRequest{Notices: []*relayv1.SealedNotice{
			sealed(appleKey, appleNotice), sealed(androidKey, androidNotice),
		}}); e != nil {
			t.Fatal(e)
		}
	}
	open := func(key *ecdh.PrivateKey, encoded string) {
		t.Helper()
		data, e := base64.StdEncoding.DecodeString(encoded)
		if e != nil {
			t.Fatal(e)
		}
		var got sessionv1.Notice
		if err := identity.OpenNotice(key.Bytes(), data, &got); err != nil || !proto.Equal(&got, notice) {
			t.Fatal("notice did not decrypt to the fixture question")
		}
	}
	report()
	select {
	case raw := <-fcmRequests:
		var wire struct {
			Message struct {
				fcmMessage
				Notification json.RawMessage `json:"notification"`
			} `json:"message"`
		}
		if err := json.Unmarshal(raw, &wire); err != nil {
			t.Fatal(err)
		}
		m := wire.Message
		if strings.Contains(string(raw), clearText) || strings.Contains(string(raw), notice.SessionId) ||
			m.Notification != nil || m.Token != androidToken || m.Android.Priority != "HIGH" || m.Android.TTL != "3600s" ||
			m.Data["k"] != "question" || m.Data["t"] != threadID(notice.SessionId) {
			t.Fatal("FCM must receive only the scoped data-only notice and opaque grouping ID")
		}
		open(androidNotice, m.Data["n"])
	case <-ctx.Done():
		t.Fatal("Android delivery never reached the HTTP fixture")
	}
	select {
	case p := <-apns:
		var payload struct {
			APS     map[string]any    `json:"aps"`
			Hermesh map[string]string `json:"hermesh"`
		}
		if err := json.Unmarshal(p.Payload, &payload); err != nil {
			t.Fatal(err)
		}
		if p.Token != appleToken || p.Environment != "development" || p.Data != nil ||
			payload.APS["mutable-content"] != float64(1) || payload.APS["interruption-level"] != "time-sensitive" {
			t.Fatal("legacy iPhone registration did not retain the APNs envelope")
		}
		open(appleNotice, payload.Hermesh["n"])
	case <-ctx.Done():
		t.Fatal("the legacy APNs push never arrived")
	}
	if err := register(androidClient, androidKey, androidNotice, android, "", ""); err != nil {
		t.Fatal(err)
	}
	report()
	select {
	case <-apns:
	case <-ctx.Done():
		t.Fatal("unregistering Android also stopped APNs")
	}
	select {
	case <-fcmRequests:
		t.Fatal("Android received a push after unregistering")
	case <-time.After(150 * time.Millisecond):
	}
}
