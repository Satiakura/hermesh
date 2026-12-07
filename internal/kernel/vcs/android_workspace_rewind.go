package vcs

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/sha1"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"runtime"
	"sort"
	"strings"
	"unicode"
	"unicode/utf8"
)

const (
	rewindFileLimit = 8 << 20
	rewindScanLimit = 128 << 20
	rewindPlanLimit = 16
	rewindNameLimit = 300
)

var ErrAndroidRestoreRecovery = errors.New("file restore was not fully undone; inspect the worktree before retrying")

type AndroidWorkspaceRewind struct {
	Head, Branch, Fingerprint string
	path                      string
	watch                     []string
	files                     []rewindFile
}

// The kernel supplies these from the selected session's retained checkpoints,
// never from the request. They are needed only to authorize untracked removal.
type AndroidWorkspaceRewindHistory struct {
	BaselineTree, LatestTree string
}

type rewindEntry struct{ mode, oid string }

type rewindFileState struct {
	present bool
	mode    os.FileMode
	data    []byte
}

type rewindFile struct {
	name          string
	before, after rewindFileState
}

func (r *AndroidWorkspaceRewind) ChangedFiles() uint32 { return uint32(len(r.files)) }
func (r *AndroidWorkspaceRewind) RestoredFiles() uint32 {
	var count uint32
	for _, f := range r.files {
		if !f.before.present {
			count++
		}
	}
	return count
}
func (r *AndroidWorkspaceRewind) RemovedFiles() uint32 {
	var count uint32
	for _, f := range r.files {
		if !f.after.present {
			count++
		}
	}
	return count
}

func (r *AndroidWorkspaceRewind) RemovedPaths() []string {
	var paths []string
	for _, f := range r.files {
		if !f.after.present {
			paths = append(paths, f.name)
		}
	}
	return paths
}

// ValidAndroidRewindRemovedPaths validates the complete list a client reviews.
func ValidAndroidRewindRemovedPaths(paths []string, count uint32) bool {
	if len(paths) > rewindPlanLimit || uint32(len(paths)) != count {
		return false
	}
	for i, name := range paths {
		if !displayableRewindRemoval(name) || i > 0 && paths[i-1] >= name {
			return false
		}
	}
	return true
}

func (r *AndroidWorkspaceRewind) PlanDigest() string {
	digest := sha256.New()
	for _, f := range r.files {
		fmt.Fprintf(digest, "%d:%s:%t:%o:%x:%t:%o:%x\n", len(f.name), f.name,
			f.before.present, f.before.mode, sha256.Sum256(f.before.data),
			f.after.present, f.after.mode, sha256.Sum256(f.after.data))
	}
	return hex.EncodeToString(digest.Sum(nil))
}

