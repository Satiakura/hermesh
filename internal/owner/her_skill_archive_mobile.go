package owner

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	"connectrpc.com/connect"
)

const mobileHerSkillArchiveLimit = 50 << 20

type mobileHerSkillArchiveReview struct {
	Token       string `json:"token"`
	Name        string `json:"name"`
	Description string `json:"description"`
	Target      string `json:"target"`
	Decision    string `json:"decision"`
}

type mobileHerSkillArchiveReceipt struct {
	Token     string `json:"token"`
	Name      string `json:"name"`
	Installed bool   `json:"installed"`
	Ref       string `json:"ref,omitempty"`
}

type mobileHerSkillArchiveProof struct {
	scope                     MobileHerModelTarget
	token, from, archiveSHA   string
	reviewToken, target, name string
	decision                  string
	expires                   time.Time
}

type mobileHerSkillArchiveParams struct {
	From        string `json:"from"`
	ArchiveSHA  string `json:"archive_sha256"`
	ReviewToken string `json:"review_token,omitempty"`
	Decision    string `json:"decision,omitempty"`
}

func (d *Device) PrepareMobileHerSkillArchive(ctx context.Context, target MobileHerModelTarget, name string,
	size int64, src io.Reader,
) (*mobileHerSkillArchiveReview, error) {
	if (name != "skill.zip" && name != "skill.skill") || size <= 0 || size > mobileHerSkillArchiveLimit || src == nil {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("choose a ZIP or .skill archive up to 50 MiB"))
	}
	h, active, err := d.mobileHerEnvironmentMachine(ctx, target)
	if err != nil {
		return nil, err
	}
	if !active() {
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("the trusted workspace changed"))
	}
	from, hash, err := stageMobileHerSkillArchive(ctx, h, name, size, src)
	if err != nil {
		return nil, err
	}
	call := mobileHerBoundCall(h, active, target.Locale)
	params, _ := json.Marshal(mobileHerSkillArchiveParams{From: from, ArchiveSHA: hash})
	var reply struct {
		Skill       mobileHerSkillEntry
		Target      string
		Conflict    string
		ReviewToken string `json:"review_token"`
	}
	if err := call(ctx, "skills/prepare_install_archive", params, &reply); err != nil {
		return nil, err
	}
	targetDir, key := mobileSkillDir(reply.Target + "/SKILL.md")
	nameForDisplay := safeMobileSkillLabel(reply.Skill.Name, 180)
	if targetDir == "" || !validMobileHerSkillRef(reply.ReviewToken) || reply.Skill.Scope != "user" ||
		nameForDisplay == "" {
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("the machine did not confirm a valid skill archive"))
	}
	folder := targetDir[strings.LastIndexAny(targetDir, `/\`)+1:]
	if !validMobileHerArchiveFolder(folder) {
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("the machine did not identify an install destination"))
	}
	decision := "add"
	if reply.Conflict != "" {
		if _, conflict := mobileSkillDir(reply.Conflict + "/SKILL.md"); conflict != key {
			return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("the reported conflict is not the install destination"))
		}
		decision = "replace"
	}
	review := &mobileHerSkillArchiveReview{
		Token: randomHex(32), Name: nameForDisplay, Description: safeMobileSkillLabel(reply.Skill.Description, 4096),
		Target: "~/.her/skills/" + folder, Decision: decision,
	}
	proof := &mobileHerSkillArchiveProof{
		scope: target, token: review.Token, from: from, archiveSHA: hash, reviewToken: reply.ReviewToken,
		target: reply.Target, name: reply.Skill.Name, decision: decision, expires: time.Now().Add(10 * time.Minute),
	}
	d.herSkillArchiveMu.Lock()
	d.herSkillArchive = proof
	d.herSkillArchiveMu.Unlock()
	return review, nil
}

func (d *Device) CommitMobileHerSkillArchive(ctx context.Context, target MobileHerModelTarget, token, decision string) (*mobileHerSkillArchiveReceipt, error) {
	if !validMobileHerSkillRef(token) || (decision != "add" && decision != "replace") {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("confirm the reviewed skill archive and install action"))
	}
	call, err := d.mobileHerEnvironment(ctx, target)
	if err != nil {
		return nil, err
	}
	d.herSkillArchiveMu.Lock()
	proof := d.herSkillArchive
	if proof == nil || proof.scope != target || proof.token != token || proof.decision != decision || !time.Now().Before(proof.expires) {
		d.herSkillArchiveMu.Unlock()
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("review this skill archive again before installing"))
	}
	d.herSkillArchive = nil
	d.herSkillArchiveMu.Unlock()

	params, _ := json.Marshal(mobileHerSkillArchiveParams{
		From: proof.from, ArchiveSHA: proof.archiveSHA, ReviewToken: proof.reviewToken, Decision: proof.decision,
	})
	var reply struct {
		Skill    mobileHerSkillEntry
		Target   string
		Replaced *bool
	}
	if err := call(ctx, "skills/commit_install_archive", params, &reply); err != nil {
		return nil, err
	}
	_, key := mobileSkillDir(proof.target + "/SKILL.md")
	_, installedKey := mobileSkillDir(reply.Skill.Path)
	missing := connect.NewError(connect.CodeFailedPrecondition, errors.New("the catalog does not confirm this skill installation"))
	if reply.Target != proof.target || installedKey != key || reply.Skill.Name != proof.name ||
		reply.Skill.Scope != "user" || reply.Skill.Source == nil || reply.Skill.Source.Kind != "upload" ||
		!validMobileHerSkillRef(reply.Skill.Source.SHA256) || reply.Replaced == nil || *reply.Replaced != (decision == "replace") {
		return nil, missing
	}
	catalog, err := call.skillCatalog(ctx)
	if err != nil {
		return nil, err
	}
	var ref string
	for _, row := range catalog.Skills {
		if _, rowKey := mobileSkillDir(row.Path); rowKey != key {
			continue
		}
		if ref != "" || row.Name != proof.name || row.Scope != "user" ||
			row.Source == nil || row.Source.Kind != "upload" || row.Source.SHA256 != reply.Skill.Source.SHA256 {
			return nil, missing
		}
		ref = mobileHerSkillRef(target, row.Scope, row.Path)
	}
	if ref == "" {
		return nil, missing
	}
	projected, _ := catalog.project(target, ref)
	nameForDisplay := safeMobileSkillLabel(proof.name, 180)
	for _, row := range projected.Skills {
		if row.Ref == ref {
			return &mobileHerSkillArchiveReceipt{Token: token, Name: nameForDisplay, Installed: true, Ref: ref}, nil
		}
	}
	// A valid installed user skill may still be shadowed, or outside the
	// bounded display list; its verified raw catalog row is authoritative.
	return &mobileHerSkillArchiveReceipt{Token: token, Name: nameForDisplay, Installed: true}, nil
}

func validMobileHerArchiveFolder(name string) bool {
	return name != "" && len(name) <= 64 && !strings.HasPrefix(name, ".") && utf8.ValidString(name) &&
		strings.IndexFunc(name, func(r rune) bool {
			return !(unicode.IsLetter(r) || unicode.IsNumber(r) || r == '-' || r == '_' || r == '.')
		}) < 0
}

func stageMobileHerSkillArchive(ctx context.Context, h herMachine, name string, size int64, src io.Reader) (string, string, error) {
	hash := sha256.New()
	stream := &io.LimitedReader{R: src, N: size}
	request, err := http.NewRequestWithContext(ctx, http.MethodPost, "https://machine/her/console/upload", io.TeeReader(stream, hash))
	if err != nil {
		return "", "", err
	}
	request.ContentLength = size
	request.Header.Set("Her-File-Name", name)
	request.Header.Set("Content-Type", "application/octet-stream")
	response := &mobileHerArchiveStageResponse{header: make(http.Header)}
	h.HerConsole().ServeHTTP(response, request)
	if response.status != http.StatusOK || response.overflow || stream.N != 0 || ctx.Err() != nil {
		return "", "", connect.NewError(connect.CodeUnavailable, errors.New("the machine did not accept the complete skill archive"))
	}
	var stage struct{ Path string }
	if json.Unmarshal(response.body.Bytes(), &stage) != nil || !validMobileHerArchiveStage(stage.Path, name) {
		return "", "", connect.NewError(connect.CodeFailedPrecondition, errors.New("the machine did not confirm the staged skill archive"))
	}
	return stage.Path, hex.EncodeToString(hash.Sum(nil)), nil
}

func validMobileHerArchiveStage(path, name string) bool {
	slash := strings.LastIndexAny(path, `/\`)
	if slash < 1 {
		return false
	}
	parent, file := path[:slash], path[slash+1:]
	if !strings.HasSuffix(strings.ReplaceAll(parent, `\`, "/"), "/uploads/console") ||
		len(file) != 17+len(name) || file[16:] != "-"+name {
		return false
	}
	digest, err := hex.DecodeString(file[:16])
	_, key := mobileSkillDir(parent + "/SKILL.md")
	return err == nil && len(digest) == 8 && strings.ToLower(file[:16]) == file[:16] && key != ""
}

// Her's console replies with a small JSON staging path. Never buffer an
// arbitrary response from the execution host in the Android process.
type mobileHerArchiveStageResponse struct {
	header   http.Header
	status   int
	body     bytes.Buffer
	overflow bool
}

func (r *mobileHerArchiveStageResponse) Header() http.Header { return r.header }
func (r *mobileHerArchiveStageResponse) WriteHeader(code int) {
	if r.status == 0 {
		r.status = code
	}
}
func (r *mobileHerArchiveStageResponse) Write(data []byte) (int, error) {
	r.WriteHeader(http.StatusOK)
	if r.overflow || r.body.Len()+len(data) > 8<<10 {
		r.overflow = true
		return len(data), nil
	}
	return r.body.Write(data)
}
