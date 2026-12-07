package owner

import (
	"context"
	"encoding/json"
	"net"
	"net/http"
	"strings"
	"sync/atomic"
	"testing"
	"time"
	"unicode/utf8"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/her/v1/herv1connect"
	"github.com/hermeshai/hermesh/pkg/identity"
	"github.com/hermeshai/hermesh/pkg/transport"
)

const androidSkillCatalogFixture = `{"enabled":false,"skills":[
	{"name":"weekly","description":"Summarize the week","path":"/private/home/.her/skills/weekly/SKILL.md","scope":"user","state":"active","removable":true,"model_invocable":false,"source":{"kind":"upload","id":"PRIVATE SOURCE","sha256":"PRIVATE DIGEST"}},
	{"name":"diagrams","description":"Owner notes in /private/home","path":"D:\\workspace\\skills\\diagrams\\SKILL.md","scope":"system","state":"disabled"},
	{"name":"extra","description":"Alternative editor","path":"/private/extra/SKILL.md","scope":"extra","state":"active","removable":true},
	{"name":"broken","description":"PRIVATE INVALID DESCRIPTION","path":"/private/broken/SKILL.md","scope":"user","state":"invalid","detail":"PRIVATE RAW REASON"},
	{"name":"project","path":"/private/project/SKILL.md","scope":"project","state":"active"},
	{"name":"shadow","path":"/private/shadow/SKILL.md","scope":"extra","state":"shadowed"},
	{"name":"traversing","path":"/private/../traversing/SKILL.md","scope":"user","state":"active"},
	{"name":"wrong-file","path":"/private/weekly/script.sh","scope":"user","state":"active"},
	{"name":"copy-one","path":"/private/duplicate/SKILL.md","scope":"user","state":"active"},
	{"name":"copy-two","path":"/private/duplicate/SKILL.md","scope":"extra","state":"active"}
]}`

type androidHerSkillsSide struct {
	herv1connect.UnimplementedHerServiceHandler
	lists, reads, writes, unexpected atomic.Int32
	catalogVersion                   atomic.Int32
	textMode, writeMode              atomic.Int32
	globalEnabled, weeklyDisabled    atomic.Bool
	removals, removeMode             atomic.Int32
	weeklyRemoved                    atomic.Bool
}

func (s *androidHerSkillsSide) Call(_ context.Context, request *herv1.CallRequest) (*herv1.CallResponse, error) {
	reply := &herv1.CallResponse{Response: &herv1.Response{}}
	call := request.GetRequest()
	fail := func() (*herv1.CallResponse, error) {
		s.unexpected.Add(1)
		return nil, connect.NewError(connect.CodeInvalidArgument, nil)
	}
	missing := func() (*herv1.CallResponse, error) {
		reply.Response.Error = &herv1.Error{Code: -32601, Message: "PRIVATE HOST ERROR"}
		return reply, nil
	}
	if request.GetLocale() != "en" || request.GetConnectionId() != "" {
		return fail()
	}
	switch call.GetMethod() {
	case "skills/list":
		s.lists.Add(1)
		if string(call.GetParams()) != "{}" {
			return fail()
		}
		switch s.catalogVersion.Load() {
		case 1:
			reply.Response.Result = []byte(strings.Replace(androidSkillCatalogFixture, `weekly/SKILL.md","scope":"user","state":"active"`,
				`weekly/SKILL.md","scope":"user","state":"shadowed"`, 1))
		case 2:
			return missing()
		case 3:
			reply.Response.Result = []byte(strings.Replace(androidSkillCatalogFixture, `"description":"Summarize the week"`,
				`"description":"Replaced on the computer"`, 1))
		case 4:
			reply.Response.Result = []byte(strings.Replace(androidSkillCatalogFixture, `"removable":true`, `"removable":false`, 1))
		default:
			reply.Response.Result = []byte(androidSkillCatalogFixture)
		}
		if s.globalEnabled.Load() {
			reply.Response.Result = []byte(strings.Replace(string(reply.Response.Result), `"enabled":false`, `"enabled":true`, 1))
		}
		if s.weeklyDisabled.Load() {
			reply.Response.Result = []byte(strings.Replace(string(reply.Response.Result), `weekly/SKILL.md","scope":"user","state":"active"`,
				`weekly/SKILL.md","scope":"user","state":"disabled"`, 1))
		}
		if s.weeklyRemoved.Load() {
			text := string(reply.Response.Result)
			start := strings.Index(text, `{"name":"weekly"`)
			end := start + strings.Index(text[start:], "\n")
			reply.Response.Result = []byte(text[:start] + text[end:])
		}
	case "skills/read":
		s.reads.Add(1)
		if string(call.GetParams()) != `{"path":"/private/home/.her/skills/weekly","file":"SKILL.md"}` &&
			string(call.GetParams()) != `{"path":"D:\\workspace\\skills\\diagrams","file":"SKILL.md"}` {
			return fail()
		}
		switch s.textMode.Load() {
		case 1:
			reply.Response.Result, _ = json.Marshal(map[string]any{
				"text": strings.Repeat("x", mobileHerSkillPreviewLimit-1) + "界 more", "binary": false, "truncated": false,
			})
		case 2:
			reply.Response.Result = []byte(`{"text":"","binary":true,"image":{"data":"PRIVATE IMAGE"}}`)
		case 3:
			return missing()
		default:
			reply.Response.Result = []byte(`{"text":" # Weekly\n\n保留正文。  \n","binary":false,"truncated":true,"path":"/private/internal"}`)
		}
	case "skills/set_enabled":
		s.writes.Add(1)
		var enabled bool
		switch string(call.GetParams()) {
		case `{"path":"/private/home/.her/skills/weekly","enabled":true}`:
			enabled = true
		case `{"path":"/private/home/.her/skills/weekly","enabled":false}`:
		default:
			return fail()
		}
		switch s.writeMode.Load() {
		case 1: // Reports success without changing the catalog.
		case 2:
			return missing()
		default:
			s.weeklyDisabled.Store(!enabled)
		}
		reply.Response.Result = []byte(`{"file":"/private/config","removed_names":["PRIVATE NAME"]}`)
	case "skills/remove":
		s.removals.Add(1)
		if string(call.GetParams()) != `{"path":"/private/home/.her/skills/weekly"}` {
			return fail()
		}
		switch s.removeMode.Load() {
		case 1: // False success: the same directory remains, but is now shadowed.
			s.catalogVersion.Store(1)
		case 2:
			return missing()
		default:
			s.weeklyRemoved.Store(true)
		}
		reply.Response.Result = []byte(`{}`)
	default:
		return fail()
	}
	return reply, nil
}

