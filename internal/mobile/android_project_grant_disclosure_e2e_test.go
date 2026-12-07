package mobile

import (
	"context"
	"encoding/json"
	"log/slog"
	"net/http/httptest"
	"slices"
	"strings"
	"testing"
	"time"

	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"

	identityv1 "github.com/hermeshai/hermesh/gen/go/hermesh/identity/v1"
	localv1 "github.com/hermeshai/hermesh/gen/go/hermesh/local/v1"
	relayv1 "github.com/hermeshai/hermesh/gen/go/hermesh/relay/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/relay/v1/relayv1connect"
	"github.com/hermeshai/hermesh/internal/owner"
	"github.com/hermeshai/hermesh/pkg/identity"
	"github.com/hermeshai/hermesh/pkg/relay"
)

const projectGrantDisclosureAlias = "AndroidProjectGrantDisclosure"

func TestAndroidProjectGrantDisclosureViaSignedRelay(t *testing.T) {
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
	dev, err := owner.Open(owner.Config{DataDir: t.TempDir(), Logger: log, NoLocalMachine: true, HTTPClient: server.Client()})
	if err != nil {
		t.Fatal(err)
	}
	core := &Core{o: dev, handler: dev.LocalHandler(), log: log, streams: map[int64]*ffiStream{}}
	core.Resume()
	t.Cleanup(dev.Close)
	t.Cleanup(core.Pause)
	startAndroidTestSigner(t, core)
	call := func(method string, request, response proto.Message) {
		t.Helper()
		if err := androidTestJSONCall(core, method, request, response); err != nil {
			t.Fatal(err)
		}
	}
	var setup localv1.SetupResponse
	call("Setup", &localv1.SetupRequest{RelayUrl: server.URL, ClaimCode: claim,
		RootLabel: "Android Add Project test", RootPlatform: "android"}, &setup)
	var status localv1.GetStatusResponse
	call("GetStatus", &localv1.GetStatusRequest{}, &status)
	host := androidGrantScopeHost(t, ctx, core, server.URL, setup.GetOwnerId(), server.Client(), log)
	machine := host.MachineID()
	otherMachine := "m_bbbbbbbbbbbbbbbbbbbbbbbb"
	public := relayv1connect.NewRelayPublicServiceClient(server.Client(), server.URL)
	spec := func(label string, machines, projects []string) *localv1.GrantSpec {
		return &localv1.GrantSpec{Label: label, MachineIds: machines, ProjectIds: projects, Agents: []string{"scripted"},
			TtlDays: 7, MaxConcurrentSessions: 1, MaxRuntimeMode: identityv1.RuntimeMode_RUNTIME_MODE_SUPERVISED}
	}
	grant := func(spec *localv1.GrantSpec) string {
		t.Helper()
		key, err := identity.GenerateKey()
		if err != nil {
			t.Fatal(err)
		}
		signed, err := identity.Sign(&identityv1.PairingRequest{Kind: identityv1.PairingKind_PAIRING_KIND_CLIENT,
			OwnerId: setup.GetOwnerId(), Label: spec.GetLabel(), SubjectPublicKey: identity.MarshalPublicKey(key.Public()),
			CreatedAt: timestamppb.Now()}, key)
		if err != nil {
			t.Fatal(err)
		}
		request, err := public.SubmitPairing(ctx, &relayv1.SubmitPairingRequest{Request: signed})
		if err != nil {
			t.Fatal(err)
		}
		var approved localv1.ApproveClientPairingResponse
		call("ApproveClientPairing", &localv1.ApproveClientPairingRequest{Code: request.GetCode(), Spec: spec}, &approved)
		if approved.GetGrantId() == "" {
			t.Fatal("relay did not store a signed fixture grant")
		}
		return approved.GetGrantId()
	}
	const project = "next-docs.v2"
	wildcard := grant(spec("All files", []string{machine}, []string{"*"}))
	grant(spec("Named scope", []string{"*"}, []string{project}))
	grant(spec("Wrong project", []string{machine}, []string{"next-docs"}))
	grant(spec("Wrong machine", []string{otherMachine}, []string{"*"}))
	query := func(device, target, project, wantCode string) owner.AndroidProjectGrantDisclosure {
		t.Helper()
		body, err := json.Marshal(map[string]string{"owner": setup.GetOwnerId(), "device": device, "machine": target, "project": project})
		if err != nil {
			t.Fatal(err)
		}
		out, code, msg := core.InvokeUnaryJSON(projectGrantDisclosureAlias, body, 5*time.Second)
		if code != wantCode {
			t.Fatalf("disclosure returned %q (%s), want %q", code, msg, wantCode)
		}
		var result owner.AndroidProjectGrantDisclosure
		if code == "" {
			if err := json.Unmarshal(out, &result); err != nil || result.AllProjects == nil || result.NamedProject == nil {
				t.Fatalf("expected both typed label arrays: %v", err)
			}
			var fields map[string]json.RawMessage
			if json.Unmarshal(out, &fields) != nil || len(fields) != 2 {
				t.Fatal("the result must not disclose raw grants or any unrelated metadata")
			}
		} else if out != nil {
			t.Fatal("a failed verification disclosed grant data")
		}
		return result
	}
	device := status.GetDeviceKeyId()
	results := query(device, machine, project, "")
	if !slices.Equal(results.AllProjects, []string{"All files"}) || !slices.Equal(results.NamedProject, []string{"Named scope"}) {
		t.Fatalf("only signed active grants that reach the exact project may appear: %v", results)
	}
	query(identity.Fingerprint([]byte("wrong fixture device")), machine, project, "failed_precondition")
	query(device, otherMachine, project, "failed_precondition")
	call("UpdateClient", &localv1.UpdateClientRequest{GrantId: wildcard,
		Spec: spec("Now narrowed", []string{machine}, []string{"different-project"})}, &localv1.UpdateClientResponse{})
	results = query(device, machine, project, "")
	if len(results.AllProjects) != 0 || !slices.Equal(results.NamedProject, []string{"Named scope"}) {
		t.Fatalf("the earlier wildcard grant survived its signed replacement: %v", results)
	}
	// The distinct, signed prospective project label continues to prove the read is scoped.
	results = query(device, machine, "different-project", "")
	if len(results.AllProjects) != 0 || !slices.Equal(results.NamedProject, []string{"Now narrowed"}) {
		t.Fatalf("fresh listing did not reflect the exact newest grant scope: %v", results)
	}
	call("RevokeClient", &localv1.RevokeClientRequest{GrantId: wildcard}, &localv1.RevokeClientResponse{})
	results = query(device, machine, "different-project", "")
	if len(results.AllProjects) != 0 || len(results.NamedProject) != 0 {
		t.Fatalf("a revoked grant appeared in the fresh relay result: %v", results)
	}
	core.Pause()
	query(device, machine, project, "unavailable")
}