// InspectAndroidWorkspaceRewind narrows restores to verified regular files in an
// existing managed checkout. The live index must match HEAD; neither is written.
func (m *Manager) InspectAndroidWorkspaceRewind(ctx context.Context, repo, path, sessionID, branch, tree string,
	history ...AndroidWorkspaceRewindHistory,
) (*AndroidWorkspaceRewind, error) {
	if branch == "" || !sameRewindPath(path, m.ExistingWorktreePath(repo, sessionID)) {
		return nil, errors.New("this session has no verified managed worktree")
	}
	top, err := runGit(ctx, path, nil, "rev-parse", "--show-toplevel")
	if err != nil || !sameRewindPath(path, strings.TrimSpace(top)) || sameRewindPath(path, repo) {
		return nil, errors.New("this session has no verified managed worktree")
	}
	for _, arg := range []string{"--git-common-dir", "--show-object-format"} {
		fromWorktree, worktreeErr := runGit(ctx, path, nil, "rev-parse", "--path-format=absolute", arg)
		fromRepo, repoErr := runGit(ctx, repo, nil, "rev-parse", "--path-format=absolute", arg)
		if worktreeErr != nil || repoErr != nil || strings.TrimSpace(fromWorktree) != strings.TrimSpace(fromRepo) {
			return nil, errors.New("the worktree no longer belongs to this project")
		}
	}
	head, index, err := readRewindIndex(ctx, path, branch)
	if err != nil {
		return nil, err
	}
	target, err := rewindTreeEntries(ctx, path, tree)
	if err != nil {
		return nil, err
	}
	for name, entry := range index {
		if old, present := target[name]; present && old.mode != entry.mode {
			return nil, errors.New("this checkpoint changes a tracked file type or mode")
		}
	}
	var baseline, latest map[string]rewindEntry
	if len(history) == 1 && history[0].BaselineTree != "" && history[0].LatestTree != "" {
		b, bErr := rewindTreeEntries(ctx, path, history[0].BaselineTree)
		l, lErr := rewindTreeEntries(ctx, path, history[0].LatestTree)
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		if bErr == nil && lErr == nil {
			baseline, latest = b, l
		}
	}
	root, err := os.OpenRoot(path)
	if err != nil {
		return nil, err
	}
	defer root.Close()
	watch := make([]string, 0, len(target))
	for name := range target {
		watch = append(watch, name)
	}
	fingerprint, untracked, err := rewindFingerprint(ctx, root, path, index, watch)
	if err != nil {
		return nil, err
	}
	plan := &AndroidWorkspaceRewind{Head: head, Branch: branch, Fingerprint: fingerprint, path: path, watch: watch}
	autocrlf, _ := runGit(ctx, path, nil, "config", "--get", "core.autocrlf")
	eol, _ := runGit(ctx, path, nil, "config", "--get", "core.eol")
	candidates := make(map[string]struct{}, len(target)+len(index))
	for name := range target {
		candidates[name] = struct{}{}
	}
	for name := range index {
		candidates[name] = struct{}{}
	}
	for _, name := range untracked {
		if baseline[name].oid == "" && regularRewindEntry(latest[name]) {
			candidates[name] = struct{}{}
		}
	}
	names := make([]string, 0, len(candidates))
	for name := range candidates {
		names = append(names, name)
	}
	sort.Strings(names)
	for _, name := range names {
		before, err := readRewindState(root, name)
		if err != nil {
			return nil, err
		}
		old, tracked := index[name]
		entry, wanted := target[name]
		var after rewindFileState
		if wanted {
			if !regularRewindEntry(entry) || (tracked && before.present && !rewindFileModeMatches(before.mode, entry)) {
				return nil, errors.New("only regular files can be restored here")
			}
			if before.present && rewindBlobOID(before.data, len(entry.oid)) == entry.oid {
				continue
			}
			dest, equivalent, err := rewindCheckoutBytes(ctx, path, name, entry, before, autocrlf, eol)
			if err != nil {
				return nil, err
			}
			if equivalent {
				continue
			}
			if !tracked {
				if before.present {
					return nil, errors.New("a checkpoint path is occupied by different untracked data")
				}
				if err := verifyRewindNotIgnored(ctx, path, name); err != nil {
					return nil, err
				}
			}
			mode := rewindNewFileMode(entry)
			if before.present {
				mode = before.mode
			}
			after = rewindFileState{present: true, mode: mode, data: dest}
		} else {
			if !before.present {
				continue
			}
			// Removing a tracked current path must not discard unstaged
			// edits. Removing an untracked path additionally requires its
			// unchanged capture in this session and its absence at baseline.
			match := old
			if !tracked {
				match = latest[name]
			}
			if !regularRewindEntry(match) || !rewindFileModeMatches(before.mode, match) {
				if !tracked {
					continue
				}
				return nil, errors.New("a tracked file to remove has changes outside this restore")
			}
			_, equivalent, err := rewindCheckoutBytes(ctx, path, name, match, before, autocrlf, eol)
			if err != nil || !equivalent {
				if !tracked {
					continue
				}
				return nil, errors.New("a tracked file to remove has changes outside this restore")
			}
			if !displayableRewindRemoval(name) {
				return nil, errors.New("a filename cannot be safely displayed for confirmation before removal")
			}
		}
		plan.files = append(plan.files, rewindFile{name, before, after})
		if len(plan.files) > rewindPlanLimit {
			return nil, errors.New("too many changed files for this restore")
		}
	}
	// A concurrent editor might have changed files while the snapshot was built.
	current, _, err := rewindFingerprint(ctx, root, path, index, watch)
	if err != nil || current != fingerprint {
		return nil, errors.New("the worktree changed while preparing restore")
	}
	return plan, nil
}