func androidHerSkillsFixture(t *testing.T) (context.Context, *Device, MobileHerModelTarget, string, *androidHerSkillsSide) {
	t.Helper()
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	t.Cleanup(cancel)
	d, err := Open(Config{DataDir: t.TempDir(), NoLocalMachine: true})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(d.Close)
	key, err := identity.GenerateKey()
	if err != nil {
		t.Fatal(err)
	}
	o := d.owner()
	o.ownerID, o.rootPub = identity.OwnerID(identity.MarshalPublicKey(key.Public())), key.Public()
	target := MobileHerModelTarget{Owner: o.ownerID, Device: identity.KeyID(key.Public()),
		Machine: identity.MachineID([]byte("skill fixture machine")), Locale: "en"}
	otherMachine := identity.MachineID([]byte("another skill fixture machine"))
	side := &androidHerSkillsSide{}
	mux := http.NewServeMux()
	mux.Handle(herv1connect.NewHerServiceHandler(side))
	hostEnd, ownerEnd := net.Pipe()
	go transport.ServeH2(ctx, hostEnd, mux)
	h2, err := transport.NewH2Client(ownerEnd)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { h2.Close() })
	o.herReach = func(_ context.Context, id string) (herMachine, error) {
		if id != target.Machine && id != otherMachine {
			return nil, connect.NewError(connect.CodeNotFound, nil)
		}
		return herRemote{her: herv1connect.NewHerServiceClient(h2, "https://skills-fixture", transport.ClientNoCompression)}, nil
	}
	return ctx, d, target, otherMachine, side
}

