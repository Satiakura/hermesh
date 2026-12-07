package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"time"
	"unicode/utf8"

	"connectrpc.com/connect"
	"github.com/hermeshai/hermesh/internal/owner"
)

const (
	mobileHerSkillArchiveFolder = "her-skill-archives"
	mobileHerSkillArchiveMax    = 50 << 20
)

var errMobileHerSkillArchiveStage = errors.New("invalid staged Her skill archive")

type mobileHerSkillArchiveProof struct {
	target          owner.MobileHerModelTarget
	lease           context.Context
	token, decision string
}

type mobileHerSkillArchivePrepare struct {
	owner.MobileHerModelTarget
	StageID   string `json:"stageId"`
	Extension string `json:"extension"`
}

type mobileHerSkillArchiveCommit struct {
	owner.MobileHerModelTarget
	Token    string `json:"token"`
	Decision string `json:"decision"`
}

func (c *Core) herSkillArchiveRequest(commit bool, input []byte, timeout time.Duration) ([]byte, string, string) {
	const unavailable = "The workspace is paused or changing."
	prepare, confirm := new(mobileHerSkillArchivePrepare), new(mobileHerSkillArchiveCommit)
	dst := any(prepare)
	if commit {
		dst = confirm
	}
	decoder := json.NewDecoder(bytes.NewReader(input))
	decoder.DisallowUnknownFields()
	if len(input) == 0 || len(input) > 768 || !utf8.Valid(input) || decoder.Decode(dst) != nil ||
		decoder.Decode(new(any)) != io.EOF {
		return nil, "invalid_argument", "Select a local skill archive or confirm the current import review."
	}
	target := prepare.MobileHerModelTarget
	if commit {
		target = confirm.MobileHerModelTarget
	}
	if target.Owner == "" || target.Device == "" || target.Machine == "" ||
		commit && (!validHerArchiveHex(confirm.Token, 64) || !validHerArchiveDecision(confirm.Decision)) ||
		!commit && !validHerArchiveStage(prepare.StageID, prepare.Extension) {
		return nil, "invalid_argument", "Select a local skill archive or confirm the current import review."
	}
	lease := c.mobileForegroundLease()
	if lease == nil {
		return nil, "unavailable", unavailable
	}
	if timeout <= 0 || timeout > 90*time.Second {
		timeout = 90 * time.Second
	}
	ctx, cancel := context.WithTimeout(lease, timeout)
	defer cancel()
	var result any
	var err error
	if commit {
		if !c.takeHerSkillArchiveProof(lease, target, confirm.Token, confirm.Decision) {
			return nil, "failed_precondition", "This import review expired. Select the archive again."
		}
		result, err = c.o.CommitMobileHerSkillArchive(ctx, target, confirm.Token, confirm.Decision)
	} else {
		c.mu.Lock()
		if c.foregroundLease != lease || lease.Err() != nil {
			c.mu.Unlock()
			return nil, "unavailable", unavailable
		}
		c.herSkillArchiveReview = nil
		c.mu.Unlock()
		file, size, openErr := openMobileHerSkillArchive(c.privateDataDir, prepare.StageID, prepare.Extension)
		if openErr != nil {
			return nil, "failed_precondition", "The selected archive is no longer available. Select it again."
		}
		defer file.Close()
		review, prepareErr := c.o.PrepareMobileHerSkillArchive(ctx, target, "skill."+prepare.Extension, size,
			io.NewSectionReader(file, 0, size))
		if prepareErr == nil {
			if review == nil || !validHerArchiveHex(review.Token, 64) || !validHerArchiveDecision(review.Decision) {
				return nil, "unavailable", "Could not verify the Her skill import review."
			}
			if !c.keepHerSkillArchiveProof(lease, target, review.Token, review.Decision) {
				return nil, "unavailable", unavailable
			}
		}
		result, err = review, prepareErr
	}
	if lease.Err() != nil {
		return nil, "unavailable", unavailable
	}
	if err != nil {
		code := connect.CodeOf(err)
		switch code {
		case connect.CodeUnimplemented:
			return nil, code.String(), "This machine does not support importing Her skill archives."
		case connect.CodeFailedPrecondition:
			return nil, code.String(), "The archive or trusted workspace changed. Select the archive again."
		default:
			return nil, code.String(), "Could not verify the Her skill archive import."
		}
	}
	data, err := json.Marshal(result)
	if err != nil {
		return nil, "internal", "Could not read the Her skill import result."
	}
	return data, "", ""
}

func (c *Core) keepHerSkillArchiveProof(lease context.Context, target owner.MobileHerModelTarget, token, decision string) bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.foregroundLease != lease || lease.Err() != nil {
		return false
	}
	c.herSkillArchiveReview = &mobileHerSkillArchiveProof{target: target, lease: lease, token: token, decision: decision}
	return true
}

func (c *Core) takeHerSkillArchiveProof(lease context.Context, target owner.MobileHerModelTarget, token, decision string) bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	review := c.herSkillArchiveReview
	if review == nil || c.foregroundLease != lease || review.lease != lease || lease.Err() != nil ||
		review.target != target || review.token != token || review.decision != decision {
		return false
	}
	c.herSkillArchiveReview = nil
	return true
}

func validHerArchiveHex(value string, length int) bool {
	if len(value) != length {
		return false
	}
	for i := range len(value) {
		b := value[i]
		if (b < '0' || b > '9') && (b < 'a' || b > 'f') {
			return false
		}
	}
	return true
}

func validHerArchiveStage(selector, ext string) bool {
	return validHerArchiveHex(selector, 32) && (ext == "zip" || ext == "skill")
}

func validHerArchiveDecision(decision string) bool {
	return decision == "add" || decision == "replace"
}

// Java's SAF picker copies only to this fixed, no-backup child of Android's
// supplied in-process data directory. Treat the selector as an opaque basename.
func openMobileHerSkillArchive(parent, selector, ext string) (*os.File, int64, error) {
	if !filepath.IsAbs(parent) || !validHerArchiveStage(selector, ext) {
		return nil, 0, errMobileHerSkillArchiveStage
	}
	root, err := os.OpenRoot(parent)
	if err != nil {
		return nil, 0, err
	}
	defer root.Close()
	dir, err := root.Lstat(mobileHerSkillArchiveFolder)
	if err != nil || !dir.IsDir() {
		return nil, 0, errMobileHerSkillArchiveStage
	}
	stage, err := root.OpenRoot(mobileHerSkillArchiveFolder)
	if err != nil {
		return nil, 0, err
	}
	defer stage.Close()
	stageDir, err := stage.Stat(".")
	if err != nil || !os.SameFile(dir, stageDir) {
		return nil, 0, errMobileHerSkillArchiveStage
	}
	name := selector + "." + ext
	before, err := stage.Lstat(name)
	if err != nil || !before.Mode().IsRegular() || before.Size() <= 0 || before.Size() > mobileHerSkillArchiveMax {
		return nil, 0, errMobileHerSkillArchiveStage
	}
	file, err := openHerSkillArchiveRead(stage, name)
	if err != nil {
		return nil, 0, err
	}
	info, statErr := file.Stat()
	after, lookupErr := stage.Lstat(name)
	if statErr != nil || lookupErr != nil || !info.Mode().IsRegular() || !after.Mode().IsRegular() ||
		!os.SameFile(before, info) || !os.SameFile(info, after) || info.Size() != before.Size() ||
		info.Size() != after.Size() || !onlyHerSkillArchiveLink(file, info) {
		file.Close()
		return nil, 0, errMobileHerSkillArchiveStage
	}
	return file, info.Size(), nil
}