// Apply replaces only the verified files. The returned compensation also covers
// a failure committing the enclosing session transaction.
func (r *AndroidWorkspaceRewind) Apply(ctx context.Context) (func() error, error) {
	if len(r.files) == 0 {
		return nil, errors.New("the selected checkpoint has no restorable file changes")
	}
	root, err := os.OpenRoot(r.path)
	if err != nil {
		return nil, err
	}
	defer root.Close()
	head, index, err := readRewindIndex(ctx, r.path, r.Branch)
	if err != nil || head != r.Head {
		return nil, errors.New("the branch or index changed before restoring files")
	}
	fingerprint, _, err := rewindFingerprint(ctx, root, r.path, index, r.watch)
	if err != nil || fingerprint != r.Fingerprint {
		return nil, errors.New("the worktree changed before restoring files")
	}
	var applied []rewindFile
	var madeDirs []rewindDirectory
	undo := func() error {
		root, err := os.OpenRoot(r.path)
		if err != nil {
			return err
		}
		defer root.Close()
		for i := len(applied) - 1; i >= 0; i-- {
			f := applied[i]
			if undoErr := changeRewindFile(root, f.name, f.after, f.before); undoErr != nil {
				err = errors.Join(err, undoErr)
			}
		}
		return errors.Join(err, removeRewindDirectories(root, madeDirs))
	}
	fail := func(err error) (func() error, error) {
		if undoErr := undo(); undoErr != nil {
			return nil, errors.Join(ErrAndroidRestoreRecovery, err, undoErr)
		}
		return nil, err
	}
	for _, f := range r.files {
		if err := ctx.Err(); err != nil {
			return fail(err)
		}
		if !f.before.present {
			if _, tracked := index[f.name]; !tracked {
				if err := verifyRewindNotIgnored(ctx, r.path, f.name); err != nil {
					return fail(err)
				}
			}
			if err := prepareRewindDirectories(root, f.name, &madeDirs); err != nil {
				return fail(err)
			}
		}
		if err := changeRewindFile(root, f.name, f.before, f.after); err != nil {
			return fail(err)
		}
		applied = append(applied, f)
	}
	if head, _, err := readRewindIndex(ctx, r.path, r.Branch); err != nil || head != r.Head {
		return fail(errors.New("the branch or index changed while restoring files"))
	}
	for _, f := range applied {
		got, err := readRewindState(root, f.name)
		if err != nil || !equalRewindState(got, f.after) {
			return fail(errors.New("could not verify restored files"))
		}
	}
	return undo, nil
}

