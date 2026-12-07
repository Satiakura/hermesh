package owner

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"connectrpc.com/connect"
	herv1 "github.com/hermeshai/hermesh/gen/go/hermesh/her/v1"
	"github.com/hermeshai/hermesh/gen/go/hermesh/her/v1/herv1connect"
	"github.com/hermeshai/hermesh/pkg/identity"
	"github.com/hermeshai/hermesh/pkg/transport"
)

const (
	archiveFixtureBytes = "selected ZIP bytes (simulated Her parser)"
	archiveFixtureStage = "/private/her/uploads/console/f0123456789abcde-skill.zip"
	archiveFixtureDest  = "/private/her/skills/archive-review"
)

type androidHerSkillArchiveHost struct {
	herv1connect.UnimplementedHerServiceHandler
	uploads, prepares, commits, unexpected atomic.Int32
	mode, installed                        atomic.Int32
}

func (h *androidHerSkillArchiveHost) upload(w http.ResponseWriter, r *http.Request) {
	h.uploads.Add(1)
	body, err := io.ReadAll(io.LimitReader(r.Body, 1024))
	if err != nil || string(body) != archiveFixtureBytes || r.Method != http.MethodPost ||
		r.ContentLength != int64(len(archiveFixtureBytes)) || r.Header.Get("Her-File-Name") != "skill.zip" {
		h.unexpected.Add(1)
		w.WriteHeader(http.StatusBadRequest)
		return
	}
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(map[string]string{"path": archiveFixtureStage})
}

func (h *androidHerSkillArchiveHost) Call(_ context.Context, req *herv1.CallRequest) (*herv1.CallResponse, error) {
	call := req.GetRequest()
	response := &herv1.Response{}
	if req.GetLocale() != "en" || req.GetConnectionId() != "" {
		h.unexpected.Add(1)
		return nil, connect.NewError(connect.CodeInvalidArgument, nil)
	}
	switch call.GetMethod() {
	case "skills/list":
		rows := []any{}
		if n := h.installed.Load(); n > 0 {
			rows = append(rows, archiveFixtureSkill(n))
		}
		response.Result, _ = json.Marshal(map[string]any{"enabled": true, "skills": rows})
	case "skills/prepare_install_archive", "skills/commit_install_archive":
		var decoded mobileHerSkillArchiveParams
		digest := sha256.Sum256([]byte(archiveFixtureBytes))
		if json.Unmarshal(call.GetParams(), &decoded) != nil || decoded.From != archiveFixtureStage ||
			decoded.ArchiveSHA != hex.EncodeToString(digest[:]) {
			h.unexpected.Add(1)
			return nil, connect.NewError(connect.CodeInvalidArgument, nil)
		}
		reviewToken := strings.Repeat("a", 64)
		present := h.installed.Load() > 0
		mode := h.mode.Load()
		if call.GetMethod() == "skills/prepare_install_archive" {
			h.prepares.Add(1)
			if decoded.Decision != "" || decoded.ReviewToken != "" {
				h.unexpected.Add(1)
				return nil, connect.NewError(connect.CodeInvalidArgument, nil)
			}
			if mode == 1 {
				response.Error = &herv1.Error{Code: -32601, Message: "PRIVATE HOST ERROR"}
				break
			}
			reply := map[string]any{"skill": archiveFixtureSkill(1), "target": archiveFixtureDest, "review_token": reviewToken}
			if present {
				reply["conflict"] = archiveFixtureDest
			}
			if mode == 2 {
				reply["conflict"] = archiveFixtureDest + "-other"
			}
			response.Result, _ = json.Marshal(reply)
		} else {
			h.commits.Add(1)
			if decoded.ReviewToken != reviewToken || present && decoded.Decision != "replace" ||
				!present && decoded.Decision != "add" {
				h.unexpected.Add(1)
				return nil, connect.NewError(connect.CodeInvalidArgument, nil)
			}
			next := h.installed.Load() + 1
			if mode == 0 {
				h.installed.Store(next)
			}
			response.Result, _ = json.Marshal(map[string]any{
				"skill": archiveFixtureSkill(next), "target": archiveFixtureDest, "replaced": present,
			})
		}
	default:
		h.unexpected.Add(1)
		return nil, connect.NewError(connect.CodeInvalidArgument, nil)
	}
	return &herv1.CallResponse{Response: response}, nil
}

func archiveFixtureSkill(version int32) map[string]any {
	digest := sha256.Sum256([]byte{byte(version)})
	return map[string]any{"name": "archive-review", "description": "Prepare a review",
		"path": archiveFixtureDest + "/SKILL.md", "scope": "user", "state": "active",
		"source": map[string]string{"kind": "upload", "sha256": hex.EncodeToString(digest[:])}}
}

