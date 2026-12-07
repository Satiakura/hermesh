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

const (
	androidSkillWeeklyFolder   = "/private/home/.her/skills/weekly"
	androidSkillDiagramsFolder = `D:\workspace\skills\diagrams`
	androidSkillNestedDoc      = "references/格式.md"
)

type androidHerSkillFileSide struct {
	androidHerSkillsSide
	files, fileReads, fileVersion, fileMode atomic.Int32
}

func (s *androidHerSkillFileSide) Call(ctx context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	request := req.GetRequest()
	if request.GetMethod() == "skills/list" {
		return s.androidHerSkillsSide.Call(ctx, req)
	}
	fail := func() (*herv1.CallResponse, error) {
		s.unexpected.Add(1)
		return nil, connect.NewError(connect.CodeInvalidArgument, nil)
	}
	var p struct{ Path, File string }
	if req.GetLocale() != "en" || req.GetConnectionId() != "" || json.Unmarshal(request.GetParams(), &p) != nil ||
		p.Path != androidSkillWeeklyFolder && p.Path != androidSkillDiagramsFolder {
		return fail()
	}
	reply := &herv1.CallResponse{Response: &herv1.Response{}}
	switch request.GetMethod() {
	case "skills/files":
		if p.File != "" {
			return fail()
		}
		s.files.Add(1)
		if s.fileVersion.Load() == 2 {
			reply.Response.Error = &herv1.Error{Code: -32601, Message: "PRIVATE HOST MESSAGE"}
			return reply, nil
		}
		docSize := 24
		if s.fileVersion.Load() == 1 {
			docSize++
		}
		files := []map[string]any{
			{"path": "SKILL.md", "dir": false, "size": 16},
			{"path": androidSkillNestedDoc, "dir": false, "size": docSize},
			{"path": "references", "dir": true, "size": 0},
			{"path": "image.png", "dir": false, "size": 40},
			{"path": "../secret.md", "dir": false, "size": 1},
			{"path": "C:/secret.md", "dir": false, "size": 1},
			{"path": "references/.secret.md", "dir": false, "size": 1},
			{"path": "references/alias.md", "dir": false, "size": 1},
			{"path": "references/alias.md", "dir": false, "size": 2},
			{"path": `references\family.md`, "dir": false, "size": 1},
			{"path": "odd\u202ename.md", "dir": false, "size": 1},
			{"path": "huge.md", "dir": false, "size": mobileHerSkillFileBytes + 1},
		}
		if p.Path == androidSkillDiagramsFolder {
			files = append(files, map[string]any{"path": "references/格式.MD", "dir": false, "size": 1},
				map[string]any{"path": "references/CON.md", "dir": false, "size": 1})
		}
		reply.Response.Result, _ = json.Marshal(map[string]any{"files": files, "skill_md": "PRIVATE UNREQUESTED BODY"})
	case "skills/read":
		if p.Path == androidSkillWeeklyFolder && p.File != androidSkillNestedDoc && p.File != "image.png" ||
			p.Path == androidSkillDiagramsFolder && p.File != "SKILL.md" {
			return fail()
		}
		s.fileReads.Add(1)
		switch {
		case p.File == "image.png":
			reply.Response.Result = []byte(`{"text":"","binary":true,"image":{"data":"PRIVATE IMAGE PAYLOAD"}}`)
		case s.fileMode.Load() == 1:
			reply.Response.Result, _ = json.Marshal(map[string]any{
				"text": strings.Repeat("x", mobileHerSkillPreviewLimit-1) + "界 more", "binary": false, "truncated": false,
			})
		default:
			reply.Response.Result = []byte(`{"text":" 保留原文。  \n","binary":false,"truncated":false,"path":"/private/metadata"}`)
		}
	default:
		return fail()
	}
	return reply, nil
}