func readRewindIndex(ctx context.Context, path, branch string) (string, map[string]rewindEntry, error) {
	ref, err := runGit(ctx, path, nil, "symbolic-ref", "--quiet", "HEAD")
	if err != nil || strings.TrimSpace(ref) != "refs/heads/"+branch {
		return "", nil, errors.New("the worktree is not on its recorded branch")
	}
	headOut, err := runGit(ctx, path, nil, "rev-parse", "--verify", "HEAD")
	head := strings.TrimSpace(headOut)
	if err != nil {
		return "", nil, err
	}
	index, err := rewindTreeEntries(ctx, path, head)
	if err != nil {
		return "", nil, err
	}
	stage, err := runGit(ctx, path, nil, "ls-files", "--stage", "-z")
	if err != nil {
		return "", nil, err
	}
	records := rewindRecords(stage)
	if len(records) != len(index) {
		return "", nil, errors.New("commit or unstage your changes before restoring workspace files")
	}
	for _, record := range records {
		h, name, ok := strings.Cut(record, "\t")
		f := strings.Fields(h)
		if !ok || len(f) != 3 || f[2] != "0" || index[name] != (rewindEntry{f[0], f[1]}) {
			return "", nil, errors.New("commit or unstage your changes before restoring workspace files")
		}
	}
	flags, err := runGit(ctx, path, nil, "ls-files", "-v", "-z")
	if err != nil {
		return "", nil, err
	}
	for _, flag := range rewindRecords(flags) {
		if !strings.HasPrefix(flag, "H ") {
			return "", nil, errors.New("workspace restore requires an ordinary Git index")
		}
	}
	return head, index, nil
}

func rewindTreeEntries(ctx context.Context, path, tree string) (map[string]rewindEntry, error) {
	out, err := runGit(ctx, path, nil, "ls-tree", "-r", "-z", tree)
	if err != nil {
		return nil, err
	}
	m := map[string]rewindEntry{}
	for _, record := range rewindRecords(out) {
		h, name, ok := strings.Cut(record, "\t")
		f := strings.Fields(h)
		if !ok || len(f) != 3 || f[1] != "blob" || !validRewindName(name) {
			return nil, errors.New("workspace restore does not support this Git tree")
		}
		m[name] = rewindEntry{f[0], f[2]}
	}
	return m, nil
}

func rewindFingerprint(ctx context.Context, root *os.Root, path string, index map[string]rewindEntry, watch []string) (string, []string, error) {
	untracked, err := runGit(ctx, path, nil, "ls-files", "--others", "--exclude-standard", "-z")
	if err != nil {
		return "", nil, err
	}
	others := rewindRecords(untracked)
	set := make(map[string]struct{}, len(index)+len(others)+len(watch))
	for _, name := range others {
		set[name] = struct{}{}
	}
	for _, name := range watch {
		set[name] = struct{}{}
	}
	for name := range index {
		set[name] = struct{}{}
	}
	if len(set) > 5000 {
		return "", nil, errors.New("too many worktree paths to verify")
	}
	names := make([]string, 0, len(set))
	aliases := make(map[string]string, len(set))
	for name := range set {
		if runtime.GOOS == "windows" || runtime.GOOS == "darwin" {
			key := strings.ToLower(name)
			if prev := aliases[key]; prev != "" && prev != name {
				return "", nil, errors.New("workspace restore does not support case-colliding paths")
			}
			aliases[key] = name
		}
		names = append(names, name)
	}
	sort.Strings(names)
	h := sha256.New()
	total := 0
	for _, name := range names {
		if err := ctx.Err(); err != nil {
			return "", nil, err
		}
		state, err := readRewindState(root, name)
		if err != nil {
			return "", nil, err
		}
		total += len(state.data)
		if total > rewindScanLimit {
			return "", nil, errors.New("the worktree is too large to verify")
		}
		e := index[name]
		fmt.Fprintf(h, "%d:%s;%s:%s:%t:%o:%x\n", len(name), name, e.mode, e.oid,
			state.present, state.mode, sha256.Sum256(state.data))
	}
	return hex.EncodeToString(h.Sum(nil)), others, nil
}