func TestAndroidHerSkillsListsAndReadsOnlyExactScopedDocuments(t *testing.T) {
	ctx, d, target, otherMachine, side := androidHerSkillsFixture(t)
	catalog, err := d.ListMobileHerSkills(ctx, target)
	if err != nil || catalog.Enabled || !catalog.Omitted || len(catalog.Skills) != 4 {
		t.Fatalf("unexpected scoped catalog: %+v %v", catalog, err)
	}
	user, system, extra, broken := catalog.Skills[0], catalog.Skills[1], catalog.Skills[2], catalog.Skills[3]
	if user.Name != "weekly" || user.Description != "Summarize the week" || user.Scope != "user" || user.State != "active" ||
		user.Source != "upload" || user.Command != "/skill:weekly" || user.ModelInvocable == nil || *user.ModelInvocable ||
		!user.Removable || !validMobileHerSkillRef(user.RemoveRef) || user.Ref == user.RemoveRef ||
		system.Name != "diagrams" || system.State != "disabled" || system.Scope != "system" || system.Description != "" ||
		extra.Scope != "extra" || extra.Removable || extra.RemoveRef != "" || system.Removable ||
		len(extra.Ref) != 64 || len(system.Ref) != 64 || len(user.Ref) != 64 ||
		broken.Name != "broken" || broken.State != "invalid" || broken.Ref != "" || broken.Description != "" {
		t.Fatalf("unexpected rows: %+v", catalog.Skills)
	}
	public, _ := json.Marshal(catalog)
	for _, hidden := range []string{"/private", "workspace\\\\skills", "PRIVATE", "project", "shadow", "traversing", "wrong-file", "copy-one"} {
		if strings.Contains(string(public), hidden) {
			t.Fatalf("the projection exposed %q: %s", hidden, public)
		}
	}
	reject := func(scope MobileHerModelTarget, ref string, want connect.Code) {
		t.Helper()
		got, err := d.ReadMobileHerSkill(ctx, scope, ref)
		if got != nil || connect.CodeOf(err) != want || err != nil && strings.Contains(err.Error(), "PRIVATE") {
			t.Fatalf("unexpected skill admission: %+v %v (wanted %s)", got, err, want)
		}
	}
	for _, change := range []func(*MobileHerModelTarget){
		func(x *MobileHerModelTarget) { x.Owner = identity.OwnerID([]byte("another owner")) },
		func(x *MobileHerModelTarget) { x.Device = strings.Repeat("z", 52) },
		func(x *MobileHerModelTarget) { x.Machine = otherMachine },
	} {
		scope := target
		change(&scope)
		reject(scope, user.Ref, connect.CodeFailedPrecondition)
	}
	reject(target, "/private/home/.her/skills/weekly/SKILL.md", connect.CodeInvalidArgument)
	reject(target, mobileHerSkillRef(target, "user", "/private/broken/SKILL.md"), connect.CodeFailedPrecondition)
	reject(target, mobileHerSkillRef(target, "user", "/private/duplicate/SKILL.md"), connect.CodeFailedPrecondition)
	side.catalogVersion.Store(1)
	reject(target, user.Ref, connect.CodeFailedPrecondition)
	if side.reads.Load() != 0 {
		t.Fatal("an unlisted, ambiguous, invalid or cross-environment selection reached skills/read")
	}
	side.catalogVersion.Store(0)
	before := side.lists.Load()
	preview, err := d.ReadMobileHerSkill(ctx, target, user.Ref)
	if err != nil || preview.Ref != user.Ref || preview.Text != " # Weekly\n\n保留正文。  \n" || !preview.Truncated ||
		side.lists.Load() != before+1 || side.reads.Load() != 1 {
		t.Fatalf("fresh read of the selected plaintext failed: %+v %v", preview, err)
	}
	side.textMode.Store(1)
	clipped, err := d.ReadMobileHerSkill(ctx, target, system.Ref)
	if err != nil || clipped.Ref != system.Ref || len(clipped.Text) != mobileHerSkillPreviewLimit-1 ||
		!utf8.ValidString(clipped.Text) || !clipped.Truncated {
		t.Fatalf("Windows skill path or Unicode cap not honored: %v", err)
	}
	side.textMode.Store(2)
	reject(target, user.Ref, connect.CodeFailedPrecondition)
	side.textMode.Store(3)
	reject(target, user.Ref, connect.CodeUnimplemented)
	side.catalogVersion.Store(2)
	if _, err := d.ListMobileHerSkills(ctx, target); connect.CodeOf(err) != connect.CodeUnimplemented || strings.Contains(err.Error(), "PRIVATE") {
		t.Fatalf("unsupported hosts not recognized safely: %v", err)
	}
	if side.unexpected.Load() != 0 {
		t.Fatal("an unexpected path, mutation or other Her operation reached the peer")
	}
}