func TestAndroidHerSkillFilesRequireFreshScopedListing(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancel()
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
		Machine: identity.MachineID([]byte("skill files fixture machine")), Locale: "en"}
	otherMachine := identity.MachineID([]byte("another skill files fixture machine"))
	side := &androidHerSkillFileSide{}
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
		return herRemote{her: herv1connect.NewHerServiceClient(h2, "https://skill-files-fixture", transport.ClientNoCompression)}, nil
	}

	catalog, err := d.ListMobileHerSkills(ctx, target)
	if err != nil || len(catalog.Skills) < 2 {
		t.Fatalf("read scoped skill catalog: %+v %v", catalog, err)
	}
	active, disabled := catalog.Skills[0].Ref, catalog.Skills[1].Ref
	files, err := d.ListMobileHerSkillFiles(ctx, target, active)
	if err != nil || files.Ref != active || !files.Omitted || len(files.Files) != 3 ||
		files.Files[1].Name != androidSkillNestedDoc || files.Files[1].Size != 24 || len(files.Files[1].Ref) != 64 {
		t.Fatalf("wrong file list: %+v %v", files, err)
	}
	disabledFiles, err := d.ListMobileHerSkillFiles(ctx, target, disabled)
	if err != nil || len(disabledFiles.Files) != 2 || disabledFiles.Files[0].Name != "SKILL.md" ||
		disabledFiles.Files[0].Ref == files.Files[0].Ref {
		t.Fatalf("disabled or Windows aliases bypassed the exact catalog: %+v %v", disabledFiles, err)
	}
	public, _ := json.Marshal(files)
	for _, hidden := range []string{"PRIVATE", "/private", "secret.md", "alias.md", "family.md", "huge.md"} {
		if strings.Contains(string(public), hidden) {
			t.Fatalf("the projection exposed %q: %s", hidden, public)
		}
	}
	selected := files.Files[1].Ref
	reject := func(scope MobileHerModelTarget, skillRef, fileRef string, want connect.Code) {
		t.Helper()
		result, err := d.ReadMobileHerSkillFile(ctx, scope, skillRef, fileRef)
		if result != nil || connect.CodeOf(err) != want || err != nil && strings.Contains(err.Error(), "PRIVATE") {
			t.Fatalf("unexpected file admission: %+v %v (wanted %s)", result, err, want)
		}
	}
	reject(target, active, androidSkillNestedDoc, connect.CodeInvalidArgument)
	reject(target, disabled, selected, connect.CodeFailedPrecondition)
	other := target
	other.Machine = otherMachine
	reject(other, active, selected, connect.CodeFailedPrecondition)
	other.Device = strings.Repeat("z", 52)
	reject(other, active, selected, connect.CodeFailedPrecondition)
	side.fileVersion.Store(1)
	reject(target, active, selected, connect.CodeFailedPrecondition)
	side.fileVersion.Store(0)
	side.catalogVersion.Store(1)
	reject(target, active, selected, connect.CodeFailedPrecondition)
	side.catalogVersion.Store(0)
	if side.fileReads.Load() != 0 {
		t.Fatal("an unlisted, changed or cross-environment file reached Her's reader")
	}
	before := side.files.Load()
	preview, err := d.ReadMobileHerSkillFile(ctx, target, active, selected)
	if err != nil || preview.Ref != active || preview.FileRef != selected || preview.Text != " 保留原文。  \n" ||
		preview.Truncated || side.files.Load() != before+1 || side.fileReads.Load() != 1 {
		t.Fatalf("exact fresh read failed: %+v %v", preview, err)
	}
	side.fileMode.Store(1)
	clipped, err := d.ReadMobileHerSkillFile(ctx, target, disabled, disabledFiles.Files[0].Ref)
	if err != nil || len(clipped.Text) != mobileHerSkillPreviewLimit-1 || !utf8.ValidString(clipped.Text) || !clipped.Truncated {
		t.Fatalf("plain UTF-8 preview cap not honored: %v", err)
	}
	reject(target, active, files.Files[2].Ref, connect.CodeFailedPrecondition)
	side.fileVersion.Store(2)
	reject(target, active, selected, connect.CodeUnimplemented)
	if side.unexpected.Load() != 0 {
		t.Fatal("unexpected path, mutation, or other Her operation reached the peer")
	}
}