func readRewindFile(root *os.Root, name string, limit int) ([]byte, os.FileMode, error) {
	if !validRewindName(name) {
		return nil, 0, errors.New("invalid tracked workspace path")
	}
	name = filepath.FromSlash(name)
	for _, p := range rewindParents(name) {
		st, err := root.Lstat(p)
		if err != nil {
			return nil, 0, err
		}
		if !st.IsDir() || st.Mode()&os.ModeSymlink != 0 {
			return nil, 0, errors.New("workspace restore does not follow linked directories")
		}
	}
	st, err := root.Lstat(name)
	if err != nil {
		return nil, 0, err
	}
	if !st.Mode().IsRegular() {
		return nil, 0, errors.New("workspace restore requires regular existing files")
	}
	f, err := root.Open(name)
	if err != nil {
		return nil, 0, err
	}
	defer f.Close()
	fi, err := f.Stat()
	if err != nil || !os.SameFile(st, fi) || fi.Size() > int64(limit) {
		return nil, 0, errors.New("could not verify a workspace file")
	}
	b, err := io.ReadAll(io.LimitReader(f, int64(limit)+1))
	if err != nil || len(b) > limit {
		return nil, 0, errors.New("could not verify a workspace file")
	}
	return b, fi.Mode().Perm(), nil
}

func readRewindState(root *os.Root, name string) (rewindFileState, error) {
	b, mode, err := readRewindFile(root, name, rewindFileLimit)
	if errors.Is(err, os.ErrNotExist) {
		return rewindFileState{}, nil
	}
	return rewindFileState{present: err == nil, mode: mode, data: b}, err
}

func equalRewindState(a, b rewindFileState) bool {
	return a.present == b.present && a.mode == b.mode && bytes.Equal(a.data, b.data)
}

func changeRewindFile(root *os.Root, name string, from, to rewindFileState) error {
	if !to.present {
		return removeRewindFile(root, name, from)
	}
	newName := filepath.Join(filepath.Dir(filepath.FromSlash(name)), ".hermesh-restore-"+rand.Text())
	f, err := root.OpenFile(newName, os.O_CREATE|os.O_EXCL|os.O_WRONLY, to.mode)
	if err != nil {
		return err
	}
	defer root.Remove(newName)
	writeErr := f.Chmod(to.mode)
	if writeErr == nil {
		_, writeErr = f.Write(to.data)
	}
	if writeErr == nil {
		writeErr = f.Sync()
	}
	if err := errors.Join(writeErr, f.Close()); err != nil {
		return err
	}
	current, err := readRewindState(root, name)
	if err != nil || !equalRewindState(current, from) {
		return errors.New("a file changed while restoring the workspace")
	}
	if !from.present {
		return root.Link(newName, filepath.FromSlash(name))
	}
	return root.Rename(newName, filepath.FromSlash(name))
}

func removeRewindFile(root *os.Root, name string, from rewindFileState) error {
	current, err := readRewindState(root, name)
	if err != nil || !from.present || !equalRewindState(current, from) {
		return errors.New("a file changed before it could be removed")
	}
	local := filepath.FromSlash(name)
	dir := filepath.Join(filepath.Dir(local), ".hermesh-restore-"+rand.Text())
	if err := root.Mkdir(dir, 0o700); err != nil {
		return err
	}
	defer root.Remove(dir) // Never recursively delete a backup or an unexpected file.
	backup := filepath.Join(dir, "preimage")
	if err := root.Rename(local, backup); err != nil {
		return err
	}
	moved, movedErr := readRewindState(root, filepath.ToSlash(backup))
	if movedErr != nil || !equalRewindState(moved, from) {
		if movedErr == nil && moved.present {
			// A racing edit replaced the file before the move. Return its
			// bytes without clobbering anything created at the original path.
			if err := root.Link(backup, local); err == nil {
				_ = root.Remove(backup)
				return errors.New("a file changed while being removed")
			}
		}
		return fmt.Errorf("%w; the moved path is kept at %s", ErrAndroidRestoreRecovery, backup)
	}
	if err := root.Remove(backup); err != nil {
		if linkErr := root.Link(backup, local); linkErr == nil {
			return err
		}
		return fmt.Errorf("%w; the moved file is kept at %s", ErrAndroidRestoreRecovery, backup)
	}
	return nil
}

type rewindDirectory struct {
	name string
	info os.FileInfo
}