func TestAndroidProjectGrantDisclosureAcceptsOnlyExactRead(t *testing.T) {
	const valid = `{"owner":"o_aaaaaaaaaaaaaaaaaaaaaaaa","device":"` + repeatProjectGrantDevice +
		`","machine":"m_bbbbbbbbbbbbbbbbbbbbbbbb","project":"example-2.0" }`
	var paused Core
	for _, req := range []string{
		strings.Replace(valid, `"example-2.0"`, `"*"`, 1),
		strings.Replace(valid, `"example-2.0"`, `"../folder"`, 1),
		strings.Replace(valid, `"example-2.0"`, `"scratch"`, 1),
		strings.Replace(valid, `"project"`, `"path"`, 1),
		strings.Replace(valid, `"device"`, `"localDevice"`, 1),
		strings.Replace(valid, ` }`, `,"action":"approve"}`, 1),
		valid + `{}`,
	} {
		if out, code, _ := paused.InvokeUnaryJSON(projectGrantDisclosureAlias, []byte(req), 0); code != "invalid_argument" || out != nil {
			t.Fatalf("non-disclosure payload returned %q, wanted invalid_argument", code)
		}
	}
	if out, code, _ := paused.InvokeUnaryJSON(projectGrantDisclosureAlias, []byte(valid), 0); code != "unavailable" || out != nil {
		t.Fatalf("a paused workspace returned grant data: %q", code)
	}
}

const repeatProjectGrantDevice = "abcdefghijklmnopqrstuvwxyz234567abcdefghijklmnopqrst"