func TestAndroidHerSkillRemovalRequiresExactCatalogProof(t *testing.T) {
	ctx, d, target, otherMachine, side := androidHerSkillsFixture(t)
	catalog, err := d.ListMobileHerSkills(ctx, target)
	if err != nil || len(catalog.Skills) == 0 {
		t.Fatalf("could not list the fixture: %+v %v", catalog, err)
	}
	user := catalog.Skills[0]
	reject := func(scope MobileHerModelTarget, ref string, code connect.Code) {
		t.Helper()
		result, err := d.RemoveMobileHerSkill(ctx, scope, ref)
		if result != nil || err == nil || connect.CodeOf(err) != code || strings.Contains(err.Error(), "PRIVATE") {
			t.Fatalf("expected %s, got %+v %v", code, result, err)
		}
	}
	reject(target, "/private/home/.her/skills/weekly", connect.CodeInvalidArgument)
	reject(target, user.Ref, connect.CodeFailedPrecondition)
	reject(target, catalog.Skills[1].Ref, connect.CodeFailedPrecondition)
	if _, err := d.ReadMobileHerSkill(ctx, target, user.RemoveRef); connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("a removal proof must not double as a read reference: %v", err)
	}
	other := target
	other.Machine = otherMachine
	reject(other, user.RemoveRef, connect.CodeFailedPrecondition)
	other = target
	other.Device = strings.Repeat("z", 52)
	reject(other, user.RemoveRef, connect.CodeFailedPrecondition)
	for _, version := range []int32{1, 3, 4} {
		side.catalogVersion.Store(version)
		reject(target, user.RemoveRef, connect.CodeFailedPrecondition)
	}
	if side.removals.Load() != 0 {
		t.Fatal("a stale or unauthorized selection reached the machine")
	}
	side.catalogVersion.Store(0)
	side.removeMode.Store(1)
	reject(target, user.RemoveRef, connect.CodeFailedPrecondition)
	side.catalogVersion.Store(0)
	side.removeMode.Store(2)
	reject(target, user.RemoveRef, connect.CodeUnimplemented)
	side.removeMode.Store(0)
	before := side.lists.Load()
	removed, err := d.RemoveMobileHerSkill(ctx, target, user.RemoveRef)
	if err != nil || removed.Ref != user.RemoveRef || !removed.Removed || side.lists.Load() != before+2 {
		t.Fatalf("could not verify removal against the raw catalog: %+v %v", removed, err)
	}
	data, _ := json.Marshal(removed)
	var public map[string]any
	if json.Unmarshal(data, &public) != nil || len(public) != 2 {
		t.Fatalf("unexpected public removal receipt: %s", data)
	}
	reject(target, user.RemoveRef, connect.CodeFailedPrecondition)
	if side.removals.Load() != 3 || side.unexpected.Load() != 0 {
		t.Fatal("sent an unexpected path, retried, or wrote on replay")
	}
}

func TestAndroidHerSkillChangeRechecksExactStateAndVerifiesCatalog(t *testing.T) {
	ctx, d, target, otherMachine, side := androidHerSkillsFixture(t)
	catalog, err := d.ListMobileHerSkills(ctx, target)
	if err != nil || len(catalog.Skills) == 0 {
		t.Fatalf("could not list the fixture: %+v %v", catalog, err)
	}
	ref := catalog.Skills[0].Ref
	reject := func(scope MobileHerModelTarget, selected string, expected, enabled bool, code connect.Code) {
		t.Helper()
		got, err := d.SetMobileHerSkillEnabled(ctx, scope, selected, expected, enabled)
		if got != nil || err == nil || connect.CodeOf(err) != code || strings.Contains(err.Error(), "PRIVATE") {
			t.Fatalf("expected %s, got %+v %v", code, got, err)
		}
	}
	reject(target, ref, true, false, connect.CodeFailedPrecondition) // global Skills disabled
	side.globalEnabled.Store(true)
	reject(target, "/private/home/.her/skills/weekly", true, false, connect.CodeInvalidArgument)
	reject(target, ref, true, true, connect.CodeInvalidArgument)
	reject(target, ref, false, true, connect.CodeFailedPrecondition) // stale state
	other := target
	other.Machine = otherMachine
	reject(other, ref, true, false, connect.CodeFailedPrecondition)
	other = target
	other.Device = strings.Repeat("z", 52)
	reject(other, ref, true, false, connect.CodeFailedPrecondition)
	side.catalogVersion.Store(1)
	reject(target, ref, true, false, connect.CodeFailedPrecondition) // row became shadowed
	side.catalogVersion.Store(0)
	if side.writes.Load() != 0 {
		t.Fatal("a stale, out-of-scope or unsupported choice reached the mutation")
	}
	side.writeMode.Store(1)
	reject(target, ref, true, false, connect.CodeFailedPrecondition) // host did not change the state
	side.writeMode.Store(2)
	reject(target, ref, true, false, connect.CodeUnimplemented)
	side.writeMode.Store(0)
	before := side.lists.Load()
	for _, next := range []bool{false, true} {
		result, err := d.SetMobileHerSkillEnabled(ctx, target, ref, !next, next)
		if err != nil || result.Ref != ref || result.Enabled != next {
			t.Fatalf("could not confirm enabled=%t: %+v %v", next, result, err)
		}
		data, _ := json.Marshal(result)
		var public map[string]any
		if json.Unmarshal(data, &public) != nil || len(public) != 2 {
			t.Fatalf("write receipt must only contain the skill reference and state: %s", data)
		}
	}
	if side.writes.Load() != 4 || side.lists.Load() != before+4 || side.unexpected.Load() != 0 {
		t.Fatal("write did not match the scoped skill exactly or skipped the authoritative readback")
	}
}