func rewindParents(name string) []string {
	var parents []string
	for p := filepath.Dir(name); p != "."; p = filepath.Dir(p) {
		parents = append(parents, p)
	}
	for left, right := 0, len(parents)-1; left < right; left, right = left+1, right-1 {
		parents[left], parents[right] = parents[right], parents[left]
	}
	return parents
}

func prepareRewindDirectories(root *os.Root, name string, made *[]rewindDirectory) error {
	if !validRewindName(name) {
		return errors.New("invalid workspace path")
	}
	for _, p := range rewindParents(filepath.FromSlash(name)) {
		st, err := root.Lstat(p)
		if errors.Is(err, os.ErrNotExist) {
			if err := root.Mkdir(p, 0o755); err != nil {
				return err
			}
			st, err = root.Lstat(p)
			if err == nil && st.IsDir() {
				*made = append(*made, rewindDirectory{p, st})
			}
		}
		if err != nil || !st.IsDir() || st.Mode()&os.ModeSymlink != 0 {
			return errors.New("the checkpoint's parent directory could not be verified")
		}
	}
	return nil
}

func removeRewindDirectories(root *os.Root, dirs []rewindDirectory) (err error) {
	for i := len(dirs) - 1; i >= 0; i-- {
		dir := dirs[i]
		st, statErr := root.Lstat(dir.name)
		if statErr != nil || !os.SameFile(st, dir.info) {
			continue
		}
		f, openErr := root.Open(dir.name)
		if openErr != nil {
			err = errors.Join(err, openErr)
			continue
		}
		_, readErr := f.Readdirnames(1)
		_ = f.Close()
		if errors.Is(readErr, io.EOF) {
			err = errors.Join(err, root.Remove(dir.name))
		}
	}
	return err
}

func validRewindName(name string) bool {
	if !utf8.ValidString(name) || strings.Contains(name, "\\") || !filepath.IsLocal(filepath.FromSlash(name)) {
		return false
	}
	for _, part := range strings.Split(name, "/") {
		if part == "" || part == "." || part == ".." || strings.EqualFold(part, ".git") ||
			runtime.GOOS == "windows" && (strings.TrimRight(part, " .") != part ||
				strings.Contains(part, ":") || strings.EqualFold(part, "git~1")) {
			return false
		}
	}
	return true
}

func displayableRewindRemoval(name string) bool {
	if len(name) > rewindNameLimit || !validRewindName(name) || strings.ContainsAny(name, `":`) {
		return false
	}
	for _, part := range strings.Split(name, "/") {
		if strings.TrimSpace(part) != part {
			return false
		}
		for _, r := range part {
			if unicode.IsControl(r) || unicode.In(r, unicode.Cf, unicode.Zl, unicode.Zp) {
				return false
			}
		}
	}
	return true
}

func verifyRewindNotIgnored(ctx context.Context, path, name string) error {
	out, _ := runGitWithStdin(ctx, path, nil, name+"\x00", "check-ignore", "-v", "-z", "--no-index", "--non-matching", "--stdin")
	r := rewindRecords(out)
	if len(r) != 4 || r[3] != name || r[2] != "" && !strings.HasPrefix(r[2], "!") {
		return errors.New("the checkpoint contains a path now ignored by this worktree")
	}
	return nil
}

func regularRewindEntry(e rewindEntry) bool {
	return (e.mode == "100644" || e.mode == "100755") && e.oid != ""
}

func rewindNewFileMode(e rewindEntry) os.FileMode {
	if runtime.GOOS == "windows" {
		return 0o666
	}
	if e.mode == "100755" {
		return 0o755
	}
	return 0o644
}

func rewindFileModeMatches(mode os.FileMode, e rewindEntry) bool {
	return runtime.GOOS == "windows" || (mode&0o111 != 0) == (e.mode == "100755")
}

