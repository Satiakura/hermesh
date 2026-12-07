package mobile

import (
	"log/slog"
	"net/http/httptest"
	"testing"
	"time"

	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"

	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	"github.com/hermeshai/hermesh/internal/owner"
	"github.com/hermeshai/hermesh/pkg/identity"
	"github.com/hermeshai/hermesh/pkg/relay"
)

func TestAndroidPairingAcrossRootUpdatesTLS(t *testing.T) {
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
	start := func() *Core {
		t.Helper()
		dev, err := owner.Open(owner.Config{DataDir: t.TempDir(), Logger: log,
			NoLocalMachine: true, HTTPClient: server.Client()})
		if err != nil {
			t.Fatal(err)
		}
		c := &Core{o: dev, handler: dev.LocalHandler(), log: log, streams: map[int64]*ffiStream{}}
		c.Resume()
		t.Cleanup(dev.Close)
		t.Cleanup(c.Pause)
		startAndroidTestSigner(t, c)
		return c
	}
	call := func(c *Core, method string, req, res proto.Message) {
		t.Helper()
		if err := androidTestJSONCall(c, method, req, res); err != nil {
			t.Fatal(err)
		}
	}
	expectCode := func(c *Core, method string, req proto.Message, want string) {
		t.Helper()
		body, err := protojson.Marshal(req)
		if err != nil {
			t.Fatal(err)
		}
		if _, code, msg := c.InvokeUnaryJSON(method, body, 20*time.Second); code != want {
			t.Fatalf("%s returned %s %q; want %s", method, code, msg, want)
		}
	}
	host, second, phoneA, phoneB := start(), start(), start(), start()
	const hostLabel, secondLabel = "Original device", "Second approver"
	var setup localv1.SetupResponse
	call(host, "Setup", &localv1.SetupRequest{RelayUrl: server.URL, ClaimCode: claim, RootLabel: hostLabel}, &setup)
	request := func(c *Core, label string, key []byte) *localv1.RequestJoinResponse {
		t.Helper()
		r := new(localv1.RequestJoinResponse)
		call(c, "RequestJoin", &localv1.RequestJoinRequest{RelayUrl: server.URL, OwnerId: setup.OwnerId,
			RootLabel: label, RootPlatform: "android", InviteKey: key}, r)
		return r
	}
	approve := func(approver *Core, code string) string {
		t.Helper()
		var approved localv1.ApproveDevicePairingResponse
		call(approver, "ApproveDevicePairing", &localv1.ApproveDevicePairingRequest{Code: code}, &approved)
		return approved.MatchCode
	}
	wait := func(c *Core, code string) *localv1.WaitJoinResponse {
		t.Helper()
		r := new(localv1.WaitJoinResponse)
		call(c, "WaitJoin", &localv1.WaitJoinRequest{Code: code}, r)
		return r
	}
	confirm := func(c *Core, code, digits string) {
		t.Helper()
		call(c, "ConfirmJoin", &localv1.ConfirmJoinRequest{Code: code, Accept: true, MatchCode: digits},
			&localv1.ConfirmJoinResponse{})
	}

	expectCode(phoneA, "RequestJoin", &localv1.RequestJoinRequest{RelayUrl: server.URL,
		OwnerId: identity.OwnerID([]byte("unknown account")), RootLabel: "Phone A"}, "invalid_argument")
	var invitation localv1.CreateJoinInviteResponse
	call(host, "CreateJoinInvite", &localv1.CreateJoinInviteRequest{}, &invitation)
	invite, err := owner.ParseInviteLink(invitation.Link)
	if err != nil {
		t.Fatal(err)
	}
	invited := request(second, secondLabel, invite.Key)
	approve(host, invited.Code)
	if result := wait(second, invited.Code); !result.Done || result.MatchRequired {
		t.Fatalf("a verified invite unexpectedly requires digits: %v", result)
	}
	confirm(second, invited.Code, "")

	spent := request(phoneB, "Phone B", invite.Key)
	var detail *localv1.PairingDetails
	for until := time.Now().Add(5 * time.Second); detail == nil && time.Now().Before(until); {
		var list localv1.ListPairingRequestsResponse
		call(host, "ListPairingRequests", &localv1.ListPairingRequestsRequest{}, &list)
		for _, row := range list.Pairings {
			if row.Code == spent.Code {
				detail = row
				break
			}
		}
		if detail == nil {
			time.Sleep(50 * time.Millisecond)
		}
	}
	if d := detail; !d.GetInvited() || d.GetConfirmed() ||
		d.GetVerificationCode() == "" || d.GetVerificationCode() != spent.GetVerificationCode() {
		t.Fatalf("a spent invitation did not fall back to matching verification codes: %v", d)
	}
	call(phoneB, "ConfirmJoin", &localv1.ConfirmJoinRequest{Code: spent.Code}, &localv1.ConfirmJoinResponse{})

	a, b := request(phoneA, "Phone A", nil), request(phoneB, "Phone B", nil)
	aDigits, bDigits := approve(host, a.Code), approve(second, b.Code)
	for _, tc := range []struct {
		phone              *Core
		code, digits, name string
	}{{phoneA, a.Code, aDigits, hostLabel}, {phoneB, b.Code, bDigits, secondLabel}} {
		if result := wait(tc.phone, tc.code); !result.Done || !result.MatchRequired || result.ApprovedBy != tc.name {
			t.Fatalf("join must report its own approval even after a later admission: want %q, got %v", tc.name, result)
		}
		confirm(tc.phone, tc.code, tc.digits)
	}
	// Leave the verified root chain intact, but recreate A's pending row as
	// if the original CompletePairing had been interrupted after publication.
	store := rs.Store()
	pending, err := store.GetPairing(a.Code)
	if err != nil || pending == nil || pending.Result == nil {
		t.Fatalf("the initial approval was not completed: %v", err)
	}
	if err := store.PurgePairings(time.Now().Add(2 * time.Hour)); err != nil {
		t.Fatal(err)
	}
	pending.Result, pending.ExpiresAt = nil, time.Now().Add(time.Minute)
	if err := store.PutPairing(pending); err != nil {
		t.Fatal(err)
	}
	if repeat := approve(host, a.Code); repeat != aDigits {
		t.Fatalf("repeating approval after another admission changed its digits: %q -> %q", aDigits, repeat)
	}
}
