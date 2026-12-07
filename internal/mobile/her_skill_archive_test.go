package mobile

import (
	"context"
	"io"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/hermeshai/hermesh/internal/owner"
)

func TestAndroidHerSkillArchiveAliasesRejectRawPaths(t *testing.T) {
	core := &Core{}
	scope := `{"owner":"o_test","device":"d_test","machine":"m_test","locale":"en"`
	stage := `,"stageId":"` + strings.Repeat("a", 32) + `","extension":"zip"`
	token := `,"token":"` + strings.Repeat("b", 64) + `","decision":"add"`
	for _, test := range []struct{ method, request, want string }{
		{"AndroidPrepareHerSkillArchive", scope + stage + `}`, "unavailable"},
		{"AndroidCommitHerSkillArchive", scope + token + `}`, "unavailable"},
		{"AndroidPrepareHerSkillArchive", scope + `,"stageId":"../archive","extension":"zip"}`, "invalid_argument"},
		{"AndroidPrepareHerSkillArchive", scope + `,"stageId":"` + strings.Repeat("A", 32) + `","extension":"zip"}`, "invalid_argument"},
		{"AndroidPrepareHerSkillArchive", scope + `,"stageId":"` + strings.Repeat("a", 32) + `","extension":".zip"}`, "invalid_argument"},
		{"AndroidPrepareHerSkillArchive", scope + stage + `,"path":"../../private"}`, "invalid_argument"},
		{"AndroidPrepareHerSkillArchive", scope + stage + `,"uri":"content://other/archive"}`, "invalid_argument"},
		{"AndroidPrepareHerSkillArchive", scope + stage + `,"name":"remote.zip"}`, "invalid_argument"},
		{"AndroidPrepareHerSkillArchive", scope + stage + `,"token":null}`, "invalid_argument"},
		{"AndroidPrepareHerSkillArchive", scope + stage + `}{}`, "invalid_argument"},
		{"AndroidCommitHerSkillArchive", scope + `,"token":"` + strings.Repeat("b", 64) + `","decision":"ignore"}`, "invalid_argument"},
		{"AndroidCommitHerSkillArchive", scope + token + stage + `}`, "invalid_argument"},
		{"AndroidCommitHerSkillArchive", scope + token + `,"machinePath":"/a/b"}`, "invalid_argument"},
		{"AndroidCommitHerSkillArchive", scope + stage + `}`, "invalid_argument"},
	} {
		if bytes, code, _ := core.InvokeUnaryJSON(test.method, []byte(test.request), time.Second); bytes != nil || code != test.want {
			t.Errorf("%s %s: wanted %s, got %s", test.method, test.request, test.want, code)
		}
	}
}

func TestAndroidHerSkillArchiveStageConfinement(t *testing.T) {
	parent := t.TempDir()
	stage := filepath.Join(parent, mobileHerSkillArchiveFolder)
	if err := os.Mkdir(stage, 0o700); err != nil {
		t.Fatal(err)
	}
	selector := strings.Repeat("a", 32)
	path := filepath.Join(stage, selector+".zip")
	const wanted = "private selected archive bytes"
	if err := os.WriteFile(path, []byte(wanted), 0o600); err != nil {
		t.Fatal(err)
	}
	file, size, err := openMobileHerSkillArchive(parent, selector, "zip")
	if err != nil || size != int64(len(wanted)) {
		t.Fatalf("own staged archive: %d %v", size, err)
	}
	got, err := io.ReadAll(io.NewSectionReader(file, 0, size))
	file.Close()
	if err != nil || string(got) != wanted {
		t.Fatalf("unexpected archive bytes: %q %v", got, err)
	}
	reject := func(root, id, ext string) {
		t.Helper()
		file, _, err := openMobileHerSkillArchive(root, id, ext)
		if file != nil {
			file.Close()
		}
		if err == nil || file != nil {
			t.Fatal("a nonprivate or invalid stage was opened")
		}
	}
	reject(parent, "../"+selector, "zip")
	reject(parent, selector, ".zip")
	reject(parent, selector, "skill")
	reject("", selector, "zip")
	if err := os.Truncate(path, 0); err != nil {
		t.Fatal(err)
	}
	reject(parent, selector, "zip")
	if err := os.Truncate(path, mobileHerSkillArchiveMax); err != nil {
		t.Fatal(err)
	}
	file, size, err = openMobileHerSkillArchive(parent, selector, "zip")
	if err != nil || size != mobileHerSkillArchiveMax {
		t.Fatalf("archive at the byte cap: %d %v", size, err)
	}
	file.Close()
	if err := os.Truncate(path, mobileHerSkillArchiveMax+1); err != nil {
		t.Fatal(err)
	}
	reject(parent, selector, "zip")
	if err := os.Truncate(path, 1); err != nil {
		t.Fatal(err)
	}

	link := strings.Repeat("b", 32)
	if err := os.Symlink(path, filepath.Join(stage, link+".zip")); err == nil {
		reject(parent, link, "zip")
	} else {
		t.Logf("symlink fixture unavailable: %v", err)
	}
	linkedRoot := t.TempDir()
	if err := os.Symlink(stage, filepath.Join(linkedRoot, mobileHerSkillArchiveFolder)); err == nil {
		reject(linkedRoot, selector, "zip")
	} else {
		t.Logf("directory symlink fixture unavailable: %v", err)
	}
	outside := filepath.Join(parent, "different-private-file")
	if err := os.WriteFile(outside, []byte("not the selected archive"), 0o600); err != nil {
		t.Fatal(err)
	}
	hard := strings.Repeat("c", 32)
	if err := os.Link(outside, filepath.Join(stage, hard+".zip")); err == nil {
		reject(parent, hard, "zip")
	} else {
		t.Logf("hard-link fixture unavailable: %v", err)
	}
	if err := os.Mkdir(filepath.Join(stage, link+".skill"), 0o700); err != nil {
		t.Fatal(err)
	}
	reject(parent, link, "skill")
}

func TestAndroidHerSkillArchiveProofExactAndForeground(t *testing.T) {
	_, cancel := context.WithCancel(context.Background())
	defer cancel()
	core := &Core{cancel: cancel}
	target := owner.MobileHerModelTarget{Owner: "one", Device: "device", Machine: "machine", Locale: "en"}
	token := strings.Repeat("a", 64)
	lease := core.mobileForegroundLease()
	foreign := target
	foreign.Machine = "another"
	if !core.keepHerSkillArchiveProof(lease, target, token, "add") ||
		core.takeHerSkillArchiveProof(lease, foreign, token, "add") ||
		core.takeHerSkillArchiveProof(lease, target, token, "replace") ||
		!core.takeHerSkillArchiveProof(lease, target, token, "add") ||
		core.takeHerSkillArchiveProof(lease, target, token, "add") {
		t.Fatal("proof must be exact, scoped, and consumed once")
	}
	if !core.keepHerSkillArchiveProof(lease, target, token, "replace") {
		t.Fatal("could not stage foreground proof")
	}
	core.mu.Lock()
	core.resetForegroundLeaseLocked()
	core.mu.Unlock()
	newLease := core.mobileForegroundLease()
	if core.keepHerSkillArchiveProof(lease, target, token, "replace") ||
		core.takeHerSkillArchiveProof(newLease, target, token, "replace") {
		t.Fatal("an expired foreground proof was carried into another lease")
	}
	core.mu.Lock()
	core.resetForegroundLeaseLocked()
	core.mu.Unlock()
}