func rewindCheckoutBytes(ctx context.Context, path, name string, entry rewindEntry, before rewindFileState,
	autocrlf, eol string,
) ([]byte, bool, error) {
	if before.present && rewindBlobOID(before.data, len(entry.oid)) == entry.oid {
		return before.data, true, nil
	}
	// Read raw Git blobs without running any user-defined checkout filters.
	attrs, err := runGit(ctx, path, nil, "check-attr", "-z", "filter", "working-tree-encoding", "ident", "text", "eol", "--", name)
	if err != nil || !safeRewindAttributes(attrs) {
		return nil, false, errors.New("restore is unavailable for files with a custom Git filter or encoding")
	}
	attr := rewindRecords(attrs)
	useCRLF := rewindUsesCRLF(attr[11], attr[14], strings.TrimSpace(autocrlf), strings.TrimSpace(eol))
	if useCRLF && before.present && rewindCRLFText(before.data) &&
		rewindBlobOID(bytes.ReplaceAll(before.data, []byte("\r\n"), []byte("\n")), len(entry.oid)) == entry.oid {
		return before.data, true, nil
	}
	size, err := runGit(ctx, path, nil, "cat-file", "-s", entry.oid)
	if err != nil {
		return nil, false, err
	}
	var n int
	if _, err := fmt.Sscan(strings.TrimSpace(size), &n); err != nil || n < 0 || n > rewindFileLimit/2 {
		return nil, false, errors.New("a changed file is too large for this restore")
	}
	blob, err := runGit(ctx, path, nil, "cat-file", "blob", entry.oid)
	if err != nil || len(blob) > rewindFileLimit {
		return nil, false, errors.New("could not read this file from the checkpoint")
	}
	if useCRLF && utf8.ValidString(blob) && !strings.ContainsAny(blob, "\r\x00") {
		blob = strings.ReplaceAll(blob, "\n", "\r\n")
	}
	data := []byte(blob)
	return data, before.present && bytes.Equal(data, before.data), nil
}

func safeRewindAttributes(attrs string) bool {
	records := rewindRecords(attrs)
	if len(records) != 15 {
		return false
	}
	for i := 2; i < 9; i += 3 {
		if records[i] != "unspecified" && records[i] != "unset" {
			return false
		}
	}
	return true
}

func rewindUsesCRLF(text, eol, configAutoCRLF, configEOL string) bool {
	if text == "unset" {
		return false
	}
	switch eol {
	case "lf":
		return false
	case "crlf":
		return true
	}
	switch strings.ToLower(configAutoCRLF) {
	case "true", "yes", "on", "1":
		return true
	case "input":
		return false
	}
	return (text == "set" || text == "auto") &&
		(configEOL == "crlf" || (configEOL == "" || configEOL == "native") && runtime.GOOS == "windows")
}

func rewindBlobOID(content []byte, width int) string {
	h := sha1.New() // Git's object format; the authorization proof is HMAC-SHA256.
	if width == 64 {
		h = sha256.New()
	}
	fmt.Fprintf(h, "blob %d\x00", len(content))
	_, _ = h.Write(content)
	return hex.EncodeToString(h.Sum(nil))
}

func rewindCRLFText(content []byte) bool {
	if !utf8.Valid(content) || bytes.Contains(content, []byte{0}) || !bytes.Contains(content, []byte("\r\n")) {
		return false
	}
	return !bytes.ContainsAny(bytes.ReplaceAll(content, []byte("\r\n"), nil), "\r\n")
}

func rewindRecords(s string) []string {
	if s == "" {
		return nil
	}
	return strings.Split(strings.TrimSuffix(s, "\x00"), "\x00")
}

func sameRewindPath(a, b string) bool {
	if a == "" || b == "" {
		return false
	}
	a, aErr := filepath.EvalSymlinks(a)
	b, bErr := filepath.EvalSymlinks(b)
	return aErr == nil && bErr == nil && filepath.Clean(a) == filepath.Clean(b)
}