func TestAndroidHerSkillArchiveScopedReviewAndInstallReadback(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 12*time.Second)
	defer cancel()
	device, err := Open(Config{DataDir: t.TempDir(), NoLocalMachine: true})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(device.Close)
	key, err := identity.GenerateKey()
	if err != nil {
		t.Fatal(err)
	}
	o := device.owner()
	o.ownerID, o.rootPub = identity.OwnerID(identity.MarshalPublicKey(key.Public())), key.Public()
	target := MobileHerModelTarget{Owner: o.ownerID, Device: identity.KeyID(key.Public()),
		Machine: identity.MachineID([]byte("archive fixture machine")), Locale: "en"}
	host := new(androidHerSkillArchiveHost)
	mux := http.NewServeMux()
	mux.Handle(herv1connect.NewHerServiceHandler(host))
	mux.HandleFunc("/her/console/upload", host.upload)
	hostEnd, clientEnd := net.Pipe()
	go transport.ServeH2(ctx, hostEnd, mux)
	h2, err := transport.NewH2Client(clientEnd)
	if err != nil {
		t.Fatal(err)
	}
	defer h2.Close()
	o.herReach = func(context.Context, string) (herMachine, error) {
		return herRemote{her: herv1connect.NewHerServiceClient(h2, "https://archive-fixture", transport.ClientNoCompression), http: h2.Client}, nil
	}
	prepare := func(scope MobileHerModelTarget) (*mobileHerSkillArchiveReview, error) {
		return device.PrepareMobileHerSkillArchive(ctx, scope, "skill.zip", int64(len(archiveFixtureBytes)),
			strings.NewReader(archiveFixtureBytes))
	}
	requireReview := func(decision string) *mobileHerSkillArchiveReview {
		t.Helper()
		review, err := prepare(target)
		if err != nil || review.Decision != decision || review.Name != "archive-review" ||
			review.Target != "~/.her/skills/archive-review" || !validMobileHerSkillRef(review.Token) ||
			review.Token == strings.Repeat("a", 64) {
			t.Fatalf("unexpected archive review: %+v %v", review, err)
		}
		public, _ := json.Marshal(review)
		if strings.Contains(string(public), "/private") {
			t.Fatalf("host staging path exposed: %s", public)
		}
		return review
	}
	reject := func(scope MobileHerModelTarget, token, decision string, want connect.Code) {
		t.Helper()
		receipt, err := device.CommitMobileHerSkillArchive(ctx, scope, token, decision)
		if receipt != nil || connect.CodeOf(err) != want {
			t.Fatalf("unexpected archive admission: %+v %v, wanted %s", receipt, err, want)
		}
	}
	host.mode.Store(1)
	if r, err := prepare(target); r != nil || connect.CodeOf(err) != connect.CodeUnimplemented || strings.Contains(err.Error(), "PRIVATE") {
		t.Fatalf("old host did not fail closed: %+v %v", r, err)
	}
	host.mode.Store(2)
	if r, err := prepare(target); r != nil || connect.CodeOf(err) != connect.CodeFailedPrecondition {
		t.Fatalf("accepted a conflict outside the confirmed destination: %+v %v", r, err)
	}
	host.mode.Store(0)
	review := requireReview("add")
	other := target
	other.Machine = identity.MachineID([]byte("other archive machine"))
	reject(other, review.Token, "add", connect.CodeFailedPrecondition)
	other = target
	other.Device = strings.Repeat("z", 52)
	reject(other, review.Token, "add", connect.CodeFailedPrecondition)
	reject(target, review.Token, "replace", connect.CodeFailedPrecondition)
	if host.commits.Load() != 0 {
		t.Fatal("preparation or an unauthorized decision reached the install endpoint")
	}
	host.mode.Store(3) // An apparently successful install does not change the catalog.
	reject(target, review.Token, "add", connect.CodeFailedPrecondition)
	reject(target, review.Token, "add", connect.CodeFailedPrecondition)
	host.mode.Store(0)
	for _, decision := range []string{"add", "replace"} {
		review = requireReview(decision)
		receipt, err := device.CommitMobileHerSkillArchive(ctx, target, review.Token, decision)
		if err != nil || !receipt.Installed || receipt.Token != review.Token || !validMobileHerSkillRef(receipt.Ref) {
			t.Fatalf("could not verify %s: %+v %v", decision, receipt, err)
		}
	}
	if host.commits.Load() != 3 || host.installed.Load() != 2 || host.unexpected.Load() != 0 ||
		host.uploads.Load() != 5 || host.prepares.Load() != 5 {
		t.Fatalf("the archive workflow made unexpected calls: upload=%d preview=%d commit=%d unexpected=%d",
			host.uploads.Load(), host.prepares.Load(), host.commits.Load(), host.unexpected.Load())
	}
}
